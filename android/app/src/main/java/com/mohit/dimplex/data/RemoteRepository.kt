package com.mohit.dimplex.data

import android.util.Log
import com.mohit.dimplex.hub.EventDto
import com.mohit.dimplex.hub.HeaterStatusDto
import com.mohit.dimplex.hub.HistoryDto
import com.mohit.dimplex.hub.HubDto
import com.mohit.dimplex.hub.HubsDto
import com.mohit.dimplex.hub.StatusDto
import com.mohit.dimplex.hub.peerJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Remote hub client: the everyday phone is away from home, so it reads and commands the heater hub
 * over Wi-Fi/Tailscale using the same JSON API a browser uses. No Bluetooth, no local polling, no
 * writes to the local database.
 *
 * GET /api/status is polled every [POLL_MS] while the app is visible; failure keeps the last data
 * (marked stale) and flips [connection] offline so the UI can say "Hub unreachable".
 */
class RemoteRepository(private val settings: Settings) : HeaterSource {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _heaters = MutableStateFlow<List<HeaterView>>(emptyList())
    override val heaters: StateFlow<List<HeaterView>> = _heaters
    private val _connection = MutableStateFlow(ConnectionState(online = false))
    override val connection: StateFlow<ConnectionState> = _connection
    private val _hubs = MutableStateFlow<List<HubDto>>(emptyList())
    /** Every hub the owner knows about (GET /api/hubs), newest snapshot. */
    val hubs: StateFlow<List<HubDto>> = _hubs
    override val isRemote = true
    private var job: Job? = null

