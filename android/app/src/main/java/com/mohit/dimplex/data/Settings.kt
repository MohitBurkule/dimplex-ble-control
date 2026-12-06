package com.mohit.dimplex.data

import android.content.Context
import android.os.Build
import com.mohit.dimplex.hub.HubLog
import com.mohit.dimplex.trace.Trace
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

    // Harness tracing: only honoured in a debug build (see [com.mohit.dimplex.trace.Trace]).
    var traceEnabled: Boolean
        get() = p.getBoolean("trace", false)
        set(v) = record("trace", v) { it.putBoolean("trace", v) }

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

    /** Remote hub client: read and command another phone's hub instead of this phone's radio. */
    var remoteEnabled: Boolean
        get() = p.getBoolean("remote", false)
        set(v) = record("remote", v) { it.putBoolean("remote", v) }

    /** Hub address as typed: 100.x.y.z, name.tailnet.ts.net or a full http(s)://host:port URL. */
    var remoteUrlRaw: String
        get() = p.getString("remote_url", "") ?: ""
        set(v) = record("remote_url", v.trim()) { it.putString("remote_url", v.trim()) }

    /** Bearer token of the remote hub; empty = that hub has no auth (Tailscale is the boundary). */
    var remoteToken: String
        get() = p.getString("remote_token", "") ?: ""
        set(v) = record("remote_token", v.trim()) { it.putString("remote_token", v.trim()) }

    /** Base URL of the remote hub, normalised to scheme://host:port, or "" when unset. */
    fun remoteBaseUrl(): String = normalizeHubUrl(remoteUrlRaw)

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

    // Debug harness only: wipe every preference (a reset puts the app back to first-run state).
    fun clearAll() {
        p.edit().clear().commit()
    }

    // Debug harness only: pin the hub id to a fixed value (never called in normal use).
    fun setHubId(value: String) {
        p.edit().putString("hub_id", value.trim()).apply()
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
        if (key != "trace") Trace.event("setting", "key" to key, "value" to value)
    }
}

/**
 * Turn what a user types for a remote hub into "scheme://host:port" with no trailing slash:
 * "100.101.102.103", "phone.tailnet.ts.net", "http://host", "[fd7a::1]" and full URLs all work.
 * The scheme defaults to http, the port to 8080 (the hub default).
 */
fun normalizeHubUrl(raw: String): String {
    val text = raw.trim()
    if (text.isEmpty()) return ""
    val lower = text.lowercase()
    val isUrl = lower.startsWith("http://") || lower.startsWith("https://")
    val scheme = if (lower.startsWith("https://")) "https://" else "http://"
    val rest = (if (isUrl) text.substringAfter("://") else text).substringBefore('/').substringBefore('?').trim()
    if (rest.isEmpty()) return ""
    val hostPort = when {
        rest.startsWith("[") -> {
            val close = rest.indexOf(']')
            if (close < 0) return ""
            val host = rest.substring(0, close + 1)
            val port = rest.substring(close + 1).removePrefix(":")
            host + ":" + (port.takeIf { it.isNotEmpty() && it.all { c -> c.isDigit() } } ?: "8080")
        }
        rest.count { it == ':' } == 1 -> {
            val host = rest.substringBefore(':')
            val port = rest.substringAfter(':')
            host + ":" + (port.takeIf { it.isNotEmpty() && it.all { c -> c.isDigit() } } ?: "8080")
        }
        // More than one colon and no brackets: a bare IPv6 address.
        rest.contains(':') -> "[$rest]:8080"
        else -> "$rest:8080"
    }
    return scheme + hostPort
}
