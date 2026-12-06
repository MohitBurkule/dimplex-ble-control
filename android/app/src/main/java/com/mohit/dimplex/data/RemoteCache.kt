package com.mohit.dimplex.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.mohit.dimplex.hub.HistoryDto
import com.mohit.dimplex.trace.Trace

/**
 * One cached history point as it lives in the cache file. [ts] is unix seconds, exactly like
 * GET /api/history, so points coming from the hub can be stored without conversion.
 */
data class CachePoint(
    val ts: Long,
    val room: Double? = null,
    val target: Int? = null,
    val mode: String? = null,
    val heating: Boolean? = null,
    val rssi: Int? = null,
    val hubId: String = "",
)

/** A hub history row, ready for the cache. [fallbackHubId] is used when the row carries none. */
fun HistoryDto.cachePoint(fallbackHubId: String): CachePoint = CachePoint(
    ts = ts,
    room = room,
    target = target,
    mode = mode,
    heating = heating,
    rssi = rssi,
    hubId = hubId?.takeIf { it.isNotBlank() } ?: fallbackHubId,
)

/** A cached point in the shape the charts read (ts in milliseconds). */
fun CachePoint.historyPoint(): HistoryPoint =
    HistoryPoint(ts = ts * 1000L, room = room, target = target, heating = heating, rssi = rssi?.toDouble())

/**
 * Remote mode's own history cache: a tiny SQLite file of its own (`remote_cache.db`), so points the
 * phone saw earlier survive hub outages and every range fetch also backfills what the cache missed.
 *
 * It deliberately does NOT live in the Room [AppDb]: that database migrates destructively, and a
 * version bump would wipe the readings the hub backfill exists to keep.
 */
class RemoteCache(context: Context) : SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE $TABLE (" +
                "heater TEXT NOT NULL, ts INTEGER NOT NULL, room REAL, target INTEGER, mode TEXT, " +
                "heating INTEGER, rssi INTEGER, hubId TEXT NOT NULL, PRIMARY KEY(heater, ts, hubId))",
        )
        db.execSQL("CREATE INDEX idx_$TABLE ON $TABLE (heater, ts)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // A stale cache is never worth a migration: rebuild it and let the backfill refill it.
        db.execSQL("DROP TABLE IF EXISTS $TABLE")
        onCreate(db)
    }

    /** INSERT OR REPLACE one heater's points; [points] may be empty. */
    fun upsert(heater: String, points: List<CachePoint>) {
        if (points.isEmpty() || heater.isBlank()) return
        Trace.event("cache.write", "heater" to heater, "rows" to points.size)
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (p in points) {
                if (p.ts <= 0L) continue
                val v = ContentValues(8)
                v.put("heater", heater)
                v.put("ts", p.ts)
                v.put("room", p.room)
                v.put("target", p.target)
                v.put("mode", p.mode)
                v.put("heating", p.heating?.let { if (it) 1 else 0 })
                v.put("rssi", p.rssi)
                v.put("hubId", p.hubId)
                db.insertWithOnConflict(TABLE, null, v, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Cached points of one heater from [sinceSec] (unix seconds), oldest first. */
    fun range(heater: String, sinceSec: Long): List<CachePoint> {
        val out = mutableListOf<CachePoint>()
        val started = System.nanoTime()
        runCatching {
            readableDatabase.rawQuery(
                "SELECT ts, room, target, mode, heating, rssi, hubId FROM $TABLE " +
                    "WHERE heater = ? AND ts >= ? ORDER BY ts",
                arrayOf(heater, sinceSec.toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    out += CachePoint(
                        ts = c.getLong(0),
                        room = if (c.isNull(1)) null else c.getDouble(1),
                        target = if (c.isNull(2)) null else c.getInt(2),
                        mode = if (c.isNull(3)) null else c.getString(3),
                        heating = if (c.isNull(4)) null else c.getInt(4) != 0,
                        rssi = if (c.isNull(5)) null else c.getInt(5),
                        hubId = if (c.isNull(6)) "" else c.getString(6),
                    )
                }
            }
        }
        if (Trace.enabled) {
            Trace.event("cache.read", "heater" to heater, "rows" to out.size, "ms" to Trace.millis(started))
        }
        return out
    }

    /** Newest cached point of [heater] (unix seconds), or null when the cache is empty for it. */
    fun newestTs(heater: String): Long? {
        var ts: Long? = null
        runCatching {
            readableDatabase.rawQuery("SELECT MAX(ts) FROM $TABLE WHERE heater = ?", arrayOf(heater)).use { c ->
                if (c.moveToFirst() && !c.isNull(0)) ts = c.getLong(0)
            }
        }
        return ts
    }

    /** How many points [heater] holds from [sinceSec]; the "History: N points" line uses it. */
    fun count(heater: String, sinceSec: Long): Int {
        var n = 0
        runCatching {
            readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM $TABLE WHERE heater = ? AND ts >= ?",
                arrayOf(heater, sinceSec.toString()),
            ).use { c -> if (c.moveToFirst()) n = c.getInt(0) }
        }
        return n
    }

    /**
     * Unix seconds of the point just before the oldest hole in the last [windowSec] where two
     * consecutive points are more than [gapSec] apart; null when the window has no hole. The
     * backfill fetches back to this point so the range fetch covers the gap.
     */
    fun oldestGapTs(heater: String, windowSec: Long, gapSec: Long): Long? {
        val since = System.currentTimeMillis() / 1000L - windowSec
        val points = range(heater, since)
        if (points.size < 2) return null
        var gapFrom: Long? = null
        for (i in 1 until points.size) {
            if (points[i].ts - points[i - 1].ts > gapSec) {
                gapFrom = points[i - 1].ts
                break
            }
        }
        return gapFrom
    }

    /** Drop points older than [days]; the cache only ever needs the ranges the charts offer. */
    fun prune(days: Int = RETENTION_DAYS) {
        val before = System.currentTimeMillis() / 1000L - days.coerceAtLeast(1) * 86_400L
        runCatching { writableDatabase.delete(TABLE, "ts < ?", arrayOf(before.toString())) }
    }

    /** Forget everything (debugging, or a different hub address). */
    fun clear() {
        Trace.event("cache.clear", "db" to DB_NAME)
        runCatching { writableDatabase.delete(TABLE, null, null) }
    }

    companion object {
        const val DB_NAME = "remote_cache.db"
        private const val DB_VERSION = 1
        private const val TABLE = "remote_history"

        /** Points older than this are dropped on every backfill pass. */
        const val RETENTION_DAYS = 30
    }
}
