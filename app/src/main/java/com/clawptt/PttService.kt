package com.clawptt

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.widget.RemoteViews
import android.widget.Toast
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Base64
import android.util.Log
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Orchestrates a PTT turn: hold=record, release=STT -> chat -> TTS. Drives PttActivity (the
 * lock-screen panel) via ACTION_STATE broadcasts. After speaking, the panel stays in a READ
 * phase (so you can finish reading) until Close, a new turn, or a timeout. Stop-speaking mutes
 * audio without dismissing.
 */
class PttService : Service() {

    companion object {
        // Live instance so the accessibility service can drive PTT directly (same process) instead of
        // bouncing button-down through a startForegroundService intent — that round-trip cost ~85ms,
        // which clipped the first word.
        @Volatile var instance: PttService? = null
        const val ACTION_PTT_DOWN = "com.clawptt.PTT_DOWN"
        const val ACTION_PTT_UP = "com.clawptt.PTT_UP"
        const val ACTION_CANCEL = "com.clawptt.CANCEL"
        const val ACTION_MUTE = "com.clawptt.MUTE"
        const val ACTION_SPEAK = "com.clawptt.SPEAK"
        const val ACTION_SPEAK_TEXT = "com.clawptt.SPEAK_TEXT"  // replay a specific answer from the chat page
        const val ACTION_DISMISS = "com.clawptt.DISMISS"
        const val ACTION_STOP = "com.clawptt.STOP"
        const val ACTION_STATE = "com.clawptt.STATE"
        const val ACTION_ATTACH = "com.clawptt.ATTACH"   // conversation page is foreground
        const val ACTION_DETACH = "com.clawptt.DETACH"
        const val ACTION_RESET = "com.clawptt.RESET"     // New chat: drop any vision state left from the old session
        const val ACTION_SEND_TEXT = "com.clawptt.SEND_TEXT"  // typed message from the chat page
        const val ACTION_RETRY = "com.clawptt.RETRY"          // re-ask the last question (re-attaches the active photo)
        const val ACTION_VISION_IMAGE = "com.clawptt.VISION_IMAGE"       // panel → service: captured photo path
        const val ACTION_VISION_NO_CAMERA = "com.clawptt.VISION_NO_CAMERA" // panel → service: camera unavailable
        const val ACTION_WS_CONNECT = "com.clawptt.WS_CONNECT"   // Settings: open/retry the paired socket
        const val ACTION_WS_UNPAIR = "com.clawptt.WS_UNPAIR"     // Settings: forget identity + tokens
        /** Broadcast when the gateway socket's state changes; extras `wsState`, `wsDetail`. */
        const val ACTION_WS_STATE = "com.clawptt.WS_STATE"
        /**
         * Live agent tool activity; extra `tool` (blank = none). Deliberately its own action rather
         * than a phase in ACTION_STATE: a tool can run *after* the agent has started writing, so
         * this must be able to update the status strip without disturbing the streaming reply.
         */
        const val ACTION_TOOL = "com.clawptt.TOOL"
        const val ACTION_IMAGE = "com.clawptt.IMAGE"   // agent-generated picture attached to the last reply
        const val ACTION_LATE_REPLY = "com.clawptt.LATE_REPLY"  // reply that arrived outside any turn
        private const val CHANNEL = "clawptt"
        private const val CHANNEL_REPLY = "clawptt_replies"
        private const val NOTIF_ID = 42
        private const val NOTIF_REPLY_ID = 43
        private const val MULTI_CLICK_WINDOW_MS = 450L // max gap between quick taps in a multi-click gesture
        private const val READ_TIMEOUT_MS = 30000L    // how long the reply stays up to read
    }

    private enum class State { IDLE, LISTENING, THINKING, SPEAKING }
    @Volatile private var state = State.IDLE
    @Volatile private var armed = false
    // When the dedicated conversation page is foreground it renders turns inline, so we suppress
    // the pop-up panel and its read-timeout auto-dismiss. Broadcasts still fire either way.
    @Volatile private var attached = false
    // A per-turn generation id. Incremented at turn start and on cancel; a worker whose captured
    // gen no longer matches turnId has been orphaned (canceled) and must not send/persist/speak.
    @Volatile private var turnId = 0
    @Volatile private var pendingGen = 0            // gen for an in-flight SpeechRecognizer result
    // The last answer in two forms (see ReplyText): lastReply is what the TTS speaks (Play / replay /
    // mute-then-read), lastShown is what the panel displays in READ. They differ only when the agent used
    // a [[tts:text]] block or a MEDIA: line; for a plain reply they're the same string.
    @Volatile private var lastReply = ""
    @Volatile private var lastShown = ""
    @Volatile private var lastTranscript = ""
    @Volatile private var streamAccum = ""
    /**
     * Set when the user stops a turn that is still streaming. The socket transport returns *normally*
     * with whatever text arrived (an abort is not an error there), so without this the worker would
     * treat an interrupted turn as a completed one and start speaking it — the HTTP path never had to
     * handle that, because cancelling made the SSE read throw and the catch classified it as cancelled.
     */
    @Volatile private var interrupted = false
    /** True while a turn's reply is still streaming — see the [tts] onDone guard. */
    @Volatile private var turnStreaming = false
    // Last live UI state, replayed to a page that attaches mid-turn (it misses the first broadcast).
    @Volatile private var lastPhase = ""
    @Volatile private var lastStatus = ""
    @Volatile private var lastBody = ""
    @Volatile private var cachedAudio: File? = null
    private fun isNetworkTts() = cfg.ttsMode == Config.TtsMode.KOKORO ||
        cfg.ttsMode == Config.TtsMode.ELEVENLABS || cfg.ttsMode == Config.TtsMode.VENICE
    private var clickCount = 0                       // quick taps accumulating toward a multi-click gesture
    @Volatile private var visionTurn = false        // this turn also snaps a photo (tap-then-hold gesture)
    @Volatile private var visionImagePath: String? = null   // captured photo path, set by the panel on release
    @Volatile private var visionLatch: CountDownLatch? = null   // release worker waits on the photo
    // The conversation's "active" photo (re-attached to follow-ups so the model keeps seeing it) lives in
    // Config keyed by session — see cfg.activeImage/setActiveImage — so the chat page + panel chips share it.
    private val startTurnRunnable = Runnable { startTurn() }
    private val clickResolveRunnable = Runnable { resolveClicks() }
    private val dismissRunnable = Runnable { done() }

