package com.mohit.dimplex.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.mohit.dimplex.app
import com.mohit.dimplex.hub.HubDto
import com.mohit.dimplex.hub.PollDto

/**
 * Hub status of every hub in the home (GET /api/hubs): battery, charging, Wi-Fi, Tailscale and
 * version. Only meaningful in remote mode, where the hub's own view is all we have.
 */
@Composable
fun RemoteHubsCard(onRefresh: (() -> Unit)? = null) {
    val app = LocalContext.current.app
    val hubs by app.remote.hubs.collectAsState()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Hubs", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (onRefresh != null) TextButton(onClick = onRefresh) { Text("Refresh") }
            }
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
    val t = h.tailscale
    val now = rememberNow(30_000)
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
        "Tailscale " + (if (n?.tailscaleUp == true) "up " + (n?.tailscaleIp ?: "") else "down") +
            (t?.lastDownTs?.let { " · last down " + ageText(it, now) } ?: "") +
            (t?.downCountLast24h?.takeIf { it > 0 }?.let { " · $it outage(s) in 24 h" } ?: "") +
            " · v" + h.appVersion,
        style = MaterialTheme.typography.bodySmall,
        color = if (n?.tailscaleUp == false) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
    )
    val owned = h.heaters.count { it.ownedByThisHub }
    val failing = h.heaters.count { it.consecutiveFailures > 0 }
    Text(
        "$owned heaters · " + (if (failing > 0) "$failing failing" else "all ok"),
        style = MaterialTheme.typography.bodySmall,
    )
    h.poll?.let { p ->
        val overdue = p.nextCycleTs?.let { it < now - 3 * 60_000L } == true
        Text(
            pollText(p, now),
            style = MaterialTheme.typography.bodySmall,
            color = if (overdue || p.stalls > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** "Last poll 2m ago · next in 41 s · ok 3 / failed 0" — proof the hub's poll loop is alive. */
private fun pollText(p: PollDto, now: Long): String {
    val last = p.lastCycleTs?.let { "Last poll " + ageText(it, now) } ?: "Last poll: none yet"
    val next = p.nextCycleTs?.let { " · next in ${((it - now) / 1000).coerceAtLeast(0)} s" }.orEmpty()
    val counts = " · ok ${p.lastCycleOk} / failed ${p.lastCycleFailed}"
    val stalls = if (p.stalls > 0) " · ${p.stalls} stall(s)" else ""
    return last + next + counts + stalls
}
