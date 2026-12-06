package com.mohit.dimplex.data

import com.mohit.dimplex.DimplexApp
import com.mohit.dimplex.ble.Dimplex
import com.mohit.dimplex.hub.CommandTracker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Local mode: the same BLE stack and database the app has always used, reshaped into [HeaterView]s
 * for the shared screens. Nothing here touches the radio by itself — polling stays with
 * TrackerService / [com.mohit.dimplex.ble.HeaterController]; this only reads and forwards commands.
 */
class LocalHeaterSource(private val app: DimplexApp) : HeaterSource {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _heaters = MutableStateFlow<List<HeaterView>>(emptyList())
    override val heaters: StateFlow<List<HeaterView>> = _heaters
    override val connection: StateFlow<ConnectionState> = MutableStateFlow(ConnectionState(online = true))
    private val _commands = MutableStateFlow<Map<String, CommandUi>>(emptyMap())
    override val commands: StateFlow<Map<String, CommandUi>> = _commands
    override val isRemote = false
    private var job: Job? = null

    /** Start mirroring the database and link status into [heaters]; safe to call twice. */
    override fun start() {
        if (job?.isActive == true) return
        job = scope.launch { observe() }
    }

    override fun stop() {
        job?.cancel()
        job = null
    }

    private suspend fun observe() {
        val hours = app.settings.avgHours
        val avgs = flow {
            while (true) {
                emit(System.currentTimeMillis() - hours * 3_600_000L)
                delay(60_000)
            }
        }.flatMapLatest { app.db.readings().avgRoomTemp(it) }
        val rssi = flow {
            while (true) {
                emit(System.currentTimeMillis() - 120_000L)
                delay(30_000)
            }
        }.flatMapLatest { app.db.rssi().recent(it) }

        combine(
            app.heaters.list,
            app.db.readings().latest(),
            app.controller.status,
            avgs,
            rssi,
        ) { list, latest, status, avgRows, rssiRows ->
            list.map { h ->
                val r = latest.firstOrNull { it.heaterId == h.id }
                HeaterView(
                    label = h.label,
                    key = h.id,
                    roomTemp = r?.roomTemp,
                    setpoint = r?.setpoint,
                    mode = modeString(r),
                    heating = r?.heating,
                    watts = r?.watts,
                    ts = r?.ts ?: 0L,
                    error = status[h.id]?.lastError,
                    avg = avgRows.firstOrNull { it.heaterId == h.id }?.avg,
                    rssi = rssiRows.firstOrNull { it.heaterId == h.id }?.rssi,
                )
            }
        }.collect { _heaters.value = it }
    }

    private fun modeString(r: Reading?): String = when {
        r == null -> "?"
        r.off -> "off"
        else -> r.mode?.let { Dimplex.modeName(it).lowercase() } ?: "?"
    }

    override suspend fun pollAll() = app.controller.pollAll()

    override suspend fun history(key: String, hours: Int): List<HistoryPoint> {
        val since = System.currentTimeMillis() - hours * 3_600_000L
        val readings = app.db.readings().history(key, since).first()
        val radio = app.db.rssi().history(key, since).first()
        return readings.map { r ->
            val near = radio.minByOrNull { abs(it.ts - r.ts) }
            HistoryPoint(r.ts, r.roomTemp, r.setpoint, r.heating, near?.rssi?.toDouble())
        }
    }

    override suspend fun setTemp(key: String, temp: Int) {
        val h = heater(key) ?: return
        runCommand(key, "Set $temp °C") { onStage -> app.controller.setTemp(h, temp, onStage) }
    }

    override suspend fun setMode(key: String, mode: String) {
        val h = heater(key) ?: return
        if (mode == "off") {
            runCommand(key, "Mode: Off") { onStage -> app.controller.off(h, onStage) }
            return
        }
        val m = Dimplex.modeFromName(mode) ?: return
        runCommand(key, "Mode: " + mode.replaceFirstChar { it.uppercase() }) { onStage ->
            app.controller.setMode(h, m, onStage)
        }
    }

    override suspend fun refresh(key: String) {
        val h = heater(key) ?: return
        runCommand(key, "Refresh") { onStage -> app.controller.poll(h, onStage) }
    }

    /**
     * Run one BLE command and publish its [CommandTracker] stages in [commands], so local mode shows
     * the same progress strip as a remote hub. Failures stay visible (with the error) until the next
     * command for that heater; successes clear the entry.
     */
    private suspend fun runCommand(key: String, action: String, block: suspend ((String) -> Unit) -> Unit) {
        val started = System.currentTimeMillis()
        _commands.update {
            it + (key to CommandUi(
                id = started.toString(),
                action = action,
                stages = listOf(CommandTracker.RECEIVED),
                stage = CommandTracker.RECEIVED,
                startedTs = started,
            ))
        }
        val onStage: (String) -> Unit = { stage ->
            _commands.update { m ->
                m[key]?.let { c -> m + (key to c.copy(stage = stage, stages = c.stages + stage)) } ?: m
            }
        }
        try {
            block(onStage)
            _commands.update { it - key }
        } catch (e: CancellationException) {
            _commands.update { it - key }
            throw e
        } catch (e: Exception) {
            _commands.update { m ->
                m[key]?.let { c ->
                    m + (key to c.copy(
                        stage = CommandTracker.FAILED,
                        stages = c.stages + CommandTracker.FAILED,
                        failed = true,
                        error = e.message ?: e.javaClass.simpleName,
                    ))
                } ?: m
            }
            throw e
        }
    }

    // Observability for the harness dump: the observe loop and the commands on screen.
    fun debugJobs(): Map<String, Any?> = mapOf(
        "observe" to (job?.isActive == true),
        "commands" to _commands.value.mapValues { it.value.stage },
    )

    private fun heater(key: String) = app.heaters.byId(key) ?: app.heaters.byLabel(key)
}
