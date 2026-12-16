package com.softstudio.softdialbasiclite

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.util.Log
import com.softstudio.servertwo.Kd9x
import com.softstudio.servertwo.Vb3m
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Server 2: the basic Jain SIP engine. Signalling and codecs live in
 * the engine (fixed offer order Opus, G.722, G.711); the app supplies
 * microphone/speaker PCM and owns audio mode, focus and routing.
 *
 * Engine callbacks never call back into the engine synchronously:
 * work is posted to a single worker thread. The one exception is
 * installing the PCM source/sink for an incoming call, which the
 * engine expects inside the incoming-call callback.
 */
class Server2Engine : SipEngine {

    override val server: Int = 2

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "server2-engine").apply { isDaemon = true }
    }
    private var poller: ScheduledExecutorService? = null

    @Volatile private var appContext: Context? = null
    @Volatile private var events: EngineEvents? = null
    @Volatile private var settings: AccountSettings? = null
    @Volatile private var stackHandle: Long = 0L
    @Volatile private var registrationId: Long = 0L
    @Volatile private var currentCallId: Long = 0L
    @Volatile private var currentToken: Long = 0L
    @Volatile private var endedToken: Long = 0L
    @Volatile private var lastRegisterAttemptMs: Long = 0L
    @Volatile private var lastRegState: RegState? = null

    private var microphone: MicrophoneSource? = null
    private var speaker: SpeakerSink? = null
    private var audioFocusRequest: AudioFocusRequest? = null

    private val listener = object : Vb3m {
        override fun onIncomingCall(callId: Long, fromUri: String, remoteSdp: String) {
            val listener = events ?: return
            val token = listener.onIncoming(server, numberFromUri(fromUri))
            if (token == 0L) {
                // Busy with another call.
                worker.execute {
                    try {
                        Kd9x.callHangup(stackHandle, callId)
                    } catch (_: Throwable) {
                    }
                }
                return
            }
            currentCallId = callId
            currentToken = token
            // PCM must be installed inside this callback; the
            // microphone stays closed until the call is answered.
            installPcm(callId, capture = false)
            worker.execute {
                try {
                    Kd9x.callRinging(stackHandle, callId) // send 180 ourselves
                } catch (_: Throwable) {
                }
            }
        }

        override fun onCallRinging(callId: Long, statusCode: Int, earlyMedia: Boolean) {
            if (callId != currentCallId) return
            // 180 is real ringing; 183 early media is dialing.
            events?.onRinging(server, currentToken, statusCode == 180)
        }

        override fun onCallConnected(callId: Long) {
            if (callId != currentCallId) return
            val token = currentToken
            worker.execute {
                installPcm(callId, capture = true)
                setCallAudioActive(true)
                events?.onConnected(server, token)
            }
        }

        override fun onCallClosed(callId: Long, reason: String) = callGone(callId)
        override fun onCallFailed(callId: Long, statusCode: Int, reason: String) = callGone(callId)
        override fun onPeerGone(callId: Long, reason: String) = callGone(callId)

        override fun onCallHeld(callId: Long, held: Boolean) {
            if (callId != currentCallId) return
            events?.onHeld(server, currentToken, held)
        }

        override fun onRegistered(handle: Long, regId: Long, ok: Boolean, statusCode: Int) {
            // Trigger only; the real state is read back on the worker.
            worker.execute { checkRegistration() }
        }

        override fun onMessage(handle: Long, fromUri: String, text: String) = Unit
        override fun onStats(callId: Long, stats: String) = Unit
        override fun onDtmf(callId: Long, digit: Char) = Unit

        private fun callGone(callId: Long) {
            if (callId != currentCallId) return
            val token = currentToken
            worker.execute { finishLocally(token) }
        }
    }

    override fun start(context: Context, accountSettings: AccountSettings, events: EngineEvents) {
        appContext = context.applicationContext
        this.events = events
        settings = accountSettings
        worker.execute {
            try {
                val ip = localIpv4()
                if (ip == null) {
                    Log.w(TAG, "no local IPv4 address")
                    events.onRegistration(server, RegState.FAILED)
                    return@execute
                }
                var handle = 0L
                var attempt = 0
                while (handle == 0L && attempt < 6) {
                    val port = 49152 + 2 * Random.nextInt(8192)
                    handle = try {
                        Kd9x.stackNewWith(ip, port, accountSettings.transport.lowercase())
                    } catch (t: Throwable) {
                        Log.w(TAG, "stack create threw", t)
                        0L
                    }
                    attempt++
                }
                if (handle == 0L) {
                    Log.w(TAG, "stack create failed: ${Kd9x.lastStackError()}")
                    events.onRegistration(server, RegState.FAILED)
                    return@execute
                }
                stackHandle = handle
                Kd9x.setListener(handle, listener)
                Kd9x.setJitterBufferEnabled(true)
                Kd9x.setVoiceQuality("BEST")
                registerNow()
                startPoller()
            } catch (t: Throwable) {
                Log.w(TAG, "start failed", t)
                events.onRegistration(server, RegState.FAILED)
            }
        }
    }

    override fun stop() {
        poller?.shutdownNow()
        poller = null
        worker.execute {
            val handle = stackHandle
            stackHandle = 0L
            val regId = registrationId
            registrationId = 0L
            currentCallId = 0L
            currentToken = 0L
            lastRegState = null
            closePcm()
            setCallAudioActive(false)
            if (handle != 0L) {
                try {
                    if (regId > 0L) Kd9x.unregister(handle, regId)
                } catch (_: Throwable) {
                }
                try {
                    Kd9x.stackDestroy(handle)
                } catch (_: Throwable) {
                }
            }
        }
    }

    override fun call(number: String, token: Long): Boolean {
        val account = settings ?: return false
        if (stackHandle == 0L) return false
        currentToken = token
        worker.execute {
            val handle = stackHandle
            if (handle == 0L) {
                events?.onEnded(server, token)
                return@execute
            }
            val callId = try {
                Kd9x.callInvite(
                    handle,
                    "sip:${account.username}@${account.host}",
                    "sip:$number@${account.hostWithPort}",
                )
            } catch (t: Throwable) {
                Log.w(TAG, "callInvite failed", t)
                0L
            }
            if (callId <= 0L) {
                events?.onEnded(server, token)
                return@execute
            }
            currentCallId = callId
            // PCM goes in immediately after the invite; the connected
            // callback reinstalls it, so early media is covered too.
            installPcm(callId, capture = true)
            setCallAudioActive(true)
        }
        return true
    }

    override fun answer() {
        val callId = currentCallId
        if (callId == 0L) return
        worker.execute {
            installPcm(callId, capture = true)
            setCallAudioActive(true)
            try {
                Kd9x.callAnswer(stackHandle, callId)
            } catch (_: Throwable) {
            }
        }
    }

    override fun decline() = hangupCurrent()
    override fun hangup() = hangupCurrent()

    private fun hangupCurrent() {
        val callId = currentCallId
        val token = currentToken
        // Local audio stops at the tap moment, before the engine reply.
        closePcm()
        setCallAudioActive(false)
        worker.execute {
            try {
                if (callId != 0L) Kd9x.callHangup(stackHandle, callId)
            } catch (_: Throwable) {
            }
            finishLocally(token)
        }
    }

    override fun setHold(hold: Boolean) {
        val callId = currentCallId
        if (callId == 0L) return
        worker.execute {
            try {
                Kd9x.setCallOnHold(stackHandle, callId, hold)
                Kd9x.callModify(stackHandle, callId)
            } catch (_: Throwable) {
            }
            if (!hold) speaker?.flush()
        }
    }

    override fun setMuted(muted: Boolean) {
        microphone?.muted = muted
        try {
            audioManager()?.isMicrophoneMute = muted
        } catch (_: Throwable) {
        }
    }

    override fun setSpeaker(on: Boolean) {
        val manager = audioManager() ?: return
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                val wanted = if (on) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                else AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                val device = manager.availableCommunicationDevices
                    .firstOrNull { it.type == wanted }
                if (device != null) manager.setCommunicationDevice(device)
                else if (!on) manager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                manager.isSpeakerphoneOn = on
            }
        } catch (_: Throwable) {
        }
        speaker?.flush()
    }

    override fun sendDtmf(digit: Char) {
        val callId = currentCallId
        if (callId == 0L) return
        worker.execute {
            try {
                Kd9x.sendDtmf(stackHandle, callId, digit)
            } catch (_: Throwable) {
            }
        }
    }

    // ---- registration ---------------------------------------------------

    private fun registerNow() {
        val handle = stackHandle
        val account = settings ?: return
        if (handle == 0L) return
        lastRegisterAttemptMs = System.currentTimeMillis()
        val old = registrationId
        if (old > 0L) {
            try {
                Kd9x.unregister(handle, old)
            } catch (_: Throwable) {
            }
            registrationId = 0L
        }
        val regId = try {
            Kd9x.register(
                handle,
                "sip:${account.username}@${account.host}",
                "sip:${account.hostWithPort}",
                account.username,
                account.password,
                300,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "register failed", t)
            0L
        }
        registrationId = regId
        reportRegState(if (regId > 0L) RegState.REGISTERING else RegState.FAILED)
    }

    private fun startPoller() {
        poller?.shutdownNow()
        val scheduled = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "server2-reg-poll").apply { isDaemon = true }
        }
        poller = scheduled
        scheduled.scheduleWithFixedDelay(
            { worker.execute { checkRegistration() } },
            2, 3, TimeUnit.SECONDS
        )
    }

    private fun checkRegistration() {
        val handle = stackHandle
        if (handle == 0L) return
        val regId = registrationId
        val registered = regId > 0L && try {
            Kd9x.isRegistered(handle, regId)
        } catch (_: Throwable) {
            false
        }
        if (registered) {
            reportRegState(RegState.REGISTERED)
            return
        }
        val stateText = if (regId > 0L) {
            try {
                Kd9x.getRegistrationState(handle, regId) ?: ""
            } catch (_: Throwable) {
                ""
            }
        } else {
            ""
        }
        val failed = regId <= 0L || stateText.uppercase().contains("FAIL")
        reportRegState(if (failed) RegState.FAILED else RegState.REGISTERING)
        // Plain retry: a fresh registration attempt every 20 seconds
        // while not registered (network return, server restart).
        if (System.currentTimeMillis() - lastRegisterAttemptMs > 20_000L) {
            registerNow()
        }
    }

    private fun reportRegState(state: RegState) {
        if (lastRegState == state) return
        lastRegState = state
        events?.onRegistration(server, state)
    }

    // ---- audio ------------------------------------------------------------

    private fun installPcm(callId: Long, capture: Boolean) {
        val context = appContext ?: return
        val handle = stackHandle
        if (handle == 0L || callId == 0L) return
        val mic = microphone ?: MicrophoneSource(context).also { microphone = it }
        val spk = speaker ?: SpeakerSink().also { speaker = it }
        mic.open()
        mic.captureEnabled = capture
        spk.open()
        try {
            Kd9x.setPcmSource(handle, callId, mic)
            Kd9x.setPcmSink(handle, callId, spk)
        } catch (t: Throwable) {
            Log.w(TAG, "PCM install failed", t)
        }
    }

    private fun closePcm() {
        try {
            microphone?.close()
        } catch (_: Throwable) {
        }
        try {
            speaker?.close()
        } catch (_: Throwable) {
        }
    }

    private fun audioManager(): AudioManager? = try {
        appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    } catch (_: Throwable) {
        null
    }

    /** Call audio mode + focus while a call is live; all released after. */
    private fun setCallAudioActive(active: Boolean) {
        val manager = audioManager() ?: return
        try {
            if (active) {
                manager.mode = AudioManager.MODE_IN_COMMUNICATION
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .build()
                audioFocusRequest = request
                manager.requestAudioFocus(request)
            } else {
                audioFocusRequest?.let { manager.abandonAudioFocusRequest(it) }
                audioFocusRequest = null
                manager.isMicrophoneMute = false
                if (Build.VERSION.SDK_INT >= 31) {
                    manager.clearCommunicationDevice()
                } else {
                    @Suppress("DEPRECATION")
                    manager.isSpeakerphoneOn = false
                }
                manager.mode = AudioManager.MODE_NORMAL
            }
        } catch (_: Throwable) {
        }
    }

    /** Ends local call state exactly once per token. */
    private fun finishLocally(token: Long) {
        if (token == 0L || endedToken == token) return
        endedToken = token
        if (currentToken == token) {
            currentCallId = 0L
            currentToken = 0L
        }
        closePcm()
        setCallAudioActive(false)
        events?.onEnded(server, token)
    }

    private fun localIpv4(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (address in iface.inetAddresses) {
                    if (address is Inet4Address && !address.isLoopbackAddress) {
                        return address.hostAddress
                    }
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private const val TAG = "Server2Engine"
    }
}
