package dev.local.digitalassistant

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import java.io.ByteArrayOutputStream
import kotlin.math.abs

/**
 * Records raw PCM16 mono audio at 16kHz -- Whisper's own native input
 * rate (see server.py's /stt/transcribe), so the server never needs to
 * resample or decode a container/codec at all; what's captured here is
 * exactly the bytes POSTed to it.
 */
class AudioRecorder {
    companion object {
        const val SAMPLE_RATE = 16000

        // Failsafes against a recording nobody stops.
        private const val MAX_SECONDS = 10 * 60 // the server refuses more than 15
        private const val SILENCE_SECONDS = 90
        private const val SILENCE_PEAK = 700 // of 32767; speech into a phone peaks well above this

        // Switched off 2026-12-03 (recordings came out without usable speech,
        // Whisper returned "Thank you"), back on 2026-12-05 with checks: the
        // routed device is logged, "live" needs real signal, and a headset that
        // stays silent falls back to the phone mic.
        private const val USE_HEADSET_MIC = true
        private const val TAG = "AudioRecorder"
        private const val LIVE_PEAK = 40 // above idle noise / dither
        private const val HEADSET_GIVE_UP_SECONDS = 5
    }

    private var audioRecord: AudioRecord? = null
    private var recordingThread: Thread? = null
    @Volatile private var recording = false
    private val buffer = ByteArrayOutputStream()

    private var audioManager: AudioManager? = null
    private var routedToHeadset = false
    private var savedMode = AudioManager.MODE_NORMAL

    fun isRecording(): Boolean = recording

    private var prewarmed: AudioDeviceInfo? = null
    private var t0 = android.os.SystemClock.elapsedRealtime()

    /** Call as early as possible once dictation is certain: starts the slow
     * Bluetooth switch to the call profile while the UI and the server
     * connection are still being set up. start() then reuses it. */
    fun prewarm(context: Context) {
        if (recording || !USE_HEADSET_MIC || prewarmed != null || prewarmThread != null) return
        t0 = android.os.SystemClock.elapsedRealtime()
        val ctx = context.applicationContext
        prewarmThread = Thread {
            val d = routeToHeadset(ctx)
            prewarmed = d
            android.util.Log.i(TAG, "prewarm done in ${android.os.SystemClock.elapsedRealtime() - t0}ms headset=${d?.type}")
        }.apply { isDaemon = true; start() }
    }

    @Volatile private var prewarmThread: Thread? = null

    /** Undoes prewarm() if no recording followed: back to music profile and normal audio mode. */
    fun cancelPrewarm() {
        if (recording) return
        val t = prewarmThread
        if (t == null && prewarmed == null && !routedToHeadset) return
        try { t?.join(2000) } catch (_: InterruptedException) {}
        prewarmThread = null
        prewarmed = null
        releaseRoute()
        android.util.Log.i(TAG, "prewarm cancelled")
    }

    /** True while the recording is routed to a Bluetooth headset mic. */
    fun usingHeadset(): Boolean = routedToHeadset

