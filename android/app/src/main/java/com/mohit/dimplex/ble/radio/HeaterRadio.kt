package com.mohit.dimplex.ble.radio

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.util.Log
import com.mohit.dimplex.ble.GattException
import com.mohit.dimplex.ble.GattSession
import com.mohit.dimplex.ble.Pairing
import com.mohit.dimplex.trace.Trace
import java.util.UUID

// One open heater connection. Errors are thrown as GattException, exactly like the GATT stack path.
interface HeaterLink {
    suspend fun read(uuid: UUID): ByteArray
    suspend fun write(uuid: UUID, value: ByteArray)
    suspend fun rssi(): Int
    fun close()
    val disconnected: Boolean
}

// Everything the app does to a heater goes through this seam, so a test harness can replace the
// Bluetooth stack with a host-side radio without touching the polling or command code.
interface HeaterRadio {
    suspend fun ensureBonded(address: String, label: String, pin: String): Boolean

    // Opens a link; throws GattException like the real stack. The caller closes the link.
    suspend fun open(address: String): HeaterLink

    fun isEnabled(): Boolean

    // Advertisement scan filtered to [addresses]; [onAdv] gets the address and RSSI of each report.
    fun scan(addresses: Set<String>, onAdv: (address: String, rssi: Int) -> Unit): AutoCloseable
}

// Process-wide radio. Installed by DimplexApp with the Bluetooth implementation; a debug build
// replaces it with TcpRadio from HarnessInit.
object RadioProvider {
    @Volatile
    private var current: HeaterRadio? = null

    // Volatile reads/writes are done by the property itself: the field behind it is volatile.
    var radio: HeaterRadio
        get() = current ?: error("RadioProvider not installed")
        set(value) {
            current = value
        }

    fun install(ctx: Context) {
        if (current == null) current = BluetoothRadio(ctx.applicationContext)
    }

    fun installed(): Boolean = current != null
}

// The real implementation: the existing GattSession, Pairing and scanner code, unchanged in behaviour.
@SuppressLint("MissingPermission")
class BluetoothRadio(private val ctx: Context) : HeaterRadio {
    private val adapter get() = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    override fun isEnabled(): Boolean = runCatching { adapter?.isEnabled == true }.getOrDefault(false)

    override suspend fun ensureBonded(address: String, label: String, pin: String): Boolean {
        val a = adapter ?: throw GattException("no bluetooth adapter")
        val device = a.getRemoteDevice(address)
        return Trace.span("pairing", "addr" to address, "label" to label) {
            Pairing.ensureBonded(ctx, device, label, pin)
        }
    }

    override suspend fun open(address: String): HeaterLink {
        val a = adapter ?: throw GattException("no bluetooth adapter")
        if (!a.isEnabled) throw GattException("bluetooth off")
        return GattLink(GattSession.open(ctx, a.getRemoteDevice(address)))
    }

    override fun scan(addresses: Set<String>, onAdv: (address: String, rssi: Int) -> Unit): AutoCloseable {
        val scanner = adapter?.bluetoothLeScanner ?: return AutoCloseable {}
        // Filters are required for scanning to continue with the screen off.
        val filters = addresses.map { ScanFilter.Builder().setDeviceAddress(it).build() }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) =
                onAdv(result.device.address.uppercase(), result.rssi)

            override fun onBatchScanResults(results: MutableList<ScanResult>) =
                results.forEach { onAdv(it.device.address.uppercase(), it.rssi) }

            override fun onScanFailed(errorCode: Int) {
                Log.w("DimplexScan", "scan failed $errorCode")
                Trace.event("ble.scan.failed", "code" to errorCode)
            }
        }
        runCatching { scanner.startScan(filters, settings, cb) }
            .onFailure { Log.w("DimplexScan", "startScan failed", it) }
        Trace.event("ble.scan", "addrs" to addresses.size)
        return AutoCloseable { runCatching { scanner.stopScan(cb) } }
    }

    // Adapter-free check used where the UI only needs to know whether a radio is usable at all.
    fun hasAdapter(): Boolean = adapter != null
}

private class GattLink(private val session: GattSession) : HeaterLink {
    override suspend fun read(uuid: UUID): ByteArray = session.read(uuid)
    override suspend fun write(uuid: UUID, value: ByteArray) = session.write(uuid, value)
    override suspend fun rssi(): Int = session.rssi()
    override fun close() = session.close()
    override val disconnected: Boolean get() = session.disconnected
}
