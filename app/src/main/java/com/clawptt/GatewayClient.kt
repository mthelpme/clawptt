package com.clawptt

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Talks to the OpenClaw gateway's OpenAI-compatible HTTP surface.
 * Auth: Bearer <gateway token>. Base URL is the Tailscale Serve HTTPS host.
 *
 * Streams replies from `POST /v1/chat/completions` (docs.openclaw.ai/gateway/openai-http-api):
 * anonymous `data:` SSE chunks carrying `choices[0].delta.content`, ended by `finish_reason` /
 * `[DONE]` — or, because the gateway tends to hold the socket open long after the last token, by the
 * quiet-cancel watchdog in [pumpSse]. Session continuity is the OpenAI `user` field carrying our
 * stable per-thread key (the documented pattern for custom apps); the gateway derives its own session
 * key from it. Note the gateway does NOT run slash commands on this ingress (verified: "/stop" just
 * reaches the model), so cancel = drop the socket, nothing more.
 */
class GatewayClient(private val cfg: Config) : ChatTransport {

    // No overall call timeout for streaming; abort only if the stream stalls for readTimeout.
    // readTimeout is the max gap between bytes — during a long tool-using task NO bytes flow until
    // the agent emits its first token, so this caps how long that first-token wait may be (5 min).
    // Derived from the shared root (same dispatcher/pool as STT/TTS); timeouts are ours alone.
    private val streamHttp: OkHttpClient = Net.base.newBuilder()
        .callTimeout(0, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .build()

    @Volatile private var currentCall: okhttp3.Call? = null

    /** Aborts the in-flight chat request (drops the connection to OpenClaw). */
    override fun cancel() { runCatching { currentCall?.cancel() } }

    /**
     * Streams the reply via SSE. Calls onDelta for each token as it arrives; returns the full
     * text when the stream ends. Blocking; call off the main thread.
     */
    // onImage and onSegmentEnd are unused here: the HTTP surface cannot return media, and has no
    // preamble items to mark the end of an utterance — both are WS-only.
    override fun chatStream(userText: String, imageB64: String?, onStatus: (String) -> Unit,
                            onImage: (String) -> Unit, onSegmentEnd: () -> Unit,
                            onDelta: (String) -> Unit): String =
        chatCompletionsStream(userText, imageB64, onStatus, onDelta)

    // ---------------------------------------------------------------------------------------------
    // Request building
    // ---------------------------------------------------------------------------------------------

    /**
     * Body for `POST /v1/chat/completions` (docs.openclaw.ai/gateway/openai-http-api). `user` carries
     * our stable session key — the documented way for a custom app to thread turns into one session.
     */
    private fun chatBody(userText: String, imageB64: String?, stream: Boolean): JSONObject {
        // Plain string content for a voice turn; a multimodal parts array when a photo is attached
        // (vision mode). OpenClaw accepts image_url with a base64 data URI — JPEG, ≤10MB.
        val userContent: Any = if (imageB64 != null) JSONArray()
            .put(JSONObject().put("type", "text").put("text", userText))
            .put(JSONObject().put("type", "image_url")
                .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$imageB64")))
        else userText
        return JSONObject().apply {
            put("model", cfg.model)
            put("stream", stream)
            put("user", cfg.sessionKey)
            // Docs: `max_completion_tokens` is the current field name (reasoning tokens included);
            // `max_tokens` is the legacy alias, ignored for precedence when both are set. 0 = omit.
            if (cfg.maxReplyTokens > 0) put("max_completion_tokens", cfg.maxReplyTokens)
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", cfg.systemPrompt))
                put(JSONObject().put("role", "user").put("content", userContent))
            })
        }
    }

    private fun applyHeaders(b: Request.Builder): Request.Builder {
        b.addHeader("Authorization", "Bearer ${cfg.token}")
            .addHeader("Content-Type", "application/json")
            .addHeader("x-openclaw-message-channel", CHANNEL)   // label the session as ClawPTT, not the default "openai"
        if (cfg.underlyingModel.isNotBlank()) b.addHeader("x-openclaw-model", cfg.underlyingModel)
        return b
    }

    private fun post(url: String, body: JSONObject, sse: Boolean): Request =
        applyHeaders(Request.Builder().url(url))
            .apply { if (sse) addHeader("Accept", "text/event-stream") }
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

    // ---------------------------------------------------------------------------------------------
    // Transport
    // ---------------------------------------------------------------------------------------------

