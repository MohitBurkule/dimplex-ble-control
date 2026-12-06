package com.mohit.dimplex.data

import com.mohit.dimplex.hub.CommandDto
import com.mohit.dimplex.hub.CommandTracker
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow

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

/**
 * History for one range as the charts get it. [cachedOnly] means the hub could not be reached and
 * these points come from the phone's own cache; [cachedCount] and [syncedTs] drive the
 * "History: N points, synced HH:MM" line of the detail screen.
 */
data class HistoryResult(
    val points: List<HistoryPoint> = emptyList(),
    val cachedOnly: Boolean = false,
    val cachedCount: Int = 0,
    /** Epoch ms of the last successful hub sync for this heater; null = never. */
    val syncedTs: Long? = null,
)

/** Reachability of the hub behind the data. Local mode is always online. */
data class ConnectionState(
    val online: Boolean = true,
    /** Epoch ms of the last successful poll. */
    val lastOkTs: Long? = null,
    val lastError: String? = null,
    /** Hub name as reported by GET /api/status. */
    val hubName: String? = null,
    /** Epoch ms when the hub became unreachable; null while online. */
    val offlineSince: Long? = null,
    /** Epoch ms of the last recovery (offline -> online), for the "Reconnected to …" banner. */
    val reconnectedAt: Long? = null,
    /** The hub's own poll interval in seconds; readings older than 3x this are shown as stale. */
    val pollIntervalSec: Int = 60,
)

/** The steps a heater command goes through, in the order the progress strip shows them. */
enum class CommandStep(val label: String) {
    RECEIVED("Hub received"),
    QUEUED("Waiting for Bluetooth"),
    CONNECTING("Connecting to heater"),
    WRITING("Writing"),
    VERIFYING("Verifying"),
    DONE("Done"),
}

/** The step a raw stage name belongs to; "owner: " prefixes (mirrored from a peer hub) are ignored. */
fun commandStep(stage: String): CommandStep? = when (stage.removePrefix(CommandTracker.OWNER_PREFIX).lowercase()) {
    CommandTracker.RECEIVED -> CommandStep.RECEIVED
    CommandTracker.QUEUED -> CommandStep.QUEUED
    CommandTracker.CONNECTING -> CommandStep.CONNECTING
    CommandTracker.WRITING -> CommandStep.WRITING
    CommandTracker.VERIFYING -> CommandStep.VERIFYING
    CommandTracker.DONE -> CommandStep.DONE
    else -> null
}

/**
 * Progress of the command running for one heater, as both the remote hub client and the local BLE
 * path report it. [stage] is the current raw stage, [stages] the history; the screens render the
 * ordered [CommandStep]s with a tick for the ones already passed.
 */
data class CommandUi(
    val id: String = "",
    /** Human text of the command, e.g. "Set 21 °C". */
    val action: String = "",
    val stages: List<String> = emptyList(),
    val stage: String = CommandTracker.RECEIVED,
    /** Epoch ms when the command was accepted. */
    val startedTs: Long = 0,
    val done: Boolean = false,
    val failed: Boolean = false,
    val error: String? = null,
) {
    /** Furthest step reached (the strip highlights it). */
    val step: CommandStep
        get() = stages.mapNotNull { commandStep(it) }.maxByOrNull { it.ordinal } ?: CommandStep.RECEIVED

    /** Still in flight: the controls for this heater stay disabled. */
    val running: Boolean get() = !done && !failed
}

/** A hub command as the app sees it (GET /api/commands/<id>). */
fun commandUi(dto: CommandDto): CommandUi = CommandUi(
    id = dto.commandId,
    action = dto.action,
    stages = dto.stages.map { it.stage },
    stage = dto.stage,
    startedTs = dto.createdTs,
    done = dto.done,
    failed = dto.failed,
    error = dto.error,
)

/**
 * What the heater screens read and command. [LocalHeaterSource] drives the BLE radios and the app
 * database; [RemoteRepository] polls another phone's hub over HTTP. Mode strings are the hub's.
 */
interface HeaterSource {
    val heaters: StateFlow<List<HeaterView>>
    val connection: StateFlow<ConnectionState>
    /** Commands in flight (or just finished/failed), keyed by [HeaterView.key]. */
    val commands: StateFlow<Map<String, CommandUi>>
    /** True when the data comes from a hub over HTTP: no BLE, no timer editing, no heater clock. */
    val isRemote: Boolean
    /** Timer editing needs a BLE link to the heater itself. */
    val supportsTimer: Boolean get() = !isRemote
    fun start()
    fun stop()
    suspend fun pollAll()
    suspend fun history(key: String, hours: Int): List<HistoryPoint>

    /**
     * Progressive history for the charts: emit the locally cached points at once, then the merged
     * result after a hub round trip. Remote mode overrides this with the filled cache; the local
     * source has nothing to add, so one emission is enough.
     */
    fun historyFlow(key: String, hours: Int): Flow<HistoryResult> = flow {
        emit(HistoryResult(points = history(key, hours)))
    }
    suspend fun setTemp(key: String, temp: Int)
    suspend fun setMode(key: String, mode: String)
    suspend fun refresh(key: String)
}
