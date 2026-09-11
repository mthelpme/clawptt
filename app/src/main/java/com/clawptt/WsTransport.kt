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
class WsTransport(
    private val ctx: android.content.Context,
    private val cfg: Config,
    private val ws: WsClient,
) : ChatTransport {

    /** State for the one turn currently in flight. */
    private class Run(val runId: String, val sessionKey: String) {
        val done = CountDownLatch(1)
        @Volatile var raw = ""                   // last cumulative snapshot from the gateway
        @Volatile var text = ""                  // what the caller sees: commentary removed
        /** Offset in [raw] where the segment after the most recent tool call begins. */
        @Volatile var segStart = 0
        /** True once a tool has run: from then on a segment is only shown if nothing follows it. */
        @Volatile var suppressing = false
        /** Segment starts, in order, so a blank final segment can fall back to the last real one. */
        val bounds = mutableListOf(0)
        @Volatile var terminal: String? = null   // "final" | "aborted" | "error"
        @Volatile var errorMessage: String? = null
        @Volatile var errorKind: String? = null
        @Volatile var onDelta: ((String) -> Unit)? = null
        @Volatile var onStatus: ((String) -> Unit)? = null
        @Volatile var onImage: ((String) -> Unit)? = null
        @Volatile var onSegmentEnd: (() -> Unit)? = null
        @Volatile var lastStatusAt = 0L
        /** Preamble items seen — the gateway's own marker for text written before a tool call. */
        @Volatile var preambles = 0
        /** This run's opening line comes from preamble items rather than chat text; see onPreamble. */
        @Volatile var usePreambles = false
        /** A preamble line was shown, so the next text must start a new paragraph. */
        @Volatile var sepPending = false
        /** Chat characters passed through to [text]; the rest of [raw] was withheld as commentary. */
        @Volatile var fromChat = 0
    }

    @Volatile private var run: Run? = null

    /** Late reply on this session, outside any turn we started — see [outOfBand]. */
    @Volatile var onOutOfBand: ((String) -> Unit)? = null
    /** A picture on such a reply, saved locally. */
    @Volatile var onOutOfBandImage: ((String) -> Unit)? = null

    /** runIds already surfaced out-of-band, so a repeated terminal event can't double-post. */
    private val seenOutOfBand = object : LinkedHashSet<String>() {
        override fun add(element: String): Boolean {
            if (size >= 32) iterator().let { if (it.hasNext()) { it.next(); it.remove() } }
            return super.add(element)
        }
    }

    /** Serialises media sweeps so a slow download can never pile threads up behind a fast talker. */
    private val media = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "clawptt-media").apply { isDaemon = true }
    }

    init {
        // The socket is shared, so route only what belongs to the active run (see filtering below).
        ws.onEvent = ::onEvent
    }

    override fun chatStream(
        userText: String,
        imageB64: String?,
        onStatus: (String) -> Unit,
        onImage: (String) -> Unit,
        onSegmentEnd: () -> Unit,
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
            this.onImage = onImage
            this.onSegmentEnd = onSegmentEnd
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
                        // Aborted earlier; nothing more to say. Flush anyway so a turn that
                        // withheld text before settling can't strand it (no-op if nothing is held).
                        "timeout" -> { flushAnswer(r); return r.text }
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
                flushAnswer(r)          // no terminal event ever came; don't strand withheld text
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
        // `chat` and `agent` events fan out for EVERY session on this connection, so both the session
        // and the run have to match or one thread's turn would render into another's.
        val r = run
        val sk = payload.optString("sessionKey")
        val rid = payload.optString("runId")
        if (r == null || sk != r.sessionKey || rid != r.runId) {
            // Not this turn's. That is not automatically noise: an async skill (image generation,
            // say) answers long after the turn that asked for it, in a run of its own — so a
            // terminal `chat` event on *this device's* session is a real, late reply.
            if (name == "chat") outOfBand(sk, rid, payload)
            // Loud on purpose for the two run-scoped streams: a silent drop is exactly the failure
            // mode where activity "just doesn't appear". Everything else (health, presence) is
            // connection-wide, never carries a runId, and would drown the useful lines.
            if (name == "chat" || name == "agent") {
                Log.i(TAG, "ev $name unmatched: st=${payload.optString("state")} sk='$sk' " +
                    "run=${rid.take(8)} (active sk='${r?.sessionKey}' run=${r?.runId?.take(8)})")
            }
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
                flushAnswer(r)
                r.terminal = "final"; r.done.countDown()
                // Deliberately after the latch: media must never delay the spoken reply.
                r.onImage?.let { cb -> sweepInboundMedia(r.sessionKey, cb) }
            }
            "aborted" -> {
                // Not an error: partial text produced before the abort arrives here. Whatever was
                // withheld is released too — a stopped turn should still show what it got.
                assistantText(payload)?.let { emit(r, it) }
                flushAnswer(r)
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
        val prev = r.raw
        if (full == prev) return
        r.raw = full
        if (!full.startsWith(prev)) return       // rare `replace` rewrite; the final snapshot wins
        if (r.suppressing) return                // may turn out to be commentary — see [closeSegment]
        val tail = full.substring(prev.length)
        if (tail.isEmpty()) return
        r.fromChat += tail.length
        var out = tail
        if (r.sepPending) {
            // After a preamble line the first chat text starts a new paragraph instead of running on.
            val t = tail.trimStart()
            if (t.isEmpty()) return            // hold the break for the first real text
            r.sepPending = false
            out = "\n\n$t"
        }
        r.text += out
        runCatching { r.onDelta?.invoke(out) }
    }

    /**
     * Ends the current text segment because a tool call just started.
     *
     * The gateway gives this client nothing to tell an agent's between-tool narration from its
     * actual answer: the chat event carries no `phase`, no `itemId`, and no `textSignature` — just
     * one cumulative string (verified on the wire). Tool calls are the only boundary available, and
     * they line up exactly: what precedes the first one is the "on it, let me look" acknowledgement,
     * what sits between tool calls is narration, and what follows the last one is the answer.
     * From 9.3 the opening line no longer comes through chat at all — it arrives as a preamble item,
     * handled by [onPreamble] — but these boundaries still decide what else is shown.
     *
     * So the opening segment streams live — it is the early spoken reply while tools run — and every
     * later segment is withheld until the run ends. A segment that a further tool call follows was
     * narration and is dropped, having never been shown or spoken, so nothing must be un-said.
     */
    private fun closeSegment(r: Run) {
        if (r.raw.length <= r.segStart && r.suppressing) return   // parallel tools in one burst
        r.segStart = r.raw.length
        r.bounds.add(r.segStart)
        r.suppressing = true
    }

    /**
     * Releases the answer — the segment after the last tool call — on a terminal event.
     *
     * If that segment is empty the agent finished talking before a closing tool call, so the last
     * segment with real text is the answer instead. Nothing is dropped silently: with no tool calls
     * at all there is one segment and this never runs.
     */
    private fun flushAnswer(r: Run) {
        if (!r.suppressing) return
        val answer = segment(r, r.segStart).ifBlank { lastWithheldSegment(r) }
        if (answer.isBlank()) return
        val add = when {
            r.text.isBlank() -> answer.trimStart()
            r.sepPending -> "\n\n" + answer.trimStart()   // after a preamble line: a new paragraph
            else -> answer
        }
        r.sepPending = false
        r.fromChat += answer.length
        r.text += add
        r.suppressing = false                    // a late `final` after this must not re-suppress
        runCatching { r.onDelta?.invoke(add) }
        Log.i(TAG, "reply: ${r.text.length} chars kept, ${r.raw.length - r.fromChat} of ${r.raw.length} " +
            "chat chars dropped as commentary (${r.bounds.size} segment(s)); ${r.preambles} preamble " +
            "item(s)${if (r.usePreambles) ", opening line from preamble" else ""}")
    }

    private fun segment(r: Run, from: Int): String =
        if (from >= r.raw.length) "" else r.raw.substring(from)

    /**
     * The most recent withheld segment that actually holds text.
     *
     * Segment 0 is excluded on purpose: it streamed live and is already in [Run.text], so falling
     * back to it would say the acknowledgement twice.
     */
    private fun lastWithheldSegment(r: Run): String {
        for (i in r.bounds.size - 1 downTo 1) {
            val from = r.bounds[i].coerceAtMost(r.raw.length)
            val to = r.bounds.getOrElse(i + 1) { r.raw.length }.coerceAtMost(r.raw.length)
            if (from >= to) continue
            val seg = r.raw.substring(from, to)
            if (seg.isNotBlank()) return seg
        }
        return ""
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
    /**
     * The opening "on it, let me look" line, delivered as the gateway's own preamble item.
     *
     * Until 9.x the text an agent writes before its first tool call arrived twice — as `chat`
     * deltas, which [emit] streams as the opening segment, and as an `item` event of kind
     * `preamble`. From 9.3 it arrives only as the item: four tool calls now log `2 segments,
     * 0 dropped`, meaning no chat text at all before the last tool, so nothing was spoken while
     * tools ran. The item is the better source anyway — its emitter flushes it as "a complete
     * pre-tool text segment… so channels can safely create their first notification"
     * (`cli-runner/execute-events.ts`), which is exactly what the segment heuristic approximates.
     *
     * Decided once per run: if chat already carried text when the first preamble arrives, this
     * gateway still sends the line both ways, so preambles are ignored and nothing is said twice.
     * Only `phase: end` is used; it carries the complete text in `progressText`.
     */
    private fun onPreamble(r: Run, data: JSONObject) {
        val line = data.optString("progressText").trim()
        val first = r.preambles == 0
        r.preambles++
        if (first) r.usePreambles = r.raw.isBlank()
        Log.i(TAG, "preamble #${r.preambles} chars=${line.length} used=${r.usePreambles}" +
            if (line.isEmpty()) " keys=${data.keys().asSequence().toList()}" else "")
        if (!r.usePreambles || line.isEmpty()) return
        // Later preambles are narration between tool calls: shown only when commentary is not hidden.
        if (!first && cfg.hideCommentary) return
        val add = if (r.text.isBlank()) line else "\n\n$line"
        r.text += add
        r.sepPending = true
        runCatching { r.onDelta?.invoke(add) }
        // A preamble ends only once the line is complete and a tool call is next, so speak it now —
        // waiting for the tool event cost 1.6s on the turn that proved this (51.75 → 53.33).
        runCatching { r.onSegmentEnd?.invoke() }
    }

    private fun onAgent(r: Run, payload: JSONObject) {
        val stream = payload.optString("stream")
        if (stream == "error" && payload.optJSONObject("data")?.optString("reason") == "seq gap") {
            // Events were dropped; a stale tool line is worse than none.
            runCatching { r.onStatus?.invoke("") }
            return
        }
        if (payload.optBoolean("isHeartbeat", false)) return
        val data = payload.optJSONObject("data") ?: return

        // The opening line: from 9.3 it arrives only as this item, never as chat text. See [onPreamble].
        if (stream == "item" && data.optString("kind") == "preamble") {
            if (data.optString("phase") == "end") onPreamble(r, data)
            return
        }

        // Before any label/coalescing early-return below: every tool start must close a segment.
        if (cfg.hideCommentary && stream == "tool" && data.optString("phase") == "start") closeSegment(r)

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

    /**
     * A completed reply on this device's session that no turn of ours is waiting for.
     *
     * OpenClaw's image generation is asynchronous: the tool returns immediately ("working on it
     * now…"), the turn ends, and minutes later the finished picture wakes the agent again — a
     * separate run, with its own runId, carrying the text and the image. Without this the whole
     * second run is discarded and the picture never lands.
     *
     * Scoped to the *current* session key: if the thread has been switched since, the late reply
     * belongs to a thread that is no longer on screen, and appending it here would misfile it.
     */
    private fun outOfBand(sk: String, runId: String, payload: JSONObject) {
        if (payload.optString("state") != "final") return
        if (sk.isBlank() || sk != sessionKey()) return
        synchronized(seenOutOfBand) { if (!seenOutOfBand.add(runId)) return }
        val text = assistantText(payload).orEmpty()
        Log.i(TAG, "out-of-band reply on $sk run=${runId.take(8)} chars=${text.length}")
        runCatching { onOutOfBand?.invoke(text) }
        sweepInboundMedia(sk) { path -> runCatching { onOutOfBandImage?.invoke(path) } }
    }

    /**
     * Fetches any media the agent attached to the reply that just finished, and hands each saved
     * file to the caller.
     *
     * This has to go via `chat.history`, not the event stream: the gateway builds every `chat` event
     * body as `content: [{type:"text"}]`, so image blocks are simply not on that wire. They exist
     * only in the durable transcript projection — which is why the official client also refreshes
     * history the moment a run reaches a terminal state. Same pattern here.
     *
     * Runs off the socket's reader thread and after the turn's latch has already been released, so a
     * slow or failing download costs the reply nothing. Only the terminal `final` path calls it.
     */
    private fun sweepInboundMedia(sessionKey: String, cb: (String) -> Unit) {
        media.execute {
            val ids = runCatching { latestReplyArtifactIds(sessionKey) }.getOrElse {
                Log.w(TAG, "media sweep failed: ${it.message}"); return@execute
            }
            Log.i(TAG, "media sweep: ${ids.size} image artifact(s) on $sessionKey")
            for (id in ids.take(MAX_INBOUND_IMAGES)) {
                val path = runCatching { downloadArtifact(sessionKey, id) }.getOrNull()
                if (path != null) runCatching { cb(path) }
                else Log.w(TAG, "artifact $id could not be downloaded")
            }
        }
    }

    /**
     * artifactIds of the images on the most recent assistant message in this session.
     *
     * A generated image arrives as a content block `{type:"image", artifactId, url, mimeType, …}`;
     * a document arrives wrapped as `{type:"attachment", attachment:{artifactId, kind, …}}`. Videos
     * are skipped — the chat list renders stills only.
     */
    private fun latestReplyArtifactIds(sessionKey: String): List<String> {
        val params = JSONObject().apply {
            put("sessionKey", sessionKey)
            put("agentId", agentId())
            put("limit", 4)
            put("maxChars", 2_000)   // we want the blocks, not the prose; keep the frame small
        }
        val res = ws.request("chat.history", params, timeoutMs = 15_000)
        val messages = (res as? WsClient.Result.Ok)?.payload?.optJSONArray("messages") ?: return emptyList()
        val last = (messages.length() - 1 downTo 0)
            .mapNotNull { messages.optJSONObject(it) }
            .firstOrNull { it.optString("role") == "assistant" } ?: return emptyList()

        val content = last.optJSONArray("content") ?: return emptyList()
        val ids = LinkedHashSet<String>()
        for (i in 0 until content.length()) {
            val part = content.optJSONObject(i) ?: continue
            val id = when (part.optString("type")) {
                "image" -> part.optString("artifactId")
                "attachment" -> part.optJSONObject("attachment")
                    ?.takeIf { it.optString("kind") == "image" }?.optString("artifactId")
                else -> null
            }
            if (!id.isNullOrBlank()) ids.add(id)
        }
        return ids.toList()
    }

    /**
     * `artifacts.download` answers either inline base64 (`data`) or a short-lived `mediaTicket` URL.
     * Prefer the inline bytes; the ticketed URL is self-authorising, so it is fetched without a
     * bearer header — this device may hold only a paired device token, not the shared gateway token.
     */
    private fun downloadArtifact(sessionKey: String, artifactId: String): String? {
        val params = JSONObject().apply {
            put("sessionKey", sessionKey)
            put("agentId", agentId())
            put("artifactId", artifactId)
        }
        val res = ws.request("artifacts.download", params, timeoutMs = 30_000)
        val payload = (res as? WsClient.Result.Ok)?.payload ?: run {
            Log.w(TAG, "artifacts.download $artifactId -> $res"); return null
        }
        val mime = payload.optJSONObject("artifact")?.optString("mimeType").orEmpty()
        val ext = when {
            mime.contains("png") -> "png"
            mime.contains("webp") -> "webp"
            mime.contains("gif") -> "gif"
            else -> "jpg"
        }
        // Inbound pictures outlive the cache: one stays in its thread until the thread is deleted.
        val dir = java.io.File(ctx.filesDir, "media").apply { mkdirs() }
        val out = java.io.File(dir, "inbound_${artifactId.takeLast(24).filter { it.isLetterOrDigit() || it == '_' }}.$ext")

        payload.optString("data").ifBlank { null }?.let { b64 ->
            val bytes = runCatching { android.util.Base64.decode(b64, android.util.Base64.DEFAULT) }.getOrNull()
                ?: return null
            out.writeBytes(bytes)
            Log.i(TAG, "inbound image ${out.length()}B inline -> ${out.name}")
            return out.absolutePath
        }
        val url = payload.optString("url").ifBlank { null } ?: run {
            Log.w(TAG, "artifact $artifactId has no bytes and no url"); return null
        }
        // Relative to the gateway origin, so a reverse-proxy path prefix survives.
        val abs = if (url.startsWith("http")) url else cfg.baseUrl.trimEnd('/') + "/" + url.trimStart('/')
        val req = okhttp3.Request.Builder().url(abs).build()
        Net.base.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) { Log.w(TAG, "artifact fetch HTTP ${resp.code}"); return null }
            val bytes = resp.body?.bytes() ?: return null
            out.writeBytes(bytes)
            Log.i(TAG, "inbound image ${out.length()}B via ticket -> ${out.name}")
            return out.absolutePath
        }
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
        cfg.agentId.takeIf { it.isNotBlank() }?.let { return it }   // explicit choice wins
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
        /** A reply with more pictures than this is pathological; don't stall the turn fetching them. */
        private const val MAX_INBOUND_IMAGES = 4
        private const val ARG_MAX = 32
        /** Argument names most likely to describe what a tool is doing, in preference order. */
        private val ARG_KEYS = listOf("query", "q", "command", "path", "file", "url", "pattern", "text", "name")
    }
}
