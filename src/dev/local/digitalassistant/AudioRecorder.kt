package dev.local.digitalassistant

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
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
    }

    private var audioRecord: AudioRecord? = null
    private var recordingThread: Thread? = null
    @Volatile private var recording = false
    private val buffer = ByteArrayOutputStream()

    fun isRecording(): Boolean = recording

    /** onChunk, if given, receives each piece of audio as it is captured
     * (on the recording thread) -- see LiveStt. onAutoStop is called once,
     * also on the recording thread, if the caller should stop now: too
     * long, silent for too long, or the microphone stopped delivering. It
     * must post to another thread before calling stop(). */
    fun start(onChunk: ((ByteArray) -> Unit)? = null, onAutoStop: (() -> Unit)? = null) {
        if (recording) return
        synchronized(buffer) { buffer.reset() }
        val minBufSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val bufSize = maxOf(minBufSize, 4096)
        val rec = AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize)
        audioRecord = rec
        rec.startRecording()
        recording = true
        recordingThread = Thread {
            val readBuf = ByteArray(bufSize)
            val bytesPerSecond = SAMPLE_RATE * 2
            var total = 0L
            var lastSound = 0L
            while (recording) {
                val n = rec.read(readBuf, 0, readBuf.size)
                if (n > 0) {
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
        return synchronized(buffer) { buffer.toByteArray() }
    }
}
