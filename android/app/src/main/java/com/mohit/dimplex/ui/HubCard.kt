package com.mohit.dimplex.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.mohit.dimplex.app
import com.mohit.dimplex.hub.HubInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Live hub telemetry for the Settings screen (refreshed every 10 s while shown). */
@Composable
fun HubStatusCard() {
    val ctx = LocalContext.current
    val info by produceState<HubInfo?>(initialValue = null) {
        while (true) {
            val fresh = runCatching { withContext(Dispatchers.IO) { ctx.app.cluster.localInfo() } }.getOrNull()
            if (fresh != null) value = fresh
            delay(10_000L)
        }
    }
    Column(Modifier.fillMaxWidth()) {
        Text("Hub status", style = MaterialTheme.typography.titleSmall)
        val i = info
        if (i == null) {
            Text("loading…", style = MaterialTheme.typography.bodySmall)
            return@Column
        }
        val bat = i.battery
        val batText = (bat.percent?.let { "$it%" } ?: "unknown") + (if (bat.charging) ", charging" else "") +
            " (" + bat.plugged + ")" + (bat.tempC?.let { ", %.1f °C".format(it) } ?: "") + ", " + bat.health
        val wifi = i.wifi
        val wifiText = wifi.ssid + (wifi.rssiDbm?.let { " $it dBm" } ?: "") +
            (wifi.linkMbps?.let { " · $it Mbps" } ?: "") + (if (wifi.connected) "" else " (not connected)")
        val net = i.network
        val tsText = if (net.tailscaleUp) "up" + (net.tailscaleIp?.let { " $it" } ?: "") else "down"
        val lines = listOf(
            "${i.hubName} · ${i.appVersion} · up ${i.uptimeSec / 60} min",
            "Battery: $batText",
            "Wi-Fi: $wifiText",
            "Tailscale: $tsText · Bluetooth ${if (i.bluetooth.enabled) "on" else "off"}",
            "Memory: ${i.memory.freeMb} of ${i.memory.totalMb} MB free",
        )
        lines.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        i.heaters.forEach { h ->
            val owner = if (h.ownedByThisHub) "owner" else "not owner"
            val rssi = h.rssiDbm?.let { ", $it dBm" } ?: ""
            val err = if (h.failCount > 0) ", ${h.failCount} failed" + (h.lastError?.let { " (last: $it)" } ?: "") else ""
            Text("${h.label}: $owner$rssi, ok ${h.okCount}$err", style = MaterialTheme.typography.bodySmall)
        }
    }
}
