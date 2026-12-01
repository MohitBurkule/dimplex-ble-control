package com.mohit.dimplex.hub

import android.content.Context
import android.util.Log
import com.mohit.dimplex.app
import com.mohit.dimplex.ble.Dimplex
import com.mohit.dimplex.data.Event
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
 * poll never overlap on a heater.
 *
 * Several hubs can share one home: each phone owns a subset of the heaters (see [HubRuntime]) and a hub
 * that does not own a heater proxies the owner's status and commands instead of touching its radio.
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
                HubLog.error(HubLog.HUB, "cannot bind port $port: ${e.message}")
                return@launch
            }
            socket = ss
            Log.i(TAG, "hub listening on 0.0.0.0:$port")
            HubLog.info(HubLog.HUB, "http server listening on 0.0.0.0:$port")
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
        val remote = runCatching { client.inetAddress?.hostAddress ?: "?" }.getOrDefault("?")
        val started = System.currentTimeMillis()
        try {
            client.use { s ->
                s.soTimeout = 20_000
                val req = readRequest(s.getInputStream()) ?: return@use
                val res = try {
                    routeNow(req, remote)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "${req.method} ${req.path} failed: ${e.message}")
                    HubLog.error(HubLog.HTTP, "${req.method} ${req.path} failed: ${e.message}")
                    text(500, "internal error: ${e.message}")
                }
                writeResponse(s.getOutputStream(), res)
                HubLog.info(
                    HubLog.HTTP,
                    "${req.method} ${req.path} -> ${res.status} ${System.currentTimeMillis() - started}ms from $remote",
                )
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

    private suspend fun routeNow(r: Request, remote: String): Response {
        if (r.path.startsWith("/api/") && !authorized(r)) return text(401, "unauthorized")
        return when {
            r.method == "GET" && (r.path == "/" || r.path == "/index.html") ->
                Response(200, "text/html; charset=utf-8", PAGE.toByteArray(StandardCharsets.UTF_8))
            r.method == "GET" && r.path == "/api/status" -> jsonResponse(statusJson(proxyOk(r)))
            r.method == "GET" && r.path == "/api/hub" -> jsonResponse(json.encodeToString(HubDto.serializer(), app.hub.hubDto()))
            r.method == "GET" && r.path == "/api/hubs" -> jsonResponse(json.encodeToString(HubsDto.serializer(), app.hub.hubs()))
            r.method == "GET" && r.path == "/api/history" -> history(r.query)
            r.method == "GET" && r.path == "/api/logs" -> logs(r.query)
            r.method == "GET" && r.path == "/api/telemetry" -> telemetry(r.query)
            r.method == "POST" && r.path.startsWith("/api/heater/") -> act(r, remote)
            else -> text(404, "not found")
        }
    }

    private fun authorized(r: Request): Boolean {
        if (token.isEmpty()) return true
        val auth = r.headers["authorization"]
        if (auth != null && auth.equals("Bearer $token", ignoreCase = true)) return true
        return r.query["token"] == token
    }

    /** A request relayed by another hub is answered from local data only (no proxying further). */
    private fun proxyOk(r: Request): Boolean = r.headers["x-dimplex-proxy"] == null

    private suspend fun statusJson(proxyOk: Boolean = true): String =
        json.encodeToString(StatusDto.serializer(), app.hub.mergedStatus(proxyOk))

    private suspend fun history(q: Map<String, String>): Response {
        val label = q["heater"] ?: ""
        val h = app.heaters.byLabel(label) ?: return text(404, "unknown heater $label")
        val hours = q["hours"]?.toDoubleOrNull() ?: 24.0
        val since = System.currentTimeMillis() - (hours * 3_600_000.0).toLong()
        val readings = app.db.readings().since(h.id, since, q["hubId"]?.takeIf { it.isNotBlank() })
        val rssi = app.db.rssi().since(h.id, since)
        val rows = readings.map { r ->
            val near = rssi.minByOrNull { kotlin.math.abs(it.ts - r.ts) }
            HistoryDto(
                ts = r.ts / 1000,
                mode = modeString(r),
                target = r.setpoint,
                room = r.roomTemp,
                heating = r.heating,
                rssi = near?.rssi,
                hubId = r.hubId,
            )
        }
        return jsonResponse(json.encodeToString(ListSerializer(HistoryDto.serializer()), rows))
    }

    /** GET /api/logs?since=<unix>&level=&category=&limit=500 */
    private suspend fun logs(q: Map<String, String>): Response {
        val since = sinceMs(q["since"])
        val level = q["level"]?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        val category = q["category"]?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        val limit = (q["limit"]?.toIntOrNull() ?: 500).coerceIn(1, 2_000)
        val rows = app.db.events().query(since, level, category, null, limit)
        return jsonResponse(json.encodeToString(ListSerializer(EventDto.serializer()), rows.map { eventDto(it) }))
    }

    /** GET /api/telemetry?hours=24 */
    private suspend fun telemetry(q: Map<String, String>): Response {
        val hours = (q["hours"]?.toIntOrNull() ?: 24).coerceIn(1, 24 * 30)
        val since = System.currentTimeMillis() - hours * 3_600_000L
        val rows = app.db.telemetry().since(since)
        return jsonResponse(json.encodeToString(ListSerializer(TelemetryDto.serializer()), rows.map { telemetryDto(it) }))
    }

    /** Unix seconds or milliseconds; default = last 24 hours. */
    private fun sinceMs(v: String?): Long {
        val n = v?.toLongOrNull() ?: return System.currentTimeMillis() - 24 * 3_600_000L
        return if (n > 1_000_000_000_000L) n else n * 1000L
    }

    private suspend fun act(r: Request, remote: String): Response {
        val rest = r.path.removePrefix("/api/heater/")
        val slash = rest.indexOf('/')
        if (slash <= 0) return text(404, "not found")
        val label = decode(rest.substring(0, slash))
        val what = rest.substring(slash + 1)
        val h = app.heaters.byLabel(label) ?: return text(404, "unknown heater $label")
        val raw = String(r.body, StandardCharsets.UTF_8)
        val body = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrDefault(JsonObject(emptyMap()))
        fun field(name: String): JsonPrimitive? = runCatching { body[name]?.jsonPrimitive }.getOrNull()

        // Another hub owns this heater: forward, never touch the radio here.
        val owner = app.hub.ownerOf(label)
        if (owner != null && owner.url != null) {
            val reply = app.hub.forward(label, what, raw)
                ?: return text(502, "owner hub ${owner.hubName} unreachable")
            HubLog.info(HubLog.COMMAND, "$remote $what $label -> ${reply.status} forwarded to ${owner.hubName}", label)
            return Response(reply.status, "application/json", reply.body.toByteArray(StandardCharsets.UTF_8))
        }
        try {
            when (what) {
                "temp" -> {
                    val t = field("temp")?.intOrNull ?: return text(400, "temp required")
                    if (t !in Dimplex.MIN_TEMP..Dimplex.MAX_TEMP)
                        return text(400, "temp must be ${Dimplex.MIN_TEMP}-${Dimplex.MAX_TEMP}")
                    app.controller.setTemp(h, t)
                    HubLog.info(HubLog.COMMAND, "$remote temp $label -> $t", label)
                }
                "mode" -> {
                    val m = field("mode")?.content?.trim()?.lowercase()
                    when (m) {
                        "off" -> { app.controller.off(h); HubLog.info(HubLog.COMMAND, "$remote mode $label -> off", label) }
                        "timer", "manual", "eco", "frost" -> {
                            app.controller.setMode(h, Dimplex.modeFromName(m)!!)
                            HubLog.info(HubLog.COMMAND, "$remote mode $label -> $m", label)
                        }
                        else -> return text(400, "mode must be one of timer, manual, eco, frost, off")
                    }
                }
                "refresh" -> { app.controller.poll(h); HubLog.info(HubLog.COMMAND, "$remote refresh $label -> ok", label) }
                else -> return text(404, "not found")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            HubLog.error(HubLog.COMMAND, "$remote $what $label failed: ${e.message}", label)
            return text(502, e.message ?: "ble error")
        }
        return jsonResponse(statusJson(proxyOk(r)))
    }

    private fun eventDto(e: Event) = EventDto(
        ts = e.ts,
        hubId = e.hubId,
        level = e.level,
        category = e.category,
        heater = e.heater,
        message = e.message,
    )

    private fun telemetryDto(t: com.mohit.dimplex.data.TelemetrySample) = TelemetryDto(
        ts = t.ts,
        hubId = t.hubId,
        batteryPct = t.batteryPct,
        charging = t.charging,
        wifiRssi = t.wifiRssi,
        linkMbps = t.linkMbps,
        tailscaleUp = t.tailscaleUp,
        freeMb = t.freeMb,
    )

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
button.on{background:#2b6cb0;color:#fff;border-color:#2b6cb0}.err{color:#c53030}
select{font-size:1em;padding:4px;border-radius:8px;background:none;color:inherit;border:1px solid #888}</style></head><body>
<div id=hubs></div>
<div id=h></div>
<div class=c><h2>Logs</h2>
<select id=cat onchange=loadLogs()><option value="">all categories</option><option>BLE</option><option>HTTP</option>
<option>COMMAND</option><option>HUB</option><option>TELEMETRY</option><option>PEER</option></select>
<div id=logs></div></div>
<p class=m id=u></p><script>
const TK=new URLSearchParams(location.search).get('token');
const A=u=>TK?u+(u.includes('?')?'&':'?')+'token='+encodeURIComponent(TK):u;
const esc=s=>String(s).replace(/[&<>"]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]));
const ago=s=>s<90?Math.round(s)+'s':s<5400?Math.round(s/60)+' min':Math.round(s/3600)+' h';
async function post(l,p,b){await fetch(A(`/api/heater/${'$'}{encodeURIComponent(l)}/${'$'}{p}`),{method:'POST',body:JSON.stringify(b||{})});load();loadHubs()}
async function load(){const s=await (await fetch(A('/api/status'))).json();
document.getElementById('h').innerHTML=(s.heaters||[]).map(x=>{const r=x.reading||{};const mode=r.mode||'?';
const btn=(m,t)=>`<button class="${'$'}{mode==m?'on':''}" onclick="post('${'$'}{x.label}','mode',{mode:'${'$'}{m}'})">${'$'}{t}</button>`;
return `<div class=c><h2>${'$'}{x.label}</h2>
<div class=big>${'$'}{r.room!=null?r.room.toFixed(1)+'°C':'–'}</div>
<div class=m>avg 24h ${'$'}{x.avg24!=null?x.avg24.toFixed(1)+'°C':'–'} · ${'$'}{mode=='off'?'Off':'target '+(r.target??'?')+'°C · '+mode}
${'$'}{r.heating?' · <b>heating</b> ~'+(r.watts||0)+' W':''}</div>
<div class=m>${'$'}{x.age!=null?'updated '+Math.round(x.age/60)+' min ago':''}
${'$'}{x.ownerHubName?' · hub '+esc(x.ownerHubName):''}${'$'}{x.stale?' · <span class=err>stale</span>':''}
${'$'}{x.error?' · <span class=err>'+esc(x.error)+'</span>':''}</div>
<button onclick="post('${'$'}{x.label}','temp',{temp:${'$'}{(r.target||18)}-1})">−</button>
<button onclick="post('${'$'}{x.label}','temp',{temp:${'$'}{(r.target||18)}+1})">+</button>
${'$'}{btn('manual','Manual')}${'$'}{btn('eco','Eco')}${'$'}{btn('frost','Frost')}${'$'}{btn('off','Off')}
<button onclick="post('${'$'}{x.label}','refresh')">↻</button></div>`}).join('');
document.getElementById('u').textContent='hub '+s.hub+' · polled every '+s.interval+'s'}
async function loadHubs(){
try{const d=await (await fetch(A('/api/hubs'))).json();
document.getElementById('hubs').innerHTML=(d.hubs||[]).map(h=>{const b=h.battery||{},w=h.wifi||{},n=h.network||{},m=h.memory||{};
const hs=(h.heaters||[]).map(x=>`<div class=m>${'$'}{esc(x.label)}: ${'$'}{x.ownedByThisHub?'<b>owns</b>':'peer'} · ok ${'$'}{x.okCount} / fail ${'$'}{x.failCount}${'$'}{x.rssi!=null?' · '+x.rssi+' dBm':''}${'$'}{x.consecutiveFailures>0?' · '+x.consecutiveFailures+' failing':''}${'$'}{x.lastError?' · <span class=err>'+esc(x.lastError)+'</span>':''}</div>`).join('');
return `<div class=c><h2>Hub status · ${'$'}{esc(h.hubName)}</h2>
<div class=m>Battery ${'$'}{b.percent!=null?b.percent+'%':'?'}${'$'}{b.charging?' (charging)':''}${'$'}{b.plugged&&b.plugged!=='none'?' · '+b.plugged:''}${'$'}{b.tempC!=null?' · '+b.tempC.toFixed(1)+'°C':''}${'$'}{b.health?' · '+b.health:''}</div>
<div class=m>Wi-Fi ${'$'}{w.connected?'connected':'down'}${'$'}{w.ssid?' · '+esc(w.ssid):''}${'$'}{w.rssiDbm!=null?' · '+w.rssiDbm+' dBm':''}${'$'}{w.linkMbps!=null?' · '+w.linkMbps+' Mbit/s':''}${'$'}{w.ip?' · '+w.ip:''}</div>
<div class=m>Tailscale ${'$'}{n.tailscaleUp?'up '+(n.tailscaleIp||''):'down'} · v${'$'}{esc(h.appVersion)} · up ${'$'}{ago(h.uptimeSec)} · RAM ${'$'}{m.freeMb}/${'$'}{m.totalMb} MB</div>
${'$'}{hs}</div>`}).join('')}
catch(e){document.getElementById('hubs').innerHTML='<div class=c><span class=err>hub status unavailable</span></div>'}}
async function loadLogs(){const c=document.getElementById('cat').value;
try{const d=await (await fetch(A('/api/logs?limit=100'+(c?'&category='+encodeURIComponent(c):'')))).json();
document.getElementById('logs').innerHTML=d.map(e=>`<div class=m>${'$'}{new Date(e.ts).toLocaleTimeString()} <b>${'$'}{e.category}</b>${'$'}{e.level!=='INFO'?' <span class=err>'+e.level+'</span>':''}${'$'}{e.heater?' ['+esc(e.heater)+']':''} ${'$'}{esc(e.message)}</div>`).join('')||'<div class=m>nothing yet</div>'}
catch(e){document.getElementById('logs').innerHTML='<span class=err>logs unavailable</span>'}}
load();loadHubs();loadLogs();
setInterval(load,15000);setInterval(loadHubs,30000);setInterval(loadLogs,60000)</script></body></html>"""
