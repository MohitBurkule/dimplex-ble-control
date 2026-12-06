package com.mohit.dimplex.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "readings", indices = [Index("heaterId", "ts")])
data class Reading(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val heaterId: String,
    val ts: Long,
    val mode: Int?,
    val setpoint: Int?,
    val roomTemp: Double?,
    val heating: Boolean?,
    val error: Int?,
    /** Estimated draw: rated watts (0x000a) x element demand %. Not metered. */
    val watts: Int? = null,
    /** Timer mode running our off schedule: shown as Off, not Timer. */
    val off: Boolean = false,
    /** Hub that recorded this row; every phone has a stable id, even outside hub mode. */
    val hubId: String = "",
)

/** One line of the activity log (BLE, HTTP, commands, hub lifecycle, peers, telemetry). */
@Entity(tableName = "events", indices = [Index("ts"), Index("level"), Index("category")])
data class Event(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val ts: Long,
    val hubId: String,
    /** INFO / WARN / ERROR. */
    val level: String,
    /** BLE / HTTP / COMMAND / HUB / TELEMETRY / PEER. */
    val category: String,
    /** Heater label, when the event is about one heater. */
    val heater: String? = null,
    val message: String,
)

/** Periodic snapshot for the hub power/network charts (5-minute cadence). */
@Entity(tableName = "telemetry", indices = [Index("ts"), Index("hubId", "ts")])
data class TelemetrySample(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val ts: Long,
    val hubId: String,
    val batteryPct: Int? = null,
    val charging: Boolean? = null,
    val wifiRssi: Int? = null,
    val linkMbps: Double? = null,
    val tailscaleUp: Boolean? = null,
    val freeMb: Long? = null,
)

@Entity(tableName = "rssi", indices = [Index("heaterId", "ts"), Index("ts")])
data class RssiSample(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val heaterId: String,
    val ts: Long,
    val rssi: Int,
    /** "adv" = scan advertisement, "conn" = readRemoteRssi while connected. */
    val source: String = "adv",
)

data class HeaterAvg(val heaterId: String, val avg: Double?)
data class HeaterRssi(val heaterId: String, val rssi: Double, val ts: Long)

@Dao
interface ReadingDao {
    @Insert suspend fun insert(r: Reading)

    @Query("SELECT * FROM readings WHERE id IN (SELECT MAX(id) FROM readings GROUP BY heaterId)")
    fun latest(): Flow<List<Reading>>

    @Query("SELECT * FROM readings WHERE heaterId = :id AND ts >= :since ORDER BY ts")
    fun history(id: String, since: Long): Flow<List<Reading>>

    @Query("SELECT heaterId, AVG(roomTemp) AS avg FROM readings WHERE ts >= :since AND roomTemp IS NOT NULL GROUP BY heaterId")
    fun avgRoomTemp(since: Long): Flow<List<HeaterAvg>>

    @Query("SELECT * FROM readings WHERE (:id IS NULL OR heaterId = :id) ORDER BY ts")
    suspend fun all(id: String?): List<Reading>

    /** Newest reading of one heater (hub status); null if it was never polled. */
    @Query("SELECT * FROM readings WHERE heaterId = :id ORDER BY ts DESC LIMIT 1")
    suspend fun latest(id: String): Reading?

    /** Closed window of readings, oldest first (hub history); [hubId] filters to one hub. */
    @Query("SELECT * FROM readings WHERE heaterId = :id AND ts >= :since AND (:hubId IS NULL OR hubId = :hubId) ORDER BY ts")
    suspend fun since(id: String, since: Long, hubId: String?): List<Reading>

    @Query("SELECT AVG(roomTemp) FROM readings WHERE heaterId = :id AND ts >= :since AND roomTemp IS NOT NULL")
    suspend fun avgRoomTempFor(id: String, since: Long): Double?

    @Query("DELETE FROM readings WHERE ts < :before")
    suspend fun prune(before: Long)

    @Query("SELECT COUNT(*) FROM readings")
    suspend fun count(): Int
}

@Dao
interface RssiDao {
    @Insert suspend fun insert(r: RssiSample)

