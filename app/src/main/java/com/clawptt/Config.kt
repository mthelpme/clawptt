package com.clawptt

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Encrypted, on-device settings. Secrets (gateway token, API keys) never leave the device
 * and are stored via EncryptedSharedPreferences.
 */
class Config(context: Context) {

    enum class SttMode { VOSK, GATEWAY, OPENAI_WHISPER, SPEECH_RECOGNIZER, VENICE }
    enum class TtsMode { SYSTEM, ELEVENLABS, KOKORO, VENICE }

    private val prefs = run {
        val key = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "clawptt_secure_prefs",
            key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    // Gateway (OpenClaw, behind Tailscale Serve): base URL like https://host.tailnet.ts.net
    var baseUrl: String
        get() = prefs.getString("baseUrl", "")!!.trimEnd('/')
        set(v) = prefs.edit().putString("baseUrl", v).apply()

    var token: String
        get() = prefs.getString("token", "")!!
        set(v) = prefs.edit().putString("token", v).apply()

    // OpenClaw agent target (NOT a provider model name).
    var model: String
        get() = prefs.getString("model", "openclaw/default")!!
        set(v) = prefs.edit().putString("model", v).apply()

    // Optional underlying provider model, sent as x-openclaw-model header. Blank = gateway default.
    var underlyingModel: String
        get() = prefs.getString("underlyingModel", "")!!
        set(v) = prefs.edit().putString("underlyingModel", v).apply()

    var systemPrompt: String
        // Anyone still on a superseded built-in default (never customized) is migrated to the current one.
        get() = prefs.getString("systemPrompt", DEFAULT_SYSTEM_PROMPT)!!
            .let { if (it.isBlank() || it in LEGACY_SYSTEM_PROMPTS) DEFAULT_SYSTEM_PROMPT else it }
        set(v) = prefs.edit().putString("systemPrompt", v.ifBlank { DEFAULT_SYSTEM_PROMPT }).apply()

    var sttMode: SttMode
        get() = SttMode.valueOf(prefs.getString("sttMode", SttMode.VOSK.name)!!)
        set(v) = prefs.edit().putString("sttMode", v.name).apply()

    var ttsMode: TtsMode
        get() = TtsMode.valueOf(prefs.getString("ttsMode", TtsMode.SYSTEM.name)!!)
        set(v) = prefs.edit().putString("ttsMode", v.name).apply()

    // Exact system TTS voice name (blank = engine default, i.e. whatever SherpaTTS is set to)
    var ttsVoice: String
        get() = prefs.getString("ttsVoice", "")!!
        set(v) = prefs.edit().putString("ttsVoice", v).apply()

    // OpenAI Whisper fallback (only used if sttMode == OPENAI_WHISPER)
    var openaiKey: String
        get() = prefs.getString("openaiKey", "")!!
        set(v) = prefs.edit().putString("openaiKey", v).apply()

    // Dedicated self-hosted Whisper STT microservice (sttMode == GATEWAY).
    // Separate from the chat gateway. Blank falls back to the chat baseUrl/token.
    var sttBaseUrl: String
        get() = prefs.getString("sttBaseUrl", "")!!.trimEnd('/')
        set(v) = prefs.edit().putString("sttBaseUrl", v).apply()

    var sttToken: String
        get() = prefs.getString("sttToken", "")!!
        set(v) = prefs.edit().putString("sttToken", v).apply()

    // ElevenLabs (only used if ttsMode == ELEVENLABS)
    var elevenKey: String
        get() = prefs.getString("elevenKey", "")!!
        set(v) = prefs.edit().putString("elevenKey", v).apply()

    var elevenVoiceId: String
        get() = prefs.getString("elevenVoiceId", "21m00Tcm4TlvDq8ikWAM")!! // "Rachel" default
        set(v) = prefs.edit().putString("elevenVoiceId", v).apply()

    // Self-hosted Kokoro TTS service (OpenAI-compatible /v1/audio/speech, streaming PCM)
    var ttsServiceUrl: String
        get() = prefs.getString("ttsServiceUrl", "")!!.trimEnd('/')
        set(v) = prefs.edit().putString("ttsServiceUrl", v).apply()

    var ttsServiceToken: String
        get() = prefs.getString("ttsServiceToken", "")!!
        set(v) = prefs.edit().putString("ttsServiceToken", v).apply()

    var kokoroVoice: String
        get() = prefs.getString("kokoroVoice", "af_bella")!!
        set(v) = prefs.edit().putString("kokoroVoice", v).apply()

    // Venice.ai TTS (https://api.venice.ai/api/v1/audio/speech)
    var veniceKey: String
        get() = prefs.getString("veniceKey", "")!!
        set(v) = prefs.edit().putString("veniceKey", v).apply()

    var veniceModel: String
        get() = prefs.getString("veniceModel", "tts-kokoro")!!
        set(v) = prefs.edit().putString("veniceModel", v).apply()

    var veniceVoice: String
        get() = prefs.getString("veniceVoice", "af_sky")!!
        set(v) = prefs.edit().putString("veniceVoice", v).apply()

    // Venice.ai STT model (https://api.venice.ai/api/v1/audio/transcriptions), reuses veniceKey
    var veniceSttModel: String
        get() = prefs.getString("veniceSttModel", "fal-ai/wizper")!!
        set(v) = prefs.edit().putString("veniceSttModel", v).apply()

    // Whisper transcription language hint. Default "en" so silence/aiming pauses can't flip the
    // transcript to another language (Whisper hallucinates "ありがとうございました" on near-silent audio).
    // Blank = let Whisper auto-detect.
    var sttLanguage: String
        get() = prefs.getString("sttLanguage", "en")!!
        set(v) = prefs.edit().putString("sttLanguage", v).apply()

    // Pre-generate + cache the reply audio in the background when "Speak replies aloud" is off
    var preGenAudio: Boolean
        get() = prefs.getBoolean("preGenAudio", false)
        set(v) = prefs.edit().putBoolean("preGenAudio", v).apply()

    // On metered/cellular, buffer the whole TTS clip before playing (smoother; higher latency).
    // Off = always stream (low latency, but can be choppy on mobile data).
    var bufferOnCellular: Boolean
        get() = prefs.getBoolean("bufferOnCellular", true)
        set(v) = prefs.edit().putBoolean("bufferOnCellular", v).apply()

    // Live on-device (Vosk) preview of the transcript while holding, shown alongside a cloud/file
    // Whisper engine (which can't stream). Needs the Vosk model. The real transcript still comes
    // from the chosen engine on release; Vosk is only for the live words.
    var livePreview: Boolean
        get() = prefs.getBoolean("livePreview", true)
        set(v) = prefs.edit().putBoolean("livePreview", v).apply()

    // Chat page text-size multiplier (1.0 = default). Applied to message bubbles.
    var chatTextScale: Float
        get() = prefs.getFloat("chatTextScale", 1.0f)
        set(v) = prefs.edit().putFloat("chatTextScale", v).apply()

    // Post a notification with the reply when a turn finishes while you're not watching (async use:
    // speak a task, pocket the R1, get pinged when the agent is done). Tap it to open the chat page.
    var notifyReplies: Boolean
        get() = prefs.getBoolean("notifyReplies", true)
        set(v) = prefs.edit().putBoolean("notifyReplies", v).apply()

    // Behavior toggles
    var speakAloud: Boolean
        get() = prefs.getBoolean("speakAloud", true)
        set(v) = prefs.edit().putBoolean("speakAloud", v).apply()

    var ongoingNotification: Boolean
        get() = prefs.getBoolean("ongoingNotification", true)
        set(v) = prefs.edit().putBoolean("ongoingNotification", v).apply()

    var autoReconnect: Boolean
        get() = prefs.getBoolean("autoReconnect", true)
        set(v) = prefs.edit().putBoolean("autoReconnect", v).apply()

    var showOverLock: Boolean
        get() = prefs.getBoolean("showOverLock", true)
        set(v) = prefs.edit().putBoolean("showOverLock", v).apply()

    // Power saver: cut all radios (airplane) after the screen's off, restore on wake/PTT.
    var powerSaverEnabled: Boolean
        get() = prefs.getBoolean("powerSaverEnabled", false)
        set(v) = prefs.edit().putBoolean("powerSaverEnabled", v).apply()

    var airplaneIdleMinutes: Int
        get() = prefs.getInt("airplaneIdleMinutes", 5)
        set(v) = prefs.edit().putInt("airplaneIdleMinutes", v).apply()

    // Internal: true while airplane mode was turned on BY us (so we only undo our own).
    var airplaneSetByUs: Boolean
        get() = prefs.getBoolean("airplaneSetByUs", false)
        set(v) = prefs.edit().putBoolean("airplaneSetByUs", v).apply()

    // Natural scrolling: invert the R1 wheel so wheel-up moves the page DOWN (Apple-style). Default off.
    var naturalScroll: Boolean
        get() = prefs.getBoolean("naturalScroll", false)
        set(v) = prefs.edit().putBoolean("naturalScroll", v).apply()

    // Haptic feedback on hold-commit / photo-snap. Default on.
    var haptics: Boolean
        get() = prefs.getBoolean("haptics", true)
        set(v) = prefs.edit().putBoolean("haptics", v).apply()

    // How long to hold the side button before a talk-turn commits (ms). User-tunable; default 450.
    var holdThresholdMs: Int
        get() = prefs.getInt("holdThresholdMs", 450)
        set(v) = prefs.edit().putInt("holdThresholdMs", v).apply()

    val isConfigured: Boolean get() = baseUrl.isNotEmpty() && token.isNotEmpty()

    /**
     * Stable OpenClaw session key ("rabbit-r1:<uuid>") sent as the OpenAI `user` field so the
     * gateway threads all turns into ONE conversation. Reset it to start a fresh thread.
     */
    var sessionKey: String
        get() {
            var s = prefs.getString("sessionKey", "")!!
            if (s.isEmpty()) { s = "rabbit-r1:${java.util.UUID.randomUUID()}"; prefs.edit().putString("sessionKey", s).apply() }
            return s
        }
        set(v) = prefs.edit().putString("sessionKey", v).apply()   // resume an existing thread

    fun newConversation() {
        prefs.edit().putString("sessionKey", "rabbit-r1:${java.util.UUID.randomUUID()}").apply()
    }

    /**
     * The conversation's "active" vision photo (a local file path), keyed per session. It's re-attached
     * to follow-up turns so the model can keep seeing it; a new photo replaces it, and it's cleared via
     * the "photo in context" chip or by starting a fresh thread (a new key simply has none).
     */
    fun activeImage(key: String): String? = prefs.getString("activeImg_$key", null)?.ifBlank { null }
    fun setActiveImage(key: String, path: String?) =
        prefs.edit().apply { if (path.isNullOrBlank()) remove("activeImg_$key") else putString("activeImg_$key", path) }.apply()

    companion object {
        /** Default system prompt — tuned for OpenClaw on the Rabbit R1: tiny screen, push-to-talk in,
         *  text-to-speech out, so replies must be short and speakable. Editable in Settings. */
        const val DEFAULT_SYSTEM_PROMPT =
            "You are the voice assistant on a Rabbit R1 — a tiny handheld with a small screen, spoken to " +
            "by push-to-talk and answering out loud through text-to-speech, connected to an OpenClaw agent. " +
            "Keep replies short, direct, and conversational: usually 1–3 sentences, never more than you'd " +
            "comfortably say out loud. Lead with the answer, then stop. Skip preamble, filler, and sign-offs. " +
            "Do not use markdown, headings, bullet lists, tables, code blocks, emoji, or URLs unless the user " +
            "explicitly asks — everything you write is read aloud. Write numbers, units, and symbols the way " +
            "they should be spoken. If a complete answer would be long, give the key point first and offer to " +
            "go deeper. Ask a brief clarifying question only when you genuinely cannot proceed without one."

        /** Old built-in defaults. A saved prompt matching one of these is an un-customized leftover and
         *  is transparently upgraded to [DEFAULT_SYSTEM_PROMPT]. */
        private val LEGACY_SYSTEM_PROMPTS = setOf(
            "You are a helpful voice assistant. Keep replies concise and speakable."
        )
    }
}
