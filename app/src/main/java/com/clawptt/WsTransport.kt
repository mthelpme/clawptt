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
        val r = run ?: return
        // Release the waiting caller immediately; the abort itself is best-effort.
        r.terminal = r.terminal ?: "aborted"
        r.done.countDown()
        Thread({
            ws.request("chat.abort", JSONObject().apply {
                put("sessionKey", r.sessionKey)
                put("runId", r.runId)
            }, timeoutMs = 8_000)
        }, "clawptt-abort").apply { isDaemon = true }.start()
    }

    // ---------------------------------------------------------------------------------------------
    // Events
    // ---------------------------------------------------------------------------------------------

    private fun onEvent(name: String, payload: JSONObject) {
        val r = run ?: return
        // `chat` and `agent` events fan out for EVERY session on this connection, so both the session
        // and the run have to match or one thread's turn would render into another's.
        if (payload.optString("sessionKey") != r.sessionKey) return
        if (payload.optString("runId") != r.runId) return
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
     * Live tool activity, from the `item` stream rather than the raw `tool` stream. `item` needs no
     * capability (it's a full fanout), already carries a formatted `title` like "web_search …", and
     * omits tool arguments and results entirely — which the raw stream ships uncapped.
     */
    private fun onAgent(r: Run, payload: JSONObject) {
        val stream = payload.optString("stream")
        if (stream == "error" && payload.optJSONObject("data")?.optString("reason") == "seq gap") {
            // Events were dropped; a stale tool line is worse than none.
            runCatching { r.onStatus?.invoke("") }
            return
        }
        if (stream != "item") return
        if (payload.optBoolean("isHeartbeat", false)) return
        val data = payload.optJSONObject("data") ?: return
        if (data.optString("kind") != "tool") return
        // `update` is the chatty phase (non-exec tool progress isn't throttled server-side) and adds
        // nothing to a one-line indicator.
        if (data.optString("phase") == "update") return
        val title = data.optString("title").ifBlank { data.optString("name") }
        if (title.isBlank()) return

        // Coalesce: item events for tools are explicitly not paced by the gateway.
        val now = System.currentTimeMillis()
        if (now - r.lastStatusAt < STATUS_COALESCE_MS) return
        r.lastStatusAt = now
        runCatching { r.onStatus?.invoke(title.take(TITLE_MAX)) }
    }

    // ---------------------------------------------------------------------------------------------
    // Identity + attachments
    // ---------------------------------------------------------------------------------------------

    /**
     * The gateway's own key for this conversation, so a thread keeps its context across transports.
     * An HTTP turn's `user` field is derived server-side into `agent:<agentId>:openai-user:<user>`,
     * and reusing that exact shape means flipping transports continues the same session rather than
     * silently starting a new one.
     */
    private fun sessionKey(): String = "agent:${agentId()}:openai-user:${cfg.sessionKey}"

    /** `openclaw/<agentId>`; the `default` alias resolves to the `main` agent. */
    private fun agentId(): String {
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
    }
}
