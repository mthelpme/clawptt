package com.clawptt

/**
 * Splits a raw agent reply into what the panel SHOWS and what the TTS SPEAKS, per OpenClaw's
 * model-driven directives (docs.openclaw.ai/tools/tts, docs.openclaw.ai/reference/rich-output-protocol).
 * The gateway's own TTS would consume these; we run our own, so without this pass they'd be
 * printed and read aloud verbatim ("double bracket t t s colon provider equals…").
 *
 *  - `[[tts:provider=… speakerVoice=… speed=…]]` voice directives: metadata. Dropped from both.
 *  - `[[audio_as_voice]]`: a delivery hint (send as a voice note). Dropped from both.
 *  - `[[tts:text]]…[[/tts:text]]`: audio-only content. If present, the SPOKEN text is the block
 *    contents (several blocks join with a space) and the shown text is the reply with the whole
 *    block(s) — markers and contents — removed. Absent → spoken = the cleaned reply.
 *  - `MEDIA: <url-or-path>` lines: a media reference, not prose. Shown as just the bare URL/path
 *    (so the chat page's Linkify makes http(s) ones tappable); never spoken.
 *
 * Both outputs are still MARKDOWN — the caller runs [stripMarkdown] afterwards (the split has to
 * happen first, because stripMarkdown would mangle `[[…]]` as link syntax). A plain reply with no
 * directives passes through unchanged apart from trim + 3+ newline collapse, which stripMarkdown
 * does anyway.
 */
object ReplyText {
    data class Parts(val display: String, val spoken: String)

    // `[[tts:text]]…[[/tts:text]]` — non-greedy across newlines. Case-insensitive to be lenient with the model.
    private val TEXT_BLOCK = Regex("\\[\\[tts:text]]([\\s\\S]*?)\\[\\[/tts:text]]", RegexOption.IGNORE_CASE)
    // Any other `[[tts:…]]` (voice/provider/speed directives). The lookahead excludes the `[[tts:text]]` opener
    // so an unterminated text block isn't half-eaten; a stray `[[/tts:text]]` starts with `[[/`, so it never
    // matches here and is swept by STRAY_CLOSE instead.
    private val META_TAG = Regex("\\[\\[tts:(?!text]])[^\\]]*]]", RegexOption.IGNORE_CASE)
    private val STRAY_CLOSE = Regex("\\[\\[/tts:text]]", RegexOption.IGNORE_CASE)
    private val AUDIO_AS_VOICE = Regex("\\[\\[audio_as_voice]]", RegexOption.IGNORE_CASE)
    // A whole line that is `MEDIA: <one token>`. Horizontal whitespace only ([ \t], not \s) so the match can't
    // swallow neighbouring blank lines or run onto the next line. Group 1 = the URL/path.
    private val MEDIA_LINE = Regex("(?im)^[ \\t]*MEDIA:[ \\t]*(\\S+)[ \\t]*$")
    // Same line INCLUDING its line break, for dropping it from the spoken text without leaving an empty line.
    private val MEDIA_LINE_NL = Regex("(?im)^[ \\t]*MEDIA:[ \\t]*\\S+[ \\t]*(?:\\r?\\n|$)")

    fun split(raw: String): Parts {
        // 1. Audio-only blocks: harvest their contents for speech, cut them out of the display.
        val blocks = TEXT_BLOCK.findAll(raw).map { it.groupValues[1].trim() }.filter { it.isNotEmpty() }.toList()
        val withoutBlocks = TEXT_BLOCK.replace(raw, "")
        // 2. Metadata tags go from everything.
        val cleaned = tidy(dropMeta(withoutBlocks))
        // 3. Display: MEDIA lines collapse to their bare reference. Spoken: MEDIA lines vanish.
        val display = tidy(MEDIA_LINE.replace(cleaned, "$1"))
        val spoken = if (blocks.isNotEmpty()) tidy(dropMeta(blocks.joinToString(" ")))
                     else tidy(MEDIA_LINE_NL.replace(cleaned, ""))
        // An audio-only reply ([[tts:text]] with no prose) would otherwise persist as an empty bubble;
        // show the spoken text rather than nothing.
        return Parts(display.ifBlank { spoken }, spoken)
    }

    /** True if [raw] holds anything [split] would alter — used by the streaming path to decide whether chunked TTS is safe. */
    fun hasDirectives(raw: CharSequence): Boolean = raw.contains("[[") || MEDIA_LINE.containsMatchIn(raw)

    private fun dropMeta(s: String): String =
        AUDIO_AS_VOICE.replace(STRAY_CLOSE.replace(META_TAG.replace(s, ""), ""), "")

    private fun tidy(s: String): String = s.replace(Regex("\\n{3,}"), "\n\n").trim()
}
