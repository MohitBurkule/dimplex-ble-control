package com.mohit.dimplex.ble

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.util.Log
import com.mohit.dimplex.app
import com.mohit.dimplex.ble.radio.HeaterLink
import com.mohit.dimplex.ble.radio.RadioProvider
import com.mohit.dimplex.data.AppDb
import com.mohit.dimplex.data.HeaterConfig
import com.mohit.dimplex.data.HeaterStore
import com.mohit.dimplex.data.Reading
import com.mohit.dimplex.data.RssiSample
import com.mohit.dimplex.data.Settings
import com.mohit.dimplex.hub.CommandTracker
import com.mohit.dimplex.hub.HubLog
import com.mohit.dimplex.trace.Trace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

data class LinkStatus(
    val busy: Boolean = false, val lastError: String? = null, val failures: Int = 0, val model: String? = null,
    /** Heater clock (epoch ms, local zone) and the phone time when it was read. */
    val clock: Long? = null, val clockReadAt: Long? = null,
    val preemptive: Boolean? = null, val openWindow: Boolean? = null,
)

/**
 * All heater I/O goes through here. The shared [BleLock] mutex ensures only one GATT connection at a
 * time — polling, UI, Tasker and the hub server all queue here; each operation connects, does its work,
 * and disconnects so other clients (the Dimplex phone app) can connect.
 *
 * The radio itself is reached through [HeaterRadio][com.mohit.dimplex.ble.radio.HeaterRadio], so a
 * test harness can substitute a simulated one without changing anything below.
 */
@SuppressLint("MissingPermission")
class HeaterController(private val ctx: Context, private val db: AppDb, private val store: HeaterStore, private val settings: Settings) {
    private val _status = MutableStateFlow<Map<String, LinkStatus>>(emptyMap())
    val status: StateFlow<Map<String, LinkStatus>> = _status

    private fun setStatus(id: String, f: (LinkStatus) -> LinkStatus) {
        _status.update { it + (id to f(it[id] ?: LinkStatus())) }
        val s = _status.value[id] ?: return
        Trace.state(
            "hc.status." + id,
            "busy=" + s.busy + " err=" + s.lastError + " fail=" + s.failures +
                " model=" + s.model + " clock=" + s.clock + " pre=" + s.preemptive + " owd=" + s.openWindow,
        )
    }

