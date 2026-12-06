package com.mohit.dimplex.ui

import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.mohit.dimplex.DimplexApp
import com.mohit.dimplex.app
import com.mohit.dimplex.data.HistoryResult
import com.mohit.dimplex.hub.EventDto
import com.mohit.dimplex.hub.HubLog
import com.mohit.dimplex.hub.eventDto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * One heater in depth: temperature and radio history plus the controls the mode allows. History
 * comes from the same [com.mohit.dimplex.data.HeaterSource] the dashboard uses, so a remote hub's
 * GET /api/history feeds the identical charts.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetailScreen(nav: NavController, id: String) {
    val ctx = LocalContext.current
    val app = ctx.app
    val source = app.source
    val remote = source.isRemote
    val all by source.heaters.collectAsState()
    // The route argument is percent-encoded on the way in; match it raw, decoded or by label.
    val decoded = Uri.decode(id)
    val view = all.firstOrNull { it.key == id || it.key == decoded }
        ?: all.firstOrNull { it.label.equals(id, true) || it.label.equals(decoded, true) }
    val key = view?.key ?: decoded
    val status by app.controller.status.collectAsState()
    val commands by source.commands.collectAsState()
    val cmd = commands[key]
    val conn by source.connection.collectAsState()
    val ranges = listOf("6h" to 6, "24h" to 24, "7d" to 168, "30d" to 720)
    var hours by remember { mutableIntStateOf(24) }
    val now = rememberNow(30_000)
    // Remote mode emits twice: the phone's cached points, then the hub-merged ones.
    var history by remember(key, hours) { mutableStateOf(HistoryResult()) }
    var historyError by remember(key, hours) { mutableStateOf<String?>(null) }
    val points = history.points
    val scope = rememberCoroutineScope()
    // The last command, so the Retry button on a failed one runs the same thing again.
    var lastCommand by remember(key) { mutableStateOf<suspend () -> Unit>({}) }

    // Reload when the range changes, every minute, and as soon as the hub is reachable again.
    LaunchedEffect(key, hours, now / 60_000, conn.online) {
        try {
            source.historyFlow(key, hours).collect { result ->
                history = result
                historyError = null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            historyError = e.message ?: "history unavailable"
        }
    }

    fun run(desc: String, block: suspend () -> Unit) = ctx.app.appScope.launch {
        lastCommand = block
        try { block() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { Toast.makeText(ctx, "$desc failed: ${e.message}", Toast.LENGTH_LONG).show() }
    }

    Scaffold(topBar = {
        TopAppBar(title = { Text(view?.label ?: decoded) }, navigationIcon = {
            IconButton(onClick = { nav.popBackStack() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        }, actions = {
            if (source.supportsTimer) {
                androidx.compose.material3.TextButton(onClick = { nav.navigate("timer/" + Uri.encode(key)) }) { Text("Timer") }
            }
            if (!remote) ExportButton(key)
        })
    }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).padding(12.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ranges.forEach { (n, v) -> FilterChip(selected = hours == v, onClick = { hours = v }, label = { Text(n) }) }
            }
            if (remote) {
                val clock = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
                Text(
                    "History: ${history.cachedCount} points, synced " +
                        (history.syncedTs?.let { clock.format(Date(it)) } ?: "never"),
                    style = MaterialTheme.typography.labelSmall,
                )
                if (history.cachedOnly) {
                    Text(
                        "Cached — hub offline",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
            historyError?.let { Text("History unavailable: $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            // A remote hub can legitimately have almost nothing stored for this range: say so instead
            // of drawing an empty chart that looks like a broken feature.
            if (remote && historyError == null && points.size < 2) {
                Text(
                    "Only ${points.size} reading(s) stored on the hub in this range",
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            val temps = points.mapNotNull { it.room }
            Text(
                if (temps.isEmpty()) "Room temp: no data in range"
                else "Room temp  min %.1f · avg %.1f · max %.1f °C  (%d samples)".format(temps.min(), temps.average(), temps.max(), temps.size),
                style = MaterialTheme.typography.titleSmall,
            )
            val since = now - hours * 3_600_000L
            LineChart("Temperature", listOf(
                Series("room", Color(0xFFE53935), points.mapNotNull { p -> p.room?.let { p.ts to it } }),
                Series("setpoint", Color(0xFF1E88E5), points.mapNotNull { p -> p.target?.let { p.ts to it.toDouble() } }, stepped = true),
            ), since, now, "°C")
            if (points.any { it.rssi != null }) {
                LineChart("Radio", listOf(
                    Series("rssi", Color(0xFF43A047), points.mapNotNull { p -> p.rssi?.let { p.ts to it } }),
                ), since, now, "dBm")
            }

            if (view != null) {
                // Same rule as the dashboard: older than 3 poll intervals means the hub stopped
                // refreshing this heater, whatever the hub still reports.
                val stale = view.stale || (view.ts > 0 && now - view.ts > 3L * 60_000L * conn.pollIntervalSec.coerceAtLeast(1))
                Text(
                    (if (view.mode == "off") "Off" else "Target ${view.setpoint ?: "?"} °C · ${view.mode}") +
                        (view.watts?.let { if (it > 0) " · ~$it W" else "" } ?: "") +
                        (if (view.heating == true) " · heating" else "") +
                        (if (view.ts > 0) " · updated " + ageText(view.ts, now) else "") +
                        (if (stale) " · stale" else "") +
                        (view.owner?.let { " · hub $it" } ?: ""),
                    style = MaterialTheme.typography.bodyLarge,
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = cmd?.running != true, onClick = { run("Set temp") { source.setTemp(view.key, (view.setpoint ?: 20) - 1) } }) { Text("−1 °C") }
                    OutlinedButton(enabled = cmd?.running != true, onClick = { run("Set temp") { source.setTemp(view.key, (view.setpoint ?: 20) + 1) } }) { Text("+1 °C") }
                    OutlinedButton(enabled = cmd?.running != true, onClick = { run("Refresh") { source.refresh(view.key) } }) { Text("Refresh") }
                }
                cmd?.let {
                    CommandProgressCard(it, onRetry = if (it.failed) ({ val prev = lastCommand; run("Retry") { prev() } }) else null)
                }
                view.error?.let { Text("Last error: $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }

            if (!remote && view != null) {
                Text("Heater clock", style = MaterialTheme.typography.titleMedium)
                val st = status[view.key]
                val clock = st?.clock
                val at = st?.clockReadAt
                if (clock == null || at == null) Text("Not read yet (refresh)")
                else {
                    val drift = (clock - at) / 1000
                    val fmt = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                    Text("${fmt.format(clock)}  ·  drift ${if (drift >= 0) "+" else "−"}${fmtDuration(abs(drift))}  (read ${ageText(at, now)})")
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val heater = app.heaters.byId(view.key)
                    OutlinedButton(onClick = { run("Sync clock") { heater?.let { app.controller.syncClock(it) } } }) { Text("Sync clock") }
                }

                Text("Adaptive settings", style = MaterialTheme.typography.titleMedium)
                ToggleRow("Adaptive start (pre-emptive heating)", st?.preemptive) { on ->
                    run("Adaptive start") { app.heaters.byId(view.key)?.let { app.controller.setPreemptive(it, on) } }
                }
                ToggleRow("Open window detection", st?.openWindow) { on ->
                    run("Open window") { app.heaters.byId(view.key)?.let { app.controller.setOpenWindow(it, on) } }
                }
                st?.model?.let { Text("Model: $it · ${app.heaters.byId(view.key)?.address ?: ""}", style = MaterialTheme.typography.labelSmall) }
            }

            HeaterLogSection(
                app = app,
                label = view?.label ?: decoded,
                remote = remote,
                hubName = conn.hubName,
                online = conn.online,
            )
        }
    }
}

/**
 * This heater's slice of the event log. In remote mode it is the HUB's log (GET /api/logs?heater=…),
 * locally the app's own events table, newest first, refreshed every 10 s.
 */
@Composable
private fun HeaterLogSection(app: DimplexApp, label: String, remote: Boolean, hubName: String?, online: Boolean) {
    var entries by remember(label, remote) { mutableStateOf<List<EventDto>>(emptyList()) }
    var error by remember(label, remote) { mutableStateOf<String?>(null) }
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }

    // Restarts when the connection flips, so a hub that came back fills the log immediately.
    LaunchedEffect(label, remote, online) {
        while (true) {
            try {
                entries = if (remote) {
                    app.remote.logs(category = null, limit = 200, heater = label)
                } else {
                    val since = System.currentTimeMillis() - 7 * 24 * 3_600_000L
                    app.db.events().query(since, null, null, null, label, 200).map { eventDto(it) }
                }
                error = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "log unavailable"
            }
            delay(10_000)
        }
    }

    Text(
        if (remote) "Log (from ${hubName ?: "hub"})" else "Log (local)",
        style = MaterialTheme.typography.titleMedium,
    )
    error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    if (entries.isEmpty() && error == null) {
        Text("No entries for this heater yet", style = MaterialTheme.typography.bodySmall)
    }
    entries.take(100).forEach { e ->
        Column {
            Text(
                fmt.format(Date(e.ts)) + "  " + e.category +
                    (if (e.heater.isNullOrBlank()) "" else "  [" + e.heater + "]"),
                style = MaterialTheme.typography.labelMedium,
                color = when (e.level) {
                    HubLog.ERROR -> MaterialTheme.colorScheme.error
                    HubLog.WARN -> MaterialTheme.colorScheme.tertiary
                    else -> MaterialTheme.colorScheme.onSurface
                },
            )
            Text(e.message, style = MaterialTheme.typography.bodySmall)
        }
        HorizontalDivider()
    }
}

@Composable
private fun ToggleRow(label: String, value: Boolean?, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label + if (value == null) " (unknown)" else "", Modifier.weight(1f))
        Switch(checked = value == true, enabled = value != null, onCheckedChange = onChange)
    }
}

fun fmtDuration(s: Long): String = when {
    s < 120 -> "${s}s"
    s < 7200 -> "${s / 60}m"
    s < 172800 -> "${s / 3600}h"
    s < 86400L * 730 -> "${s / 86400}d"
    else -> "${s / (86400L * 365)}y"
}
