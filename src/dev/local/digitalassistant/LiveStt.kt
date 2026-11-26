package dev.local.digitalassistant

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * One live dictation over /stt/live: audio is sent while it is being
 * recorded, partial text comes back, and the server keeps its own copy of
 * the audio. If anything goes wrong finish() returns null and the caller
 * falls back to uploading the whole recording (SttClient) -- the phone's
 * own buffer is never depended on the stream having worked.
 */
class LiveStt(context: Context, private val onPartial: (stable: String, tentative: String) -> Unit) {
    private companion object {
        const val SEND_BYTES = 8000 // 0.25s of PCM16 mono 16kHz
        val END = ByteArray(0)
    }

    private val client = WebSocketClient(Settings.getHost(context), Settings.getPort(context), "/stt/live", mapOf("X-Peer-Agent" to "1"))
    private val model = Settings.getSttModel(context)
    private val queue = LinkedBlockingQueue<ByteArray>()
    private val pending = ByteArrayOutputStream()
    private val opened = CountDownLatch(1)
    private val done = CountDownLatch(1)
    @Volatile private var failed = false
    @Volatile private var finalText: String? = null

    fun start() {
        Thread {
            client.connect(object : WebSocketClient.Listener {
                override fun onOpen() = opened.countDown()
                override fun onText(text: String) {
                    val msg = JSONObject(text)
                    when (msg.optString("type")) {
                        "partial" -> onPartial(msg.optString("stable"), msg.optString("tentative"))
                        "final" -> { finalText = msg.optString("text"); done.countDown() }
                        "error" -> fail()
                    }
                }
                override fun onClosed() = fail()
                override fun onFailure(error: Throwable) = fail()
            })
            fail() // connect() returning for any reason ends the session
        }.apply { isDaemon = true; name = "LiveSttReceive"; start() }

        // Sending has its own thread so a stalled network never blocks recording.
        Thread {
            try {
                opened.await()
                if (failed) return@Thread
                client.sendText(JSONObject().put("model", model).toString())
                while (!failed) {
                    val chunk = queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                    if (chunk === END) {
                        client.sendText(JSONObject().put("type", "end").toString())
                        return@Thread
                    }
                    client.sendBinary(chunk)
                }
            } catch (_: Exception) {
                fail()
            }
        }.apply { isDaemon = true; name = "LiveSttSend"; start() }
    }

    private fun fail() {
        if (finalText == null) failed = true
        opened.countDown()
        done.countDown()
    }

    @Synchronized
    fun feed(data: ByteArray) {
        pending.write(data)
        if (pending.size() >= SEND_BYTES) flush()
    }

    private fun flush() {
        if (pending.size() == 0) return
        queue.put(pending.toByteArray())
        pending.reset()
    }

    /** Blocks. Returns the final text, or null if the live route failed. */
    fun finish(timeoutSeconds: Long): String? {
        synchronized(this) {
            flush()
            queue.put(END)
        }
        done.await(timeoutSeconds, TimeUnit.SECONDS)
        val result = finalText
        if (result == null) failed = true
        client.close()
        return result
    }
}
