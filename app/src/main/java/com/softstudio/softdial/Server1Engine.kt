package com.softstudio.softdial

import android.content.Context
import android.util.Log
import com.softstudio.serverone.Account
import com.softstudio.serverone.AccountConfig
import com.softstudio.serverone.Call
import com.softstudio.serverone.CallState
import com.softstudio.serverone.MediaEncryption
import com.softstudio.serverone.RegistrationState
import com.softstudio.serverone.SdkOne
import com.softstudio.serverone.SdkOneConfig
import com.softstudio.serverone.SdkOneEvent
import com.softstudio.serverone.SdkOneSubscription
import com.softstudio.serverone.Transport
import com.softstudio.serverone.android.SdkOneAndroid
import java.util.concurrent.Executors

/**
 * Server 1: the BareSIP-based Server 1 engine. It handles its own microphone,
 * speaker and audio routing; the app only drives account and call.
 * Codec order is fixed: Opus, G.722, G.711 (PCMA then PCMU).
 */
class Server1Engine : SipEngine {

    override val server: Int = 1

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "server1-engine").apply { isDaemon = true }
    }

    @Volatile private var events: EngineEvents? = null
    @Volatile private var account: Account? = null
    @Volatile private var listenerHandle: SdkOneSubscription? = null
    @Volatile private var currentCall: Call? = null
    @Volatile private var currentToken: Long = 0L
    @Volatile private var host: String = ""

    override fun start(context: Context, accountSettings: AccountSettings, events: EngineEvents) {
        this.events = events
        host = accountSettings.host
        worker.execute {
            try {
                SdkOneAndroid.start(
                    context.applicationContext,
                    SdkOneConfig().copy(regExpires = 300, localPort = 0)
                )
                listenerHandle = SdkOne.addListener(worker) { event -> onEvent(event) }
                var config = AccountConfig(
                    uri = "${accountSettings.username}@${accountSettings.host}",
                    password = accountSettings.password,
                    transport = when (accountSettings.transport) {
                        "TCP" -> Transport.TCP
                        "TLS" -> Transport.TLS
                        else -> Transport.UDP
                    },
                    mediaEncryption = MediaEncryption.NONE,
                    iceEnabled = false,
                    audioCodecs = listOf("opus", "g722", "pcma", "pcmu"),
                )
                if (accountSettings.port > 0) {
                    config = config.copy(
                        serverHost = accountSettings.host,
                        serverPort = accountSettings.port,
                    )
                }
                val created = SdkOne.createAccount(config)
                account = created
                created.register()
            } catch (t: Throwable) {
                Log.w(TAG, "start failed", t)
                events.onRegistration(server, RegState.FAILED)
            }
        }
    }

    override fun stop() {
        val sub = listenerHandle
        listenerHandle = null
        val acc = account
        account = null
        currentCall = null
        currentToken = 0L
        worker.execute {
            try { sub?.cancel() } catch (_: Throwable) { }
            try { acc?.destroy() } catch (_: Throwable) { }
            try { SdkOneAndroid.shutdown() } catch (_: Throwable) { }
        }
    }

    override fun call(number: String, token: Long): Boolean {
        val acc = account ?: return false
        currentToken = token
        worker.execute {
            try {
                SdkOne.setCodecLock("opus/48000/2,G722/16000/1,PCMA/8000/1,PCMU/8000/1")
                currentCall = acc.call("sip:$number@$host")
            } catch (t: Throwable) {
                Log.w(TAG, "call failed", t)
                events?.onEnded(server, token)
            }
        }
        return true
    }

    override fun answer() = onCurrentCall { it.answer() }
    override fun decline() = onCurrentCall { it.reject(603, "Decline") }
    override fun hangup() = onCurrentCall { it.hangup() }
    override fun setHold(hold: Boolean) = onCurrentCall { if (hold) it.hold() else it.resume() }
    override fun setMuted(muted: Boolean) = onCurrentCall { it.setMuted(muted) }
    override fun sendDtmf(digit: Char) = onCurrentCall { it.sendDtmf(digit) }

    override fun setSpeaker(on: Boolean) {
        worker.execute {
            try {
                SdkOneAndroid.audioRoutes.setSpeakerphone(on)
            } catch (_: Throwable) {
            }
        }
    }

    private fun onCurrentCall(action: (Call) -> Unit) {
        val call = currentCall ?: return
        worker.execute {
            try {
                action(call)
            } catch (t: Throwable) {
                Log.w(TAG, "call action failed", t)
            }
        }
    }

    private fun onEvent(event: SdkOneEvent) {
        val listener = events ?: return
        when (event) {
            is SdkOneEvent.Registration -> {
                listener.onRegistration(
                    server,
                    when (event.state) {
                        RegistrationState.REGISTERED -> RegState.REGISTERED
                        RegistrationState.REGISTERING,
                        RegistrationState.RECONNECTING -> RegState.REGISTERING
                        RegistrationState.FAILED -> RegState.FAILED
                        else -> RegState.OFF
                    }
                )
            }
            is SdkOneEvent.IncomingCall -> {
                val number = numberFromUri(event.fromUri)
                val token = listener.onIncoming(server, number)
                if (token == 0L) {
                    // Busy with another call.
                    try {
                        event.call.reject(486, "Busy Here")
                    } catch (_: Throwable) {
                    }
                } else {
                    currentCall = event.call
                    currentToken = token
                }
            }
            is SdkOneEvent.CallStateChanged -> {
                if (event.call !== currentCall) return
                val token = currentToken
                when (event.state) {
                    CallState.CALLING, CallState.RINGING -> {
                        // 180 is real ringing; 183 early media is dialing.
                        val sipStatus = try {
                            event.call.info().sipStatus
                        } catch (_: Throwable) {
                            0
                        }
                        listener.onRinging(server, token, sipStatus == 180)
                    }
                    CallState.ESTABLISHED -> listener.onConnected(server, token)
                    CallState.HELD -> listener.onHeld(server, token, true)
                    CallState.ENDED, CallState.CANCELLED, CallState.FAILED -> {
                        currentCall = null
                        listener.onEnded(server, token)
                    }
                }
            }
            else -> Unit // every other engine event is not used by this app
        }
    }

    companion object {
        private const val TAG = "Server1Engine"
    }
}

/** "sip:+8801...@host;tag=x" -> "+8801..." */
fun numberFromUri(uri: String): String {
    var value = uri.trim().trim('<', '>')
    value = value.removePrefix("sips:").removePrefix("sip:")
    value = value.substringBefore('@').substringBefore(';').trim()
    return value.ifEmpty { uri }
}
