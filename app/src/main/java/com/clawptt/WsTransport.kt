package com.clawptt

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A chat turn over the Gateway WebSocket protocol: `chat.send`, then the `chat` event stream, ended
 * by a real terminal event.
 *
 * The headline win over the SSE path is that end-of-turn is *known* rather than guessed. HTTP gives
 * no reliable completion signal — the gateway holds the socket open long after the last token — so
 * [GatewayClient] has to infer "done" from a quiet gap after sentence-ending punctuation. Here a
 * `state` of `final`/`aborted`/`error` says so outright, and [cancel] is a genuine server-side abort
 * instead of merely hanging up while the agent keeps working.
 *
 * Blocking, per [ChatTransport]: the caller's worker thread waits on a latch while the socket's
 * listener thread feeds deltas in.
 */
class WsTransport(private val cfg: Config, private val ws: WsClient) : ChatTransport {

    /** State for the one turn currently in flight. */
    private class Run(val runId: String, val sessionKey: String) {
        val done = CountDownLatch(1)
        @Volatile var text = ""                  // last cumulative snapshot from the gateway
        @Volatile var terminal: String? = null   // "final" | "aborted" | "error"
        @Volatile var errorMessage: String? = null
        @Volatile var errorKind: String? = null
        @Volatile var onDelta: ((String) -> Unit)? = null
        @Volatile var onStatus: ((String) -> Unit)? = null
        @Volatile var lastStatusAt = 0L
    }

    @Volatile private var run: Run? = null

    init {
        // The socket is shared, so route only what belongs to the active run (see filtering below).
        ws.onEvent = ::onEvent
    }

    override fun chatStream(
        userText: String,
        imageB64: String?,
        onStatus: (String) -> Unit,
        onDelta: (String) -> Unit,
    ): String {
        if (!ws.ensureConnected()) {
            // Deliberately loud rather than silently falling back to HTTP: a transport problem should
            // look like one. The state detail carries the reason (pairing, auth, unreachable).
            throw RuntimeException(ws.detail ?: "gateway socket unavailable")
        }

        val sessionKey = sessionKey()
        // The idempotency key IS the runId the gateway reports back, so we can match our own events.
        val runId = UUID.randomUUID().toString()
        val r = Run(runId, sessionKey).apply {
            this.onDelta = onDelta
            this.onStatus = onStatus
        }
        run = r

        val params = JSONObject().apply {
            put("sessionKey", sessionKey)
            put("agentId", agentId())
            put("message", userText)          // the field is `message`, not `text`
            put("idempotencyKey", runId)
            if (imageB64 != null) attachment(imageB64)?.let { put("attachments", JSONArray().put(it)) }
        }

        Log.i(TAG, "chat.send run=${runId.take(8)} sk=$sessionKey img=${imageB64 != null}")
        try {
            when (val res = ws.request("chat.send", params, timeoutMs = 30_000)) {
                is WsClient.Result.Ok -> {
                    val status = res.payload?.optString("status").orEmpty()
                    // "ok"/"error"/"timeout" are terminal acks for an already-settled run — no events
                    // will follow, so don't wait for any. ("timeout" means *aborted*, confusingly.)
                    when (status) {
                        "ok" -> return res.payload?.optString("text").orEmpty()
                        "error" -> throw RuntimeException(
                            res.payload?.optString("summary")?.ifBlank { null } ?: "run failed")
                        "timeout" -> return r.text     // aborted earlier; nothing more to say
                    }
                }
                is WsClient.Result.Rejected -> throw RuntimeException("${res.code}: ${res.message}")
                is WsClient.Result.NotSent -> throw RuntimeException("not sent: ${res.why}")
                // Sent but unacknowledged: the run may well be live, so fall through and wait for its
                // events rather than retrying (the idempotency key makes a blind retry unsafe).
                is WsClient.Result.Unknown -> Log.w(TAG, "chat.send ack unknown: ${res.why}")
            }

            // Wait for a terminal event. The cap is a backstop only — the gateway's own agent timeout
            // is far longer, and a lost run must never pin the worker thread forever.
            if (!r.done.await(TURN_CAP_MS, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "no terminal chat event in ${TURN_CAP_MS}ms for run ${runId.take(8)}")
                return r.text
            }
            when (r.terminal) {
                "error" -> throw RuntimeException(
                    listOfNotNull(r.errorKind, r.errorMessage?.ifBlank { null })
                        .joinToString(": ").ifBlank { "run failed" })
                // Aborted carries whatever partial text existed — hand it back, don't throw.
                else -> return r.text
            }
        } finally {
            if (run === r) run = null
        }
    }

