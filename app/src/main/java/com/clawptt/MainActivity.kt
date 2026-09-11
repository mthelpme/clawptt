package com.clawptt

import android.Manifest
import android.content.Intent
import android.speech.RecognitionService
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.IntentFilter
import android.os.Bundle
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.view.KeyEvent
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.app.ActivityCompat
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/** Carded openclaw settings. Sage = STT/input, terracotta = TTS/output. */
class MainActivity : AppCompatActivity() {

    private lateinit var cfg: Config
    private lateinit var scroll: ScrollView   // settings list — the R1 wheel scrolls it
    private val C = { id: Int -> Ui.col(this, id) }
    private fun dp(v: Float) = Ui.dp(this, v)
    private val revealed = mutableSetOf<String>()

    private lateinit var content: LinearLayout
    private lateinit var connDot: View
    private lateinit var connText: TextView
    private var connHost: String? = null      // baseUrl the header label was last built for (null = never)
    private var voskStatus: String = ""

    // Haptics.available() shells out to `su` (root prompt on first use) and caches the answer. Calling
    // it from render() ← onResume froze the UI thread on the very first Settings open. So the probe
    // runs once on a background thread from onCreate; until it lands, deviceHasVibrator() answers
    // from the framework alone (the toggle simply stays hidden a moment longer on the R1).
    @Volatile private var hapticsProbed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cfg = Config(this)