    @Query("SELECT * FROM rssi WHERE heaterId = :id AND ts >= :since ORDER BY ts")
    fun history(id: String, since: Long): Flow<List<RssiSample>>

    /** Mean RSSI per heater over a recent window (for the nearest-heater hint). */
    @Query("SELECT * FROM rssi WHERE ts >= :since ORDER BY ts")
    fun allSince(since: Long): Flow<List<RssiSample>>

    @Query("SELECT heaterId, AVG(rssi) AS rssi, MAX(ts) AS ts FROM rssi WHERE ts >= :since GROUP BY heaterId")
    fun recent(since: Long): Flow<List<HeaterRssi>>

    @Query("SELECT * FROM rssi WHERE (:id IS NULL OR heaterId = :id) ORDER BY ts")
    suspend fun all(id: String?): List<RssiSample>

    /** Newest RSSI sample of one heater (hub status); null if none yet. */
    @Query("SELECT rssi FROM rssi WHERE heaterId = :id ORDER BY ts DESC LIMIT 1")
    suspend fun latestRssi(id: String): Int?

    /** Closed window of RSSI samples, oldest first (hub history). */
    @Query("SELECT * FROM rssi WHERE heaterId = :id AND ts >= :since ORDER BY ts")
    suspend fun since(id: String, since: Long): List<RssiSample>

    @Query("DELETE FROM rssi WHERE ts < :before")
    suspend fun prune(before: Long)

    @Query("SELECT COUNT(*) FROM rssi")
    suspend fun count(): Int

    /**
     * Strongest recent advertisement RSSI per heater. Heaters stop advertising while connected, so a
     * hub's own samples only exist while it is the one not connected: this is the ownership signal.
     */
    @Query("SELECT heaterId, MAX(rssi) AS rssi, MAX(ts) AS ts FROM rssi WHERE ts >= :since GROUP BY heaterId")
    suspend fun maxSince(since: Long): List<HeaterRssi>
}

@Dao
interface EventDao {
    @Insert suspend fun insert(e: Event)

    /** Filtered newest-first slice of the log (hub GET /api/logs, one heater's log in Detail). */
    @Query(
        "SELECT * FROM events WHERE ts >= :since" +
            " AND (:level IS NULL OR level = :level)" +
            " AND (:category IS NULL OR category = :category)" +
            " AND (:hubId IS NULL OR hubId = :hubId)" +
            " AND (:heater IS NULL OR heater = :heater) ORDER BY ts DESC LIMIT :limit"
    )
    suspend fun query(
        since: Long,
        level: String?,
        category: String?,
        hubId: String?,
        heater: String?,
        limit: Int,
    ): List<Event>

    @Query("SELECT * FROM events WHERE id = :id")
    suspend fun byId(id: Long): Event?

    /** Whole log, oldest first (CSV export). */
    @Query("SELECT * FROM events ORDER BY ts")
    suspend fun all(): List<Event>

    @Query("DELETE FROM events WHERE ts < :before")
    suspend fun prune(before: Long)

    @Query("SELECT COUNT(*) FROM events")
    suspend fun count(): Int
}

@Dao
interface TelemetryDao {
    @Insert suspend fun insert(t: TelemetrySample)

    @Query("SELECT * FROM telemetry WHERE ts >= :since ORDER BY ts")
    suspend fun since(since: Long): List<TelemetrySample>

    @Query("SELECT * FROM telemetry ORDER BY ts")
    suspend fun all(): List<TelemetrySample>

    @Query("DELETE FROM telemetry WHERE ts < :before")
    suspend fun prune(before: Long)

    @Query("SELECT COUNT(*) FROM telemetry")
    suspend fun count(): Int
}

@Database(
    entities = [Reading::class, RssiSample::class, Event::class, TelemetrySample::class],
    version = 4,
    exportSchema = true,
)
abstract class AppDb : RoomDatabase() {
    abstract fun readings(): ReadingDao
    abstract fun rssi(): RssiDao
    abstract fun events(): EventDao
    abstract fun telemetry(): TelemetryDao

    companion object {
        fun build(ctx: Context) = Room.databaseBuilder(ctx, AppDb::class.java, "dimplex.db")
            .fallbackToDestructiveMigration()
            .build()
    }
}
