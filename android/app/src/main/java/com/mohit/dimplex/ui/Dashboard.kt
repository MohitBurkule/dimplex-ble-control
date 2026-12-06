package com.mohit.dimplex.ui

import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.mohit.dimplex.app
import com.mohit.dimplex.ble.Dimplex
import com.mohit.dimplex.ble.Pairing
import com.mohit.dimplex.data.CommandUi
import com.mohit.dimplex.data.ConnectionState
import com.mohit.dimplex.data.HeaterView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Ticks so "3m ago" labels and hour windows stay fresh without another flow. */
@Composable
fun rememberNow(periodMs: Long = 10_000): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(periodMs) { while (true) { delay(periodMs); now = System.currentTimeMillis() } }
    return now
}

fun ageText(ts: Long, now: Long): String {
    val s = (now - ts) / 1000
    return when { s < 60 -> "${s}s ago"; s < 3600 -> "${s / 60}m ago"; s < 86400 -> "${s / 3600}h ago"; else -> "${s / 86400}d ago" }
}

/**
 * Heater overview. The same screen serves local BLE data and a remote hub: everything comes from
 * [com.mohit.dimplex.data.HeaterSource], which is either the phone's own radios or a hub's API.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(nav: NavController) {
    val ctx = LocalContext.current
    val app = ctx.app
    val source = app.source
    val remote = source.isRemote
    val heaters by source.heaters.collectAsState()
    val conn by source.connection.collectAsState()
    val commands by source.commands.collectAsState()
    val prompt by Pairing.pinPrompt.collectAsState()
    val scope = rememberCoroutineScope()
    val now = rememberNow()
    val avgHours = if (remote) 24 else app.settings.avgHours
    // "Reconnected to <hub>" for exactly 3 s after a recovery, then it disappears on its own.
    var reconnectedAt by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(conn.reconnectedAt) {
        val at = conn.reconnectedAt
        reconnectedAt = at
        if (at == null) return@LaunchedEffect
        delay(3_000)
        if (reconnectedAt == at) reconnectedAt = null
    }

    Scaffold(topBar = {
        TopAppBar(title = { Text(if (remote) "Dimplex (remote hub)" else "Dimplex Heaters") }, actions = {
            IconButton(onClick = {
                ctx.app.appScope.launch {
                    try { source.pollAll() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { Toast.makeText(ctx, "Refresh failed: ${e.message}", Toast.LENGTH_LONG).show() }
                }
            }) { Icon(Icons.Default.Refresh, "Refresh all") }
            if (remote) {
                IconButton(onClick = { nav.navigate("logs") }) { Icon(Icons.Default.Info, "Hub logs") }
            } else {
                IconButton(onClick = { nav.navigate("timeline") }) { Icon(Icons.Default.Timeline, "Room timeline") }
                IconButton(onClick = { nav.navigate("floorplan") }) { Icon(Icons.Default.Map, "Floorplan") }
                IconButton(onClick = { nav.navigate("heaters") }) { Icon(Icons.Default.List, "Heaters") }
            }
            IconButton(onClick = { nav.navigate("settings") }) { Icon(Icons.Default.Settings, "Settings") }
        })
    }) { pad ->
        LazyColumn(Modifier.fillMaxSize().padding(pad).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (remote) {
                if (!conn.online) item { UnreachableBanner(conn, now) }
                if (reconnectedAt != null && conn.online) item { ReconnectedBanner(conn) }
                item {
                    RemoteHubsCard(onRefresh = {
                        app.appScope.launch {
                            try {
                                app.remote.kick()
                                source.pollAll()
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Toast.makeText(ctx, "Refresh failed: ${e.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    })
                }
            } else {
                item {
                    val nearest = heaters.filter { it.rssi != null }.maxByOrNull { it.rssi ?: Double.NEGATIVE_INFINITY }
                    Text(
                        nearest?.let { "You are probably near: ${it.label} (%.0f dBm)".format(it.rssi!!) }
                            ?: "Nearest heater: no recent RSSI",
                        style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
            item { com.mohit.dimplex.update.UpdateCard() }
            if (heaters.isEmpty()) {
                item {
                    Text(
                        if (remote) "No heaters reported by the hub yet (check the address and token in Settings)."
                        else "No heaters configured. Tap the list icon to import a JSON config or add one.",
                    )
                }
            }
            items(heaters, key = { it.key }) { v ->
                HeaterCard(
                    view = v,
                    avgHours = avgHours,
                    now = now,
                    // Readings older than 3 poll intervals mean the hub stopped refreshing them.
                    staleAfterMs = 3L * 60_000L * conn.pollIntervalSec.coerceAtLeast(1),
                    cmd = commands[v.key],
                    onOpen = { nav.navigate("detail/" + Uri.encode(v.key)) },
                    onTimer = if (source.supportsTimer) ({ nav.navigate("timer/" + v.key) }) else null,
                )
            }
        }
    }

    if (!remote) {
        prompt?.let { (label, pin) ->
            AlertDialog(onDismissRequest = {}, confirmButton = { TextButton(onClick = { Pairing.pinPrompt.value = null }) { Text("OK") } },
                title = { Text("Pairing $label") },
                text = { Text("If Android asks for a PIN, enter:\n\n$pin", style = MaterialTheme.typography.titleLarge) })
        }
    }
}

/** Shown when the hub cannot be reached: the cards below are the last data, marked stale. */
@Composable
private fun UnreachableBanner(conn: ConnectionState, now: Long) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val clock = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                conn.offlineSince?.let { "Hub unreachable since ${clock.format(Date(it))} — retrying" }
                    ?: "Hub unreachable — retrying",
                style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Text(
                (conn.lastOkTs?.let { "last contact ${ageText(it, now)}" } ?: "no data received yet") +
                    (conn.lastError?.let { " · $it" } ?: ""),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer,
            )
            OutlinedButton(onClick = {
                ctx.app.appScope.launch {
                    try { ctx.app.source.pollAll() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { Toast.makeText(ctx, e.message, Toast.LENGTH_LONG).show() }
                }
            }) { Text("Retry now") }
        }
    }
}

