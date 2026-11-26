package dev.local.digitalassistant

import android.content.Context
import java.io.File

/**
 * Recordings that could not be transcribed at all (server unreachable) are
 * written to the app's private storage and uploaded after the next
 * dictation that succeeds, so the server ends up with a copy of each.
 */
object PendingAudio {
    private fun dir(context: Context) = File(context.filesDir, "pending").apply { mkdirs() }

    fun save(context: Context, pcm16: ByteArray) {
        if (pcm16.isNotEmpty()) File(dir(context), "${System.currentTimeMillis()}.pcm").writeBytes(pcm16)
    }

    /** Blocking; stops at the first failure and keeps the rest for later. */
    @Synchronized
    fun upload(context: Context) {
        for (file in dir(context).listFiles()?.sortedBy { it.name } ?: return) {
            try {
                SttClient.transcribe(context, file.readBytes())
            } catch (_: Exception) {
                return
            }
            file.delete()
        }
    }
}