    /** Real server-side abort, not just a dropped socket. */
    override fun cancel() {
        val r = run
        if (r == null) {
            // Nothing in flight: the reply already finished, so Stop only stops playback. This is the
            // common case for pressing Stop while the answer is being spoken.
            Log.i(TAG, "cancel: no run in flight (nothing to abort server-side)")
            return
        }
        // Release the waiting caller immediately; the abort itself is best-effort.
        r.terminal = r.terminal ?: "aborted"
        r.done.countDown()
        Thread({
            val res = ws.request("chat.abort", JSONObject().apply {
                put("sessionKey", r.sessionKey)
                put("runId", r.runId)
            }, timeoutMs = 8_000)
            Log.i(TAG, "chat.abort run=${r.runId.take(8)} -> $res")
        }, "clawptt-abort").apply { isDaemon = true }.start()
    }

    // ---------------------------------------------------------------------------------------------
    // Events
    // ---------------------------------------------------------------------------------------------

    private fun onEvent(name: String, payload: JSONObject) {
        val r = run
        if (r == null) { if (name == "agent") Log.i(TAG, "ev $name dropped: no active run"); return }
        // `chat` and `agent` events fan out for EVERY session on this connection, so both the session
        // and the run have to match or one thread's turn would render into another's.
        val sk = payload.optString("sessionKey")
        val rid = payload.optString("runId")
        if (sk != r.sessionKey || rid != r.runId) {
            // Loud on purpose: a key/run mismatch silently drops the whole stream, which is exactly
            // the failure mode where tool activity "just doesn't appear".
            if (name == "agent") Log.i(TAG, "ev agent dropped: sk='${sk}' vs '${r.sessionKey}', run='${rid.take(8)}' vs '${r.runId.take(8)}'")
            return
        }
        if (name == "agent") {
            val d = payload.optJSONObject("data")
            Log.i(TAG, "ev agent stream=${payload.optString("stream")} kind=${d?.optString("kind")} " +
                "phase=${d?.optString("phase")} title=${d?.optString("title")?.take(40)}")
        }
        when (name) {
            "chat" -> onChat(r, payload)
            "agent" -> onAgent(r, payload)
        }
    }

    private fun onChat(r: Run, payload: JSONObject) {
        when (payload.optString("state")) {
            "status" -> {}      // startup phase; the caller already shows "Thinking…"
            "delta" -> {
                // Every delta also carries the full cumulative text under `message`. Prefer that: it
                // is immune to the `replace` case that plain deltaText concatenation gets wrong.
                val full = assistantText(payload) ?: return
                emit(r, full)
            }
            "final" -> {
                assistantText(payload)?.let { emit(r, it) }
                r.terminal = "final"; r.done.countDown()
            }
            "aborted" -> {
                // Not an error: partial text produced before the abort arrives here.
                assistantText(payload)?.let { emit(r, it) }
                r.terminal = "aborted"; r.done.countDown()
            }
            "error" -> {
                r.errorKind = payload.optString("errorKind").ifBlank { null }
                r.errorMessage = payload.optString("errorMessage").ifBlank { null }
                r.terminal = "error"; r.done.countDown()
            }
        }
    }

