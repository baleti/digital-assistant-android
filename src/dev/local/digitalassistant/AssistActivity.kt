package dev.local.digitalassistant

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PorterDuff
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * The long-press-power trigger: registered as this device's Digital
 * Assistant app (see AndroidManifest's ACTION_ASSIST intent-filter), so
 * Android launches this directly on that gesture -- asked for explicitly
 * 2026-09-12 as the no-persistent-footprint alternative to a Quick
 * Settings tile.
 *
 * Shows a small extensible action menu first, not just Dictate directly
 * -- asked for explicitly the same day ("in the future we might want to
 * launch more actions"). Add a new entry to `actions` below for anything
 * else that should hang off this same long-press-power slot later; each
 * one gets a row here and owns rebuilding the card's content for
 * whatever it needs afterward (Dictate rebuilds it into a recording
 * status view, for instance).
 *
 * A translucent overlay, not a normal full-screen swap, so it reads like
 * a transient assistant popup over whatever app you were just in rather
 * than a jarring app switch (matches
 * android:theme="@android:style/Theme.Translucent.NoTitleBar" in the
 * manifest).
 *
 * Dictate's own recording UI, and now transcription too, stay modal --
 * this overlay stays open (showing a "Transcribing…" status) through the
 * whole stop -> transcribe -> insert sequence, closing only once that's
 * done (see stopAndTranscribe()'s own doc). The field being dictated into is
 * captured (capturedTarget, see its own doc) as early as onCreate() --
 * this overlay's own window takes real input focus the moment it's
 * shown (confirmed live 2026-09-20: capturing any later, even at
 * "stop", consistently came back empty), so onCreate() is the earliest,
 * narrowest window available to still catch the previous app's field
 * before that handoff happens.
 */
class AssistActivity : Activity() {
    private val audioRecorder = AudioRecorder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var card: LinearLayout
    private var stopped = false
    private var stopNow: ((insert: Boolean) -> Unit)? = null
    private var live: LiveStt? = null
    private var liveView: TextView? = null
    private var liveScroll: ScrollView? = null

    // Captured in onCreate(), NOT at record-stop time -- confirmed live
    // 2026-09-20 that captureTarget() always came back empty when called
    // at stop-tap time instead. Root cause: this overlay's own window
    // takes real input focus the instant it's shown (translucency and
    // FLAG_NOT_TOUCH_MODAL only affect touch/visuals, not which single
    // window the system considers focused), so whatever field you were
    // typing in stops reporting itself as accessibility-focused the
    // moment this Activity appears -- well before "Dictate" is even
    // tapped, let alone "stop". Capturing here instead, as early in this
    // Activity's own lifecycle as possible, is still a race against that
    // same focus handoff, but a much narrower one.
    private var capturedTarget: android.view.accessibility.AccessibilityNodeInfo? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        capturedTarget = AssistantAccessibilityService.instance?.captureTarget()
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)

        val dp = { v: Int -> Theme.dp(this, v) }
        val root = FrameLayout(this).apply {
            setBackgroundColor(0x88000000.toInt())
            setOnClickListener { onOutsideTap() }
        }
        card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Theme.roundedDrawable(Theme.surface, this@AssistActivity, radiusDp = 16, strokeColor = Theme.primary)
            isClickable = true // swallows taps so they don't fall through to root's dismiss-on-click
        }
        val cardParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT)
        cardParams.gravity = Gravity.CENTER
        root.addView(card, cardParams)
        setContentView(root)
        // Switch the headset to the call profile now, while the menu is on screen:
        // Android mutes the music for ~2 s when that happens, so it is better done
        // before "Dictate" is tapped. Undone after 8 s if nothing started recording.
        if (android.provider.Settings.Global.getInt(contentResolver, "da_early", 1) == 1) {
            audioRecorder.prewarm(this)
            mainHandler.postDelayed({ if (!audioRecorder.isRecording()) audioRecorder.cancelPrewarm() }, 8000)
        }

        showActionMenu()
    }

    // Each entry is an optional icon (a plain black-silhouette PNG name
    // from res/drawable, tinted at load time -- asked for explicitly
    // 2026-09-12: "more plain simple ones... over colorful complex ones",
    // replacing an earlier emoji-per-row version), a label, and what
    // happens on tap. Append more here (or to a submenu like
    // showSpawnMenu below) rather than building a second entry point.
    // The last two were migrated off Termux's .shortcuts entirely --
    // asked for explicitly 2026-09-12.
    private data class MenuItem(val icon: String?, val label: String, val onTap: () -> Unit)

    private val actions: List<MenuItem> = listOf(
        MenuItem("ic_mic", "Dictate") { startDictating() },
        MenuItem("ic_clipboard", "Strip markdown (clipboard)") { stripClipboardMarkdown() },
        MenuItem("ic_clock", "Timestamp (org-mode)") { insertOrgTimestamp() },
        MenuItem("ic_terminal", "Spawn Claude session") { showSpawnMenu() },
    )

    private fun showActionMenu() = buildMenu(actions)

    /** Shared by the top-level menu and showSpawnMenu's submenu -- same
     * row styling, same card, just a different item list. */
    private fun buildMenu(items: List<MenuItem>) {
        card.removeAllViews()
        card.setPadding(0, 0, 0, 0)
        card.setOnClickListener(null)
        val dp = { v: Int -> Theme.dp(this, v) }
        for ((i, item) in items.withIndex()) {
            if (i > 0) {
                val divider = View(this)
                divider.setBackgroundColor(Theme.primary and 0x33FFFFFF.toInt())
                card.addView(divider, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))
            }
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(dp(24), dp(18), dp(24), dp(18))
            row.isClickable = true
            row.background = Theme.rippleOn(Theme.roundedDrawable(Color.TRANSPARENT, this, radiusDp = 0))
            row.setOnClickListener { item.onTap() }
            if (item.icon != null) {
                val iv = ImageView(this)
                val id = resources.getIdentifier(item.icon, "drawable", packageName)
                if (id != 0) {
                    iv.setImageDrawable(getDrawable(id))
                    iv.setColorFilter(Theme.onBackground, PorterDuff.Mode.SRC_IN)
                }
                iv.scaleType = ImageView.ScaleType.FIT_CENTER
                val iconSize = dp(22)
                val iconParams = LinearLayout.LayoutParams(iconSize, iconSize)
                iconParams.marginEnd = dp(14)
                row.addView(iv, iconParams)
            }
            val label = TextView(this)
            label.text = item.label
            label.textSize = 16f
            label.setTextColor(Theme.onBackground)
            row.addView(label, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            card.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
    }

    // -------------------------------------------------------- markdown strip

    // Ported from the old Termux .shortcuts/md-clip-plain (same regex
    // passes, see MarkdownStrip) -- reads/writes the real Android
    // clipboard directly instead of termux-clipboard-get/set, since this
    // app already has that access.
    private fun stripClipboardMarkdown() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = clipboard.primaryClip
        val original = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (original.isNullOrEmpty()) {
            Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val plain = MarkdownStrip.strip(original)
        clipboard.setPrimaryClip(ClipData.newPlainText("Plain text", plain))
        Toast.makeText(this, "Clipboard stripped of markdown", Toast.LENGTH_SHORT).show()
        finish()
    }

    // -------------------------------------------------------- spawn session

    // Ported from the old Termux .shortcuts/claude*-* family (12
    // separate scripts: claude/claude2/claude3 x host3/host6/hub/wsl) --
    // one submenu here instead, asked for explicitly ("quite a few
    // commands to spawn claude sessions, group them into one button").
    private fun showSpawnMenu() {
        val items = mutableListOf<MenuItem>()
        items.add(MenuItem(null, "←  Back") { showActionMenu() })
        for (target in PeerAgentClient.targets) {
            items.add(MenuItem(null, target.label) { spawnSession(target) })
        }
        buildMenu(items)
    }

    private fun spawnSession(target: PeerAgentClient.SpawnTarget) {
        buildMenu(emptyList())
        val dp = { v: Int -> Theme.dp(this, v) }
        card.setPadding(dp(28), dp(24), dp(28), dp(24))
        card.addView(TextView(this).apply {
            text = "Starting ${target.label}…"
            textSize = 16f
            setTextColor(Theme.onBackground)
        })
        Thread {
            val result = PeerAgentClient.spawn(target)
            mainHandler.post {
                Toast.makeText(applicationContext, result, Toast.LENGTH_LONG).show()
                finish()
            }
        }.apply { isDaemon = true; name = "SpawnSession"; start() }
    }

    // ------------------------------------------------------------ dictate

    private fun startDictating() {
        audioRecorder.prewarm(this)
        // FLAG_NOT_FOCUSABLE (which implies FLAG_NOT_TOUCH_MODAL, already
        // set unconditionally in onCreate() for every action) keeps real
        // window/accessibility focus on whatever app is underneath for as
        // long as THIS overlay is shown -- without it, this window takes
        // that focus the instant it's shown (see capturedTarget's own
        // doc), which matters here because dictation now stays open
        // through the whole record+transcribe window (modal, see
        // stopAndTranscribe()'s own doc) -- see that flag's original doc
        // (now here, moved) for the live-confirmed staleness/cross-app
        // bug it fixes.
        //
        // Scoped to JUST this action, not set unconditionally in
        // onCreate() for every action -- confirmed live 2026-09-21 that
        // setting it that broadly silently broke stripClipboardMarkdown():
        // Android only allows clipboard reads from the currently FOCUSED
        // window, and a permanently-unfocusable overlay can never satisfy
        // that, so "Strip markdown" started reporting "clipboard is
        // empty" even with real content on it. Dictation is the only
        // action that holds this overlay open long enough for the
        // original bug to matter; the others (including clipboard
        // access) need real focusability.
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Open the Digital Assistant app once to grant microphone access", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        if (Settings.getHost(this).isBlank()) {
            Toast.makeText(this, "Open the Digital Assistant app once to set the server host", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val dp = { v: Int -> Theme.dp(this, v) }
        card.removeAllViews()
        card.setPadding(dp(28), dp(24), dp(28), dp(24))
        val statusView = TextView(this).apply {
            text = "● Recording… tap to stop"
            textSize = 16f
            setTextColor(Theme.onBackground)
        }
        card.addView(statusView)
        val elapsedView = TextView(this).apply {
            text = "Copied to clipboard, and inserted where you were typing if possible"
            textSize = 12f
            setTextColor(Theme.muted)
            setPadding(0, dp(6), 0, 0)
        }
        card.addView(elapsedView)
        val transcript = TextView(this).apply {
            textSize = 15f
            setTextColor(Theme.onBackground)
            setOnClickListener { stopAndTranscribe(statusView, elapsedView) }
        }
        stopNow = { insert -> stopAndTranscribe(statusView, elapsedView, insert) }
        val scroll = ScrollView(this).apply { addView(transcript) }
        card.addView(scroll, LinearLayout.LayoutParams(dp(280), dp(180)).apply { topMargin = dp(12) })
        liveView = transcript
        liveScroll = scroll
        card.setOnClickListener { stopAndTranscribe(statusView, elapsedView) }

        val session = LiveStt(this) { stable, tentative -> mainHandler.post { showPartial(stable, tentative) } }
        live = session
        session.start()
        audioRecorder.start(
            this,
            onChunk = { session.feed(it) },
            onAutoStop = { mainHandler.post { stopAndTranscribe(statusView, elapsedView, insert = false) } },
            onLive = {
                mainHandler.post {
                    if (stopped) return@post
                    statusView.text = if (audioRecorder.usingHeadset()) "● Recording on headset… tap to stop"
                        else "● Recording on phone mic… tap to stop"
                    statusView.setTextColor(Theme.onBackground)
                }
            },
        )
        // Nothing is captured until the mic delivers real audio (a Bluetooth
        // headset takes about a second to switch to call mode): say so, in
        // the warning colour, until onLive above replaces it.
        statusView.text = if (audioRecorder.usingHeadset()) "◌ Waiting for headset mic… don't speak yet"
            else "◌ Starting mic… don't speak yet"
        statusView.setTextColor(Theme.primary)
    }

    /** Settled words in the normal colour, the still-changing tail muted. */
    private val SHOW_TENTATIVE = false

    private fun showPartial(stable: String, tentative: String) {
        val view = liveView ?: return
        val text = SpannableStringBuilder(stable)
        // The grey tail (the newest single decode) is a rough guess that often
        // differs from the final text, so it is not shown (2026-12-05).
        if (SHOW_TENTATIVE && tentative.isNotEmpty()) {
            if (text.isNotEmpty()) text.append(' ')
            val from = text.length
            text.append(tentative)
            text.setSpan(ForegroundColorSpan(Theme.muted), from, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        view.text = text
        liveScroll?.post { liveScroll?.fullScroll(View.FOCUS_DOWN) }
    }

    // A recording must never outlive the overlay being in use: tapping
    // outside the card, going home, switching apps, locking the screen or
    // invoking the assistant again all count as "stop" -- the text is still
    // transcribed and delivered, never thrown away.
    private fun onOutsideTap() {
        if (audioRecorder.isRecording()) stopNow?.invoke(true) else finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (audioRecorder.isRecording()) {
            stopNow?.invoke(true)
        } else if (stopped) {
            // Still waiting on an earlier transcription: it carries on and
            // reports by itself, this launch gets a fresh menu.
            finish()
            startActivity(Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    override fun onStop() {
        // Left the screen: don't type into whatever is in front now.
        if (audioRecorder.isRecording()) stopNow?.invoke(false) else audioRecorder.cancelPrewarm()
        super.onStop()
    }

    override fun onDestroy() {
        if (audioRecorder.isRecording()) stopNow?.invoke(false) else audioRecorder.cancelPrewarm()
        super.onDestroy()
    }

    // Went modal -> background -> modal again, same day (2026-09-20).
    // Backgrounding transcription made sense while CPU whisper-medium
    // took several real seconds; once GPU whisper-medium (see Settings'
    // own doc) dropped that to ~0.5-0.8s end to end, background handoff
    // was solving a problem that had basically stopped existing, at the
    // cost of a slower-feeling flow (a toast instead of watching it
    // finish) -- undone: "get it back to being modal... just show the
    // progress of transcribing... I imagine this would be practically
    // immediate now... this would allow us to just press stop, have very
    // short popup and have it send immediately." DictationTranscribeService
    // (the background-queue version of this) is gone; its one useful
    // trick -- falling back to a fresh focused-node lookup if
    // capturedTarget is null -- is kept below.
    //
    // Uses capturedTarget (grabbed in onCreate(), see its own doc) rather
    // than capturing fresh here -- confirmed live 2026-09-20 that by the
    // time "stop" is tapped, this overlay has long since taken window
    // focus for itself, so a capture attempt this late always came back
    // empty.
    private fun stopAndTranscribe(statusView: TextView, elapsedView: TextView, insert: Boolean = true) {
        if (stopped) return
        stopped = true
        val pcm = audioRecorder.stop()
        statusView.text = "Transcribing…"
        val startNanos = System.nanoTime()
        val tick = object : Runnable {
            override fun run() {
                val elapsedSec = (System.nanoTime() - startNanos) / 1_000_000_000.0
                elapsedView.text = "%.1fs".format(elapsedSec)
                mainHandler.postDelayed(this, 100)
            }
        }
        mainHandler.post(tick)
        val app = applicationContext
        Thread {
            try {
                // Normally the live session already has nearly all of it
                // transcribed; upload the whole recording only if that failed.
                val seconds = pcm.size / (AudioRecorder.SAMPLE_RATE * 2)
                val text = live?.finish(15L + seconds / 5) ?: SttClient.transcribe(this, pcm)
                Thread { PendingAudio.upload(app) }.start()
                mainHandler.post {
                    mainHandler.removeCallbacks(tick)
                    finishWithResult(text, insert)
                }
            } catch (e: Exception) {
                PendingAudio.save(applicationContext, pcm)
                mainHandler.post {
                    mainHandler.removeCallbacks(tick)
                    Toast.makeText(app, "Transcription failed, recording kept: ${e.message}", Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        }.apply { isDaemon = true; name = "DictationTranscribe"; start() }
    }

    private fun finishWithResult(text: String, insert: Boolean) {
        // Dismissed while transcribing: the user has moved on, so copy only.
        val dismissed = isFinishing || isDestroyed
        if (text.isBlank()) {
            Toast.makeText(applicationContext, "Heard nothing", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        deliverText(text, "Dictated text", insert && !dismissed)
    }

    // Inactive org-mode timestamp for "now", e.g. [2026-10-01 Thu 15:51] --
    // inserted into the field that was focused when this overlay opened
    // (capturedTarget), or just left on the clipboard if there's none.
    private fun insertOrgTimestamp() {
        val stamp = java.text.SimpleDateFormat("'['yyyy-MM-dd EEE HH:mm']'", java.util.Locale.US).format(java.util.Date())
        deliverText(stamp, "Org timestamp")
    }

    /** Copies `text` to the clipboard (the guaranteed fallback), closes the
     * overlay, then tries to insert it into the captured/focused field. */
    private fun deliverText(text: String, clipLabel: String, insert: Boolean = true) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(clipLabel, text))
        // finish() FIRST, THEN insert -- confirmed live 2026-09-22 this
        // order genuinely matters and isn't just cosmetic. This overlay is
        // singleInstance/taskAffinity="" (AndroidManifest), so it always
        // runs in its OWN task on top of the target app's task, not just a
        // dialog within it. While that's true -- i.e. for as long as THIS
        // overlay stays open -- AccessibilityService.getWindows() simply
        // stops reporting the target app's window at all (not a brief
        // race: retried 5x over 1.3s with zero variance, every attempt
        // identically "not found", reproduced with claude-agents-android's
        // read-aloud both on and off). Once this activity's own task is no
        // longer topmost, the previous task resumes and its window becomes
        // visible to getWindows() again -- exactly the same constraint the
        // pre-modal version of this class already worked around (see git
        // history: insertText() needed the previous app's window to
        // actually be focused again first, which doesn't happen
        // synchronously with finish() either, hence the retry loop below).
        // capturedTarget's own node.refresh() can still short-circuit this
        // entirely when it happens to still be valid, so it's tried first;
        // the fresh-lookup fallback inside insertInto()/insertText() is
        // what actually needs the previous task back in front.
        finish()
        if (!insert) {
            Toast.makeText(applicationContext, "Dictation stopped - copied to clipboard", Toast.LENGTH_LONG).show()
            return
        }
        var attempt = 0
        lateinit var tryInsert: () -> Unit
        tryInsert = {
            val service = AssistantAccessibilityService.instance
            val injected = when {
                service == null -> false
                capturedTarget != null -> service.insertInto(capturedTarget!!, text)
                else -> service.insertText(text)
            }
            attempt++
            if (injected || attempt >= 5) {
                Toast.makeText(applicationContext, if (injected) "Inserted (and copied)" else "Copied to clipboard - paste it in", Toast.LENGTH_SHORT).show()
            } else {
                mainHandler.postDelayed(tryInsert, 250)
            }
        }
        mainHandler.postDelayed(tryInsert, 300)
    }

}
