package com.clawptt

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.KeyStore

/**
 * Encrypted, on-device settings. Secrets (gateway token, API keys) never leave the device
 * and are stored via EncryptedSharedPreferences.
 *
 * The backing [SharedPreferences] is opened ONCE per process (see [openPrefs]) and shared by every
 * `Config(ctx)` instance — the constructor is cheap and never throws. Opening it is the only step
 * that can fail (KeyStore / Tink), and a failure there used to crash every entry point, including
 * the Settings screen that could have fixed it; now it self-heals.
 */
class Config(context: Context) {

    enum class SttMode { VOSK, GATEWAY, OPENAI_WHISPER, SPEECH_RECOGNIZER, VENICE }
    enum class TtsMode { SYSTEM, ELEVENLABS, KOKORO, VENICE }

    private val prefs: SharedPreferences = sharedPrefs ?: openPrefs(context.applicationContext)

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
        // Blank is stored as "" (= "use the built-in default") so a future default change reaches the user.
        set(v) = prefs.edit().putString("systemPrompt", if (v.isBlank()) "" else v).apply()

    // valueOf is guarded so a stored constant removed in an upgrade falls back instead of crashing.
    var sttMode: SttMode
        get() = runCatching { SttMode.valueOf(prefs.getString("sttMode", SttMode.VOSK.name)!!) }.getOrDefault(SttMode.VOSK)
        set(v) = prefs.edit().putString("sttMode", v.name).apply()

    var ttsMode: TtsMode
        get() = runCatching { TtsMode.valueOf(prefs.getString("ttsMode", TtsMode.SYSTEM.name)!!) }.getOrDefault(TtsMode.SYSTEM)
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

    // ---- Gateway feature knobs (docs.openclaw.ai/gateway/openai-http-api) ----

    // Cap on reply length in tokens, sent as `max_completion_tokens`. 0 = unlimited (field omitted).
    var maxReplyTokens: Int
        get() = prefs.getInt("maxReplyTokens", 0)
        set(v) = prefs.edit().putInt("maxReplyTokens", v).apply()

    /**
     * In-band slash commands / directives over HTTP (`/stop` on cancel, `/think:<level>` and
     * `/fast <mode>` prefixes). The docs describe these for "any channel" but don't confirm the
     * OpenAI HTTP path, so this is opt-in: Settings has a "Send /status" probe to verify first.
     */
    var slashCommands: Boolean
        get() = prefs.getBoolean("slashCommands", false)
        set(v) = prefs.edit().putBoolean("slashCommands", v).apply()

    // Thinking level directive: "" (gateway default) | off | minimal | low | medium | high | xhigh | adaptive | max | ultra
    var thinkLevel: String
        get() = prefs.getString("thinkLevel", "") ?: ""
        set(v) = prefs.edit().putString("thinkLevel", v.trim()).apply()

    // Fast-mode directive: "" (gateway default) | on | off | auto
    var fastMode: String
        get() = prefs.getString("fastMode", "") ?: ""
        set(v) = prefs.edit().putString("fastMode", v.trim()).apply()

    /**
     * Stream via `/v1/responses` (named SSE events, documented `instructions` field for the system
     * prompt) instead of `/v1/chat/completions`. Off by default: the endpoint must be enabled on the
     * gateway (`gateway.http.endpoints.responses.enabled`); the client falls back on 404.
     */
    var responsesApi: Boolean
        get() = prefs.getBoolean("responsesApi", false)
        set(v) = prefs.edit().putBoolean("responsesApi", v).apply()

    /**
     * Gateway-backed threads: new conversations get an app-owned key ("clawptt:<uuid>") sent as the
     * `x-openclaw-session-key` header (instead of the `user` field), so they are listable/resumable via
     * `POST /tools/invoke` (sessions_list / sessions_history). Existing "rabbit-r1:" threads keep using
     * `user` — the gateway's user→session derivation is undocumented, so they can't be migrated.
     */
    var gatewayThreads: Boolean
        get() = prefs.getBoolean("gatewayThreads", false)
        set(v) = prefs.edit().putBoolean("gatewayThreads", v).apply()

    /** True for app-owned keys routed by header (see [gatewayThreads]); false for legacy `user`-routed keys. */
    fun isGatewayKey(key: String) = key.startsWith(GATEWAY_KEY_PREFIX)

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
        val prefix = if (gatewayThreads) GATEWAY_KEY_PREFIX else "rabbit-r1:"
        prefs.edit().putString("sessionKey", "$prefix${java.util.UUID.randomUUID()}").apply()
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
        private const val TAG = "ClawPTT"
        private const val PREFS_NAME = "clawptt_secure_prefs"

        /** The process-wide prefs instance; null until the first `Config(ctx)` opens it. */
        @Volatile private var sharedPrefs: SharedPreferences? = null

        private fun createEncrypted(ctx: Context): SharedPreferences {
            val key = MasterKey.Builder(ctx)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            return EncryptedSharedPreferences.create(
                ctx,
                PREFS_NAME,
                key,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }

        /**
         * Open (once) the encrypted prefs, healing the two ways it breaks:
         *  1. The AndroidKeyStore master key was invalidated/rotated (factory-reset restore, a
         *     security-settings change, a bad Keymaster update) or the Tink keyset in the prefs file
         *     is corrupt → `AEADBadTagException` / `KeyStoreException` / `GeneralSecurityException`.
         *     Nothing in the file is recoverable at that point, so we wipe the file *and* the master
         *     key alias and create a fresh, empty store. The user re-enters their settings — far
         *     better than an app that crashes on every launch with no way in.
         *  2. If even the fresh create fails (KeyStore itself is unusable on this build), fall back to
         *     PLAIN `SharedPreferences` under a different name so the app still runs. Secrets (gateway
         *     token, API keys) are then stored UNENCRYPTED in app-private storage — a last resort,
         *     logged loudly; it's still app-private (MODE_PRIVATE) but not at rest-encrypted.
         * `@Synchronized` (on the companion) so concurrent first-callers — the accessibility service
         * and an activity both constructing `Config` at boot — don't race to create two instances or
         * wipe the store twice.
         */
        @Synchronized
        private fun openPrefs(ctx: Context): SharedPreferences {
            sharedPrefs?.let { return it }
            val p = try {
                createEncrypted(ctx)
            } catch (e: Exception) {
                Log.w(TAG, "secure prefs unreadable, resetting", e)
                runCatching { ctx.deleteSharedPreferences(PREFS_NAME) }
                    .onFailure { Log.w(TAG, "could not delete $PREFS_NAME", it) }
                runCatching {
                    KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                        .deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
                }.onFailure { Log.w(TAG, "could not delete master key alias", it) }
                try {
                    createEncrypted(ctx)
                } catch (e2: Exception) {
                    Log.w(TAG, "secure prefs STILL unreadable after reset — falling back to unencrypted prefs", e2)
                    ctx.getSharedPreferences("${PREFS_NAME}_plain", Context.MODE_PRIVATE)
                }
            }
            sharedPrefs = p
            return p
        }

        /** Default system prompt — tuned for OpenClaw on the Rabbit R1: tiny screen, push-to-talk in,
         *  text-to-speech out, so replies must be short and speakable. Editable in Settings. */
        const val GATEWAY_KEY_PREFIX = "clawptt:"   // app-owned session keys (x-openclaw-session-key)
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
