package com.clawptt

import android.animation.ValueAnimator
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.AudioManager
import android.media.ImageReader
import android.graphics.ImageFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.text.util.Linkify
import android.util.Log
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executor

/**
 * openclaw PTT panel. Show-when-locked, keep-screen-on. Status / center / action skeleton.
 * Speaking and Response are one scrollable answer screen (status + button flip).
 */
class PttActivity : Activity() {

    private val C = { id: Int -> Ui.col(this, id) }
    private fun dp(v: Float) = Ui.dp(this, v)
    private fun dpf(v: Float) = Ui.dpf(this, v)
    private val bump = 2f   // global type size bump (sp)
    private val cfg by lazy { Config(this) }

    private lateinit var root: LinearLayout
    private lateinit var statusRow: LinearLayout
    private lateinit var statusDot: View
    private lateinit var statusLabel: TextView
    private lateinit var statusTimer: TextView
    private lateinit var cancelBtn: View        // circular X, top-right on the Thinking screen
    private lateinit var chatBtn: View          // circular chat bubble next to it (hand off to chat page)
    private lateinit var muteBtn: View          // circular speaker toggle on the Thinking screen (speak-aloud)
    private lateinit var muteBtnIcon: ImageView
    private lateinit var center: FrameLayout
    private lateinit var actions: LinearLayout
    private lateinit var mascot: ImageView
    private lateinit var glow: View
    private lateinit var audio: AudioManager
    private lateinit var volSlider: SeekBar
    private lateinit var volWrap: View          // vertical volume column shown to the right of the answer
    private var volShown = false                // whether the volume column is up (answer screen only)
    private var answerRowRef: LinearLayout? = null   // the answer's horizontal row, so we can add/remove the volume column live
    private val hideVol = Runnable { if (volShown) { volShown = false; detach(volWrap) } }   // auto-hide, no re-render
    private var answerScroll: ScrollView? = null   // set on the answer screen so the wheel scrolls it

    // ---- Vision mode camera (only alive during a VISION turn) ----
    // visionPreview outlives the camera: closeVisionCamera() (onPause, after a still) leaves it in place so
    // onResume can reopen onto the same TextureView; only render() drops it, when the VISION screen is torn down.
    private var visionPreview: TextureView? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var camThread: HandlerThread? = null
    @Volatile private var camHandler: Handler? = null   // read on the camera thread (callback guards), written on main
    // Open-generation counter: bumped by every closeVisionCamera(), captured when openCamera() is issued and
    // re-checked in onOpened/onConfigured — a device/session that lands AFTER the close that outran it is
    // closed on the spot instead of being stored (and leaked) into a state that has already been torn down.
    @Volatile private var camGen = 0
    private var previewSurface: Surface? = null
    private var previewSize = Size(1280, 960)
    private var jpegSize = Size(1280, 960)
    @Volatile private var sessionReady = false      // written on the camera thread, read on main
    @Volatile private var pendingCaptureTurn = -1   // capture requested before the session was ready
    private var captureTurn = 0
    @Volatile private var visionCapturing = false   // still-capture in flight → don't tear the camera down

    private val ui = Handler(Looper.getMainLooper())
    private var breathe: ValueAnimator? = null
    private val liveAnims = ArrayList<ValueAnimator>()   // infinite waveform/dots animators → cancelled on every render
    private var listenStart = 0L
    private val timerTick = object : Runnable {
        override fun run() {
            val s = (SystemClock.elapsedRealtime() - listenStart) / 1000
            statusTimer.text = "%d:%02d".format(s / 60, s % 60)
            ui.postDelayed(this, 500)
        }
    }
    private var thinkStart = 0L
    private var renderedPhase = ""
    private var thinkSub: TextView? = null      // the line under the dots on the Thinking screen
    private var toolLine: TextView? = null      // the same activity, on the answer screen
    private var currentTool: String? = null     // set only if the gateway ever streams a tool name
    private val thinkTick = object : Runnable {  // elapsed counter + staged progress while the agent works
        override fun run() {
            val s = (SystemClock.elapsedRealtime() - thinkStart) / 1000
            statusTimer.text = "%d:%02d".format(s / 60, s % 60)
            updateThinkSub(s)
            ui.postDelayed(this, 500)
        }
    }

    // A real tool name always wins. The escalating wording below is the fallback for the HTTP
    // transport, which streams no tool activity at all (agent tools run server-side and emit nothing
    // on that ingress), leaving elapsed time as the only honest signal. Over the WebSocket the
    // gateway does send tool events, so this ladder is just the gap before the first one arrives.
    /**
     * Live tool activity on the answer screen.
     *
     * The Thinking screen shows this through [thinkSub], but that screen is gone by the time most
     * tools run: the phase flips to "speaking" on the reply's first token, and with commentary
     * hidden that is the opening "on it, let me look" — so the entire search happens here. Without
     * this line the device looks idle for the whole of it.
     */
    private fun updateToolLine() {
        val v = toolLine ?: return
        val tool = currentTool
        v.text = tool?.let { "🔧  $it" }.orEmpty()
        v.visibility = if (tool == null) View.GONE else View.VISIBLE
    }

