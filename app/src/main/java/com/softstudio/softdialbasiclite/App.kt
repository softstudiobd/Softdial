package com.softstudio.softdialbasiclite

import android.app.Application
import android.content.Intent

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        SipManager.init(this)
        // If the process starts while background incoming is ON
        // (boot, system restart), bring registration back. When it
        // is OFF, opening the app is the only thing that starts it.
        if (SettingsStore.backgroundOn(this)) {
            try {
                startForegroundService(Intent(this, BackgroundService::class.java))
            } catch (_: Throwable) {
            }
        }
    }
}
