package com.mohit.dimplex.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.mohit.dimplex.app
import com.mohit.dimplex.hub.HubDto

/**
 * Hub status of every hub in the home (GET /api/hubs): battery, charging, Wi-Fi, Tailscale and
 * version. Only meaningful in remote mode, where the hub's own view is all we have.
 */
@Composable
fun RemoteHubsCard() {
    val app = LocalContext.current.app
    val hubs by app.remote.hubs.collectAsState()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Hubs", style = MaterialTheme.typography.titleMedium)
            if (hubs.isEmpty()) Text("Reading hub status…", style = MaterialTheme.typography.bodySmall)
            hubs.forEachIndexed { i, hub ->
                if (i > 0) HorizontalDivider(Modifier.padding(vertical = 6.dp))
                HubLines(hub)
            }
        }
    }
}

@Composable
private fun HubLines(h: HubDto) {
    val b = h.battery
    val w = h.wifi
    val n = h.network
    Text(h.hubName.ifBlank { h.hubId.take(8) }, style = MaterialTheme.typography.titleSmall)
    Text(
        "Battery " + (b?.percent?.let { "$it%" } ?: "?") +
            (if (b?.charging == true) " · charging" else "") +
            (if (b?.plugged != null && b?.plugged != "none") " · ${b?.plugged}" else ""),
        style = MaterialTheme.typography.bodySmall,
    )
    Text(
        "Wi-Fi " + (if (w?.connected == true) "up" else "down") +
            (w?.ssid?.let { " · $it" } ?: "") +
            (w?.rssiDbm?.let { " · $it dBm" } ?: ""),
        style = MaterialTheme.typography.bodySmall,
    )
    Text(
        "Tailscale " + (if (n?.tailscaleUp == true) "up " + (n?.tailscaleIp ?: "") else "down") + " · v" + h.appVersion,
        style = MaterialTheme.typography.bodySmall,
    )
    val owned = h.heaters.count { it.ownedByThisHub }
    val failing = h.heaters.count { it.consecutiveFailures > 0 }
    Text(
        "$owned heaters · " + (if (failing > 0) "$failing failing" else "all ok"),
        style = MaterialTheme.typography.bodySmall,
    )
}