        // Match the system bars to the app background instead of the Material3 light-theme purple.
        window.statusBarColor = C(R.color.oc_bg)
        window.navigationBarColor = C(R.color.oc_bg)
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
            .isAppearanceLightStatusBars = false   // light icons on the dark bar

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C(R.color.oc_bg))
        }
        root.addView(header())
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(26f), 0, dp(26f), dp(20f))
        }
        scroll = ScrollView(this).apply { addView(content); isVerticalScrollBarEnabled = true }
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)
        // Warm the sysfs-vibrator probe off-thread (see hapticsProbed), then re-render once known so
        // the "Haptic feedback" toggle appears without ever blocking the first paint on a root prompt.
        Thread {
            Haptics.available()
            hapticsProbed = true
            runOnUiThread { if (!isFinishing) render() }
        }.start()
        render()
    }

    /** Pairing progresses asynchronously on the service's socket, so re-render as its state moves. */
    private val wsReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            wsState = i?.getStringExtra("wsState") ?: wsState
            wsDetail = i?.getStringExtra("wsDetail")
            render()
        }
    }
    private var wsState: String = WsClient.State.IDLE.name
    private var wsDetail: String? = null

    override fun onResume() {
        super.onResume()
        val f = IntentFilter(PttService.ACTION_WS_STATE)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(wsReceiver, f, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(wsReceiver, f)
        render()
    }

    override fun onPause() {
        super.onPause()
        runCatching { unregisterReceiver(wsReceiver) }
    }

    /** Never blocks: consults the cached root probe only once the onCreate thread has completed it. */
    private fun deviceHasVibrator(): Boolean {
        val fw = runCatching {
            val v = if (Build.VERSION.SDK_INT >= 31) getSystemService(VibratorManager::class.java)?.defaultVibrator
            else @Suppress("DEPRECATION") getSystemService(Vibrator::class.java)
            v?.hasVibrator() == true
        }.getOrDefault(false)
        // R1: framework vibrator absent, but the root sysfs node works. Unknown yet → treat as absent
        // (hide the toggle) rather than call Haptics.available() and stall the main thread on `su`.
        return fw || (hapticsProbed && Haptics.available())
    }

    /** The R1 wheel (remapped to VOLUME_UP/DOWN) scrolls the settings list, honoring natural scrolling. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    val up = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP
                    val d = dp(96f)
                    scroll.smoothScrollBy(0, (if (up) -d else d).let { if (cfg.naturalScroll) -it else it })
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // ---------- header / footer ----------
    private fun header(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(26f), dp(24f), dp(26f), dp(16f))
        }
        row.addView(ImageView(this).apply { setImageResource(R.drawable.mascot); scaleType = ImageView.ScaleType.FIT_CENTER },
            LinearLayout.LayoutParams(dp(52f), dp(52f)).apply { rightMargin = dp(12f) })
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(this).apply {
            text = "openclaw"; typeface = Ui.figtreeBold(this@MainActivity)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f); setTextColor(C(R.color.oc_accent_pale))
        })
        val cr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        connDot = View(this).apply { background = Ui.pill(C(R.color.oc_text_quaternary)) }
        connText = TextView(this).apply {
            typeface = Ui.figtreeSemibold(this@MainActivity); setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(C(R.color.oc_text_tertiary))
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            // text is filled by refreshHostLabel() from render(), so it tracks host edits live
        }
        cr.addView(connDot, LinearLayout.LayoutParams(dp(9f), dp(9f)).apply { rightMargin = dp(7f) })
        cr.addView(connText)
        col.addView(cr)
        row.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))   // takes the slack, pushes buttons right
        row.addView(btn("Chat", 0, C(R.color.oc_text_secondary), C(R.color.oc_stroke)) {
            finish()   // settings sits on top of the chat home; just drop back to it
        }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(16f), dp(9f), dp(16f), dp(9f))
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(8f) })
        row.addView(btn("Test", C(R.color.oc_accent), C(R.color.oc_on_accent)) { testConnection() }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(16f), dp(9f), dp(16f), dp(9f))
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(8f) })
        return row
    }

    /**
     * Header host label. Rebuilt only when cfg.baseUrl differs from what it was last built for, so
     * editing the host updates it immediately (and resets the dot — the old Connected/Offline verdict
     * no longer applies) while an unrelated re-render (toggle, onResume) keeps a Test result on screen.
     */
    private fun refreshHostLabel() {
        if (connHost == cfg.baseUrl) return
        connHost = cfg.baseUrl
        connText.text = if (cfg.baseUrl.isBlank()) "Not configured" else host(cfg.baseUrl)
        connDot.background = Ui.pill(C(R.color.oc_text_quaternary))
    }

    // ---------- render body ----------
    private fun render() {
        refreshHostLabel()
        content.removeAllViews()

        sectionHeader("Gateway")
        content.addView(valueRow("openclaw host", cfg.baseUrl.ifBlank { "Not set" }, mono = true) {
            edit("openclaw host", cfg.baseUrl, false) { cfg.baseUrl = it.trimEnd('/'); GatewayCatalog.clear(); render() }
        })
        content.addView(gap(10))
        content.addView(maskedRow("Gateway token", cfg.token, "gwTok") {
            edit("Gateway token", cfg.token, true) { cfg.token = it; GatewayCatalog.clear(); render() }
        })
        content.addView(gap(10))
        content.addView(valueRow("Agent", cfg.model, mono = true) { pickAgent() })
        content.addView(gap(10))
        content.addView(valueRow("Model override", cfg.underlyingModel.ifBlank { "Agent default" }, mono = true) {
            edit("Underlying model (x-openclaw-model)", cfg.underlyingModel, false) { cfg.underlyingModel = it.trim(); render() }
        })
        content.addView(gap(10))
        // Labelled "Session agent" because the row above is already "Agent" (the model picker).
        // This one only chooses the agent segment of the session key and chat.send's agentId.
        content.addView(valueRow("Session agent", cfg.agentId.ifBlank { "gateway default" }) {
            edit("Session agent id", cfg.agentId, false) { cfg.agentId = it.trim(); render() }
        })
        content.addView(hint("Which gateway agent this device talks to, and which agent its sessions are filed under. Blank uses the gateway's default."))
        content.addView(gap(10))
        // The system prompt is shown only on HTTP, the one transport that can carry it: chat.send's
        // schema has no field for a prompt, so on the socket this box would be a control that does
        // nothing. There the prompt lives gateway-side, in the clawptt-prompt plugin.
        if (cfg.transport == Config.Transport.WS) {
            content.addView(caption(
                "Reply style is set on the gateway by the clawptt-prompt plugin, which matches this " +
                "device's \":clawptt:\" session key. The socket protocol has no per-turn prompt field.",
                C(R.color.oc_text_quaternary)))
        } else {
            content.addView(valueRow("System prompt", cfg.systemPrompt.let { if (it.length > 72) it.take(72).trimEnd() + "…" else it }) {
                edit("System prompt", cfg.systemPrompt, false, multiline = true) { cfg.systemPrompt = it.trim(); render() }
            })
            content.addView(hint("Sent with every HTTP turn. Default is tuned for short, spoken replies on the R1. Clear the box to restore the default."))
        }
        content.addView(gap(10))
        content.addView(sliderRow("Max reply length", "Longest spoken reply the gateway may return",
            0f, 1500f, 50f, cfg.maxReplyTokens.toFloat(), { if (it.toInt() == 0) "Unlimited" else "${it.toInt()} tokens" }) { cfg.maxReplyTokens = it.toInt() })
        content.addView(hint("Caps how long a spoken reply can be (max_completion_tokens). Shorter = faster to hear."))
        content.addView(gap(10))
        transportRows()

        sectionHeader("Speech to text")
        content.addView(sttPicker())
        content.addView(hint(sttDesc()))
        sttFields()
        content.addView(gap(10))
        content.addView(valueRow("Transcription language", cfg.sttLanguage.ifBlank { "Auto-detect" }, mono = true) {
            edit("Language code (e.g. en, es) — blank to auto-detect", cfg.sttLanguage, false) { cfg.sttLanguage = it.trim(); render() }
        })
        content.addView(hint("Pin the Whisper language so a silent pause can't flip the transcript (blank = auto-detect)."))

        sectionHeader("Text to speech")
        content.addView(ttsPicker())
        content.addView(hint(ttsDesc()))
        ttsFields()

        sectionHeader("Appearance")
        content.addView(sliderRow("Chat text size", "Message text on the conversation page",
            0.8f, 1.8f, 0.1f, cfg.chatTextScale, { "${Math.round(it * 100)}%" }) { cfg.chatTextScale = it })

        sectionHeader("Behavior")
        content.addView(toggleRow("Live transcript preview", "Show words as you speak (on-device Vosk) while a cloud Whisper engine does the accurate final. Needs the Vosk model.", cfg.livePreview) { cfg.livePreview = it })
        content.addView(gap(10))
        content.addView(toggleRow("Natural scrolling", "Reverse the wheel — move it up to scroll the page down (Apple-style)", cfg.naturalScroll) { cfg.naturalScroll = it })
        content.addView(gap(10))
        content.addView(sliderRow("Hold to talk", "How long to hold the side button before it starts listening",
            250f, 1200f, 50f, cfg.holdThresholdMs.toFloat(), { "${it.toInt()} ms" }) { cfg.holdThresholdMs = it.toInt() })
        content.addView(gap(10))
        if (deviceHasVibrator()) {   // framework vibrator, or the R1's root sysfs node — hide the toggle only when neither exists
            content.addView(toggleRow("Haptic feedback", "Buzz when a hold registers and when a photo snaps", cfg.haptics) { cfg.haptics = it })
            content.addView(gap(10))
        }
        content.addView(toggleRow("Speak replies aloud", "Off shows text only", cfg.speakAloud) { cfg.speakAloud = it })
        content.addView(gap(10))
        content.addView(toggleRow("Hide agent commentary", "Keep the opening reply and the answer; drop the \"let me check…\" narration between tool calls", cfg.hideCommentary) { cfg.hideCommentary = it })
        content.addView(toggleRow("Reply notifications", "Ping when the agent finishes if you've navigated away", cfg.notifyReplies) { cfg.notifyReplies = it })
        content.addView(gap(10))
        content.addView(toggleRow("Pre-generate audio", "Text-only: ready the play button in the background", cfg.preGenAudio) { cfg.preGenAudio = it })
        content.addView(gap(10))
        content.addView(toggleRow("Buffer on cellular", "Smoother network TTS on mobile data (waits for the full clip)", cfg.bufferOnCellular) { cfg.bufferOnCellular = it })

        sectionHeader("Power saver")
        content.addView(toggleRow("Airplane when idle",
            "Cuts all radios after the screen's off; back on when you wake it or press PTT. Needs root.",
            cfg.powerSaverEnabled) {
            cfg.powerSaverEnabled = it
            if (!it) AirplaneManager.disengage(this)   // never leave the user stranded offline
        })
        content.addView(gap(10))
        content.addView(valueRow("Idle timeout", "${cfg.airplaneIdleMinutes} min") {
            edit("Minutes idle before airplane", cfg.airplaneIdleMinutes.toString(), false) { v ->
                cfg.airplaneIdleMinutes = v.trim().toIntOrNull()?.coerceIn(1, 240) ?: cfg.airplaneIdleMinutes
                render()
            }
        })
        content.addView(gap(10))
        content.addView(btn("Test root access", 0, C(R.color.oc_text_secondary), C(R.color.oc_stroke)) {
            Toast.makeText(this, "Testing… approve the Magisk prompt", Toast.LENGTH_SHORT).show()
            AirplaneManager.test(this) { ok ->
                runOnUiThread {
                    Toast.makeText(this,
                        if (ok) "Root OK — airplane control ready" else "Root denied — grant ClawPTT in Magisk",
                        Toast.LENGTH_LONG).show()
                }
            }
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(48f)))

        sectionHeader("Gestures")
        content.addView(hint(
            "•  Hold the side button — talk (release to send)\n" +
            "•  Tap, then press-and-hold — vision (snap a photo + ask about it)\n" +
            "•  Triple-click — lock the screen\n" +
            "•  Scroll wheel — scroll the page; controls the volume slider while it's open"))

        content.addView(buildLine())
    }

    // ---------- STT ----------
    private fun sttPicker(): View {
        val items = listOf("Self-host Whisper" to Config.SttMode.GATEWAY, "whisperIME (on-device)" to Config.SttMode.SPEECH_RECOGNIZER,
            "Vosk (offline)" to Config.SttMode.VOSK, "OpenAI Whisper" to Config.SttMode.OPENAI_WHISPER,
            "Venice" to Config.SttMode.VENICE)
        val current = items.firstOrNull { it.second == cfg.sttMode }?.first ?: items[0].first
        return dropdownRow("Engine", current) {
            Dialogs.menu(this, "Speech to text",
                items.map { (label, mode) -> Dialogs.Item(label, marked = mode == cfg.sttMode) { cfg.sttMode = mode; render() } },
                closeLabel = "Cancel")
        }
    }

    private fun sttDesc() = when (cfg.sttMode) {
        Config.SttMode.GATEWAY -> "faster-whisper on your VPS over Tailscale. Accurate and fast."
        Config.SttMode.SPEECH_RECOGNIZER -> "On-device Whisper via whisperIME. Accurate, slower."
        Config.SttMode.VOSK -> "Fully offline and fast. Lower accuracy than Whisper."
        Config.SttMode.OPENAI_WHISPER -> "Cloud transcription. Needs an API key."
        Config.SttMode.VENICE -> "Venice.ai cloud transcription (fal-ai/wizper). Fast, cheap, needs an API key."
    }

    private fun sttFields() {
        val accent = C(R.color.oc_accent)
        when (cfg.sttMode) {
            Config.SttMode.GATEWAY -> {
                groupHeader("Self-host · setup", accent)
                content.addView(fieldCard(accent, valueRow("Service URL", cfg.sttBaseUrl.ifBlank { "Not set" }, mono = true) {
                    edit("Service URL", cfg.sttBaseUrl, false) { cfg.sttBaseUrl = it.trimEnd('/'); render() }
                }))
                content.addView(gap(10))
                content.addView(fieldCard(accent, maskedRow("Service token", cfg.sttToken, "sttTok") {
                    edit("Service token", cfg.sttToken, true) { cfg.sttToken = it; render() }
                }))
            }
            Config.SttMode.SPEECH_RECOGNIZER -> {
                groupHeader("whisperIME · setup", accent)
                val installed = isWhisperImeInstalled()
                content.addView(fieldCard(accent, statusRow(if (installed) "whisperIME installed" else "Not installed",
                    if (installed) "Ready" else "Missing", installed) {
                    if (!installed) openMarket("org.woheller69.whisper")
                }))
            }
            Config.SttMode.VOSK -> { groupHeader("Vosk · setup", accent); content.addView(voskCard(accent)) }
            Config.SttMode.OPENAI_WHISPER -> {
                groupHeader("OpenAI · setup", accent)
                content.addView(fieldCard(accent, maskedRow("API key", cfg.openaiKey, "oaKey") {
                    edit("OpenAI API key", cfg.openaiKey, true) { cfg.openaiKey = it; render() }
                }))
            }
            Config.SttMode.VENICE -> {
                groupHeader("Venice · setup", accent)
                content.addView(fieldCard(accent, maskedRow("API key", cfg.veniceKey, "venSttKey") {
                    edit("Venice API key", cfg.veniceKey, true) { cfg.veniceKey = it; render() }
                }))
                content.addView(gap(10))
                content.addView(fieldCard(accent, valueRow("Model", cfg.veniceSttModel, mono = true) {
                    edit("Venice STT model", cfg.veniceSttModel, false) { cfg.veniceSttModel = it; render() }
                }))
            }
        }
    }

    // ---------- TTS ----------
    private fun ttsPicker(): View {
        val items = listOf("Sherpa (system)" to Config.TtsMode.SYSTEM, "Kokoro (self-host)" to Config.TtsMode.KOKORO,
            "Venice" to Config.TtsMode.VENICE, "ElevenLabs" to Config.TtsMode.ELEVENLABS)
        val current = items.firstOrNull { it.second == cfg.ttsMode }?.first ?: items[0].first
        return dropdownRow("Engine", current) {
            Dialogs.menu(this, "Text to speech",
                items.map { (label, mode) -> Dialogs.Item(label, marked = mode == cfg.ttsMode) { cfg.ttsMode = mode; render() } },
                closeLabel = "Cancel")
        }
    }

    private fun ttsDesc() = when (cfg.ttsMode) {
        Config.TtsMode.ELEVENLABS -> "Cloud voice. Needs an API key."
        Config.TtsMode.SYSTEM -> "Android system engine (Sherpa). Works offline."
        Config.TtsMode.KOKORO -> "Self-hosted Kokoro on your VPS. Streamed, gapless."
        Config.TtsMode.VENICE -> "Venice.ai cloud TTS (incl. Kokoro). Fast, needs an API key."
    }

    private fun ttsFields() {
        val accent = C(R.color.oc_accent)
        when (cfg.ttsMode) {
            Config.TtsMode.ELEVENLABS -> {
                groupHeader("ElevenLabs · setup", accent)
                content.addView(fieldCard(accent, maskedRow("API key", cfg.elevenKey, "elKey") {
                    edit("ElevenLabs API key", cfg.elevenKey, true) { cfg.elevenKey = it; render() }
                }))
                content.addView(gap(10))
                content.addView(fieldCard(accent, valueRow("Voice ID", cfg.elevenVoiceId, mono = true) {
                    edit("Voice ID", cfg.elevenVoiceId, false) { cfg.elevenVoiceId = it; render() }
                }))
            }
            Config.TtsMode.SYSTEM -> {
                groupHeader("Sherpa · setup", accent)
                content.addView(fieldCard(accent, valueRow("Voice name", cfg.ttsVoice.ifBlank { "System default" }) {
                    edit("System TTS voice name", cfg.ttsVoice, false) { cfg.ttsVoice = it.trim(); render() }
                }))
            }
            Config.TtsMode.KOKORO -> {
                groupHeader("Kokoro · setup", accent)
                content.addView(fieldCard(accent, valueRow("Service URL", cfg.ttsServiceUrl.ifBlank { "Not set" }, mono = true) {
                    edit("Kokoro service URL", cfg.ttsServiceUrl, false) { cfg.ttsServiceUrl = it.trimEnd('/'); render() }
                }))
                content.addView(gap(10))
                content.addView(fieldCard(accent, maskedRow("Service token", cfg.ttsServiceToken, "ttsTok") {
                    edit("Kokoro service token", cfg.ttsServiceToken, true) { cfg.ttsServiceToken = it; render() }
                }))
                content.addView(gap(10))
                content.addView(fieldCard(accent, valueRow("Voice", cfg.kokoroVoice) {
                    edit("Kokoro voice", cfg.kokoroVoice, false) { cfg.kokoroVoice = it.trim().ifBlank { "af_bella" }; render() }
                }))
            }
            Config.TtsMode.VENICE -> {
                groupHeader("Venice · setup", accent)
                content.addView(fieldCard(accent, maskedRow("API key", cfg.veniceKey, "venKey") {
                    edit("Venice API key", cfg.veniceKey, true) { cfg.veniceKey = it; VeniceCatalog.clear(); render() }
                }))
                content.addView(gap(10))
                content.addView(fieldCard(accent, valueRow("Model", cfg.veniceModel) { pickVeniceModel() }))
                content.addView(gap(10))
                content.addView(fieldCard(accent, valueRow("Voice", cfg.veniceVoice) { pickVeniceVoice() }))
            }
        }
    }

    // ---------- Venice model / voice pickers (live catalog from the API) ----------
    private fun pickVeniceModel() {
        if (cfg.veniceKey.isBlank()) { Toast.makeText(this, "Enter your Venice API key first", Toast.LENGTH_SHORT).show(); return }
        Toast.makeText(this, "Loading Venice models…", Toast.LENGTH_SHORT).show()
        VeniceCatalog.load(cfg.veniceKey) { models ->
            if (models.isNullOrEmpty()) {   // fetch failed — fall back to manual entry
                edit("Venice model (e.g. tts-kokoro)", cfg.veniceModel, false) { cfg.veniceModel = it.trim().ifBlank { "tts-kokoro" }; render() }
                return@load
            }
            pickFromList("Model", models.map { it.id }, cfg.veniceModel) { picked ->
                cfg.veniceModel = picked
                val m = models.first { it.id == picked }
                if (cfg.veniceVoice !in m.voices) cfg.veniceVoice = m.defaultVoice   // keep the voice valid for the model
                render()
            }
        }
    }

    private fun pickVeniceVoice() {
        if (cfg.veniceKey.isBlank()) { Toast.makeText(this, "Enter your Venice API key first", Toast.LENGTH_SHORT).show(); return }
        Toast.makeText(this, "Loading voices…", Toast.LENGTH_SHORT).show()
        VeniceCatalog.load(cfg.veniceKey) { models ->
            val m = models?.firstOrNull { it.id == cfg.veniceModel }
            if (m == null || m.voices.isEmpty()) {
                edit("Venice voice", cfg.veniceVoice, false) { cfg.veniceVoice = it.trim(); render() }
                return@load
            }
            // Grouped rather than flat: Kokoro alone lists 54 voices, and the name says nothing
            // about the speaker unless you already know it. ♀/♂ carry the grouping so the list
            // needs no section headers — dead weight on a 240px screen.
            val items = m.voices
                .sortedWith(compareBy({ VoiceGender.rank(VoiceGender.of(it)) }, { it.lowercase() }))
                .map { v ->
                    val label = when (VoiceGender.of(v)) {
                        VoiceGender.FEMALE -> "♀  $v"
                        VoiceGender.MALE -> "♂  $v"
                        else -> "     $v"
                    }
                    Dialogs.Item(label, marked = v == cfg.veniceVoice) { cfg.veniceVoice = v; render() }
                }
            Dialogs.menu(this, "Voice · ${m.id}", items, closeLabel = "Cancel")
        }
    }

    /**
     * Transport + device pairing. The WebSocket path authenticates as a *paired device* rather than
     * with the shared bearer token, which is what the gateway docs recommend for a native client —
     * the bearer token grants full operator access to anything holding it, with no per-device
     * revocation. Pairing needs two approvals on the gateway host, so the status row spells out the
     * exact command rather than just saying "pending".
     */
    private fun transportRows() {
        content.addView(dropdownRow("Transport", if (cfg.transport == Config.Transport.WS) "WebSocket" else "HTTP") {
            pickFromList("Transport", listOf("HTTP", "WebSocket"),
                if (cfg.transport == Config.Transport.WS) "WebSocket" else "HTTP") { picked ->
                cfg.transport = if (picked == "WebSocket") Config.Transport.WS else Config.Transport.HTTP
                cfg.transportPromoted = true      // an explicit choice wins over the auto-promotion
                render()
            }
        })
        content.addView(hint("WebSocket authenticates as a paired device (revocable per device) and " +
            "unlocks a real server-side Stop plus live tool activity. HTTP uses the shared token."))
        content.addView(gap(10))

        val paired = cfg.deviceToken(Config.ROLE_OPERATOR) != null
        val st = runCatching { WsClient.State.valueOf(wsState) }.getOrDefault(WsClient.State.IDLE)
        val chipText = when {
            st == WsClient.State.READY -> "Connected"
            st == WsClient.State.PAIRING -> "Approval needed"
            st == WsClient.State.AUTH_FAILED -> "Auth failed"
            st == WsClient.State.CONNECTING -> "Connecting\u2026"
            paired -> "Paired"
            else -> "Not paired"
        }
        content.addView(statusRow("Device pairing", chipText,
            ok = st == WsClient.State.READY || (paired && st == WsClient.State.IDLE)) { pairNow() })

        when (st) {
            WsClient.State.PAIRING -> {
                val req = wsDetail ?: cfg.pairingRequestId
                content.addView(hint(if (req.isNullOrBlank())
                    "The gateway wants this device approved. On the gateway host run: openclaw devices list, then openclaw devices approve <id>."
                else
                    "Run this on the gateway host, then it connects on its own:\n\nopenclaw devices approve $req"))
                if (!req.isNullOrBlank()) {
                    content.addView(gap(6))
                    content.addView(btn("Copy approve command", 0, C(R.color.oc_text_secondary), C(R.color.oc_stroke)) {
                        val cm = getSystemService(ClipboardManager::class.java)
                        cm?.setPrimaryClip(ClipData.newPlainText("openclaw", "openclaw devices approve $req"))
                        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
                    }, LinearLayout.LayoutParams(MATCH_PARENT, dp(44f)))
                }
            }
            WsClient.State.AUTH_FAILED ->
                content.addView(hint("The gateway refused these credentials: ${wsDetail ?: "unknown"}. " +
                    "Check the gateway token above, or Unpair and pair again."))
            WsClient.State.READY ->
                content.addView(hint("Device ${cfg.deviceId.take(12)}\u2026 is paired and connected."))
            else ->
                content.addView(hint(if (paired)
                    "Device ${cfg.deviceId.take(12)}\u2026 is paired. It connects when a turn starts."
                else
                    "Pair this device to use the WebSocket transport. Needs the gateway token above as a one-time bootstrap."))
        }

        content.addView(gap(10))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(btn(if (paired) "Reconnect" else "Pair now", C(R.color.oc_accent), C(R.color.oc_on_accent)) { pairNow() },
            LinearLayout.LayoutParams(0, dp(44f), 1f))
        if (paired) {
            row.addView(gap(8).apply { layoutParams = LinearLayout.LayoutParams(dp(8f), dp(1f)) })
            row.addView(btn("Unpair", 0, C(R.color.oc_text_secondary), C(R.color.oc_stroke)) { confirmUnpair() },
                LinearLayout.LayoutParams(0, dp(44f), 1f))
        }
        content.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun pairNow() {
        if (!cfg.isConfigured) {
            Toast.makeText(this, "Set the gateway host and token first", Toast.LENGTH_SHORT).show(); return
        }
        wsState = WsClient.State.CONNECTING.name; wsDetail = null; render()
        startService(Intent(this, PttService::class.java).setAction(PttService.ACTION_WS_CONNECT))
    }

    private fun confirmUnpair() {
        Dialogs.confirm(this, "Unpair this device?",
            "Forgets this device's key and its gateway tokens, and switches back to HTTP. " +
            "The gateway keeps its record until you run: openclaw devices revoke.", "Unpair") {
            startService(Intent(this, PttService::class.java).setAction(PttService.ACTION_WS_UNPAIR))
            wsState = WsClient.State.IDLE.name; wsDetail = null
            Toast.makeText(this, "Unpaired", Toast.LENGTH_SHORT).show()
            render()
        }
    }

    /** Live OpenClaw agent picker (GET /v1/models). Falls back to manual entry if the fetch fails. */
    private fun pickAgent() {
        if (cfg.baseUrl.isBlank() || cfg.token.isBlank()) {
            Toast.makeText(this, "Set the gateway host and token first", Toast.LENGTH_SHORT).show(); return
        }
        Toast.makeText(this, "Loading agents…", Toast.LENGTH_SHORT).show()
        GatewayCatalog.load(cfg.baseUrl, cfg.token) { ids ->
            if (ids.isNullOrEmpty()) {   // fetch failed — fall back to manual entry
                edit("Agent target (e.g. openclaw/default)", cfg.model, false) {
                    cfg.model = it.trim().ifBlank { "openclaw/default" }; render()
                }
                return@load
            }
            pickFromList("Agent", ids, cfg.model) { cfg.model = it; render() }
        }
    }

    private fun pickFromList(title: String, items: List<String>, current: String, onPick: (String) -> Unit) {
        Dialogs.menu(this, title, items.map { s -> Dialogs.Item(s, marked = s == current) { onPick(s) } }, closeLabel = "Cancel")
    }

    // ---------- Vosk card ----------
    private fun voskCard(accent: Int): View {
        val ready = SttEngine.isVoskModelReady(this)
        val card = cardBase()
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        left.addView(body("Model", C(R.color.oc_text), 12.5f))
        left.addView(caption("vosk-model-small-en-us · 40 MB", C(R.color.oc_text_quaternary)))
        top.addView(left, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val chipText = if (ready) "Ready" else voskStatus.ifBlank { "Missing" }
        top.addView(chip(chipText, if (ready) C(R.color.oc_accent_dark) else C(R.color.oc_accent_dark),
            if (ready) C(R.color.oc_accent_pale) else C(R.color.oc_accent_light)))
        card.addView(top)
        card.addView(gap(12))
        card.addView(btn(if (ready) "Re-download model" else "Download model", 0, C(R.color.oc_text_secondary), C(R.color.oc_stroke)) {
            downloadVosk()
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(50f)))
        return fieldCard(accent, card)
    }

    // ---------- building blocks ----------
    private fun sectionHeader(t: String) = content.addView(TextView(this).apply {
        text = t; isAllCaps = true; letterSpacing = 0.16f
        typeface = Ui.figtreeSemibold(this@MainActivity); setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
        setTextColor(C(R.color.oc_text_quaternary)); setPadding(dp(2f), dp(20f), 0, dp(10f))
    })

    private fun groupHeader(t: String, accent: Int) {
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(2f), dp(14f), 0, dp(9f)) }
        r.addView(View(this).apply { background = Ui.pill(accent) }, LinearLayout.LayoutParams(dp(7f), dp(7f)).apply { rightMargin = dp(8f) })
        r.addView(TextView(this).apply {
            text = t; isAllCaps = true; letterSpacing = 0.16f
            typeface = Ui.figtreeSemibold(this@MainActivity); setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f); setTextColor(accent)
        })
        content.addView(r)
    }

    private fun cardBase() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; background = Ui.card(this@MainActivity, C(R.color.oc_surface), 10f)
        setPadding(dp(18f), dp(16f), dp(18f), dp(16f))
    }

    /** A single-line "Label ……… Value ▾" row that opens a themed picker — compact vs. a grid. */
    private fun dropdownRow(label: String, value: String, onTap: () -> Unit): View {
        val card = cardBase().apply { isClickable = true; setOnClickListener { onTap() } }
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        r.addView(body(label, C(R.color.oc_text), 12.5f), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        r.addView(body(value, C(R.color.oc_accent_light), 12.5f))
        r.addView(TextView(this).apply {
            text = "  ▾"; typeface = Ui.figtree(this@MainActivity)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f); setTextColor(C(R.color.oc_text_tertiary))
        })
        card.addView(r)
        return card
    }

    private fun valueRow(sub: String, value: String, mono: Boolean = false, onEdit: () -> Unit): View {
        val card = cardBase()
        card.addView(caption(sub, C(R.color.oc_text_tertiary)))
        card.addView(TextView(this).apply {
            text = value
            typeface = if (mono) Typeface.MONOSPACE else Ui.figtree(this@MainActivity)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (mono) 13f else 12.5f)
            setTextColor(if (value == "Not set" || value == "System default") C(R.color.oc_text_quaternary) else C(R.color.oc_text_bright))
            setPadding(0, dp(4f), 0, 0)
        })
        card.isClickable = true; card.setOnClickListener { onEdit() }
        return card
    }

    private fun maskedRow(sub: String, value: String, key: String, onEdit: () -> Unit): View {
        val card = cardBase()
        card.addView(caption(sub, C(R.color.oc_text_tertiary)))
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(4f), 0, 0) }
        r.addView(TextView(this).apply {
            text = mask(value, key); typeface = Typeface.MONOSPACE; setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(if (value.isBlank()) C(R.color.oc_text_quaternary) else C(R.color.oc_text_bright))
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        r.addView(FrameLayout(this).apply {
            addView(ImageView(this@MainActivity).apply { setImageResource(R.drawable.ic_eye); setColorFilter(C(R.color.oc_text_tertiary)) },
                FrameLayout.LayoutParams(dp(22f), dp(22f)))
            isClickable = true; setOnClickListener { if (key in revealed) revealed.remove(key) else revealed.add(key); render() }
        })
        card.addView(r)
        card.isClickable = true; card.setOnClickListener { onEdit() }
        return card
    }

    private fun statusRow(title: String, chipText: String, ok: Boolean, onClick: () -> Unit): View {
        val card = cardBase()
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        r.addView(body(title, C(R.color.oc_text), 12.5f), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        r.addView(chip(chipText, if (ok) C(R.color.oc_accent_dark) else C(R.color.oc_accent_dark),
            if (ok) C(R.color.oc_accent_pale) else C(R.color.oc_accent_light)))
        card.addView(r)
        if (!ok) { card.isClickable = true; card.setOnClickListener { onClick() } }
        return card
    }

    private fun toggleRow(title: String, sub: String, checked: Boolean, onChange: (Boolean) -> Unit): View {
        val card = cardBase()
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        left.addView(body(title, C(R.color.oc_text), 12.5f)); left.addView(caption(sub, C(R.color.oc_text_tertiary)))
        r.addView(left, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        r.addView(SwitchCompat(this).apply {
            isChecked = checked
            thumbTintList = stateList(C(R.color.oc_on_accent), C(R.color.oc_text_quaternary))
            trackTintList = stateList(C(R.color.oc_accent), C(R.color.oc_divider))
            setOnCheckedChangeListener { _, v -> onChange(v) }
        })
        card.addView(r)
        return card
    }

    private fun sliderRow(title: String, sub: String, min: Float, max: Float, step: Float,
                          current: Float, fmt: (Float) -> String, onChange: (Float) -> Unit): View {
        val card = cardBase()
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val value = body(fmt(current), C(R.color.oc_accent_light), 12.5f).apply { gravity = Gravity.END }
        head.addView(body(title, C(R.color.oc_text), 12.5f), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        head.addView(value)
        card.addView(head)
        card.addView(caption(sub, C(R.color.oc_text_tertiary)))
        val steps = Math.round((max - min) / step)
        card.addView(SeekBar(this).apply {
            this.max = steps
            progress = Math.round((current - min) / step).coerceIn(0, steps)
            val tint = ColorStateList.valueOf(C(R.color.oc_accent))
            progressTintList = tint; thumbTintList = tint
            setPadding(0, dp(12f), 0, dp(2f))
            // onProgressChanged fires per pixel of drag; onChange persists (encrypt + apply()) so it
            // must NOT run there. Track the live value on the label only and commit once the finger
            // lifts. Keyboard/D-pad nudges also bracket their change with start/stopTrackingTouch, so
            // they commit too. Nothing sets `progress` programmatically after the listener attaches,
            // so the !fromUser branch has nothing to persist — label only.
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                var pending: Float? = null   // user-dragged value not yet written to cfg
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    val v = min + p * step
                    value.text = fmt(v)
                    if (fromUser) pending = v
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {
                    pending?.let { onChange(it) }; pending = null   // a tap-in-place changes nothing → no write
                }
            })
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4f) })
        return card
    }

    private fun fieldCard(accent: Int, cardContent: View): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; background = Ui.card(this@MainActivity, C(R.color.oc_surface), 10f)
            clipToOutline = true
        }
        row.addView(View(this).apply { setBackgroundColor(accent) }, LinearLayout.LayoutParams(dp(3f), MATCH_PARENT))
        (cardContent as? LinearLayout)?.background = null
        row.addView(cardContent, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        return row
    }

    private fun buildLine(): View {
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(2f), dp(20f), 0, 0) }
        r.addView(ImageView(this).apply { setImageResource(R.drawable.mascot); alpha = 0.55f; scaleType = ImageView.ScaleType.FIT_CENTER },
            LinearLayout.LayoutParams(dp(30f), dp(30f)).apply { rightMargin = dp(10f) })
        r.addView(caption("openclaw · v${BuildConfig.VERSION_NAME} · Rabbit R1", C(R.color.oc_text_quaternary)))
        return r
    }

    // primitives
    private fun body(t: String, color: Int, sp: Float) = TextView(this).apply {
        text = t; typeface = Ui.figtree(this@MainActivity); setTextSize(TypedValue.COMPLEX_UNIT_SP, sp); setTextColor(color)
    }
    private fun caption(t: String, color: Int) = TextView(this).apply {
        text = t; typeface = Ui.figtree(this@MainActivity); setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f); setTextColor(color)
    }
    private fun hint(t: String) = TextView(this).apply {
        text = t; typeface = Ui.figtree(this@MainActivity); setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        setTextColor(C(R.color.oc_text_quaternary)); setPadding(dp(4f), dp(8f), dp(4f), 0)
    }
    private fun chip(t: String, fill: Int, textColor: Int) = TextView(this).apply {
        text = t; isAllCaps = true; letterSpacing = 0.10f
        typeface = Ui.figtreeSemibold(this@MainActivity); setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
        setTextColor(textColor); background = Ui.pill(fill); setPadding(dp(13f), dp(8f), dp(13f), dp(8f))
    }
    private fun btn(text: String, fill: Int, textCol: Int, stroke: Int = 0, onClick: () -> Unit) = TextView(this).apply {
        this.text = text; gravity = Gravity.CENTER
        typeface = Ui.figtreeSemibold(this@MainActivity); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f); setTextColor(textCol)
        background = if (stroke != 0) Ui.pillStroke(this@MainActivity, stroke) else Ui.pill(fill)
        isClickable = true; setOnClickListener { onClick() }
    }
    private fun gap(h: Int) = View(this).apply { layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(h.toFloat())) }
    private fun stateList(on: Int, off: Int) = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(on, off))

    private fun mask(v: String, key: String): String {
        if (v.isBlank()) return "Not set"
        if (key in revealed) return v
        return "••••  ••••  " + (if (v.length >= 4) v.takeLast(4) else v)
    }
    private fun host(url: String) = url.removePrefix("https://").removePrefix("http://").trimEnd('/')

    // ---------- actions ----------
    private fun edit(title: String, current: String, password: Boolean, multiline: Boolean = false, onSave: (String) -> Unit) =
        Dialogs.input(this, title, current, password, multiline, onSave)

    /** Probes the gateway with GET /v1/models (auth + reachability) — no chat turn is posted into the session. */
    private fun testConnection() {
        connHost = cfg.baseUrl   // the verdict below is for this host; don't let render() overwrite it
        connText.text = "Testing…"; connDot.background = Ui.pill(C(R.color.oc_text_quaternary))
        ensurePermissions()
        GatewayCatalog.clear()   // force a real fetch rather than answering from the cache
        GatewayCatalog.load(cfg.baseUrl, cfg.token) { ids ->
            val ok = !ids.isNullOrEmpty()
            connDot.background = Ui.pill(if (ok) C(R.color.oc_accent_light) else C(R.color.oc_accent_deep))
            connText.text = if (ok) "Connected · ${host(cfg.baseUrl)}" else "Offline · check gateway"
        }
    }

    private fun ensurePermissions() {
        val need = mutableListOf<String>()
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.RECORD_AUDIO)
        // Vision mode: grant up front — the lock-screen panel can't prompt for it later.
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 33 &&
            ActivityCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (need.isNotEmpty()) ActivityCompat.requestPermissions(this, need.toTypedArray(), 1)
        if (!Settings.canDrawOverlays(this))
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
    }

    /** Any installed on-device Whisper RecognitionService (matches what SpeechRecognizerStt binds to). */
    private fun isWhisperImeInstalled() = runCatching {
        packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
            .any { it.serviceInfo.packageName.contains("whisper", true) }
    }.getOrDefault(false)

    private fun openMarket(pkg: String) = runCatching {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg")))
    }.getOrElse { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://f-droid.org/packages/$pkg"))) }

    /**
     * Fetches + unzips the Vosk model into a sibling staging dir (`vosk-model.tmp`), verifies it, and
     * only THEN swaps it over the live dir. Previously the live dir was wiped before the network call,
     * so a failed re-download (offline, HTTP 5xx, mid-zip drop) left the user with no model at all.
     * Now any failure just discards the staging dir and the existing model keeps working.
     */
    private fun downloadVosk() {
        voskStatus = "Downloading"; render()
        Thread {
            val dir = SttEngine.modelDir(this)
            val tmp = File(dir.parentFile, dir.name + ".tmp")
            var swapped = false   // true once the old dir is gone — a failure past here can't be rolled back
            try {
                tmp.deleteRecursively(); tmp.mkdirs()
                // ~40 MB zip: the old bare OkHttpClient() had 10s defaults, which a cellular stall could
                // trip mid-stream. Long read timeout (gap between bytes), shared dispatcher/pool via Net.
                val http = Net.base.newBuilder().readTimeout(120, TimeUnit.SECONDS).build()
                http.newCall(Request.Builder().url("https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip").build())
                    .execute().use { resp ->
                        if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code}")
                        ZipInputStream(resp.body!!.byteStream()).use { zip ->
                            var e = zip.nextEntry
                            while (e != null) {
                                val rel = e.name.substringAfter('/')
                                if (rel.isNotEmpty()) {
                                    val out = File(tmp, rel)
                                    if (e.isDirectory) out.mkdirs() else { out.parentFile?.mkdirs(); out.outputStream().use { zip.copyTo(it) } }
                                }
                                zip.closeEntry(); e = zip.nextEntry
                            }
                        }
                    }
                // Same readiness check SttEngine uses on the live dir — a truncated zip won't pass it.
                if (!SttEngine.isVoskModelReady(tmp)) throw RuntimeException("archive incomplete (no conf/model.conf)")
                dir.deleteRecursively(); swapped = true
                // Same filesystem (both under filesDir) so rename is an atomic dir swap; copy+delete as a
                // fallback for the odd filesystem that refuses to rename a non-empty directory.
                if (!tmp.renameTo(dir)) { tmp.copyRecursively(dir, overwrite = true); tmp.deleteRecursively() }
                voskStatus = ""; runOnUiThread { render() }
            } catch (e: Exception) {
                tmp.deleteRecursively()
                if (swapped) dir.deleteRecursively()   // half-copied fallback — don't leave a broken model behind
                voskStatus = "Missing"
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    // The chip only reads "Missing" when no model exists; when the old one survived the
                    // card still shows Ready, so say explicitly that the refresh didn't happen.
                    Toast.makeText(this, "Vosk download failed: ${e.message ?: e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
                    render()
                }
            }
        }.start()
    }
}
