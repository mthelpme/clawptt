package com.clawptt

/**
 * In-band OpenClaw directives prepended to the user's spoken text.
 *
 * docs.openclaw.ai/tools/slash-commands describes inline directives that any channel can carry in
 * the message body: `/think:<level>` (off|minimal|low|medium|high|xhigh|adaptive|max|ultra) selects
 * the reasoning effort for that turn and `/fast on|off|auto` toggles the provider's fast mode. The
 * docs list them for chat channels; whether the OpenAI-compatible HTTP ingress strips and honours
 * them is NOT confirmed there, so they are gated behind [Config.slashCommands] (off by default) —
 * if the gateway doesn't parse them the LLM just sees "/think:low /fast on what's the weather" as
 * plain text. Settings' "Send /status" probe ([statusProbe] via GatewayApi.probeStatus) lets the
 * user verify: a status card back means commands are honoured; the model chatting about "/status"
 * means they aren't.
 */
object Directives {

    /** Returns [text] with the configured directives in front, or unchanged when the feature is off. */
    fun prefix(text: String, cfg: Config): String {
        if (!cfg.slashCommands) return text
        val sb = StringBuilder()
        val think = cfg.thinkLevel.trim()
        val fast = cfg.fastMode.trim()
        if (think.isNotEmpty()) sb.append("/think:").append(think).append(' ')   // order: think, then fast
        if (fast.isNotEmpty()) sb.append("/fast ").append(fast).append(' ')
        return if (sb.isEmpty()) text else sb.append(text).toString()
    }

    /**
     * `/status` — docs (gateway/health): "Send `/status` as a standalone chat command in any channel
     * to get a status reply without invoking the agent." Sent alone (no user text) as a probe.
     */
    fun statusProbe(): String = "/status"
}
