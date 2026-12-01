package com.mohit.dimplex.hub

import com.mohit.dimplex.DimplexApp
import com.mohit.dimplex.data.EventLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/** Who may connect to a heater: the one hub named here (see [HubCluster] for the rules). */
data class Owner(val hubId: String, val hubName: String, val reason: String)

/**
 * Multi-hub coordination. Every hub knows its own scan RSSI per heater and fetches the same from its
 * peers (GET /api/hub). From that it computes, identically on every hub, which single hub connects to
 * each heater:
 *  1. a per-heater manual override (hub name or id) wins;
 *  2. otherwise the hub with the strongest RSSI (last 30 min) wins, ties go to the lowest hubId;
 *  3. a peer not heard from for more than 3 minutes is left out, so a partitioned hub keeps only what it sees;
 *  4. if nobody sees a heater, the lowest reachable hubId owns it.
 * Re-evaluated by TrackerService every 2 minutes. Only the owner talks BLE to the heater.
 */
class HubCluster(private val app: DimplexApp) {
    /** Epoch ms when the hub server last started; 0 = not running. */
    @Volatile var hubStartedAt: Long = 0L

    private val json = Json { ignoreUnknownKeys = true }
    private val _owners = MutableStateFlow<Map<String, Owner>>(emptyMap())
    /** Heater address -> owner, from the last evaluation. */
    val owners: StateFlow<Map<String, Owner>> = _owners

    private val peers = ConcurrentHashMap<String, PeerState>()
    private val statusCache = ConcurrentHashMap<String, StatusCacheEntry>()
    private val evalLock = Mutex()
    private val firstEval = CompletableDeferred<Unit>()

    private data class PeerState(
        val url: String,
        val hubId: String?,
        val hubName: String?,
        val info: HubInfo?,
        val lastOkAt: Long,
        val reachable: Boolean,
        val error: String?,
    )

    private class StatusCacheEntry(val at: Long, val heaters: List<HeaterStatusDto>?)

    private class Candidate(val hubId: String, val hubName: String, val rssi: Map<String, Int>)

    /** Returns once the first ownership evaluation has finished (it always finishes, even if peers fail). */
    suspend fun awaitReady() = firstEval.await()

    /** True when this hub should connect to the heater. Always true when hub mode is off. */
    fun ownsLocally(address: String): Boolean {
        val s = app.settings
        if (!s.hubEnabled) return true
        return _owners.value[address.uppercase()]?.hubId == s.hubId
    }

    fun ownerOf(address: String): Owner? = _owners.value[address.uppercase()]

    fun peerUrlFor(hubId: String): String? = peers.values.firstOrNull { it.hubId == hubId }?.url

    /** Poll peers, then recompute ownership. Called every 2 minutes from TrackerService. */
    suspend fun refresh() {
        try {
            pollPeers()
            evaluate()
        } finally {
            firstEval.complete(Unit)
        }
    }

    /** GET /api/hub from every configured peer in parallel (3 s timeout each). Logs reachability changes. */
    suspend fun pollPeers() {
        val s = app.settings
        val token = s.hubToken
        val urls = s.peerUrls()
        for (k in peers.keys.toList()) if (k !in urls) peers.remove(k)
        val results = coroutineScope {
            urls.map { url -> async { url to fetchInfo(url, token) } }.awaitAll()
        }
        val now = System.currentTimeMillis()
        for ((url, res) in results) {
            val prev = peers[url]
            val info = res.getOrNull()
            val ok = info != null
            val err = res.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
            peers[url] = PeerState(
                url = url,
                hubId = info?.hubId ?: prev?.hubId,
                hubName = info?.hubName ?: prev?.hubName,
                info = info ?: prev?.info,
                lastOkAt = if (ok) now else (prev?.lastOkAt ?: 0L),
                reachable = ok,
                error = err,
            )
            if (prev == null || prev.reachable != ok) {
                if (info != null) EventLog.log("INFO", "PEER", "peer ${info.hubName} at $url reachable")
                else EventLog.log("WARN", "PEER", "peer $url unreachable: $err")
            }
        }
    }

    private suspend fun fetchInfo(url: String, token: String): Result<HubInfo> = runCatching {
        val (code, body) = get("$url/api/hub", token, 3_000)
        if (code != 200) error("HTTP $code")
        json.decodeFromString(HubInfo.serializer(), String(body, Charsets.UTF_8))
    }

    /** Recompute the heater -> owner map from local RSSI and fresh peer data. */
    private suspend fun evaluate() {
        evalLock.withLock { evaluateLocked() }
    }

    private suspend fun evaluateLocked() {
        val s = app.settings
        val self = s.hubId
        val now = System.currentTimeMillis()
        val cands = ArrayList<Candidate>()
        cands += Candidate(self, s.hubName, localRssi(now))
        for (p in peers.values) {
            val info = p.info ?: continue
            if (now - p.lastOkAt > PEER_TTL_MS) continue
            if (info.hubId == self || cands.any { it.hubId == info.hubId }) continue
            val rssi = info.heaters.mapNotNull { h -> h.rssiDbm?.let { h.address.uppercase() to it } }.toMap()
            cands += Candidate(info.hubId, info.hubName, rssi)
        }
        val lowest = cands.minOf { it.hubId }
        val prev = _owners.value
        val result = HashMap<String, Owner>()
        for (h in app.heaters.list.value) {
            val addr = h.id
            val ov = s.ownerOverride(addr)
            val owner = if (ov != null) {
                val c = cands.firstOrNull { it.hubId.equals(ov, ignoreCase = true) || it.hubName.equals(ov, ignoreCase = true) }
                Owner(c?.hubId ?: ov, c?.hubName ?: ov, "manual override")
            } else {
                val best = cands.filter { it.rssi.containsKey(addr) }
                    .minWithOrNull(compareByDescending<Candidate> { it.rssi.getValue(addr) }.thenBy { it.hubId })
                if (best != null) {
                    Owner(best.hubId, best.hubName, "strongest RSSI ${best.rssi.getValue(addr)} dBm")
                } else {
                    val c = cands.first { it.hubId == lowest }
                    Owner(c.hubId, c.hubName, "no hub sees it; lowest id")
                }
            }
            result[addr] = owner
            if (prev[addr]?.hubId != owner.hubId) {
                EventLog.log("INFO", "HUB", "owner of ${h.label} is now ${owner.hubName} (${owner.reason})", h.label)
            }
        }
        _owners.value = result
    }

