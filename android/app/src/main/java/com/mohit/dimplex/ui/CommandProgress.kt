package com.mohit.dimplex.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mohit.dimplex.data.CommandStep
import com.mohit.dimplex.data.CommandUi

/**
 * The ordered progress of the command running on one heater: Hub received, waiting for Bluetooth,
 * connecting, writing, verifying, done. Passed steps get a tick, the current one a spinner, and a
 * failure turns into a red message with a Retry button.
 *
 * The same card serves local BLE mode and the remote hub, because both report the same stages.
 */
@Composable
fun CommandProgressCard(ui: CommandUi, onRetry: (() -> Unit)? = null) {
    val now = rememberNow(1_000)
    val reached = ui.step.ordinal
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    ui.action.ifBlank { "Command" },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    when {
                        ui.failed -> "failed"
                        ui.done -> "done"
                        else -> "${((now - ui.startedTs) / 1000).coerceAtLeast(0)}s"
                    },
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            CommandStep.entries.forEach { step ->
                StepRow(
                    label = step.label,
                    done = step.ordinal < reached || ui.done,
                    current = step.ordinal == reached && ui.running,
                    failed = ui.failed && step.ordinal == reached,
                )
            }
            ui.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (ui.failed && onRetry != null) {
                OutlinedButton(onClick = onRetry) { Text("Retry") }
            }
        }
    }
}

@Composable
private fun StepRow(label: String, done: Boolean, current: Boolean, failed: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            current -> CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            failed -> Text("✕", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelLarge)
            done -> Text("✓", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
            else -> Text("○", color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelLarge)
        }
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = if (current) FontWeight.Bold else FontWeight.Normal,
            color = when {
                failed -> MaterialTheme.colorScheme.error
                current || done -> MaterialTheme.colorScheme.onSurface
                else -> MaterialTheme.colorScheme.outline
            },
        )
    }
}