/** Briefly confirms a recovery: the hub answered again after being unreachable. */
@Composable
private fun ReconnectedBanner(conn: ConnectionState) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Text(
            "Reconnected to ${conn.hubName?.takeIf { it.isNotBlank() } ?: "the hub"}",
            Modifier.padding(12.dp),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HeaterCard(
    view: HeaterView,
    avgHours: Int,
    now: Long,
    staleAfterMs: Long,
    cmd: CommandUi?,
    onOpen: () -> Unit,
    onTimer: (() -> Unit)?,
) {
    val ctx = LocalContext.current
    val source = ctx.app.source
    val scope = rememberCoroutineScope()
    var slider by remember(view.setpoint) { mutableFloatStateOf((view.setpoint ?: 20).toFloat()) }
    // The last command, so the Retry button on a failed one runs the same thing again.
    var lastCommand by remember(view.key) { mutableStateOf<suspend () -> Unit>({}) }
    val busy = cmd?.running == true

    fun run(desc: String, block: suspend () -> Unit) = ctx.app.appScope.launch {
        lastCommand = block
        try { block() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { Toast.makeText(ctx, "$desc failed: ${e.message}", Toast.LENGTH_LONG).show() }
    }

    Card(Modifier.fillMaxWidth().clickable(onClick = onOpen)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(view.label, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                Text(view.rssi?.let { "%.0f dBm".format(it) } ?: "— dBm", style = MaterialTheme.typography.labelMedium)
            }
            Row(verticalAlignment = Alignment.Bottom) {
                Text(view.roomTemp?.let { "%.1f °C".format(it) } ?: "? °C", style = MaterialTheme.typography.displaySmall)
                Spacer(Modifier.width(12.dp))
                Text("avg ${avgHours}h: " + (view.avg?.let { "%.1f °C".format(it) } ?: "—"), style = MaterialTheme.typography.titleMedium)
            }
            val modeLabel = view.mode.replaceFirstChar { it.uppercase() }
            Text(buildString {
                append(if (view.mode == "off") "Off" else "Target ${view.setpoint ?: "?"} °C  ·  $modeLabel")
                view.watts?.let { if (it > 0) append("  ·  ~$it W") }
                if (view.heating == true) append("  ·  heating")
            }, style = MaterialTheme.typography.bodyLarge)
            Text(
                "updated " + (if (view.ts > 0) ageText(view.ts, now) else "never") +
                    (view.owner?.let { "  ·  hub $it" } ?: "") +
                    (if (view.stale || (view.ts > 0 && now - view.ts > staleAfterMs)) "  ·  stale" else ""),
                style = MaterialTheme.typography.labelSmall,
                color = if (view.ts > 0 && now - view.ts > staleAfterMs) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurface,
            )
            view.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall) }

            if (cmd != null) {
                CommandProgressCard(cmd, onRetry = if (cmd.failed) ({ val prev = lastCommand; run("Retry") { prev() } }) else null)
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(
                    enabled = !busy,
                    onClick = { slider = (slider - 1).coerceAtLeast(Dimplex.MIN_TEMP.toFloat()); run("Set temp") { source.setTemp(view.key, slider.toInt()) } },
                ) { Text("−") }
                Slider(value = slider, onValueChange = { slider = it.toInt().toFloat() },
                    enabled = !busy,
                    valueRange = Dimplex.MIN_TEMP.toFloat()..Dimplex.MAX_TEMP.toFloat(), steps = 22,
                    onValueChangeFinished = { run("Set temp") { source.setTemp(view.key, slider.toInt()) } },
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp))
                OutlinedButton(
                    enabled = !busy,
                    onClick = { slider = (slider + 1).coerceAtMost(Dimplex.MAX_TEMP.toFloat()); run("Set temp") { source.setTemp(view.key, slider.toInt()) } },
                ) { Text("+") }
            }
            Text("Target ${slider.toInt()} °C", style = MaterialTheme.typography.labelMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("manual" to "Manual", "eco" to "Eco", "frost" to "Frost", "timer" to "Timer").forEach { (mode, name) ->
                    FilterChip(selected = view.mode == mode, enabled = !busy, onClick = { run("Set mode") { source.setMode(view.key, mode) } }, label = { Text(name) })
                }
                FilterChip(selected = view.mode == "off", enabled = !busy, onClick = { run("Off") { source.setMode(view.key, "off") } }, label = { Text("Off") })
                if (onTimer != null) TextButton(onClick = onTimer) { Text("Edit timer") }
                TextButton(enabled = !busy, onClick = { run("Refresh") { source.refresh(view.key) } }) { Text("Refresh") }
            }
        }
    }
}