    /**
     * Run [block] holding the Bluetooth lock. [onStage] reports progress to the caller (the hub's
     * command tracker, or the app's local command UI): queued while waiting for the Bluetooth lock,
     * then connecting. The block itself reports writing and verifying.
     */
    private suspend fun <T> withHeater(
        h: HeaterConfig,
        onStage: (String) -> Unit = {},
        block: suspend (HeaterLink) -> T,
    ): T {
        val stage: (String) -> Unit = { s ->
            Trace.event("cmd.stage", "heater" to h.label, "stage" to s)
            onStage(s)
        }
        stage(CommandTracker.QUEUED)
        return Trace.span("ble.session", "heater" to h.label, "addr" to h.address) {
            BleLock.withLock(h.label) {
                stage(CommandTracker.CONNECTING)
                if (!RadioProvider.radio.isEnabled()) throw GattException("bluetooth off")
                setStatus(h.id) { it.copy(busy = true) }
                try {
                    // Bonding retries for up to its own budget; the timeout here is a last resort so a
                    // system pairing dialog left open can never block the Bluetooth lock forever.
                    val bonded = withTimeoutOrNull(PAIR_TIMEOUT_MS) {
                        RadioProvider.radio.ensureBonded(h.address, h.label, h.pin)
                    } ?: false
                    if (!bonded) throw GattException("pairing failed")
                    var last: Throwable? = null
                    // First connection attempt sometimes fails; retry with short backoff.
                    for (attempt in 0 until 3) {
                        if (attempt > 0) delay(1_000L * attempt * attempt + 500)
                        val link = try {
                            Trace.span("ble.connect", "heater" to h.label, "attempt" to attempt + 1) {
                                RadioProvider.radio.open(h.address)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            last = e
                            Log.w(TAG, "${h.label}: connect attempt ${attempt + 1} failed: ${e.message}")
                            HubLog.warn(HubLog.BLE, "connect attempt ${attempt + 1} failed: ${e.message}", h.label)
                            Trace.event("ble.connect.failed", "heater" to h.label, "attempt" to attempt + 1, "err" to e.message)
                            continue
                        }
                        try {
                            val r = block(TracingLink(h, link))
                            setStatus(h.id) { it.copy(lastError = null, failures = 0) }
                            ctx.app.hub.markOk(h)
                            if (attempt > 0) HubLog.info(HubLog.BLE, "succeeded on attempt ${attempt + 1}", h.label)
                            return@withLock r
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            // The heater often drops the link right after applying a change, or a write/read
                            // times out. Every command writes absolute values, so redo it on a fresh connection.
                            last = e
                            Log.w(TAG, "${h.label}: command attempt ${attempt + 1} failed: ${e.message}")
                            HubLog.warn(HubLog.BLE, "command attempt ${attempt + 1} failed (${e.message}), retrying", h.label)
                            Trace.event("ble.attempt.failed", "heater" to h.label, "attempt" to attempt + 1, "err" to e.message)
                            stage(CommandTracker.CONNECTING)
                            continue
                        } finally {
                            link.close()
                        }
                    }
                    throw last ?: GattException("connect failed")
                } catch (e: Throwable) {
                    if (e !is CancellationException) {
                        val msg = e.message ?: e.javaClass.simpleName
                        setStatus(h.id) { it.copy(lastError = msg, failures = it.failures + 1) }
                        HubLog.error(HubLog.BLE, "link failed: $msg", h.label)
                        ctx.app.hub.markFail(h, msg)
                        Trace.event("ble.session.failed", "heater" to h.label, "err" to msg)
                    }
                    throw e
                } finally {
                    setStatus(h.id) { it.copy(busy = false) }
                }
            }
        }
    }

    // Every GATT read/write/rssi of a session is traced with its uuid, payload, duration and result.
    private class TracingLink(private val h: HeaterConfig, private val inner: HeaterLink) : HeaterLink {
        override suspend fun read(uuid: UUID): ByteArray {
            if (!Trace.enabled) return inner.read(uuid)
            val t0 = System.nanoTime()
            return try {
                val v = inner.read(uuid)
                Trace.event(
                    "ble.op", "heater" to h.label, "op" to "read", "uuid" to uuid.toString(),
                    "hex" to Trace.hexBrief(v), "ms" to Trace.millis(t0),
                )
                v
            } catch (e: Throwable) {
                Trace.event(
                    "ble.op", "heater" to h.label, "op" to "read", "uuid" to uuid.toString(),
                    "ms" to Trace.millis(t0), "err" to Trace.describe(e),
                )
                throw e
            }
        }

        override suspend fun write(uuid: UUID, value: ByteArray) {
            if (!Trace.enabled) return inner.write(uuid, value)
            val t0 = System.nanoTime()
            try {
                inner.write(uuid, value)
                Trace.event(
                    "ble.op", "heater" to h.label, "op" to "write", "uuid" to uuid.toString(),
                    "hex" to Trace.hexBrief(value), "ms" to Trace.millis(t0),
                )
            } catch (e: Throwable) {
                Trace.event(
                    "ble.op", "heater" to h.label, "op" to "write", "uuid" to uuid.toString(),
                    "hex" to Trace.hexBrief(value), "ms" to Trace.millis(t0), "err" to Trace.describe(e),
                )
                throw e
            }
        }

        override suspend fun rssi(): Int {
            if (!Trace.enabled) return inner.rssi()
            val t0 = System.nanoTime()
            return try {
                val v = inner.rssi()
                Trace.event("ble.op", "heater" to h.label, "op" to "rssi", "value" to v, "ms" to Trace.millis(t0))
                v
            } catch (e: Throwable) {
                Trace.event(
                    "ble.op", "heater" to h.label, "op" to "rssi", "ms" to Trace.millis(t0),
                    "err" to Trace.describe(e),
                )
                throw e
            }
        }

        override fun close() = inner.close()
        override val disconnected: Boolean get() = inner.disconnected
    }

    /** Read everything of interest from an open session and persist it. */
    private suspend fun readAll(h: HeaterConfig, s: HeaterLink): Reading {
        suspend fun <T> opt(f: suspend () -> T): T? = try { f() } catch (e: CancellationException) { throw e } catch (e: Exception) {
            Log.w(TAG, "${h.label}: ${e.message}")
            HubLog.warn(HubLog.BLE, "read/write failed: ${e.message}", h.label)
            null
        }
        if (_status.value[h.id]?.model == null) {
            val m = opt { Dimplex.model(s.read(Dimplex.MODEL)) }
            setStatus(h.id) { it.copy(model = m) }
        }
        val mode = opt { Dimplex.u8(s.read(Dimplex.HEATING_MODE), 0) }
        val sp = opt { Dimplex.le16(s.read(Dimplex.TARGET_TEMP)) }
        val room = opt { s.write(Dimplex.ROOM_TEMP, Dimplex.ROOM_TEMP_REQ); Dimplex.roomTemp(s.read(Dimplex.ROOM_TEMP)) }
        // Elements 1..2 reply [n, active, demand%]
        val elems = opt {
            (1..2).mapNotNull { n ->
                s.write(Dimplex.ELEMENT_STATE, Dimplex.elementReq(n))
                val r = s.read(Dimplex.ELEMENT_STATE)
                if (r.size >= 3 && r[0].toInt() == n) Pair(r[1].toInt() != 0, r[2].toInt() and 0xff) else null
            }
        }
        val heating = elems?.any { it.first }
        val rated = opt { Dimplex.le16(s.read(Dimplex.POWER_LOADING)) }
        val watts = if (rated != null && elems != null) rated * (elems.filter { it.first }.maxOfOrNull { it.second } ?: 0) / 100 else null
        val off = mode == Dimplex.MODE_TIMER && (opt {
            s.write(Dimplex.SCHEDULE, Dimplex.scheduleReadCmd(0)); kotlinx.coroutines.delay(400)
            Dimplex.isOffSchedule(s.read(Dimplex.SCHEDULE))
        } ?: false)
        val err = opt { Dimplex.u8(s.read(Dimplex.ERROR), 0) }
        val clock = opt { Dimplex.clock(s.read(Dimplex.CLOCK)) }
        val pre = opt { Dimplex.u8(s.read(Dimplex.PREEMPTIVE), 0)?.let { it != 0 } }
        val owd = opt { Dimplex.u8(s.read(Dimplex.OPEN_WINDOW), 0)?.let { it != 0 } }
        val readAt = System.currentTimeMillis()
        setStatus(h.id) { it.copy(clock = clock, clockReadAt = readAt, preemptive = pre, openWindow = owd) }
        if (settings.autoSyncClock && (clock == null || kotlin.math.abs(clock - readAt) > 2 * 60_000)) {
            opt { s.write(Dimplex.CLOCK, Dimplex.clockCmd()); Dimplex.clock(s.read(Dimplex.CLOCK)) }?.let { c ->
                setStatus(h.id) { it.copy(clock = c, clockReadAt = System.currentTimeMillis()) }
            }
        }
        opt { s.rssi() }?.let { db.rssi().insert(RssiSample(heaterId = h.id, ts = System.currentTimeMillis(), rssi = it, source = "conn")) }
        if (mode == null && sp == null && room == null) throw GattException("no data read (not paired?)")
        val r = Reading(heaterId = h.id, ts = System.currentTimeMillis(), mode = mode, setpoint = sp, roomTemp = room, heating = heating, error = err, watts = watts, off = off, hubId = settings.hubId)
        db.readings().insert(r)
        broadcastState(h, r)
        return r
    }

    suspend fun poll(h: HeaterConfig, onStage: (String) -> Unit = {}): Reading = Trace.span("poll.heater", "heater" to h.label) {
        val r = withHeater(h, onStage) { s ->
            onStage(CommandTracker.VERIFYING)
            readAll(h, s)
        }
        HubLog.info(
            HubLog.BLE,
            "poll ok: mode=${if (r.off) "off" else r.mode} target=${r.setpoint} room=${r.roomTemp} " +
                "heating=${r.heating} watts=${r.watts}",
            h.label,
        )
        r
    }

    /** Set target temperature (leaves Frost first by switching to Eco), then read back. */
    suspend fun setTemp(h: HeaterConfig, temp: Int, onStage: (String) -> Unit = {}): Reading = withHeater(h, onStage) { s ->
        val t = temp.coerceIn(Dimplex.MIN_TEMP, Dimplex.MAX_TEMP)
        val mode = runCatching { Dimplex.u8(s.read(Dimplex.HEATING_MODE), 0) }.getOrNull()
        onStage(CommandTracker.WRITING)
        if (mode == Dimplex.MODE_FROST || mode == Dimplex.MODE_TIMER) s.write(Dimplex.HEATING_MODE, Dimplex.modeCmd(Dimplex.MODE_ECO))
        s.write(Dimplex.TARGET_TEMP, Dimplex.tempCmd(t))
        onStage(CommandTracker.VERIFYING)
        readAll(h, s)
    }

    /**
     * Set mode. Manual/Eco are distinguished by setpoint on these heaters, so we also nudge the setpoint
     * into the right band if needed (Manual >= 20, Eco <= 19).
     */
    suspend fun setMode(h: HeaterConfig, mode: Int, onStage: (String) -> Unit = {}): Reading = withHeater(h, onStage) { s ->
        onStage(CommandTracker.WRITING)
        s.write(Dimplex.HEATING_MODE, Dimplex.modeCmd(mode))
        if (mode == Dimplex.MODE_MANUAL || mode == Dimplex.MODE_ECO) {
            val sp = runCatching { Dimplex.le16(s.read(Dimplex.TARGET_TEMP)) }.getOrNull()
            if (sp != null) {
                if (mode == Dimplex.MODE_MANUAL && sp < 20) s.write(Dimplex.TARGET_TEMP, Dimplex.tempCmd(20))
                if (mode == Dimplex.MODE_ECO && sp > 19) s.write(Dimplex.TARGET_TEMP, Dimplex.tempCmd(19))
            }
        }
        onStage(CommandTracker.VERIFYING)
        readAll(h, s)
    }

    suspend fun syncClock(h: HeaterConfig): Reading = withHeater(h) { s ->
        s.write(Dimplex.CLOCK, Dimplex.clockCmd())
        readAll(h, s)
    }

    suspend fun setPreemptive(h: HeaterConfig, on: Boolean): Reading = withHeater(h) { s ->
        s.write(Dimplex.PREEMPTIVE, byteArrayOf(if (on) 1 else 0))
        readAll(h, s)
    }

    /** Read-modify-write: only byte0 (enabled) of the 9-byte OpenWindowDetection value changes. */
    suspend fun setOpenWindow(h: HeaterConfig, on: Boolean): Reading = withHeater(h) { s ->
        val cur = s.read(Dimplex.OPEN_WINDOW)
        if (cur.isEmpty()) throw GattException("empty open-window value")
        val v = cur.clone(); v[0] = if (on) 1 else 0
        s.write(Dimplex.OPEN_WINDOW, v)
        readAll(h, s)
    }

    /** True off: write the off schedule to all 7 days, then switch to User Timer. Overwrites the timer schedule. */
    suspend fun off(h: HeaterConfig, onStage: (String) -> Unit = {}): Reading = withHeater(h, onStage) { s ->
        onStage(CommandTracker.WRITING)
        for (day in 0..6) { s.write(Dimplex.SCHEDULE, Dimplex.offScheduleCmd(day)); kotlinx.coroutines.delay(300) }
        s.write(Dimplex.HEATING_MODE, Dimplex.timerCmd())
        kotlinx.coroutines.delay(500)
        onStage(CommandTracker.VERIFYING)
        readAll(h, s)
    }

    /** Read the 7-day schedule (day 0..6), raw slots including dummies. */
    suspend fun readSchedule(h: HeaterConfig): List<List<Dimplex.Slot>> = withHeater(h) { s -> readDays(s) }

    private suspend fun readDays(s: HeaterLink): List<List<Dimplex.Slot>> = (0..6).map { day ->
        s.write(Dimplex.SCHEDULE, Dimplex.scheduleReadCmd(day)); delay(400)
        Dimplex.parseSchedule(s.read(Dimplex.SCHEDULE)) ?: throw GattException("short schedule read (day $day)")
    }

    /**
     * Write user slots (per day, real slots only, max 4) then switch to User Timer and verify read-back.
     * Returns null on success or a mismatch description.
     */
    suspend fun writeSchedule(h: HeaterConfig, days: List<List<Dimplex.Slot>>): String? = withHeater(h) { s ->
        for (day in 0..6) { s.write(Dimplex.SCHEDULE, Dimplex.scheduleWriteCmd(day, days[day])); delay(300) }
        s.write(Dimplex.HEATING_MODE, Dimplex.timerCmd())
        delay(500)
        val back = readDays(s)
        val bad = (0..6).filter { d -> back[d] != Dimplex.padSlots(days[d]) }
        val mode = Dimplex.u8(s.read(Dimplex.HEATING_MODE), 0)
        readAll(h, s)
        when {
            bad.isNotEmpty() -> "schedule not accepted for day(s) ${bad.joinToString { DAYS[it] }}"
            mode != Dimplex.MODE_TIMER -> "mode is ${Dimplex.modeName(mode)}, not Timer"
            else -> null
        }
    }

    /**
     * Poll one heater with a hard [timeoutMs] ceiling, so a heater that accepts the connection and
     * then stops answering cannot stall the whole cycle. Returns null on success or the failure
     * message; a timeout counts as a failure (backoff, hub status and log) like any other error.
     * Cancelling the timeout unwinds [BleLock] through withLock, which releases the mutex.
     */
    suspend fun pollTimed(h: HeaterConfig, timeoutMs: Long = POLL_TIMEOUT_MS): String? =
        try {
            withTimeout(timeoutMs) { poll(h) }
            null
        } catch (e: TimeoutCancellationException) {
            val msg = "poll timed out after ${timeoutMs / 1000}s"
            setStatus(h.id) { it.copy(lastError = msg, failures = it.failures + 1, busy = false) }
            HubLog.error(HubLog.BLE, msg, h.label)
            ctx.app.hub.markFail(h, msg)
            Trace.event("poll.heater.timeout", "heater" to h.label, "ms" to timeoutMs)
            msg
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            e.message ?: e.javaClass.simpleName
        }

    /** Poll all heaters sequentially; failures are recorded in [status] and skipped. */
    suspend fun pollAll(skip: (HeaterConfig) -> Boolean = { false }) {
        for (h in store.list.value) {
            if (skip(h)) continue
            pollTimed(h)
        }
    }

    private fun broadcastState(h: HeaterConfig, r: Reading) {
        ctx.sendBroadcast(Intent(ACTION_STATE).apply {
            putExtra("label", h.label)
            putExtra("address", h.address)
            putExtra("ts", r.ts)
            r.mode?.let { putExtra("mode", it); putExtra("mode_name", if (r.off) "Off" else Dimplex.modeName(it)) }
            putExtra("off", r.off)
            r.setpoint?.let { putExtra("setpoint", it) }
            r.roomTemp?.let { putExtra("room_temp", it) }
            r.heating?.let { putExtra("heating", it) }
            r.error?.let { putExtra("error", it) }
        })
    }

    companion object {
        const val TAG = "DimplexCtl"
        val DAYS = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
        const val ACTION_STATE = "com.mohit.dimplex.STATE"
        /** Hard ceiling for one heater poll: 30 s of BLE work plus a pairing round. */
        const val POLL_TIMEOUT_MS = 90_000L

        /** Bonding gets less time than a whole poll, so a stuck pairing still ends in a failure. */
        const val PAIR_TIMEOUT_MS = 75_000L
    }
}
