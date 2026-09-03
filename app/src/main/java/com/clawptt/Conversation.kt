package com.clawptt

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Named, resumable conversation threads. Each thread is keyed by its OpenClaw session key
 * (Config.sessionKey) so switching the active key resumes that server-side conversation. Messages
 * for a key live under `msgs_<key>`; a lightweight `index` tracks {key, title, updatedAt, count}
 * for the switcher UI. Auto-titled from the first user message. This is the per-thread store: "New
 * chat" mints a new key (Config.newConversation) and leaves old threads intact and resumable —
 * they're only removed by an explicit delete.
 */
object Conversation {

    private const val PREFS = "clawptt_conversation"
    private const val INDEX = "index"
    private const val CAP = 200
    private const val TITLE_MAX = 42

    const val USER = "user"
    const val ASSISTANT = "assistant"

    data class Msg(val role: String, val text: String, val time: Long, val image: String? = null)
    data class Conv(val key: String, val title: String, val updatedAt: Long, val count: Int)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun msgKey(key: String) = "msgs_$key"

    /** `image` = a local file path (a captured vision photo, or a downloaded assistant image); optional. */
    fun add(ctx: Context, key: String, role: String, text: String, image: String? = null) {
        if ((text.isBlank() && image == null) || key.isBlank()) return
        val arr = JSONArray(prefs(ctx).getString(msgKey(key), "[]"))
        val rec = JSONObject().put("r", role).put("t", text).put("ts", System.currentTimeMillis())
        if (image != null) rec.put("img", image)
        arr.put(rec)
        val trimmed = if (arr.length() <= CAP) arr else JSONArray().apply {
            for (i in (arr.length() - CAP) until arr.length()) put(arr.getJSONObject(i))
        }
        prefs(ctx).edit().putString(msgKey(key), trimmed.toString()).apply()
        touchIndex(ctx, key, role, text, trimmed.length())
    }

