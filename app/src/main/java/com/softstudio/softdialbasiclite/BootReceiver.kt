package com.softstudio.softdialbasiclite

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * After reboot, registration resumes only when the user left
 * "Background incoming" ON. When it is OFF, nothing starts.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!SettingsStore.backgroundOn(context)) return
        try {
            context.startForegroundService(Intent(context, BackgroundService::class.java))
        } catch (_: Throwable) {
        }
    }
}
