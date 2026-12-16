package com.softstudio.softdialbasiclite

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import com.softstudio.servertwo.Wx9y
import com.softstudio.servertwo.Za2b
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * Device audio for Server 2, whose engine exchanges raw PCM with the app:
 * the microphone is a [Wx9y.PcmSource], the earpiece/speaker a [Za2b.PcmSink].
 * (Server 1 handles its own audio inside its engine.)
 */

/**
 * Microphone source. readPcm() blocks until the frame is full — that
 * blocking is the capture pacing. While capture is disabled (incoming
 * call still ringing) or muted, it returns paced silence and never
 * opens the microphone.
 */
class MicrophoneSource(context: Context) : Wx9y.PcmSource {

    private val appContext = context.applicationContext
    private val audioManager: AudioManager? by lazy {
        try {
            appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        } catch (_: Throwable) {
            null
        }
    }

    private val lock = Any()
    private var recorder: AudioRecord? = null
    private var recorderRate: Int = 0

    @Volatile private var closed: Boolean = false

    /** False while an incoming call is only ringing. */
    @Volatile var captureEnabled: Boolean = false

    /** App-level mute: paced silence, microphone stays closed. */
    @Volatile var muted: Boolean = false

    override fun readPcm(samples: Int): ShortArray {
        val frame = ShortArray(samples.coerceAtLeast(1))
        if (closed || !captureEnabled || muted) {
            pace()
            return frame
        }
        val systemMuted = try {
            audioManager?.isMicrophoneMute == true
        } catch (_: Throwable) {
            false
        }
        if (systemMuted) {
            pace()
            return frame
        }
        val rate = samples * 50 // 20 ms frames
        // Grab the recorder under the lock; read without holding it,
        // so close() can always stop capture promptly.
        val rec = synchronized(lock) {
            if (closed) null else ensureRecorderLocked(rate)
        } ?: run {
            pace()
            return frame
        }
        var offset = 0
        while (offset < frame.size) {
            val n = try {
                rec.read(frame, offset, frame.size - offset)
            } catch (_: Throwable) {
                -1
            }
            if (n <= 0) {
                if (offset == 0 && !closed) {
                    // A dead recorder must not silence the whole call:
                    // drop it, the next frame reopens.
                    Log.w(TAG, "microphone read error $n, reopening")
                    synchronized(lock) {
                        if (recorder === rec) releaseRecorderLocked()
                    }
                }
                break
            }
            offset += n
        }
        return frame
    }

    @SuppressLint("MissingPermission") // RECORD_AUDIO is requested before any call
    private fun ensureRecorderLocked(rate: Int): AudioRecord? {
        val current = recorder
        if (current != null && recorderRate == rate) return current
        releaseRecorderLocked()
        return try {
            val minBuffer = AudioRecord.getMinBufferSize(
                rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val frameBytes = rate / 50 * 2
            val buffer = maxOf(if (minBuffer > 0) minBuffer else frameBytes * 4, frameBytes * 4)
            val rec = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, buffer
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                try { rec.release() } catch (_: Throwable) { }
                null
            } else {
                rec.startRecording()
                recorder = rec
                recorderRate = rate
                rec
            }
        } catch (t: Throwable) {
            Log.w(TAG, "microphone open failed", t)
            null
        }
    }

    private fun releaseRecorderLocked() {
        val rec = recorder ?: return
        recorder = null
        recorderRate = 0
        try { rec.stop() } catch (_: Throwable) { }
        try { rec.release() } catch (_: Throwable) { }
    }

    fun open() {
        closed = false
    }

    fun close() {
        closed = true
        captureEnabled = false
        synchronized(lock) { releaseRecorderLocked() }
    }

    private fun pace() {
        try {
            Thread.sleep(20L)
        } catch (_: InterruptedException) {
        }
    }

    companion object {
        private const val TAG = "MicrophoneSource"
    }
}

/**
 * Speaker sink. onPcm() never blocks the engine's playout thread:
 * frames go into a small bounded queue (drop-oldest) drained by a
 * dedicated urgent-audio writer thread that owns the AudioTrack.
 */
class SpeakerSink : Za2b.PcmSink {

    private class Frame(val pcm: ShortArray, val rate: Int)

