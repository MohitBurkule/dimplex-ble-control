package com.mohit.dimplex.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.mohit.dimplex.app
import com.mohit.dimplex.hub.EventDto
import com.mohit.dimplex.hub.HubLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The hub's event log (GET /api/logs) as seen from the remote phone: BLE failures, HTTP requests,
 * commands, hub lifecycle, telemetry and peer sync. Newest first, refreshed every 15 s.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogsScreen(nav: NavController) {
    val app = LocalContext.current.app
    val categories = listOf("", HubLog.BLE, HubLog.HTTP, HubLog.COMMAND, HubLog.HUB, HubLog.TELEMETRY, HubLog.PEER)
    var category by remember { mutableStateOf("") }
    var heater by remember { mutableStateOf("") }
    val heaters by app.source.heaters.collectAsState()
    var entries by remember { mutableStateOf<List<EventDto>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var reloads by remember { mutableIntStateOf(0) }
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }

    LaunchedEffect(category, heater, reloads) {
        while (true) {
            try {
                entries = app.remote.logs(category.ifEmpty { null }, heater = heater.ifEmpty { null })
                error = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "logs unavailable"
            }
            delay(15_000)
        }
    }

    Scaffold(topBar = {
        TopAppBar(title = { Text("Hub logs") }, navigationIcon = {
            IconButton(onClick = { nav.popBackStack() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        }, actions = {
            IconButton(onClick = { reloads++ }) { Icon(Icons.Default.Refresh, "Reload") }
        })
    }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad)) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                categories.forEach { c ->
                    FilterChip(selected = category == c, onClick = { category = c }, label = { Text(c.ifEmpty { "All" }) })
                }
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(selected = heater.isEmpty(), onClick = { heater = "" }, label = { Text("All heaters") })
                heaters.forEach { h ->
                    FilterChip(
                        selected = heater.equals(h.label, true),
                        onClick = { heater = if (heater.equals(h.label, true)) "" else h.label },
                        label = { Text(h.label) },
                    )
                }
            }
            error?.let {
                Text("Hub unreachable: $it", color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
            }
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                item {
                    Text("${entries.size} entries · newest first", style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(vertical = 6.dp))
                }
                items(entries.asReversed()) { e ->
                    Column(Modifier.padding(vertical = 4.dp)) {
                        Text(
                            fmt.format(Date(e.ts)) + "  " + e.category +
                                (if (e.heater.isNullOrBlank()) "" else "  [" + e.heater + "]"),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (e.level == HubLog.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                        )
                        Text(e.message, style = MaterialTheme.typography.bodySmall)
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}
