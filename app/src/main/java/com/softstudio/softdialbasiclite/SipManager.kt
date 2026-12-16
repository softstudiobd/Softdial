package com.softstudio.softdialbasiclite

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/** Registration state of one server, as shown in the UI. */
enum class RegState { NOT_SET, OFF, REGISTERING, REGISTERED, FAILED }

/** Phase of the single active call. Ringing means a real SIP 180 arrived. */
enum class CallPhase { DIALING, RINGING, INCOMING, CONNECTED, HELD }

data class ActiveCall(
    val token: Long,
    val server: Int,
    val number: String,
    val outgoing: Boolean,
    var phase: CallPhase,
    val startedAtMs: Long,
    var connectedAtMs: Long = 0L,
)

/** Events an engine reports to [SipManager]. */
interface EngineEvents {
    fun onRegistration(server: Int, state: RegState)

    /**
     * An incoming call arrived. Returns a call token when the call is
     * accepted as the active call, or 0 when busy (engine must reject).
     */
    fun onIncoming(server: Int, number: String): Long

    /** [ringing] true only for a real 180; 183 early media is dialing. */
    fun onRinging(server: Int, token: Long, ringing: Boolean)
    fun onConnected(server: Int, token: Long)
    fun onHeld(server: Int, token: Long, held: Boolean)
    fun onEnded(server: Int, token: Long)
}

/** The small surface both basic engines implement. */
interface SipEngine {
    val server: Int
    fun start(context: Context, accountSettings: AccountSettings, events: EngineEvents)
    fun stop()

    /** Starts an outgoing call; failure is reported via onEnded. */
    fun call(number: String, token: Long): Boolean
    fun answer()
    fun decline()
    fun hangup()
    fun setHold(hold: Boolean)
    fun setMuted(muted: Boolean)
    fun setSpeaker(on: Boolean)
    fun sendDtmf(digit: Char)
}

/**
 * Owns the two engines, the single active call, registration state,
 * ringtone, notifications and the background-service decision.
 *
 * Background rule: with "Background incoming" OFF the engines run only
 * while the app is in the foreground or a call is live; after that they
 * unregister and shut down completely. With it ON a foreground service
 * keeps registration alive, including after reboot.
 */
object SipManager : EngineEvents {

    private const val TAG = "SipManager"
    const val CHANNEL_STATUS = "status"
    const val CHANNEL_INCOMING = "incoming"
    const val NOTIFICATION_SERVICE = 1
    const val NOTIFICATION_INCOMING = 2

    private lateinit var appContext: Context
    private val engines: Map<Int, SipEngine> =
        mapOf(1 to Server1Engine(), 2 to Server2Engine())
    private val tokenCounter = AtomicLong(0)

    @Volatile var regState1: RegState = RegState.OFF
        private set
    @Volatile var regState2: RegState = RegState.OFF
        private set

    @Volatile var activeCall: ActiveCall? = null
        private set
    @Volatile var muted: Boolean = false
        private set
    @Volatile var speakerOn: Boolean = false
        private set

    private var enginesRunning = false
    private var foregroundCount = 0
    private var ringtone: Ringtone? = null
    private var vibrator: Vibrator? = null

