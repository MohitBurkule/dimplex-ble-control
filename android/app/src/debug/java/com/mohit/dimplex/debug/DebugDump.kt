package com.mohit.dimplex.debug

import android.content.Context
import com.mohit.dimplex.DimplexApp
import com.mohit.dimplex.ble.BleLock
import com.mohit.dimplex.data.RemoteCache
import com.mohit.dimplex.hub.CommandTracker
import com.mohit.dimplex.hub.HubRuntime
import com.mohit.dimplex.service.TrackerService
import com.mohit.dimplex.trace.Trace
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// The `dump` command's answer: everything a scenario needs to assert on, in one JSON object.
// Read-only; it never changes app state.
object DebugDump {
    private const val REDACTED = "***"

    /** Cap on the per-heater cache dump, so one huge cache cannot inflate the reply file. */
    private const val MAX_CACHE_POINTS = 2_000

    suspend fun dump(app: DimplexApp): JsonObject {
        val now = System.currentTimeMillis()
        return buildJsonObject {
            put("node", runCatching { app.settings.hubName }.getOrDefault("?"))
            put("ts", now)
            put("uptimeSec", (now - HubRuntime.bootMs) / 1000)
            put("threads", Thread.activeCount())
            put("debug", true)
            put("traceEnabled", Trace.enabled)
            put("settings", settings(app))
            put("status", any(heaterStatus(app)))
            put("latest", any(latest(app, now)))
            put("hub", any(runCatching { app.hub.debugSnapshot() }.getOrElse { mapOf("error" to it.message) }))
            put("commands", commands())
            put("remote", remote(app))
            put("bleLock", any(BleLock.snapshot()))
            put("jobs", jobs(app))
            put("db", dbCounts(app))
            put("radio", radioStats())
        }
    }

    private fun settings(app: DimplexApp): JsonObject = buildJsonObject {
        val s = app.settings
        runCatching {
            put("pollSeconds", s.pollSeconds)
            put("scanEnabled", s.scanEnabled)
            put("serviceEnabled", s.serviceEnabled)
            put("hubEnabled", s.hubEnabled)
            put("hubPort", s.hubPort)
            put("hubName", s.hubName)
            put("hubId", s.hubId)
            put("hubToken", if (s.hubToken.isEmpty()) "" else REDACTED)
            put("peerHubs", s.peerUrls().joinToString(","))
            put("remoteEnabled", s.remoteEnabled)
            put("remoteBaseUrl", s.remoteBaseUrl())
            put("remoteToken", if (s.remoteToken.isEmpty()) "" else REDACTED)
            put("traceEnabled", s.traceEnabled)
            put("autoSyncClock", s.autoSyncClock)
            put("avgHours", s.avgHours)
            put("heaterCount", app.heaters.list.value.size)
        }
    }

    private fun heaterStatus(app: DimplexApp): Map<String, Any?> {
        val labels = app.heaters.list.value.associate { it.id to it.label }
        return app.controller.status.value.entries.associate { (id, st) ->
            (labels[id] ?: id) to mapOf(
                "busy" to st.busy,
                "lastError" to st.lastError,
                "failures" to st.failures,
                "model" to st.model,
                "clock" to st.clock,
                "clockReadAt" to st.clockReadAt,
                "preemptive" to st.preemptive,
                "openWindow" to st.openWindow,
            )
        }
    }

    private suspend fun latest(app: DimplexApp, now: Long): Map<String, Any?> =
        app.heaters.list.value.associate { h ->
            val r = runCatching { app.db.readings().latest(h.id) }.getOrNull()
            h.label to mapOf(
                "address" to h.address,
                "ts" to r?.ts,
                "ageSec" to r?.let { (now - it.ts) / 1000 },
                "room" to r?.roomTemp,
                "target" to r?.setpoint,
                "mode" to r?.mode,
                "heating" to r?.heating,
                "off" to r?.off,
                "watts" to r?.watts,
                "error" to r?.error,
                "hubId" to r?.hubId,
                "rssi" to runCatching { app.db.rssi().latestRssi(h.id) }.getOrNull(),
            )
        }

    private fun commands(): JsonArray = buildJsonArray {
        for (c in CommandTracker.recent(null, 100)) {
            add(
                buildJsonObject {
                    put("id", c.commandId)
                    put("heater", c.heater)
                    put("action", c.action)
                    put("stage", c.stage)
                    put("createdTs", c.createdTs)
                    put("done", c.done)
                    put("failed", c.failed)
                    put("error", c.error)
                    put("ownerHub", c.ownerHub)
                    put("stages", buildJsonArray {
                        for (s in c.stages) {
                            add(buildJsonObject { put("stage", s.stage); put("ts", s.ts) })
                        }
                    })
                },
            )
        }
    }

