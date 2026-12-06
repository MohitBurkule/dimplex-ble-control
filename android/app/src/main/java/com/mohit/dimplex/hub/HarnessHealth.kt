package com.mohit.dimplex.hub

import android.os.SystemClock
import com.mohit.dimplex.DimplexApp
import com.mohit.dimplex.ble.BleLock
import com.mohit.dimplex.service.TrackerService

// Compact health snapshot served at GET /debug/health on the hub HTTP server (debug builds only).
// It is a subset of what the harness dump returns; both are read-only and change no behaviour.
object HarnessHealth {
    private val bootElapsedMs: Long = SystemClock.elapsedRealtime()

    suspend fun json(app: DimplexApp): String {
        val now = System.currentTimeMillis()
        val sb = StringBuilder(768)
        sb.append('{')
        sb.append("\"ok\":true")
        kv(sb, "node", runCatching { app.settings.hubName }.getOrDefault("?"))
        kv(sb, "hubId", runCatching { app.settings.hubId }.getOrDefault(""))
        kv(sb, "hubEnabled", runCatching { app.settings.hubEnabled }.getOrDefault(false))
        kv(sb, "remoteEnabled", runCatching { app.settings.remoteEnabled }.getOrDefault(false))
        kv(sb, "pollSeconds", runCatching { app.settings.pollSeconds }.getOrDefault(0))
        kv(sb, "uptimeSec", (now - HubRuntime.bootMs) / 1000)
        kv(sb, "threads", Thread.activeCount())
        kv(sb, "serviceRunning", TrackerService.instance != null)
        kv(sb, "traceEnabled", com.mohit.dimplex.trace.Trace.enabled)
        kv(sb, "processElapsedSec", (SystemClock.elapsedRealtime() - bootElapsedMs) / 1000)

        sb.append(",\"bleLock\":{")
        val lock = BleLock.snapshot()
        kv(sb, "holder", lock["holder"], first = true)
        kv(sb, "waiters", lock["waiters"])
        kv(sb, "heldMs", lock["heldMs"])
        sb.append('}')

        sb.append(",\"heaters\":[")
        var first = true
        for (h in app.heaters.list.value) {
            val st = app.controller.status.value[h.id]
            if (!first) sb.append(',')
            first = false
            sb.append('{')
            kv(sb, "label", h.label, first = true)
            kv(sb, "busy", st?.busy)
            kv(sb, "lastError", st?.lastError)
            kv(sb, "failures", st?.failures)
            val latest = runCatching { app.db.readings().latest(h.id) }.getOrNull()
            kv(sb, "ageSec", latest?.let { (now - it.ts) / 1000 })
            kv(sb, "room", latest?.roomTemp)
            kv(sb, "target", latest?.setpoint)
            kv(sb, "mode", latest?.mode)
            kv(sb, "owner", app.hub.ownerOf(h.label)?.hubName)
            sb.append('}')
        }
        sb.append(']')

        sb.append(",\"db\":{")
        kv(sb, "readings", runCatching { app.db.readings().count() }.getOrDefault(-1), first = true)
        kv(sb, "rssi", runCatching { app.db.rssi().count() }.getOrDefault(-1))
        kv(sb, "events", runCatching { app.db.events().count() }.getOrDefault(-1))
        kv(sb, "telemetry", runCatching { app.db.telemetry().count() }.getOrDefault(-1))
        sb.append('}')
        sb.append('}')
        return sb.toString()
    }

    private fun kv(sb: StringBuilder, key: String, value: Any?, first: Boolean = false) {
        if (!first) sb.append(',')
        sb.append('"').append(key).append("\":")
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (value) "true" else "false")
            is Number -> sb.append(value)
            else -> sb.append('"').append(escape(value.toString())).append('"')
        }
    }

    private fun escape(s: String): String = s
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
}