    private fun chatCompletionsStream(userText: String, imageB64: String?, onStatus: (String) -> Unit, onDelta: (String) -> Unit): String {
        val req = post("${cfg.baseUrl}/v1/chat/completions", chatBody(userText, imageB64, true), sse = true)
        val resp = streamHttp.newCall(req).also { currentCall = it }.execute()
        resp.use {
            if (!resp.isSuccessful) throw RuntimeException("chat HTTP ${resp.code}: ${resp.body?.string()?.take(200)}")
            return pumpSse(resp, "chat") { _, obj, st ->
                // A mid-stream {"error":{...}} event: surface it to the caller instead of
                // silently ending with whatever partial text (often "") we have.
                obj.optJSONObject("error")?.let { throw RuntimeException(it.optString("message", "gateway error")) }
                val choice = runCatching { obj.getJSONArray("choices").getJSONObject(0) }.getOrNull() ?: return@pumpSse null
                val deltaObj = choice.optJSONObject("delta")
                // Tool activity: if the gateway surfaces agent tool_calls over the stream,
                // report each function name so the UI can show "running <tool>…". (Agents that
                // run tools purely server-side may never emit these — the UI degrades to a timer.)
                // Counts as activity so the quiet-cancel watchdog doesn't cut a stream mid-tool.
                deltaObj?.optJSONArray("tool_calls")?.let { tcs ->
                    st.touch()
                    for (i in 0 until tcs.length()) {
                        val name = tcs.getJSONObject(i).optJSONObject("function")?.optString("name").orEmpty()
                        if (name.isNotEmpty()) onStatus(name)
                    }
                }
                val delta = deltaObj?.optString("content", "").orEmpty()
                if (delta.isNotEmpty()) st.delta(delta, onDelta)
                // finish_reason ends it instantly if it arrives before the quiet timeout.
                if (!choice.isNull("finish_reason")) choice.optString("finish_reason") else null
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // SSE reader + quiet-cancel watchdog
    // ---------------------------------------------------------------------------------------------

    /** Per-stream accumulation state handed to the event handler. */
    internal inner class StreamState(t0: Long) {
        val full = StringBuilder()
        var firstAt = -1L; var lastDeltaAt = -1L
        val lastActivity = AtomicLong(t0)
        val gotContent = AtomicBoolean(false)
        val endsComplete = AtomicBoolean(false)
        fun touch() { lastActivity.set(System.currentTimeMillis()) }
        fun delta(text: String, onDelta: (String) -> Unit) {
            val now = System.currentTimeMillis()
            if (firstAt < 0) firstAt = now
            lastDeltaAt = now
            full.append(text); onDelta(text)
            lastActivity.set(now); gotContent.set(true)
            val tail = full.toString().trimEnd()
            endsComplete.set(tail.isNotEmpty() && tail.last() in TERMINALS)
        }
    }

    /**
     * Reads `data:` lines off [resp] until [handle] returns a stop reason, `[DONE]`, or the body ends.
     * [handle] gets the (normally empty) `event:` type, the parsed JSON, and the state; non-JSON lines
     * are skipped.
     */
    private fun pumpSse(resp: Response, tag: String, handle: (event: String, obj: JSONObject, st: StreamState) -> String?): String {
        val call = currentCall
        val t0 = System.currentTimeMillis()
        val st = StreamState(t0)
        var stop = ""
        val streamDone = AtomicBoolean(false)
        val idleCancelled = AtomicBoolean(false)

        // OpenClaw streams the visible reply quickly but can hold the SSE open ~30-60s before
        // it emits finish_reason/[DONE]. Don't make TTS wait on that: once the text has settled
        // (ends on a full sentence, then QUIET_MS of silence) we consider the reply done. A
        // hard cap covers a reply that trails off mid-sentence.
        Thread {
            while (!streamDone.get()) {
                try { Thread.sleep(250) } catch (_: InterruptedException) { break }
                if (!st.gotContent.get()) continue
                val idle = System.currentTimeMillis() - st.lastActivity.get()
                if ((idle > QUIET_MS && st.endsComplete.get()) || idle > IDLE_HARD_CAP_MS) {
                    idleCancelled.set(true); runCatching { call?.cancel() }; break
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val reader = resp.body!!.charStream().buffered()
            var event = ""
            run stream@{
                reader.lineSequence().forEach { raw ->
                    val line = raw.trim()
                    // Tolerate named events (`event: <type>` before `data:`); chat-completions sends none.
                    if (line.startsWith("event:")) { event = line.removePrefix("event:").trim(); return@forEach }
                    if (line.isEmpty()) { event = ""; return@forEach }
                    if (!line.startsWith("data:")) return@forEach
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") { stop = "[DONE]"; return@stream }
                    if (data.isEmpty()) return@forEach
                    val obj = runCatching { JSONObject(data) }.getOrNull() ?: return@forEach
                    handle(event, obj, st)?.let { stop = it; return@stream }
                }
            }
        } catch (e: Exception) {
            if (!idleCancelled.get()) { streamDone.set(true); throw e }  // real error, not our quiet-cancel
            stop = "idle"
        } finally {
            streamDone.set(true)
        }
        runCatching { call?.cancel() }   // drop the lingering connection immediately
        Log.i(TAG, "$tag stream end via '$stop' firstTok=${if (st.firstAt<0) -1 else st.firstAt-t0}ms " +
            "lastDelta=${if (st.lastDeltaAt<0) -1 else st.lastDeltaAt-t0}ms total=${System.currentTimeMillis()-t0}ms len=${st.full.length}")
        return st.full.toString()
    }

    // ---------------------------------------------------------------------------------------------
    // Slash commands
    // ---------------------------------------------------------------------------------------------

    companion object {
        private const val TAG = "ClawPTT"
        private const val CHANNEL = "clawptt"       // x-openclaw-message-channel: session ingress label
        private const val QUIET_MS = 2000L          // silence after a full sentence = reply done
        private const val IDLE_HARD_CAP_MS = 7000L  // backstop when the reply lacks terminal punctuation
        private val TERMINALS = charArrayOf('.', '!', '?', '…', '"', '”', ')', ']', '’')
    }
}
