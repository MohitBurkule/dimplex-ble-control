package com.mohit.dimplex.ble

import android.annotation.SuppressLint
import com.mohit.dimplex.ble.radio.RadioProvider
import com.mohit.dimplex.data.AppDb
import com.mohit.dimplex.data.RssiSample
import com.mohit.dimplex.trace.Trace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Continuous BLE scan filtered to known heater addresses; stores advertisement RSSI.
 * Samples are rate-limited per heater to one every [minIntervalMs]. Note heaters stop advertising
 * while connected, so there are gaps during polls.
 *
 * The scan itself comes from [RadioProvider], so the harness radio feeds advertisements here too.
 */
@SuppressLint("MissingPermission")
class RssiScanner(private val db: AppDb, private val scope: CoroutineScope, private val minIntervalMs: Long = 5_000) {
    private val last = HashMap<String, Long>()
    private var scan: AutoCloseable? = null
    private var addresses: Set<String> = emptySet()

    // True while a scan is registered with the radio (dump/observability).
    val running: Boolean get() = scan != null

    private fun record(address: String, rssi: Int) {
        val id = address.uppercase()
        val now = System.currentTimeMillis()
        synchronized(last) {
            if (now - (last[id] ?: 0) < minIntervalMs) return
            last[id] = now
        }
        Trace.event("ble.adv", "addr" to id, "rssi" to rssi)
        scope.launch { db.rssi().insert(RssiSample(heaterId = id, ts = now, rssi = rssi, source = "adv")) }
    }

    fun start(addrs: Set<String>) {
        if (scan != null && addrs == addresses) return
        stop()
        addresses = addrs
        if (addrs.isEmpty()) return
        scan = runCatching {
            RadioProvider.radio.scan(addrs) { address, rssi -> record(address, rssi) }
        }.onFailure { Trace.event("ble.scan.error", "err" to it.message) }.getOrNull()
    }

    fun stop() {
        val s = scan ?: return
        scan = null
        runCatching { s.close() }
    }
}
