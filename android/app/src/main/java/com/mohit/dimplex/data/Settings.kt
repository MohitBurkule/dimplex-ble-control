package com.mohit.dimplex.data

import android.content.Context
import android.os.Build
import java.util.UUID

class Settings(context: Context) {
    private val p = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private fun changed(name: String) = EventLog.log("INFO", "HUB", "setting changed: $name")

    var pollSeconds: Int
        get() = p.getInt("poll_s", 60)
        set(v) { p.edit().putInt("poll_s", v.coerceIn(15, 3600)).apply(); changed("poll interval") }
    var startOnBoot: Boolean
        get() = p.getBoolean("boot", false)
        set(v) { p.edit().putBoolean("boot", v).apply(); changed("start on boot") }
    var scanEnabled: Boolean
        get() = p.getBoolean("scan", true)
        set(v) { p.edit().putBoolean("scan", v).apply(); changed("RSSI scanning") }
    /** Shared secret Tasker must send as extra "secret". Empty = receiver disabled. */
    var taskerSecret: String
        get() = p.getString("tasker_secret", "") ?: ""
        set(v) { p.edit().putString("tasker_secret", v).apply(); changed("tasker secret") }
    /** Window for the dashboard average room temperature. */
    var avgHours: Int
        get() = p.getInt("avg_h", 24)
        set(v) { p.edit().putInt("avg_h", v.coerceIn(1, 24 * 30)).apply(); changed("average window") }
    /** Sync heater RTC after a poll when drift exceeds 2 minutes. */
    var autoSyncClock: Boolean
        get() = p.getBoolean("clock_sync", false)
        set(v) { p.edit().putBoolean("clock_sync", v).apply(); changed("clock sync") }
    var serviceEnabled: Boolean
        get() = p.getBoolean("service", false)
        set(v) { p.edit().putBoolean("service", v).apply(); changed("tracking service") }

    /** Hub mode: serve the web page + JSON API on [hubPort] from the tracking service. */
    var hubEnabled: Boolean
        get() = p.getBoolean("hub", false)
        set(v) { p.edit().putBoolean("hub", v).apply(); changed("hub mode") }
    var hubPort: Int
        get() = p.getInt("hub_port", 8080)
        set(v) { p.edit().putInt("hub_port", v.coerceIn(1024, 65535)).apply(); changed("hub port") }
    /** Bearer token for the /api endpoints; empty = no auth (Tailscale is the boundary). Shared by all hubs. */
    var hubToken: String
        get() = p.getString("hub_token", "") ?: ""
        set(v) { p.edit().putString("hub_token", v.trim()).apply(); changed("hub token") }

    /** Stable random id of this hub, generated once and kept in prefs. */
    val hubId: String
        get() {
            val existing = p.getString("hub_id", null)
            if (existing != null && existing.isNotBlank()) return existing
            val id = UUID.randomUUID().toString()
            p.edit().putString("hub_id", id).commit()
            return id
        }
    /** User-editable display name; defaults to the device model. */
    var hubName: String
        get() = p.getString("hub_name", null)?.takeIf { it.isNotBlank() }
            ?: Build.MODEL?.takeIf { it.isNotBlank() }
            ?: "android"
        set(v) { p.edit().putString("hub_name", v.trim()).apply(); changed("hub name") }
    /** Other hubs' base URLs (http://100.x.y.z:8080), comma or newline separated. */
    var peerHubs: String
        get() = p.getString("peer_hubs", "") ?: ""
        set(v) { p.edit().putString("peer_hubs", v).apply(); changed("peer hubs") }

    fun peerUrls(): List<String> = peerHubs.split(Regex("[,\\s]+"))
        .map { it.trim().trimEnd('/') }
        .filter { it.startsWith("http://") || it.startsWith("https://") }
        .distinct()

    /** Manual owner for one heater (hub name or hub id); null = automatic. */
    fun ownerOverride(heaterId: String): String? =
        p.getString("owner_" + heaterId.uppercase(), null)?.takeIf { it.isNotBlank() }

    fun setOwnerOverride(heaterId: String, owner: String) {
        p.edit().putString("owner_" + heaterId.uppercase(), owner.trim()).apply()
        changed("owner override for $heaterId")
    }
}
