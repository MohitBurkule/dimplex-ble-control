package com.mohit.dimplex.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.mohit.dimplex.app
import com.mohit.dimplex.data.normalizeHubUrl
import com.mohit.dimplex.hub.HubDto
import com.mohit.dimplex.hub.hubUrls
import com.mohit.dimplex.service.TrackerService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(nav: NavController) {
    val ctx = LocalContext.current
    val s = ctx.app.settings
    var service by remember { mutableStateOf(s.serviceEnabled) }
    var boot by remember { mutableStateOf(s.startOnBoot) }
    var scan by remember { mutableStateOf(s.scanEnabled) }
    var clockSync by remember { mutableStateOf(s.autoSyncClock) }
    var poll by remember { mutableStateOf(s.pollSeconds.toString()) }
    var avg by remember { mutableStateOf(s.avgHours.toString()) }
    var secret by remember { mutableStateOf(s.taskerSecret) }
    var hub by remember { mutableStateOf(s.hubEnabled) }
    var hubPort by remember { mutableStateOf(s.hubPort.toString()) }
    var hubToken by remember { mutableStateOf(s.hubToken) }
    var hubName by remember { mutableStateOf(s.hubName) }
    var peers by remember { mutableStateOf(s.peerHubsRaw) }
    var tele by remember { mutableStateOf<HubDto?>(null) }
    var remote by remember { mutableStateOf(s.remoteEnabled) }
    var remoteUrl by remember { mutableStateOf(s.remoteUrlRaw) }
    var remoteToken by remember { mutableStateOf(s.remoteToken) }
    var testResult by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    val owners = remember { mutableStateMapOf<String, String>() }
    val scope = rememberCoroutineScope()
    val remoteConn by ctx.app.remote.connection.collectAsState()

    LaunchedEffect(hub) {
        if (!hub) {
            tele = null
            return@LaunchedEffect
        }
        while (true) {
            tele = withContext(Dispatchers.IO) { runCatching { ctx.app.hub.hubDto() }.getOrNull() }
            delay(10_000)
        }
    }

    Scaffold(topBar = {
        TopAppBar(title = { Text("Settings") },
            navigationIcon = { IconButton(onClick = { nav.popBackStack() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } })
    }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            com.mohit.dimplex.update.UpdateCard(always = true)
            Row(verticalAlignment = Alignment.CenterVertically) { Text("Export history (all heaters, CSV)", Modifier.weight(1f)); ExportButton(null) }
            Toggle("Background tracking service", service) {
                service = it; s.serviceEnabled = it
                if (it) TrackerService.start(ctx) else TrackerService.stop(ctx)
            }
            Toggle("Start on boot", boot) { boot = it; s.startOnBoot = it }
            Toggle("Continuous RSSI scanning (presence)", scan) { scan = it; s.scanEnabled = it; if (service) { TrackerService.stop(ctx); TrackerService.start(ctx) } }
            Toggle("Auto-sync heater clocks (drift > 2 min)", clockSync) { clockSync = it; s.autoSyncClock = it }
            OutlinedTextField(poll, { poll = it; it.toIntOrNull()?.let { v -> s.pollSeconds = v } }, label = { Text("Poll interval (seconds, 15–3600)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(avg, { avg = it; it.toIntOrNull()?.let { v -> s.avgHours = v } }, label = { Text("Average temperature window (hours)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(secret, { secret = it; s.taskerSecret = it }, label = { Text("Tasker shared secret (empty = disabled)") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            Text("Tasker intents: see docs/tasker.md. Poll interval changes apply after the next cycle.", style = MaterialTheme.typography.bodySmall)

            HorizontalDivider()
            Text("Remote hub", style = MaterialTheme.typography.titleSmall)
            Text("Use another phone's hub (its BLE links and database) instead of this phone's radios. " +
                "Local tracking and hub mode must be off while this is on.", style = MaterialTheme.typography.bodySmall)
            Toggle("Remote hub mode", remote) { on ->
                remote = on
                s.remoteEnabled = on
                if (on) {
                    if (hub) { hub = false; s.hubEnabled = false }
                    if (service) { service = false; s.serviceEnabled = false }
                    TrackerService.stop(ctx)
                    testResult = null
                }
                // Swap the data source now: remote starts polling (and refreshes at once), local stops.
                ctx.app.startSource()
                // Turning remote off restores local polling only if the service was left enabled.
                if (!on && s.serviceEnabled) TrackerService.start(ctx)
            }
            OutlinedTextField(remoteUrl, { remoteUrl = it; s.remoteUrlRaw = it },
                label = { Text("Hub address (100.x.y.z, name.tailnet.ts.net or http://host:port)") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            val normalized = normalizeHubUrl(remoteUrl)
            Text(if (normalized.isEmpty()) "http://<address>:8080 is assumed" else "Will use $normalized",
                style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(remoteToken, { remoteToken = it; s.remoteToken = it },
                label = { Text("Hub token (empty = that hub has no auth)") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        testing = true
                        testResult = null
                        scope.launch {
                            val result = try {
                                ctx.app.remote.test(remoteUrl, remoteToken)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                "Failed: " + (e.message ?: e.javaClass.simpleName)
                            }
                            testResult = result
                            testing = false
                        }
                    },
                    enabled = !testing,
                ) { Text(if (testing) "Testing…" else "Test connection") }
                if (remote) {
                    Text(
                        if (remoteConn.online) "online" + (remoteConn.hubName?.let { " · $it" } ?: "") else "offline",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (remoteConn.online) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                    )
                }
            }
            testResult?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }

            HorizontalDivider()
            Text("Phone as hub", style = MaterialTheme.typography.titleSmall)
            Toggle("Hub mode (web page + API)", hub) { on ->
                hub = on; s.hubEnabled = on
                // One phone cannot be the hub and a remote client of another hub at the same time.
                if (on && remote) { remote = false; s.remoteEnabled = false }
                if (on && !service) { service = true; s.serviceEnabled = true }
                if (service) TrackerService.reloadHub(ctx)
            }
            OutlinedTextField(hubName, { hubName = it; s.hubName = it }, label = { Text("Hub name (shown to peers, default device model)") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(hubPort, { t ->
                hubPort = t
                val v = t.toIntOrNull()
                if (v != null && v in 1024..65535 && v != s.hubPort) { s.hubPort = v; if (hub) TrackerService.reloadHub(ctx) }
            }, label = { Text("Hub port (1024–65535)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(hubToken, { hubToken = it; s.hubToken = it }, label = { Text("Shared hub token (same on every hub; empty = no auth)") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(peers, { peers = it; s.peerHubsRaw = it }, label = { Text("Peer hubs (http://100.x.y.z:8080, comma or newline separated)") },
                singleLine = false, modifier = Modifier.fillMaxWidth())
            Text("Each hub needs the same token and the full peer list. Only one hub connects to a heater at a time.",
                style = MaterialTheme.typography.bodySmall)

            // A hub polls continuously, so the useful choices are coarse; 60 s is the default.
            Text("Poll every", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(30 to "30 s", 60 to "1 min", 120 to "2 min", 300 to "5 min").forEach { (sec, label) ->
                    FilterChip(
                        selected = poll.toIntOrNull() == sec,
                        onClick = {
                            s.pollSeconds = sec
                            poll = sec.toString()
                            // The running service re-reads the interval on its next cycle.
                            if (service) TrackerService.start(ctx, refresh = true)
                        },
                        label = { Text(label) },
                    )
                }
            }
            Text("Applies to hub polling and telemetry; a failing heater is retried after 30 s to 3 min.",
                style = MaterialTheme.typography.bodySmall)

            if (hub) {
                HubStatusCard(tele, s.hubId)
                val urls = remember(hub, hubPort) { hubUrls(s.hubPort) }
                Text(if (urls.isEmpty()) "No network address yet (Wi-Fi off?)" else "Reachable at:", style = MaterialTheme.typography.bodyMedium)
                urls.forEach { Text(if (hubToken.isEmpty()) it else "$it/?token=…", style = MaterialTheme.typography.bodySmall) }

                HorizontalDivider()
                Text("Heater ownership", style = MaterialTheme.typography.titleSmall)
                Text("Empty = automatic (strongest RSSI wins, ties to the lowest hub id). Set a hub name or id to pin a heater.",
                    style = MaterialTheme.typography.bodySmall)
                for (h in ctx.app.heaters.list.value) {
                    val current = owners[h.label] ?: s.ownerOverride(h.label)
                    OutlinedTextField(
                        current,
                        { v -> owners[h.label] = v; s.setOwnerOverride(h.label, v) },
                        label = { Text("${h.label} owner (hub name or id)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            TextButton(onClick = {
                runCatching {
                    ctx.startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}")))
                }
            }) { Text("Disable battery optimisation for this app") }
            Text("Hub mode keeps serving with the screen off: leave the phone plugged in, exempt it from battery " +
                "optimisation and reach it over Wi-Fi/Tailscale. The token takes effect when hub mode is toggled.",
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** Live telemetry of this hub (same numbers as GET /api/hub), shown while hub mode is on. */
@Composable
private fun HubStatusCard(t: HubDto?, hubId: String) {
    Text("Hub status", style = MaterialTheme.typography.titleSmall)
    if (t == null) {
        Text("Reading telemetry…", style = MaterialTheme.typography.bodySmall)
        return
    }
    val b = t.battery
    val w = t.wifi
    val n = t.network
    val m = t.memory
    val ts = t.tailscale
    val lines = buildList {
        add("Battery ${b?.percent?.let { "$it%" } ?: "?"}" +
            (if (b?.charging == true) " · charging" else "") +
            (b?.plugged?.takeIf { it != "none" }?.let { " · $it" } ?: "") +
            (b?.tempC?.let { " · %.1f °C".format(it) } ?: "") +
            (b?.health?.let { " · $it" } ?: ""))
        add("Wi-Fi " + (if (w?.connected == true) "connected" else "down") +
            (w?.ssid?.let { " · $it" } ?: " · SSID hidden") +
            (w?.rssiDbm?.let { " · $it dBm" } ?: "") +
            (w?.linkMbps?.let { " · $it Mbit/s" } ?: "") +
            (w?.ip?.let { " · $it" } ?: ""))
        add("Tailscale " + (if (n?.tailscaleUp == true) "up ${n?.tailscaleIp ?: ""}" else "down") +
            (ts?.downCountLast24h?.takeIf { it > 0 }?.let { " · $it outage(s) in 24 h" } ?: "") +
            " · v${t.appVersion} · up ${t.uptimeSec / 60} min · RAM ${m?.freeMb ?: "?"}/${m?.totalMb ?: "?"} MB")
        add("Hub ${t.hubName} · ${t.hubId.take(8)}${if (t.hubId == hubId) " (this phone)" else ""} · bluetooth ${if (t.bluetooth?.enabled == true) "on" else "off"}")
        t.poll?.let { p ->
            val now = System.currentTimeMillis()
            add("Poll every ${p.intervalSec}s" +
                (p.lastCycleTs?.let { " · last cycle ${ageText(it, now)}" } ?: " · no cycle yet") +
                (p.nextCycleTs?.let { " · next in ${((it - now) / 1000).coerceAtLeast(0)} s" } ?: "") +
                " · ok ${p.lastCycleOk} / failed ${p.lastCycleFailed}" +
                (if (p.stalls > 0) " · ${p.stalls} stall(s)" else ""))
        }
        for (h in t.heaters) {
            add("${h.label}: ${if (h.ownedByThisHub) "owned" else "peer"}" +
                " · ok ${h.okCount} / fail ${h.failCount}" +
                (if (h.rssi != null) " · ${h.rssi} dBm" else "") +
                (h.lastError?.let { " · $it" } ?: ""))
        }
    }
    lines.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
}

@Composable
private fun Toggle(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = value, onCheckedChange = onChange)
    }
}
