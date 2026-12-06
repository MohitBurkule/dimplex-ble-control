package com.mohit.dimplex.debug

import com.mohit.dimplex.ble.GattException
import com.mohit.dimplex.ble.radio.HeaterLink
import com.mohit.dimplex.ble.radio.HeaterRadio
import com.mohit.dimplex.trace.Trace
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

// Debug-only radio: speaks the harness protocol (newline-delimited JSON over one TCP connection)
// instead of the Android Bluetooth stack. The heater semantics live in the host-side radio server,
// so the app code above this seam runs unchanged.
class TcpRadio(private val nodeName: () -> String) : HeaterRadio {
    @Volatile
    var host: String = DEFAULT_HOST

    @Volatile
    var port: Int = DEFAULT_PORT

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }
    private val ids = AtomicLong(0)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonObject>>()
    private val writeLock = Mutex()
    private val connectLock = Mutex()
    private val links = ConcurrentHashMap<String, TcpLink>()

    // Active advertisement scans: their address filter plus the callback the seam handed us.
    private val scans = CopyOnWriteArrayList<Scan>()

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var reader: kotlinx.coroutines.Job? = null

    fun configure(host: String, port: Int) {
        val changed = this.host != host || this.port != port
        this.host = host
        this.port = port
        if (changed) disconnectSocket()
    }

    override fun isEnabled(): Boolean = true

    override suspend fun ensureBonded(address: String, label: String, pin: String): Boolean {
        val reply = try {
            request("bond", mapOf("addr" to address.uppercase(), "pin" to pin))
        } catch (e: GattException) {
            Trace.event("radio.bond.failed", "addr" to address, "label" to label, "err" to e.message)
            throw GattException("bond failed")
        }
        Trace.event("radio.bond", "addr" to address, "label" to label, "ok" to (reply["ok"]?.jsonPrimitive?.booleanOrNull == true))
        return true
    }

    override suspend fun open(address: String): HeaterLink {
        val addr = address.uppercase()
        val reply = request("connect", mapOf("addr" to addr))
        val mtu = reply["mtu"]?.jsonPrimitive?.intOrNull
        // The real stack asks for a big MTU before using the heater: the 31-byte schedule write does
        // not fit the default one. Failure here is not fatal, exactly like GattSession.open.
        runCatching { request("request_mtu", mapOf("addr" to addr, "mtu" to 247)) }
        val link = TcpLink(addr, mtu ?: 23)
        links[addr] = link
        Trace.event("radio.connect", "addr" to addr, "mtu" to link.mtu)
        return link
    }

    override fun scan(addresses: Set<String>, onAdv: (address: String, rssi: Int) -> Unit): AutoCloseable {
        val scan = Scan(addresses.map { it.uppercase() }.toSet(), onAdv)
        scans += scan
        scope.launch {
            runCatching { request("scan_start", mapOf("addrs" to scan.addresses.toList())) }
                .onFailure { Trace.event("radio.scan.failed", "err" to it.message) }
        }
        return AutoCloseable {
            scans.remove(scan)
            if (scans.isEmpty()) scope.launch { runCatching { request("scan_stop", emptyMap()) } }
        }
    }

    private class Scan(val addresses: Set<String>, val onAdv: (String, Int) -> Unit)

    private inner class TcpLink(address: String, val mtu: Int) : HeaterLink {
        val addr = address

        @Volatile
        private var closed = false

        override val disconnected: Boolean get() = closed

        // A server event ("disconnected") marks the link the controller is holding.
        fun markDisconnected() {
            closed = true
        }

        override suspend fun read(uuid: UUID): ByteArray {
            if (closed) throw GattException("disconnected")
            val reply = request("read", mapOf("addr" to addr, "uuid" to uuid.toString().lowercase()))
            return hexToBytes(reply["value"]?.jsonPrimitive?.content ?: "")
        }

        override suspend fun write(uuid: UUID, value: ByteArray) {
            if (closed) throw GattException("disconnected")
            request("write", mapOf("addr" to addr, "uuid" to uuid.toString().lowercase(), "value" to hex(value)))
        }

        override suspend fun rssi(): Int {
            if (closed) throw GattException("disconnected")
            val reply = request("rssi", mapOf("addr" to addr))
            return reply["rssi"]?.jsonPrimitive?.intOrNull ?: throw GattException("rssi unavailable")
        }

        override fun close() {
            if (closed) return
            closed = true
            links.remove(addr)
            scope.launch { runCatching { request("disconnect", mapOf("addr" to addr)) } }
        }
    }

    // ---- protocol ------------------------------------------------------------------------------

    private suspend fun request(op: String, fields: Map<String, Any?>): JsonObject = withContext(Dispatchers.IO) {
        val id = ids.incrementAndGet()
        val reply = CompletableDeferred<JsonObject>()
        pending[id] = reply
        try {
            val line = buildJsonObject {
                put("id", JsonPrimitive(id))
                put("op", JsonPrimitive(op))
                for ((k, v) in fields) {
                    when (v) {
                        null -> Unit
                        is Int -> put(k, JsonPrimitive(v))
                        is Long -> put(k, JsonPrimitive(v))
                        is Boolean -> put(k, JsonPrimitive(v))
                        is List<*> -> put(k, buildJsonArray { v.forEach { add(JsonPrimitive(it.toString())) } })
                        else -> put(k, JsonPrimitive(v.toString()))
                    }
                }
            }.toString()
            send(line)
            val answer = withTimeoutOrNull(OP_TIMEOUT_MS) { reply.await() }
                ?: throw GattException(opTimeoutMessage(op))
            if (answer["ok"]?.jsonPrimitive?.booleanOrNull != true) {
                val code = answer["err"]?.jsonPrimitive?.content ?: "unknown"
                throw GattException(errorMessage(op, code, answer["detail"]?.jsonPrimitive?.content))
            }
            answer
        } finally {
            pending.remove(id)
        }
    }

    private suspend fun send(line: String) = writeLock.withLock {
        val s = ensureSocket()
        try {
            s.getOutputStream().write((line + "\n").toByteArray(Charsets.UTF_8))
            s.getOutputStream().flush()
        } catch (e: IOException) {
            disconnectSocket()
            throw GattException("disconnected")
        }
    }

    private suspend fun ensureSocket(): Socket {
        socket?.takeIf { !it.isClosed && it.isConnected }?.let { return it }
        return connectLock.withLock {
            socket?.takeIf { !it.isClosed && it.isConnected }?.let { return@withLock it }
            val s = Socket()
            try {
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            } catch (e: IOException) {
                runCatching { s.close() }
                Trace.event("radio.connect.failed", "host" to host, "port" to port, "err" to e.message)
                throw GattException("radio unreachable (${host}:${port}): ${e.message}")
            }
            socket = s
            reader?.cancel()
            reader = scope.launch { readLoop(s) }
            Trace.event("radio.socket", "host" to host, "port" to port, "state" to "open")
            // Identify this node; a fresh connection greets again.
            runCatching {
                val hello = buildJsonObject {
                    put("id", JsonPrimitive(ids.incrementAndGet()))
                    put("op", JsonPrimitive("hello"))
                    put("hub", JsonPrimitive(nodeName()))
                }
                s.getOutputStream().write((hello.toString() + "\n").toByteArray(Charsets.UTF_8))
                s.getOutputStream().flush()
            }
            s
        }
    }

    private suspend fun readLoop(s: Socket) {
        val input: BufferedReader = s.getInputStream().bufferedReader()
        try {
            while (true) {
                val line = input.readLine() ?: break
                if (line.isBlank()) continue
                val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                val id = obj["id"]?.jsonPrimitive?.content?.toLongOrNull()
                if (id != null) {
                    pending.remove(id)?.complete(obj)
                } else {
                    handleEvent(obj)
                }
            }
        } catch (e: IOException) {
            Trace.event("radio.socket", "state" to "read-failed", "err" to e.message)
        } finally {
            if (socket === s) socket = null
            runCatching { s.close() }
            Trace.event("radio.socket", "state" to "closed")
            failPending()
        }
    }

    private fun handleEvent(obj: JsonObject) {
        when (obj["ev"]?.jsonPrimitive?.content) {
            "adv" -> {
                val addr = (obj["addr"]?.jsonPrimitive?.content ?: return).uppercase()
                val rssi = obj["rssi"]?.jsonPrimitive?.intOrNull ?: 0
                for (scan in scans) {
                    if (scan.addresses.isEmpty() || addr in scan.addresses) {
                        runCatching { scan.onAdv(addr, rssi) }
                    }
                }
            }
            "disconnected" -> {
                val addr = (obj["addr"]?.jsonPrimitive?.content ?: return).uppercase()
                links.remove(addr)?.markDisconnected()
                Trace.event("radio.disconnected", "addr" to addr, "reason" to obj["reason"]?.jsonPrimitive?.content)
            }
        }
    }

    private fun failPending() {
        val error = GattException("disconnected")
        for (id in pending.keys.toList()) pending.remove(id)?.completeExceptionally(error)
    }

    private fun disconnectSocket() {
        val s = socket ?: return
        socket = null
        runCatching { s.close() }
        reader?.cancel()
        reader = null
        failPending()
    }

    private fun opTimeoutMessage(op: String): String = if (op == "connect") "connect timeout" else "$op timeout"

    private fun errorMessage(op: String, code: String, detail: String?): String = when (code) {
        "gatt_133" -> "gatt status 133"
        "disconnected" -> "disconnected"
        "bad_pin" -> "bond failed"
        "timeout" -> if (op == "connect") "connect timeout" else "timeout"
        "busy" -> "busy"
        "out_of_range" -> if (op == "bond") "bond failed" else "out of range"
        else -> detail?.takeIf { it.isNotBlank() } ?: code
    }

    companion object {
        const val DEFAULT_HOST = "10.0.2.2"
        const val DEFAULT_PORT = 9100

        // Per operation deadline; the contract asks for 10 s.
        const val OP_TIMEOUT_MS = 10_000L
        private const val CONNECT_TIMEOUT_MS = 5_000

        fun hex(b: ByteArray): String {
            val sb = StringBuilder(b.size * 2)
            for (x in b) {
                val v = x.toInt() and 0xff
                sb.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 0x0f])
            }
            return sb.toString()
        }

        fun hexToBytes(s: String): ByteArray {
            val clean = s.trim()
            if (clean.isEmpty()) return ByteArray(0)
            val out = ByteArray(clean.length / 2)
            for (i in out.indices) {
                out[i] = ((Character.digit(clean[i * 2], 16) shl 4) or Character.digit(clean[i * 2 + 1], 16)).toByte()
            }
            return out
        }
    }
}
