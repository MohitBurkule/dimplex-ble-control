package com.mohit.dimplex.hub

import android.content.Context
import android.util.Log
import com.mohit.dimplex.app
import com.mohit.dimplex.ble.Dimplex
import com.mohit.dimplex.data.EventLog
import com.mohit.dimplex.data.HeaterConfig
import com.mohit.dimplex.data.Reading
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Minimal HTTP/1.1 server for "hub mode": the spare phone owns the BLE links and serves the same page
 * and JSON API as cli/hub.py, so another phone's browser can control the heaters over Wi-Fi/Tailscale.
 *
 * Plain java.net.ServerSocket + one coroutine per connection (no new dependencies). Every BLE action is
 * executed through [com.mohit.dimplex.ble.HeaterController], which serialises on the process-wide
 * [com.mohit.dimplex.ble.BleLock] mutex shared with TrackerService's polling loop, so a command and a
 * poll never overlap on a heater. Heaters owned by another hub are never touched here: their commands are
 * relayed to the owner (see [HubCluster]).
 */
class HubServer(private val ctx: Context, private val port: Int, private val token: String) {
    private val app = ctx.app
    private val json = Json { encodeDefaults = true }
    private var socket: ServerSocket? = null
    private var job: Job? = null

    fun start(scope: CoroutineScope) {
        // A failed bind finishes the job, so "isActive" (not "non-null") decides whether we are running.
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) {
            val ss = try {
                ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress("0.0.0.0", port)) }
            } catch (e: Exception) {
                Log.e(TAG, "cannot bind port $port: ${e.message}")
                EventLog.log("ERROR", "HUB", "cannot bind port $port: ${e.message}")
                return@launch
            }
            socket = ss
            app.cluster.hubStartedAt = System.currentTimeMillis()
            Log.i(TAG, "hub listening on 0.0.0.0:$port")
            EventLog.log("INFO", "HUB", "hub started on port $port")
            try {
                while (isActive) {
                    val client = try { ss.accept() } catch (e: Exception) { break }
                    launch { serve(client) }
                }
            } finally {
                runCatching { ss.close() }
                socket = null
            }
        }
    }

    fun stop() {
        if (job != null) EventLog.log("INFO", "HUB", "hub stopped")
        job?.cancel()
        job = null
        app.cluster.hubStartedAt = 0L
        runCatching { socket?.close() }
        socket = null
    }

    private class Request(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val body: ByteArray,
        val remote: String,
    )

    private class Response(val status: Int, val type: String, val body: ByteArray)

    private suspend fun serve(client: Socket) {
        try {
            client.use { s ->
                s.soTimeout = 20_000
                val remote = s.inetAddress?.hostAddress ?: "?"
                val req = readRequest(s.getInputStream(), remote) ?: return@use
                val t0 = System.currentTimeMillis()
                val res = try {
                    routeNow(req)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "${req.method} ${req.path} failed: ${e.message}")
                    text(500, "internal error: ${e.message}")
                }
                writeResponse(s.getOutputStream(), res)
                val ms = System.currentTimeMillis() - t0
                val level = when {
                    res.status >= 500 -> "ERROR"
                    res.status >= 400 -> "WARN"
                    else -> "INFO"
                }
                // Path only: the query string can carry the token.
                EventLog.log(level, "HTTP", "${req.method} ${req.path} ${res.status} ${ms}ms from ${req.remote}")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "connection failed: ${e.message}")
        }
    }

    private fun readRequest(input: InputStream, remote: String): Request? {
        val line = readLine(input) ?: return null
        val parts = line.split(' ')
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        val target = parts[1]
        val headers = HashMap<String, String>()
        while (true) {
            val h = readLine(input) ?: break
            if (h.isEmpty()) break
            val i = h.indexOf(':')
            if (i > 0) headers[h.substring(0, i).trim().lowercase()] = h.substring(i + 1).trim()
        }
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        val body = ByteArray(len.coerceAtLeast(0))
        var off = 0
        while (off < body.size) {
            val n = input.read(body, off, body.size - off)
            if (n < 0) break
            off += n
        }
        val qi = target.indexOf('?')
        val path = if (qi >= 0) target.substring(0, qi) else target
        val query = if (qi >= 0) parseQuery(target.substring(qi + 1)) else emptyMap()
        return Request(method, path, query, headers, if (off == body.size) body else body.copyOf(off), remote)
    }

    /** One CRLF/LF-terminated header line, decoded as UTF-8; null on EOF before any byte. */
    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var b = input.read()
        if (b == -1) return null
        while (b != -1 && b != '\n'.code) {
            if (b != '\r'.code) buf.write(b)
            b = input.read()
        }
        return String(buf.toByteArray(), StandardCharsets.UTF_8)
    }

    private fun parseQuery(q: String): Map<String, String> =
        q.split('&').filter { it.isNotEmpty() }.associate {
            val i = it.indexOf('=')
            if (i < 0) decode(it) to "" else decode(it.substring(0, i)) to decode(it.substring(i + 1))
        }

    /** Percent-decode a URL component; '+' is kept as-is because heater labels may contain it. */
    private fun decode(s: String): String =
        runCatching { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)

    private suspend fun routeNow(r: Request): Response {
        if (r.path.startsWith("/api/") && !authorized(r)) return text(401, "unauthorized")
        return when {
            r.method == "GET" && (r.path == "/" || r.path == "/index.html") ->
                Response(200, "text/html; charset=utf-8", HUB_PAGE.toByteArray(StandardCharsets.UTF_8))
            r.method == "GET" && r.path == "/api/status" -> jsonResponse(statusJson(local = r.query["local"] == "1"))
            r.method == "GET" && r.path == "/api/hub" ->
                jsonResponse(json.encodeToString(HubInfo.serializer(), app.cluster.localInfo()))
            r.method == "GET" && r.path == "/api/hubs" ->
                jsonResponse(json.encodeToString(ListSerializer(HubEntryDto.serializer()), app.cluster.hubList()))
            r.method == "GET" && r.path == "/api/history" -> history(r.query)
            r.method == "GET" && r.path == "/api/logs" -> logs(r.query)
            r.method == "GET" && r.path == "/api/telemetry" -> telemetry(r.query)
            r.method == "POST" && r.path.startsWith("/api/heater/") -> act(r)
            else -> text(404, "not found")
        }
    }

    private fun authorized(r: Request): Boolean {
        if (token.isEmpty()) return true
        val auth = r.headers["authorization"]
        if (auth != null && auth.equals("Bearer $token", ignoreCase = true)) return true
        return r.query["token"] == token
    }

    /**
     * Merged view of all heaters. Heaters this hub owns come from the local database; the others come
     * from their owner's own view (cached 30 s), or from local data marked stale if the owner is down.
     * [local] = true returns only this hub's data (used by peers, so views never recurse).
     */
    private suspend fun statusJson(local: Boolean): String {
        val nowMs = System.currentTimeMillis()
        val self = app.settings.hubId
        val selfName = app.settings.hubName
        val merge = !local && app.settings.hubEnabled
        val owners = app.cluster.owners.value
        val list = app.heaters.list.value.map { h ->
            val r = app.db.readings().latest(h.id)
            val owner = owners[h.id]
            val own = HeaterStatusDto(
                label = h.label,
                address = h.id,
                reading = r?.let { readingDto(it, app.db.rssi().latestRssi(h.id)) },
                error = app.controller.status.value[h.id]?.lastError,
                age = r?.let { (nowMs - it.ts) / 1000 },
                avg24 = app.db.readings().avgRoomTempFor(h.id, nowMs - 86_400_000L),
                ownerHubId = owner?.hubId ?: self,
                ownerHubName = owner?.hubName ?: selfName,
                stale = false,
            )
            if (!merge || owner == null || owner.hubId == self) {
                own
            } else {
                val entry = app.cluster.peerStatus(owner.hubId)?.firstOrNull { it.address.equals(h.id, ignoreCase = true) }
                if (entry != null) {
                    entry.copy(label = h.label, address = h.id, ownerHubId = owner.hubId, ownerHubName = owner.hubName, stale = false)
                } else {
                    own.copy(stale = true)
                }
            }
        }
        return json.encodeToString(StatusDto.serializer(), StatusDto(selfName, app.settings.pollSeconds, list))
    }

    private suspend fun history(q: Map<String, String>): Response {
        val label = q["heater"] ?: ""
        val h = app.heaters.byLabel(label) ?: return text(404, "unknown heater $label")
        val hours = q["hours"]?.toDoubleOrNull() ?: 24.0
        val hubFilter = q["hubId"]?.takeIf { it.isNotBlank() }
        val since = System.currentTimeMillis() - (hours * 3_600_000.0).toLong()
        val readings = app.db.readings().since(h.id, since).filter { hubFilter == null || it.hubId == hubFilter }
        val rssi = app.db.rssi().since(h.id, since)
        val rows = readings.map { r ->
            val near = rssi.minByOrNull { kotlin.math.abs(it.ts - r.ts) }
            HistoryDto(r.ts / 1000, modeString(r), r.setpoint, r.roomTemp, r.heating, near?.rssi, r.hubId)
        }
        return jsonResponse(json.encodeToString(ListSerializer(HistoryDto.serializer()), rows))
    }

    /** GET /api/logs?since=<unix seconds>&level=&category=&limit=500, newest first. */
    private suspend fun logs(q: Map<String, String>): Response {
        val since = (q["since"]?.toLongOrNull() ?: 0L) * 1000L
        val level = q["level"]?.takeIf { it.isNotBlank() }?.uppercase()
        val category = q["category"]?.takeIf { it.isNotBlank() }?.uppercase()
        val limit = (q["limit"]?.toIntOrNull() ?: 500).coerceIn(1, 5000)
        val rows = app.db.events().query(since, level, category, limit).map {
            EventDto(it.ts / 1000L, it.hubId, it.level, it.category, it.heater, it.message)
        }
        return jsonResponse(json.encodeToString(ListSerializer(EventDto.serializer()), rows))
    }

    /** GET /api/telemetry?hours=24: this hub's 5-minute snapshots. */
    private suspend fun telemetry(q: Map<String, String>): Response {
        val hours = q["hours"]?.toDoubleOrNull() ?: 24.0
        val since = System.currentTimeMillis() - (hours * 3_600_000.0).toLong()
        val rows = app.db.telemetry().since(since).map {
            TelemetryDto(it.ts / 1000L, it.hubId, it.batteryPct, it.charging, it.wifiRssi, it.linkMbps, it.tailscaleUp, it.freeMb)
        }
        return jsonResponse(json.encodeToString(ListSerializer(TelemetryDto.serializer()), rows))
    }

    private suspend fun act(r: Request): Response {
        val rest = r.path.removePrefix("/api/heater/")
        val slash = rest.indexOf('/')
        if (slash <= 0) return text(404, "not found")
        val label = decode(rest.substring(0, slash))
        val what = rest.substring(slash + 1)
        val h = app.heaters.byLabel(label) ?: return text(404, "unknown heater $label")
        if (app.settings.hubEnabled && !app.cluster.ownsLocally(h.id)) return forwardCommand(r, h)

        val body = runCatching {
            json.parseToJsonElement(String(r.body, StandardCharsets.UTF_8)).jsonObject
        }.getOrDefault(JsonObject(emptyMap()))
        fun field(name: String): JsonPrimitive? = runCatching { body[name]?.jsonPrimitive }.getOrNull()
        var detail = what
        try {
            when (what) {
                "temp" -> {
                    val t = field("temp")?.intOrNull ?: return text(400, "temp required")
                    if (t !in Dimplex.MIN_TEMP..Dimplex.MAX_TEMP)
                        return text(400, "temp must be ${Dimplex.MIN_TEMP}-${Dimplex.MAX_TEMP}")
                    detail = "temp $t"
                    app.controller.setTemp(h, t)
                }
                "mode" -> {
                    val m = field("mode")?.content?.trim()?.lowercase()
                    detail = "mode $m"
                    when (m) {
                        "off" -> app.controller.off(h)
                        "timer", "manual", "eco", "frost" -> app.controller.setMode(h, Dimplex.modeFromName(m)!!)
                        else -> return text(400, "mode must be one of timer, manual, eco, frost, off")
                    }
                }
                "refresh" -> app.controller.poll(h)
                else -> return text(404, "not found")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            EventLog.log("ERROR", "COMMAND", "${r.remote}: $detail failed: ${e.message}", h.label)
            return text(502, e.message ?: "ble error")
        }
        EventLog.log("INFO", "COMMAND", "${r.remote}: $detail ok", h.label)
        return jsonResponse(statusJson(local = false))
    }

    /** Relay a command for a heater another hub owns. A relayed request is never relayed again. */
    private suspend fun forwardCommand(r: Request, h: HeaterConfig): Response {
        if (r.headers.containsKey(FORWARDED_HEADER)) return text(409, "${h.label} is not owned by this hub")
        val owner = app.cluster.ownerOf(h.id) ?: return text(503, "no hub owns ${h.label} yet")
        val relayed = app.cluster.forward(owner.hubId, r.path, r.body)
            ?: return text(503, "owner ${owner.hubName} is unreachable").also {
                EventLog.log("WARN", "COMMAND", "${r.remote}: ${r.path} not forwarded, ${owner.hubName} unreachable", h.label)
            }
        EventLog.log("INFO", "COMMAND", "${r.remote}: ${r.path} relayed to ${owner.hubName}, HTTP ${relayed.first}", h.label)
        return Response(relayed.first, "application/json; charset=utf-8", relayed.second)
    }

    private fun readingDto(r: Reading, rssi: Int?) =
        ReadingDto(r.ts / 1000, modeString(r), r.setpoint, r.roomTemp, r.heating, r.watts, rssi, r.hubId)

    /** mode strings match cli/hub.py: "off" is the off-schedule detected while in Timer. */
    private fun modeString(r: Reading): String = when {
        r.off -> "off"
        r.mode == null -> "?"
        else -> Dimplex.modeName(r.mode).lowercase()
    }

    private fun jsonResponse(s: String) = Response(200, "application/json", s.toByteArray(StandardCharsets.UTF_8))

    private fun text(code: Int, msg: String) = Response(code, "text/plain; charset=utf-8", msg.toByteArray(StandardCharsets.UTF_8))

    private fun writeResponse(out: OutputStream, r: Response) {
        val head = "HTTP/1.1 ${r.status} ${reason(r.status)}\r\n" +
            "Content-Type: ${r.type}\r\n" +
            "Content-Length: ${r.body.size}\r\n" +
            "Connection: close\r\n" +
            "Cache-Control: no-store\r\n\r\n"
        out.write(head.toByteArray(StandardCharsets.UTF_8))
        out.write(r.body)
        out.flush()
    }

    private fun reason(code: Int): String = when (code) {
        200 -> "OK"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        409 -> "Conflict"
        500 -> "Internal Server Error"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        else -> "Error"
    }

    companion object {
        const val TAG = "DimplexHub"
        private const val FORWARDED_HEADER = "x-dimplex-forwarded"
    }
}

/** Every non-loopback IPv4/IPv6 address this device can be reached at (Wi-Fi, Ethernet, Tailscale tun). */
fun hubUrls(port: Int): List<String> {
    val out = mutableListOf<String>()
    try {
        for (nif in NetworkInterface.getNetworkInterfaces()) {
            if (!nif.isUp) continue
            for (a in nif.inetAddresses) {
                if (a.isLoopbackAddress || a.isAnyLocalAddress || a.isMulticastAddress || a.isLinkLocalAddress) continue
                val host = (a.hostAddress ?: continue).substringBefore('%')
                out += if (a is Inet6Address) "http://[$host]:$port" else "http://$host:$port"
            }
        }
    } catch (e: Exception) {
        Log.w(HubServer.TAG, "cannot list interfaces: ${e.message}")
    }
    return out.distinct()
}


