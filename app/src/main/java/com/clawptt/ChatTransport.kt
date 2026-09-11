package com.clawptt

/**
 * How a turn reaches the agent. Two implementations, chosen per turn by [Config.transport]:
 *  - [GatewayClient] — `POST /v1/chat/completions` with SSE (the shared bearer token).
 *  - [WsTransport] — `chat.send` over the paired Gateway WebSocket.
 *
 * The signature is deliberately the one `PttService.handleTranscript` already called, so swapping
 * transports changes nothing about how a turn is assembled, displayed, spoken or persisted.
 *
 * The contract both sides must honour:
 *  - **Blocking.** Returns only when the reply is complete; the caller persists and speaks after.
 *  - **Raw text back.** Markdown and any `[[tts:…]]` directives stay intact — `ReplyText.split` and
 *    `stripMarkdown` run in the caller, on the returned string.
 *  - **Deltas off the main thread**, appended by the caller, so every UI touch is already posted.
 *  - **[cancel] stops delta delivery promptly** and either returns cleanly or throws something the
 *    caller classifies as cancellation.
 */
interface ChatTransport {
    /**
     * Sends [userText] (with an optional base64 JPEG for a vision turn) and streams the reply.
     * [onStatus] receives a short label for live agent activity — a tool name/title — for the
     * "🔧 …" line. [onDelta] receives incremental text. [onImage] receives the local path of an image
     * the agent sent back (a generated picture, say); only the socket transport can produce these,
     * since the HTTP surface has no way to return media. [onSegmentEnd] fires when the agent has
     * finished a complete utterance and gone quiet — its opening line before a tool call — so
     * anything buffered for speech should be spoken now rather than held for more text.
     */
    fun chatStream(
        userText: String,
        imageB64: String? = null,
        onStatus: (String) -> Unit = {},
        onImage: (String) -> Unit = {},
        onSegmentEnd: () -> Unit = {},
        onDelta: (String) -> Unit,
    ): String

    /** Aborts the in-flight turn. */
    fun cancel()
}
