package com.mohit.dimplex.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import com.mohit.dimplex.app
import com.mohit.dimplex.ble.radio.RadioProvider
import com.mohit.dimplex.data.HeaterConfig
import com.mohit.dimplex.service.TrackerService
import com.mohit.dimplex.trace.Trace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File

// Debug-only control surface for the harness: one exported receiver with a `cmd` and a JSON payload.
// Every command answers by writing files/debug-reply-<seq>.json in the app's external files dir and
// by logging the same JSON to logcat tag DIMDBG.
class DebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val cmd = intent.getStringExtra("cmd")?.trim()?.lowercase()
        if (cmd.isNullOrEmpty()) return
        val raw = intent.getStringExtra("json") ?: "{}"
        val app = runCatching { context.app }.getOrNull()
        val seq = intent.getStringExtra("seq")?.toLongOrNull()
            ?: runCatching { Json.parseToJsonElement(raw).jsonObject["seq"]?.jsonPrimitive?.longOrNull }.getOrNull()
            ?: ++DebugState.seq
        val pending = goAsync()
        val started = SystemClock.elapsedRealtime()
        scope.launch {
            val reply = try {
                if (app == null) error("app not initialised")
                else handle(cmd, raw, app)
            } catch (e: Throwable) {
                Log.w(TAG, "cmd $cmd failed: ${e.message}")
                buildJsonObject {
                    put("ok", JsonPrimitive(false))
                    put("error", JsonPrimitive(e.message ?: e.javaClass.simpleName))
                }
            }
            val finished = buildJsonObject {
                for ((k, v) in reply) put(k, v)
                put("seq", JsonPrimitive(seq))
                put("cmd", JsonPrimitive(cmd))
                put("ms", JsonPrimitive(SystemClock.elapsedRealtime() - started))
                put("ts", JsonPrimitive(System.currentTimeMillis()))
                put("node", JsonPrimitive(runCatching { app?.settings?.hubName ?: "?" }.getOrDefault("?")))
            }
            writeReply(context, seq, finished)
            pending.finish()
        }
    }

    private suspend fun handle(cmd: String, raw: String, app: com.mohit.dimplex.DimplexApp): JsonObject = when (cmd) {
        "configure" -> configure(raw, app)
        "start" -> start(app)
        "stop" -> stop(app)
        "dump" -> buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("state", DebugDump.dump(app))
        }
        "reset" -> reset(app)
        "ui_event" -> uiEvent(raw, app)
        "health" -> buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("state", DebugDump.dump(app))
            put("process", DebugDump.processInfo(app))
        }
        else -> buildJsonObject {
            put("ok", JsonPrimitive(false))
            put("error", JsonPrimitive("unknown cmd $cmd"))
        }
    }

    // ---- configure -----------------------------------------------------------------------------

    private suspend fun configure(raw: String, app: com.mohit.dimplex.DimplexApp): JsonObject = withContext(Dispatchers.IO) {
        val body = Json.parseToJsonElement(raw).jsonObject
        val s = app.settings
        fun str(key: String): String? = body[key]?.jsonPrimitive?.contentOrNull()
        fun bool(key: String): Boolean? = body[key]?.jsonPrimitive?.let { p -> runCatching { p.content.toBooleanStrict() }.getOrNull() }
        fun int(key: String): Int? = body[key]?.jsonPrimitive?.let { it.intOrNull ?: it.doubleOrNull?.toInt() }

        str("nodeName")?.let { if (it.isNotBlank()) s.hubName = it }
        str("hubName")?.let { if (it.isNotBlank()) s.hubName = it }
        str("hubId")?.let { if (it.isNotBlank()) s.setHubId(it) }
        bool("hubEnabled")?.let { s.hubEnabled = it }
        int("hubPort")?.let { s.hubPort = it }
        str("hubToken")?.let { s.hubToken = it }
        int("pollSeconds")?.let { s.pollSeconds = it }
        bool("scanEnabled")?.let { s.scanEnabled = it }
        bool("serviceEnabled")?.let { s.serviceEnabled = it }
        bool("traceEnabled")?.let { s.traceEnabled = it }

        body["peers"]?.let { peers ->
            val urls = runCatching { peers.jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull() } }.getOrDefault(emptyList())
            s.peerHubsRaw = urls.joinToString(",")
        }
        body["remote"]?.let { el ->
            runCatching {
                val r = el.jsonObject
                r["enabled"]?.jsonPrimitive?.content?.let { s.remoteEnabled = it.toBooleanStrictOrNull() ?: s.remoteEnabled }
                r["url"]?.jsonPrimitive?.contentOrNull()?.let { s.remoteUrlRaw = it }
                r["token"]?.jsonPrimitive?.contentOrNull()?.let { s.remoteToken = it }
            }
        }
        body["radio"]?.let { el ->
            runCatching {
                val r = el.jsonObject
                val host = r["host"]?.jsonPrimitive?.contentOrNull()
                val port = r["port"]?.jsonPrimitive?.intOrNull
                val tcp = DebugState.radio
                if (tcp != null && (host != null || port != null)) {
                    tcp.configure(host ?: tcp.host, port ?: tcp.port)
                } else if (DebugState.radio == null && host != null && port != null) {
                    // No harness radio installed (HarnessInit never ran): install one now.
                    val fresh = TcpRadio { runCatching { app.settings.hubName }.getOrDefault("node") }
                    fresh.configure(host, port)
                    RadioProvider.radio = fresh
                    DebugState.attach(app, fresh)
                }
            }
        }
        body["heaters"]?.let { el ->
            val fleet = runCatching {
                el.jsonArray.mapNotNull { item ->
                    runCatching {
                        val o = item.jsonObject
                        val label = o["label"]?.jsonPrimitive?.contentOrNull() ?: return@runCatching null
                        val address = o["address"]?.jsonPrimitive?.contentOrNull() ?: return@runCatching null
                        val pin = o["pin"]?.jsonPrimitive?.contentOrNull() ?: "000000"
                        HeaterConfig(label = label, address = address, pin = pin)
                    }.getOrNull()
                }
            }.getOrDefault(emptyList())
            if (fleet.isNotEmpty()) app.heaters.replaceAll(fleet)
        }

        app.applyTrace()
        // A running service has to pick the new hub settings up (port, token, on/off).
        if (TrackerService.instance != null) TrackerService.reloadHub(app)
        val snapshot = DebugDump.dump(app)
        buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("settings", snapshot["settings"] ?: JsonPrimitive(""))
            put("heaters", JsonPrimitive(app.heaters.list.value.size))
            put("radio", snapshot["radio"] ?: JsonPrimitive(""))
        }
    }

    // ---- start / stop / reset ------------------------------------------------------------------

    private suspend fun start(app: com.mohit.dimplex.DimplexApp): JsonObject = withContext(Dispatchers.Main) {
        if (app.settings.remoteEnabled) {
            TrackerService.stop(app)
            app.startSource()
        } else {
            app.settings.serviceEnabled = true
            TrackerService.start(app)
            app.startSource()
        }
        Trace.event("harness.start", "remote" to app.settings.remoteEnabled, "hub" to app.settings.hubEnabled)
        buildJsonObject { put("ok", JsonPrimitive(true)); put("state", JsonPrimitive("started")) }
    }

    private suspend fun stop(app: com.mohit.dimplex.DimplexApp): JsonObject = withContext(Dispatchers.Main) {
        app.stopSource()
        TrackerService.stop(app)
        Trace.event("harness.stop")
        buildJsonObject { put("ok", JsonPrimitive(true)); put("state", JsonPrimitive("stopped")) }
    }

    private suspend fun reset(app: com.mohit.dimplex.DimplexApp): JsonObject = withContext(Dispatchers.IO) {
        val wasRunning = TrackerService.instance != null
        withContext(Dispatchers.Main) {
            app.stopSource()
            TrackerService.stop(app)
        }
        // Databases: wipe every table (schema and version untouched).
        runCatching { app.db.clearAllTables() }
        app.remote.clearCache()
        app.heaters.clear()
        app.settings.clearAll()
        app.applyTrace()
        if (wasRunning) withContext(Dispatchers.Main) { TrackerService.start(app) }
        Trace.event("harness.reset", "wasRunning" to wasRunning)
        val snapshot = DebugDump.dump(app)
        buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("db", snapshot["db"] ?: JsonPrimitive(""))
            put("heaters", JsonPrimitive(app.heaters.list.value.size))
        }
    }

    // ---- ui_event ------------------------------------------------------------------------------

    private suspend fun uiEvent(raw: String, app: com.mohit.dimplex.DimplexApp): JsonObject {
        val body = Json.parseToJsonElement(raw).jsonObject
        fun str(key: String): String? = body[key]?.jsonPrimitive?.contentOrNull()
        val name = str("name") ?: return errorJson("name required")
        val source = app.source
        val label = str("heater") ?: str("label") ?: ""
        val target = app.heaters.byLabel(label)?.let { it.id } ?: label
        Trace.event("ui.event", "name" to name, "heater" to label, "temp" to str("temp"))
        when (name) {
            "set_temp" -> {
                val temp = body["temp"]?.jsonPrimitive?.intOrNull ?: return errorJson("temp required")
                source.setTemp(target, temp)
            }
            "set_mode" -> {
                val mode = str("mode") ?: return errorJson("mode required")
                source.setMode(target, mode)
            }
            "refresh" -> source.refresh(target)
            "refresh_all" -> source.pollAll()
            else -> return errorJson("unknown ui_event $name")
        }
        return buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("name", JsonPrimitive(name))
            put("heater", JsonPrimitive(label))
        }
    }

    private fun errorJson(msg: String): JsonObject = buildJsonObject {
        put("ok", JsonPrimitive(false))
        put("error", JsonPrimitive(msg))
    }

    private fun writeReply(context: Context, seq: Long, obj: JsonObject) {
        val text = obj.toString()
        Log.i(DIMDBG, text)
        runCatching {
            val dir = context.getExternalFilesDir(null) ?: context.filesDir
            val file = File(dir, "debug-reply-$seq.json")
            val tmp = File(dir, "debug-reply-$seq.json.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                file.writeText(text)
                tmp.delete()
            }
        }.onFailure { Log.w(DIMDBG, "cannot write reply: ${it.message}") }
    }

    private fun JsonPrimitive.contentOrNull(): String? = runCatching { content }.getOrNull()

    companion object {
        const val TAG = "DimplexDebug"
        const val DIMDBG = "DIMDBG"
        const val ACTION = "com.mohit.dimplex.DEBUG"

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