    private val queue = ArrayBlockingQueue<Frame>(7)
    private val droppedFrames = AtomicLong(0)

    @Volatile private var closed: Boolean = false
    @Volatile private var flushWanted: Boolean = false
    @Volatile private var writer: Thread? = null
    @Volatile private var track: AudioTrack? = null

    fun open() {
        closed = false
        ensureWriter()
    }

    /** Drop buffered stale audio (route change, hold/resume). */
    fun flush() {
        queue.clear()
        flushWanted = true
    }

    override fun onPcm(pcm: ShortArray, sampleRate: Int) {
        if (pcm.isEmpty() || sampleRate <= 0 || closed) return
        ensureWriter()
        val frame = Frame(pcm.copyOf(), sampleRate)
        if (!queue.offer(frame)) {
            queue.poll() // live edge wins over stale audio
            droppedFrames.incrementAndGet()
            queue.offer(frame)
        }
    }

    override fun underruns(): Long {
        val hardware = try {
            track?.underrunCount?.toLong() ?: 0L
        } catch (_: Throwable) {
            0L
        }
        return hardware + droppedFrames.get()
    }

    private fun ensureWriter() {
        if (writer != null) return
        synchronized(this) {
            if (writer != null) return
            val thread = Thread({ writerRun() }, "speaker-sink")
            thread.isDaemon = true
            writer = thread
            thread.start()
        }
    }

    private fun writerRun() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }
        var current: AudioTrack? = null
        var currentRate = 0
        while (true) {
            val frame = try {
                queue.take()
            } catch (_: InterruptedException) {
                break
            }
            if (closed) continue // skip stale audio after close
            if (current == null || currentRate != frame.rate) {
                releaseTrack(current)
                current = openTrack(frame.rate)
                currentRate = frame.rate
                track = current
            }
            val t = current ?: continue
            if (flushWanted) {
                flushWanted = false
                try {
                    t.pause(); t.flush(); t.play()
                } catch (_: Throwable) {
                }
            }
            if (t.playState != AudioTrack.PLAYSTATE_PLAYING) {
                try { t.play() } catch (_: Throwable) { }
            }
            var written = 0
            var n = 0
            while (written < frame.pcm.size) {
                n = try {
                    t.write(frame.pcm, written, frame.pcm.size - written, AudioTrack.WRITE_BLOCKING)
                } catch (_: Throwable) {
                    -1
                }
                if (n <= 0) break
                written += n
            }
            if (n < 0) {
                Log.w(TAG, "speaker write error $n, reopening")
                releaseTrack(current)
                current = null
                currentRate = 0
                track = null
            }
        }
        releaseTrack(current)
        track = null
    }

    private fun openTrack(rate: Int): AudioTrack? {
        return try {
            val minBuffer = AudioTrack.getMinBufferSize(
                rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val want = rate * 2 * 40 / 1000 // about 40 ms; the jitter buffer already delays
            val buffer = maxOf(if (minBuffer > 0) minBuffer else want, want)
            val t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(buffer)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (t.state != AudioTrack.STATE_INITIALIZED) {
                try { t.release() } catch (_: Throwable) { }
                null
            } else {
                t.play()
                t
            }
        } catch (t: Throwable) {
            Log.w(TAG, "speaker open failed", t)
            null
        }
    }

    private fun releaseTrack(t: AudioTrack?) {
        if (t == null) return
        try {
            if (t.playState == AudioTrack.PLAYSTATE_PLAYING) {
                t.pause(); t.flush()
            }
        } catch (_: Throwable) {
        }
        try { t.stop() } catch (_: Throwable) { }
        try { t.release() } catch (_: Throwable) { }
    }

    /** Ends playback at call end; a later open() restarts the writer. */
    fun close() {
        closed = true
        queue.clear()
        val thread = writer
        writer = null
        thread?.interrupt()
        // Pause+flush unblocks a writer stuck in a blocking write.
        val t = track
        if (t != null) {
            try {
                t.pause(); t.flush()
            } catch (_: Throwable) {
            }
        }
        try {
            thread?.join(500)
        } catch (_: InterruptedException) {
        }
    }

    companion object {
        private const val TAG = "SpeakerSink"
    }
}
