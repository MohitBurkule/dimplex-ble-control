package com.mohit.dimplex

import android.app.Application
import com.mohit.dimplex.ble.HeaterController
import com.mohit.dimplex.data.AppDb
import com.mohit.dimplex.data.EventLog
import com.mohit.dimplex.data.HeaterStore
import com.mohit.dimplex.data.Settings
import com.mohit.dimplex.hub.HubCluster

class DimplexApp : Application() {
    lateinit var db: AppDb
        private set
    lateinit var heaters: HeaterStore
        private set
    lateinit var settings: Settings
        private set
    lateinit var controller: HeaterController
        private set
    lateinit var cluster: HubCluster
        private set

    override fun onCreate() {
        super.onCreate()
        db = AppDb.build(this)
        settings = Settings(this)
        // Create the stable hub id before anything else can read it.
        settings.hubId
        EventLog.init(db) { settings.hubId }
        heaters = HeaterStore(this)
        controller = HeaterController(this, db, heaters, settings)
        cluster = HubCluster(this)
    }
}

val android.content.Context.app: DimplexApp get() = applicationContext as DimplexApp
