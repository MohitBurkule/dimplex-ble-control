package com.mohit.dimplex.data

import android.content.Context
import android.os.Build
import com.mohit.dimplex.hub.HubLog
import java.util.UUID

class Settings(context: Context) {
    private val p = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var pollSeconds: Int
        get() = p.getInt("poll_s", 60)
        set(v) = record("poll_s", v.coerceIn(15, 3600)) { it.putInt("poll_s", v.coerceIn(15, 3600)) }
    var startOnBoot: Boolean
        get() = p.getBoolean("boot", false)
        set(v) = record("boot", v) { it.putBoolean("boot", v) }
    var scanEnabled: Boolean
        get() = p.getBoolean("scan", true)
        set(v) = record("scan", v) { it.putBoolean("scan", v) }
    /** Shared secret Tasker must send as extra "secret". Empty = receiver disabled. */
    var taskerSecret: String
        get() = p.getString("tasker_secret", "") ?: ""
        set(v) = record("tasker_secret", v) { it.putString("tasker_secret", v) }
    /** Window for the dashboard average room temperature. */
    var avgHours: Int
        get() = p.getInt("avg_h", 24)
        set(v) = record("avg_h", v.coerceIn(1, 24 * 30)) { it.putInt("avg_h", v.coerceIn(1, 24 * 30)) }
    /** Sync heater RTC after a poll when drift exceeds 2 minutes. */
    var autoSyncClock: Boolean
        get() = p.getBoolean("clock_sync", false)
        set(v) = record("clock_sync", v) { it.putBoolean("clock_sync", v) }
    var serviceEnabled: Boolean
        get() = p.getBoolean("service", false)
        set(v) = record("service", v) { it.putBoolean("service", v) }

    /** Hub mode: serve the web page + JSON API on [hubPort] from the tracking service. */
    var hubEnabled: Boolean
        get() = p.getBoolean("hub", false)
        set(v) = record("hub", v) { it.putBoolean("hub", v) }
    var hubPort: Int
        get() = p.getInt("hub_port", 8080)
        set(v) = record("hub_port", v.coerceIn(1024, 65535)) { it.putInt("hub_port", v.coerceIn(1024, 65535)) }
    /** Bearer token for the /api endpoints; empty = no auth (Tailscale is the boundary). */
    var hubToken: String
        get() = p.getString("hub_token", "") ?: ""
        set(v) = record("hub_token", v.trim()) { it.putString("hub_token", v.trim()) }

    /**
     * Stable identity of this phone as a hub. Generated once and kept forever, so readings and logs
     * stay attributable when several phones act as hubs (and after a rename).
     */
    val hubId: String
        get() {
            p.getString("hub_id", null)?.takeIf { it.isNotBlank() }?.let { return it }
            val fresh = UUID.randomUUID().toString()
            p.edit().putString("hub_id", fresh).apply()
            return fresh
        }

    /** Display name shared with peers and shown in the UI; defaults to the device model. */
    var hubName: String
        get() = p.getString("hub_name", null)?.takeIf { it.isNotBlank() }
            ?: (Build.MODEL?.takeIf { it.isNotBlank() } ?: "android")
        set(v) = record("hub_name", v.trim()) { it.putString("hub_name", v.trim()) }

    /** Peer hub base URLs, comma or newline separated (empty = this phone is the only hub). */
    var peerHubsRaw: String
        get() = p.getString("peer_hubs", "") ?: ""
        set(v) = record("peer_hubs", v.trim()) { it.putString("peer_hubs", v.trim()) }

    /** Parsed peer base URLs, normalised to scheme://host[:port] with no trailing slash. */
    fun peerUrls(): List<String> = peerHubsRaw
        .split(',', '\n', ' ')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .map { if (it.startsWith("http://") || it.startsWith("https://")) it else "http://$it" }
        .map { it.trimEnd('/') }
        .distinct()

    /** Manual owner override for one heater: a hub name or hub id. Empty = automatic by RSSI. */
    fun ownerOverride(label: String): String =
        p.getString("owner:" + label.lowercase(), "") ?: ""

    fun setOwnerOverride(label: String, value: String) {
        val v = value.trim()
        val changed = ownerOverride(label) != v
        p.edit().putString("owner:" + label.lowercase(), v).apply()
        if (changed) HubLog.info(HubLog.HUB, "owner override ${label} = ${v.ifEmpty { "auto" }}")
    }

    /** Every manual override, keyed by lowercase heater label (only non-empty entries). */
    fun ownerOverrides(): Map<String, String> = p.all.entries
        .filter { it.key.startsWith("owner:") && it.value is String && (it.value as String).isNotBlank() }
        .associate { it.key.removePrefix("owner:") to it.value as String }

    /** Apply a preference, then note real changes in the event log (secrets are redacted). */
    private fun record(key: String, value: Any, write: (android.content.SharedPreferences.Editor) -> Unit) {
        val previous = p.all[key]
        val e = p.edit()
        write(e)
        e.apply()
        if (previous == value) return
        HubLog.info(HubLog.HUB, "setting $key = ${if (key.contains("token") || key.contains("secret")) "…" else value}")
    }
}