    /**
     * Advances the reply to [full] (a cumulative snapshot), emitting only the newly-appended tail.
     *
     * On the rare non-prefix rewrite the gateway marks `replace`, nothing is emitted: the caller
     * accumulates deltas by appending, so it can't un-append. The final text we return is the last
     * snapshot either way, and the caller re-renders from that at turn end, so the only cost is a
     * momentarily stale live line rather than a wrong stored reply.
     */
    private fun emit(r: Run, full: String) {
        val prev = r.text
        if (full == prev) return
        r.text = full
        if (full.startsWith(prev)) {
            val tail = full.substring(prev.length)
            if (tail.isNotEmpty()) runCatching { r.onDelta?.invoke(tail) }
        }
    }

    /** `payload.message.content[].text` for the assistant snapshot. */
    private fun assistantText(payload: JSONObject): String? {
        val msg = payload.optJSONObject("message") ?: return null
        if (msg.optString("role") != "assistant") return null
        val content = msg.optJSONArray("content") ?: return null
        for (i in 0 until content.length()) {
            val part = content.optJSONObject(i) ?: continue
            if (part.optString("type") != "text") continue
            val t = part.optString("text")
            if (t.isNotEmpty()) return t
        }
        return null
    }

    /**
     * Live tool activity.
     *
     * Reads the **`tool`** stream, which requires the `tool-events` capability at connect: without
     * it the gateway never registers this connection as a recipient and sends nothing. (The `item`
     * stream looked like a cap-free alternative on paper, but observing a real run showed only
     * `lifecycle`, `run_status` and `assistant` arriving — no `item` at all — so the raw stream it
     * is.) Phases are `start | input_delta | update | review | result`.
     *
     * `start` carries `name` and the (redacted but **uncapped**) `args`; `meta` — the pretty
     * "<tool> <detail>" suffix — only appears on `result`. So we build the label ourselves and
     * truncate hard: tool arguments can be a whole file body, and this lands on a 480px strip.
     */
    private fun onAgent(r: Run, payload: JSONObject) {
        val stream = payload.optString("stream")
        if (stream == "error" && payload.optJSONObject("data")?.optString("reason") == "seq gap") {
            // Events were dropped; a stale tool line is worse than none.
            runCatching { r.onStatus?.invoke("") }
            return
        }
        if (payload.optBoolean("isHeartbeat", false)) return
        val data = payload.optJSONObject("data") ?: return

        val label = when (stream) {
            "tool" -> when (data.optString("phase")) {
                // `update`/`input_delta` are the chatty phases (non-exec tool progress isn't throttled
                // server-side) and add nothing to a one-line indicator.
                "start" -> data.optString("name").ifBlank { null }?.let { n ->
                    argHint(data.optJSONObject("args"))?.let { "$n: $it" } ?: n
                }
                "result" -> data.optString("name").ifBlank { null }?.let { n ->
                    data.optString("meta").ifBlank { null }?.let { "$n: $it" } ?: n
                }
                else -> null
            }
            // Kept in case a gateway build does fan these out — `title` is already formatted.
            "item" -> if (data.optString("kind") == "tool" && data.optString("phase") != "update")
                data.optString("title").ifBlank { data.optString("name") }.ifBlank { null } else null
            else -> null
        } ?: return

        // Coalesce: tool events are explicitly not paced by the gateway's text throttle.
        val now = System.currentTimeMillis()
        if (now - r.lastStatusAt < STATUS_COALESCE_MS) return
        r.lastStatusAt = now
        runCatching { r.onStatus?.invoke(label.take(TITLE_MAX)) }
    }

