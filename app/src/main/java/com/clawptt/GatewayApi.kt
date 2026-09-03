package com.clawptt

import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Small, non-streaming calls to the OpenClaw gateway that the Settings / Conversation screens use:
 * liveness, listing and reading gateway-backed threads, and the `/status` slash-command probe.
 *
 * Every function runs its network on a background thread and delivers the callback on the MAIN
 * thread, so callers can touch views directly. Failure is reported as `false`/`null` (never thrown)
 * with a `Log.w` carrying the status and a snippet of the body — the UI just says "not available".
 *
 * `/tools/invoke` (docs.openclaw.ai/gateway/tools-invoke-http-api): `POST` with
 * `{"tool": "<name>", "action": "json", "args": {...}}`, bearer auth; 200 → `{ ok: true, result }`,
 * 404 when the tool isn't allowlisted, 401/403/429 for auth/policy/rate-limit. The `result` payload
 * of `sessions_list` / `sessions_history` is NOT documented on that page (only the request envelope
 * and the example are), so [parseSessions] / [parseHistory] read several plausible field names.
 */
object GatewayApi {

    private const val TAG = "ClawPTT"
    private val main = Handler(Looper.getMainLooper())
    private val JSON = "application/json".toMediaType()

    // Short timeouts: these are UI-driven probes, not agent turns.
    private val http: OkHttpClient by lazy {
        Net.base.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    data class Session(val key: String, val title: String, val updatedMs: Long, val count: Int)
    data class HistMsg(val role: String, val text: String, val ts: Long)

    /**
     * `GET /health` — docs (gateway/health): the liveness probe, "instant response, no session
     * created, no LLM call, returns {"ok":true,"status":"live"}", 200 when the HTTP server is up and
     * unauthenticated. Deliberately NOT `/readyz`, which 503s when an unrelated channel account
     * (Telegram, ...) fails its deep readiness check — irrelevant to whether we can chat.
     */
    fun health(baseUrl: String, cb: (Boolean) -> Unit) {
        bg {
            val ok = runCatching {
                http.newBuilder().callTimeout(3, TimeUnit.SECONDS).build()
                    .newCall(Request.Builder().url("${baseUrl.trimEnd('/')}/health").get().build())
                    .execute().use { it.code == 200 }
            }.getOrElse { Log.w(TAG, "/health failed: ${it.message}"); false }
            main.post { cb(ok) }
        }
    }

    /**
     * `sessions_list` via `/tools/invoke`. Returns only app-owned threads (keys starting with
     * [Config.GATEWAY_KEY_PREFIX]) — legacy `user`-routed threads have gateway-derived keys we can't
     * recognise. null (not empty) when the tool isn't reachable, so the UI can distinguish "no
     * threads yet" from "not available on this gateway".
     */
    fun sessionsList(cfg: Config, cb: (List<Session>?) -> Unit) {
        bg {
            val out = invoke(cfg, "sessions_list", JSONObject())?.let { r -> runCatching { parseSessions(r) }
                .getOrElse { Log.w(TAG, "sessions_list parse failed: ${it.message}"); null } }
            main.post { cb(out) }
        }
    }

    /** `sessions_history` for [key], tool messages excluded, newest 200. null on failure. */
    fun sessionsHistory(cfg: Config, key: String, cb: (List<HistMsg>?) -> Unit) {
        bg {
            val args = JSONObject().put("sessionKey", key).put("includeTools", false).put("limit", 200)
            val out = invoke(cfg, "sessions_history", args)?.let { r -> runCatching { parseHistory(r) }
                .getOrElse { Log.w(TAG, "sessions_history parse failed: ${it.message}"); null } }
            main.post { cb(out) }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // /tools/invoke plumbing
    // ---------------------------------------------------------------------------------------------

    /** POSTs the documented envelope; returns the `result` value (any JSON type) or null on failure. */
    private fun invoke(cfg: Config, tool: String, args: JSONObject): Any? {
        val body = JSONObject().put("tool", tool).put("action", "json").put("args", args)
        val req = Request.Builder()
            .url("${cfg.baseUrl}/tools/invoke")
            .addHeader("Authorization", "Bearer ${cfg.token}")
            .addHeader("Content-Type", "application/json")
            .post(body.toString().toRequestBody(JSON))
            .build()
        return runCatching {
            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                // 401/403/404/429 and any other non-2xx all mean "can't use this here" for the UI.
                if (!resp.isSuccessful) { Log.w(TAG, "$tool HTTP ${resp.code}: ${text.take(600)}"); return@use null }
                val obj = JSONObject(text)
                if (!obj.optBoolean("ok", true)) { Log.w(TAG, "$tool ok=false: ${text.take(600)}"); return@use null }
                unwrapToolResult(obj.opt("result") ?: obj)   // tolerate a gateway that returns the payload unwrapped
            }
        }.getOrElse { Log.w(TAG, "$tool failed: ${it.message}"); null }
    }

    // ---------------------------------------------------------------------------------------------
    // Defensive parsers (result shapes undocumented — see class KDoc)
    // ---------------------------------------------------------------------------------------------

    /** Finds the sessions array (`result.sessions` | `result.items` | `result` itself). */
    private fun parseSessions(result: Any): List<Session> {
        val arr = when (result) {
            is JSONArray -> result
            is JSONObject -> result.optJSONArray("sessions") ?: result.optJSONArray("items")
                ?: throw IllegalStateException("no sessions array in ${result.toString().take(600)}")
            else -> throw IllegalStateException("unexpected result type ${result::class.java.simpleName}")
        }
        // Ground truth on the stored key format is undocumented (a header-routed key may be stored
        // canonicalised, e.g. "agent:main:clawptt:…", and a `user`-routed legacy key may embed the
        // user value) — so log a sample once per call, match by CONTAINS, and hand back the routable
        // substring (from our prefix onward) as the session key so resume sends what the gateway routes by.
        if (arr.length() > 0) {
            val sample = (0 until minOf(arr.length(), 8)).mapNotNull { arr.optJSONObject(it)?.let { o -> firstString(o, "key", "sessionKey") } }
            Log.i(TAG, "sessions_list: ${arr.length()} sessions; keys=$sample; first=${arr.optJSONObject(0)?.toString()?.take(600)}")
        }
        val out = ArrayList<Session>()
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            val stored = firstString(s, "key", "sessionKey") ?: continue
            val at = ROUTABLE_PREFIXES.mapNotNull { p -> stored.indexOf(p).takeIf { it >= 0 } }.minOrNull() ?: continue
            val key = stored.substring(at)
            if (!seen.add(key)) continue
            val title = firstString(s, "title", "label", "displayName", "preview", "lastMessagePreview", "firstMessage")
                ?.takeIf { it.isNotBlank() } ?: key
            val updated = listOf("updatedAt", "lastUpdate", "lastInteractionAt").firstNotNullOfOrNull { k -> toMillis(s.opt(k)) } ?: 0L
            val count = listOf("messageCount", "count").firstNotNullOfOrNull { k -> s.opt(k)?.let { (it as? Number)?.toInt() ?: it.toString().toIntOrNull() } } ?: 0
            out.add(Session(key, title, updated, count))
        }
        return out
    }

    /** Finds the messages array (`result.messages` | `result.history` | `result` itself); keeps user/assistant text. */
    private fun parseHistory(result: Any): List<HistMsg> {
        val arr = when (result) {
            is JSONArray -> result
            is JSONObject -> result.optJSONArray("messages") ?: result.optJSONArray("history")
                ?: throw IllegalStateException("no messages array in ${result.toString().take(600)}")
            else -> throw IllegalStateException("unexpected result type ${result::class.java.simpleName}")
        }
        val out = ArrayList<HistMsg>()
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val role = m.optString("role")
            if (role != "user" && role != "assistant") continue
            val text = contentText(m.opt("content")).ifBlank { m.optString("text") }
            if (text.isBlank()) continue
            val ts = listOf("timestamp", "ts", "createdAt").firstNotNullOfOrNull { k -> toMillis(m.opt(k)) } ?: 0L
            out.add(HistMsg(role, text, ts))
        }
        return out
    }