    private fun remote(app: DimplexApp): JsonObject = buildJsonObject {
        val r = app.remote
        val conn = r.connection.value
        put("connection", buildJsonObject {
            put("online", conn.online)
            put("lastOkTs", conn.lastOkTs)
            put("lastError", conn.lastError)
            put("hubName", conn.hubName)
            put("offlineSince", conn.offlineSince)
            put("reconnectedAt", conn.reconnectedAt)
            put("pollIntervalSec", conn.pollIntervalSec)
        })
        put("heaters", buildJsonArray {
            for (v in r.heaters.value) {
                add(buildJsonObject {
                    put("key", v.key)
                    put("label", v.label)
                    put("room", v.roomTemp)
                    put("target", v.setpoint)
                    put("mode", v.mode)
                    put("heating", v.heating)
                    put("ts", v.ts)
                    put("stale", v.stale)
                    put("error", v.error)
                    put("owner", v.owner)
                })
            }
        })
        put("commands", any(r.commands.value.mapValues { (_, c) ->
            mapOf("stage" to c.stage, "stages" to c.stages, "failed" to c.failed, "error" to c.error, "startedTs" to c.startedTs)
        }))
        put("hubs", any(r.hubs.value.map { mapOf("hubName" to it.hubName, "hubId" to it.hubId, "appVersion" to it.appVersion) }))
        put("cache", any(runCatching { r.cacheStats() }.getOrElse { mapOf("error" to it.message) }))
        // Every cached point per heater (unix seconds, the shape the charts read), so a scenario can
        // check gaps and duplicates across hubs. Read-only; RemoteCache.range is the app's own query.
        put("cachePoints", cachePoints(app))
        put("cacheRetentionDays", RemoteCache.RETENTION_DAYS)
        put("jobs", any(r.debugJobs()))
    }

    /** The remote cache contents for every known heater, oldest point first. */
    private fun cachePoints(app: DimplexApp): JsonObject = buildJsonObject {
        val r = app.remote
        val sinceSec = System.currentTimeMillis() / 1000L - RemoteCache.RETENTION_DAYS * 86_400L
        val cache = runCatching { RemoteCache(app) }.getOrNull()
        for (v in r.heaters.value) {
            val points = runCatching { cache?.range(v.key, sinceSec) }.getOrNull() ?: emptyList()
            put(v.key, buildJsonArray {
                for (p in points.take(MAX_CACHE_POINTS)) {
                    add(
                        buildJsonObject {
                            put("ts", p.ts)
                            put("room", p.room)
                            put("target", p.target)
                            put("mode", p.mode)
                            put("heating", p.heating)
                            put("rssi", p.rssi)
                            put("hubId", p.hubId)
                        },
                    )
                }
            })
        }
    }

    private fun jobs(app: DimplexApp): JsonObject = buildJsonObject {
        put("service", TrackerService.instance != null)
        put("trackerService", any(TrackerService.instance?.debugJobs()))
        put("localSource", any(app.local.debugJobs()))
        put("radio", radioKind())
    }

    private fun radioKind(): String = if (DebugState.radio != null) "tcp" else "bluetooth"

    private suspend fun dbCounts(app: DimplexApp): JsonObject = buildJsonObject {
        put("readings", runCatching { app.db.readings().count() }.getOrDefault(-1))
        put("rssi", runCatching { app.db.rssi().count() }.getOrDefault(-1))
        put("events", runCatching { app.db.events().count() }.getOrDefault(-1))
        put("telemetry", runCatching { app.db.telemetry().count() }.getOrDefault(-1))
    }

    private fun radioStats(): JsonObject = buildJsonObject {
        put("kind", radioKind())
        val tcp = DebugState.radio
        if (tcp != null) {
            put("host", tcp.host)
            put("port", tcp.port)
        }
    }

    // ---- generic value -> JSON ---------------------------------------------------------------

    fun any(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is JsonElement -> v
        is Boolean -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is String -> JsonPrimitive(v)
        is Map<*, *> -> buildJsonObject { for ((k, x) in v) put(k.toString(), any(x)) }
        is Iterable<*> -> buildJsonArray { for (x in v) add(any(x)) }
        is Array<*> -> buildJsonArray { for (x in v) add(any(x)) }
        else -> JsonPrimitive(v.toString())
    }

    // Process-level extras the driver asks for repeatedly while checking for leaks.
    fun processInfo(ctx: Context): JsonObject = buildJsonObject {
        val rt = Runtime.getRuntime()
        put("threads", Thread.activeCount())
        put("heapUsedBytes", rt.totalMemory() - rt.freeMemory())
        put("heapMaxBytes", rt.maxMemory())
        put("filesDir", ctx.filesDir?.absolutePath ?: "")
        put("externalFilesDir", ctx.getExternalFilesDir(null)?.absolutePath ?: "")
    }
}
