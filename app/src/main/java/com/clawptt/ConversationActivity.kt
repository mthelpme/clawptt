package com.clawptt

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.text.TextUtils
import android.text.format.DateUtils
import android.text.method.LinkMovementMethod
import android.text.util.Linkify
import android.util.Log
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import java.text.SimpleDateFormat

/**
 * Dedicated continuous-conversation page. Unlike the transient [PttActivity] panel, this screen
 * stays open and accumulates the dialogue as chat bubbles. It drives turns with the same hardware
 * PTT side key (handled globally by [PttAccessibilityService] -> [PttService]) and consumes the
 * same [PttService.ACTION_STATE] broadcasts to append/stream turns — it just never dismisses.
 *
 * While this page is foreground it tells the service (ATTACH/DETACH) to suppress the pop-up panel.
 * The thread is persisted via [Conversation] so it survives leaving/returning, and "New chat"
 * clears it alongside Config.newConversation().
 */
class ConversationActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "ClawPTT"
        /** Messages further apart than this get a centered time label between them (seed + live). */
        private const val DIVIDER_GAP_MS = 15 * 60 * 1000L
        /** Re-probe GET /health this often while the page is resumed. */
        private const val HEALTH_PERIOD_MS = 60_000L

        /**
         * Chat thumbnails keyed by "path@mtime". Lives in the companion so it survives reseeds (thread
         * switch, text-scale change, background catch-up) and activity recreation — seed() used to
         * re-decode every photo in the thread each time, ~4 MB ARGB apiece, an OOM candidate on the R1.
         * Bounded to 1/8 of the heap by bitmap bytes; LRU eviction handles long threads. The mtime is in
         * the key because vision_<n>.jpg names are reused across app restarts (PttService.turnId restarts
         * at 0), so a path alone could hand back the previous photo written to that name.
         */
        private val thumbCache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 8).toInt()) {
            override fun sizeOf(key: String, value: Bitmap) = value.byteCount
        }
    }

    private val C = { id: Int -> Ui.col(this, id) }
    private fun dp(v: Float) = Ui.dp(this, v)

    private lateinit var cfg: Config
    private lateinit var list: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var statusRow: LinearLayout
    private lateinit var statusDot: View
    private lateinit var statusLabel: TextView
    private lateinit var sendBtn: TextView
    private lateinit var input: EditText
    private lateinit var muteIcon: ImageView
    private lateinit var healthDot: View          // gateway reachability, next to the wordmark
    // Under the WebSocket transport the dot means socket + pairing state, which is far more useful
    // than raw HTTP reachability: it is where a pairing request or a revoked token becomes visible.
    private var wsState: WsClient.State = WsClient.State.IDLE
    private var wsDetail: String? = null
    private val healthTick = object : Runnable { override fun run() { probeHealth(); healthDot.postDelayed(this, HEALTH_PERIOD_MS) } }
    private lateinit var audio: AudioManager
    private lateinit var volSlider: SeekBar
    private lateinit var volWrap: View            // the vertical volume column (shown/hidden by the ic_tune button)
    private val hideVol = Runnable { hideVolumeColumn() }   // auto-hide after a few idle seconds
    private lateinit var jumpBtn: View            // "jump to latest" FAB, shown when scrolled up
    private lateinit var imageChip: LinearLayout    // "Photo in context" chip (vision follow-ups)
    private lateinit var imageChipThumb: ImageView
    private var currentPhase = ""
    private val clearStatusLater = Runnable { if (!turnActive) clearStatus() }   // MSG flash auto-clear; a field so setStatus can cancel it

    private val bubbleMaxWidth by lazy { (resources.displayMetrics.widthPixels * 0.80f).toInt() }

    // Live-turn state.
    private var turnActive = false
    private var userBubbleAdded = false              // this turn's question bubble is in place
    private var pendingCard: LinearLayout? = null    // assistant bubble being built this turn
    private var seededCount = 0                       // #messages last rendered, to detect background turns
    private var seededScale = 1f                      // cfg.chatTextScale baked into the bubbles at seed(); a change in Settings → reseed
    private var lastBubbleTs = 0L                     // ts of the last bubble in `list` (seed + live), drives the time dividers
    private var pendingText: TextView? = null        // its answer TextView (null while "thinking")
    private var pendingUserImage: String? = null     // this turn's captured photo path (vision), from the broadcast
    private val thinkingAnims = ArrayList<ValueAnimator>()
    private var hintView: View? = null               // the empty-state hint, removed on first turn

    // The screen turning off (power button or auto-sleep) should dismiss this page so it doesn't linger
    // over the lock screen — the same end state as the triple-click lock gesture's "finishUi". Registered
    // for the whole activity lifetime (onCreate/onDestroy), not onResume/onPause, so we don't miss the
    // broadcast in the race with the activity pausing as the screen goes dark.
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { if (!isFinishing) finish() }
    }

    private val wsReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            wsState = runCatching { WsClient.State.valueOf(i?.getStringExtra("wsState") ?: "") }
                .getOrDefault(WsClient.State.IDLE)
            wsDetail = i?.getStringExtra("wsDetail")
            probeHealth()
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            if (i == null) return
            if (i.action == PttService.ACTION_TOOL) { showTool(i.getStringExtra("tool")); return }
            if (i.action == PttService.ACTION_IMAGE) {
                i.getStringExtra("path")?.let { attachInboundImage(it) }; return
            }
            if (i.action == PttService.ACTION_LATE_REPLY) {
                i.getStringExtra("body")?.let { addLateReply(it) }; return
            }
            if (i.getBooleanExtra("finishUi", false)) { finish(); return }      // lock gesture: leave for the clock
            if (i.getBooleanExtra("done", false)) { onTurnAborted(); return }  // clear live state, don't dismiss
            pendingUserImage = i.getStringExtra("userImg")?.ifBlank { null }   // vision turn's photo (else null)
            onState(
                i.getStringExtra("phase") ?: "",
                i.getStringExtra("status") ?: "",
                i.getStringExtra("body") ?: "",
                i.getStringExtra("recap") ?: ""
            )
        }
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        cfg = Config(this)
        // Show over the lock screen so a continuation/hand-off lands here without unlocking. The explicit
        // lock gesture (triple-click PTT) tells us to finish (see the receiver's "finishUi") so locking
        // reveals the clock and the next PTT press starts fresh at the listening panel.
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        // Dismiss when the screen locks (power/auto-sleep), so we don't sit on top of the lock screen.
        val off = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenOffReceiver, off, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(screenOffReceiver, off)
        window.statusBarColor = C(R.color.oc_bg)
        window.navigationBarColor = C(R.color.oc_bg)
        WindowCompat.getInsetsController(window, window.decorView)
            .isAppearanceLightStatusBars = false

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(C(R.color.oc_bg))
        }

        // ---- header ----
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20f), dp(22f), dp(20f), dp(10f))
        }
        // The mascot + wordmark are a single tap target → Settings.
        val brand = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            isClickable = true; setOnClickListener { openSettings() }
            addView(ImageView(this@ConversationActivity).apply { setImageResource(R.drawable.mascot); scaleType = ImageView.ScaleType.FIT_CENTER },
                LinearLayout.LayoutParams(dp(30f), dp(30f)).apply { rightMargin = dp(10f) })
            addView(TextView(this@ConversationActivity).apply {
                text = "openclaw"; typeface = Ui.figtreeBold(this@ConversationActivity)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f); setTextColor(C(R.color.oc_accent_pale))
            })
            // Connectivity dot. HTTP: grey unknown / accent healthy / deep unreachable, tap re-probes.
            // WebSocket: socket + pairing state, and tapping explains it (pairing command, or the error).
            healthDot = View(this@ConversationActivity).apply {
                background = Ui.pill(C(R.color.oc_text_tertiary))
                isClickable = true; setOnClickListener { onHealthDotTap() }
            }
            addView(healthDot, LinearLayout.LayoutParams(dp(8f), dp(8f)).apply { leftMargin = dp(8f) })
        }
        header.addView(brand, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        header.addView(iconPillBtn(R.drawable.ic_threads) { pickConversations() },
            LinearLayout.LayoutParams(dp(40f), dp(34f)).apply { rightMargin = dp(8f) })
        // Speak-aloud (mute) toggle, right of the threads button; the volume control sits by Send below.
        muteIcon = ImageView(this)
        header.addView(FrameLayout(this).apply {
            background = Ui.pillStroke(this@ConversationActivity, C(R.color.oc_stroke))
            addView(muteIcon, FrameLayout.LayoutParams(dp(20f), dp(20f), Gravity.CENTER))
            isClickable = true; setOnClickListener { toggleMute() }
        }, LinearLayout.LayoutParams(dp(40f), dp(34f)))
        root.addView(header)

        // ---- volume slider: VERTICAL, floats on the right of the message area; the wheel drives it ----
        audio = getSystemService(AudioManager::class.java)
        // Build the SeekBar with the classic platform theme (same as the response panel, which runs under
        // Theme.Translucent) so it renders the identical thick pill track — Material3's default SeekBar here
        // is a thin sleek line, which made the two screens look different.
        volSlider = SeekBar(android.view.ContextThemeWrapper(this, android.R.style.Theme)).apply {
            max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            progress = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            val tint = ColorStateList.valueOf(C(R.color.oc_accent))
            progressTintList = tint; thumbTintList = tint
            rotation = 270f   // vertical: bottom = min, top = max (wheel-up increases)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    if (fromUser) audio.setStreamVolume(AudioManager.STREAM_MUSIC, p, 0)
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
        }
        // Rotated SeekBar's pre-rotation width becomes its on-screen height; center it in a slim column.
        volWrap = FrameLayout(this).apply {
            clipChildren = false; clipToPadding = false; visibility = View.GONE
            background = Ui.card(this@ConversationActivity, C(R.color.oc_surface), 22f)
            addView(volSlider, FrameLayout.LayoutParams(dp(190f), WRAP_CONTENT, Gravity.CENTER))
        }

        // ---- message list ----
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(6f), dp(16f), dp(14f))
        }
        scroll = ScrollView(this).apply {
            addView(list); isVerticalScrollBarEnabled = true
            setOnScrollChangeListener { _, _, _, _, _ -> updateJumpBtn() }
        }
        // "Jump to latest" FAB, overlaid bottom-right, shown only when scrolled up.
        jumpBtn = TextView(this).apply {
            text = "↓"; gravity = Gravity.CENTER; typeface = Ui.figtreeBold(this@ConversationActivity)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); setTextColor(C(R.color.oc_on_accent))
            background = Ui.pill(C(R.color.oc_accent)); visibility = View.GONE; isClickable = true
            setOnClickListener { scrollToBottom(); visibility = View.GONE }
        }
        // The volume column FLOATS over the list's right edge as a compact, vertically-centered pill —
        // showing it doesn't resize/reflow the scroll, so the thread stays put (a sibling column shrinks
        // the list, which reflowed + jumped the scroll). Same thick-pill look as the response screen.
        val contentFrame = FrameLayout(this).apply {
            addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(volWrap, FrameLayout.LayoutParams(dp(50f), dp(230f), Gravity.END or Gravity.CENTER_VERTICAL).apply { rightMargin = dp(8f) })
            addView(jumpBtn, FrameLayout.LayoutParams(dp(40f), dp(40f), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(14f), dp(14f)) })
        }
        root.addView(contentFrame, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        // ---- bottom status strip ----
        statusDot = View(this)
        statusLabel = TextView(this).apply {
            typeface = Ui.figtreeSemibold(this@ConversationActivity)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f); setTextColor(C(R.color.oc_text_tertiary))
            ellipsize = TextUtils.TruncateAt.END; maxLines = 1
        }
        statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22f), dp(10f), dp(22f), dp(16f)); visibility = View.GONE
            addView(statusDot, LinearLayout.LayoutParams(dp(9f), dp(9f)).apply { rightMargin = dp(9f) })
            // No Stop button here: the input bar's Send becomes Stop for the duration of a turn,
            // which also leaves the whole strip for the status text (tool names get long).
            addView(statusLabel, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        root.addView(statusRow)

        // ---- "photo in context" chip: the active vision photo re-attached to follow-ups (✕ clears it) ----
        val chipThumb = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        imageChipThumb = chipThumb
        imageChip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE
            background = Ui.card(this@ConversationActivity, C(R.color.oc_surface), 14f)
            setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
            addView(chipThumb, LinearLayout.LayoutParams(dp(30f), dp(30f)).apply { rightMargin = dp(10f) }
                .also { chipThumb.setOnClickListener { cfg.activeImage(cfg.sessionKey)?.let { p -> Dialogs.image(this@ConversationActivity, p) } } })
            addView(TextView(this@ConversationActivity).apply {
                text = "Photo in context"; typeface = Ui.figtree(this@ConversationActivity)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f); setTextColor(C(R.color.oc_text_secondary))
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(FrameLayout(this@ConversationActivity).apply {
                addView(ImageView(this@ConversationActivity).apply {
                    setImageResource(R.drawable.ic_close); setColorFilter(C(R.color.oc_text_tertiary))
                }, FrameLayout.LayoutParams(dp(15f), dp(15f), Gravity.CENTER))
                isClickable = true; setOnClickListener { clearActiveImage() }
            }, LinearLayout.LayoutParams(dp(34f), dp(34f)))
        }
        root.addView(imageChip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.START; leftMargin = dp(14f); rightMargin = dp(14f); bottomMargin = dp(4f)
        })

        // ---- bottom input bar: text field · send · volume (the mute toggle is in the header) ----
        input = EditText(this).apply {
            background = Ui.card(this@ConversationActivity, C(R.color.oc_surface), 18f)
            setPadding(dp(15f), dp(9f), dp(15f), dp(9f))
            typeface = Ui.figtree(this@ConversationActivity)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(C(R.color.oc_text)); setHintTextColor(C(R.color.oc_text_quaternary))
            hint = "Message…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 1; maxLines = 4
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, id, _ ->
                if (id == EditorInfo.IME_ACTION_SEND) { sendText(); true } else false
            }
        }
        sendBtn = TextView(this).apply {
            gravity = Gravity.CENTER
            typeface = Ui.figtreeSemibold(this@ConversationActivity)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(16f), dp(10f), dp(16f), dp(10f))
            isClickable = true
        }
        updateSendBtn(interruptible = false)
        val inputBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM
            setPadding(dp(14f), dp(6f), dp(14f), dp(12f))
            addView(input, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(sendBtn, LinearLayout.LayoutParams(WRAP_CONTENT, dp(40f)).apply { leftMargin = dp(8f) })
            addView(iconPillBtn(R.drawable.ic_tune) { toggleVolume() },   // volume control, right of Send
                LinearLayout.LayoutParams(dp(42f), dp(40f)).apply { leftMargin = dp(8f) })
        }
        root.addView(inputBar)
        updateMuteIcon()

        setContentView(root)
        seed()
        if (!cfg.isConfigured) openSettings()   // first run: send them to setup
        // Sweep cacheDir for vision JPEGs no thread references any more (cancelled turns, failed sends —
        // Conversation.clear only removes a thread's own). Config isn't reachable from Conversation.kt, so
        // the per-thread active photos are gathered here and passed as the keep-set. Disk IO → off main.
        Thread {
            val keep = HashSet<String>()
            Conversation.list(this).forEach { c -> cfg.activeImage(c.key)?.let { keep.add(it) } }
            cfg.activeImage(cfg.sessionKey)?.let { keep.add(it) }   // the live thread may not be indexed yet
            val n = Conversation.pruneOrphanImages(this, keep)
            if (n > 0) Log.i(TAG, "pruned $n orphaned vision photo(s)")
        }.start()
    }

    private fun openSettings() = startActivity(Intent(this, MainActivity::class.java))

    /**
     * Recolors [healthDot]. On WebSocket the colour is the socket's own state (grey idle, amber
     * connecting-or-pairing, green paired, red auth failure); on HTTP it is one GET /health
     * round-trip. No base URL = nothing to probe (stays grey).
     */
    private fun probeHealth() {
        val url = cfg.baseUrl
        if (url.isBlank()) { healthDot.background = Ui.pill(C(R.color.oc_text_tertiary)); return }
        if (cfg.transport == Config.Transport.WS) {
            healthDot.background = Ui.pill(C(when (wsState) {
                WsClient.State.READY -> R.color.oc_accent
                WsClient.State.CONNECTING, WsClient.State.PAIRING -> R.color.oc_accent_pale
                WsClient.State.AUTH_FAILED -> R.color.oc_accent_deep
                WsClient.State.IDLE -> R.color.oc_text_tertiary
            }))
            return
        }
        GatewayApi.health(url) { ok ->
            if (!isDestroyed) healthDot.background = Ui.pill(C(if (ok) R.color.oc_accent else R.color.oc_accent_deep))
        }
    }

    /** Tapping the dot re-probes on HTTP; on WebSocket it explains what the colour means. */
    private fun onHealthDotTap() {
        if (cfg.transport != Config.Transport.WS) { probeHealth(); return }
        val msg = when (wsState) {
            WsClient.State.READY -> "Paired and connected."
            WsClient.State.CONNECTING -> "Connecting\u2026"
            WsClient.State.PAIRING ->
                (wsDetail ?: cfg.pairingRequestId).ifBlank { null }
                    ?.let { "Approve on the gateway host:\nopenclaw devices approve $it" }
                    ?: "This device needs approval on the gateway host."
            WsClient.State.AUTH_FAILED -> "Auth failed: ${wsDetail ?: "unknown"}. Re-pair in Settings."
            WsClient.State.IDLE -> "Not connected. The socket opens when a turn starts."
        }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    /** Show the jump-to-latest FAB only when there's content below the fold. */
    private fun updateJumpBtn() {
        jumpBtn.visibility = if (scroll.canScrollVertically(1)) View.VISIBLE else View.GONE
    }

    /** A centered, dim time label inserted between messages that are >15 min apart. */
    private fun timeDivider(ts: Long): View {
        val fmt = if (DateUtils.isToday(ts)) "h:mm a" else "EEE, MMM d · h:mm a"
        val s = SimpleDateFormat(fmt, java.util.Locale.getDefault()).format(java.util.Date(ts))
        return TextView(this).apply {
            text = s; gravity = Gravity.CENTER; typeface = Ui.figtree(this@ConversationActivity)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f); setTextColor(C(R.color.oc_text_secondary))
            setPadding(0, dp(14f), 0, dp(4f))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }
    }

    /**
     * The one place the divider rule lives: add a [timeDivider] before a bubble stamped `ts` when it's
     * the first in the list or more than [DIVIDER_GAP_MS] after the previous one, then remember `ts`.
     * Used by seed() (stored timestamps) and by the live path (now), so a long pause mid-session gets
     * its label immediately rather than on the next reseed. Unstamped (ts ≤ 0) bubbles are ignored.
     */
    private fun maybeAddDivider(ts: Long) {
        if (ts <= 0) return
        if (lastBubbleTs == 0L || ts - lastBubbleTs > DIVIDER_GAP_MS) list.addView(timeDivider(ts))
        lastBubbleTs = ts
    }

    // ---- seeding from the persisted thread ----
    private fun seed() {
        list.removeAllViews()
        lastAssistantCard = null
        val msgs = Conversation.all(this, cfg.sessionKey)
        seededCount = msgs.size
        seededScale = cfg.chatTextScale
        lastBubbleTs = 0L
        for (m in msgs) {
            if (m.role == Conversation.ASSISTANT) {
                maybeAddDivider(m.time)
                val card = newAssistantCard()
                m.image?.let { assistantImageView(it) }?.let { card.addView(it) }   // inbound image
                if (m.text.isNotBlank()) card.addView(answerText(m.text))
            } else {
                addUserBubble(m.text, m.image, m.time)   // adds its own divider
            }
        }
        hintView = null
        if (list.childCount == 0) {
            hintView = TextView(this).apply {
                text = "Hold the side key and talk — the conversation stays here."
                typeface = Ui.figtree(this@ConversationActivity)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f); setTextColor(C(R.color.oc_text_quaternary))
                setPadding(dp(6f), dp(30f), dp(6f), 0)
            }
            list.addView(hintView)
        }
        scrollToBottom()
        refreshImageChip()   // reflect the (new/switched) conversation's active photo
    }

    // ---- broadcast state machine ----
    // OpenClaw runs agent tools server-side and streams nothing during the wait, so the status strip
    // escalates by elapsed time to keep a long, silent turn legible (there are no tool events to show).
    private var thinkStart = 0L
    /**
     * Live tool activity for this turn, parsed out of the THINKING status extra ("🔧  <title>").
     * The elapsed-time ladder below yields to it: over the socket that ladder is a fallback, not the
     * main event, and letting the ticker keep overwriting would erase every real tool line.
     */
    private var currentTool: String? = null
    private val thinkTick = object : Runnable {
        override fun run() {
            val sec = (SystemClock.elapsedRealtime() - thinkStart) / 1000
            val tool = currentTool
            // A real tool name always wins. The time-based wording only exists because the HTTP
            // transport streams no tool activity at all, so elapsed time is the only honest signal
            // there; on the socket it is just the gap before the first tool event lands.
            val label = when {
                tool != null -> "🔧  $tool"
                sec < 4  -> "Thinking…"
                sec < 10 -> "Working…"
                sec < 25 -> "Still working…"
                sec < 45 -> "Running a longer task…"
                else     -> "Still on it…"
            }
            setStatus(C(R.color.oc_accent_light), "$label  %d:%02d".format(sec / 60, sec % 60), stop = true)
            statusLabel.postDelayed(this, 500)
        }
    }

    /**
     * Shows live tool activity. During THINKING the ticker picks [currentTool] up on its next tick;
     * once the reply is streaming (SPEAKING) there is no ticker, so paint it directly — a tool called
     * mid-reply is exactly the case the phase-based path used to lose.
     */
    private fun showTool(tool: String?) {
        currentTool = tool?.trim()?.ifBlank { null }
        if (!turnActive) return
        when (currentPhase) {
            "THINKING" -> {}   // thinkTick repaints within 500ms
            "SPEAKING" -> setStatus(C(R.color.oc_accent_light),
                currentTool?.let { "🔧  $it" } ?: "Speaking…", stop = true)
        }
    }

    private fun onState(phase: String, status: String, body: String, recap: String) {
        currentPhase = phase
        if (phase != "THINKING") { statusLabel.removeCallbacks(thinkTick); currentTool = null }
        when (phase) {
            "LISTENING" -> setStatus(C(R.color.oc_accent_light), if (body.isNotBlank()) "🎙  ${unquote(body)}" else "Listening…", stop = false)
            "THINKING" -> {
                if (!turnActive) { turnActive = true; userBubbleAdded = false; clearPlaceholderIfAny(); thinkStart = SystemClock.elapsedRealtime() }
                // The service reports tool activity by prefixing the status with the wrench; an empty
                // status (or a seq gap) clears it rather than leaving a stale tool on screen.
                currentTool = status.takeIf { it.startsWith("🔧") }?.removePrefix("🔧")?.trim()?.ifBlank { null }
                // The transcript arrives in `body` on THINKING (e.g. "“hello”"); add it once, above the answer.
                ensureUserBubble(body)
                if (userBubbleAdded && pendingCard == null) {
                    pendingCard = thinkingBubble(); pendingText = null   // small bubble, just the dots
                }
                statusLabel.removeCallbacks(thinkTick); statusLabel.post(thinkTick)  // single ticker instance
            }
            "SPEAKING" -> {
                // Adopt a turn we joined mid-stream (page opened after THINKING) so it renders live —
                // recap is the question source, and the broadcast carries the vision photo via userImg.
                if (!turnActive) { turnActive = true; userBubbleAdded = false; clearPlaceholderIfAny() }
                ensureUserBubble(recap); showAssistantText(body)
                setStatus(C(R.color.oc_accent_light), "Speaking…", stop = true)
            }
            "READ" -> {
                if (turnActive) { ensureUserBubble(recap); showAssistantText(body); finishTurn() }
                else if (Conversation.all(this, cfg.sessionKey).size != seededCount) seed()  // missed it live → re-seed from store
                clearStatus()
            }
            "MSG" -> {
                if (turnActive) { removePending(); turnActive = false }
                if (status.isNotBlank()) setStatus(C(R.color.oc_accent_deep), status, stop = false)
                statusRow.postDelayed(clearStatusLater, 2200)
            }
        }
        scrollToBottom()
    }

    /** Interrupt the current turn. Thinking → abort the query (real cancel); Speaking → stop audio, keep text. */
    private fun interruptTurn() {
        when (currentPhase) {
            "THINKING" -> {
                send(PttService.ACTION_CANCEL)
                removePending(); turnActive = false; userBubbleAdded = false
                currentPhase = ""; clearStatus()
            }
            "SPEAKING" -> send(PttService.ACTION_MUTE)  // keeps the text; the READ broadcast finalizes the bubble
        }
    }

    /** Add this turn's question bubble exactly once, from whichever source first carries it. */
    private fun ensureUserBubble(source: String) {
        if (userBubbleAdded) return
        val q = unquote(source)
        if (q.isNotEmpty() || pendingUserImage != null) { addUserBubble(q, pendingUserImage); userBubbleAdded = true }
    }

    private fun unquote(s: String) = s.trim().trim('“', '”', '"').trim()

    /** A turn was canceled/aborted (done=true): clear the live indicators but keep the page open. */
    private fun onTurnAborted() {
        if (turnActive) { removePending(); turnActive = false; userBubbleAdded = false }
        currentPhase = ""
        clearStatus()
    }

    /** Convert the pending "thinking" bubble to a text bubble (or update it) with the streamed text. */
    private fun showAssistantText(text: String) {
        if (pendingText == null) {
            cancelThinking()
            pendingCard?.let { list.removeView(it) }        // drop the tight dots bubble…
            val card = newAssistantCard()                   // …and give the answer a full-width card
            pendingCard = card
            pendingText = answerText(text).also { card.addView(it) }
        } else {
            pendingText!!.text = text
        }
    }

    private fun finishTurn() {
        cancelThinking()
        turnActive = false; pendingCard = null; pendingText = null
        lastBubbleTs = System.currentTimeMillis()   // the answer bubble is the newest; matches the ts the store just gave it
        refreshImageChip()   // a foreground vision turn just set the active photo
    }

    private fun removePending() {
        cancelThinking()
        pendingCard?.let { list.removeView(it) }
        pendingCard = null; pendingText = null
    }

    /** Long-press your question → resend it (or edit a mis-transcribed one first). Reuses the text path. */
    private fun editAndResend(text: String) {
        Dialogs.menu(this, null, listOf(
            Dialogs.Item("Edit & resend") {
                Dialogs.input(this, "Edit & resend", text, password = false) { t ->
                    if (t.isNotBlank()) startService(Intent(this, PttService::class.java)
                        .setAction(PttService.ACTION_SEND_TEXT).putExtra("text", t.trim()))
                }
            },
            Dialogs.Item("Resend") {
                startService(Intent(this, PttService::class.java)
                    .setAction(PttService.ACTION_SEND_TEXT).putExtra("text", text))
            },
        ), closeLabel = null)
    }

    /** Remove the empty-state hint before the first turn. */
    private fun clearPlaceholderIfAny() {
        hintView?.let { list.removeView(it); hintView = null }
    }

    // ---- bubbles ----
    /** `ts` = the message's stored timestamp when seeding; defaults to now for a live turn. */
    private fun addUserBubble(text: String, image: String? = null, ts: Long = System.currentTimeMillis()) {
        val tv = if (text.isBlank()) null else TextView(this).apply {
            this.text = text; typeface = Ui.figtree(this@ConversationActivity)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f * cfg.chatTextScale); setTextColor(C(R.color.oc_transcript))
            setLineSpacing(0f, 1.35f); maxWidth = bubbleMaxWidth
            background = Ui.card(this@ConversationActivity, C(R.color.oc_accent_dark), 14f)
            setPadding(dp(14f), dp(11f), dp(14f), dp(11f))
            isLongClickable = true; setOnLongClickListener { editAndResend(text); true }   // fix a mis-heard question
        }
        val lp = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.END; topMargin = dp(8f); bottomMargin = dp(2f); leftMargin = dp(40f)
        }
        val photo = image?.let { userImageView(it) }
        if (tv == null && photo == null) return   // nothing to show (photo file gone, no text) → no divider either
        maybeAddDivider(ts)
        if (photo == null) { tv?.let { list.addView(it, lp) }; return }
        // Photo (vision turn) above the transcript, both right-aligned in a column.
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.END }
        col.addView(photo)
        if (tv != null) col.addView(tv, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.END; topMargin = dp(4f)
        })
        list.addView(col, lp)
    }

    /** A framed, tap-to-enlarge thumbnail for a local image path (null if the file is gone). */
    private fun userImageView(path: String): ImageView? {
        val bmp = thumbFor(path) ?: return null
        return ImageView(this).apply {
            setImageBitmap(bmp)
            adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER
            maxWidth = bubbleMaxWidth; maxHeight = dp(300f)
            background = Ui.card(this@ConversationActivity, C(R.color.oc_accent_dark), 12f)
            val p = dp(3f); setPadding(p, p, p, p)
            setOnClickListener { Dialogs.image(this@ConversationActivity, path) }
        }
    }

    /** Framed, tap-to-enlarge image for an assistant bubble (inbound image); null if the file is gone. */
    private fun assistantImageView(path: String): ImageView? {
        val bmp = thumbFor(path) ?: return null
        return ImageView(this).apply {
            setImageBitmap(bmp)
            adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER
            maxWidth = bubbleMaxWidth; maxHeight = dp(300f)
            setOnClickListener { Dialogs.image(this@ConversationActivity, path) }
        }
    }

    /** Show/hide the "photo in context" chip for the current conversation's active vision photo. */
    private fun refreshImageChip() {
        val path = cfg.activeImage(cfg.sessionKey)?.takeIf { java.io.File(it).exists() }
        if (path == null) { imageChip.visibility = View.GONE; return }
        imageChipThumb.setImageBitmap(thumbFor(path))   // same cached bubble thumb (the chip is 30dp; no second decode)
        imageChip.visibility = View.VISIBLE
    }

    /** Drop the active photo so follow-ups stop carrying it (without starting a new chat). */
    private fun clearActiveImage() {
        cfg.setActiveImage(cfg.sessionKey, null)
        refreshImageChip()
        Toast.makeText(this, "Photo cleared from context", Toast.LENGTH_SHORT).show()
    }

    /**
     * The bubble thumbnail for a local image path, from [thumbCache] or decoded on a miss; null if the
     * file is missing/unreadable. Decoded to at most [bubbleMaxWidth] px on the long side (the widest a
     * bubble can render it anyway) via inSampleSize, and as RGB_565 — these are photos with no alpha, so
     * half the bytes of ARGB_8888. A 1024px capture used to cost ~4 MB; this is ~300 KB on the R1.
     * Tap-to-enlarge (Dialogs.image) decodes its own full-size copy and doesn't go through here.
     */
    private fun thumbFor(path: String): Bitmap? {
        val f = java.io.File(path)
        if (!f.exists()) return null
        val key = "$path@${f.lastModified()}"
        thumbCache.get(key)?.let { return it }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null   // not an image / truncated file
        var s = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / s > bubbleMaxWidth) s *= 2
        val bmp = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply {
            inSampleSize = s; inPreferredConfig = Bitmap.Config.RGB_565
        }) ?: return null
        thumbCache.put(key, bmp)
        return bmp
    }

    private fun newAssistantCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.card(this@ConversationActivity, C(R.color.oc_surface), 14f)
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
        }
        list.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            gravity = Gravity.START; topMargin = dp(8f); bottomMargin = dp(2f); rightMargin = dp(14f)  // wider = more response
        })
        lastAssistantCard = card
        return card
    }

    /**
     * Appends a reply that arrived on its own, minutes after the turn that asked for it.
     *
     * It gets a normal assistant card — and becomes the newest one, so the picture that follows it
     * hangs on the right bubble. The store already has it; this only saves a reseed.
     */
    private fun addLateReply(text: String) {
        if (turnActive) return              // a new turn is streaming; its own card owns the page
        clearPlaceholderIfAny()
        maybeAddDivider(System.currentTimeMillis())
        newAssistantCard().addView(answerText(text))
        scrollToBottom()
    }

    /**
     * Shows a picture the agent generated, on the reply it belongs to.
     *
     * It arrives once the turn is over, so there is no pending card left to grow — it goes on the
     * newest assistant card instead, above the text, exactly where [seed] puts it on the next open.
     * If that card is gone (page reseeded, thread switched) the store already has it and the next
     * seed will draw it, so dropping it here is harmless.
     */
    private fun attachInboundImage(path: String) {
        val card = lastAssistantCard ?: return
        if (card.parent == null) { lastAssistantCard = null; return }
        val view = assistantImageView(path) ?: return
        card.addView(view, 0)
        scrollToBottom()
    }

    /** A tight, wrap-content bubble that holds just the animated dots while the agent works. */
    private fun thinkingBubble(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.card(this@ConversationActivity, C(R.color.oc_surface), 14f)
            setPadding(dp(15f), dp(11f), dp(15f), dp(11f))
            addView(dotsRow())
        }
        list.addView(card, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.START; topMargin = dp(8f); bottomMargin = dp(2f)
        })
        return card
    }

    private fun answerText(text: String) = TextView(this).apply {
        autoLinkMask = Linkify.WEB_URLS   // detect URLs; re-applies on every setText (streaming)
        setLinkTextColor(C(R.color.oc_accent_light))
        this.text = text; typeface = Ui.figtree(this@ConversationActivity)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f * cfg.chatTextScale); setTextColor(C(R.color.oc_text_bright))
        setLineSpacing(0f, 1.4f)
        movementMethod = LinkMovementMethod.getInstance()   // makes links tappable
        isLongClickable = true
        setOnLongClickListener { showAnswerMenu(this.text.toString()); true }   // Copy / Play again
    }

    /** Long-press an answer → copy it to the clipboard or replay it aloud. */
    private fun showAnswerMenu(text: String) {
        if (text.isBlank()) return
        Dialogs.menu(this, null, listOf(
            Dialogs.Item("Copy") {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("openclaw", text))
                Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
            },
            Dialogs.Item("Play") {
                startService(Intent(this, PttService::class.java)
                    .setAction(PttService.ACTION_SPEAK_TEXT).putExtra("text", text))
            },
            Dialogs.Item("Retry") { send(PttService.ACTION_RETRY) },   // re-ask the last question
        ), closeLabel = null)
    }

    private fun dotsRow(): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        for (i in 0..2) {
            val d = View(this).apply { background = Ui.pill(C(R.color.oc_accent)) }
            row.addView(d, LinearLayout.LayoutParams(dp(9f), dp(9f)).apply { rightMargin = if (i < 2) dp(8f) else 0 })
            ValueAnimator.ofFloat(0.25f, 1f).apply {
                duration = 1100; startDelay = i * 180L; repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE; addUpdateListener { d.alpha = it.animatedValue as Float }
                thinkingAnims.add(this); start()
            }
        }
        return row
    }

    private fun cancelThinking() {
        thinkingAnims.forEach { it.cancel() }; thinkingAnims.clear()
    }

    // ---- status strip ----
    /**
     * The input bar's one button: **Send** normally, **Stop** while a turn can be interrupted.
     * Filled accent for the primary action, outlined for the interrupt, so the two never look alike.
     * Driven from [setStatus]'s `stop` flag, which is already the single source of truth for
     * "this turn is interruptible".
     */
    private fun updateSendBtn(interruptible: Boolean) {
        if (!::sendBtn.isInitialized) return
        if (interruptible) {
            sendBtn.text = "Stop"
            sendBtn.setTextColor(C(R.color.oc_accent_light))
            sendBtn.background = Ui.pillStroke(this, C(R.color.oc_stroke))
            sendBtn.setOnClickListener { interruptTurn() }
        } else {
            sendBtn.text = "Send"
            sendBtn.setTextColor(C(R.color.oc_on_accent))
            sendBtn.background = Ui.pill(C(R.color.oc_accent))
            sendBtn.setOnClickListener { sendText() }
        }
    }

    private fun setStatus(dot: Int, text: String, stop: Boolean) {
        statusRow.removeCallbacks(clearStatusLater)   // a stale MSG auto-clear must not hide this newer status
        statusRow.visibility = View.VISIBLE
        statusDot.background = Ui.pill(dot)
        statusLabel.text = text
        updateSendBtn(interruptible = stop)
    }
    private fun clearStatus() {
        statusLabel.removeCallbacks(thinkTick); statusRow.visibility = View.GONE; currentPhase = ""
        updateSendBtn(interruptible = false)
    }

    /** Newest assistant card, so a late-arriving picture can be hung on the right reply. */
    private var lastAssistantCard: LinearLayout? = null

    private fun scrollToBottom() = scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }

    /**
     * Repurpose the R1 scroll wheel inside ClawPTT. A Magisk keylayout overlay remaps the wheel
     * (och1970_holl_key) to VOLUME_UP/DOWN system-wide — that replaces the Keymapper background
     * service. Here we catch those keys and scroll the conversation instead, consuming them so the
     * system volume never moves; volume in-app is the on-screen slider. Wheel = scroll, everywhere
     * else = volume, with nothing running in the background.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    val up = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP
                    if (volWrap.visibility == View.VISIBLE) {
                        // Wheel drives the volume slider — always normal direction (up = louder).
                        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        val next = (audio.getStreamVolume(AudioManager.STREAM_MUSIC) + if (up) 1 else -1).coerceIn(0, max)
                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0); volSlider.progress = next
                        volWrap.removeCallbacks(hideVol); volWrap.postDelayed(hideVol, 2000)   // keep it up while adjusting
                    } else {
                        // Wheel scrolls the page — honor the natural-scrolling setting.
                        val d = dp(96f)
                        scroll.smoothScrollBy(0, (if (up) -d else d).let { if (cfg.naturalScroll) -it else it })
                    }
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // ---- actions ----
    private fun newChat() {
        cfg.newConversation()            // mint a new session key; old threads stay resumable
        send(PttService.ACTION_RESET)
        cancelThinking()
        turnActive = false; userBubbleAdded = false; pendingCard = null; pendingText = null
        clearStatus()
        seed()
        Toast.makeText(this, "Started a fresh conversation", Toast.LENGTH_SHORT).show()
    }

    /** Switch to (resume) a stored thread by pointing the active session key at it and reseeding. */
    private fun switchTo(key: String) {
        cfg.sessionKey = key
        send(PttService.ACTION_RESET)
        cancelThinking()
        turnActive = false; userBubbleAdded = false; pendingCard = null; pendingText = null
        clearStatus()
        seed()
    }

    /** Conversation switcher: tap a thread to resume it (or New chat); long-press a thread to delete. */
    private fun pickConversations() {
        val items = ArrayList<Dialogs.Item>()
        items.add(Dialogs.Item("＋  New chat") { newChat() })
        Conversation.list(this).forEach { c ->
            val active = c.key == cfg.sessionKey
            items.add(Dialogs.Item((if (active) "•  " else "     ") + c.title, marked = active,
                onLong = { conversationActions(c) }) { switchTo(c.key) })
        }
        Dialogs.menu(this, "Conversations", items, closeLabel = "Close")
    }

    /** Long-press a thread → rename or delete it. */
    private fun conversationActions(c: Conversation.Conv) {
        Dialogs.menu(this, c.title, listOf(
            Dialogs.Item("Rename") { renameConversation(c) },
            Dialogs.Item("Delete") { confirmDeleteConversation(c) },
        ))
    }

    private fun renameConversation(c: Conversation.Conv) {
        Dialogs.input(this, "Rename conversation", c.title, password = false) { name ->
            val t = name.trim()
            if (t.isNotEmpty()) { Conversation.rename(this, c.key, t); Toast.makeText(this, "Renamed", Toast.LENGTH_SHORT).show() }
            pickConversations()   // reopen the list so the new title shows
        }
    }

    private fun confirmDeleteConversation(c: Conversation.Conv) {
        Dialogs.confirm(this, "Delete conversation?",
            "“${c.title}” will be removed from this device. The gateway keeps its own copy and archives idle sessions on its own.",
            "Delete") {
            val wasActive = c.key == cfg.sessionKey
            Conversation.clear(this, c.key)
            cfg.setActiveImage(c.key, null)   // the thread's photo pref would otherwise outlive it (and its file)
            if (wasActive) newChat() else Toast.makeText(this, "Deleted", Toast.LENGTH_SHORT).show()
        }
    }

    private fun iconPillBtn(res: Int, onClick: () -> Unit) = FrameLayout(this).apply {
        background = Ui.pillStroke(this@ConversationActivity, C(R.color.oc_stroke))
        addView(ImageView(this@ConversationActivity).apply {
            setImageResource(res); setColorFilter(C(R.color.oc_accent_light))
        }, FrameLayout.LayoutParams(dp(18f), dp(18f), Gravity.CENTER))
        isClickable = true; setOnClickListener { onClick() }
    }

    /** Toggle the media-volume slider (the R1 wheel scrolls in-app, so this is the manual control). */
    private fun toggleVolume() {
        if (volWrap.visibility == View.GONE) {
            volSlider.progress = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            volWrap.visibility = View.VISIBLE
            volWrap.removeCallbacks(hideVol); volWrap.postDelayed(hideVol, 2000)   // auto-hide when idle
        } else hideVolumeColumn()
    }

    // Overlay — showing/hiding it doesn't reflow the list, so the thread stays put; just flip visibility.
    private fun hideVolumeColumn() {
        volWrap.removeCallbacks(hideVol); volWrap.visibility = View.GONE
    }

    private fun send(action: String) = startService(Intent(this, PttService::class.java).setAction(action))

    /** Send the typed message as a turn (no STT); the reply streams back like a voice turn. */
    private fun sendText() {
        // The button is "Stop" mid-turn, but the keyboard's own send action can still fire; the
        // service only accepts a typed turn while idle, so this would otherwise vanish silently.
        if (turnActive) { Toast.makeText(this, "Finish or stop the current turn first", Toast.LENGTH_SHORT).show(); return }
        val t = input.text?.toString()?.trim().orEmpty()
        if (t.isEmpty()) return
        startService(Intent(this, PttService::class.java).setAction(PttService.ACTION_SEND_TEXT).putExtra("text", t))
        input.setText("")
    }

    /** Toggle the shared "Speak replies aloud" setting; mute = text-only replies. */
    private fun toggleMute() {
        cfg.speakAloud = !cfg.speakAloud
        updateMuteIcon()
        Toast.makeText(this, if (cfg.speakAloud) "Speaking replies aloud" else "Muted — text only", Toast.LENGTH_SHORT).show()
    }

    private fun updateMuteIcon() {
        muteIcon.setImageResource(if (cfg.speakAloud) R.drawable.ic_volume else R.drawable.ic_volume_off)
        muteIcon.setColorFilter(C(if (cfg.speakAloud) R.color.oc_accent_light else R.color.oc_text_tertiary))
    }

    override fun onResume() {
        super.onResume()
        val f = IntentFilter(PttService.ACTION_STATE).apply {
            addAction(PttService.ACTION_TOOL); addAction(PttService.ACTION_IMAGE)
            addAction(PttService.ACTION_LATE_REPLY)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(receiver, f)
        val wf = IntentFilter(PttService.ACTION_WS_STATE)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(wsReceiver, wf, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(wsReceiver, wf)
        send(PttService.ACTION_ATTACH)   // suppress the pop-up panel while this page is up
        updateMuteIcon()                 // reflect the setting if it changed elsewhere
        // Catch up on any turns that completed while this page was backgrounded (done via the panel) —
        // those miss the live THINKING broadcast, so re-seed from the store when the thread has grown.
        // Also re-seed when the chat text size was changed in Settings: bubbles bake the scale in at
        // creation, so the only way to apply it to existing ones is to rebuild them.
        if (!turnActive && (Conversation.all(this, cfg.sessionKey).size != seededCount || cfg.chatTextScale != seededScale)) seed()
        refreshImageChip()   // a vision turn (via the panel) may have set/updated the active photo
        healthDot.removeCallbacks(healthTick); healthDot.post(healthTick)   // probe now, then every minute while resumed
    }

    override fun onPause() {
        super.onPause()
        send(PttService.ACTION_DETACH)
        runCatching { unregisterReceiver(receiver) }
        runCatching { unregisterReceiver(wsReceiver) }
        statusLabel.removeCallbacks(thinkTick)   // stop the self-reposting ticker; a turn ending in MSG while away would leave it running forever
        healthDot.removeCallbacks(healthTick)
    }

    override fun onDestroy() {
        super.onDestroy(); cancelThinking()
        statusLabel.removeCallbacks(thinkTick); statusRow.removeCallbacks(clearStatusLater)
        runCatching { unregisterReceiver(screenOffReceiver) }
    }
}