    /**
     * A short, safe hint from a tool's arguments — the first plausibly-descriptive string value.
     * Never the whole object: `args` has no length cap on the wire and may carry a file body.
     */
    private fun argHint(args: JSONObject?): String? {
        if (args == null) return null
        for (key in ARG_KEYS) {
            val v = args.optString(key).ifBlank { null } ?: continue
            return v.replace('\n', ' ').trim().take(ARG_MAX)
        }
        // Fall back to the first short string field rather than guessing a key name.
        val it = args.keys()
        while (it.hasNext()) {
            val v = args.optString(it.next()).ifBlank { null } ?: continue
            if (v.length <= ARG_MAX * 2) return v.replace('\n', ' ').trim().take(ARG_MAX)
        }
        return null
    }

    // ---------------------------------------------------------------------------------------------
    // Identity + attachments
    // ---------------------------------------------------------------------------------------------

    /**
     * A **device-scoped** session key: `agent:<agentId>:clawptt:<device>:<conversation>`.
     *
     * This deliberately does NOT reuse the `openai-user:` shape the gateway derives for HTTP turns.
     * That shape was chosen so a thread could carry across transports, but it put this device inside
     * a namespace the gateway itself owns and creates, and turns from here ended up merged with the
     * operator's main control-panel session — which then lost history to context compaction. Owning a
     * namespace no one else writes to is worth more than cross-transport continuity.
     *
     * Both components matter: the device id keeps two devices (or this device and the control panel)
     * apart, and the per-conversation id keeps "New chat" making a genuinely new thread. `clawptt` is
     * not one of the gateway's reserved suffix prefixes (`subagent:`, `cron:`, `acp:`).
     *
     * Consequence, accepted deliberately: a thread started over HTTP does not continue over the
     * socket, because they no longer address the same session.
     */
    private fun sessionKey(): String {
        val device = runCatching { DeviceIdentity.loadOrCreate(cfg).deviceId.take(12) }
            .getOrDefault("nodevice")
        // cfg.sessionKey is "rabbit-r1:<uuid>"; the uuid alone is the per-conversation part.
        val convo = cfg.sessionKey.substringAfterLast(':').ifBlank { "main" }
        return "agent:${agentId()}:clawptt:$device:$convo"
    }

    /**
     * The agent to address. Prefer the id the gateway reported in `hello-ok` — hardcoding "main" is a
     * real hazard: when the agent segment is the default id and that id is *not* in the gateway's
     * roster, the session store's legacy-discovery path seeds the lookup with `agent:main:main`, the
     * operator's own main row. Fall back to the configured agent target only if hello-ok said nothing.
     */
    private fun agentId(): String {
        ws.agentId?.takeIf { it.isNotBlank() }?.let { return it }
        val m = cfg.model.trim()
        val id = if (m.startsWith("openclaw/")) m.removePrefix("openclaw/") else m
        return if (id.isBlank() || id == "default" || id == "openclaw") "main" else id
    }

    /** A vision JPEG, validated against the server-advertised cap before it goes near the socket. */
    private fun attachment(imageB64: String): JSONObject? {
        val decoded = imageB64.length * 3L / 4        // base64 inflates ~4/3
        if (decoded > ws.maxImageBytes) {
            Log.w(TAG, "vision image ${decoded}B exceeds gateway cap ${ws.maxImageBytes}B — sending text only")
            return null
        }
        return JSONObject().apply {
            put("type", "image")
            put("mimeType", "image/jpeg")
            put("fileName", "photo.jpg")
            put("content", imageB64)                  // the payload field is `content`
        }
    }

    companion object {
        private const val TAG = "ClawPTT"
        /** Backstop only; the gateway's agent timeout is much longer. */
        private const val TURN_CAP_MS = 5 * 60 * 1000L
        private const val STATUS_COALESCE_MS = 120L
        private const val TITLE_MAX = 64
        private const val ARG_MAX = 32
        /** Argument names most likely to describe what a tool is doing, in preference order. */
        private val ARG_KEYS = listOf("query", "q", "command", "path", "file", "url", "pattern", "text", "name")
    }
}
