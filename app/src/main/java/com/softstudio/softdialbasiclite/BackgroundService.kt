package com.softstudio.softdialbasiclite

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * Foreground service with one job: keep SIP registration alive while
 * "Background incoming" is ON, and keep a live call alive when it is
 * OFF. When neither applies it stops itself immediately.
 */
class BackgroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        SipManager.init(this)
        val notification = SipManager.serviceNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                SipManager.NOTIFICATION_SERVICE,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
            )
        } else {
            startForeground(SipManager.NOTIFICATION_SERVICE, notification)
        }
        try {
            val power = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = power.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "SoftDial:background"
            ).apply { setReferenceCounted(false); acquire() }
        } catch (_: Throwable) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        SipManager.init(this)
        val backgroundOn = SettingsStore.backgroundOn(this)
        if (!backgroundOn && SipManager.activeCall == null) {
            // Nothing to hold: background OFF means totally off.
            stopSelf()
            return START_NOT_STICKY
        }
        SipManager.ensureRunning()
        return START_STICKY
    }

    override fun onDestroy() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