    private suspend fun localRssi(now: Long): Map<String, Int> =
        app.db.rssi().maxRssiSince(now - RSSI_WINDOW_MS).associate { it.heaterId.uppercase() to it.rssi }

    /** Everything this hub reports on GET /api/hub. */
    suspend fun localInfo(): HubInfo {
        val s = app.settings
        val now = System.currentTimeMillis()
        val rssi = localRssi(now)
        val st = app.controller.status.value
        val heaters = app.heaters.list.value.map { h ->
            val l = st[h.id]
            HeaterHealthDto(
                label = h.label,
                address = h.id,
                ownedByThisHub = ownsLocally(h.id),
                rssiDbm = rssi[h.id],
                lastOkTs = l?.lastOkTs?.div(1000),
                lastErrorTs = l?.lastErrorTs?.div(1000),
                lastError = l?.lastErrorMsg,
                consecutiveFailures = l?.failures ?: 0,
                okCount = l?.okCount ?: 0,
                failCount = l?.failCount ?: 0,
            )
        }
        val (ver, code) = Telemetry.version(app)
        val started = hubStartedAt
        return HubInfo(
            hubId = s.hubId,
            hubName = s.hubName,
            appVersion = ver,
            versionCode = code,
            uptimeSec = if (started > 0L) (now - started) / 1000L else 0L,
            battery = Telemetry.battery(app),
            wifi = Telemetry.wifi(app),
            network = Telemetry.network(),
            bluetooth = BluetoothDto(Telemetry.bluetoothOn(app)),
            heaters = heaters,
            memory = Telemetry.memory(app),
            serverTime = now / 1000L,
        )
    }

    /** This hub plus every peer's last known summary (peers are polled first). */
    suspend fun hubList(): List<HubEntryDto> {
        pollPeers()
        val out = ArrayList<HubEntryDto>()
        out += HubEntryDto(url = null, reachable = true, error = null, info = localInfo())
        for (p in peers.values.sortedBy { it.url }) out += HubEntryDto(p.url, p.reachable, p.error, p.info)
        return out
    }

    /** The owner's own view (GET /api/status?local=1), cached for 30 s. Null when the owner is unreachable. */
    suspend fun peerStatus(hubId: String): List<HeaterStatusDto>? {
        val now = System.currentTimeMillis()
        statusCache[hubId]?.let { if (now - it.at < STATUS_TTL_MS) return it.heaters }
        val url = peerUrlFor(hubId)
        val heaters = if (url == null) null else runCatching {
            val (code, body) = get("$url/api/status?local=1", app.settings.hubToken, 3_000)
            if (code != 200) error("HTTP $code")
            json.decodeFromString(StatusDto.serializer(), String(body, Charsets.UTF_8)).heaters
        }.getOrNull()
        statusCache[hubId] = StatusCacheEntry(now, heaters)
        return heaters
    }

    /** Relay a command to the owning hub; null when that hub cannot be reached. */
    suspend fun forward(hubId: String, path: String, body: ByteArray): Pair<Int, ByteArray>? {
        val url = peerUrlFor(hubId) ?: return null
        val token = app.settings.hubToken
        return runCatching {
            withContext(Dispatchers.IO) { httpCall("POST", url + path, token, body, FORWARD_TIMEOUT_MS, forwarded = true) }
        }.getOrNull()
    }

    private suspend fun get(url: String, token: String, timeoutMs: Int): Pair<Int, ByteArray> =
        withContext(Dispatchers.IO) { httpCall("GET", url, token, null, timeoutMs) }

    companion object {
        private const val PEER_TTL_MS = 3 * 60_000L
        private const val RSSI_WINDOW_MS = 30 * 60_000L
        private const val STATUS_TTL_MS = 30_000L
        private const val FORWARD_TIMEOUT_MS = 30_000
    }
}

/** Blocking HTTP call with HttpURLConnection. Call from Dispatchers.IO only. */
private fun httpCall(
    method: String,
    url: String,
    token: String,
    body: ByteArray?,
    timeoutMs: Int,
    forwarded: Boolean = false,
): Pair<Int, ByteArray> {
    val c = URL(url).openConnection() as HttpURLConnection
    try {
        c.requestMethod = method
        c.connectTimeout = timeoutMs
        c.readTimeout = timeoutMs
        if (token.isNotEmpty()) c.setRequestProperty("Authorization", "Bearer $token")
        if (forwarded) c.setRequestProperty("X-Dimplex-Forwarded", "1")
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body) }
        }
        val code = c.responseCode
        val stream = if (code in 200..399) c.inputStream else c.errorStream
        return code to (stream?.use { it.readBytes() } ?: ByteArray(0))
    } finally {
        c.disconnect()
    }
}