    fun all(ctx: Context, key: String): List<Msg> {
        val arr = JSONArray(prefs(ctx).getString(msgKey(key), "[]"))
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Msg(o.optString("r", USER), o.optString("t"), o.optLong("ts"), o.optString("img").ifBlank { null })
        }
    }

    /** All threads, most-recently-updated first. */
    fun list(ctx: Context): List<Conv> {
        val idx = JSONArray(prefs(ctx).getString(INDEX, "[]"))
        return (0 until idx.length()).map {
            val o = idx.getJSONObject(it)
            Conv(o.getString("k"), o.optString("title").ifBlank { "Untitled" }, o.optLong("ts"), o.optInt("n"))
        }.sortedByDescending { it.updatedAt }
    }

    fun rename(ctx: Context, key: String, title: String) {
        val idx = JSONArray(prefs(ctx).getString(INDEX, "[]"))
        for (i in 0 until idx.length()) {
            if (idx.getJSONObject(i).getString("k") == key) {
                idx.getJSONObject(i).put("title", title.take(TITLE_MAX)); break
            }
        }
        prefs(ctx).edit().putString(INDEX, idx.toString()).apply()
    }

    /** Delete a single thread (messages + index entry), plus any image files its messages reference (cacheDir photos). */
    fun clear(ctx: Context, key: String) {
        all(ctx, key).forEach { m -> m.image?.let { runCatching { File(it).delete() } } }
        val idx = JSONArray(prefs(ctx).getString(INDEX, "[]"))
        val kept = JSONArray()
        for (i in 0 until idx.length()) if (idx.getJSONObject(i).getString("k") != key) kept.put(idx.getJSONObject(i))
        prefs(ctx).edit().remove(msgKey(key)).putString(INDEX, kept.toString()).apply()
    }

    /**
     * Delete vision JPEGs in cacheDir (`vision_<n>.jpg`) that no thread references any more. [clear] only
     * removes a thread's own photos; a cancelled turn or a failed send leaves its capture behind forever.
     * `keep` = paths the caller still needs that aren't in any thread — the per-thread active photos from
     * Config, which this file can't read (no Config instance here). Files younger than 10 minutes are
     * left alone so an in-flight capture (written before its message is stored) is never swept. Disk IO:
     * call off the main thread. Returns the number of files deleted.
     */
    fun pruneOrphanImages(ctx: Context, keep: Set<String>): Int {
        val referenced = HashSet<String>()
        keep.forEach { referenced.add(File(it).absolutePath) }
        list(ctx).forEach { c -> all(ctx, c.key).forEach { m -> m.image?.let { referenced.add(File(it).absolutePath) } } }
        val cutoff = System.currentTimeMillis() - 10 * 60 * 1000L
        val files = ctx.cacheDir.listFiles { f -> f.isFile && f.name.startsWith("vision_") && f.name.endsWith(".jpg") } ?: return 0
        var n = 0
        for (f in files) {
            if (f.absolutePath in referenced || f.lastModified() >= cutoff) continue
            if (runCatching { f.delete() }.getOrDefault(false)) n++
        }
        return n
    }

    /**
     * Replace thread `key` with a gateway transcript (sessions_history) so a resumed gateway session shows
     * its history locally. `msgs` = (role, text, ts); roles map onto [USER]/[ASSISTANT], anything else
     * (system/tool) is dropped. Same record shape [add] writes; the index entry is created or updated in
     * place (never duplicated) with `title` (or the first user line when blank), so it appears in [list].
     */
    fun importThread(ctx: Context, key: String, title: String, msgs: List<Triple<String, String, Long>>) {
        if (key.isBlank()) return
        val arr = JSONArray()
        for ((role, text, ts) in msgs) {
            val r = when (role.lowercase()) { USER -> USER; ASSISTANT -> ASSISTANT; else -> continue }
            if (text.isBlank()) continue
            arr.put(JSONObject().put("r", r).put("t", text).put("ts", if (ts > 0) ts else System.currentTimeMillis()))
        }
        val trimmed = if (arr.length() <= CAP) arr else JSONArray().apply {
            for (i in (arr.length() - CAP) until arr.length()) put(arr.getJSONObject(i))
        }
        val idx = JSONArray(prefs(ctx).getString(INDEX, "[]"))
        var found: JSONObject? = null
        for (i in 0 until idx.length()) if (idx.getJSONObject(i).getString("k") == key) { found = idx.getJSONObject(i); break }
        val entry = found ?: JSONObject().put("k", key).put("title", "").also { idx.put(it) }
        val firstUser = (0 until trimmed.length()).map { trimmed.getJSONObject(it) }.firstOrNull { it.optString("r") == USER }
            ?.optString("t").orEmpty().trim().replace('\n', ' ')
        val t = title.trim().ifBlank { entry.optString("title") }.ifBlank { firstUser }
        entry.put("title", t.take(TITLE_MAX)).put("n", trimmed.length())
            .put("ts", if (trimmed.length() > 0) trimmed.getJSONObject(trimmed.length() - 1).optLong("ts") else System.currentTimeMillis())
        prefs(ctx).edit().putString(msgKey(key), trimmed.toString()).putString(INDEX, idx.toString()).apply()
    }

    private fun touchIndex(ctx: Context, key: String, role: String, text: String, count: Int) {
        val idx = JSONArray(prefs(ctx).getString(INDEX, "[]"))
        var found: JSONObject? = null
        for (i in 0 until idx.length()) if (idx.getJSONObject(i).getString("k") == key) { found = idx.getJSONObject(i); break }
        val entry = found ?: JSONObject().put("k", key).put("title", "").also { idx.put(it) }
        entry.put("ts", System.currentTimeMillis()).put("n", count)
        if (entry.optString("title").isBlank() && role == USER) {
            entry.put("title", text.trim().replace('\n', ' ').take(TITLE_MAX))
        }
        prefs(ctx).edit().putString(INDEX, idx.toString()).apply()
    }
}
