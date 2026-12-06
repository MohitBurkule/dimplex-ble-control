package com.mohit.dimplex.hub

import android.content.Context
import android.util.Log
import com.mohit.dimplex.app
import com.mohit.dimplex.data.HeaterConfig
import com.mohit.dimplex.data.TelemetrySample
import com.mohit.dimplex.trace.Trace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/** Who is allowed to open the BLE link to a heater. [url] is null for this phone. */
data class Owner(val hubId: String, val hubName: String, val url: String?)

/** A command this hub forwarded to [owner], plus the owner's own command for it. */
data class Forwarded(val owner: Owner, val command: CommandDto)

/** A change of the hub's Tailscale tunnel, reported by the 30 s watchdog in TrackerService. */
data class TailscaleFlip(val up: Boolean, val ts: Long)

/**
 * Multi-hub coordination.
 *
 * A heater accepts exactly one Bluetooth connection, so exactly one hub may poll it. Ownership is
 * decided here and shared with the rest of the app:
 *  - a manual override in settings (hub name or hub id) always wins;
 *  - otherwise the hub that last *heard* the heater best owns it: each hub publishes its strongest
 *    advertisement RSSI of the last 30 minutes in GET /api/hub and the strongest signal wins, ties
 *    broken by the lowest hub id;
 *  - if no peer has been reachable for more than 3 minutes this hub only claims heaters it can hear
 *    itself, and per-heater connection backoff keeps two partitioned hubs from hammering the same
 *    heater: with no peers it behaves like a single hub.
 *
 * Ownership is re-evaluated every 2 minutes. Network I/O happens on Dispatchers.IO and never while
 * [com.mohit.dimplex.ble.BleLock] is held.
 */
class HubRuntime(context: Context) {
    private val ctx = context.applicationContext
    private val app get() = ctx.app
    private val settings get() = app.settings

    private class Health(
        var lastPollTs: Long? = null,
        var lastOkTs: Long? = null,
        var lastErrorTs: Long? = null,
        var lastError: String? = null,
        var consecutiveFailures: Int = 0,
        var okCount: Long = 0,
        var failCount: Long = 0,
    )

    private data class PeerHub(val url: String, val dto: HubDto)
    private data class StatusView(val dto: StatusDto?, val stale: Boolean)

    /** heater id -> link health since process start. */
    private val health = ConcurrentHashMap<String, Health>()

    /** lowercase heater label -> owner. Read from the polling loop, written by the 2-minute pass. */
    @Volatile
    private var owners: Map<String, Owner> = emptyMap()

    @Volatile
    private var lastPeerOkMs = 0L

    @Volatile
    private var peersWereReachable = false

    private val lastStatusFailLog = ConcurrentHashMap<String, Long>()
    private val peerCache = ConcurrentHashMap<String, Pair<Long, HubDto>>()
    private val peerCacheLock = Mutex()
    private val statusCache = ConcurrentHashMap<String, Pair<Long, StatusDto>>()
    private val statusLock = Mutex()
    private var loops: Job? = null

    fun thisHub() = Owner(settings.hubId, settings.hubName, null)

    fun ownerOf(label: String): Owner? = owners[label.trim().lowercase()]

    /**
     * Who may answer for [label]: this hub when the heater is configured here, otherwise the peer
     * that has it configured (a hub's /api/status shows the merged heater list, so a remote client
     * may legitimately ask about a heater only a peer owns). Null when nobody in the home knows it.
     */
    suspend fun ownerFor(label: String): Owner? = withContext(Dispatchers.IO) {
        val l = label.trim()
        if (l.isEmpty()) return@withContext null
        val local = app.heaters.byLabel(l)
        if (local != null) return@withContext owners[local.label.lowercase()] ?: thisHub()
        owners[l.lowercase()]?.let { return@withContext it }
        val peer = peerHubs().firstOrNull { p -> p.dto.heaters.any { it.label.equals(l, true) } }
        peer?.let { return@withContext Owner(it.dto.hubId, it.dto.hubName, it.url) }
        null
    }

    /** True when this phone may open the BLE link to [label]. Unknown heaters default to yes. */
    fun isOwner(label: String): Boolean {
        if (!settings.hubEnabled) return true
        val o = ownerOf(label) ?: return true
        return o.url == null
    }

