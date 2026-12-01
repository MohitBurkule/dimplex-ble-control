package com.mohit.dimplex.hub

import android.os.Build
import android.content.Context
import android.util.Log
import com.mohit.dimplex.app
import com.mohit.dimplex.ble.Dimplex
import com.mohit.dimplex.data.Reading
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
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

@Serializable
private data class ReadingDto(
    val ts: Long,
    val mode: String,
    val target: Int?,
    val room: Double?,
    val heating: Boolean?,
    val watts: Int?,
    val rssi: Int?,
)

@Serializable
private data class HeaterStatusDto(
    val label: String,
    val reading: ReadingDto?,
    val error: String?,
    val age: Long?,
    val avg24: Double?,
)

@Serializable
private data class StatusDto(val hub: String, val interval: Int, val heaters: List<HeaterStatusDto>)

@Serializable
private data class HistoryDto(
    val ts: Long,
    val mode: String,
    val target: Int?,
    val room: Double?,
    val heating: Boolean?,
    val rssi: Int?,
)

/**
 * Minimal HTTP/1.1 server for "hub mode": the spare phone owns the BLE links and serves the same page
 * and JSON API as cli/hub.py, so another phone's browser can control the heaters over Wi-Fi/Tailscale.
 *
 * Plain java.net.ServerSocket + one coroutine per connection (no new dependencies). Every BLE action is
 * executed through [com.mohit.dimplex.ble.HeaterController], which serialises on the process-wide
 * [com.mohit.dimplex.ble.BleLock] mutex shared with TrackerService's polling loop, so a command and a
 * poll never overlap on a heater.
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
                return@launch
            }
            socket = ss
            Log.i(TAG, "hub listening on 0.0.0.0:$port")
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
        job?.cancel()
        job = null
        runCatching { socket?.close() }
        socket = null
    }

    private class Request(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private class Response(val status: Int, val type: String, val body: ByteArray)

    private suspend fun serve(client: Socket) {
        try {
            client.use { s ->
                s.soTimeout = 20_000
                val req = readRequest(s.getInputStream()) ?: return@use
                val res = try {
                    routeNow(req)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "${req.method} ${req.path} failed: ${e.message}")
                    text(500, "internal error: ${e.message}")
                }
                writeResponse(s.getOutputStream(), res)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "connection failed: ${e.message}")
        }
    }

    private fun readRequest(input: InputStream): Request? {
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
        return Request(method, path, query, headers, if (off == body.size) body else body.copyOf(off))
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
                Response(200, "text/html; charset=utf-8", PAGE.toByteArray(StandardCharsets.UTF_8))
            r.method == "GET" && r.path == "/api/status" -> jsonResponse(statusJson())
            r.method == "GET" && r.path == "/api/history" -> history(r.query)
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

    private suspend fun statusJson(): String {
        val nowMs = System.currentTimeMillis()
        val list = app.heaters.list.value.map { h ->
            val r = app.db.readings().latest(h.id)
            HeaterStatusDto(
                label = h.label,
                reading = r?.let { readingDto(it, app.db.rssi().latestRssi(h.id)) },
                error = app.controller.status.value[h.id]?.lastError,
                age = r?.let { (nowMs - it.ts) / 1000 },
                avg24 = app.db.readings().avgRoomTempFor(h.id, nowMs - 86_400_000L),
            )
        }
        return json.encodeToString(StatusDto.serializer(), StatusDto(hubName(), app.settings.pollSeconds, list))
    }

    private suspend fun history(q: Map<String, String>): Response {
        val label = q["heater"] ?: ""
        val h = app.heaters.byLabel(label) ?: return text(404, "unknown heater $label")
        val hours = q["hours"]?.toDoubleOrNull() ?: 24.0
        val since = System.currentTimeMillis() - (hours * 3_600_000.0).toLong()
        val readings = app.db.readings().since(h.id, since)
        val rssi = app.db.rssi().since(h.id, since)
        val rows = readings.map { r ->
            val near = rssi.minByOrNull { kotlin.math.abs(it.ts - r.ts) }
            HistoryDto(r.ts / 1000, modeString(r), r.setpoint, r.roomTemp, r.heating, near?.rssi)
        }
        return jsonResponse(json.encodeToString(ListSerializer(HistoryDto.serializer()), rows))
    }

    private suspend fun act(r: Request): Response {
        val rest = r.path.removePrefix("/api/heater/")
        val slash = rest.indexOf('/')
        if (slash <= 0) return text(404, "not found")
        val label = decode(rest.substring(0, slash))
        val what = rest.substring(slash + 1)
        val h = app.heaters.byLabel(label) ?: return text(404, "unknown heater $label")
        val body = runCatching {
            json.parseToJsonElement(String(r.body, StandardCharsets.UTF_8)).jsonObject
        }.getOrDefault(JsonObject(emptyMap()))
        fun field(name: String): JsonPrimitive? = runCatching { body[name]?.jsonPrimitive }.getOrNull()
        try {
            when (what) {
                "temp" -> {
                    val t = field("temp")?.intOrNull ?: return text(400, "temp required")
                    if (t !in Dimplex.MIN_TEMP..Dimplex.MAX_TEMP)
                        return text(400, "temp must be ${Dimplex.MIN_TEMP}-${Dimplex.MAX_TEMP}")
                    app.controller.setTemp(h, t)
                }
                "mode" -> {
                    val m = field("mode")?.content?.trim()?.lowercase()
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
            return text(502, e.message ?: "ble error")
        }
        return jsonResponse(statusJson())
    }

    private fun readingDto(r: Reading, rssi: Int?) =
        ReadingDto(r.ts / 1000, modeString(r), r.setpoint, r.roomTemp, r.heating, r.watts, rssi)

    /** mode strings match cli/hub.py: "off" is the off-schedule detected while in Timer. */
    private fun modeString(r: Reading): String = when {
        r.off -> "off"
        r.mode == null -> "?"
        else -> Dimplex.modeName(r.mode).lowercase()
    }

    private fun hubName(): String = Build.MODEL?.takeIf { it.isNotBlank() } ?: "android"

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
        500 -> "Internal Server Error"
        502 -> "Bad Gateway"
        else -> "Error"
    }

    companion object {
        const val TAG = "DimplexHub"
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


/** The page served at "/", copied from PAGE in cli/hub.py (plus the ?token pass-through). */
private val PAGE = """<!doctype html><html><head><meta name=viewport content="width=device-width,initial-scale=1">
<title>Heaters</title><style>
body{font-family:system-ui,sans-serif;margin:0;padding:12px;background:#f4f4f2;color:#222}
@media(prefers-color-scheme:dark){body{background:#151515;color:#eee}.c{background:#232323!important}}
.c{background:#fff;border-radius:12px;padding:14px;margin-bottom:12px}
h2{margin:0 0 4px;font-size:1.2em}.big{font-size:2.2em;font-weight:600}.m{opacity:.7;font-size:.9em}
button{font-size:1em;padding:8px 12px;margin:4px 4px 0 0;border-radius:8px;border:1px solid #888;background:none;color:inherit}
button.on{background:#2b6cb0;color:#fff;border-color:#2b6cb0}.err{color:#c53030}</style></head><body>
<div id=h></div><p class=m id=u></p><script>
const TK=new URLSearchParams(location.search).get('token');
const A=u=>TK?u+(u.includes('?')?'&':'?')+'token='+encodeURIComponent(TK):u;
const M={1:'timer',2:'manual',3:'eco',4:'frost'};
async function post(l,p,b){await fetch(A(`/api/heater/${'$'}{encodeURIComponent(l)}/${'$'}{p}`),{method:'POST',body:JSON.stringify(b||{})});load()}
async function load(){const s=await (await fetch(A('/api/status'))).json();
document.getElementById('h').innerHTML=s.heaters.map(x=>{const r=x.reading||{};const mode=r.mode||'?';
const btn=(m,t)=>`<button class="${'$'}{mode==m?'on':''}" onclick="post('${'$'}{x.label}','mode',{mode:'${'$'}{m}'})">${'$'}{t}</button>`;
return `<div class=c><h2>${'$'}{x.label}</h2>
<div class=big>${'$'}{r.room!=null?r.room.toFixed(1)+'°C':'–'}</div>
<div class=m>avg 24h ${'$'}{x.avg24!=null?x.avg24.toFixed(1)+'°C':'–'} · ${'$'}{mode=='off'?'Off':'target '+(r.target??'?')+'°C · '+mode}
${'$'}{r.heating?' · <b>heating</b> ~'+(r.watts||0)+' W':''}</div>
<div class=m>${'$'}{x.age!=null?'updated '+Math.round(x.age/60)+' min ago':''} ${'$'}{x.error?'<span class=err>'+x.error+'</span>':''}</div>
<button onclick="post('${'$'}{x.label}','temp',{temp:${'$'}{(r.target||18)}-1})">−</button>
<button onclick="post('${'$'}{x.label}','temp',{temp:${'$'}{(r.target||18)}+1})">+</button>
${'$'}{btn('manual','Manual')}${'$'}{btn('eco','Eco')}${'$'}{btn('frost','Frost')}${'$'}{btn('off','Off')}
<button onclick="post('${'$'}{x.label}','refresh')">↻</button></div>`}).join('');
document.getElementById('u').textContent='hub '+s.hub+' · polled every '+s.interval+'s'}
load();setInterval(load,15000)</script></body></html>"""
