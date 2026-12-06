package com.mohit.dimplex.hub

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import com.mohit.dimplex.app
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Everything the phone can say about itself, for GET /api/hub and the "Hub status" cards. Read-only
 * and cheap (no network I/O), so it is safe to call from an HTTP handler or a Compose screen.
 */
object Telemetry {
    /** True for 100.64.0.0/10, the CGNAT range Tailscale hands out. */
    fun isCgnat(a: InetAddress): Boolean {
        val b = a.address
        if (b.size != 4) return false
        val o0 = b[0].toInt() and 0xff
        val o1 = b[1].toInt() and 0xff
        return o0 == 100 && (o1 and 0xc0) == 64
    }

    /** Every usable address of this device, with the interface name it belongs to. */
    fun addresses(): List<Pair<String, InetAddress>> {
        val out = mutableListOf<Pair<String, InetAddress>>()
        try {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp) continue
                for (a in nif.inetAddresses) {
                    if (a.isLoopbackAddress || a.isAnyLocalAddress || a.isMulticastAddress || a.isLinkLocalAddress) continue
                    out += (nif.name ?: "") to a
                }
            }
        } catch (e: Exception) {
            Log.w(HubServer.TAG, "cannot list interfaces: ${e.message}")
        }
        return out
    }

    fun network(): NetworkDto {
        val addrs = addresses()
        val tail = addrs.firstOrNull { it.first.startsWith("tun") && isCgnat(it.second) }
        return NetworkDto(
            tailscaleUp = tail != null,
            tailscaleIp = tail?.second?.hostAddress?.substringBefore('%'),
            allIps = addrs.mapNotNull { it.second.hostAddress?.substringBefore('%') }.distinct(),
        )
    }

    fun battery(ctx: Context): BatteryDto {
        val i = runCatching { ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
        if (i == null) return BatteryDto()
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else null
        val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = when (status) {
            BatteryManager.BATTERY_STATUS_CHARGING, BatteryManager.BATTERY_STATUS_FULL -> true
            BatteryManager.BATTERY_STATUS_DISCHARGING, BatteryManager.BATTERY_STATUS_NOT_CHARGING -> false
            else -> null
        }
        val plugged = when (i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)) {
            BatteryManager.BATTERY_PLUGGED_AC -> "ac"
            BatteryManager.BATTERY_PLUGGED_USB -> "usb"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
            else -> "none"
        }
        val tempTenths = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        val temp = if (tempTenths != Int.MIN_VALUE && tempTenths > 0) tempTenths / 10.0 else null
        val health = when (i.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN)) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "good"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheat"
            BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "over-voltage"
            BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "failure"
            BatteryManager.BATTERY_HEALTH_COLD -> "cold"
            else -> "unknown"
        }
        return BatteryDto(percent = percent, charging = charging, plugged = plugged, tempC = temp, health = health)
    }

    @Suppress("DEPRECATION")
    fun wifi(ctx: Context): WifiDto {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = runCatching { cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) } }.getOrNull()
        val onWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val info = runCatching { wm?.connectionInfo }.getOrNull()
        // Without location permission Android returns "<unknown ssid>" and a placeholder MAC.
        val ssid = info?.ssid?.trim()?.takeIf { it.isNotEmpty() && !it.contains("unknown", ignoreCase = true) }
        val ipInt = info?.ipAddress ?: 0
        val ip = if (ipInt != 0) {
            byteArrayOf(
                (ipInt and 0xff).toByte(),
                (ipInt shr 8 and 0xff).toByte(),
                (ipInt shr 16 and 0xff).toByte(),
                (ipInt shr 24 and 0xff).toByte(),
            ).let { raw -> runCatching { InetAddress.getByAddress(raw).hostAddress }.getOrNull() }
        } else null
        val mbps = caps?.linkDownstreamBandwidthKbps?.takeIf { it > 0 }?.let { Math.round(it / 100.0) / 10.0 }
        val netId = info?.networkId ?: -1
        return WifiDto(
            connected = onWifi || netId >= 0,
            ssid = ssid,
            rssiDbm = info?.rssi?.takeIf { it != 0 && it > -127 },
            linkMbps = mbps,
            frequencyMHz = info?.frequency?.takeIf { it > 0 },
            ip = ip ?: addresses().firstOrNull { it.second is Inet4Address }?.second?.hostAddress,
        )
    }

    fun memory(): MemoryDto {
        val rt = Runtime.getRuntime()
        return MemoryDto(freeMb = rt.freeMemory() / (1024 * 1024), totalMb = rt.totalMemory() / (1024 * 1024))
    }

    fun bluetooth(ctx: Context): BluetoothDto {
        val adapter = runCatching {
            val mgr = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
            mgr?.adapter
        }.getOrNull()
        val enabled = runCatching { adapter?.isEnabled == true }.getOrDefault(false)
        return BluetoothDto(enabled = enabled)
    }

    @Suppress("DEPRECATION")
    fun appVersion(ctx: Context): String = runCatching {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
        "${pi.versionName ?: "?"}/$code"
    }.getOrDefault("?/0")

    /** Full GET /api/hub payload. [heaters] is the per-heater link health from [HubRuntime]. */
    fun hubDto(
        ctx: Context,
        heaters: List<HubHeaterDto>,
        tailscale: TailscaleDto? = null,
        poll: PollDto? = null,
    ): HubDto {
        val s = ctx.app.settings
        return HubDto(
            hubId = s.hubId,
            hubName = s.hubName,
            appVersion = appVersion(ctx),
            uptimeSec = (System.currentTimeMillis() - HubRuntime.bootMs) / 1000,
            battery = battery(ctx),
            wifi = wifi(ctx),
            network = network(),
            bluetooth = bluetooth(ctx),
            heaters = heaters,
            memory = memory(),
            tailscale = tailscale,
            poll = poll,
            serverTime = System.currentTimeMillis() / 1000,
        )
    }
}
