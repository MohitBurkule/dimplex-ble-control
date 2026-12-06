package com.mohit.dimplex

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import com.mohit.dimplex.ble.HeaterController
import com.mohit.dimplex.data.AppDb
import com.mohit.dimplex.data.HeaterSource
import com.mohit.dimplex.data.HeaterStore
import com.mohit.dimplex.data.LocalHeaterSource
import com.mohit.dimplex.data.RemoteRepository
import com.mohit.dimplex.data.Settings
import com.mohit.dimplex.hub.HubLog
import com.mohit.dimplex.hub.HubRuntime

class DimplexApp : Application() {
    /** Outlives screens: commands started from a card must not die when Compose rebuilds it. */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var db: AppDb
        private set
    lateinit var heaters: HeaterStore
        private set
    lateinit var settings: Settings
        private set
    lateinit var controller: HeaterController
        private set
    lateinit var hub: HubRuntime
        private set

    /** Local mode data source: this phone's BLE stack and database. */
    lateinit var local: LocalHeaterSource
        private set

    /** Remote mode data source: another phone's hub JSON API. */
    lateinit var remote: RemoteRepository
        private set

    /** The source the screens should read: remote hub when that mode is on, otherwise local BLE. */
    val source: HeaterSource
        get() = if (settings.remoteEnabled) remote else local

    override fun onCreate() {
        super.onCreate()
        db = AppDb.build(this)
        heaters = HeaterStore(this)
        settings = Settings(this)
        controller = HeaterController(this, db, heaters, settings)
        HubLog.install(db) { settings.hubId }
        hub = HubRuntime(this)
        local = LocalHeaterSource(this)
        remote = RemoteRepository(this, settings)
    }

    /**
     * Poll whichever mode is active now and silence the other one (the app is visible). Coming back to
     * the foreground also refreshes the remote hub immediately instead of waiting out the interval.
     */
    fun startSource() {
        val active = source
        if (active !== local) local.stop()
        if (active !== remote) remote.stop()
        active.start()
        if (active === remote) remote.kick()
    }

    /** The app went to the background: no polling from either source. */
    fun stopSource() {
        local.stop()
        remote.stop()
    }
}

val android.content.Context.app: DimplexApp get() = applicationContext as DimplexApp
