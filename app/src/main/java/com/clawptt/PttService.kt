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
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import java.util.concurrent.Executors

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
        const val ACTION_RESET = "com.clawptt.RESET"     // New chat: next hold is a fresh one-off panel
        const val ACTION_SEND_TEXT = "com.clawptt.SEND_TEXT"  // typed message from the chat page
        const val ACTION_RETRY = "com.clawptt.RETRY"          // re-ask the last question (re-attaches the active photo)
        const val ACTION_VISION_IMAGE = "com.clawptt.VISION_IMAGE"       // panel → service: captured photo path
        const val ACTION_VISION_NO_CAMERA = "com.clawptt.VISION_NO_CAMERA" // panel → service: camera unavailable
        private const val CHANNEL = "clawptt"
        private const val CHANNEL_REPLY = "clawptt_replies"
        private const val NOTIF_ID = 42
        private const val NOTIF_REPLY_ID = 43
        // Tap-vs-hold cutoff is user-tunable (Config.holdThresholdMs, default 450ms). It must sit ABOVE a
        // natural single click (measured triple-click presses run ~280-500ms). Nothing shows or records
        // before it — the panel and mic engage only at commit (see startTurn), so a sub-cutoff press pops
        // no panel and flashes no recording indicator.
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
    @Volatile private var turnsThisSession = 0      // >=1 means a follow-up should open the chat page
    @Volatile private var lastReply = ""
    @Volatile private var lastTranscript = ""
    @Volatile private var streamAccum = ""
    // Last live UI state, replayed to a page that attaches mid-turn (it misses the first broadcast).
    @Volatile private var lastPhase = ""
    @Volatile private var lastStatus = ""
    @Volatile private var lastBody = ""
    @Volatile private var cachedAudio: java.io.File? = null
    private fun isNetworkTts() = cfg.ttsMode == Config.TtsMode.KOKORO ||
        cfg.ttsMode == Config.TtsMode.ELEVENLABS || cfg.ttsMode == Config.TtsMode.VENICE
    private var clickCount = 0                       // quick taps accumulating toward a multi-click gesture
    @Volatile private var listeningShown = false    // optimistic listening screen up (revert if it's only a tap)
    @Volatile private var micOpened = false         // mic opened for this turn (at commit, in startTurn)
    @Volatile private var visionTurn = false        // this turn also snaps a photo (tap-then-hold gesture)
    @Volatile private var visionImagePath: String? = null   // captured photo path, set by the panel on release
    @Volatile private var visionLatch: java.util.concurrent.CountDownLatch? = null   // release worker waits on the photo
    // The conversation's "active" photo (re-attached to follow-ups so the model keeps seeing it) lives in
    // Config keyed by session — see cfg.activeImage/setActiveImage — so the chat page + panel chips share it.
    private var snapPhase = ""; private var snapBody = ""; private var snapRecap = ""   // UI to restore on a tap
    private val startTurnRunnable = Runnable { startTurn() }
    private val clickResolveRunnable = Runnable { resolveClicks() }
    private val dismissRunnable = Runnable { done() }

    private lateinit var cfg: Config
    private lateinit var stt: SttEngine
    private lateinit var srStt: SpeechRecognizerStt
    private lateinit var tts: TtsEngine
    private lateinit var gateway: GatewayClient
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private val vibrator by lazy {
        if (Build.VERSION.SDK_INT >= 31) getSystemService(VibratorManager::class.java)?.defaultVibrator
        else @Suppress("DEPRECATION") getSystemService(Vibrator::class.java)
    }
    // The R1's ROM doesn't register a framework vibrator, so use the framework API when it actually works
    // (a real device like the Pixel port) and fall back to the root sysfs node ([Haptics]) on the R1.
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
        tts = TtsEngine(this, cfg).also { it.init() }
        tts.onDone = { main.post { if (state == State.SPEAKING) enterRead() } }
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
            ACTION_RESET -> turnsThisSession = 0   // a new chat mints a new session key, which has no active image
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
        gateway.cancel(); tts.stop()
        turnId++
        handleTranscript(t, turnId)
    }

    /** A typed message from the chat page: skip STT and run it as a turn. */
    private fun onTextMessage(text: String?) {
        val t = text?.trim().orEmpty()
        if (t.isBlank()) return
        if (state != State.IDLE) { flash("…finish the current reply first"); return }
        if (!cfg.isConfigured) { flash("⚠️  Set gateway URL + token in ClawPTT"); return }
        turnId++                       // new turn; handleTranscript broadcasts THINKING + streams
        handleTranscript(t, turnId)
    }

    /** Fired once the quiet window passes with no further tap — act on the accumulated click count. */
    private fun resolveClicks() {
        val n = clickCount; clickCount = 0
        when (n) {
            2 -> onDoubleClick()   // reserved: camera vision mode
            3 -> lockDisplay()
            // 1 (single tap) and 4+ : no-op
        }
    }

    /** Two quick taps (no hold) — hint the real vision gesture: tap, then press-and-HOLD the 2nd press. */
    private fun onDoubleClick() {
        main.post { Toast.makeText(this, "Vision: tap, then hold to snap + ask", Toast.LENGTH_SHORT).show() }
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
        runCatching { visionLatch?.await(5, java.util.concurrent.TimeUnit.SECONDS) }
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
        armed = true; listeningShown = false; micOpened = false
        // A new press continues any in-progress multi-click, so cancel the pending resolve — otherwise a
        // prior tap's window would fire mid-press and zero clickCount before startTurn can read it
        // (this is what makes "tap, then press-and-hold" detectable as a vision gesture).
        main.removeCallbacks(clickResolveRunnable)
        snapPhase = lastPhase; snapBody = lastBody; snapRecap = lastTranscript   // to restore if it's only a tap
        // Nothing engages here — neither the mic nor the panel is touched, so a quick or medium press
        // pops up nothing and lights no recording indicator. startTurn opens the mic and shows the
        // panel together, only once the press has lasted the hold threshold (a confirmed hold).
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
     */
    private fun openMic() {
        if (micOpened) return
        if (usingRecognizer) {
            // SpeechRecognizer must be driven from the main thread — it's lighter than AudioRecord anyway.
            try { srStt.start() } catch (e: Exception) { onMicStartFailed(e); return }
        } else {
            worker.execute { runCatching { stt.start() }.onFailure { e -> main.post { onMicStartFailed(e) } } }
        }
        micOpened = true
    }

    /** Mic failed to open (permissions, model missing, device busy). Undo the armed press cleanly. */
    private fun onMicStartFailed(e: Throwable) {
        if (!armed && state != State.LISTENING) return
        armed = false; micOpened = false
        main.removeCallbacks(startTurnRunnable)
        if (listeningShown) restorePriorUi()
        flash("⚠️  ${e.message}")
    }

    /** Discard the in-progress capture (tap / cancel). Serialized on the worker for the AudioRecord path. */
    private fun cancelMic() {
        if (usingRecognizer) runCatching { srStt.cancel() }
        else worker.execute { runCatching { stt.cancel() } }
    }

    /** Revert to whatever was showing before the press, if a panel was surfaced (defensive; see [listeningShown]). */
    private fun restorePriorUi() {
        listeningShown = false
        when (snapPhase) {
            "SPEAKING", "READ" -> answerBroadcast(snapPhase, snapBody)   // re-show the answer screen + its recap
            else -> ui(State.IDLE, "IDLE", "", "")                       // ready screen / nothing meaningful
        }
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
        openMic()   // hold confirmed → open the mic now (nothing was captured before this point)
        turnId++                          // begin a new turn; orphans any prior in-flight worker
        main.removeCallbacks(dismissRunnable)
        // The hold is confirmed — surface the listening panel now (nothing was shown before this point).
        if (!attached) showPanel()
        ui(State.LISTENING, "LISTENING", "🎙️  Listening…", "")
        listeningShown = false
    }

    /** Vision turn: mic + live camera preview during the hold; release snaps the photo (see [onUp]). */
    private fun startVisionTurn() {
        if (!cfg.isConfigured) { flash("⚠️  Set gateway URL + token in ClawPTT"); return }
        visionTurn = true; visionImagePath = null; visionLatch = null; micOpened = false
        hapticTick()   // confirm the vision hold registered
        Thread { runCatching { Motor.set(Motor.REAR) } }.start()   // rotate lens to the scene; settle overlaps the hold
        openMic()
        turnId++
        main.removeCallbacks(dismissRunnable)
        showPanel("VISION", "👁  Vision…")   // always show the panel so the preview is visible
        ui(State.LISTENING, "VISION", "👁  Vision…", "")   // state stays LISTENING (release path), phase VISION
    }

    private fun onUp() {
        if (armed) {
            // Released before the hold threshold → a quick tap. Cancel the pending mic-open + listening UI,
            // discard the capture, and count the tap toward a multi-click gesture (2 = vision, 3 = lock).
            armed = false
            main.removeCallbacks(startTurnRunnable)
            if (micOpened) { cancelMic(); micOpened = false }   // only if the pre-warm already opened it
            if (listeningShown) restorePriorUi()   // (no panel is shown before commit, so normally a no-op)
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
            visionImagePath = null; visionLatch = java.util.concurrent.CountDownLatch(1)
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
                    android.util.Log.i("ClawPTT", "STT ok in ${System.currentTimeMillis() - t0}ms text=\"${t.take(80)}\"")
                    main.post { handleTranscript(t, gen) }
                } catch (e: Exception) {
                    android.util.Log.w("ClawPTT", "STT failed in ${System.currentTimeMillis() - t0}ms: ${e.javaClass.simpleName}: ${e.message}")
                    if (gen == turnId) main.post { flash("⚠️  ${e.message}") }  // ignore errors from a canceled turn
                }
            }
        }
    }

    private fun handleTranscript(t: String, gen: Int) {
        if (gen != turnId) return                          // turn was canceled during transcription
        if (t.isBlank()) { flash("…didn't catch that"); return }
        lastTranscript = t; streamAccum = ""; cachedAudio = null
        val vision = visionTurn
        if (!vision) ui(State.THINKING, "THINKING", "⏳  Thinking…", "“$t”")   // vision: THINKING shown once the photo lands
        worker.execute {
            try {
                if (gen != turnId) return@execute             // canceled before the request started
                // Vision: wait for the freshly captured photo (shown in the bubble, sent this turn).
                val newImgPath = if (vision) awaitVisionImagePath() else null
                if (vision && newImgPath != null) cfg.setActiveImage(cfg.sessionKey, newImgPath)   // becomes the active photo
                // Follow-up turns re-attach the conversation's active photo so the model can still see it.
                val sendImgPath = newImgPath ?: cfg.activeImage(cfg.sessionKey)?.takeIf { java.io.File(it).exists() }
                val imgB64 = sendImgPath?.let {
                    runCatching { android.util.Base64.encodeToString(java.io.File(it).readBytes(), android.util.Base64.NO_WRAP) }.getOrNull()
                }
                if (vision) main.post { if (gen == turnId) ui(State.THINKING, "THINKING", "⏳  Thinking…", "“$t”", userImg = newImgPath) }
                val sb = StringBuilder()
                val sentenceBuf = StringBuilder()
                val chunkTts = cfg.speakAloud && cfg.ttsMode == Config.TtsMode.SYSTEM && tts.isReady()
                var announced = false
                var lastDisplay = 0L

                val full = gateway.chatStream(t, imgB64, onStatus = { tool ->
                    // Agent is running a tool before it starts writing — surface it on the Thinking screen.
                    main.post { if (gen == turnId && state == State.THINKING) ui(State.THINKING, "THINKING", "🔧  $tool", "“$t”") }
                }) { delta ->
                    if (gen != turnId) return@chatStream      // canceled mid-stream: stop updating/speaking
                    sb.append(delta); streamAccum = sb.toString()
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (!announced || now - lastDisplay > 120) {
                        lastDisplay = now
                        val disp = stripMarkdown(sb.toString())
                        if (!announced) { announced = true; main.post { answerBroadcast("SPEAKING", disp) } }
                        else main.post { streamText(disp) }
                    }
                    if (chunkTts) {
                        sentenceBuf.append(delta)
                        for (s in drainSentences(sentenceBuf)) tts.enqueue(stripMarkdown(s), false)
                    }
                }

                if (gen != turnId) return@execute             // canceled just as the stream finished
                val fullClean = stripMarkdown(full)
                lastReply = fullClean
                History.add(this, t, fullClean)
                Conversation.add(this, cfg.sessionKey, Conversation.USER, t, image = newImgPath)
                Conversation.add(this, cfg.sessionKey, Conversation.ASSISTANT, fullClean)
                // Async: if you fired this and walked away (chat page not open), ping you with the result.
                if (cfg.notifyReplies && !attached) main.post { notifyReply(t, fullClean) }
                turnsThisSession++                            // a completed turn -> follow-ups open the chat page
                main.post { if (announced) streamText(fullClean) else answerBroadcast("SPEAKING", fullClean) }

                when {
                    !cfg.speakAloud -> {
                        main.post { enterRead() }                                          // text now; audio in background
                        if (cfg.preGenAudio && isNetworkTts()) cachedAudio = tts.fetchToCache(fullClean)
                    }
                    chunkTts -> tts.enqueue(stripMarkdown(sentenceBuf.toString()), true)  // final -> onDone -> read
                    else -> tts.speak(fullClean)                                          // Eleven / Venice / Kokoro / not-ready
                }
            } catch (e: Exception) {
                val canceled = gen != turnId ||
                    (e is java.io.IOException && e.message?.contains("canceled", true) == true)
                if (!canceled) android.util.Log.w("ClawPTT", "turn failed: ${e.javaClass.simpleName}: ${e.message}")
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
    private fun onMute() {
        gateway.cancel()
        tts.stop()
        if (streamAccum.isNotBlank()) lastReply = stripMarkdown(streamAccum)
        enterRead()
    }

    /** Speak (or replay) the current answer on demand — works even if auto-speak is off. */
    private fun onSpeak() {
        if (lastReply.isBlank()) return
        tts.stop()
        answerBroadcast("SPEAKING", lastReply)
        val c = cachedAudio
        worker.execute {
            try { if (c != null && c.exists()) tts.playCached(c) else tts.speak(lastReply) }
            catch (e: Exception) { android.util.Log.w("ClawPTT", "replay failed: ${e.javaClass.simpleName}: ${e.message}"); main.post { flash("⚠️  ${e.message}") } }
        }
    }

    /** Replay a specific answer (long-press → Play again on the chat page). Audio only, no state change. */
    private fun onSpeakText(text: String) {
        if (text.isBlank()) return
        tts.stop()
        worker.execute {
            try { tts.speak(text) }
            catch (e: Exception) { android.util.Log.w("ClawPTT", "playback failed: ${e.javaClass.simpleName}: ${e.message}") }
        }
    }

    private fun enterRead() {
        answerBroadcast("READ", lastReply)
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
            main.removeCallbacks(startTurnRunnable)
            if (micOpened) { cancelMic(); micOpened = false }   // pre-hold cancel: drop any early pre-warm
        }
        if (visionTurn) { visionTurn = false; visionLatch?.countDown(); Thread { runCatching { Motor.set(Motor.STOW) } }.start() }
        turnId++                        // orphan the in-flight turn: late transcript/stream is discarded
        when (state) {
            // LISTENING: safe to hard-stop capture. THINKING: don't touch file-STT mid-transcribe
            // (avoids a recognizer.close() race) — the gen guard drops its result; just cancel any
            // recognizer + gateway call. SPEAKING: cancel the stream and stop audio.
            State.LISTENING -> cancelMic()
            State.THINKING -> { if (usingRecognizer) srStt.cancel(); gateway.cancel() }
            State.SPEAKING -> { gateway.cancel(); tts.stop() }
            else -> {}
        }
        done()
    }

    /** Opens the persistent chat page (follow-up turns / hand-off). Same background-start path as showPanel. */
    private fun openChat() {
        runCatching {
            startActivity(
                Intent(this, ConversationActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        }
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

    override fun onDestroy() {
        instance = null
        main.removeCallbacks(dismissRunnable)
        tts.shutdown()
        runCatching { srStt.destroy() }
        runCatching { stt.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
