package com.mohit.dimplex.debug

import android.app.Application
import android.util.Log
import com.mohit.dimplex.app
import com.mohit.dimplex.ble.radio.RadioProvider
import com.mohit.dimplex.trace.Trace

// Installed from DimplexApp.onCreate through reflection when BuildConfig.DEBUG is set, so no release
// build ever references this class. It swaps the Bluetooth radio for TcpRadio and wires the debug
// receiver's state.
object HarnessInit {
    private const val TAG = "DimplexHarness"

    @Volatile
    private var radio: TcpRadio? = null

    @JvmStatic
    fun install(app: Application) {
        if (radio != null) return
        val dimplex = runCatching { app.app }.getOrNull() ?: return
        val tcp = TcpRadio { runCatching { dimplex.settings.hubName }.getOrDefault("node") }
        radio = tcp
        RadioProvider.radio = tcp
        DebugState.attach(app, tcp)
        Log.i(TAG, "harness installed (TcpRadio ${tcp.host}:${tcp.port})")
        Trace.event("harness.install", "host" to tcp.host, "port" to tcp.port)
    }

    fun current(): TcpRadio? = radio
}

// Shared state between HarnessInit and DebugReceiver.
object DebugState {
    @Volatile
    var app: Application? = null
        private set

    @Volatile
    var radio: TcpRadio? = null
        private set

    @Volatile
    var seq: Long = 0

    fun attach(application: Application, tcp: TcpRadio) {
        app = application
        radio = tcp
    }
}