    fun start(scope: CoroutineScope) {
        if (loops?.isActive == true) return
        loops = scope.launch(Dispatchers.IO) {
            launch {
                Trace.span("loop.ownership") {
                    while (isActive) {
                        runCatching { refreshOwnership() }.onFailure {
                            Log.w(HubServer.TAG, "ownership: ${it.message}")
                            Trace.event("loop.ownership.error", "err" to it.message)
                        }
                        delay(2 * 60_000L)
                    }
                }
            }
            launch {
                Trace.span("loop.telemetry") {
                    while (isActive) {
                        runCatching { snapshotTelemetry() }.onFailure {
                            Log.w(HubServer.TAG, "telemetry: ${it.message}")
                            Trace.event("loop.telemetry.error", "err" to it.message)
                        }
                        delay(5 * 60_000L)
                    }
                }
            }
        }
    }

    fun stop() {
        loops?.cancel()
        loops = null
        owners = emptyMap()
    }

    // ---- link health -------------------------------------------------------------------------

    fun markOk(h: HeaterConfig) {
        val e = health.computeIfAbsent(h.id) { Health() }
        synchronized(e) {
            e.lastOkTs = System.currentTimeMillis()
            e.okCount++
            e.consecutiveFailures = 0
            e.lastError = null
        }
    }

    fun markFail(h: HeaterConfig, error: String?) {
        val e = health.computeIfAbsent(h.id) { Health() }
        synchronized(e) {
            e.lastErrorTs = System.currentTimeMillis()
            e.lastError = error
            e.failCount++
            e.consecutiveFailures++
        }
    }

    /** A poll cycle started for [h]: visible as lastPollTs in GET /api/hub. */
    fun markPollStart(h: HeaterConfig) {
        val e = health.computeIfAbsent(h.id) { Health() }
        synchronized(e) { e.lastPollTs = System.currentTimeMillis() }
    }

    // ---- poll loop health ---------------------------------------------------------------------

    /** Epoch ms of the last cycle the polling loop started; the watchdog compares it to 3 x interval. */
    @Volatile
    var loopAliveTs: Long = 0L
        private set

    @Volatile
    private var lastCycleTs: Long? = null

    @Volatile
    private var nextCycleTs: Long? = null

    @Volatile
    private var lastCycleOk: Int = 0

    @Volatile
    private var lastCycleFailed: Int = 0

    @Volatile
    private var stalls: Int = 0

    /** Called when a cycle starts, so a long cycle does not look like a stalled loop. */
    fun markLoopAlive() {
        loopAliveTs = System.currentTimeMillis()
    }

    /** Called when a cycle finished: records the counters and when the next one is due. */
    fun markCycleDone(ok: Int, failed: Int, nextTs: Long) {
        val now = System.currentTimeMillis()
        loopAliveTs = now
        lastCycleTs = now
        nextCycleTs = nextTs
        lastCycleOk = ok
        lastCycleFailed = failed
    }

    /** The watchdog restarted the loop; counted in GET /api/hub so a flapping hub is visible. */
    fun markStall() {
        synchronized(this) { stalls++ }
        loopAliveTs = System.currentTimeMillis()
    }

    /** How long a cycle may be silent before it counts as stalled: 3 x interval, at least 5 min. */
    fun stallAfterMs(): Long = maxOf(3L * settings.pollSeconds * 1000L, 5 * 60_000L)

    private fun pollDto(): PollDto = PollDto(
        intervalSec = settings.pollSeconds,
        lastCycleTs = lastCycleTs,
        nextCycleTs = nextCycleTs,
        lastCycleOk = lastCycleOk,
        lastCycleFailed = lastCycleFailed,
        loopAliveTs = loopAliveTs.takeIf { it > 0L },
        stalls = stalls,
    )

    // ---- per-heater backoff -------------------------------------------------------------------

    /**
     * heater id -> earliest time it may be polled again after failures. Shared with the hub side so
     * a successful remote command, a manual refresh or a network change can clear it at once.
     */
    private val nextTry = ConcurrentHashMap<String, Long>()

    /** Earliest epoch ms [id] may be polled again; 0 = poll now. */
    fun backoffUntil(id: String): Long = nextTry[id] ?: 0L