    override fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            var tick = 0
            while (isActive) {
                refreshStatus()
                if (tick % 2 == 0) refreshHubs()
                tick++
                delay(POLL_MS)
            }
        }
    }

    override fun stop() {
        job?.cancel()
        job = null
    }

    /** One GET /api/status; on failure the previous heaters stay, flagged stale. */
    suspend fun refreshStatus() {
        val base = settings.remoteBaseUrl()
        if (base.isEmpty()) {
            fail("No hub address configured")
            return
        }
        try {
            val dto = withContext(Dispatchers.IO) {
                peerJson.decodeFromString(StatusDto.serializer(), get(base, "/api/status", settings.remoteToken))
            }
            _heaters.value = dto.heaters.map { view(it) }
            _connection.value = ConnectionState(online = true, lastOkTs = System.currentTimeMillis(), hubName = dto.hub)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(e.message ?: e.javaClass.simpleName)
        }
    }

    /** GET /api/hubs: battery, Wi-Fi, Tailscale and version of every hub in the home. */
    suspend fun refreshHubs() {
        val base = settings.remoteBaseUrl()
        if (base.isEmpty()) return
        try {
            _hubs.value = withContext(Dispatchers.IO) {
                peerJson.decodeFromString(HubsDto.serializer(), get(base, "/api/hubs", settings.remoteToken)).hubs
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "hubs unavailable: ${e.message}")
        }
    }

    /** GET /api/logs — the hub's event log, oldest first, as the server returns it. */
    suspend fun logs(category: String?, limit: Int = 300): List<EventDto> = withContext(Dispatchers.IO) {
        val path = buildString {
            append("/api/logs?limit=").append(limit)
            if (!category.isNullOrBlank()) append("&category=").append(URLEncoder.encode(category, "UTF-8"))
        }
        val body = get(settings.remoteBaseUrl(), path, settings.remoteToken)
        peerJson.decodeFromString(ListSerializer(EventDto.serializer()), body)
    }

    /**
     * Probe a hub before (or without) saving it: hub name, battery percent and heater count.
     * Throws IOException with the hub's or the network's message when it does not answer.
     */
    suspend fun test(url: String, token: String): String = withContext(Dispatchers.IO) {
        val base = normalizeHubUrl(url)
        if (base.isEmpty()) throw IOException("Enter the hub address first")
        val hub = peerJson.decodeFromString(HubDto.serializer(), get(base, "/api/hub", token))
        val status = peerJson.decodeFromString(StatusDto.serializer(), get(base, "/api/status", token))
        val battery = hub.battery?.percent?.let { "$it%" } ?: "?"
        val charging = if (hub.battery?.charging == true) " (charging)" else ""
        "${hub.hubName.ifBlank { base }} · battery $battery$charging · ${status.heaters.size} heaters"
    }

    override suspend fun pollAll() = refreshStatus()

    override suspend fun history(key: String, hours: Int): List<HistoryPoint> = withContext(Dispatchers.IO) {
        val path = "/api/history?heater=" + URLEncoder.encode(key, "UTF-8") + "&hours=" + hours
        peerJson.decodeFromString(ListSerializer(HistoryDto.serializer()), get(settings.remoteBaseUrl(), path, settings.remoteToken))
            .map { HistoryPoint(ts = it.ts * 1000L, room = it.room, target = it.target, heating = it.heating, rssi = it.rssi?.toDouble()) }
    }

    override suspend fun setTemp(key: String, temp: Int) {
        command(key, "temp", "{\"temp\":$temp}")
    }

    override suspend fun setMode(key: String, mode: String) {
        command(key, "mode", "{\"mode\":\"$mode\"}")
    }

    override suspend fun refresh(key: String) {
        command(key, "refresh", "{}")
    }

    /** POST /api/heater/<label>/<what>; the reply carries the refreshed status, which we adopt. */
    private suspend fun command(key: String, what: String, body: String) = withContext(Dispatchers.IO) {
        val base = settings.remoteBaseUrl()
        val path = "/api/heater/" + URLEncoder.encode(key, "UTF-8") + "/" + what
        val reply = request(base, "POST", path, body, settings.remoteToken)
        if (reply.status !in 200..299) throw IOException(message(reply))
        runCatching { peerJson.decodeFromString(StatusDto.serializer(), reply.body) }.getOrNull()?.let { dto ->
            _heaters.value = dto.heaters.map { view(it) }
            _connection.value = ConnectionState(online = true, lastOkTs = System.currentTimeMillis(), hubName = dto.hub)
        }
    }

    private fun fail(message: String) {
        // Keep the last data on screen, clearly marked as old.
        _heaters.update { list -> list.map { it.copy(stale = true) } }
        _connection.update { it.copy(online = false, lastError = message) }
    }

    private fun view(s: HeaterStatusDto): HeaterView {
        val r = s.reading
        return HeaterView(
            label = s.label,
            key = s.label,
            roomTemp = r?.room,
            setpoint = r?.target,
            mode = r?.mode ?: "?",
            heating = r?.heating,
            watts = r?.watts,
            ts = (r?.ts ?: 0L) * 1000L,
            stale = s.stale == true,
            error = s.error,
            owner = s.ownerHubName,
            avg = s.avg24,
            rssi = r?.rssi?.toDouble(),
        )
    }

    private class Reply(val status: Int, val body: String)

    private fun message(reply: Reply): String =
        reply.body.trim().ifEmpty { "HTTP " + reply.status }.take(300)

    private fun get(base: String, path: String, token: String): String {
        val reply = request(base, "GET", path, null, token)
        if (reply.status !in 200..299) throw IOException(message(reply))
        return reply.body
    }

    /** Blocking call; always invoked on Dispatchers.IO with short timeouts. */
    private fun request(base: String, method: String, path: String, payload: String?, token: String): Reply {
        if (base.isEmpty()) throw IOException("No remote hub address configured")
        var conn: HttpURLConnection? = null
        try {
            val c = URL(base + path).openConnection() as HttpURLConnection
            conn = c
            c.requestMethod = method
            c.connectTimeout = TIMEOUT_MS
            c.readTimeout = TIMEOUT_MS
            c.instanceFollowRedirects = false
            c.setRequestProperty("Accept", "application/json")
            if (token.isNotEmpty()) c.setRequestProperty("Authorization", "Bearer $token")
            if (payload != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            }
            val status = c.responseCode
            val stream: InputStream? = if (status in 200..299) c.inputStream else c.errorStream
            return Reply(status, stream?.bufferedReader()?.use { it.readText() } ?: "")
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    companion object {
        private const val TAG = "RemoteHub"
        const val POLL_MS = 15_000L
        private const val TIMEOUT_MS = 4_000
    }
}
