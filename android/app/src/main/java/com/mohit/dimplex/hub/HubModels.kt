package com.mohit.dimplex.hub

import kotlinx.serialization.Serializable

@Serializable
data class ReadingDto(
    val ts: Long,
    val mode: String,
    val target: Int?,
    val room: Double?,
    val heating: Boolean?,
    val watts: Int?,
    val rssi: Int?,
    /** Hub that read this sample. */
    val hubId: String? = null,
)

/** One heater in GET /api/status. [address] is the stable key across hubs; the owner fields are set on merged views. */
@Serializable
data class HeaterStatusDto(
    val label: String,
    val address: String = "",
    val reading: ReadingDto? = null,
    val error: String? = null,
    val age: Long? = null,
    val avg24: Double? = null,
    val ownerHubId: String? = null,
    val ownerHubName: String? = null,
    val stale: Boolean? = null,
)

@Serializable
data class StatusDto(val hub: String = "", val interval: Int = 60, val heaters: List<HeaterStatusDto> = emptyList())

@Serializable
data class HistoryDto(
    val ts: Long,
    val mode: String,
    val target: Int?,
    val room: Double?,
    val heating: Boolean?,
    val rssi: Int?,
    val hubId: String? = null,
)

@Serializable
data class EventDto(
    val ts: Long,
    val hubId: String,
    val level: String,
    val category: String,
    val heater: String?,
    val message: String,
)

@Serializable
data class TelemetryDto(
    val ts: Long,
    val hubId: String,
    val batteryPct: Int?,
    val charging: Boolean?,
    val wifiRssi: Int?,
    val linkMbps: Int?,
    val tailscaleUp: Boolean?,
    val freeMb: Int?,
)

@Serializable
data class BatteryDto(
    val percent: Int?,
    val charging: Boolean,
    /** ac / usb / wireless / none */
    val plugged: String,
    val tempC: Double?,
    val health: String,
)

@Serializable
data class WifiDto(
    val connected: Boolean,
    /** "<unknown>" when Wi-Fi is off or location permission is missing. */
    val ssid: String,
    val rssiDbm: Int?,
    val linkMbps: Int?,
    val frequencyMHz: Int?,
    val ip: String?,
)

@Serializable
data class NetworkDto(
    val tailscaleUp: Boolean,
    val tailscaleIp: String?,
    val allIps: List<String>,
)

@Serializable
data class BluetoothDto(val enabled: Boolean)

@Serializable
data class MemoryDto(val freeMb: Long, val totalMb: Long)

/** Per-heater link health as seen by this hub. Timestamps are epoch seconds. */
@Serializable
data class HeaterHealthDto(
    val label: String,
    val address: String,
    val ownedByThisHub: Boolean,
    val rssiDbm: Int?,
    val lastOkTs: Long?,
    val lastErrorTs: Long?,
    val lastError: String?,
    val consecutiveFailures: Int,
    val okCount: Int,
    val failCount: Int,
)

/** GET /api/hub: everything this hub reports about itself. */
@Serializable
data class HubInfo(
    val hubId: String,
    val hubName: String,
    val appVersion: String,
    val versionCode: Long,
    val uptimeSec: Long,
    val battery: BatteryDto,
    val wifi: WifiDto,
    val network: NetworkDto,
    val bluetooth: BluetoothDto,
    val heaters: List<HeaterHealthDto>,
    val memory: MemoryDto,
    val serverTime: Long,
)

/** One entry of GET /api/hubs: this hub (url null) or a configured peer. */
@Serializable
data class HubEntryDto(
    val url: String?,
    val reachable: Boolean,
    val error: String?,
    val info: HubInfo?,
)