    /**
     * Routes the call-audio path to a connected Bluetooth headset (2026-12-02:
     * the headset mic copes far better with street noise than the phone's own
     * mic). Returns the headset's input device, or null to use the phone mic.
     * The headset needs about a second to switch from music to call mode; it
     * delivers silence meanwhile, so the caller waits for onLive before saying
     * "speak now".
     */
    @Suppress("DEPRECATION")
    private fun routeToHeadset(context: Context): AudioDeviceInfo? {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager = am
        val types = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET)
        return try {
            val headsetDev = if (Build.VERSION.SDK_INT >= 31) am.availableCommunicationDevices.firstOrNull { it.type in types } else null
            if (Build.VERSION.SDK_INT >= 31 && headsetDev == null) return null
            savedMode = am.mode
            // Experiment switch (adb: settings put global da_call_mode 0/1).
            val callMode = android.provider.Settings.Global.getInt(context.contentResolver, "da_call_mode", 1) == 1
            android.util.Log.i(TAG, "callMode=$callMode")
            if (callMode) am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= 31) {
                if (!am.setCommunicationDevice(headsetDev!!)) return null
            } else {
                if (!am.isBluetoothScoAvailableOffCall ||
                    am.getDevices(AudioManager.GET_DEVICES_INPUTS).none { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                ) return null
                am.startBluetoothSco()
                am.isBluetoothScoOn = true
            }
            routedToHeadset = true
            // No audio focus request: music must keep playing while dictating.
            am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type in types }
        } catch (_: Exception) {
            null
        }
    }

    private var focusRequest: android.media.AudioFocusRequest? = null

    /** Pauses music so it is not playing into the headset while it switches to the call profile. */
    private fun requestFocus(am: AudioManager) {
        try {
            val r = android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setOnAudioFocusChangeListener { }.build()
            if (am.requestAudioFocus(r) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) focusRequest = r
        } catch (_: Exception) {}
    }

    @Suppress("DEPRECATION")
    private fun releaseRoute() {
        val am = audioManager ?: return
        focusRequest?.let { try { am.abandonAudioFocusRequest(it) } catch (_: Exception) {} }
        focusRequest = null
        try { am.mode = savedMode } catch (_: Exception) {}
        if (routedToHeadset) try {
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
            else {
                am.isBluetoothScoOn = false
                am.stopBluetoothSco()
            }
        } catch (_: Exception) {}
        routedToHeadset = false
        audioManager = null
    }

    /** onChunk, if given, receives each piece of audio as it is captured
     * (on the recording thread) -- see LiveStt. onAutoStop is called once,
     * also on the recording thread, if the caller should stop now: too
     * long, silent for too long, or the microphone stopped delivering. It
     * must post to another thread before calling stop(). onLive is called
     * once, on the recording thread, when the microphone delivers its first
     * real (non-silent) audio: only then is speech actually captured. */
    fun start(
        context: Context,
        onChunk: ((ByteArray) -> Unit)? = null,
        onAutoStop: (() -> Unit)? = null,
        onLive: (() -> Unit)? = null,
    ) {
        if (recording) return
        synchronized(buffer) { buffer.reset() }
        prewarmThread?.let { try { it.join(2000) } catch (_: InterruptedException) {} }
        prewarmThread = null
        val headset = if (USE_HEADSET_MIC) (prewarmed ?: routeToHeadset(context)) else null
        prewarmed = null
        android.util.Log.i(TAG, "start() t=${android.os.SystemClock.elapsedRealtime() - t0}ms after prewarm/entry")
        val minBufSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val bufSize = maxOf(minBufSize, 4096)
        // The headset mic is only reachable on the call path (VOICE_COMMUNICATION).
        // Experiment switches (adb: settings put global da_source 7|6|1, da_fx 0|1).
        val cr = context.contentResolver
        val expSource = android.provider.Settings.Global.getInt(cr, "da_source", MediaRecorder.AudioSource.VOICE_COMMUNICATION)
        val source = if (headset != null) expSource else MediaRecorder.AudioSource.MIC
        var rec = AudioRecord(source, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize)
        if (android.provider.Settings.Global.getInt(cr, "da_fx", 1) == 0) {
            // Switch off the platform's voice processing (noise suppression / echo cancel / gain control).
            try { android.media.audiofx.NoiseSuppressor.create(rec.audioSessionId)?.enabled = false } catch (_: Throwable) {}
            try { android.media.audiofx.AcousticEchoCanceler.create(rec.audioSessionId)?.enabled = false } catch (_: Throwable) {}
            try { android.media.audiofx.AutomaticGainControl.create(rec.audioSessionId)?.enabled = false } catch (_: Throwable) {}
        }
        android.util.Log.i(TAG, "exp source=$source fx=${android.provider.Settings.Global.getInt(cr, "da_fx", 1)}")
        if (headset != null) rec.setPreferredDevice(headset)
        audioRecord = rec
        rec.startRecording()
        android.util.Log.i(TAG, "start: headsetRequested=${headset?.type} source=$source routed=${rec.routedDevice?.type}/${rec.routedDevice?.productName}")
        recording = true
        recordingThread = Thread {
            val readBuf = ByteArray(bufSize)
            val bytesPerSecond = SAMPLE_RATE * 2
            var total = 0L
            var lastSound = 0L
            var live = false
            var onHeadset = headset != null
            var settled = false
            var waited = 0L
            while (recording) {
                val n = rec.read(readBuf, 0, readBuf.size)
                if (n > 0) {
                    if (!live && (!onHeadset || settled) && peak(readBuf, n) > LIVE_PEAK) {
                        live = true
                        android.util.Log.i(TAG, "live after ${total / bytesPerSecond.toDouble()}s routed=${rec.routedDevice?.type}")
                        onLive?.invoke()
                    }
                    // Recording starts on the phone mic and only moves to the headset
                    // once the Bluetooth call profile is up (music playing slows
                    // this or stops it). Audio from before that is discarded; if the
                    // switch never happens, use the phone mic cleanly.
                    if (onHeadset && !settled) {
                        if (rec.routedDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                            rec.routedDevice?.type == AudioDeviceInfo.TYPE_BLE_HEADSET) {
                            settled = true
                            android.util.Log.i(TAG, "headset route confirmed after ${waited / bytesPerSecond.toDouble()}s")
                            synchronized(buffer) { buffer.reset() }
                            total = 0; lastSound = 0; live = false
                            // Ready as soon as the route is confirmed: the headset's
                            // noise gate sends silence until you speak, so waiting
                            // for sound made the "speak now" cue come late.
                            live = true
                            onLive?.invoke()
                        } else {
                            waited += n
                            if (waited >= HEADSET_GIVE_UP_SECONDS.toLong() * bytesPerSecond) {
                                android.util.Log.w(TAG, "headset route never came up, using phone mic")
                                try { rec.stop(); rec.release() } catch (_: Exception) {}
                                releaseRoute()
                                rec = AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize)
                                audioRecord = rec
                                rec.startRecording()
                                onHeadset = false
                                synchronized(buffer) { buffer.reset() }
                                total = 0; lastSound = 0; live = false
                            }
                            continue
                        }
                    }
                    synchronized(buffer) { buffer.write(readBuf, 0, n) }
                    onChunk?.invoke(readBuf.copyOf(n))
                    total += n
                    if (peak(readBuf, n) > SILENCE_PEAK) lastSound = total
                }
                if (n < 0 || total >= MAX_SECONDS.toLong() * bytesPerSecond ||
                    total - lastSound >= SILENCE_SECONDS.toLong() * bytesPerSecond
                ) {
                    if (recording) onAutoStop?.invoke()
                    break
                }
            }
        }.apply { isDaemon = true; name = "AudioRecorder"; start() }
    }

    private fun peak(pcm: ByteArray, length: Int): Int {
        var max = 0
        var i = 0
        while (i + 1 < length) {
            val v = abs((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF))
            if (v > max) max = v
            i += 2
        }
        return max
    }

    /** Stops recording and returns the raw PCM16 mono bytes captured. */
    fun stop(): ByteArray {
        recording = false
        try { recordingThread?.join(500) } catch (_: InterruptedException) {}
        recordingThread = null
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null
        releaseRoute()
        return synchronized(buffer) { buffer.toByteArray() }
    }
}
