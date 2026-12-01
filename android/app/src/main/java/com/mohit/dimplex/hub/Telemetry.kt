package com.mohit.dimplex.hub

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import android.os.BatteryManager
import androidx.core.content.pm.PackageInfoCompat
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections

/**
 * Device sensors for hub telemetry. Every reader fails soft: an unavailable value comes back as
 * null or a placeholder, never as an exception.
 */
object Telemetry {
    private const val MB = 1024L * 1024L

    fun battery(ctx: Context): BatteryDto = runCatching {
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val status = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val plugged = i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val temp = i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val health = i?.getIntExtra(BatteryManager.EXTRA_HEALTH, 0) ?: 0
        BatteryDto(
            percent = if (level >= 0 && scale > 0) level * 100 / scale else null,
            charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL,
            plugged = when (plugged) {
                BatteryManager.BATTERY_PLUGGED_AC -> "ac"
                BatteryManager.BATTERY_PLUGGED_USB -> "usb"
                BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
                else -> "none"
            },
            tempC = if (temp == Int.MIN_VALUE) null else temp / 10.0,
            health = healthName(health),
        )
    }.getOrDefault(BatteryDto(null, false, "none", null, "unknown"))

    private fun healthName(h: Int): String = when (h) {
        BatteryManager.BATTERY_HEALTH_GOOD -> "good"
        BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheat"
        BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
        BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "over voltage"
        BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "failure"
        BatteryManager.BATTERY_HEALTH_COLD -> "cold"
        else -> "unknown"
    }

    /** Wi-Fi details from WifiManager.connectionInfo (deprecated, still the simplest source; needs ACCESS_WIFI_STATE). */
    fun wifi(ctx: Context): WifiDto {
        val wlanIp = ipv4Addresses().firstOrNull { it.first.startsWith("wlan") }?.second
        return runCatching {
            @Suppress("DEPRECATION")
            val info = ctx.getSystemService(WifiManager::class.java).connectionInfo
            val connected = info.supplicantState == SupplicantState.COMPLETED
            val raw = info.ssid?.trim('"')
            // Android hides the SSID ("<unknown ssid>") without location permission; report a placeholder.
            val ssid = raw?.takeIf { it.isNotEmpty() && !it.contains("unknown", ignoreCase = true) } ?: "<unknown>"
            WifiDto(
                connected = connected,
                ssid = ssid,
                rssiDbm = if (connected) info.rssi else null,
                linkMbps = if (connected && info.linkSpeed > 0) info.linkSpeed else null,
                frequencyMHz = if (connected && info.frequency > 0) info.frequency else null,
                ip = wlanIp,
            )
        }.getOrDefault(WifiDto(false, "<unknown>", null, null, null, wlanIp))
    }

    /** Tailscale hands out 100.64.0.0/10 addresses on a tun* interface. */
    fun isTailscale(a: InetAddress): Boolean {
        if (a !is Inet4Address) return false
        val b = a.address
        val second = b[1].toInt() and 0xff
        return (b[0].toInt() and 0xff) == 100 && second in 64..127
    }

    fun network(): NetworkDto {
        val up = interfaces().filter { runCatching { it.isUp }.getOrDefault(false) }
        val tsAddr = up.filter { it.name.startsWith("tun") }
            .flatMap { Collections.list(it.inetAddresses) }
            .firstOrNull { isTailscale(it) }
        val all = up.flatMap { Collections.list(it.inetAddresses) }
            .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress && !it.isAnyLocalAddress && !it.isMulticastAddress }
            .mapNotNull { it.hostAddress?.substringBefore('%') }
            .distinct()
        return NetworkDto(
            tailscaleUp = tsAddr != null,
            tailscaleIp = tsAddr?.hostAddress?.substringBefore('%'),
            allIps = all,
        )
    }

    /** (interface name, IPv4 host) for every up interface with an IPv4 address. */
    private fun ipv4Addresses(): List<Pair<String, String>> = interfaces()
        .filter { runCatching { it.isUp }.getOrDefault(false) }
        .flatMap { n -> Collections.list(n.inetAddresses).filter { it is Inet4Address }.map { n.name to it.hostAddress.substringBefore('%') } }

    private fun interfaces(): List<NetworkInterface> =
        runCatching { Collections.list(NetworkInterface.getNetworkInterfaces()) }.getOrDefault(emptyList())

    @SuppressLint("MissingPermission")
    fun bluetoothOn(ctx: Context): Boolean = runCatching {
        ctx.getSystemService(BluetoothManager::class.java).adapter?.isEnabled == true
    }.getOrDefault(false)

    fun memory(ctx: Context): MemoryDto = runCatching {
        val mi = ActivityManager.MemoryInfo()
        ctx.getSystemService(ActivityManager::class.java).getMemoryInfo(mi)
        MemoryDto(freeMb = mi.availMem / MB, totalMb = mi.totalMem / MB)
    }.getOrDefault(MemoryDto(0L, 0L))

    /** versionName and versionCode from the installed package. */
    fun version(ctx: Context): Pair<String, Long> = runCatching {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        (pi.versionName ?: "?") to PackageInfoCompat.getLongVersionCode(pi)
    }.getOrDefault("?" to 0L)
}
