package com.mohit.dimplex.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import com.mohit.dimplex.hub.CommandDto
import com.mohit.dimplex.hub.EventDto
import com.mohit.dimplex.hub.HeaterStatusDto
import com.mohit.dimplex.hub.HistoryDto
import com.mohit.dimplex.hub.HubDto
import com.mohit.dimplex.hub.HubsDto
import com.mohit.dimplex.hub.ReadingDto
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 * GET /api/status is polled every [POLL_MS] while the app is visible. While the hub is unreachable
 * the retry interval backs off to [MAX_RETRY_MS] but never gives up, and a
 * [ConnectivityManager.NetworkCallback] (default network + VPN transport) makes recovery immediate:
 * as soon as Wi-Fi or the Tailscale tunnel is back the status and hubs are re-fetched instead of
 * waiting for the next tick. Failure keeps the last data (marked stale) and flips [connection]
 * offline so the UI can say "Hub unreachable".
 */
class RemoteRepository(context: Context, private val settings: Settings) : HeaterSource {
    private val ctx = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _heaters = MutableStateFlow<List<HeaterView>>(emptyList())
    override val heaters: StateFlow<List<HeaterView>> = _heaters
    private val _connection = MutableStateFlow(ConnectionState(online = false))
    override val connection: StateFlow<ConnectionState> = _connection
    private val _commands = MutableStateFlow<Map<String, CommandUi>>(emptyMap())
    override val commands: StateFlow<Map<String, CommandUi>> = _commands
    private val _hubs = MutableStateFlow<List<HubDto>>(emptyList())
    /** Every hub the owner knows about (GET /api/hubs), newest snapshot. */
    val hubs: StateFlow<List<HubDto>> = _hubs
    override val isRemote = true
    private var job: Job? = null
    private var debounceJob: Job? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    /** One poll at a time: the loop and the network callback must not interleave. */
    private val pollLock = Mutex()

    /** Current retry interval while offline; 0 means "online, use [POLL_MS]". */
    private var backoffMs = 0L

    override fun start() {
        if (job?.isActive == true) return
        backoffMs = 0L
        registerNetworkWatch()
        job = scope.launch {
            var tick = 0
            while (isActive) {
                refreshStatus()
                if (tick % 2 == 0) refreshHubs()
                tick++
                delay(nextDelay())
            }
        }
    }

    override fun stop() {
        job?.cancel()
        job = null
        debounceJob?.cancel()
        debounceJob = null
        unregisterNetworkWatch()
    }

    /**
     * Refresh now without waiting for the next tick (app came to the foreground, remote mode was
     * switched on, pull to refresh). Starts polling when it was not running yet.
     */
    fun kick() {
        backoffMs = 0L
        if (job?.isActive != true) {
            start()
            return
        }
        scheduleRefresh()
    }

