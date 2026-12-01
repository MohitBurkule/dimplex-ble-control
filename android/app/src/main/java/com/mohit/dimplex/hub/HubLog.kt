package com.mohit.dimplex.hub

import com.mohit.dimplex.data.AppDb
import com.mohit.dimplex.data.Event
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Fire-and-forget event log. Every interesting thing the app does (BLE, HTTP, commands, hub
 * lifecycle, peer sync, telemetry) lands in the Room `events` table, which the hub API serves at
 * GET /api/logs and the CSV export includes.
 *
 * Writes are asynchronous on a private IO scope: a database hiccup must never break a BLE poll or an
 * HTTP response. Installed by [com.mohit.dimplex.DimplexApp] once the database exists.
 */
object HubLog {
    const val BLE = "BLE"
    const val HTTP = "HTTP"
    const val COMMAND = "COMMAND"
    const val HUB = "HUB"
    const val TELEMETRY = "TELEMETRY"
    const val PEER = "PEER"

    const val INFO = "INFO"
    const val WARN = "WARN"
    const val ERROR = "ERROR"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var db: AppDb? = null

    @Volatile
    private var idOf: () -> String = { "" }

    fun install(database: AppDb, hubId: () -> String) {
        db = database
        idOf = hubId
    }

    fun info(category: String, message: String, heater: String? = null) =
        write(INFO, category, message, heater)

    fun warn(category: String, message: String, heater: String? = null) =
        write(WARN, category, message, heater)

    fun error(category: String, message: String, heater: String? = null) =
        write(ERROR, category, message, heater)

    fun write(level: String, category: String, message: String, heater: String? = null) {
        val d = db ?: return
        val id = runCatching { idOf() }.getOrDefault("")
        val e = Event(
            ts = System.currentTimeMillis(),
            hubId = id,
            level = level,
            category = category,
            heater = heater,
            message = message.take(2000),
        )
        scope.launch { runCatching { d.events().insert(e) } }
    }
}
