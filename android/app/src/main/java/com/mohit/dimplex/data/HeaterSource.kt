package com.mohit.dimplex.data

import kotlinx.coroutines.flow.StateFlow

/**
 * One heater as the shared UI cards need it. Exactly the shape both the local BLE store and a
 * remote hub's GET /api/status can fill, so Dashboard and Detail are written once.
 */
data class HeaterView(
    val label: String,
    /** Navigation key: the BLE address in local mode, the label when talking to a hub. */
    val key: String,
    val roomTemp: Double? = null,
    val setpoint: Int? = null,
    /** The hub's mode strings: manual, eco, frost, timer, off, or "?" when unknown. */
    val mode: String = "?",
    val heating: Boolean? = null,
    /** Estimated draw in watts (rated power x element demand), null when unknown. */
    val watts: Int? = null,
    /** When the reading was taken (epoch ms); 0 = never. */
    val ts: Long = 0,
    /** The hub could not refresh this heater: this is the last known state. */
    val stale: Boolean = false,
    val error: String? = null,
    /** Hub that owns the heater (remote mode), null locally. */
    val owner: String? = null,
    /** Average room temperature over the configured window, when known. */
    val avg: Double? = null,
    val rssi: Double? = null,
)

/** One point of the detail chart; rssi is the nearest radio sample, null when unknown. */
data class HistoryPoint(
    val ts: Long,
    val room: Double? = null,
    val target: Int? = null,
    val heating: Boolean? = null,
    val rssi: Double? = null,
)

/** Reachability of the hub behind the data. Local mode is always online. */
data class ConnectionState(
    val online: Boolean = true,
    /** Epoch ms of the last successful poll. */
    val lastOkTs: Long? = null,
    val lastError: String? = null,
    /** Hub name as reported by GET /api/status. */
    val hubName: String? = null,
)

/**
 * What the heater screens read and command. [LocalHeaterSource] drives the BLE radios and the app
 * database; [RemoteRepository] polls another phone's hub over HTTP. Mode strings are the hub's.
 */
interface HeaterSource {
    val heaters: StateFlow<List<HeaterView>>
    val connection: StateFlow<ConnectionState>
    /** True when the data comes from a hub over HTTP: no BLE, no timer editing, no heater clock. */
    val isRemote: Boolean
    /** Timer editing needs a BLE link to the heater itself. */
    val supportsTimer: Boolean get() = !isRemote
    fun start()
    fun stop()
    suspend fun pollAll()
    suspend fun history(key: String, hours: Int): List<HistoryPoint>
    suspend fun setTemp(key: String, temp: Int)
    suspend fun setMode(key: String, mode: String)
    suspend fun refresh(key: String)
}