    private lateinit var cfg: Config
    private lateinit var stt: SttEngine
    private lateinit var srStt: SpeechRecognizerStt
    private lateinit var tts: TtsEngine
    private lateinit var gateway: GatewayClient
    private lateinit var wsOperator: WsClient
    private lateinit var wsTransport: WsTransport

    /**
     * The transport for this turn. An explicit setting, never a silent fallback: if the socket is
     * down the turn fails visibly rather than quietly reverting to the shared-token HTTP path.
     */
    private val transport: ChatTransport
        get() = if (cfg.transport == Config.Transport.WS) wsTransport else gateway
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private val vibrator by lazy {
        if (Build.VERSION.SDK_INT >= 31) getSystemService(VibratorManager::class.java)?.defaultVibrator
        else @Suppress("DEPRECATION") getSystemService(Vibrator::class.java)
    }
    private val fwHasVibrator by lazy { runCatching { vibrator?.hasVibrator() == true }.getOrDefault(false) }
    // Prefer the root sysfs vibrator: on the R1 the framework advertises a vibrator (hasVibrator()==true)
    // but has no registered controller, so vibrate() no-ops. The sysfs node is the one that actually moves
    // the motor. Fall back to the framework API only when the sysfs node isn't there (e.g. the Pixel port).
    /** A confirmation tick (hold committed). */
    private fun hapticTick() {
        if (!cfg.haptics) return
        Thread {
            if (Haptics.available()) Haptics.buzz(60)
            else if (fwHasVibrator) runCatching { vibrator?.vibrate(VibrationEffect.createOneShot(30, VibrationEffect.DEFAULT_AMPLITUDE)) }
        }.start()
    }
    /** A two-pulse "shutter" (vision photo captured). */
    private fun hapticSnap() {
        if (!cfg.haptics) return
        Thread {
            if (Haptics.available()) Haptics.doublePulse()
            else if (fwHasVibrator) runCatching { vibrator?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 30, 60, 40), -1)) }
        }.start()
    }

    private val usingRecognizer get() = cfg.sttMode == Config.SttMode.SPEECH_RECOGNIZER

    override fun onCreate() {
        super.onCreate()
        instance = this
        cfg = Config(this)
        stt = SttEngine(this, cfg).apply {
            // Live on-device Vosk preview (Vosk mode, or alongside a cloud/file Whisper engine).
            onPartial = { p -> main.post { if (state == State.LISTENING && !visionTurn) ui(State.LISTENING, "LISTENING", "🎙️  Listening…", "“$p”") } }
            if (cfg.livePreview) prewarm()
        }
        gateway = GatewayClient(cfg)
        // Operator socket for the Gateway protocol. Constructed eagerly (cheap — it opens nothing)
        // so Settings can drive pairing, but only ever connects on demand.
        wsOperator = WsClient(
            cfg = cfg,
            role = Config.ROLE_OPERATOR,
            clientMode = "ui",
            // The final scope set on day one: a later upgrade would force a fresh pairing approval.
            scopes = listOf("operator.read", "operator.write", "operator.talk"),
            // Live tool activity is gated on this: without it the gateway never registers this
            // connection as a recipient for a run's tool events, and none are sent. Unlike scopes,
            // caps are NOT part of the signed device payload, so adding it doesn't re-trigger pairing.
            caps = listOf("tool-events", "agent-kind"),
        ).apply {
            onStateChange = { st, d ->
                main.post {
                    // One-time promotion: once the device is genuinely paired, prefer the socket.
                    if (st == WsClient.State.READY && !cfg.transportPromoted) {
                        cfg.transportPromoted = true
                        cfg.transport = Config.Transport.WS
                        Log.i("ClawPTT", "transport promoted to WS after first paired hello-ok")
                    }
                    sendBroadcast(Intent(ACTION_WS_STATE).setPackage(packageName)
                        .putExtra("wsState", st.name).putExtra("wsDetail", d))
                }
            }
        }
        wsTransport = WsTransport(this, cfg, wsOperator).also { t ->
            // An async skill (image generation) finishes long after the turn that asked for it, in a
            // run of its own. Persist it like any other reply and show it; deliberately silent —
            // an unprompted burst of speech minutes later would be startling, and the picture is
            // the point. The usual "you walked away" notification still applies.
            t.onOutOfBand = { text ->
                if (text.isNotBlank()) {
                    val shown = stripMarkdown(ReplyText.split(text).display)
                    Conversation.add(this, cfg.sessionKey, Conversation.ASSISTANT, shown)
                    main.post {
                        sendBroadcast(Intent(ACTION_LATE_REPLY).setPackage(packageName)
                            .putExtra("body", shown))
                        if (cfg.notifyReplies && !attached) notifyReply(lastTranscript, shown)
                    }
                }
            }
            t.onOutOfBandImage = { path ->
                Conversation.attachImage(this, cfg.sessionKey, path)
                main.post { sendBroadcast(Intent(ACTION_IMAGE).setPackage(packageName)
                    .putExtra("path", path)) }
            }
        }
        tts = TtsEngine(this, cfg).also { it.init() }
        // `turnStreaming` matters because the opening line is now spoken while the agent is still
        // working: once that chunk finishes, the playback thread idles and — after IDLE_EXIT_MS —
        // reports "done". Honouring that mid-turn would end the turn's UI while the answer is still
        // being written. The real end-of-turn onDone always follows the final chunk, after the
        // stream has returned.
        tts.onDone = { main.post { if (!turnStreaming && state == State.SPEAKING) enterRead() } }
        srStt = SpeechRecognizerStt(this).apply {
            onResult = { t -> main.post { handleTranscript(t, pendingGen) } }
            onPartial = { p -> main.post { if (state == State.LISTENING && !visionTurn) ui(State.LISTENING, "LISTENING", "🎙️  Listening…", "“$p”") } }
            onError = { e -> main.post { flash("⚠️  $e") } }
        }
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        when (intent?.action) {
            ACTION_PTT_DOWN -> onDown()
            ACTION_PTT_UP -> onUp()
            ACTION_CANCEL -> onCancel()
            ACTION_MUTE -> onMute()
            ACTION_SPEAK -> onSpeak()
            ACTION_SPEAK_TEXT -> onSpeakText(intent.getStringExtra("text").orEmpty())
            ACTION_DISMISS -> done()
            ACTION_ATTACH -> { attached = true; replayState() }
            ACTION_DETACH -> attached = false
            // A new chat mints a new session key (which has no active image); drop any vision state the old
            // session left behind so the next typed/retried turn can't re-attach its photo.
            ACTION_WS_CONNECT -> worker.execute {
                // Blocking handshake; the state broadcast is what the UI actually reacts to.
                wsOperator.ensureConnected()
            }
            ACTION_WS_UNPAIR -> {
                wsOperator.disconnect()
                cfg.unpair()
                DeviceIdentity.forget()
                cfg.transport = Config.Transport.HTTP
                cfg.transportPromoted = false        // let a fresh pairing promote again
                sendBroadcast(Intent(ACTION_WS_STATE).setPackage(packageName)
                    .putExtra("wsState", WsClient.State.IDLE.name).putExtra("wsDetail", null as String?))
            }
            ACTION_RESET -> { visionTurn = false; visionLatch = null; visionImagePath = null }
            ACTION_SEND_TEXT -> onTextMessage(intent.getStringExtra("text"))
            ACTION_RETRY -> retryLast()
            ACTION_VISION_IMAGE -> onVisionImage(intent.getStringExtra("path"), intent.getIntExtra("turn", -1))
            ACTION_VISION_NO_CAMERA -> onVisionNoCamera()
            ACTION_STOP -> { done(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
        }
        return START_STICKY
    }

    /** Re-ask the last question (bad reply / flaky turn). Re-attaches the active photo if there is one. */
    private fun retryLast() {
        val t = lastTranscript
        if (t.isBlank()) { flash("Nothing to retry"); return }
        if (state != State.IDLE && state != State.SPEAKING) { flash("…finish the current reply first"); return }
        transport.cancel(); tts.stop()   // SPEAKING may still be mid-stream
        turnId++
        warmSocket()
        handleTranscript(t, turnId)
    }

    /** A typed message from the chat page: skip STT and run it as a turn. */
    private fun onTextMessage(text: String?) {
        val t = text?.trim().orEmpty()
        if (t.isBlank()) return
        if (state != State.IDLE) { flash("…finish the current reply first"); return }
        if (!cfg.isConfigured) { flash("⚠️  Set gateway URL + token in ClawPTT"); return }
        turnId++                       // new turn; handleTranscript broadcasts THINKING + streams
        warmSocket()
        handleTranscript(t, turnId)
    }

    /** Fired once the quiet window passes with no further tap — act on the accumulated click count. */
    private fun resolveClicks() {
        val n = clickCount; clickCount = 0
        when (n) {
            2 -> onDoubleClick()   // two taps, no hold: hint the real vision gesture (tap, then hold)
            3 -> lockDisplay()
            // 1 (single tap) and 4+ : no-op
        }
    }

    /** Two quick taps (no hold) — hint the real vision gesture: tap, then press-and-HOLD the 2nd press. */
    private fun onDoubleClick() {
        Toast.makeText(this, "Vision: tap, then hold to snap + ask", Toast.LENGTH_SHORT).show()
    }

    /** Panel → service: the captured photo path (guarded to the live turn). Stows the lens, shows Thinking. */
    private fun onVisionImage(path: String?, turn: Int) {
        Thread { runCatching { Motor.set(Motor.STOW) } }.start()
        if (turn != turnId) return               // stale/canceled turn — drop it
        visionImagePath = path
        if (path != null) hapticSnap()           // "shutter" — the photo landed
        visionLatch?.countDown()
        // Camera is closed by the panel before it sends us this — safe to transition now.
        main.post { if (turn == turnId && state == State.LISTENING) ui(State.THINKING, "THINKING", "⏳  Thinking…", "") }
    }

    /** Panel → service: camera unavailable. Degrade to a voice turn (pre-release) or proceed text-only. */
    private fun onVisionNoCamera() {
        if (!visionTurn) return
        Thread { runCatching { Motor.set(Motor.STOW) } }.start()
        if (visionLatch != null) {
            visionImagePath = null; visionLatch?.countDown()   // failed during the release capture → text-only
        } else {
            visionTurn = false                                 // failed during the hold → plain voice turn
            main.post { if (state == State.LISTENING) ui(State.LISTENING, "LISTENING", "🎙️  Listening…", "") }
        }
    }

    /** Worker-side: block up to 5s for the captured photo; returns its path (null if none / failed). */
    private fun awaitVisionImagePath(): String? {
        runCatching { visionLatch?.await(5, TimeUnit.SECONDS) }
        return visionImagePath
    }

    /** Triple-click the side button → lock the display (via the accessibility service's global action). */
    private fun lockDisplay() {
        // Tear down any visible ClawPTT UI first: finish the chat page ("finishUi") and cancel/dismiss the
        // panel + stop any speech (onCancel → done). Then lock — so the clock is visible and the next PTT
        // press starts fresh at the listening panel instead of landing back on the chat page.
        sendBroadcast(Intent(ACTION_STATE).setPackage(packageName).putExtra("finishUi", true))
        onCancel()
        PttAccessibilityService.lockScreen()
    }

    /** Called directly by the accessibility service (same process) for minimal press→mic latency. */
    fun dispatchDown() { if (Looper.myLooper() == Looper.getMainLooper()) onDown() else main.post { onDown() } }
    fun dispatchUp() { if (Looper.myLooper() == Looper.getMainLooper()) onUp() else main.post { onUp() } }

    private fun onDown() {
        if (state == State.SPEAKING) { onMute(); return }   // stop speech but keep the text up
        if (state != State.IDLE || armed) return
        armed = true
        // A new press continues any in-progress multi-click, so cancel the pending resolve — otherwise a
        // prior tap's window would fire mid-press and zero clickCount before startTurn can read it
        // (this is what makes "tap, then press-and-hold" detectable as a vision gesture).
        main.removeCallbacks(clickResolveRunnable)
        // Nothing engages here — neither the mic nor the panel is touched, so a quick or medium press
        // pops up nothing and lights no recording indicator. startTurn opens the mic and shows the
        // panel together, only once the press has lasted the hold threshold (a confirmed hold).
        // The tap-vs-hold cutoff is user-tunable (Config.holdThresholdMs, default 450ms). It must sit ABOVE
        // a natural single click (measured triple-click presses run ~280-500ms), so a sub-cutoff press pops
        // no panel and flashes no recording indicator.
        main.postDelayed(startTurnRunnable, cfg.holdThresholdMs.toLong())
    }

    /**
     * Open the mic. Called from [startTurn] the moment a hold commits — never before, so quick/medium
     * presses never open it (no recording-indicator flash on taps or tap-to-wake).
     *
     * Opened OFF the main thread. AudioRecord open on this device's VOICE_RECOGNITION source takes
     * ~300-400ms; doing it on the main thread stalls our accessibility key-event verdicts, so a rapid
     * multi-click's later presses time out and leak to the launcher (Android fallback-key → it
     * "selects" and launches the highlighted app). The worker is single-threaded, so this start stays
     * ordered ahead of the matching cancel / stopAndTranscribe. It fires as the listening panel appears,
     * so the user's reaction time before speaking covers the open latency in practice.
     *
     * Returns false if the recognizer failed synchronously (already flashed via [onMicStartFailed]); the
     * caller must then abandon the turn rather than surface the listening panel over the flash. The
     * AudioRecord path opens asynchronously, so its failure flashes later, on top of the panel.
     */
    private fun openMic(): Boolean {
        if (usingRecognizer) {
            // SpeechRecognizer must be driven from the main thread — it's lighter than AudioRecord anyway.
            try { srStt.start() } catch (e: Exception) { onMicStartFailed(e); return false }
        } else {
            worker.execute { runCatching { stt.start() }.onFailure { e -> main.post { onMicStartFailed(e) } } }
        }
        return true
    }

    /** Mic failed to open (permissions, model missing, device busy). Surface it and drop back to idle. */
    private fun onMicStartFailed(e: Throwable) {
        flash("⚠️  ${e.message}")
    }

    /** Discard the in-progress capture (cancel). Serialized on the worker for the AudioRecord path. */
    private fun cancelMic() {
        if (usingRecognizer) runCatching { srStt.cancel() }
        else worker.execute { runCatching { stt.cancel() } }
    }

    /** Fires only if still held past the threshold (a real hold, not a tap). Opens the mic + panel now. */
    private fun startTurn() {
        armed = false
        // Tap → then this held press = the vision gesture (one prior tap still pending in the window).
        if (clickCount == 1) { clickCount = 0; main.removeCallbacks(clickResolveRunnable); startVisionTurn(); return }
        clickCount = 0; main.removeCallbacks(clickResolveRunnable)   // a hold cancels any pending multi-click
        if (!cfg.isConfigured) {
            flash("⚠️  Set gateway URL + token in ClawPTT"); return
        }
        visionTurn = false; visionImagePath = null
        hapticTick()   // confirm the hold registered
        // Hold confirmed → open the mic now (nothing was captured before this point). A synchronous
        // failure has already flashed; don't paint LISTENING over it.
        if (!openMic()) return
        turnId++                          // begin a new turn; orphans any prior in-flight worker
        warmSocket()                      // handshake overlaps the recording instead of following it
        main.removeCallbacks(dismissRunnable)
        // The hold is confirmed — surface the listening panel now (nothing was shown before this point).
        if (!attached) showPanel()
        ui(State.LISTENING, "LISTENING", "🎙️  Listening…", "")
    }

    /** Vision turn: mic + live camera preview during the hold; release snaps the photo (see [onUp]). */
    private fun startVisionTurn() {
        if (!cfg.isConfigured) { flash("⚠️  Set gateway URL + token in ClawPTT"); return }
        visionTurn = true; visionImagePath = null; visionLatch = null
        hapticTick()   // confirm the vision hold registered
        Thread { runCatching { Motor.set(Motor.REAR) } }.start()   // rotate lens to the scene; settle overlaps the hold
        if (!openMic()) {   // synchronous mic failure (already flashed): not a vision turn after all — park the lens
            visionTurn = false
            Thread { runCatching { Motor.set(Motor.STOW) } }.start()
            return
        }
        turnId++
        warmSocket()
        main.removeCallbacks(dismissRunnable)
        showPanel("VISION", "👁  Vision…")   // always show the panel so the preview is visible
        ui(State.LISTENING, "VISION", "👁  Vision…", "")   // state stays LISTENING (release path), phase VISION
    }

    private fun onUp() {
        if (armed) {
            // Released before the hold threshold → a quick tap. Cancel the pending commit (nothing has
            // opened or been shown yet) and count the tap toward a multi-click gesture (2 = vision hint,
            // 3 = lock).
            armed = false
            main.removeCallbacks(startTurnRunnable)
            clickCount++
            main.removeCallbacks(clickResolveRunnable)
            main.postDelayed(clickResolveRunnable, MULTI_CLICK_WINDOW_MS)
            return
        }
        if (state != State.LISTENING) return
        val gen = turnId
        if (visionTurn) {
            // Snap the still now. Do NOT broadcast THINKING here — render(THINKING) would tear down the
            // panel's camera before the async capture finishes (the bug). The panel closes its own camera
            // after the shot and hands the path back via ACTION_VISION_IMAGE, which drives the transition.
            visionImagePath = null; visionLatch = CountDownLatch(1)
            sendBroadcast(Intent(ACTION_STATE).setPackage(packageName).putExtra("visionCapture", true).putExtra("turn", gen))
        } else {
            ui(State.THINKING, "THINKING", "⏳  Thinking…", "")
        }
        if (usingRecognizer) {
            pendingGen = gen            // the async onResult will carry this gen into handleTranscript
            srStt.stop()
        } else {
            worker.execute {
                val t0 = System.currentTimeMillis()
                try {
                    val t = stt.stopAndTranscribe()
                    main.post { handleTranscript(t, gen) }
                } catch (e: Exception) {
                    Log.w("ClawPTT", "STT failed in ${System.currentTimeMillis() - t0}ms: ${e.javaClass.simpleName}: ${e.message}")
                    if (gen == turnId) main.post { flash("⚠️  ${e.message}") }  // ignore errors from a canceled turn
                }
            }
        }
    }

    private fun handleTranscript(t: String, gen: Int) {
        if (gen != turnId) return                          // turn was canceled during transcription
        if (t.isBlank()) { flash("…didn't catch that"); return }
        lastTranscript = t; streamAccum = ""; cachedAudio = null; interrupted = false
        val vision = visionTurn
        // A plain (voice/typed/retried) turn owns no fresh photo: drop any path a prior vision turn left on
        // the bubble so its live broadcasts don't re-attach it (persistence gets image = null anyway).
        if (!vision) visionImagePath = null
        if (!vision) ui(State.THINKING, "THINKING", "⏳  Thinking…", "“$t”")   // vision: THINKING shown once the photo lands
        worker.execute {
            try {
                if (gen != turnId) return@execute             // canceled before the request started
                // Vision: wait for the freshly captured photo (shown in the bubble, sent this turn).
                val newImgPath = if (vision) awaitVisionImagePath() else null
                // Photo consumed: the vision gesture is over, so a later typed/retried turn runs as plain text.
                // (Guarded by gen — a cancel-then-new-vision-hold during the await must keep its own state.)
                if (vision && gen == turnId) { visionTurn = false; visionLatch = null }
                if (vision && newImgPath != null) cfg.setActiveImage(cfg.sessionKey, newImgPath)   // becomes the active photo
                // Follow-up turns re-attach the conversation's active photo so the model can still see it.
                val sendImgPath = newImgPath ?: cfg.activeImage(cfg.sessionKey)?.takeIf { File(it).exists() }
                val imgB64 = sendImgPath?.let {
                    runCatching { Base64.encodeToString(File(it).readBytes(), Base64.NO_WRAP) }.getOrNull()
                }
                if (vision) main.post { if (gen == turnId) ui(State.THINKING, "THINKING", "⏳  Thinking…", "“$t”", userImg = newImgPath) }
                val sb = StringBuilder()
                val sentenceBuf = StringBuilder()
                // Chunk whenever the engine can start speaking before the whole reply exists: the
                // system engine queues utterances itself, and buffered network providers are now
                // synthesized sentence-by-sentence so audio starts while the agent is still writing.
                val chunkTts = cfg.speakAloud && tts.supportsChunking()
                turnStreaming = true
                var announced = false
                var lastDisplay = 0L
                // Streaming-safety for chunked TTS: a delta may carry a partial `[[tts:…` tag or a MEDIA: line,
                // and sentence-splitting can't know what a half-arrived tag means. So the moment the accumulated
                // text contains "[[" (or a MEDIA: line) we stop feeding sentences to the TTS for this turn and
                // remember how much of the raw stream was already spoken (chunkedLen = the drained prefix). At
                // the end, ONLY the unspoken remainder (full.substring(chunkedLen)) goes through ReplyText and is
                // spoken as one piece — nothing is read twice, nothing is skipped, and a [[tts:text]] block (which
                // can only begin at or after that first "[[") is honoured because it lies inside the remainder.
                var chunkSafe = true
                var chunkedLen = 0

                // Speak what's buffered now rather than holding it for a chunk boundary that may be a
                // minute away. Called whenever the agent stops talking: at a tool call, and — sooner —
                // when the gateway marks its opening line complete. Both fire on the socket reader,
                // the same thread as the delta callback, so the buffer is safe.
                fun speakBuffered() {
                    if (!(chunkTts && chunkSafe && gen == turnId)) return
                    for (s in drainSentences(sentenceBuf)) tts.enqueue(stripMarkdown(s), false)
                    if (sentenceBuf.isNotEmpty()) {
                        tts.enqueue(stripMarkdown(sentenceBuf.toString()), false)
                        sentenceBuf.setLength(0)
                    }
                    tts.flushPending()
                }

                val full = transport.chatStream(t, imgB64, onStatus = { tool ->
                    // A tool call means the agent has stopped talking; this is what makes the opening
                    // "on it, let me look" audible during a long turn.
                    speakBuffered()
                    // Broadcast tool activity on its own channel. It must NOT be gated on THINKING:
                    // agents routinely write a sentence, then call a tool, then keep writing, and by
                    // then the state is SPEAKING. A blank name clears the line.
                    main.post {
                        if (gen == turnId) sendBroadcast(Intent(ACTION_TOOL).setPackage(packageName)
                            .putExtra("tool", tool))
                    }
                }, onImage = { path ->
                    // Arrives after the reply is stored (see Conversation.attachImage), and possibly
                    // after the page has moved on — so persist first, then tell the page if it's up.
                    if (gen == turnId) {
                        Conversation.attachImage(this, cfg.sessionKey, path)
                        main.post { sendBroadcast(Intent(ACTION_IMAGE).setPackage(packageName)
                            .putExtra("path", path)) }
                    }
                }, onSegmentEnd = { speakBuffered() }) { delta ->
                    if (gen != turnId) return@chatStream      // canceled mid-stream: stop updating/speaking
                    sb.append(delta); streamAccum = sb.toString()
                    val now = SystemClock.elapsedRealtime()
                    if (!announced || now - lastDisplay > 120) {
                        lastDisplay = now
                        // Live text: best-effort split so directives never flash on screen mid-stream.
                        val disp = stripMarkdown(ReplyText.split(sb.toString()).display)
                        if (!announced) { announced = true; main.post { answerBroadcast("SPEAKING", disp) } }
                        else main.post { streamText(disp) }
                    }
                    if (chunkTts) {
                        sentenceBuf.append(delta)
                        if (chunkSafe && ReplyText.hasDirectives(sb)) {
                            chunkSafe = false
                            chunkedLen = sb.length - sentenceBuf.length   // everything before the undrained tail was spoken
                        }
                        if (chunkSafe) for (s in drainSentences(sentenceBuf)) tts.enqueue(stripMarkdown(s), false)
                    }
                }

                turnStreaming = false
                if (gen != turnId) return@execute             // canceled just as the stream finished
                // Split once: display (shown/persisted) vs spoken (TTS). See ReplyText.
                val parts = ReplyText.split(full)
                val fullClean = stripMarkdown(parts.display)
                val spoken = stripMarkdown(parts.spoken)
                lastReply = spoken; lastShown = fullClean
                Conversation.add(this, cfg.sessionKey, Conversation.USER, t, image = newImgPath)
                Conversation.add(this, cfg.sessionKey, Conversation.ASSISTANT, fullClean)
                // Async: if you fired this and walked away (chat page not open), ping you with the result.
                if (cfg.notifyReplies && !attached) main.post { notifyReply(t, fullClean) }
                main.post { if (announced) streamText(fullClean) else answerBroadcast("SPEAKING", fullClean) }

                when {
                    // Stopped mid-stream: keep and show what arrived, but never begin speaking it.
                    // tts.stop() again because a chunked sentence may have been queued between the
                    // button press and this point.
                    interrupted -> { tts.stop(); main.post { enterRead() } }
                    !cfg.speakAloud -> {
                        main.post { enterRead() }                                          // text now; audio in background
                        if (cfg.preGenAudio && isNetworkTts()) cachedAudio = tts.fetchToCache(spoken)
                    }
                    // Chunked: the tail. Either the last partial sentence (no directives seen), or — if we
                    // stopped chunking — the whole unspoken remainder, split for directives. final -> onDone -> read
                    chunkTts -> tts.enqueue(
                        if (chunkSafe) stripMarkdown(sentenceBuf.toString())
                        else stripMarkdown(ReplyText.split(full.substring(chunkedLen.coerceAtMost(full.length))).spoken), true)
                    else -> tts.speak(spoken)                                             // Eleven / Venice / Kokoro / not-ready
                }
            } catch (e: Exception) {
                turnStreaming = false
                val canceled = gen != turnId ||
                    (e is java.io.IOException && e.message?.contains("canceled", true) == true)
                if (!canceled) Log.w("ClawPTT", "turn failed: ${e.javaClass.simpleName}: ${e.message}")
                // On cancel, whoever canceled (Stop -> read, Cancel -> dismiss) already set the UI.
                if (!canceled) main.post { flash("⚠️  ${e.message}") }
            }
        }
    }

    private fun streamText(text: String) {
        state = State.SPEAKING
        remember("SPEAKING", "", text)
        sendBroadcast(
            Intent(ACTION_STATE).setPackage(packageName)
                .putExtra("phase", "SPEAKING").putExtra("body", text)
                .putExtra("recap", lastTranscript).putExtra("done", false)
                .apply { visionImagePath?.let { putExtra("userImg", it) } }   // keep the photo on the bubble
        )
    }

    /** Pulls complete sentences out of the buffer, leaving any trailing partial. */
    private fun drainSentences(buf: StringBuilder): List<String> {
        val out = ArrayList<String>()
        while (true) {
            var end = -1
            for (i in 0 until buf.length) {
                val c = buf[i]
                if ((c == '.' || c == '!' || c == '?' || c == '\n') && i + 1 < buf.length &&
                    (buf[i + 1] == ' ' || buf[i + 1] == '\n')) { end = i + 1; break }
            }
            if (end == -1) break
            val s = buf.substring(0, end).trim()
            buf.delete(0, end)
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    /** Stop audio (and any in-flight stream) but keep the reply on screen. */
    /**
     * Opens the gateway socket while the user is still speaking.
     *
     * The handshake (TLS + connect frame + Ed25519 proof) costs ~2s on a cold socket, and it used to
     * land *after* transcription — pure dead time. Started at button-press it overlaps the recording
     * and is almost always finished before the transcript exists. Fire-and-forget on its own thread:
     * `ensureConnected` blocks, and the single-threaded worker is about to be busy with STT.
     */
    private fun warmSocket() {
        if (cfg.transport != Config.Transport.WS) return
        Thread({ runCatching { wsOperator.ensureConnected() } }, "clawptt-ws-warm")
            .apply { isDaemon = true }.start()
    }

    private fun onMute() {
        interrupted = true          // the worker must not speak a turn the user just stopped
        transport.cancel()
        tts.stop()
        if (streamAccum.isNotBlank()) {
            // Whatever arrived so far, in both forms (a mute after the stream finished re-derives the same values).
            val p = ReplyText.split(streamAccum)
            lastReply = stripMarkdown(p.spoken); lastShown = stripMarkdown(p.display)
        }
        enterRead()
    }

    /** Speak (or replay) the current answer on demand — works even if auto-speak is off. */
    private fun onSpeak() {
        if (lastReply.isBlank()) return
        tts.stop()
        answerBroadcast("SPEAKING", lastShown)   // show the display form, speak the spoken form
        val c = cachedAudio
        worker.execute {
            try { if (c != null && c.exists()) tts.playCached(c) else tts.speak(lastReply) }
            catch (e: Exception) { Log.w("ClawPTT", "replay failed: ${e.javaClass.simpleName}: ${e.message}"); main.post { flash("⚠️  ${e.message}") } }
        }
    }

    /** Replay a specific answer (long-press → Play again on the chat page). Audio only, no state change. */
    private fun onSpeakText(text: String) {
        if (text.isBlank()) return
        tts.stop()
        worker.execute {
            try { tts.speak(text) }
            catch (e: Exception) { Log.w("ClawPTT", "playback failed: ${e.javaClass.simpleName}: ${e.message}") }
        }
    }

    private fun enterRead() {
        answerBroadcast("READ", lastShown)
        main.removeCallbacks(dismissRunnable)
        if (!attached) main.postDelayed(dismissRunnable, READ_TIMEOUT_MS)  // page stays; nothing to dismiss
    }

    private fun answerBroadcast(phase: String, answer: String) {
        state = if (phase == "SPEAKING") State.SPEAKING else State.IDLE
        remember(phase, "", answer)
        sendBroadcast(
            Intent(ACTION_STATE).setPackage(packageName)
                .putExtra("phase", phase).putExtra("body", answer)
                .putExtra("recap", lastTranscript).putExtra("done", false)
                .apply { visionImagePath?.let { putExtra("userImg", it) } }
        )
        updateNotif()
    }

    private fun onCancel() {
        if (armed) {
            armed = false
            main.removeCallbacks(startTurnRunnable)   // pre-hold cancel: nothing opened yet, just drop the commit
        }
        if (visionTurn) { visionTurn = false; visionLatch?.countDown(); Thread { runCatching { Motor.set(Motor.STOW) } }.start() }
        visionLatch = null; visionImagePath = null   // (done() clears the path too; be explicit on cancel)
        turnId++                        // orphan the in-flight turn: late transcript/stream is discarded
        when (state) {
            // LISTENING: safe to hard-stop capture. THINKING: don't touch file-STT mid-transcribe
            // (avoids a recognizer.close() race) — the gen guard drops its result; just cancel any
            // recognizer + gateway call. SPEAKING: cancel the stream and stop audio. Dropping the socket is
            // all HTTP offers — slash commands like /stop aren't honoured on this ingress (verified).
            State.LISTENING -> cancelMic()
            State.THINKING -> { if (usingRecognizer) srStt.cancel(); transport.cancel() }
            State.SPEAKING -> { transport.cancel(); tts.stop() }
            else -> {}
        }
        done()
    }

    // ---- UI (PttActivity) ----
    private fun showPanel(phase: String = "LISTENING", status: String = "🎙️  Listening…") {
        runCatching {
            startActivity(
                Intent(this, PttActivity::class.java)
                    .putExtra("status", status).putExtra("phase", phase)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        }
    }

    private fun ui(s: State, phase: String, status: String, body: String, userImg: String? = null) {
        state = s
        remember(phase, status, body)
        val i = Intent(ACTION_STATE).setPackage(packageName)
            .putExtra("phase", phase).putExtra("status", status).putExtra("body", body).putExtra("done", false)
        if (userImg != null) i.putExtra("userImg", userImg)   // vision turn: the chat page shows the photo
        sendBroadcast(i)
        updateNotif()
    }

    private fun remember(phase: String, status: String, body: String) {
        lastPhase = phase; lastStatus = status; lastBody = body
    }

    /** Re-emit the current live state so a page that just attached (mid-turn) can sync to it. */
    private fun replayState() {
        if (lastPhase.isEmpty() || lastPhase == "MSG") return
        sendBroadcast(
            Intent(ACTION_STATE).setPackage(packageName)
                .putExtra("phase", lastPhase).putExtra("status", lastStatus)
                .putExtra("body", lastBody).putExtra("recap", lastTranscript).putExtra("done", false)
                .apply { visionImagePath?.let { putExtra("userImg", it) } }
        )
    }

    private fun flash(msg: String) {
        state = State.IDLE
        remember("MSG", msg, "")   // so a later attach doesn't replay a stale live phase
        sendBroadcast(
            Intent(ACTION_STATE).setPackage(packageName)
                .putExtra("phase", "MSG").putExtra("status", msg).putExtra("body", "").putExtra("done", false)
        )
        main.postDelayed(dismissRunnable, 1600)
    }

    private fun done() {
        main.removeCallbacks(dismissRunnable)
        state = State.IDLE
        remember("", "", "")   // turn over: nothing to replay to a page that attaches next
        visionImagePath = null   // the photo leaves the bubble with the turn; the next turn must not inherit it
        sendBroadcast(Intent(ACTION_STATE).setPackage(packageName).putExtra("done", true))
        updateNotif()
    }

    private fun startForegroundCompat() {
        val n = buildNotif(notifTitle())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(NOTIF_ID, n)
    }

    private fun notifTitle() = when (state) {
        State.LISTENING -> "openclaw is listening"
        State.THINKING -> "Thinking…"
        State.SPEAKING -> "Speaking"
        else -> "openclaw ready"
    }

    private fun updateNotif() =
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotif(notifTitle()))

    private fun buildNotif(title: String): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, PttActivity::class.java).putExtra("phase", "IDLE").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, PttService::class.java).setAction(ACTION_STOP), flags)
        val rv = RemoteViews(packageName, R.layout.notification_ptt).apply {
            setTextViewText(R.id.n_title, title)
            setOnClickPendingIntent(R.id.n_stop, stop)
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentIntent(open)
            .setOngoing(true)
            .setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomContentView(rv)
            .build()
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "ClawPTT", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(   // reply-ready alerts (async): allowed to make noise
            NotificationChannel(CHANNEL_REPLY, "Replies", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    /**
     * Post the finished reply as a tappable notification for the async case (fire a task, pocket the
     * R1). Only when the user isn't already watching the chat page. Tap opens the conversation.
     */
    private fun notifyReply(question: String, reply: String) {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 2,
            Intent(this, ConversationActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags)
        val n = Notification.Builder(this, CHANNEL_REPLY)
            .setSmallIcon(R.drawable.ic_chat)
            .setContentTitle(question.take(60).ifBlank { "openclaw" })
            .setContentText(reply.take(120))
            .setStyle(Notification.BigTextStyle().bigText(reply.take(1200)))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_REPLY_ID, n)
    }

    /**
     * The task was swiped away. The service deliberately survives (the side button must keep working
     * from anywhere), but audio should not outlive the app the user just dismissed — otherwise the
     * only way to silence it is the notification's Stop.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        interrupted = true
        runCatching { tts.stop() }
    }

    override fun onDestroy() {
        instance = null
        main.removeCallbacks(dismissRunnable)
        main.removeCallbacks(startTurnRunnable); main.removeCallbacks(clickResolveRunnable)
        runCatching { wsOperator.disconnect() }
        worker.shutdownNow()   // drop any queued STT/gateway work; the engines are released below
        tts.shutdown()
        runCatching { srStt.destroy() }
        runCatching { stt.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
