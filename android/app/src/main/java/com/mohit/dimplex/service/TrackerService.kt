package com.mohit.dimplex.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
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
import com.mohit.dimplex.data.TelemetrySample
import com.mohit.dimplex.hub.HubServer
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
    /** heaterId -> earliest time we try it again after failures (exponential backoff). */
    private val nextTry = HashMap<String, Long>()
    private var hub: HubServer? = null
    /** Multi-hub ownership refresh (every 2 minutes) while hub mode is on. */
    private var ownerJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var pollText = "Starting…"

    override fun onCreate() {
        super.onCreate()
        createChannel(this)
        ServiceCompat.startForeground(
            this, NOTIF_ID, notification(),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0,
        )
        scanner = RssiScanner(this, app.db, lifecycleScope)
        lifecycleScope.launch {
            app.heaters.list.collectLatest { list ->
                if (app.settings.scanEnabled) scanner.start(list.map { it.address }.toSet()) else scanner.stop()
            }
        }
        lifecycleScope.launch {
            while (true) {
                val now = System.currentTimeMillis()
                val month = now - 30L * 24 * 3600 * 1000
                app.db.readings().prune(month); app.db.rssi().prune(month)
                app.db.events().prune(month); app.db.telemetry().prune(month)
                delay(24 * 3600 * 1000L)
            }
        }
        lifecycleScope.launch {
            while (true) {
                runCatching {
                    val info = app.cluster.localInfo()
                    app.db.telemetry().insert(
                        TelemetrySample(
                            ts = System.currentTimeMillis(),
                            hubId = info.hubId,
                            batteryPct = info.battery.percent,
                            charging = info.battery.charging,
                            wifiRssi = info.wifi.rssiDbm,
                            linkMbps = info.wifi.linkMbps,
                            tailscaleUp = info.network.tailscaleUp,
                            freeMb = info.memory.freeMb.toInt(),
                        )
                    )
                }
                delay(5 * 60_000L)
            }
        }
        startPolling()
        syncHub()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_REFRESH -> { nextTry.clear(); startPolling() }
            ACTION_HUB -> syncHub()
        }
        return START_STICKY
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = lifecycleScope.launch {
            while (true) {
                // With hub mode on, wait for the first ownership evaluation so we only poll heaters we own.
                if (app.settings.hubEnabled) app.cluster.awaitReady()
                val now = System.currentTimeMillis()
                app.controller.pollAll(skip = { (nextTry[it.id] ?: 0) > now || !app.cluster.ownsLocally(it.id) })
                val st = app.controller.status.value
                for (h in app.heaters.list.value) {
                    val f = st[h.id]?.failures ?: 0
                    if (f == 0) nextTry.remove(h.id)
                    else nextTry[h.id] = System.currentTimeMillis() + min(30 * 60_000L, 30_000L shl min(f - 1, 6))
                }
                val errs = st.values.count { it.lastError != null }
                update("${app.heaters.list.value.size} heaters · last poll ${java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(System.currentTimeMillis())}" +
                    if (errs > 0) " · $errs failing" else "")
                delay(app.settings.pollSeconds * 1000L)
            }
        }
    }

    /** Start/stop/restart the hub server so it matches the settings (port and token included). */
    private fun syncHub() {
        stopHub()
        val s = app.settings
        if (s.hubEnabled) {
            acquireLocks()
            hub = HubServer(this, s.hubPort, s.hubToken).also { it.start(lifecycleScope) }
            ownerJob?.cancel()
            ownerJob = lifecycleScope.launch {
                while (true) {
                    runCatching { app.cluster.refresh() }
                    delay(OWNERSHIP_INTERVAL_MS)
                }
            }
        }
        update(pollText)
    }

    private fun stopHub() {
        ownerJob?.cancel()
        ownerJob = null
        hub?.stop()
        hub = null
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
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
        stopHub()
        scanner.stop()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "tracker"
        const val NOTIF_ID = 1
        const val ACTION_REFRESH = "com.mohit.dimplex.service.REFRESH"
        const val ACTION_HUB = "com.mohit.dimplex.service.HUB"
        private const val OWNERSHIP_INTERVAL_MS = 2 * 60_000L

        fun createChannel(ctx: Context) {
            ctx.getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(CHANNEL, "Heater tracking", NotificationManager.IMPORTANCE_LOW))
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
