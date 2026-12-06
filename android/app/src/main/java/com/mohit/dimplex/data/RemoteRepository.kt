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
import com.mohit.dimplex.hub.HubLog
import com.mohit.dimplex.hub.HubsDto
import com.mohit.dimplex.hub.ReadingDto
import com.mohit.dimplex.hub.StatusDto
import com.mohit.dimplex.hub.peerJson
import com.mohit.dimplex.trace.Trace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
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
import java.util.concurrent.ConcurrentHashMap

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

    /** The phone's own copy of the hub's history, so charts work while the hub is unreachable. */
    private val cache = RemoteCache(ctx)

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

    /** heater label -> epoch ms of the last successful hub history sync (the "synced HH:MM" line). */
    private val lastSync = ConcurrentHashMap<String, Long>()

    /** Background backfill: one coroutine, one pass at a time, at most one pass a minute. */
    private var backfillJob: Job? = null
    private val backfillLock = Mutex()

    @Volatile
    private var lastBackfillTs = 0L

    /** Heaters whose empty cache was already filled once this session, so it is not re-fetched. */
    private val backfillAttemptedEmpty = mutableSetOf<String>()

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
        // Remote mode switched on: fill the gaps in the cache straight away.
        requestBackfill()
    }

    override fun stop() {
        job?.cancel()
        job = null
        debounceJob?.cancel()
        debounceJob = null
        backfillJob?.cancel()
        backfillJob = null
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
        requestBackfill()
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
            override fun onAvailable(network: Network) {
                Trace.event("net.callback", "what" to "available", "src" to "remote", "network" to network.toString())
                scheduleRefresh()
            }
            override fun onLost(network: Network) {
                Trace.event("net.callback", "what" to "lost", "src" to "remote", "network" to network.toString())
                scheduleRefresh()
            }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                Trace.event(
                    "net.callback", "what" to "capabilities", "src" to "remote",
                    "vpn" to caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                )
                scheduleRefresh()
            }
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
    suspend fun refreshStatus() = Trace.span("remote.poll", "url" to settings.remoteBaseUrl()) {
        pollLock.withLock {
            val base = settings.remoteBaseUrl()
            if (base.isEmpty()) {
                fail("No hub address configured")
                return@withLock
            }
            try {
                val dto = withContext(Dispatchers.IO) {
                    peerJson.decodeFromString(StatusDto.serializer(), get(base, "/api/status", settings.remoteToken))
                }
                _heaters.value = dto.heaters.map { view(it) }
                publishHeaters()
                succeed(dto)
                // Every live reading also goes into the cache, so a later outage still has the newest
                // points (the primary key on (heater, ts, hubId) de-duplicates repeats).
                withContext(Dispatchers.IO) { cacheStatus(dto) }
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
        Trace.event("remote.hubs.poll", "url" to base)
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

    /**
     * History for one range: cached points first (instant, and it works while the hub is offline),
     * then the same range fetched from the hub, upserted into the cache and returned from there —
     * so the answer is the cache merged with everything the hub has, which retroactively fills the
     * points this phone never saw.
     */
    override fun historyFlow(key: String, hours: Int): Flow<HistoryResult> = flow {
        val since = rangeStartSec(hours)
        val cached = withContext(Dispatchers.IO) { cache.range(key, since) }
        if (cached.isNotEmpty()) {
            emit(
                HistoryResult(
                    points = cached.map { it.historyPoint() },
                    cachedOnly = false,
                    cachedCount = cached.size,
                    syncedTs = lastSync[key],
                ),
            )
        }
        val merged = withContext(Dispatchers.IO) { fetchIntoCache(key, hours) }
        val points = (merged ?: cached).map { it.historyPoint() }
        emit(
            HistoryResult(
                points = points,
                cachedOnly = merged == null,
                cachedCount = points.size,
                syncedTs = lastSync[key],
            ),
        )
    }

    override suspend fun history(key: String, hours: Int): List<HistoryPoint> = withContext(Dispatchers.IO) {
        val since = rangeStartSec(hours)
        val merged = fetchIntoCache(key, hours) ?: cache.range(key, since)
        merged.map { it.historyPoint() }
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

    // ---- history cache and backfill -----------------------------------------------------------

    /** Unix seconds at the start of a [hours] range ending now. */
    private fun rangeStartSec(hours: Int): Long =
        System.currentTimeMillis() / 1000L - hours.coerceAtLeast(1) * 3_600L

    /** GET /api/history for one heater; the rows are already unix seconds. */
    private fun fetchHistory(key: String, hours: Int): List<CachePoint> {
        Trace.event("remote.history", "heater" to key, "hours" to hours)
        val path = "/api/history?heater=" + URLEncoder.encode(key, "UTF-8").replace("+", "%20") +
            "&hours=" + hours.coerceAtMost(MAX_HISTORY_HOURS)
        val body = get(settings.remoteBaseUrl(), path, settings.remoteToken, HISTORY_TIMEOUT_MS)
        val hubId = _hubs.value.firstOrNull()?.hubId?.takeIf { it.isNotBlank() } ?: DEFAULT_HUB_ID
        return peerJson.decodeFromString(ListSerializer(HistoryDto.serializer()), body)
            .map { it.cachePoint(hubId) }
    }

    /**
     * Fetch the range, store everything the hub has (which fills the gaps the cache lacks) and
     * return the merged cache for that range. Null when the hub could not be reached.
     */
    private fun fetchIntoCache(key: String, hours: Int): List<CachePoint>? {
        if (settings.remoteBaseUrl().isEmpty()) return null
        val points = runCatching { fetchHistory(key, hours) }.getOrElse { e ->
            if (e is CancellationException) throw e
            Log.w(TAG, "history $key unavailable: ${e.message}")
            return null
        }
        cache.upsert(key, points)
        cache.prune()
        lastSync[key] = System.currentTimeMillis()
        return cache.range(key, rangeStartSec(hours))
    }

    /** Append the readings of a status poll into the cache (dedupe by (heater, ts, hubId)). */
    private fun cacheStatus(dto: StatusDto) {
        val fallback = _hubs.value.firstOrNull()?.hubId?.takeIf { it.isNotBlank() } ?: DEFAULT_HUB_ID
        val rows = dto.heaters
            .mapNotNull { h -> h.reading?.takeIf { it.ts > 0L }?.let { h.label to it } }
            .groupBy({ it.first }, { it.second })
        for ((label, readings) in rows) {
            cache.upsert(
                label,
                readings.map { r ->
                    CachePoint(
                        ts = r.ts,
                        room = r.room,
                        target = r.target,
                        mode = r.mode,
                        heating = r.heating,
                        rssi = r.rssi,
                        hubId = r.hubId?.takeIf { it.isNotBlank() } ?: fallback,
                    )
                },
            )
        }
    }

    /** Start the 10-minute backfill loop (once) and run a pass now. */
    private fun requestBackfill() {
        if (backfillJob?.isActive != true) {
            backfillJob = scope.launch {
                while (isActive) {
                    if (_connection.value.online) runCatching { backfillPass() }.onFailure { Log.w(TAG, "backfill: ${it.message}") }
                    delay(if (_connection.value.online) BACKFILL_EVERY_MS else BACKFILL_RETRY_MS)
                }
            }
        }
        scope.launch { runCatching { backfillPass() }.onFailure { Log.w(TAG, "backfill: ${it.message}") } }
    }

    /** At most one pass a minute: the network callback and the loop must not fetch twice. */
    private suspend fun backfillPass() = backfillLock.withLock {
        if (!_connection.value.online) return@withLock
        if (System.currentTimeMillis() - lastBackfillTs < BACKFILL_MIN_INTERVAL_MS) return@withLock
        lastBackfillTs = System.currentTimeMillis()
        backfill()
    }

    /**
     * Fill the cache for every known heater, one at a time, on IO: from the newest cached point (or
     * the whole 30-day window when the cache is empty), and back to the oldest hole in the last
     * 48 h when consecutive points are more than 30 min apart.
     */
    private suspend fun backfill() = withContext(Dispatchers.IO) {
        val backfillStart = System.nanoTime()
        val labels = _heaters.value.map { it.key }.distinct()
        if (labels.isEmpty()) return@withContext
        var refreshed = 0
        var failed = 0
        for (label in labels) {
            if (!_connection.value.online) break
            val nowSec = System.currentTimeMillis() / 1000L
            val newest = cache.newestTs(label)
            val fresh = newest == null && synchronized(backfillAttemptedEmpty) { label in backfillAttemptedEmpty }
            if (fresh) continue
            val gapFrom = cache.oldestGapTs(label, GAP_WINDOW_SEC, GAP_SEC)
            val hours = backfillHours(nowSec, newest, gapFrom)
            if (newest != null && gapFrom == null && hours <= 1) continue
            val points = runCatching { fetchHistory(label, hours) }.getOrElse { e ->
                if (e is CancellationException) throw e
                null
            }
            if (points == null) {
                failed++
                continue
            }
            if (newest == null) synchronized(backfillAttemptedEmpty) { backfillAttemptedEmpty.add(label) }
            cache.upsert(label, points)
            lastSync[label] = System.currentTimeMillis()
            refreshed++
        }
        cache.prune()
        HubLog.info(
            HubLog.HUB,
            "history backfill: $refreshed of ${labels.size} heater(s) refreshed, $failed unreachable",
        )
        Trace.event(
            "remote.backfill", "heaters" to labels.size, "refreshed" to refreshed,
            "failed" to failed, "ms" to Trace.millis(backfillStart),
        )
    }

    /** Hours to request so the range reaches the newest point and the oldest interior hole. */
    private fun backfillHours(nowSec: Long, newestSec: Long?, gapFromSec: Long?): Int {
        val fromNewest = if (newestSec == null) MAX_HISTORY_HOURS
        else (((nowSec - newestSec) + 3_599L) / 3_600L + 1L).toInt()
        val fromGap = gapFromSec?.let { (((nowSec - it) / 3_600L) + 1L).toInt() } ?: 1
        return maxOf(fromNewest, fromGap, 1).coerceAtMost(MAX_HISTORY_HOURS)
    }

    /**
     * POST /api/heater/<label>/<what>. The hub answers 202 immediately and does the Bluetooth work
     * in the background, so poll GET /api/commands/<id> and publish the progress in [commands].
     * A hub that still answers with the final status (older version) is understood as well.
     */
    private suspend fun command(key: String, what: String, body: String) = withContext(Dispatchers.IO) {
        Trace.event("remote.command", "heater" to key, "what" to what, "body" to body)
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
        publishCommands()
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
                publishCommands()
                if (dto.done) {
                    // Adopt the read-back the hub saw; fall back to a full status refresh.
                    val reading = dto.reading
                    if (reading != null) adoptReading(key, reading) else refreshStatus()
                    _commands.update { it - key }
                    publishCommands()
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
        succeed(dto)
    }

    private fun publishConnection() {
        val c = _connection.value
        Trace.state(
            "remote.connection",
            "online=" + c.online + " err=" + c.lastError + " hub=" + c.hubName +
                " offlineSince=" + c.offlineSince + " reconnectedAt=" + c.reconnectedAt +
                " interval=" + c.pollIntervalSec,
        )
    }

    private fun publishCommands() {
        val m = _commands.value
        Trace.state(
            "remote.commands",
            if (m.isEmpty()) "empty" else m.entries.joinToString("|") { (k, c) ->
                k + ":" + c.stage + if (c.failed) "(failed)" else ""
            },
        )
    }

    private fun publishHeaters() {
        Trace.state(
            "remote.heaters",
            "n=" + _heaters.value.size + " " + _heaters.value.joinToString("|") { v ->
                v.key + "(" + (v.roomTemp ?: "?") + "/" + (v.setpoint ?: "?") + "," + v.mode +
                    (if (v.stale) ",stale" else "") + (v.error?.let { ",err=" + it } ?: "") + ")"
            },
        )
    }

    private fun succeed(dto: StatusDto) {
        val now = System.currentTimeMillis()
        // Only a real recovery counts: the very first connection is not a "reconnect".
        val reconnected = !_connection.value.online && _connection.value.offlineSince != null
        _connection.update { c ->
            c.copy(
                online = true,
                lastOkTs = now,
                lastError = null,
                offlineSince = null,
                reconnectedAt = if (reconnected) now else c.reconnectedAt,
                hubName = dto.hub.takeIf { it.isNotBlank() } ?: c.hubName,
                pollIntervalSec = dto.interval.takeIf { it in 15..3600 } ?: c.pollIntervalSec,
            )
        }
        publishConnection()
        publishHeaters()
        // Back online after an outage (or the first connection of this session): retry heaters the
        // cache gave up on and fill the gap at once.
        if (reconnected || lastBackfillTs == 0L) {
            if (reconnected) synchronized(backfillAttemptedEmpty) { backfillAttemptedEmpty.clear() }
            requestBackfill()
        }
    }

    private fun fail(message: String) {
        // Keep the last data on screen, clearly marked as old.
        val now = System.currentTimeMillis()
        _heaters.update { list -> list.map { it.copy(stale = true) } }
        _connection.update { c ->
            c.copy(online = false, lastError = message, offlineSince = c.offlineSince ?: now, reconnectedAt = null)
        }
        Trace.event("remote.fail", "err" to message)
        publishConnection()
        publishHeaters()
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

    private fun get(base: String, path: String, token: String, timeoutMs: Int = TIMEOUT_MS): String {
        val reply = request(base, "GET", path, null, token, timeoutMs)
        if (reply.status !in 200..299) throw IOException(message(reply))
        return reply.body
    }

    /** Blocking call; always invoked on Dispatchers.IO with short timeouts. */
    private fun request(
        base: String,
        method: String,
        path: String,
        payload: String?,
        token: String,
        timeoutMs: Int = TIMEOUT_MS,
    ): Reply {
        if (base.isEmpty()) throw IOException("No remote hub address configured")
        var conn: HttpURLConnection? = null
        val started = System.nanoTime()
        try {
            val c = URL(base + path).openConnection() as HttpURLConnection
            conn = c
            c.requestMethod = method
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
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
            val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (Trace.enabled) {
                Trace.event(
                    "http.out", "method" to method, "path" to path, "status" to status,
                    "ms" to Trace.millis(started), "bytes" to body.length, "url" to base,
                )
            }
            return Reply(status, body)
        } catch (e: IOException) {
            Trace.event("http.out", "method" to method, "path" to path, "ms" to Trace.millis(started), "err" to Trace.describe(e), "url" to base)
            throw e
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    // Observability for the harness dump: which remote-mode loops are alive right now.
    fun debugJobs(): Map<String, Any?> = mapOf(
        "poll" to (job?.isActive == true),
        "debounce" to (debounceJob?.isActive == true),
        "backfill" to (backfillJob?.isActive == true),
        "networkCallback" to (netCallback != null),
        "backoffMs" to backoffMs,
        "lastBackfillTs" to lastBackfillTs,
        "lastSync" to lastSync.toMap(),
        "cachedLabels" to _heaters.value.map { it.key },
        "online" to _connection.value.online,
    )

    // Debug harness only: drop the phone's own history cache.
    fun clearCache() {
        cache.clear()
        lastSync.clear()
        synchronized(backfillAttemptedEmpty) { backfillAttemptedEmpty.clear() }
        lastBackfillTs = 0L
    }

    // Row counts of the phone's own history cache, per heater, over the whole retention window.
    fun cacheStats(): Map<String, Any?> {
        val since = System.currentTimeMillis() / 1000L - RemoteCache.RETENTION_DAYS * 86_400L
        val perHeater = _heaters.value.associate { v -> v.key to cache.count(v.key, since) }
        return mapOf("perHeater" to perHeater, "sinceSec" to since)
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

        /** A history range can be a few thousand points; give the hub 8 s to send it. */
        private const val HISTORY_TIMEOUT_MS = 8_000

        /** How often a running command is polled at GET /api/commands/<id>. */
        private const val COMMAND_POLL_MS = 700L

        /** Give up on a command after this long (the hub's own BLE work can take a minute). */
        private const val COMMAND_TIMEOUT_MS = 90_000L

        /** Backfill every 10 minutes while the hub answers, retry every 30 s while it does not. */
        private const val BACKFILL_EVERY_MS = 10 * 60_000L
        private const val BACKFILL_RETRY_MS = 30_000L

        /** Two backfill passes never run closer together than this. */
        private const val BACKFILL_MIN_INTERVAL_MS = 60_000L

        /** Oldest hole worth filling: gaps inside the last 48 h. */
        private const val GAP_WINDOW_SEC = 48L * 3_600L

        /** Consecutive cached points further apart than 30 min count as a hole. */
        private const val GAP_SEC = 30L * 60L

        /** The cache keeps 30 days; the hub caps a history answer below this too. */
        private const val MAX_HISTORY_HOURS = 720

        private const val DEFAULT_HUB_ID = "hub"
    }
}