    /**
     * Message content as text: a plain string, or a parts array whose `text` fields are joined
     * (OpenAI-style `{type:"text", text}` and OpenResponses-style `{type:"output_text", text}` both
     * carry `text`). Anything else → "".
     */
    /**
     * The gateway returns tool output as MCP-style content blocks — `{"content":[{"type":"text",
     * "text":"<the JSON, as a string>"}]}` — rather than the bare JSON (seen live: sessions_list came
     * back as `{"content":[{"type":"text","text":"{\n  \"count\": 63,\n  \"sessions\": [...]}"}]}`).
     * Concatenate the text blocks and parse them as JSON when they look like it; anything else passes
     * through unchanged so the defensive parsers still get a shot.
     */
    private fun unwrapToolResult(result: Any): Any {
        val blocks = (result as? JSONObject)?.optJSONArray("content") ?: return result
        val sb = StringBuilder()
        for (i in 0 until blocks.length()) blocks.optJSONObject(i)?.takeIf { it.optString("type", "text") == "text" }
            ?.let { sb.append(it.optString("text")) }
        val text = sb.toString().trim()
        return when {
            text.startsWith("{") -> runCatching { JSONObject(text) }.getOrDefault(result)
            text.startsWith("[") -> runCatching { JSONArray(text) }.getOrDefault(result)
            else -> result
        }
    }

    /** Prefixes ClawPTT has ever routed by: app-owned header keys, and the legacy `user`-field keys. */
    private val ROUTABLE_PREFIXES = listOf(Config.GATEWAY_KEY_PREFIX, "rabbit-r1:")

    private fun contentText(content: Any?): String = when (content) {
        is String -> content
        is JSONArray -> buildString {
            for (i in 0 until content.length()) {
                val p = content.optJSONObject(i) ?: continue
                val t = p.optString("text")
                if (t.isNotEmpty()) { if (isNotEmpty()) append('\n'); append(t) }
            }
        }
        is JSONObject -> content.optString("text")
        else -> ""
    }

    private fun firstString(o: JSONObject, vararg keys: String): String? =
        keys.firstNotNullOfOrNull { k -> if (o.has(k) && !o.isNull(k)) o.optString(k).takeIf { it.isNotEmpty() } else null }

    /**
     * Epoch millis from a number (ms, or seconds if it's too small to be ms), a numeric string, or
     * an ISO-8601 timestamp (`java.time` is available from API 26; minSdk is 28). null if unparseable.
     */
    private fun toMillis(v: Any?): Long? {
        val n: Long? = when (v) {
            null -> null
            is Number -> v.toLong()
            is String -> v.toLongOrNull() ?: runCatching { java.time.Instant.parse(v).toEpochMilli() }.getOrNull()
                ?: runCatching { java.time.OffsetDateTime.parse(v).toInstant().toEpochMilli() }.getOrNull()
            else -> null
        }
        if (n == null || n <= 0) return null
        return if (n < 100_000_000_000L) n * 1000 else n   // < ~1973 in ms → it's seconds
    }

    private fun bg(block: () -> Unit) {
        Thread({ runCatching(block).onFailure { Log.w(TAG, "GatewayApi task failed", it) } }, "clawptt-api")
            .apply { isDaemon = true; start() }
    }
}
