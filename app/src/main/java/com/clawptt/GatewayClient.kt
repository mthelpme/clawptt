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
 * Two streaming transports (docs.openclaw.ai/gateway/openai-http-api and
 * docs.openclaw.ai/gateway/openresponses-http-api):
 *  - `/v1/chat/completions` (default): anonymous `data:` SSE chunks with `choices[0].delta.content`.
 *  - `/v1/responses` (opt-in via [Config.responsesApi]): named `event:` SSE events, and a documented
 *    `instructions` field for the system prompt. Disabled by default on the gateway, so a 404 falls
 *    back to chat-completions transparently for that request.
 *
 * Session routing (both endpoints, see [applyRouting]): app-owned "clawptt:" keys go in the
 * `x-openclaw-session-key` header (explicit routing — these sessions are then listable via
 * sessions_list); legacy "rabbit-r1:" keys keep using the OpenAI `user` field, from which the
 * gateway derives its own stable key. Never both.
 */
class GatewayClient(private val cfg: Config) {

    // No overall call timeout for streaming; abort only if the stream stalls for readTimeout.
    // readTimeout is the max gap between bytes — during a long tool-using task NO bytes flow until
    // the agent emits its first token, so this caps how long that first-token wait may be (5 min).
    // Derived from the shared root (same dispatcher/pool as STT/TTS); timeouts are ours alone.
    private val streamHttp: OkHttpClient = Net.base.newBuilder()
        .callTimeout(0, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .build()

    // Short-lived client for the fire-and-forget `/stop` control message: bounded so a wedged
    // gateway can't pin a background thread for minutes.
    private val quickHttp: OkHttpClient = Net.base.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    @Volatile private var currentCall: okhttp3.Call? = null

    /** Aborts the in-flight chat request (drops the connection to OpenClaw). */
    fun cancel() { runCatching { currentCall?.cancel() } }

    /**
     * Streams the reply via SSE. Calls onDelta for each token as it arrives; returns the full
     * text when the stream ends. Blocking; call off the main thread.
     */
    fun chatStream(userText: String, imageB64: String? = null, onStatus: (String) -> Unit = {}, onDelta: (String) -> Unit): String {
        if (cfg.responsesApi) {
            // null = endpoint not enabled on this gateway (404): fall through to chat-completions.
            responsesStream(userText, imageB64, onStatus, onDelta)?.let { return it }
        }
        return chatCompletionsStream(userText, imageB64, onStatus, onDelta)
    }

    // ---------------------------------------------------------------------------------------------
    // Request building — shared by both transports, sendStop() and GatewayApi.probeStatus().
    // ---------------------------------------------------------------------------------------------

    /**
     * Body for `POST /v1/chat/completions` (docs.openclaw.ai/gateway/openai-http-api).
     * [headerRouted] = the session key travels in the `x-openclaw-session-key` header, so the `user`
     * field is OMITTED (never send both — the header is the explicit override, `user` the derived one).
     */
    internal fun chatBody(userText: String, imageB64: String?, stream: Boolean, headerRouted: Boolean): JSONObject {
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
            if (!headerRouted) put("user", cfg.sessionKey)
            // Docs: `max_completion_tokens` is the current field name (reasoning tokens included);
            // `max_tokens` is the legacy alias, ignored for precedence when both are set. 0 = omit.
            if (cfg.maxReplyTokens > 0) put("max_completion_tokens", cfg.maxReplyTokens)
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", cfg.systemPrompt))
                put(JSONObject().put("role", "user").put("content", userContent))
            })
        }
    }

    /**
     * Body for `POST /v1/responses` (docs.openclaw.ai/gateway/openresponses-http-api). `instructions`
     * is "merged into the system prompt"; `input` is a message item whose content is a string for a
     * plain voice turn or parts when a photo is attached. The doc's `input_image` example uses a
     * `source` object (`{type:"url", url}` shown; base64 is stated as supported and the sibling
     * `input_file` example gives the base64 shape: `{type:"base64", media_type, data}`), so the photo
     * is sent that way rather than as a chat-completions style `image_url` data URI. `max_output_tokens`
     * is this endpoint's documented "best-effort output limit" — the `max_completion_tokens` analogue.
     * `previous_response_id` is deliberately NOT used: our own session key routing does the threading.
     */
    internal fun responsesBody(userText: String, imageB64: String?, stream: Boolean, headerRouted: Boolean): JSONObject {
        // `input_text` is the OpenResponses text part type; the doc copy doesn't spell it out (only
        // input_image/input_file), so text-only turns use the documented plain-string content form.
        val content: Any = if (imageB64 != null) JSONArray()
            .put(JSONObject().put("type", "input_text").put("text", userText))
            .put(JSONObject().put("type", "input_image").put("source", JSONObject()
                .put("type", "base64").put("media_type", "image/jpeg").put("data", imageB64)))
        else userText
        return JSONObject().apply {
            put("model", cfg.model)
            put("stream", stream)
            put("instructions", cfg.systemPrompt)
            if (!headerRouted) put("user", cfg.sessionKey)
            if (cfg.maxReplyTokens > 0) put("max_output_tokens", cfg.maxReplyTokens)
            put("input", JSONArray().put(JSONObject()
                .put("type", "message").put("role", "user").put("content", content)))
        }
    }

    /**
     * Common headers + session routing. Docs (openai-http-api, "Session routing"): `user` derives a
     * stable key; `x-openclaw-session-key` is explicit routing for application-owned keys (rejected
     * 400 for reserved namespaces `subagent:`/`cron:`/`acp:` — "clawptt:" is ours, but see [routed]).
     */
    internal fun applyHeaders(b: Request.Builder, headerRouted: Boolean): Request.Builder {
        b.addHeader("Authorization", "Bearer ${cfg.token}")
            .addHeader("Content-Type", "application/json")
            .addHeader("x-openclaw-message-channel", CHANNEL)   // label the session as ClawPTT, not the default "openai"
        if (headerRouted) b.addHeader("x-openclaw-session-key", cfg.sessionKey)
        if (cfg.underlyingModel.isNotBlank()) b.addHeader("x-openclaw-model", cfg.underlyingModel)
        return b
    }

    /** True when the current session key is app-owned and should ride in the routing header. */
    internal fun headerRouted(): Boolean = cfg.isGatewayKey(cfg.sessionKey)

    /**
     * Executes a routed request, building it via [make] (called with headerRouted). If the
     * header-routed form comes back HTTP 400 — the gateway validates the key format and the format
     * is app-chosen, so a future rule could reject it — retry ONCE with legacy `user` routing so the
     * turn still goes through (into a `user`-derived session; the Log.w makes the silent switch visible).
     * Returns the open Response; the caller owns closing it. [track] registers the call for [cancel].
     */
    internal fun executeRouted(http: OkHttpClient, track: Boolean, make: (headerRouted: Boolean) -> Request): Response {
        val routed = headerRouted()
        val first = http.newCall(make(routed)).also { if (track) currentCall = it }.execute()
        if (!routed || first.code != 400) return first
        val why = runCatching { first.body?.string()?.take(200) }.getOrNull()
        first.close()
        Log.w(TAG, "x-openclaw-session-key rejected (400: $why) — retrying with user-field routing")
        return http.newCall(make(false)).also { if (track) currentCall = it }.execute()
    }

    private fun post(url: String, body: JSONObject, headerRouted: Boolean, sse: Boolean): Request =
        applyHeaders(Request.Builder().url(url), headerRouted)
            .apply { if (sse) addHeader("Accept", "text/event-stream") }
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

    // ---------------------------------------------------------------------------------------------
    // Transports
    // ---------------------------------------------------------------------------------------------

    private fun chatCompletionsStream(userText: String, imageB64: String?, onStatus: (String) -> Unit, onDelta: (String) -> Unit): String {
        val resp = executeRouted(streamHttp, track = true) { routed ->
            post("${cfg.baseUrl}/v1/chat/completions", chatBody(userText, imageB64, true, routed), routed, sse = true)
        }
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

    /**
     * `/v1/responses` streaming. Returns null when the gateway answers 404 (endpoint disabled —
     * `gateway.http.endpoints.responses.enabled` is off by default) so the caller can fall back.
     * Event types per the docs: response.created, response.in_progress, response.output_item.added,
     * response.content_part.added, response.output_text.delta, response.output_text.done,
     * response.content_part.done, response.output_item.done, response.completed, response.failed;
     * the stream ends with `data: [DONE]` (also after response.failed).
     */
    private fun responsesStream(userText: String, imageB64: String?, onStatus: (String) -> Unit, onDelta: (String) -> Unit): String? {
        val resp = executeRouted(streamHttp, track = true) { routed ->
            post("${cfg.baseUrl}/v1/responses", responsesBody(userText, imageB64, true, routed), routed, sse = true)
        }
        resp.use {
            if (resp.code == 404) {
                Log.w(TAG, "/v1/responses is 404 on this gateway — falling back to /v1/chat/completions for this turn")
                return null
            }
            if (!resp.isSuccessful) throw RuntimeException("responses HTTP ${resp.code}: ${resp.body?.string()?.take(200)}")
            return pumpSse(resp, "responses") { event, obj, st ->
                // The type is on the `event:` line; OpenResponses also repeats it as `type` in the JSON.
                when (val type = event.ifEmpty { obj.optString("type") }) {
                    "response.output_text.delta" -> {
                        // Text lives in `delta` per OpenResponses; `text` tolerated defensively.
                        val d = obj.optString("delta").ifEmpty { obj.optString("text") }
                        if (d.isNotEmpty()) st.delta(d, onDelta)
                        null
                    }
                    // Lifecycle events: no text yet but the run is alive — mirror the tool_calls
                    // status path (the UI shows the label) and count it as watchdog activity.
                    "response.created", "response.in_progress" -> { st.touch(); onStatus(type.removePrefix("response.")); null }
                    "response.output_item.added" -> {
                        // A function_call item is the closest analogue to chat-completions tool_calls.
                        st.touch()
                        obj.optJSONObject("item")?.takeIf { it.optString("type") == "function_call" }
                            ?.optString("name")?.takeIf { it.isNotEmpty() }?.let(onStatus)
                        null
                    }
                    "response.completed" -> "completed"
                    "response.failed" -> {
                        val r = obj.optJSONObject("response")
                        val err = r?.optJSONObject("error") ?: obj.optJSONObject("error")
                        throw RuntimeException(err?.optString("message")?.ifEmpty { null } ?: "response.failed")
                    }
                    else -> null   // output_text.done / content_part.* / output_item.done: nothing to do
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Shared SSE reader + quiet-cancel watchdog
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
     * Reads `event:`/`data:` lines off [resp] until [handle] returns a stop reason, `[DONE]`, or the
     * body ends. [handle] gets the event type ("" on the anonymous chat-completions stream), the
     * parsed JSON, and the state; lines that aren't JSON are skipped.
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
                    // `event: <type>` precedes its `data:` line on /v1/responses; a blank line ends the event.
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

    /**
     * Fire-and-forget `/stop` to the current session (same routing as a chat turn, `stream:false`).
     * docs.openclaw.ai/tools/slash-commands lists `/stop` as a standalone command that aborts the
     * running agent run for the session — useful because [cancel] only drops OUR connection; the
     * gateway-side run (and any tool it's in the middle of) keeps going. Whether the OpenAI HTTP
     * ingress honours in-band slash commands is unconfirmed in the docs, hence opt-in behind
     * [Config.slashCommands] (no-op otherwise): if it isn't honoured, the LLM just sees "/stop" as a
     * message in the thread. Response and errors are swallowed; runs on a background thread.
     */
    fun sendStop() {
        if (!cfg.slashCommands) return
        Thread {
            runCatching {
                executeRouted(quickHttp, track = false) { routed ->
                    post("${cfg.baseUrl}/v1/chat/completions", chatBody("/stop", null, false, routed), routed, sse = false)
                }.use { Log.i(TAG, "/stop sent → HTTP ${it.code}") }
            }.onFailure { Log.w(TAG, "/stop failed: ${it.message}") }
        }.apply { isDaemon = true; name = "clawptt-stop"; start() }
    }

    companion object {
        private const val TAG = "ClawPTT"
        private const val CHANNEL = "clawptt"       // x-openclaw-message-channel: session ingress label
        private const val QUIET_MS = 2000L          // silence after a full sentence = reply done
        private const val IDLE_HARD_CAP_MS = 7000L  // backstop when the reply lacks terminal punctuation
        private val TERMINALS = charArrayOf('.', '!', '?', '…', '"', '”', ')', ']', '’')
    }
}
