package com.mohit.dimplex.hub

import com.mohit.dimplex.ble.Dimplex
import com.mohit.dimplex.data.Event
import com.mohit.dimplex.data.Reading
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Latest reading of one heater, as served by GET /api/status and GET /api/history. */
@Serializable
data class ReadingDto(
    val ts: Long = 0,
    val mode: String = "?",
    val target: Int? = null,
    val room: Double? = null,
    val heating: Boolean? = null,
    val watts: Int? = null,
    val rssi: Int? = null,
    val hubId: String? = null,
)

/**
 * One heater in the merged status. Hubs that do not own a heater proxy the owner's entry and set
 * [ownerHubId] / [ownerHubName]; [stale] means the owner was unreachable and this is the last copy.
 */
@Serializable
data class HeaterStatusDto(
    val label: String = "",
    val reading: ReadingDto? = null,
    val error: String? = null,
    val age: Long? = null,
    val avg24: Double? = null,
    val ownerHubId: String? = null,
    val ownerHubName: String? = null,
    val stale: Boolean? = null,
)

@Serializable
data class StatusDto(
    val hub: String = "",
    val interval: Int = 60,
    val heaters: List<HeaterStatusDto> = emptyList(),
)

@Serializable
data class HistoryDto(
    val ts: Long = 0,
    val mode: String = "?",
    val target: Int? = null,
    val room: Double? = null,
    val heating: Boolean? = null,
    val rssi: Int? = null,
    val hubId: String? = null,
)

@Serializable
data class BatteryDto(
    val percent: Int? = null,
    val charging: Boolean? = null,
    /** ac / usb / wireless / none. */
    val plugged: String? = null,
    val tempC: Double? = null,
    val health: String? = null,
)

@Serializable
data class WifiDto(
    val connected: Boolean = false,
    /** null when Android hides it (no location permission) or it is unknown. */
    val ssid: String? = null,
    val rssiDbm: Int? = null,
    val linkMbps: Double? = null,
    val frequencyMHz: Int? = null,
    val ip: String? = null,
)

@Serializable
data class NetworkDto(
    val tailscaleUp: Boolean = false,
    val tailscaleIp: String? = null,
    val allIps: List<String> = emptyList(),
)

@Serializable
data class BluetoothDto(val enabled: Boolean = false)

/**
 * Tailscale tunnel of the hub, plus its recent outages so a remote phone can tell "hub down" from
 * "hub unreachable because its VPN is down". Filled from the telemetry table in [HubRuntime].
 */
@Serializable
data class TailscaleDto(
    val up: Boolean = false,
    /** Epoch ms of the last sample that saw the tunnel up. */
    val lastUpTs: Long? = null,
    /** Epoch ms of the last sample that saw the tunnel down. */
    val lastDownTs: Long? = null,
    /** How many times the tunnel went down in the last 24 hours. */
    val downCountLast24h: Int = 0,
)

/** Per-heater link health this hub knows about (counters reset when the process restarts). */
@Serializable
data class HubHeaterDto(
    val label: String = "",
    val ownedByThisHub: Boolean = false,
    /** Epoch ms of the last poll attempt (successful or not). */
    val lastPollTs: Long? = null,
    val lastOkTs: Long? = null,
    val lastErrorTs: Long? = null,
    val lastError: String? = null,
    val consecutiveFailures: Int = 0,
    val okCount: Long = 0,
    val failCount: Long = 0,
    /** Seconds since the newest stored reading of this heater; null = never polled. */
    val ageSec: Long? = null,
    /** Strongest advertisement RSSI in the last 30 minutes; the ownership signal peers compare. */
    val rssi: Int? = null,
)

/**
 * Health of the polling loop, so a remote phone (or the web page) can tell "hub idle" from "hub
 * stuck": [loopAliveTs] is written after every cycle, [stalls] counts watchdog restarts.
 */
@Serializable
data class PollDto(
    val intervalSec: Int = 60,
    /** Epoch ms when the last cycle finished; null = no cycle since the process started. */
    val lastCycleTs: Long? = null,
    /** Epoch ms when the next cycle is due. */
    val nextCycleTs: Long? = null,
    /** Heaters polled ok in the last cycle. */
    val lastCycleOk: Int = 0,
    /** Heaters that failed in the last cycle (a timeout counts as a failure). */
    val lastCycleFailed: Int = 0,
    /** Epoch ms of the last cycle start; the watchdog compares it against 3 x interval. */
    val loopAliveTs: Long? = null,
    /** How many times the watchdog restarted a stalled loop. */
    val stalls: Int = 0,
)

@Serializable
data class MemoryDto(val freeMb: Long? = null, val totalMb: Long? = null)

/** GET /api/hub: everything this phone can say about itself. */
@Serializable
data class HubDto(
    val hubId: String = "",
    val hubName: String = "",
    val appVersion: String = "",
    val uptimeSec: Long = 0,
    val battery: BatteryDto? = null,
    val wifi: WifiDto? = null,
    val network: NetworkDto? = null,
    val bluetooth: BluetoothDto? = null,
    val heaters: List<HubHeaterDto> = emptyList(),
    val memory: MemoryDto? = null,
    /** Tunnel state and recent outages; new in hub mode 0.2.x, so peers may omit it. */
    val tailscale: TailscaleDto? = null,
    /** Polling loop health: interval, last/next cycle, stalls. */
    val poll: PollDto? = null,
    val serverTime: Long = 0,
)

/** GET /api/hubs: this hub first, then every peer that answered. */
@Serializable
data class HubsDto(val hubs: List<HubDto> = emptyList(), val inReach: List<String> = emptyList())

@Serializable
data class EventDto(
    val ts: Long = 0,
    val hubId: String = "",
    val level: String = HubLog.INFO,
    val category: String = HubLog.HUB,
    val heater: String? = null,
    val message: String = "",
)

@Serializable
data class TelemetryDto(
    val ts: Long = 0,
    val hubId: String = "",
    val batteryPct: Int? = null,
    val charging: Boolean? = null,
    val wifiRssi: Int? = null,
    val linkMbps: Double? = null,
    val tailscaleUp: Boolean? = null,
    val freeMb: Long? = null,
)

/** Peer responses come from other app versions: tolerate unknown keys and missing fields. */
val peerJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
    encodeDefaults = true
}

/** Wire format of one event-log row (GET /api/logs). */
fun eventDto(e: Event) = EventDto(
    ts = e.ts,
    hubId = e.hubId,
    level = e.level,
    category = e.category,
    heater = e.heater,
    message = e.message,
)

/** Wire format shared by GET /api/status and GET /api/history. */
fun readingDto(r: Reading, rssi: Int?): ReadingDto = ReadingDto(
    ts = r.ts / 1000,
    mode = modeString(r),
    target = r.setpoint,
    room = r.roomTemp,
    heating = r.heating,
    watts = r.watts,
    rssi = rssi,
    hubId = r.hubId,
)

/** Mode strings match cli/hub.py: "off" is the off schedule detected while in Timer. */
fun modeString(r: Reading): String = when {
    r.off -> "off"
    r.mode == null -> "?"
    else -> Dimplex.modeName(r.mode).lowercase()
}
