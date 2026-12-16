package com.softstudio.softdialbasiclite

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The call screen: incoming (answer/decline), dialing, ringing,
 * in-call (mute, speaker, hold, keypad, hangup). The timer starts
 * only when the call is answered. Hangup closes this screen at the
 * tap moment; late engine events cannot bring it back.
 */
class CallActivity : Activity() {

    private lateinit var numberView: TextView
    private lateinit var statusView: TextView
    private lateinit var serverView: TextView
    private lateinit var answerRow: LinearLayout
    private lateinit var controlsRow: LinearLayout
    private lateinit var keypad: LinearLayout
    private lateinit var muteButton: Button
    private lateinit var speakerButton: Button
    private lateinit var holdButton: Button

    private val handler = Handler(Looper.getMainLooper())
    private val timerTick = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 500)
        }
    }

    private val uiListener: () -> Unit = { runOnUiThread { refresh() } }

    private var sensorManager: SensorManager? = null
    private var proximityLock: PowerManager.WakeLock? = null
    private val proximityListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val near = event.values.firstOrNull()?.let { it < 5f } ?: false
            val call = SipManager.activeCall
            val shouldBlank = near && call != null &&
                call.phase == CallPhase.CONNECTED && !SipManager.speakerOn
            try {
                if (shouldBlank && proximityLock?.isHeld != true) proximityLock?.acquire()
                if (!shouldBlank && proximityLock?.isHeld == true) proximityLock?.release()
            } catch (_: Throwable) {
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SipManager.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(48), dp(24), dp(24))
            setBackgroundColor(Color.WHITE)
        }
        numberView = TextView(this).apply {
            textSize = 34f
            gravity = Gravity.CENTER
            setTextColor(Color.BLACK)
        }
        statusView = TextView(this).apply {
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(Color.DKGRAY)
        }
        serverView = TextView(this).apply {
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Color.GRAY)
        }
        page.addView(numberView)
        page.addView(statusView)
        page.addView(serverView)
        page.addView(View(this), LinearLayout.LayoutParams(-1, 0, 1f))

        keypad = buildKeypad()
        keypad.visibility = View.GONE
        page.addView(keypad)

        controlsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        muteButton = controlButton("Mute") { SipManager.toggleMute() }
        speakerButton = controlButton("Speaker") { SipManager.toggleSpeaker() }
        holdButton = controlButton("Hold") { SipManager.toggleHold() }
        val keypadButton = controlButton("Keypad") {
            keypad.visibility = if (keypad.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        controlsRow.addView(muteButton, LinearLayout.LayoutParams(0, dp(56), 1f))
        controlsRow.addView(speakerButton, LinearLayout.LayoutParams(0, dp(56), 1f))
        controlsRow.addView(holdButton, LinearLayout.LayoutParams(0, dp(56), 1f))
        controlsRow.addView(keypadButton, LinearLayout.LayoutParams(0, dp(56), 1f))
        page.addView(controlsRow)

        answerRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val answerButton = Button(this).apply {
            text = "Answer"
            textSize = 20f
            setBackgroundColor(Color.rgb(46, 125, 50))
            setTextColor(Color.WHITE)
            setOnClickListener { SipManager.answer() }
        }
        val declineButton = Button(this).apply {
            text = "Decline"
            textSize = 20f
            setBackgroundColor(Color.rgb(198, 40, 40))
            setTextColor(Color.WHITE)
            setOnClickListener {
                SipManager.decline()
                finish()
            }
        }
        answerRow.addView(declineButton, LinearLayout.LayoutParams(0, dp(64), 1f))
        answerRow.addView(answerButton, LinearLayout.LayoutParams(0, dp(64), 1f))
        page.addView(answerRow)

        page.addView(Button(this).apply {
            text = "Hang up"
            textSize = 20f
            setBackgroundColor(Color.rgb(198, 40, 40))
            setTextColor(Color.WHITE)
            setOnClickListener {
                SipManager.hangup()
                finish()
            }
        }, LinearLayout.LayoutParams(-1, dp(64)))

        setContentView(page)
    }

    private fun controlButton(text: String, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            setOnClickListener { onClick() }
        }

    private fun buildKeypad(): LinearLayout {
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val keys = listOf(
            listOf('1', '2', '3'),
            listOf('4', '5', '6'),
            listOf('7', '8', '9'),
            listOf('*', '0', '#'),
        )
        for (row in keys) {
            val rowLayout = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (key in row) {
                rowLayout.addView(Button(this).apply {
                    text = key.toString()
                    textSize = 22f
                    setOnClickListener { SipManager.sendDtmf(key) }
                }, LinearLayout.LayoutParams(0, dp(56), 1f))
            }
            layout.addView(rowLayout)
        }
        return layout
    }

    override fun onStart() {
        super.onStart()
        SipManager.addUiListener(uiListener)
        SipManager.foregroundStarted()
        handler.post(timerTick)
        startProximity()
        refresh()
    }

    override fun onStop() {
        handler.removeCallbacks(timerTick)
        stopProximity()
        SipManager.removeUiListener(uiListener)
        SipManager.foregroundStopped()
        super.onStop()
    }

    private fun refresh() {
        val call = SipManager.activeCall
        if (call == null) {
            finish()
            return
        }
        numberView.text = call.number
        serverView.text = "Server ${call.server}"
        statusView.text = when (call.phase) {
            CallPhase.DIALING -> "Dialing…"
            CallPhase.RINGING -> "Ringing…"
            CallPhase.INCOMING -> "Incoming call…"
            CallPhase.HELD -> "On hold · ${timerText(call)}"
            CallPhase.CONNECTED -> timerText(call)
        }
        val incoming = call.phase == CallPhase.INCOMING
        answerRow.visibility = if (incoming) View.VISIBLE else View.GONE
        controlsRow.visibility = if (incoming) View.GONE else View.VISIBLE
        muteButton.text = if (SipManager.muted) "Unmute" else "Mute"
        speakerButton.text = if (SipManager.speakerOn) "Earpiece" else "Speaker"
        holdButton.text = if (call.phase == CallPhase.HELD) "Resume" else "Hold"
    }

    private fun timerText(call: ActiveCall): String {
        if (call.connectedAtMs == 0L) return "00:00"
        val seconds = (System.currentTimeMillis() - call.connectedAtMs) / 1000
        return "%02d:%02d".format(seconds / 60, seconds % 60)
    }

    private fun startProximity() {
        try {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (power.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
                proximityLock = power.newWakeLock(
                    PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "SoftDial:proximity"
                ).apply { setReferenceCounted(false) }
            }
            sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
            val sensor = sensorManager?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
            if (sensor != null) {
                sensorManager?.registerListener(
                    proximityListener, sensor, SensorManager.SENSOR_DELAY_NORMAL
                )
            }
        } catch (_: Throwable) {
        }
    }

    private fun stopProximity() {
        try {
            sensorManager?.unregisterListener(proximityListener)
        } catch (_: Throwable) {
        }
        try {
            if (proximityLock?.isHeld == true) proximityLock?.release()
        } catch (_: Throwable) {
        }
        proximityLock = null
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