    fun setBackoff(id: String, until: Long) {
        if (until <= System.currentTimeMillis()) nextTry.remove(id) else nextTry[id] = until
    }

    /** A command reached this heater, so the failure backoff no longer applies to it. */
    fun clearBackoff(id: String) {
        nextTry.remove(id)
    }

    /** Every heater may be retried at once: network change, ownership change or a manual refresh. */
    fun clearAllBackoff(reason: String) {
        if (nextTry.isEmpty()) return
        nextTry.clear()
        HubLog.info(HubLog.HUB, "backoff cleared for all heaters: $reason")
    }

    // ---- telemetry ---------------------------------------------------------------------------

    /** GET /api/hub for this phone. */
    suspend fun hubDto(): HubDto = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val rssi = runCatching {
            app.db.rssi().maxSince(now - 30 * 60_000L)
        }.getOrDefault(emptyList()).mapNotNull { s ->
            app.heaters.byId(s.heaterId)?.let { it.label to s.rssi.toInt() }
        }.toMap()
        val heaters = app.heaters.list.value.map { h ->
            val st = health[h.id]
            val latest = runCatching { app.db.readings().latest(h.id) }.getOrNull()
            HubHeaterDto(
                label = h.label,
                ownedByThisHub = isOwner(h.label),
                lastPollTs = st?.lastPollTs,
                lastOkTs = st?.lastOkTs,
                lastErrorTs = st?.lastErrorTs,
                lastError = st?.lastError ?: app.controller.status.value[h.id]?.lastError,
                consecutiveFailures = st?.consecutiveFailures ?: 0,
                okCount = st?.okCount ?: 0,
                failCount = st?.failCount ?: 0,
                ageSec = latest?.let { (now - it.ts) / 1000 },
                rssi = rssi[h.label],
            )
        }
        Telemetry.hubDto(ctx, heaters, tailscaleStatus(), pollDto())
    }

    /** This hub plus every peer that answered. */
    suspend fun hubs(): HubsDto = withContext(Dispatchers.IO) {
        val list = mutableListOf(hubDto())
        val reachable = mutableListOf<String>()
        for (p in peerHubs()) {
            list += p.dto
            reachable += p.url
        }
        HubsDto(hubs = list, inReach = reachable)
    }

    private suspend fun snapshotTelemetry() {
        val b = Telemetry.battery(ctx)
        val w = Telemetry.wifi(ctx)
        val n = Telemetry.network()
        val m = Telemetry.memory()
        app.db.telemetry().insert(
            TelemetrySample(
                ts = System.currentTimeMillis(),
                hubId = settings.hubId,
                batteryPct = b.percent,
                charging = b.charging,
                wifiRssi = w.rssiDbm,
                linkMbps = w.linkMbps,
                tailscaleUp = n.tailscaleUp,
                freeMb = m.freeMb,
            )
        )
        HubLog.info(
            HubLog.TELEMETRY,
            "battery=${b.percent ?: "?"}% charging=${b.charging} wifi=${w.rssiDbm ?: "?"}dBm " +
                "tailscale=${if (n.tailscaleUp) "up" else "down"} free=${m.freeMb}MB"
        )
    }

    // ---- tailscale watchdog ------------------------------------------------------------------

    /** Last sampled tunnel state of this process; null until the first sample. */
    @Volatile
    private var tailscaleWasUp: Boolean? = null

    @Volatile
    private var tailscaleUpTs: Long? = null

    @Volatile
    private var tailscaleDownTs: Long? = null

    private val tailscaleLock = Any()

    /**
     * Sample the tunnel. When it flipped since the last sample, log it, write a telemetry row at once
     * (so the 5-minute snapshots are not the only evidence of an outage) and return the transition;
     * null when nothing changed. Called every 30 s by TrackerService while hub mode is on.
     */
    suspend fun checkTailscale(): TailscaleFlip? = withContext(Dispatchers.IO) {
        val up = Telemetry.network().tailscaleUp
        Trace.state("tailscale.up", up)
        val flip = synchronized(tailscaleLock) {
            val previous = tailscaleWasUp
            tailscaleWasUp = up
            if (previous == up) return@synchronized null
            val now = System.currentTimeMillis()
            if (up) tailscaleUpTs = now else tailscaleDownTs = now
            TailscaleFlip(up, now)
        } ?: return@withContext null
        if (flip.up) HubLog.info(HubLog.HUB, "Tailscale tunnel up: remote phones can reach this hub")
        else HubLog.warn(HubLog.HUB, "Tailscale tunnel down: remote phones cannot reach this hub")
        runCatching { recordTailscaleRow(flip.up) }
        flip
    }

    /** Immediately record the current state, so an outage shows up in /api/telemetry history. */
    private suspend fun recordTailscaleRow(up: Boolean) {
        val b = Telemetry.battery(ctx)
        val w = Telemetry.wifi(ctx)
        val m = Telemetry.memory()
        app.db.telemetry().insert(
            TelemetrySample(
                ts = System.currentTimeMillis(),
                hubId = settings.hubId,
                batteryPct = b.percent,
                charging = b.charging,
                wifiRssi = w.rssiDbm,
                linkMbps = w.linkMbps,
                tailscaleUp = up,
                freeMb = m.freeMb,
            )
        )
    }

    /** Tunnel state now, plus the last up/down samples and the outage count of the last 24 h. */
    suspend fun tailscaleStatus(): TailscaleDto = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val up = runCatching { Telemetry.network().tailscaleUp }.getOrDefault(false)
        val rows = runCatching { app.db.telemetry().since(now - 24 * 3_600_000L) }.getOrDefault(emptyList())
        var lastUp: Long? = null
        var lastDown: Long? = null
        var downs = 0
        var previous: Boolean? = null
        for (r in rows) {
            val u = r.tailscaleUp ?: continue
            if (u) lastUp = r.ts else lastDown = r.ts
            if (previous == true && !u) downs++
            previous = u
        }
        val liveUp = maxOf(lastUp ?: 0L, tailscaleUpTs ?: 0L).takeIf { it > 0L }
        val liveDown = maxOf(lastDown ?: 0L, tailscaleDownTs ?: 0L).takeIf { it > 0L }
        // Both are reported regardless of the current state: "last down" is what a user looks for
        // right after the tunnel came back.
        lastUp = liveUp
        lastDown = liveDown
        TailscaleDto(up = up, lastUpTs = lastUp, lastDownTs = lastDown, downCountLast24h = downs)
    }

    // ---- peers -------------------------------------------------------------------------------

    /** Peer hubs that answered GET /api/hub, cached for 15 s. */
    private suspend fun peerHubs(force: Boolean = false): List<PeerHub> {
        val urls = settings.peerUrls()
        if (urls.isEmpty()) return emptyList()
        val token = settings.hubToken
        val mine = settings.hubId
        val out = mutableListOf<PeerHub>()
        peerCacheLock.withLock {
            for (u in urls) {
                val now = System.currentTimeMillis()
                val cached = peerCache[u]
                val dto = if (!force && cached != null && now - cached.first < 15_000L) {
                    cached.second
                } else {
                    val reply = PeerClient.get(u, "/api/hub", token)
                    val fresh = reply?.takeIf { it.ok }?.let { r ->
                        runCatching { peerJson.decodeFromString(HubDto.serializer(), r.body) }.getOrNull()
                    }
                    if (fresh != null) {
                        peerCache[u] = now to fresh
                        fresh
                    } else {
                        peerCache.remove(u)
                        null
                    }
                }
                if (dto != null && dto.hubId != mine) out += PeerHub(u, dto)
            }
        }
        if (out.isNotEmpty()) lastPeerOkMs = System.currentTimeMillis()
        Trace.event("peer.hubs", "configured" to urls.size, "reachable" to out.size, "forced" to force)
        return out
    }

    // ---- ownership ---------------------------------------------------------------------------

    suspend fun refreshOwnership() = withContext(Dispatchers.IO) {
        val evalStart = System.nanoTime()
        Trace.event("owner.eval.start", "heaters" to app.heaters.list.value.size, "peers" to settings.peerUrls().size)
        val heaters = app.heaters.list.value
        val now = System.currentTimeMillis()
        val local = localRssi(now)
        val configured = settings.peerUrls()
        val peers = if (configured.isEmpty()) emptyList() else peerHubs(force = true)
        val reachable = peers.isNotEmpty()
        if (reachable != peersWereReachable) {
            peersWereReachable = reachable
            if (reachable) HubLog.info(HubLog.PEER, "${peers.size} peer hub(s) reachable")
            else HubLog.warn(HubLog.PEER, "no peer hub reachable: claiming only heaters this hub can hear")
        }
        val stale = configured.isNotEmpty() && now - lastPeerOkMs > 3 * 60_000L
        val overrides = settings.ownerOverrides()
        val next = HashMap<String, Owner>()
        for (h in heaters) {
            val key = h.label.lowercase()
            val manual = resolveOwner(overrides[key] ?: "", peers)
            val owner = manual ?: when {
                configured.isEmpty() -> thisHub()
                stale -> if (local.containsKey(h.label)) thisHub() else null
                else -> automatic(h.label, local, peers)
            }
            if (owner != null) next[key] = owner
        }
        for ((key, owner) in next) {
            if (owners[key]?.hubId != owner.hubId) {
                HubLog.info(HubLog.HUB, "owner $key -> ${owner.hubName}" + (owner.url?.let { " ($it)" } ?: ""))
            }
        }
        for ((key, owner) in owners) {
            if (!next.containsKey(key)) HubLog.warn(HubLog.HUB, "owner $key -> none (was ${owner.hubName})")
        }
        val changed = owners.keys != next.keys ||
            next.any { (key, owner) -> owners[key]?.hubId != owner.hubId }
        if (Trace.enabled) {
            Trace.event(
                "owner.eval",
                "heaters" to heaters.size,
                "peersReachable" to peers.size,
                "stale" to stale,
                "overrides" to overrides.size,
                "owners" to next.entries.joinToString(",") { (k, o) -> k + "=" + o.hubName },
                "changed" to changed,
                "ms" to Trace.millis(evalStart),
            )
        }
        owners = next
        Trace.state("hub.owners", next.entries.sortedBy { it.key }.joinToString(",") { (k, o) -> k + "=" + o.hubName })
        // A heater that changed hands is retried at once on the new owner instead of waiting out a
        // failure backoff that belonged to the old one.
        if (changed) clearAllBackoff("ownership changed")
    }

    /** Strongest advertisement RSSI per heater label in the last 30 minutes, from this phone's scans. */
    private suspend fun localRssi(now: Long): Map<String, Int> = runCatching {
        app.db.rssi().maxSince(now - 30 * 60_000L)
    }.getOrDefault(emptyList()).mapNotNull { s ->
        app.heaters.byId(s.heaterId)?.let { it.label to s.rssi.toInt() }
    }.toMap()

    private fun resolveOwner(token: String, peers: List<PeerHub>): Owner? {
        val t = token.trim()
        if (t.isEmpty()) return null
        if (t.equals(settings.hubId, true) || t.equals(settings.hubName, true)) return thisHub()
        val p = peers.firstOrNull { t.equals(it.dto.hubId, true) || t.equals(it.dto.hubName, true) } ?: return null
        return Owner(p.dto.hubId, p.dto.hubName, p.url)
    }

    private fun automatic(label: String, local: Map<String, Int>, peers: List<PeerHub>): Owner? {
        val mine = settings.hubId
        val cands = LinkedHashMap<String, Int?>()
        cands[mine] = local[label]
        for (p in peers) {
            cands[p.dto.hubId] = p.dto.heaters.firstOrNull { it.label.equals(label, true) }?.rssi
        }
        val withRssi = cands.filterValues { it != null }
        val winner = if (withRssi.isNotEmpty()) {
            // Strongest signal wins; equal signals go to the lowest hub id so both sides agree.
            withRssi.entries.maxWithOrNull(compareBy<Map.Entry<String, Int?>> { it.value }.thenByDescending { it.key })?.key
        } else {
            // Nobody has heard it: still elect exactly one hub so somebody polls it.
            cands.keys.minOrNull()
        } ?: return thisHub()
        if (winner == mine) return thisHub()
        val p = peers.firstOrNull { it.dto.hubId == winner } ?: return thisHub()
        return Owner(p.dto.hubId, p.dto.hubName, p.url)
    }

    // ---- merged status and command forwarding ------------------------------------------------

    /**
     * Merged view for GET /api/status. [proxyOk] is false when the caller is itself a hub proxying
     * this request: two hubs that disagree about ownership must not bounce the request forever.
     */
    suspend fun mergedStatus(proxyOk: Boolean = true): StatusDto = withContext(Dispatchers.IO) {
        val mergeStart = System.nanoTime()
        val nowMs = System.currentTimeMillis()
        val local = thisHub()
        val views = HashMap<String, StatusView>()
        val out = mutableListOf<HeaterStatusDto>()
        for (h in app.heaters.list.value) {
            val owner = owners[h.label.lowercase()] ?: local
            val ownerUrl = owner.url
            if (ownerUrl == null) {
                out += localEntry(h, owner, nowMs)
                continue
            }
            if (!proxyOk) {
                out += HeaterStatusDto(
                    label = h.label,
                    error = "owned by ${owner.hubName}",
                    ownerHubId = owner.hubId,
                    ownerHubName = owner.hubName,
                    stale = true,
                )
                continue
            }
            val view = views.getOrPut(ownerUrl) { ownerStatus(owner) }
            val peerEntry = view.dto?.heaters?.firstOrNull { it.label.equals(h.label, true) }
            out += if (peerEntry != null) {
                peerEntry.copy(ownerHubId = owner.hubId, ownerHubName = owner.hubName, stale = view.stale)
            } else {
                HeaterStatusDto(
                    label = h.label,
                    error = if (view.dto == null) "hub ${owner.hubName} unreachable" else "not reported by ${owner.hubName}",
                    ownerHubId = owner.hubId,
                    ownerHubName = owner.hubName,
                    stale = true,
                )
            }
        }
        if (Trace.enabled) {
            Trace.event(
                "mergedStatus", "proxyOk" to proxyOk, "heaters" to out.size,
                "proxied" to out.count { it.ownerHubId != null && it.ownerHubId != settings.hubId },
                "stale" to out.count { it.stale == true }, "ms" to Trace.millis(mergeStart),
            )
        }
        StatusDto(hub = settings.hubName, interval = settings.pollSeconds, heaters = out)
    }

    private suspend fun localEntry(h: HeaterConfig, owner: Owner, nowMs: Long): HeaterStatusDto {
        val r = app.db.readings().latest(h.id)
        return HeaterStatusDto(
            label = h.label,
            reading = r?.let { readingDto(it, app.db.rssi().latestRssi(h.id)) },
            error = app.controller.status.value[h.id]?.lastError,
            age = r?.let { (nowMs - it.ts) / 1000 },
            avg24 = app.db.readings().avgRoomTempFor(h.id, nowMs - 86_400_000L),
            ownerHubId = owner.hubId,
            ownerHubName = owner.hubName,
            stale = false,
        )
    }

    /** Owner's /api/status, cached 30 s; on failure the last copy is returned with stale = true. */
    private suspend fun ownerStatus(owner: Owner): StatusView {
        val url = owner.url ?: return StatusView(null, false)
        statusCache[url]?.let { (at, dto) -> if (System.currentTimeMillis() - at < 30_000L) return StatusView(dto, false) }
        return statusLock.withLock {
            statusCache[url]?.let { (at, dto) -> if (System.currentTimeMillis() - at < 30_000L) return@withLock StatusView(dto, false) }
            val now = System.currentTimeMillis()
            val reply = PeerClient.get(url, "/api/status", settings.hubToken, PROXY_HEADER)
            val dto = reply?.takeIf { it.ok }?.let { r ->
                runCatching { peerJson.decodeFromString(StatusDto.serializer(), r.body) }.getOrNull()
            }
            if (dto != null) {
                statusCache[url] = now to dto
                lastPeerOkMs = now
                StatusView(dto, false)
            } else {
                val lastLog = lastStatusFailLog[url] ?: 0L
                if (now - lastLog > 60_000L) {
                    lastStatusFailLog[url] = now
                    HubLog.warn(HubLog.PEER, "status of ${owner.hubName} ($url) unreachable")
                }
                StatusView(statusCache[url]?.second, true)
            }
        }
    }

    /**
     * Send a command for a heater this hub does not own to [owner]. Null when the owner did not
     * accept the command; otherwise the owner's accepted command, whose id this hub then polls to
     * mirror the owner's stages.
     */
    suspend fun forwardCommand(owner: Owner, label: String, what: String, body: String): Forwarded? = withContext(Dispatchers.IO) {
        val url = owner.url ?: return@withContext null
        val path = "/api/heater/" + URLEncoder.encode(label.trim(), "UTF-8").replace("+", "%20") + "/" + what
        Trace.event("forwardCommand", "owner" to owner.hubName, "label" to label, "what" to what, "url" to url)
        val reply = PeerClient.post(url, path, settings.hubToken, body)
        val dto = reply?.takeIf { it.ok }?.let { r ->
            runCatching { peerJson.decodeFromString(CommandDto.serializer(), r.body) }.getOrNull()
        }
        if (dto == null) {
            HubLog.warn(HubLog.PEER, "forward $what $label to ${owner.hubName} failed (${reply?.status ?: "unreachable"})", label)
            return@withContext null
        }
        HubLog.info(HubLog.PEER, "forwarded $what $label to ${owner.hubName} as ${dto.commandId}", label)
        Forwarded(owner, dto)
    }

    /** GET /api/commands/<id> on the owner hub, for mirroring its progress here. */
    suspend fun pollCommand(owner: Owner, id: String): CommandDto? = withContext(Dispatchers.IO) {
        val url = owner.url ?: return@withContext null
        val reply = PeerClient.get(url, "/api/commands/" + URLEncoder.encode(id, "UTF-8"), settings.hubToken)
        reply?.takeIf { it.ok }?.let { r ->
            runCatching { peerJson.decodeFromString(CommandDto.serializer(), r.body) }.getOrNull()
        }
    }

    // Read-only view of the coordination state, for the harness dump.
    suspend fun debugSnapshot(): Map<String, Any?> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val peerCacheView: Map<String, Any?> = peerCache.entries.associate { (url, v) ->
            url to mapOf<String, Any?>("ageMs" to (now - v.first), "hubName" to v.second.hubName, "hubId" to v.second.hubId)
        }
        val healthView: Map<String, Any?> = health.entries.associate { (id, h) ->
            val key = app.heaters.byId(id)?.label ?: id
            key to synchronized(h) {
                mapOf<String, Any?>(
                    "lastPollTs" to h.lastPollTs,
                    "lastOkTs" to h.lastOkTs,
                    "lastErrorTs" to h.lastErrorTs,
                    "lastError" to h.lastError,
                    "consecutiveFailures" to h.consecutiveFailures,
                    "okCount" to h.okCount,
                    "failCount" to h.failCount,
                )
            }
        }
        mapOf<String, Any?>(
            "thisHub" to mapOf("hubId" to settings.hubId, "hubName" to settings.hubName),
            "owners" to owners.entries.associate { (k, o) -> k to mapOf("hubId" to o.hubId, "hubName" to o.hubName, "url" to o.url) },
            "peerUrls" to settings.peerUrls(),
            "peerCache" to peerCacheView,
            "statusCache" to statusCache.entries.associate { (url, v) -> url to (now - v.first) },
            "lastPeerOkMs" to lastPeerOkMs,
            "peersWereReachable" to peersWereReachable,
            "backoff" to app.heaters.list.value.associate { h ->
                h.label to (nextTry[h.id]?.let { maxOf(0L, it - now) } ?: 0L)
            },
            "poll" to mapOf(
                "intervalSec" to settings.pollSeconds,
                "lastCycleTs" to lastCycleTs,
                "nextCycleTs" to nextCycleTs,
                "lastCycleOk" to lastCycleOk,
                "lastCycleFailed" to lastCycleFailed,
                "loopAliveTs" to loopAliveTs,
                "stalls" to stalls,
                "stallAfterMs" to stallAfterMs(),
            ),
            "tailscale" to mapOf(
                "wasUp" to tailscaleWasUp,
                "upTs" to tailscaleUpTs,
                "downTs" to tailscaleDownTs,
                "status" to runCatching { tailscaleStatus() }.getOrNull(),
            ),
            "health" to healthView,
            "loopsActive" to (loops?.isActive == true),
            "uptimeSec" to (now - bootMs) / 1000,
        )
    }

    companion object {
        /** Process start, for uptimeSec in GET /api/hub. */
        val bootMs: Long = System.currentTimeMillis()

        /** Marks a hub-to-hub call so the receiving hub answers from its own data only. */
        val PROXY_HEADER = mapOf("X-Dimplex-Proxy" to "1")
    }
}
