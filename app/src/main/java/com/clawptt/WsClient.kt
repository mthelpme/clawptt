package com.clawptt

import android.os.Build
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.math.pow

/**
 * One authenticated connection to the OpenClaw gateway's WebSocket protocol (wire version 4).
 *
 * Two of these run side by side, exactly as the official client does:
 *  - `role = "operator"`, `mode = "ui"` — carries chat.
 *  - `role = "node"`, `mode = "node"` — exposes this device to the agent (no scopes; node roles are
 *    scope-less and the server short-circuits scope checks for them).
 *
 * Auth is the paired-device flow: an Ed25519 proof in the `connect` frame, exchanged for a per-role
 * device token that the operator approves once with `openclaw devices approve`. Nothing rides on the
 * HTTP upgrade request — no `Authorization`, no `Origin` header.
 *
 * Threading: OkHttp delivers listener callbacks on its own thread, which is what we want — [request]
 * blocks the *caller* on a latch while the listener thread feeds results in. Never call [request] or
 * [ensureConnected] from the main thread.
 *
 * Connect-on-demand by design: nothing here opens a socket on its own, so the airplane-mode power
 * saver keeps working. Callers ask for a connection when they need one.
 */
class WsClient(
    private val cfg: Config,
    private val role: String,
    private val clientMode: String,
    private val scopes: List<String>,
    private val caps: List<String> = emptyList(),
    private val commands: List<String> = emptyList(),
    private val permissions: Map<String, Boolean> = emptyMap(),
) {

    enum class State {
        IDLE,          // never connected, or deliberately closed
        CONNECTING,    // socket opening / handshake in flight
        READY,         // hello-ok received; requests may be sent
        PAIRING,       // gateway wants this device approved; retrying
        AUTH_FAILED,   // credentials/scopes wrong — retry paused until something changes
    }

    /** Latest state plus a human detail (a pairing request id, or an error message). */
    @Volatile var state: State = State.IDLE; private set
    @Volatile var detail: String? = null; private set

    /** Fired on every state change, on the OkHttp listener thread — bounce to main before touching UI. */
    var onStateChange: ((State, String?) -> Unit)? = null

    /** Fired for every `{type:"event"}` frame, on the listener thread. */
    var onEvent: ((name: String, payload: JSONObject) -> Unit)? = null

    /**
     * The agent id this gateway actually uses, parsed from `hello-ok`'s main session key.
     *
     * Assuming "main" is not safe: if the agent segment of a session key is the default id and that id
     * is *not* in the gateway's configured roster, a legacy-discovery path in the session store seeds
     * the lookup with `agent:main:main` — the operator's own main row. Reading the real id removes any
     * chance of binding to it. The official client resolves it the same way.
     */
    @Volatile var agentId: String? = null; private set

    /** Server-advertised limits from `hello-ok.policy`; read rather than hardcoded. */
    @Volatile var maxPayload: Long = 25L * 1024 * 1024; private set
    @Volatile var maxAttachmentBytes: Long = 20L * 1024 * 1024; private set
    @Volatile var maxImageBytes: Long = 6L * 1024 * 1024; private set

    private val http: OkHttpClient = Net.base.newBuilder()
        .pingInterval(30, TimeUnit.SECONDS)   // the gateway's own keepalive cadence
        .readTimeout(0, TimeUnit.SECONDS)     // a socket is idle for long stretches by design
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var attempt = 0
    @Volatile private var closedByUs = false
    @Volatile private var lastOpenAt = 0L

    private val pending = ConcurrentHashMap<String, Pending>()
    private val writeLock = Any()

    /** Set when `connect.challenge` arrives; the handshake waits on it. */
    @Volatile private var challenge: Pair<String, Long>? = null   // nonce, ts
    private var challengeLatch = CountDownLatch(1)
    private var readyLatch = CountDownLatch(1)

    private class Pending {
        val latch = CountDownLatch(1)
        @Volatile var ok = false
        @Volatile var payload: JSONObject? = null
        @Volatile var error: JSONObject? = null
    }

    /** A request outcome, kept distinct so callers know whether a retry is safe. */
    sealed class Result {
        data class Ok(val payload: JSONObject?) : Result()
        /** The gateway answered `ok:false`. [code] is `error.code`, [detailCode] is `error.details.code`. */
        data class Rejected(
            val code: String,
            val message: String,
            val detailCode: String?,
            val requestId: String? = null,
        ) : Result()
        /** Provably never left the device — safe to retry. */
        data class NotSent(val why: String) : Result()
        /** Sent, no answer in time. **Do not** blindly retry anything side-effecting. */
        data class Unknown(val why: String) : Result()
    }

    // ---------------------------------------------------------------------------------------------
    // Connection
    // ---------------------------------------------------------------------------------------------

    /**
     * Opens the socket and completes the handshake if needed. Blocking; returns true once [State.READY].
     * A pairing-pending or auth-failed gateway returns false rather than spinning.
     */
    fun ensureConnected(timeoutMs: Long = 20_000): Boolean {
        if (state == State.READY && socket != null) return true
        if (state == State.AUTH_FAILED) return false          // needs a credential change, not a retry
        if (!cfg.isConfigured) { setState(State.IDLE, "gateway not configured"); return false }

        val latch = synchronized(this) {
            if (state == State.READY && socket != null) return true
            if (state != State.CONNECTING) {
                // One handshake per REOPEN_GUARD_MS. A turn-start caller hitting a pairing-pending
                // gateway would otherwise re-handshake on every press.
                val since = System.currentTimeMillis() - lastOpenAt
                if (since < REOPEN_GUARD_MS) return false
                open()
            }
            readyLatch
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return state == State.READY
    }

    private fun open() {
        lastOpenAt = System.currentTimeMillis()
        closedByUs = false
        challenge = null
        challengeLatch = CountDownLatch(1)
        readyLatch = CountDownLatch(1)
        setState(State.CONNECTING, null)

        val url = wsUrl(cfg.baseUrl)
        if (url == null) { setState(State.IDLE, "bad gateway URL"); return }
        Log.i(TAG, "ws[$role] connecting $url")
        // No auth headers on the upgrade — everything is in the connect frame.
        socket = http.newWebSocket(Request.Builder().url(url).build(), listener)
    }

    /** Explicit teardown. `cancel()` rather than `close()`: close() only queues a frame. */
    fun disconnect() {
        closedByUs = true
        runCatching { socket?.cancel() }
        socket = null
        failAllPending("disconnected")
        setState(State.IDLE, null)
    }

    /**
     * `https://host[/path]` → `wss://host[/path]`, bare origin otherwise. The gateway listens at the
     * root, not `/ws`; a path only appears when the operator mounted it behind a reverse proxy.
     */
    private fun wsUrl(base: String): String? {
        val b = base.trim().trimEnd('/')
        if (b.isEmpty()) return null
        return when {
            b.startsWith("https://") -> "wss://" + b.removePrefix("https://")
            b.startsWith("http://") -> "ws://" + b.removePrefix("http://")
            b.startsWith("wss://") || b.startsWith("ws://") -> b
            else -> "wss://$b"
        }
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            // Deliberately send nothing: the server speaks first with connect.challenge, and the
            // nonce it carries has to go back inside the signed device proof.
            Thread({ handshake(webSocket) }, "clawptt-ws-hs-$role").apply { isDaemon = true }.start()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val frame = runCatching { JSONObject(text) }.getOrNull() ?: return
            when (frame.optString("type")) {
                "event" -> {
                    val name = frame.optString("event")
                    val payload = frame.optJSONObject("payload") ?: JSONObject()
                    if (name == "connect.challenge") {
                        val nonce = payload.optString("nonce")
                        // Must be a JSON number; a string-encoded ts is rejected upstream.
                        val ts = payload.optLong("ts", -1L)
                        if (nonce.isNotEmpty() && ts >= 0) {
                            challenge = nonce to ts
                            challengeLatch.countDown()
                        }
                        return
                    }
                    if (name == "tick") return          // liveness only; nothing to do
                    runCatching { onEvent?.invoke(name, payload) }
                        .onFailure { Log.w(TAG, "ws[$role] event $name handler failed: ${it.message}") }
                }
                "res" -> {
                    val id = frame.optString("id")
                    val p = pending.remove(id) ?: return
                    p.ok = frame.optBoolean("ok", false)
                    p.payload = frame.optJSONObject("payload")
                    p.error = frame.optJSONObject("error")
                    p.latch.countDown()
                }
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            // Ack the close so onClosed fires; the structured error `res` already arrived above,
            // which is the only reason a 1008 is diagnosable at all.
            runCatching { webSocket.close(code, reason) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = teardown("closed $code $reason")
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
            teardown("failed: ${t.message}")
    }

    private fun teardown(why: String) {
        if (socket == null && state == State.IDLE) return
        socket = null
        failAllPending(why)
        challengeLatch.countDown()
        readyLatch.countDown()
        if (closedByUs) { setState(State.IDLE, null); return }
        // Keep a pairing/auth verdict visible: those are not transport problems and retrying blindly
        // just hammers the gateway.
        if (state != State.PAIRING && state != State.AUTH_FAILED) setState(State.IDLE, why)
        Log.i(TAG, "ws[$role] $why")
    }

    /** Releases every blocked caller so a dropped socket can't wedge the worker thread. */
    private fun failAllPending(why: String) {
        if (pending.isNotEmpty()) Log.i(TAG, "ws[$role] releasing ${pending.size} pending req ($why)")
        for ((_, p) in pending) { p.ok = false; p.error = null; p.payload = null; p.latch.countDown() }
        pending.clear()
    }

    // ---------------------------------------------------------------------------------------------
    // Handshake
    // ---------------------------------------------------------------------------------------------

    private fun handshake(ws: WebSocket) {
        if (!challengeLatch.await(2_000, TimeUnit.MILLISECONDS)) {
            Log.w(TAG, "ws[$role] no connect.challenge in 2s")
            runCatching { ws.cancel() }
            return
        }
        val (nonce, ts) = challenge ?: return
        val id = DeviceIdentity.loadOrCreate(cfg)

        // A stored device token is sent as auth.token (not auth.deviceToken); the bearer token is the
        // bootstrap credential used until one has been issued.
        val storedToken = cfg.deviceToken(role)
        val authToken = storedToken ?: cfg.token.ifBlank { null }
        // Reuse the scopes the gateway actually approved, so a reconnect can't look like an upgrade.
        val useScopes = if (storedToken != null) cfg.deviceScopes(role).ifEmpty { scopes } else scopes
        val sendScopes = if (role == Config.ROLE_NODE) emptyList() else useScopes

        val signature = DeviceIdentity.sign(
            id = id, clientId = CLIENT_ID, clientMode = clientMode, role = role,
            scopes = sendScopes, signedAtMs = ts, token = authToken, nonce = nonce,
            platform = PLATFORM, deviceFamily = DEVICE_FAMILY,
        )

        val params = JSONObject().apply {
            put("minProtocol", MIN_PROTOCOL)
            put("maxProtocol", PROTOCOL)
            put("client", JSONObject().apply {
                put("id", CLIENT_ID)
                put("version", BuildConfig.VERSION_NAME)
                put("platform", PLATFORM)
                put("mode", clientMode)
                put("deviceFamily", DEVICE_FAMILY)
                put("modelIdentifier", "${Build.MANUFACTURER} ${Build.MODEL}")
            })
            if (caps.isNotEmpty()) put("caps", JSONArray(caps))
            if (commands.isNotEmpty()) put("commands", JSONArray(commands))
            if (permissions.isNotEmpty()) put("permissions", JSONObject(permissions as Map<*, *>))
            put("role", role)
            if (sendScopes.isNotEmpty()) put("scopes", JSONArray(sendScopes))
            if (authToken != null) put("auth", JSONObject().put("token", authToken))
            if (signature != null) put("device", JSONObject().apply {
                put("id", id.deviceId)
                put("publicKey", DeviceIdentity.publicKeyB64Url(id))
                put("signature", signature)
                put("signedAt", ts)                   // the challenge's ts, echoed verbatim
                put("nonce", nonce)
            })
            put("locale", java.util.Locale.getDefault().toLanguageTag())
            put("userAgent", "ClawPTT/${BuildConfig.VERSION_NAME} (Android ${Build.VERSION.RELEASE})")
        }

        when (val r = request("connect", params, timeoutMs = 12_000)) {
            is Result.Ok -> onHelloOk(r.payload)
            is Result.Rejected -> onHandshakeRejected(r)
            is Result.NotSent, is Result.Unknown -> {
                Log.w(TAG, "ws[$role] connect did not complete: $r")
                runCatching { ws.cancel() }
            }
        }
    }

    private fun onHelloOk(payload: JSONObject?) {
        val auth = payload?.optJSONObject("auth")
        val issued = auth?.optString("deviceToken")?.ifBlank { null }
        if (issued != null) {
            cfg.setDeviceToken(role, issued)
            val approved = auth.optJSONArray("scopes")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).ifBlank { null } }
            }.orEmpty()
            if (approved.isNotEmpty()) cfg.setDeviceScopes(role, approved)
        }
        // snapshot.sessionDefaults.mainSessionKey looks like "agent:<agentId>:<mainKey>".
        payload?.optJSONObject("snapshot")?.optJSONObject("sessionDefaults")
            ?.optString("mainSessionKey")?.ifBlank { null }?.let { mk ->
                val parts = mk.split(":")
                if (parts.size >= 3 && parts[0] == "agent" && parts[1].isNotBlank()) {
                    agentId = parts[1]
                    Log.i(TAG, "ws[$role] gateway agent id = ${parts[1]}")
                }
            }
        payload?.optJSONObject("policy")?.let { p ->
            p.optLong("maxPayload", 0).takeIf { it > 0 }?.let { maxPayload = it }
            p.optJSONObject("attachments")?.let { a ->
                a.optLong("maxBytes", 0).takeIf { it > 0 }?.let { maxAttachmentBytes = it }
                a.optLong("maxImageBytes", 0).takeIf { it > 0 }?.let { maxImageBytes = it }
            }
        }
        cfg.pairingRequestId = ""
        attempt = 0
        setState(State.READY, null)
        readyLatch.countDown()
        Log.i(TAG, "ws[$role] ready (token=${if (issued != null) "issued" else "reused"})")
    }

    private fun onHandshakeRejected(r: Result.Rejected) {
        val code = r.detailCode ?: r.code
        when {
            code == "PAIRING_REQUIRED" -> {
                // The request id gets pasted into a shell command, so only accept the shape the
                // gateway itself validates before showing it.
                val reqId = r.requestId?.takeIf { REQ_ID.matches(it) }
                cfg.pairingRequestId = reqId.orEmpty()
                setState(State.PAIRING, reqId)
                Log.i(TAG, "ws[$role] pairing required (request=$reqId)")
            }
            code in HARD_AUTH_FAILURES -> {
                // A stale or revoked per-device token must be cleared or every retry repeats it.
                if (code == "AUTH_DEVICE_TOKEN_MISMATCH") cfg.setDeviceToken(role, null)
                setState(State.AUTH_FAILED, "${code}: ${r.message}")
                Log.w(TAG, "ws[$role] auth failed $code — retry paused")
            }
            else -> {
                setState(State.IDLE, "${r.code}: ${r.message}")
                Log.w(TAG, "ws[$role] connect rejected ${r.code}: ${r.message}")
            }
        }
        readyLatch.countDown()
        runCatching { socket?.cancel() }
    }

    /** Backoff for a caller-driven retry: 595, 1011, 1719, 2922, 4967, 8000… ms. */
    fun nextRetryDelayMs(): Long {
        val d = min(8_000.0, 350.0 * 1.7.pow(attempt.toDouble())).toLong()
        attempt++
        return d
    }

    // ---------------------------------------------------------------------------------------------
    // Requests
    // ---------------------------------------------------------------------------------------------

    /** Sends a `req` frame and blocks for its `res`. Off the main thread only. */
    fun request(method: String, params: JSONObject?, timeoutMs: Long = 15_000): Result {
        val ws = socket ?: return Result.NotSent("no socket")
        val id = UUID.randomUUID().toString()          // ids are strings; a number fails validation
        val frame = JSONObject().apply {
            put("type", "req"); put("id", id); put("method", method)
            if (params != null) put("params", params)
        }
        val p = Pending()
        pending[id] = p
        val sent = synchronized(writeLock) { runCatching { ws.send(frame.toString()) }.getOrDefault(false) }
        if (!sent) { pending.remove(id); return Result.NotSent("send failed") }

        if (!p.latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            pending.remove(id)
            return Result.Unknown("timeout after ${timeoutMs}ms")
        }
        if (p.ok) return Result.Ok(p.payload)
        val err = p.error
        val details = err?.optJSONObject("details")
        return Result.Rejected(
            code = err?.optString("code").orEmpty().ifBlank { "UNKNOWN" },
            message = err?.optString("message").orEmpty(),
            detailCode = details?.optString("code")?.ifBlank { null },
            requestId = details?.optString("requestId")?.ifBlank { null },
        )
    }

    /** Fire-and-forget `req` — used for `node.invoke.result`-style acks where the answer is noise. */
    fun send(method: String, params: JSONObject?): Boolean {
        val ws = socket ?: return false
        val frame = JSONObject().apply {
            put("type", "req"); put("id", UUID.randomUUID().toString()); put("method", method)
            if (params != null) put("params", params)
        }
        return synchronized(writeLock) { runCatching { ws.send(frame.toString()) }.getOrDefault(false) }
    }

    private fun setState(s: State, d: String?) {
        if (state == s && detail == d) return
        state = s; detail = d
        runCatching { onStateChange?.invoke(s, d) }
    }

    companion object {
        private const val TAG = "ClawPTT"
        private const val PROTOCOL = 4
        private const val MIN_PROTOCOL = 3
        /** From the gateway's closed client-id registry: the product-neutral "acting as a node" value.
         *  Not `openclaw-android` — that is the official app's identity and collides in device lists. */
        private const val CLIENT_ID = "node-host"
        /** The node command allowlist is keyed on platform/deviceFamily, not on the client id. */
        private const val PLATFORM = "android"
        private const val DEVICE_FAMILY = "Android"

        /** Minimum spacing between handshake attempts, so a failing gateway isn't hammered. */
        private const val REOPEN_GUARD_MS = 3_000L

        private val REQ_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")

        /** Codes where retrying changes nothing until the operator alters credentials or approvals. */
        private val HARD_AUTH_FAILURES = setOf(
            "AUTH_TOKEN_MISSING", "AUTH_TOKEN_NOT_CONFIGURED", "AUTH_DEVICE_TOKEN_MISMATCH",
            "AUTH_BOOTSTRAP_TOKEN_INVALID", "AUTH_PASSWORD_MISSING", "AUTH_PASSWORD_MISMATCH",
            "AUTH_PASSWORD_NOT_CONFIGURED", "AUTH_SCOPE_MISMATCH", "AUTH_VERIFIED_USER_REQUIRED",
            "DEVICE_IDENTITY_REQUIRED", "CONTROL_UI_DEVICE_IDENTITY_REQUIRED",
            "AUTH_RATE_LIMITED", "PROTOCOL_MISMATCH",
        )
    }
}