    private val uiListeners = CopyOnWriteArrayList<() -> Unit>()

    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        createChannels()
        refreshRegStatesFromSettings()
    }

    fun addUiListener(listener: () -> Unit) {
        uiListeners.addIfAbsent(listener)
    }

    fun removeUiListener(listener: () -> Unit) {
        uiListeners.remove(listener)
    }

    private fun notifyUi() {
        for (listener in uiListeners) {
            try {
                listener()
            } catch (_: Throwable) {
            }
        }
    }

    fun regState(server: Int): RegState = if (server == 2) regState2 else regState1

    private fun refreshRegStatesFromSettings() {
        for (server in 1..2) {
            val filled = SettingsStore.account(appContext, server).isFilled
            val current = regState(server)
            if (!filled) setRegState(server, RegState.NOT_SET)
            else if (current == RegState.NOT_SET) setRegState(server, RegState.OFF)
        }
    }

    private fun setRegState(server: Int, state: RegState) {
        if (server == 2) regState2 = state else regState1 = state
    }

    // ---- lifecycle ----------------------------------------------------

    /** Starts both engines (accounts that are filled in). Idempotent. */
    @Synchronized
    fun ensureRunning() {
        refreshRegStatesFromSettings()
        if (enginesRunning) return
        enginesRunning = true
        for (server in 1..2) {
            val account = SettingsStore.account(appContext, server)
            if (account.isFilled) {
                setRegState(server, RegState.REGISTERING)
                try {
                    engines.getValue(server).start(appContext, account, this)
                } catch (t: Throwable) {
                    Log.w(TAG, "Server $server start failed", t)
                    setRegState(server, RegState.FAILED)
                }
            }
        }
        notifyUi()
    }

    /** Stops both engines: unregister and shut down. */
    @Synchronized
    fun stopEngines() {
        if (!enginesRunning) return
        enginesRunning = false
        for (server in 1..2) {
            try {
                engines.getValue(server).stop()
            } catch (t: Throwable) {
                Log.w(TAG, "Server $server stop failed", t)
            }
            if (SettingsStore.account(appContext, server).isFilled) {
                setRegState(server, RegState.OFF)
            }
        }
        notifyUi()
    }

    /** Settings were saved: restart the engines with the new accounts. */
    @Synchronized
    fun applySettings() {
        val wasRunning = enginesRunning
        if (wasRunning) stopEngines()
        refreshRegStatesFromSettings()
        if (wasRunning || foregroundCount > 0 || SettingsStore.backgroundOn(appContext)) {
            ensureRunning()
        }
        updateServiceState()
        notifyUi()
    }

    fun foregroundStarted() {
        synchronized(this) { foregroundCount++ }
        ensureRunning()
    }

    fun foregroundStopped() {
        synchronized(this) { if (foregroundCount > 0) foregroundCount-- }
        maybeStopEverything()
    }

    /**
     * Background OFF + no foreground + no live call = totally off:
     * engines shut down and the service stops.
     */
    fun maybeStopEverything() {
        val shouldStop = synchronized(this) {
            !SettingsStore.backgroundOn(appContext) &&
                foregroundCount == 0 && activeCall == null
        }
        if (shouldStop) {
            stopEngines()
            stopService()
        }
    }

    fun setBackgroundOn(on: Boolean) {
        SettingsStore.setBackgroundOn(appContext, on)
        if (on) {
            ensureRunning()
            startService()
        } else {
            // A live call keeps the service until it ends (see onEnded).
            maybeStopEverything()
            if (activeCall == null) stopService()
        }
        notifyUi()
    }

    /** Keeps the foreground service in the state the rules require. */
    fun updateServiceState() {
        if (SettingsStore.backgroundOn(appContext) || activeCall != null) {
            startService()
        } else {
            stopService()
        }
    }

    private fun startService() {
        try {
            appContext.startForegroundService(
                Intent(appContext, BackgroundService::class.java)
            )
        } catch (t: Throwable) {
            Log.w(TAG, "service start failed", t)
        }
    }

    private fun stopService() {
        try {
            appContext.stopService(Intent(appContext, BackgroundService::class.java))
        } catch (_: Throwable) {
        }
    }

    // ---- outgoing call --------------------------------------------------

    /** Returns an error message, or null when the call was started. */
    fun startCall(rawNumber: String): String? {
        val number = rawNumber.trim().filter { it.isDigit() || it == '+' || it == '*' || it == '#' }
        if (number.isEmpty()) return "Enter a number first"
        if (activeCall != null) return "A call is already in progress"
        val server = SettingsStore.outgoingServer(appContext)
        if (!SettingsStore.account(appContext, server).isFilled) {
            return "Server $server account is not set (Settings)"
        }
        ensureRunning()
        val token = tokenCounter.incrementAndGet()
        val call = ActiveCall(
            token = token, server = server, number = number,
            outgoing = true, phase = CallPhase.DIALING,
            startedAtMs = System.currentTimeMillis(),
        )
        activeCall = call
        muted = false
        speakerOn = false
        updateServiceState()
        openCallScreen()
        notifyUi()
        val started = try {
            engines.getValue(server).call(number, token)
        } catch (t: Throwable) {
            Log.w(TAG, "call start failed", t)
            false
        }
        if (!started) {
            finishCall(token)
            return "Could not start the call"
        }
        return null
    }

    // ---- in-call controls ----------------------------------------------

    fun answer() {
        val call = activeCall ?: return
        if (call.phase != CallPhase.INCOMING) return
        stopRinging()
        cancelIncomingNotification()
        call.phase = CallPhase.CONNECTED
        call.connectedAtMs = System.currentTimeMillis()
        notifyUi()
        engines.getValue(call.server).answer()
    }

    fun decline() {
        val call = activeCall ?: return
        // Local end first: sound and screen stop at the tap moment.
        val server = call.server
        finishCall(call.token)
        engines.getValue(server).decline()
    }

    fun hangup() {
        val call = activeCall ?: return
        val server = call.server
        finishCall(call.token)
        engines.getValue(server).hangup()
    }

    fun toggleHold() {
        val call = activeCall ?: return
        val hold = call.phase != CallPhase.HELD
        call.phase = if (hold) CallPhase.HELD else CallPhase.CONNECTED
        notifyUi()
        engines.getValue(call.server).setHold(hold)
    }

    fun toggleMute() {
        val call = activeCall ?: return
        muted = !muted
        notifyUi()
        engines.getValue(call.server).setMuted(muted)
    }

    fun toggleSpeaker() {
        val call = activeCall ?: return
        speakerOn = !speakerOn
        notifyUi()
        engines.getValue(call.server).setSpeaker(speakerOn)
    }

    fun sendDtmf(digit: Char) {
        val call = activeCall ?: return
        engines.getValue(call.server).sendDtmf(digit)
    }

    // ---- engine events ---------------------------------------------------

    override fun onRegistration(server: Int, state: RegState) {
        setRegState(server, state)
        notifyUi()
        updateServiceNotification()
    }

    @Synchronized
    override fun onIncoming(server: Int, number: String): Long {
        if (activeCall != null) return 0L // busy: engine rejects
        val token = tokenCounter.incrementAndGet()
        activeCall = ActiveCall(
            token = token, server = server, number = number,
            outgoing = false, phase = CallPhase.INCOMING,
            startedAtMs = System.currentTimeMillis(),
        )
        muted = false
        speakerOn = false
        updateServiceState()
        startRinging()
        showIncomingNotification(number, server)
        openCallScreen()
        notifyUi()
        return token
    }

    override fun onRinging(server: Int, token: Long, ringing: Boolean) {
        val call = activeCall ?: return
        if (call.token != token || !call.outgoing) return
        // Only a real 180 shows "Ringing"; 183 stays "Dialing".
        if (ringing && call.phase == CallPhase.DIALING) {
            call.phase = CallPhase.RINGING
            notifyUi()
        }
    }

    override fun onConnected(server: Int, token: Long) {
        val call = activeCall ?: return
        if (call.token != token) return
        if (call.connectedAtMs == 0L) call.connectedAtMs = System.currentTimeMillis()
        if (call.phase != CallPhase.HELD) call.phase = CallPhase.CONNECTED
        stopRinging()
        cancelIncomingNotification()
        notifyUi()
        updateServiceNotification()
    }

    override fun onHeld(server: Int, token: Long, held: Boolean) {
        val call = activeCall ?: return
        if (call.token != token) return
        call.phase = if (held) CallPhase.HELD else CallPhase.CONNECTED
        notifyUi()
    }

    override fun onEnded(server: Int, token: Long) {
        finishCall(token)
    }

    /**
     * Ends the active call locally, exactly once: history row, ringtone
     * off, notification cancelled, UI notified. Late engine events for
     * the same token find no active call and are ignored, so an ended
     * call can never come back.
     */
    @Synchronized
    private fun finishCall(token: Long) {
        val call = activeCall ?: return
        if (call.token != token) return
        activeCall = null
        stopRinging()
        cancelIncomingNotification()
        val durationSec = if (call.connectedAtMs > 0L) {
            (System.currentTimeMillis() - call.connectedAtMs) / 1000
        } else {
            0L
        }
        val type = when {
            call.outgoing -> "OUT"
            call.connectedAtMs > 0L -> "IN"
            else -> "MISSED"
        }
        RecentsStore.add(
            appContext,
            RecentEntry(call.startedAtMs, call.number, durationSec, type, call.server)
        )
        muted = false
        speakerOn = false
        notifyUi()
        updateServiceNotification()
        if (!SettingsStore.backgroundOn(appContext)) {
            stopService()
            maybeStopEverything()
        }
    }

    // ---- ringtone / vibration -------------------------------------------

    private fun startRinging() {
        stopRinging()
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ringtone = RingtoneManager.getRingtone(appContext, uri)?.also {
                if (Build.VERSION.SDK_INT >= 28) it.isLooping = true
                it.play()
            }
        } catch (_: Throwable) {
        }
        try {
            val v = appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            vibrator = v
            val pattern = longArrayOf(0, 700, 500)
            if (Build.VERSION.SDK_INT >= 26) {
                v?.vibrate(VibrationEffect.createWaveform(pattern, 0))
            } else {
                @Suppress("DEPRECATION") v?.vibrate(pattern, 0)
            }
        } catch (_: Throwable) {
        }
    }

    private fun stopRinging() {
        try {
            ringtone?.stop()
        } catch (_: Throwable) {
        }
        ringtone = null
        try {
            vibrator?.cancel()
        } catch (_: Throwable) {
        }
        vibrator = null
    }

    // ---- notifications ----------------------------------------------------

    private fun createChannels() {
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_STATUS, "Call status", NotificationManager.IMPORTANCE_LOW)
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_INCOMING, "Incoming calls", NotificationManager.IMPORTANCE_HIGH)
                .apply { lockscreenVisibility = Notification.VISIBILITY_PUBLIC }
        )
    }

    private fun callScreenIntent(): Intent =
        Intent(appContext, CallActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    private fun openCallScreen() {
        try {
            appContext.startActivity(callScreenIntent())
        } catch (_: Throwable) {
            // Background start may be blocked; the full-screen
            // notification is the reliable path for incoming calls.
        }
    }

    private fun showIncomingNotification(number: String, server: Int) {
        val pending = PendingIntent.getActivity(
            appContext, 10, callScreenIntent(),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(appContext, CHANNEL_INCOMING)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Incoming call")
            .setContentText("$number · Server $server")
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setContentIntent(pending)
            .setFullScreenIntent(pending, true)
            .build()
        try {
            appContext.getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_INCOMING, notification)
        } catch (_: Throwable) {
        }
    }

    private fun cancelIncomingNotification() {
        try {
            appContext.getSystemService(NotificationManager::class.java)
                ?.cancel(NOTIFICATION_INCOMING)
        } catch (_: Throwable) {
        }
    }

    /** Notification shown by the foreground service. */
    fun serviceNotification(): Notification {
        val call = activeCall
        val text = when {
            call != null && call.phase == CallPhase.INCOMING ->
                "Incoming call · ${call.number}"
            call != null -> "Call in progress · ${call.number}"
            else -> "Server 1: ${regText(regState1)} · Server 2: ${regText(regState2)}"
        }
        val target = if (call != null) callScreenIntent()
        else Intent(appContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pending = PendingIntent.getActivity(
            appContext, 11, target,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(appContext, CHANNEL_STATUS)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Soft Dial")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(pending)
            .build()
    }

    private fun updateServiceNotification() {
        if (!SettingsStore.backgroundOn(appContext) && activeCall == null) return
        try {
            appContext.getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_SERVICE, serviceNotification())
        } catch (_: Throwable) {
        }
    }

    fun regText(state: RegState): String = when (state) {
        RegState.REGISTERED -> "Connected"
        RegState.REGISTERING -> "Connecting…"
        RegState.FAILED -> "Failed"
        RegState.NOT_SET -> "Not set"
        RegState.OFF -> "Off"
    }
}
