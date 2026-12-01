package com.mohit.dimplex.data

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * App-wide event log (Room table `events`). Fire-and-forget: callers never wait on the database.
 * Levels: INFO, WARN, ERROR. Categories: BLE, HTTP, COMMAND, HUB, TELEMETRY, PEER.
 */
object EventLog {
    private const val TAG = "DimplexEvents"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var db: AppDb? = null
    @Volatile private var hubIdProvider: () -> String = { "" }

    fun init(database: AppDb, hubId: () -> String) {
        db = database
        hubIdProvider = hubId
    }

    fun log(level: String, category: String, message: String, heater: String? = null) {
        when (level) {
            "ERROR" -> Log.e(TAG, "$category ${heater ?: ""} $message")
            "WARN" -> Log.w(TAG, "$category ${heater ?: ""} $message")
            else -> Log.i(TAG, "$category ${heater ?: ""} $message")
        }
        val d = db ?: return
        val row = AppEvent(
            ts = System.currentTimeMillis(),
            hubId = hubIdProvider(),
            level = level,
            category = category,
            heater = heater,
            message = message.take(500),
        )
        scope.launch { runCatching { d.events().insert(row) } }
    }
}