    /** Debounced immediate refresh: a network change fires several callbacks in a row. */
    private fun scheduleRefresh() {
        if (job?.isActive != true) return
        backoffMs = 0L
        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(NETWORK_DEBOUNCE_MS)
            refreshStatus()
            refreshHubs()
        }
    }

    /** Online: steady [POLL_MS]. Offline: 2 s, 4 s, 8 s, then [MAX_RETRY_MS] forever. */
    private fun nextDelay(): Long {
        if (_connection.value.online) {
            backoffMs = 0L
            return POLL_MS
        }
        backoffMs = if (backoffMs <= 0L) FIRST_RETRY_MS else (backoffMs * 2).coerceAtMost(MAX_RETRY_MS)
        return backoffMs
    }

    /**
     * Watch the network while polling: a new default network, a VPN (Tailscale) coming up or any
     * capability change triggers an immediate refresh, so coming out of a tunnel drop does not mean
     * waiting out the poll interval.
     */
    private fun registerNetworkWatch() {
        if (netCallback != null) return
        val cm = runCatching { ctx.getSystemService(ConnectivityManager::class.java) }.getOrNull() ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = scheduleRefresh()
            override fun onLost(network: Network) = scheduleRefresh()
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = scheduleRefresh()
        }
        val onDefault = runCatching { cm.registerDefaultNetworkCallback(cb) }.isSuccess
        val onVpn = runCatching {
            cm.registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_VPN).build(), cb,
            )
        }.isSuccess
        if (onDefault || onVpn) netCallback = cb
    }

    private fun unregisterNetworkWatch() {
        val cb = netCallback ?: return
        netCallback = null
        runCatching { ctx.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
    }

    /** One GET /api/status; on failure the previous heaters stay, flagged stale. */
    suspend fun refreshStatus() {
        pollLock.withLock {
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
                succeed(dto.hub)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e.message ?: e.javaClass.simpleName)
            }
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

    /** GET /api/logs — the hub's event log, newest first, as the server returns it. */
    suspend fun logs(category: String?, limit: Int = 300, heater: String? = null): List<EventDto> = withContext(Dispatchers.IO) {
        val path = buildString {
            append("/api/logs?limit=").append(limit)
            if (!category.isNullOrBlank()) append("&category=").append(URLEncoder.encode(category, "UTF-8").replace("+", "%20"))
            if (!heater.isNullOrBlank()) append("&heater=").append(URLEncoder.encode(heater, "UTF-8").replace("+", "%20"))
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
        val path = "/api/history?heater=" + URLEncoder.encode(key, "UTF-8").replace("+", "%20") + "&hours=" + hours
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

    /**
     * POST /api/heater/<label>/<what>. The hub answers 202 immediately and does the Bluetooth work
     * in the background, so poll GET /api/commands/<id> and publish the progress in [commands].
     * A hub that still answers with the final status (older version) is understood as well.
     */
    private suspend fun command(key: String, what: String, body: String) = withContext(Dispatchers.IO) {
        val base = settings.remoteBaseUrl()
        val path = "/api/heater/" + URLEncoder.encode(key, "UTF-8").replace("+", "%20") + "/" + what
        val reply = request(base, "POST", path, body, settings.remoteToken)
        if (reply.status !in 200..299) throw IOException(message(reply))
        val dto = runCatching { peerJson.decodeFromString(CommandDto.serializer(), reply.body) }.getOrNull()
        if (dto == null) {
            runCatching { peerJson.decodeFromString(StatusDto.serializer(), reply.body) }.getOrNull()?.let { adopt(it) }
            return@withContext
        }
        _commands.update { it + (key to commandUi(dto)) }
        awaitCommand(base, key, dto.commandId)
    }

    /** Poll one command every [COMMAND_POLL_MS] until it is done or failed (or [COMMAND_TIMEOUT_MS]). */
    private suspend fun awaitCommand(base: String, key: String, id: String) {
        val deadline = System.currentTimeMillis() + COMMAND_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val dto = runCatching {
                peerJson.decodeFromString(
                    CommandDto.serializer(),
                    get(base, "/api/commands/" + URLEncoder.encode(id, "UTF-8"), settings.remoteToken),
                )
            }.getOrNull()
            if (dto != null) {
                _commands.update { it + (key to commandUi(dto)) }
                if (dto.done) {
                    // Adopt the read-back the hub saw; fall back to a full status refresh.
                    val reading = dto.reading
                    if (reading != null) adoptReading(key, reading) else refreshStatus()
                    _commands.update { it - key }
                    return
                }
                if (dto.failed) return
            }
            delay(COMMAND_POLL_MS)
        }
        _commands.update { m ->
            val c = m[key] ?: return@update m
            m + (key to c.copy(
                done = false,
                failed = true,
                error = "no answer from the hub after ${COMMAND_TIMEOUT_MS / 1000}s",
            ))
        }
    }

    /** Apply the reading a finished command returned, without another round trip. */
    private fun adoptReading(key: String, r: ReadingDto) {
        _heaters.update { list ->
            list.map { v ->
                if (v.key != key && !v.label.equals(key, true)) return@map v
                v.copy(
                    roomTemp = r.room ?: v.roomTemp,
                    setpoint = r.target ?: v.setpoint,
                    mode = if (r.mode.isBlank()) v.mode else r.mode,
                    heating = r.heating ?: v.heating,
                    watts = r.watts ?: v.watts,
                    ts = if (r.ts > 0) r.ts * 1000L else v.ts,
                    stale = false,
                    error = null,
                )
            }
        }
    }

    /** Adopt a whole status snapshot (POST replies from hubs that have no command tracker). */
    private fun adopt(dto: StatusDto) {
        _heaters.value = dto.heaters.map { view(it) }
        succeed(dto.hub)
    }

    private fun succeed(hubName: String?) {
        val now = System.currentTimeMillis()
        _connection.update { c ->
            c.copy(
                online = true,
                lastOkTs = now,
                lastError = null,
                offlineSince = null,
                // Only a real recovery counts: the very first connection is not a "reconnect".
                reconnectedAt = if (!c.online && c.offlineSince != null) now else c.reconnectedAt,
                hubName = hubName?.takeIf { it.isNotBlank() } ?: c.hubName,
            )
        }
    }

    private fun fail(message: String) {
        // Keep the last data on screen, clearly marked as old.
        val now = System.currentTimeMillis()
        _heaters.update { list -> list.map { it.copy(stale = true) } }
        _connection.update { c ->
            c.copy(online = false, lastError = message, offlineSince = c.offlineSince ?: now, reconnectedAt = null)
        }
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

    /** The hub's own error text when it sent one, else just the HTTP status. */
    private fun message(reply: Reply): String {
        val text = reply.body.trim()
        return if (text.isEmpty()) "HTTP ${reply.status}" else "HTTP ${reply.status}: ${text.take(300)}"
    }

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

        /** Poll interval while the hub answers. */
        const val POLL_MS = 10_000L

        /** First retry after a failure; doubles up to [MAX_RETRY_MS]. */
        private const val FIRST_RETRY_MS = 2_000L
        private const val MAX_RETRY_MS = 15_000L

        /** A network change fires several callbacks; one refresh after this delay is enough. */
        private const val NETWORK_DEBOUNCE_MS = 1_000L

        private const val TIMEOUT_MS = 4_000

        /** How often a running command is polled at GET /api/commands/<id>. */
        private const val COMMAND_POLL_MS = 700L

        /** Give up on a command after this long (the hub's own BLE work can take a minute). */
        private const val COMMAND_TIMEOUT_MS = 90_000L
    }
}