    private fun updateThinkSub(sec: Long) {
        val sub = thinkSub ?: return
        val tool = currentTool
        val (text, accent) = when {
            tool != null -> tool to true
            sec < 4L     -> "Sent to openclaw" to false
            sec < 10L    -> "Working…" to false
            sec < 25L    -> "Still working…" to false
            sec < 45L    -> "Running a longer task…" to false
            else         -> "Still on it — hang tight…" to false
        }
        sub.text = text
        sub.setTextColor(C(if (accent) R.color.oc_accent_light else R.color.oc_text_secondary))
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            if (i?.getBooleanExtra("done", false) == true) { finish(); return }
            // Live tool activity, on its own action so it can land mid-reply without re-rendering.
            if (i?.action == PttService.ACTION_TOOL) {
                currentTool = i.getStringExtra("tool")?.trim()?.ifBlank { null }
                updateThinkSub((SystemClock.elapsedRealtime() - thinkStart) / 1000)
                updateToolLine()
                return
            }
            // Vision: the service asks us to snap the still on button-release, without re-rendering
            // (which would tear down the open camera before we can capture).
            if (i?.getBooleanExtra("visionCapture", false) == true) { captureStill(i.getIntExtra("turn", 0)); return }
            render(i?.getStringExtra("phase") ?: "LISTENING",
                i?.getStringExtra("status") ?: "", i?.getStringExtra("body") ?: "",
                i?.getStringExtra("recap") ?: "")
        }
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28f), dp(26f), dp(28f), dp(28f))
            clipChildren = false
        }
        statusDot = View(this)
        statusLabel = TextView(this).apply {
            typeface = Ui.figtreeSemibold(this@PttActivity)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f + bump); letterSpacing = 0.14f; isAllCaps = true
        }
        statusTimer = TextView(this).apply {
            typeface = Typeface.MONOSPACE; setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f + bump)
            setTextColor(C(R.color.oc_sage_dim)); gravity = Gravity.END; visibility = View.GONE
        }
        chatBtn = circleIconBtn(R.drawable.ic_chat, C(R.color.oc_accent_light)) {
            startActivity(Intent(this, ConversationActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))   // continue in the chat page (its own task)
            finish()
        }.apply { visibility = View.GONE }
        cancelBtn = circleIconBtn(R.drawable.ic_close, C(R.color.oc_text_secondary)) {
            send(PttService.ACTION_CANCEL); finish()
        }.apply { visibility = View.GONE }
        // Speaker toggle: flips "Speak replies aloud" so you can mute the incoming reply mid-think.
        muteBtnIcon = ImageView(this)
        muteBtn = FrameLayout(this).apply {
            background = Ui.pillStroke(this@PttActivity, C(R.color.oc_stroke))
            addView(muteBtnIcon, FrameLayout.LayoutParams(dp(16f), dp(16f), Gravity.CENTER))
            isClickable = true
            setOnClickListener {
                cfg.speakAloud = !cfg.speakAloud; updateMuteBtnIcon()
                Toast.makeText(this@PttActivity, if (cfg.speakAloud) "Speaking replies aloud" else "Muted — text only", Toast.LENGTH_SHORT).show()
            }
            visibility = View.GONE
        }
        statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(statusDot, LinearLayout.LayoutParams(dp(9f), dp(9f)).apply { rightMargin = dp(9f) })
            addView(statusLabel)
            addView(statusTimer, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(muteBtn, LinearLayout.LayoutParams(dp(32f), dp(32f)).apply { leftMargin = dp(8f) })
            addView(chatBtn, LinearLayout.LayoutParams(dp(32f), dp(32f)).apply { leftMargin = dp(8f) })
            addView(cancelBtn, LinearLayout.LayoutParams(dp(32f), dp(32f)).apply { leftMargin = dp(8f) })
        }
        center = FrameLayout(this).apply { clipChildren = false }
        actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }

        glow = View(this)
        mascot = ImageView(this).apply { setImageResource(R.drawable.mascot); scaleType = ImageView.ScaleType.FIT_CENTER }

        // Vertical, wheel-driven volume slider — placed to the right of the answer when shown (below).
        audio = getSystemService(AudioManager::class.java)
        volSlider = SeekBar(this).apply {
            max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            progress = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            val tint = ColorStateList.valueOf(C(R.color.oc_accent))
            progressTintList = tint; thumbTintList = tint
            rotation = 270f   // vertical: bottom = min, top = max
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    if (fromUser) audio.setStreamVolume(AudioManager.STREAM_MUSIC, p, 0)
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
        }
        volWrap = FrameLayout(this).apply {
            clipChildren = false; clipToPadding = false
            background = Ui.card(this@PttActivity, C(R.color.oc_surface), 22f)
            addView(volSlider, FrameLayout.LayoutParams(dp(190f), WRAP_CONTENT, Gravity.CENTER))
        }

        root.addView(statusRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(center, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        root.addView(actions, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14f) })
        setContentView(root)

        render(intent?.getStringExtra("phase") ?: "IDLE",
            intent?.getStringExtra("status") ?: "", intent?.getStringExtra("body") ?: "",
            intent?.getStringExtra("recap") ?: "")
    }

    private fun render(phase: String, status: String, body: String, recap: String) {
        // Re-entering VISION while it's already showing (e.g. a duplicate intent + broadcast) must NOT
        // rebuild the preview / reopen the camera.
        if (phase == "VISION" && renderedPhase == "VISION" && visionPreview != null) return
        stopBreathe(); liveAnims.forEach { it.cancel() }; liveAnims.clear()
        ui.removeCallbacks(timerTick); ui.removeCallbacks(thinkTick)
        statusTimer.visibility = View.GONE; cancelBtn.visibility = View.GONE; chatBtn.visibility = View.GONE; muteBtn.visibility = View.GONE
        if (renderedPhase == "VISION" && phase != "VISION") {
            if (!visionCapturing) closeVisionCamera()   // leaving vision → release the camera (unless a shot is mid-flight)
            visionPreview = null   // the TextureView goes with removeAllViews() below — this is the ONLY place the ref is dropped
        }
        // These point into `center`, which is about to be emptied. Dropping them here stops tool
        // updates writing into a detached view — the reason activity vanished once the reply began.
        thinkSub = null; toolLine = null
        if (phase != "THINKING" && phase != "SPEAKING") currentTool = null   // turn over: no stale tool
        center.removeAllViews(); actions.removeAllViews(); detach(mascot); detach(glow)
        if (phase != "SPEAKING" && phase != "READ") { volShown = false; detach(volWrap); ui.removeCallbacks(hideVol); answerRowRef = null; answerScroll = null }   // answer-only
        when (phase) {
            "VISION" -> renderVision(body)
            "LISTENING" -> renderListening(body)
            "THINKING" -> {
                if (renderedPhase != "THINKING") thinkStart = SystemClock.elapsedRealtime()  // keep counting across tool updates
                currentTool = status.takeIf { it.startsWith("🔧") }?.removePrefix("🔧")?.trim()
                renderThinking(body)
            }
            "SPEAKING" -> renderAnswer(true, body, recap)
            "READ" -> renderAnswer(false, body, recap)
            "MSG" -> renderMessage(status.ifBlank { body })
            else -> renderIdle()
        }
        renderedPhase = phase
    }

    private fun renderIdle() {
        root.background = Ui.bgGradient(C(R.color.oc_bg_grad_top), C(R.color.oc_bg_grad_bottom))
        setStatus(C(R.color.oc_accent_light), "openclaw ready", C(R.color.oc_text_secondary))
        val block = orbBlock(178, 210, glowCol(R.color.oc_accent, 0.30f), 0.90f, 1f)
        block.addView(spacer(20)); block.addView(display("Hold to talk", C(R.color.oc_accent_pale), 20f))
        block.addView(spacer(10))
        block.addView(bodyText("Press and hold the side key, then speak", C(R.color.oc_text_tertiary), 10.5f, 300, 3))
        visionChip()?.let { block.addView(spacer(16)); block.addView(it) }   // active photo → shown; ✕ clears
        center.addView(block, centerParams())
        startBreathe(2600)
        actions.addView(pill("PTT · side key", C(R.color.oc_text_secondary), C(R.color.oc_stroke)) {}.apply { isClickable = false }, wrapCenter())   // badge, not a button
    }

    private fun renderListening(partial: String) {
        root.background = Ui.bgGradient(C(R.color.oc_bg_listen_top), C(R.color.oc_bg_listen_mid))
        setStatus(C(R.color.oc_accent_pale), "listening", C(R.color.oc_accent_light))
        statusTimer.setTextColor(C(R.color.oc_sage_dim))   // explicit: renderThinking recolours it and nothing else restores it
        listenStart = SystemClock.elapsedRealtime(); statusTimer.visibility = View.VISIBLE; ui.post(timerTick)
        val block = orbBlock(146, 178, glowCol(R.color.oc_accent, 0.32f), 1f, 1f)
        block.addView(spacer(14)); block.addView(waveform())
        if (partial.isNotBlank()) {
            block.addView(spacer(12))
            block.addView(bodyText(partial, C(R.color.oc_transcript), 12f, 340, 2))
        }
        visionChip()?.let { block.addView(spacer(14)); block.addView(it) }   // photo in context (voice follow-up); ✕ clears
        center.addView(block, centerParams())
        startBreathe(2400)
        // Release the side key to send — so no Send button. Just a centered circular X to cancel.
        actions.addView(circleIconBtn(R.drawable.ic_close, C(R.color.oc_accent_pale), 22f) {
            send(PttService.ACTION_CANCEL); finish()
        }, LinearLayout.LayoutParams(dp(54f), dp(54f)))
    }

    private fun renderThinking(transcript: String) {
        root.background = Ui.bgGradient(C(R.color.oc_bg_grad_top), C(R.color.oc_bg_grad_bottom))
        setStatus(C(R.color.oc_accent_light), "thinking", C(R.color.oc_text_secondary))
        // Elapsed counter + a cancel X, aligned together in the top-right of the status row.
        statusTimer.setTextColor(C(R.color.oc_accent_light)); statusTimer.visibility = View.VISIBLE
        cancelBtn.visibility = View.VISIBLE; chatBtn.visibility = View.VISIBLE; ui.post(thinkTick)
        muteBtn.visibility = View.VISIBLE; updateMuteBtnIcon()
        // Mirror the listening screen: full-brightness mascot + breathing glow. Only the modal
        // differs (dots instead of the waveform). The whole area below is given to the inquiry.
        val block = orbBlock(146, 178, glowCol(R.color.oc_accent, 0.30f), 1f, 1f)
        block.addView(spacer(14)); block.addView(dots()); block.addView(spacer(16))
        // Time-driven progress line (escalated by thinkTick as the silent agent wait grows).
        val sub = bodyText("Sent to openclaw", C(R.color.oc_text_secondary), 11f, 340, 1)
        thinkSub = sub; updateThinkSub((SystemClock.elapsedRealtime() - thinkStart) / 1000)
        block.addView(sub)
        if (transcript.isNotBlank()) {
            block.addView(spacer(12))
            // Bright, larger, room for the full inquiry (no 2-line truncation).
            block.addView(bodyText(transcript.trim('“', '”', '"'), C(R.color.oc_transcript), 13f, 9999, 12))
        }
        visionChip()?.let { block.addView(spacer(14)); block.addView(it) }   // photo in context; ✕ clears
        center.addView(block, centerParams())
        startBreathe(2400)
    }

    /** Merged Speaking + Response: one scrollable document. */
    private fun renderAnswer(speaking: Boolean, answer: String, recap: String) {
        root.background = Ui.bgGradient(C(R.color.oc_bg_grad_top), C(R.color.oc_bg_grad_bottom))
        statusRow.visibility = View.GONE
        val doc = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val iconRes = if (speaking) R.drawable.ic_volume else R.drawable.ic_check
        val ringColor = if (speaking) C(R.color.oc_accent_dark) else C(R.color.oc_accent_dark)
        val iconTint = if (speaking) C(R.color.oc_accent_light) else C(R.color.oc_accent_pale)
        val ring = FrameLayout(this).apply {
            background = Ui.pill(ringColor)
            addView(iconView(iconRes, iconTint), FrameLayout.LayoutParams(dp(18f), dp(18f), Gravity.CENTER))
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(ring, LinearLayout.LayoutParams(dp(34f), dp(34f)).apply { rightMargin = dp(11f) })
        header.addView(label(if (speaking) "speaking" else "response", C(R.color.oc_text_secondary)),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        // Top-right: volume slider toggle (sliders icon, distinct from the playback speaker below) + chat hand-off.
        header.addView(iconBtn(R.drawable.ic_tune, C(R.color.oc_accent_light)) { toggleVol() },
            LinearLayout.LayoutParams(dp(44f), dp(36f)).apply { rightMargin = dp(8f) })
        header.addView(iconBtn(R.drawable.ic_chat, C(R.color.oc_accent_light)) {
            startActivity(Intent(this, ConversationActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finish()
        }, LinearLayout.LayoutParams(dp(44f), dp(36f)))
        doc.addView(header)
        if (speaking) {
            // Only while the turn is live; a finished response has no tools running.
            toolLine = bodyText("", C(R.color.oc_accent_light), 10.5f, 340, 1).apply {
                gravity = Gravity.START
                setPadding(0, dp(8f), 0, 0)
            }
            doc.addView(toolLine)
            updateToolLine()
        }
        visionChip()?.let { doc.addView(spacer(8)); doc.addView(it) }   // active photo → shown; ✕ clears

        if (recap.isNotBlank()) {
            doc.addView(spacer(10))
            val q = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            q.addView(iconView(R.drawable.ic_mic, C(R.color.oc_text_quaternary)),
                LinearLayout.LayoutParams(dp(18f), dp(18f)).apply { rightMargin = dp(10f); topMargin = dp(3f) })
            // Tap the inquiry to reveal it in full when it's longer than the two shown lines.
            val recapView = bodyText(recap.trim('“', '”', '"'), C(R.color.oc_text_tertiary), 10.5f, 9999, 2).apply {
                gravity = Gravity.START
                setOnClickListener {
                    val collapsed = maxLines <= 2
                    maxLines = if (collapsed) Integer.MAX_VALUE else 2
                    ellipsize = if (collapsed) null else TextUtils.TruncateAt.END
                }
            }
            q.addView(recapView, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            doc.addView(q, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))   // full width so the weighted text shows
        }
        doc.addView(spacer(10)); doc.addView(rule()); doc.addView(spacer(10))

        val answerView = bodyText(answer, C(R.color.oc_text_bright), 12.5f, 9999, 999).apply {
            gravity = Gravity.START
            setLinkTextColor(C(R.color.oc_accent_light))
            Linkify.addLinks(this, Linkify.WEB_URLS)   // make URLs tappable
            movementMethod = LinkMovementMethod.getInstance()
        }
        val answerScrollView = ScrollView(this).apply { addView(answerView); isVerticalScrollBarEnabled = true; answerScroll = this }
        // Answer (weighted) with the vertical volume column on its right when toggled on.
        val answerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(answerScrollView, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            if (volShown) {
                volSlider.progress = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                detach(volWrap)
                addView(volWrap, LinearLayout.LayoutParams(dp(50f), MATCH_PARENT).apply { leftMargin = dp(6f) })
            }
        }
        answerRowRef = answerRow
        doc.addView(answerRow, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        center.addView(doc, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // Compact action row (smaller pill) so more of the answer stays on screen.
        actions.addView(iconBtn(R.drawable.ic_volume, C(R.color.oc_accent_light)) { send(PttService.ACTION_SPEAK) },
            LinearLayout.LayoutParams(dp(50f), dp(46f)))
        actions.addView(gap())
        actions.addView(iconBtn(R.drawable.ic_replay, C(R.color.oc_accent_light)) { send(PttService.ACTION_RETRY) },
            LinearLayout.LayoutParams(dp(50f), dp(46f)))   // re-ask the same question
        actions.addView(gap())
        if (speaking)
            actions.addView(btn("Stop speaking", C(R.color.oc_accent), C(R.color.oc_on_accent)) { send(PttService.ACTION_MUTE) }
                .apply { setPadding(dp(28f), 0, dp(28f), 0) }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(46f)))
        else
            actions.addView(btn("Close", C(R.color.oc_accent), C(R.color.oc_on_accent)) { send(PttService.ACTION_DISMISS); finish() }
                .apply { setPadding(dp(34f), 0, dp(34f), 0) }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(46f)))
    }

    private fun renderMessage(msg: String) {
        root.background = Ui.bgGradient(C(R.color.oc_bg_error_top), C(R.color.oc_bg_error_mid))
        setStatus(C(R.color.oc_accent_deep), "notice", C(R.color.oc_text_tertiary))
        val block = orbBlock(128, 150, glowCol(R.color.oc_accent, 0.0f), 0.20f, 0.68f)
        block.addView(spacer(18)); block.addView(display("Heads up", C(R.color.oc_accent_pale), 17f))
        block.addView(spacer(10)); block.addView(bodyText(msg, C(R.color.oc_text_tertiary), 10.5f, 340, 4))
        center.addView(block, centerParams())
        actions.addView(btn("Close", 0, C(R.color.oc_text_secondary), C(R.color.oc_stroke)) { send(PttService.ACTION_DISMISS); finish() }, full())
    }

    /** A compact "photo in context" chip (active vision photo re-attached to follow-ups); null if none. */
    private fun visionChip(): View? {
        val path = runCatching { cfg.activeImage(cfg.sessionKey)?.takeIf { File(it).exists() } }.getOrNull() ?: return null
        lateinit var chip: LinearLayout
        val thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageBitmap(decodeThumb(path, 160)); setOnClickListener { Dialogs.image(this@PttActivity, path) }
        }
        chip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = Ui.card(this@PttActivity, C(R.color.oc_surface), 12f)
            setPadding(dp(6f), dp(4f), dp(6f), dp(4f))
            addView(thumb, LinearLayout.LayoutParams(dp(26f), dp(26f)).apply { rightMargin = dp(8f) })
            addView(TextView(this@PttActivity).apply {
                text = "photo in context"; typeface = Ui.figtree(this@PttActivity)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f + bump); setTextColor(C(R.color.oc_text_secondary))
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(circleIconBtn(R.drawable.ic_close, C(R.color.oc_text_tertiary), 13f) {
                cfg.setActiveImage(cfg.sessionKey, null); chip.visibility = View.GONE
            }, LinearLayout.LayoutParams(dp(30f), dp(30f)))
        }
        return chip
    }

    private fun decodeThumb(path: String, maxDim: Int) = runCatching {
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, b)
        var s = 1; while (maxOf(b.outWidth, b.outHeight) / s > maxDim) s *= 2
        BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = s })
    }.getOrNull()

    // ---------- vision (camera preview + still capture) ----------
    private fun renderVision(partial: String) {
        root.background = Ui.bgGradient(C(R.color.oc_bg_listen_top), C(R.color.oc_bg_listen_mid))
        setStatus(C(R.color.oc_accent_pale), "vision · aim & speak", C(R.color.oc_accent_light))
        statusTimer.setTextColor(C(R.color.oc_sage_dim))   // explicit (see renderListening)
        listenStart = SystemClock.elapsedRealtime(); statusTimer.visibility = View.VISIBLE; ui.post(timerTick)
        sessionReady = false; pendingCaptureTurn = -1

        val tv = TextureView(this).apply { isOpaque = false }   // letterbox strips show the card (see configureTransform)
        visionPreview = tv
        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { openVisionCamera() }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) { configureTransform(w, h) }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
        }
        val frame = FrameLayout(this).apply {
            background = Ui.card(this@PttActivity, C(R.color.oc_surface), 16f)
            setPadding(dp(3f), dp(3f), dp(3f), dp(3f)); clipToOutline = true
            addView(tv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        center.addView(frame, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER).apply {
            val m = dp(4f); setMargins(m, m, m, m)
        })
        if (partial.isNotBlank()) {
            center.addView(bodyText(partial, C(R.color.oc_transcript), 12f, 340, 2).apply {
                setPadding(dp(10f), dp(8f), dp(10f), dp(8f)); background = Ui.card(this@PttActivity, C(R.color.oc_bg), 10f)
            }, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(12f) })
        }
        startBreathe(2400)
        actions.addView(circleIconBtn(R.drawable.ic_close, C(R.color.oc_accent_pale), 22f) {
            send(PttService.ACTION_CANCEL); finish()
        }, LinearLayout.LayoutParams(dp(54f), dp(54f)))
    }

    private fun startCamThread() {
        if (camThread != null) return
        camThread = HandlerThread("clawptt-cam").also { it.start() }
        camHandler = Handler(camThread!!.looper)
    }

    /**
     * Called from the TextureView listener (fresh surface) and from onResume (surface survived a pause).
     * Idempotent: a no-op while the camera is open or opening. Every bail-out happens BEFORE anything is
     * allocated — no orphaned HandlerThread / ImageReader if the surface isn't there yet (the listener
     * will call us back when it is).
     */
    private fun openVisionCamera() {
        if (cameraDevice != null || camThread != null) return   // already open / opening → never double-open
        val st = visionPreview?.surfaceTexture ?: return       // no surface yet → onSurfaceTextureAvailable retries
        if (checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            send(PttService.ACTION_VISION_NO_CAMERA); return   // can't prompt over the lock screen → voice fallback
        }
        val cm = getSystemService(CameraManager::class.java)
        runCatching {
            val id = cm.cameraIdList.firstOrNull() ?: run { send(PttService.ACTION_VISION_NO_CAMERA); return }
            val chars = cm.getCameraCharacteristics(id)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            // Preview and still MUST share an aspect ratio: the R1 sensor is 4:3, and picking each stream by
            // raw pixel count let the JPEG land on 1920×1080 (16:9) — a crop of the 4:3 frame the preview
            // showed, so the sides of the shot went missing. Prefer the sensor's native aspect for the
            // preview, then pick the still to match the preview exactly.
            val native = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                ?.let { it.width().toFloat() / it.height() }
            map?.getOutputSizes(SurfaceTexture::class.java)?.let { previewSize = pickSize(it, 1280, native) }
            val previewAspect = previewSize.width.toFloat() / previewSize.height
            map?.getOutputSizes(ImageFormat.JPEG)?.let { jpegSize = pickSize(it, 1280, previewAspect) }
            // Everything below allocates — only reached once we know we have a surface, permission and a camera id.
            startCamThread()
            val gen = camGen   // this open's generation; a close that lands before onOpened bumps it and orphans the callbacks
            imageReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2)
                .apply { setOnImageAvailableListener(readerListener, camHandler) }
            st.setDefaultBufferSize(previewSize.width, previewSize.height)
            previewSurface = Surface(st)
            ui.post { configureTransform(visionPreview?.width ?: 0, visionPreview?.height ?: 0) }
            cm.openCamera(id, deviceCb(gen), camHandler)
        }.onFailure {
            Log.w("ClawPTT", "vision openCamera failed: ${it.message}")
            closeVisionCamera()   // don't leave a half-built thread/reader behind; the phase change that follows would close anyway
            send(PttService.ACTION_VISION_NO_CAMERA)
        }
    }

    /** Device callback bound to one open generation — anything arriving after that generation's close is discarded. */
    private fun deviceCb(gen: Int) = object : CameraDevice.StateCallback() {
        override fun onOpened(dev: CameraDevice) {
            if (gen != camGen || camHandler == null) { dev.close(); return }   // closed while opening → don't keep it
            cameraDevice = dev
            // SessionConfiguration (API 28+) instead of the deprecated createCaptureSession(List, cb, Handler);
            // the executor just funnels the callbacks onto the camera thread like the Handler used to.
            runCatching {
                val outputs = listOfNotNull(previewSurface, imageReader?.surface).map { OutputConfiguration(it) }
                val onCamThread = Executor { r -> camHandler?.post(r) }   // handler gone (closed) → callback dropped
                dev.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, onCamThread, sessionCb(gen)))
            }.onFailure { Log.w("ClawPTT", "vision session create failed: ${it.message}") }
        }
        override fun onDisconnected(dev: CameraDevice) { dev.close(); if (cameraDevice === dev) cameraDevice = null }
        override fun onError(dev: CameraDevice, e: Int) {
            dev.close(); if (cameraDevice === dev) cameraDevice = null; Log.w("ClawPTT", "vision camera error $e")
        }
    }

    /** Session callback for one open generation; a stale session (its device already closed) is closed, not stored. */
    private fun sessionCb(gen: Int) = object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(s: CameraCaptureSession) {
            if (gen != camGen) { runCatching { s.close() }; return }   // closeVisionCamera() ran between createCaptureSession and here
            captureSession = s
            val dev = cameraDevice ?: return
            val ps = previewSurface ?: return
            runCatching {
                val req = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(ps); set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                }
                s.setRepeatingRequest(req.build(), null, camHandler)
                sessionReady = true
                if (pendingCaptureTurn >= 0) { val t = pendingCaptureTurn; pendingCaptureTurn = -1; captureStill(t) }
            }.onFailure { Log.w("ClawPTT", "vision preview start failed: ${it.message}") }
        }
        override fun onConfigureFailed(s: CameraCaptureSession) { Log.w("ClawPTT", "vision session config failed") }
    }

    private fun captureStill(turn: Int) {
        val dev = cameraDevice; val s = captureSession; val reader = imageReader
        if (dev == null || s == null || reader == null || !sessionReady) { pendingCaptureTurn = turn; return }   // deferred until the session is ready
        captureTurn = turn; visionCapturing = true
        runCatching {
            val req = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.JPEG_ORIENTATION, 0)   // we rotate the saved bitmap ourselves
            }
            s.capture(req.build(), null, camHandler)
        }.onFailure {
            Log.w("ClawPTT", "vision capture failed: ${it.message}"); visionCapturing = false; send(PttService.ACTION_VISION_NO_CAMERA)
        }
    }

    private val readerListener = ImageReader.OnImageAvailableListener { r ->
        val img = r.acquireLatestImage() ?: return@OnImageAvailableListener
        val bytes = try { val b = img.planes[0].buffer; ByteArray(b.remaining()).also { b.get(it) } } finally { img.close() }
        val path = saveVisionJpeg(bytes)
        visionCapturing = false
        if (path != null) startService(Intent(this, PttService::class.java)
            .setAction(PttService.ACTION_VISION_IMAGE).putExtra("path", path).putExtra("turn", captureTurn))
        else send(PttService.ACTION_VISION_NO_CAMERA)
        ui.post { closeVisionCamera() }
    }

    /** Decode → rotate upright → downscale ≤1024 → JPEG q80 → cacheDir. Returns absolute path or null. */
    private fun saveVisionJpeg(bytes: ByteArray): String? = runCatching {
        var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        // The ImageReader JPEG is NOT auto-rotated (unlike the preview): the rear sensor is mounted at 90°,
        // so rotate it upright.
        val rot = 90
        val m = Matrix().apply { postRotate(rot.toFloat()) }
        val scale = minOf(1f, 1024f / maxOf(bmp.width, bmp.height))
        if (scale < 1f) m.postScale(scale, scale)
        if (!m.isIdentity) bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        val f = File(cacheDir, "vision_$captureTurn.jpg")
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 80, it) }
        f.absolutePath
    }.getOrNull()

    /**
     * Largest size under the cap, restricted to [aspect] (w/h, ±2%) when given and any size matches it;
     * otherwise the old "largest under the cap" rule, then the smallest size as a last resort.
     */
    private fun pickSize(sizes: Array<Size>, target: Int, aspect: Float? = null): Size {
        val underCap = sizes.filter { maxOf(it.width, it.height) <= target * 1.5 }
        val matching = if (aspect == null) emptyList()
            else underCap.filter { kotlin.math.abs(it.width.toFloat() / it.height - aspect) < aspect * 0.02f }
        return (matching.ifEmpty { underCap }).maxByOrNull { it.width.toLong() * it.height }
            ?: sizes.minByOrNull { maxOf(it.width, it.height) } ?: Size(1280, 960)
    }

    /**
     * The framework already presents the rear preview rotated upright (portrait), so we don't rotate —
     * we only fix the aspect, which the default fill-stretch otherwise squeezes. The portrait content
     * (sensorH × sensorW) is scaled to FIT inside the view, not fill it: the still is picked to the same
     * aspect as the preview, so fitting means the whole frame you aim with is exactly the frame that's
     * sent — a fill-crop would hide the top and bottom edges of what the shot actually contains. The
     * TextureView is non-opaque so the letterbox strips show the card behind it.
     */
    private fun configureTransform(viewW: Int, viewH: Int) {
        val tv = visionPreview ?: return
        if (viewW == 0 || viewH == 0) return
        val dispW = previewSize.height.toFloat()   // upright (portrait) width  = sensor height
        val dispH = previewSize.width.toFloat()    // upright (portrait) height = sensor width
        val fit = minOf(viewW / dispW, viewH / dispH)
        val m = Matrix()
        m.postScale((dispW * fit) / viewW, (dispH * fit) / viewH, viewW / 2f, viewH / 2f)
        tv.setTransform(m)
    }

    /**
     * Releases the camera pipeline but NOT the TextureView (visionPreview) — it stays so onResume /
     * onSurfaceTextureAvailable can reopen onto it after a pause. render() drops it when leaving VISION.
     */
    private fun closeVisionCamera() {
        camGen++   // first: any onOpened/onConfigured still in flight for the old open now sees a stale generation
        sessionReady = false; pendingCaptureTurn = -1
        runCatching { captureSession?.close() }; captureSession = null
        runCatching { cameraDevice?.close() }; cameraDevice = null
        runCatching { imageReader?.close() }; imageReader = null
        runCatching { previewSurface?.release() }; previewSurface = null
        camThread?.quitSafely(); camThread = null; camHandler = null
    }

    // ---------- blocks ----------
    private fun orbBlock(mascotDp: Int, glowDp: Int, glowColor: Int, sat: Float, bright: Float): LinearLayout {
        statusRow.visibility = View.VISIBLE
        glow.background = Ui.glow(glowColor, dpf(glowDp / 2f))
        mascot.colorFilter = Ui.mascotFilter(sat, bright)
        val orb = FrameLayout(this).apply {
            clipChildren = false; clipToPadding = false
            addView(glow, FrameLayout.LayoutParams(dp(glowDp.toFloat()), dp(glowDp.toFloat()), Gravity.CENTER))
            addView(mascot, FrameLayout.LayoutParams(dp(mascotDp.toFloat()), dp(mascotDp.toFloat()), Gravity.CENTER))
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; clipChildren = false
            addView(orb, LinearLayout.LayoutParams(dp(mascotDp.toFloat()), dp(mascotDp.toFloat())).apply { gravity = Gravity.CENTER_HORIZONTAL })
        }
    }

    private fun waveform(): View {
        val hs = intArrayOf(14, 24, 34, 40, 30, 20, 26, 12)
        val cs = intArrayOf(R.color.oc_accent, R.color.oc_accent, R.color.oc_accent_light, R.color.oc_accent_pale,
            R.color.oc_accent_light, R.color.oc_accent, R.color.oc_accent, R.color.oc_sage_dim)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM }
        hs.forEachIndexed { i, h ->
            val bar = View(this).apply { background = Ui.pill(C(cs[i])) }
            row.addView(bar, LinearLayout.LayoutParams(dp(7f), dp(h.toFloat())).apply { rightMargin = if (i < 7) dp(7f) else 0 })
            liveAnims += ValueAnimator.ofFloat(0.4f, 1f, 0.5f).apply {
                duration = 900 + i * 60L; repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE
                addUpdateListener { bar.scaleY = it.animatedValue as Float }; start()
            }
        }
        return FrameLayout(this).apply { addView(row, FrameLayout.LayoutParams(WRAP_CONTENT, dp(42f), Gravity.CENTER)) }
    }

    private fun dots(): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        for (i in 0..2) {
            val d = View(this).apply { background = Ui.pill(C(R.color.oc_accent)) }
            row.addView(d, LinearLayout.LayoutParams(dp(13f), dp(13f)).apply { rightMargin = if (i < 2) dp(12f) else 0 })
            liveAnims += ValueAnimator.ofFloat(0.25f, 1f).apply {
                duration = 1100; startDelay = i * 180L; repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE; addUpdateListener { d.alpha = it.animatedValue as Float }; start()
            }
        }
        return row
    }

    // ---------- primitives ----------
    private fun setStatus(dot: Int, text: String, textColor: Int) {
        statusRow.visibility = View.VISIBLE; statusDot.background = Ui.pill(dot)
        statusLabel.text = text; statusLabel.setTextColor(textColor)
    }

    private fun display(text: String, color: Int, sp: Float) = TextView(this).apply {
        this.text = text; typeface = Ui.figtreeBold(this@PttActivity)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp + bump); setTextColor(color); gravity = Gravity.CENTER
    }

    private fun label(text: String, color: Int) = TextView(this).apply {
        this.text = text; typeface = Ui.figtreeSemibold(this@PttActivity)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f + bump); letterSpacing = 0.14f; isAllCaps = true; setTextColor(color)
    }

    private fun bodyText(text: String, color: Int, sp: Float, maxWidthDp: Int, maxLines: Int) = TextView(this).apply {
        this.text = text; typeface = Ui.figtree(this@PttActivity)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp + bump); setTextColor(color); gravity = Gravity.CENTER
        setLineSpacing(0f, 1.4f)
        if (maxWidthDp < 9999) maxWidth = dp(maxWidthDp.toFloat())
        if (maxLines < 999) { this.maxLines = maxLines; ellipsize = TextUtils.TruncateAt.END }
    }

    private fun btn(text: String, fill: Int, textCol: Int, stroke: Int = 0, onClick: () -> Unit) = TextView(this).apply {
        this.text = text; gravity = Gravity.CENTER
        typeface = Ui.figtreeSemibold(this@PttActivity); setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f + bump); setTextColor(textCol)
        background = if (stroke != 0) Ui.pillStroke(this@PttActivity, stroke) else Ui.pill(fill)
        isClickable = true; setOnClickListener { onClick() }
    }

    private fun pill(text: String, textCol: Int, stroke: Int, onClick: () -> Unit) =
        btn(text, 0, textCol, stroke, onClick).apply {
            setPadding(dp(26f), dp(13f), dp(26f), dp(13f)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f + bump)
        }

    private fun iconBtn(res: Int, tint: Int, onClick: () -> Unit) = FrameLayout(this).apply {
        background = Ui.pillStroke(this@PttActivity, C(R.color.oc_stroke))
        addView(iconView(res, tint), FrameLayout.LayoutParams(dp(24f), dp(24f), Gravity.CENTER))
        isClickable = true; setOnClickListener { onClick() }
    }

    private fun circleIconBtn(res: Int, tint: Int, iconDp: Float = 17f, onClick: () -> Unit) = FrameLayout(this).apply {
        background = Ui.pillStroke(this@PttActivity, C(R.color.oc_stroke))   // square + full radius = circle
        addView(iconView(res, tint), FrameLayout.LayoutParams(dp(iconDp), dp(iconDp), Gravity.CENTER))
        isClickable = true; setOnClickListener { onClick() }
    }

    private fun updateMuteBtnIcon() {
        muteBtnIcon.setImageResource(if (cfg.speakAloud) R.drawable.ic_volume else R.drawable.ic_volume_off)
        muteBtnIcon.setColorFilter(C(if (cfg.speakAloud) R.color.oc_accent_light else R.color.oc_text_tertiary))
    }

    private fun iconView(res: Int, tint: Int) = ImageView(this).apply { setImageResource(res); setColorFilter(tint) }
    private fun rule() = View(this).apply { setBackgroundColor(C(R.color.oc_divider)); layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 1) }
    private fun spacer(h: Int) = View(this).apply { layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(h.toFloat())) }
    private fun gap() = View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(14f), 1) }

    private fun centerParams() = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER)
    private fun wrapCenter() = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { gravity = Gravity.CENTER }
    private fun full() = LinearLayout.LayoutParams(MATCH_PARENT, dp(56f))

    private fun startBreathe(period: Long) {
        breathe = ValueAnimator.ofFloat(1f, 1.035f).apply {
            duration = period / 2; repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE
            addUpdateListener { val s = it.animatedValue as Float; mascot.scaleX = s; mascot.scaleY = s }; start()
        }
    }
    private fun stopBreathe() { breathe?.cancel(); breathe = null; mascot.scaleX = 1f; mascot.scaleY = 1f }
    private fun detach(v: View) { (v.parent as? FrameLayout)?.removeView(v); (v.parent as? LinearLayout)?.removeView(v) }
    private fun glowCol(res: Int, a: Float) = Ui.colorWithAlpha(C(res), a)
    private fun send(action: String) = startService(Intent(this, PttService::class.java).setAction(action))

    /** Toggle the vertical volume column beside the answer — live (no re-render), so scroll is preserved. */
    private fun toggleVol() {
        val row = answerRowRef ?: return
        if (!volShown) {
            volShown = true
            volSlider.progress = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            detach(volWrap)
            row.addView(volWrap, LinearLayout.LayoutParams(dp(50f), MATCH_PARENT).apply { leftMargin = dp(6f) })
            ui.removeCallbacks(hideVol); ui.postDelayed(hideVol, 2000)   // auto-hide when idle
        } else {
            volShown = false; detach(volWrap); ui.removeCallbacks(hideVol)
        }
    }

    /**
     * The R1 scroll wheel is remapped to VOLUME_UP/DOWN by a Magisk keylayout overlay (replacing the
     * Keymapper background service). On the answer screen we intercept those keys to scroll the
     * response instead, consuming them so the system volume stays put — volume here is the on-screen
     * slider. Off the answer screen there's nothing to scroll, so we let the keys fall through.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val sc = answerScroll
        if (sc != null && sc.isShown &&
            (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                val up = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP
                if (volShown) {
                    // Wheel drives the volume column — normal direction (up = louder), ignore natural scrolling.
                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    val next = (audio.getStreamVolume(AudioManager.STREAM_MUSIC) + if (up) 1 else -1).coerceIn(0, max)
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0); volSlider.progress = next
                    ui.removeCallbacks(hideVol); ui.postDelayed(hideVol, 2000)   // keep it up while adjusting
                    return true
                }
                val d = dp(96f)
                val delta = (if (up) -d else d).let { if (cfg.naturalScroll) -it else it }
                sc.smoothScrollBy(0, delta)
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    // singleTop: a new turn (esp. a vision turn started from the answer/chat screen) re-delivers the
    // intent here instead of onCreate — render from its phase so we return to the camera view.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        render(intent.getStringExtra("phase") ?: "LISTENING",
            intent.getStringExtra("status") ?: "", intent.getStringExtra("body") ?: "",
            intent.getStringExtra("recap") ?: "")
    }

    override fun onResume() {
        super.onResume()
        val f = IntentFilter(PttService.ACTION_STATE).apply { addAction(PttService.ACTION_TOOL) }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(receiver, f)
        // Back mid-VISION: onPause closed the camera but the TextureView survived (only render() drops it).
        // If its surface is still alive (paused, not stopped) no onSurfaceTextureAvailable will ever fire, so
        // reopen here; if the surface was destroyed, the listener reopens when the new one lands. Either way
        // openVisionCamera() is a no-op while a device is open/opening, so the two paths can't double-open.
        if (renderedPhase == "VISION" && cameraDevice == null && visionPreview?.isAvailable == true) openVisionCamera()
    }
    override fun onPause() {
        super.onPause(); runCatching { unregisterReceiver(receiver) }
        // A still mid-flight can't complete once the camera goes → tell the service so it isn't left waiting for a JPEG.
        if (visionCapturing) { visionCapturing = false; send(PttService.ACTION_VISION_NO_CAMERA) }
        closeVisionCamera()
    }
    override fun onDestroy() {
        super.onDestroy(); stopBreathe(); liveAnims.forEach { it.cancel() }; liveAnims.clear()
        ui.removeCallbacksAndMessages(null)   // timerTick, thinkTick (self-reposting), hideVol, pending camera posts
        closeVisionCamera()
    }
}
