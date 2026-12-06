package com.mohit.dimplex.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.mohit.dimplex.app
import com.mohit.dimplex.ble.RssiScanner
import com.mohit.dimplex.hub.HubLog
import com.mohit.dimplex.hub.HubServer
import com.mohit.dimplex.hub.TailscaleFlip
import com.mohit.dimplex.trace.Trace
import com.mohit.dimplex.ui.MainActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.min

/** Foreground service: periodic polling of all heaters + continuous RSSI scanning (+ hub HTTP server). */
class TrackerService : LifecycleService() {
    private lateinit var scanner: RssiScanner
    private var pollJob: Job? = null
    private var watchdogJob: Job? = null
    private var hub: HubServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var tailscaleJob: Job? = null
    private var rebindJob: Job? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var pollText = "Starting…"
    /** True while hub mode runs, so we only log real transitions. */
    private var hubWasOn = false
    /** Remote hub mode: this phone is a client of another hub, so it must not touch Bluetooth. */
    private val remoteMode get() = app.settings.remoteEnabled

    override fun onCreate() {
        super.onCreate()
        createChannel(this)
        ServiceCompat.startForeground(
            this, NOTIF_ID, notification(),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0,
        )
        instance = this
        scanner = RssiScanner(app.db, lifecycleScope)
        lifecycleScope.launch {
            app.heaters.list.collectLatest { list ->
                if (app.settings.scanEnabled && !remoteMode) scanner.start(list.map { it.address }.toSet()) else scanner.stop()
            }
        }
        lifecycleScope.launch {
            Trace.span("loop.prune") {
            while (true) {
                val week = System.currentTimeMillis() - 30L * 24 * 3600 * 1000
                app.db.readings().prune(week); app.db.rssi().prune(week)
                app.db.events().prune(week); app.db.telemetry().prune(week)
                HubLog.info(HubLog.HUB, "pruned readings, rssi, events and telemetry older than 30 days")
                delay(6 * 3600 * 1000L)
            }
            }
        }
        startPolling()
        registerNetworkWatch()
        syncHub()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_REFRESH -> if (!remoteMode) { app.hub.clearAllBackoff("manual refresh"); startPolling() }
            ACTION_HUB -> syncHub()
        }
        return START_STICKY
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = lifecycleScope.launch {
            Trace.span("loop.poll", "interval" to app.settings.pollSeconds) {
            while (true) {
                if (remoteMode) {
                    update("remote hub mode · local polling off")
                    delay(30_000L)
                    continue
                }
                app.hub.markLoopAlive()
                val started = System.currentTimeMillis()
                Trace.event("poll.cycle.start", "heaters" to app.heaters.list.value.size)
                val hubMode = app.settings.hubEnabled
                var polled = 0
                var ok = 0
                var skippedBackoff = 0
                var skippedOwner = 0
                val failedLabels = mutableListOf<Pair<String, String>>()
                for (h in app.heaters.list.value) {
                    val now = System.currentTimeMillis()
                    // A heater that failed recently is retried soon: 3 min at most in hub mode.
                    val backoffUntil = app.hub.backoffUntil(h.id)
                    if (backoffUntil > now) {
                        skippedBackoff++
                        Trace.event("poll.skip", "heater" to h.label, "why" to "backoff", "leftMs" to (backoffUntil - now))
                        continue
                    }
                    // A heater accepts one connection: only the owning hub may poll it.
                    if (hubMode && !app.hub.isOwner(h.label)) {
                        skippedOwner++
                        Trace.event("poll.skip", "heater" to h.label, "why" to "not-owner")
                        continue
                    }
                    polled++
                    app.hub.markPollStart(h)
                    val error = app.controller.pollTimed(h)
                    if (error == null) {
                        ok++
                        app.hub.clearBackoff(h.id)
                    } else {
                        failedLabels += h.label to error
                        val f = app.controller.status.value[h.id]?.failures ?: 1
                        val wait = backoffMs(f, hubMode)
                        app.hub.setBackoff(h.id, System.currentTimeMillis() + wait)
                        Trace.event("poll.backoff", "heater" to h.label, "failures" to f, "ms" to wait, "err" to error)
                    }
                }
                val failed = failedLabels.size
                val took = (System.currentTimeMillis() - started) / 1000
                Trace.event(
                    "poll.cycle", "polled" to polled, "ok" to ok, "failed" to failed,
                    "skippedBackoff" to skippedBackoff, "skippedOwner" to skippedOwner,
                    "ms" to (System.currentTimeMillis() - started),
                )
                HubLog.info(
                    HubLog.HUB,
                    "poll cycle: $polled polled, $ok ok, $failed failed, " +
                        "${skippedBackoff + skippedOwner} skipped (backoff $skippedBackoff, " +
                        "not owner $skippedOwner) in $took s",
                )
                for ((label, error) in failedLabels) HubLog.warn(HubLog.HUB, "poll failed: $error", label)
                val intervalMs = app.settings.pollSeconds * 1000L
                app.hub.markCycleDone(ok, failed, System.currentTimeMillis() + intervalMs)
                val errs = app.controller.status.value.values.count { it.lastError != null }
                update(
                    "${app.heaters.list.value.size} heaters · last poll " +
                        java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(System.currentTimeMillis()) +
                        if (errs > 0) " · $errs failing" else "",
                )
                delay(intervalMs)
            }
            }
        }
    }

    /**
     * Backoff after [failures] consecutive failures: 30 s, 1 min, 2 min, then 3 min at most in hub
     * mode (a heater that was briefly out of reach must be refreshed again soon); 30 min otherwise.
     */
    private fun backoffMs(failures: Int, hubMode: Boolean): Long {
        if (failures <= 0) return 0L
        if (hubMode) return HUB_BACKOFF_MS[min(failures - 1, HUB_BACKOFF_MS.size - 1)]
        return min(30 * 60_000L, 30_000L shl min(failures - 1, 6))
    }

    /**
     * Restarts the polling loop when it stopped completing cycles: the stuck job is cancelled, which
     * unwinds its BleLock.withLock and releases the mutex, then a fresh loop starts. The mutex is
     * never force-unlocked, so a late BLE callback cannot race a second connection.
     */
    private fun restartPolling(reason: String) {
        Trace.event("watchdog.restart", "reason" to reason)
        app.hub.markStall()
        HubLog.error(HubLog.HUB, "poll loop stalled, restarting ($reason)")
        pollJob?.cancel()
        pollJob = null
        startPolling()
    }

    /** Hub mode only: every 60 s, restart the polling loop when it stopped completing cycles. */
    private fun startPollWatchdog() {
        if (watchdogJob?.isActive == true) return
        watchdogJob = lifecycleScope.launch {
            Trace.span("loop.watchdog") {
            while (true) {
                delay(60_000L)
                if (remoteMode || !app.settings.hubEnabled) continue
                val alive = app.hub.loopAliveTs
                val age = if (alive <= 0L) 0L else System.currentTimeMillis() - alive
                val limit = app.hub.stallAfterMs()
                Trace.event("watchdog", "loopAliveTs" to alive, "ageMs" to age, "limitMs" to limit)
                if (alive <= 0L) app.hub.markLoopAlive()
                else if (age > limit) restartPolling("no cycle for ${age / 1000}s, limit ${limit / 1000}s")
            }
            }
        }
    }

    /** Start/stop/restart the hub server so it matches the settings (port and token included). */
    private fun syncHub() {
        stopHub()
        val s = app.settings
        if (s.hubEnabled) {
            acquireLocks()
            // Ownership pass + 5-minute telemetry snapshots for the multi-hub view.
            app.hub.start(lifecycleScope)
            hub = HubServer(this, s.hubPort, s.hubToken).also { it.start(lifecycleScope) }
            startTailscaleWatch()
            startPollWatchdog()
            if (!hubWasOn) HubLog.info(HubLog.HUB, "hub mode on: ${s.hubName} (${s.hubId}) port ${s.hubPort}")
            hubWasOn = true
        } else if (hubWasOn) {
            HubLog.info(HubLog.HUB, "hub mode off")
            hubWasOn = false
        }
        update(pollText)
    }

    private fun stopHub() {
        tailscaleJob?.cancel()
        tailscaleJob = null
        watchdogJob?.cancel()
        watchdogJob = null
        rebindJob?.cancel()
        rebindJob = null
        hub?.stop()
        hub = null
        app.hub.stop()
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
    }

    // ---- hub reachability --------------------------------------------------------------------

    /**
     * Every 30 s: Android can drop the Tailscale tunnel (Doze, VPN killed, Wi-Fi off), which makes the
     * hub unreachable for every remote phone while polling and serving keep working locally. A flip is
     * logged, written to the telemetry table at once and, when the tunnel went down, raised as a
     * high-priority notification that opens the Tailscale app.
     */
    private fun startTailscaleWatch() {
        if (tailscaleJob?.isActive == true) return
        tailscaleJob = lifecycleScope.launch {
            Trace.span("loop.tailscale") {
            while (true) {
                val flip = runCatching { app.hub.checkTailscale() }.getOrNull()
                Trace.event("watchdog.tailscale", "flip" to flip?.up)
                if (flip != null) notifyTailscale(flip)
                delay(30_000L)
            }
            }
        }
    }

    private fun notifyTailscale(flip: TailscaleFlip) {
        val nm = getSystemService(NotificationManager::class.java)
        if (flip.up) {
            runCatching { nm.cancel(TAILSCALE_NOTIF_ID) }
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            HubLog.warn(HubLog.HUB, "tailscale alert not shown: notifications are not permitted")
            return
        }
        createAlertChannel(this)
        val tailscale = runCatching { packageManager.getLaunchIntentForPackage(TAILSCALE_PACKAGE) }.getOrNull()
        val open = PendingIntent.getActivity(
            this, 0, tailscale ?: Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, ALERT_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("Hub lost Tailscale — remote phones can't reach it")
            .setContentText("Tap to open Tailscale and reconnect.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(open)
        if (tailscale != null) builder.addAction(0, "Open Tailscale", open)
        runCatching { nm.notify(TAILSCALE_NOTIF_ID, builder.build()) }
    }

    /**
     * The listening socket is bound to 0.0.0.0, but after Wi-Fi or the VPN came back the interfaces it
     * answers on are different, and an accept error leaves the server dead until the service restarts.
     * So a network change restarts the server if needed and always re-binds the socket.
     */
    private fun registerNetworkWatch() {
        if (netCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Trace.event("net.callback", "what" to "available", "network" to network.toString())
                // Back online: give every heater a fresh chance instead of waiting out a backoff.
                app.hub.clearAllBackoff("network available")
                interfacesChanged()
            }
            override fun onLost(network: Network): Unit {
                Trace.event("net.callback", "what" to "lost", "network" to network.toString())
                interfacesChanged()
            }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                Trace.event("net.callback", "what" to "capabilities", "vpn" to caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
                interfacesChanged()
            }
        }
        val onDefault = runCatching { cm.registerDefaultNetworkCallback(cb) }.isSuccess
        val onVpn = runCatching {
            cm.registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_VPN).build(), cb,
            )
        }.isSuccess
        if (onDefault || onVpn) netCallback = cb
    }

    private fun unregisterNetworkWatch() {
        val cb = netCallback ?: return
        netCallback = null
        runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
    }

    private fun interfacesChanged() {
        if (!app.settings.hubEnabled) return
        rebindJob?.cancel()
        rebindJob = lifecycleScope.launch {
            delay(2_000L)
            val server = hub ?: return@launch
            server.ensureRunning(lifecycleScope)
            server.rebind()
            HubLog.info(HubLog.HUB, "network changed: hub server re-bound on 0.0.0.0:${app.settings.hubPort}")
        }
    }

    /** Keep Wi-Fi and the CPU alive while hub mode is on: the phone is the heater hub, screen off. */
    @SuppressLint("WakelockTimeout")
    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        if (wakeLock == null) wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dimplex:hub")
        wakeLock?.takeIf { !it.isHeld }?.acquire()
        if (wifiLock == null) {
            wifiLock = getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "dimplex:hub")
        }
        wifiLock?.takeIf { !it.isHeld }?.acquire()
    }

    private fun notification(): Notification =
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Dimplex heater tracking")
            .setContentText(pollText + if (hub != null) " · Hub on :${app.settings.hubPort}" else "")
            .setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .build()

    private fun update(text: String) {
        pollText = text
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification())
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        stopHub()
        unregisterNetworkWatch()
        scanner.stop()
        super.onDestroy()
    }

    // Observability for the harness dump: which long-lived loops are alive right now.
    fun debugJobs(): Map<String, Any?> = mapOf(
        "poll" to (pollJob?.isActive == true),
        "watchdog" to (watchdogJob?.isActive == true),
        "tailscale" to (tailscaleJob?.isActive == true),
        "rebind" to (rebindJob?.isActive == true),
        "hubServer" to (hub != null),
        "scanner" to scanner.running,
        "remoteMode" to remoteMode,
        "hubWasOn" to hubWasOn,
        "pollText" to pollText,
        "netCallback" to (netCallback != null),
    )

    companion object {
        // Last started instance, for the harness dump (null when the service is not running).
        @Volatile
        var instance: TrackerService? = null

        const val CHANNEL = "tracker"
        const val NOTIF_ID = 1
        const val ALERT_CHANNEL = "hub_alerts"
        const val TAILSCALE_NOTIF_ID = 2
        const val TAILSCALE_PACKAGE = "com.tailscale.ipn"
        const val ACTION_REFRESH = "com.mohit.dimplex.service.REFRESH"
        const val ACTION_HUB = "com.mohit.dimplex.service.HUB"

        /** Failure backoff in hub mode: 30 s, 1 min, 2 min, then 3 min at most. */
        private val HUB_BACKOFF_MS = longArrayOf(30_000L, 60_000L, 120_000L, 180_000L)

        fun createChannel(ctx: Context) {
            ctx.getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(CHANNEL, "Heater tracking", NotificationManager.IMPORTANCE_LOW))
        }

        /** High priority, so the "hub fell off Tailscale" warning is visible immediately. */
        fun createAlertChannel(ctx: Context) {
            ctx.getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(ALERT_CHANNEL, "Hub alerts", NotificationManager.IMPORTANCE_HIGH))
        }

        fun start(ctx: Context, refresh: Boolean = false) {
            val i = Intent(ctx, TrackerService::class.java)
            if (refresh) i.action = ACTION_REFRESH
            ContextCompat.startForegroundService(ctx, i)
        }

        /** Re-read the hub settings and start/stop/restart the server in the running service. */
        fun reloadHub(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, TrackerService::class.java).setAction(ACTION_HUB))
        }

        fun stop(ctx: Context) = ctx.stopService(Intent(ctx, TrackerService::class.java))
    }
}
