package com.clawptt

import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Small, non-streaming calls to the OpenClaw gateway that the UI uses — today just the liveness probe.
 * Network runs on a background thread; the callback lands on the MAIN thread so callers can touch views.
 * Failure is reported as `false` (never thrown) with a `Log.w`.
 */
object GatewayApi {

    private const val TAG = "ClawPTT"
    private val main = Handler(Looper.getMainLooper())

    // Short timeouts: this is a UI-driven probe, not an agent turn.
    private val http: OkHttpClient by lazy {
        Net.base.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .callTimeout(3, TimeUnit.SECONDS)
            .build()
    }

    /**
     * `GET /health` — docs (gateway/health): the liveness probe, "instant response, no session
     * created, no LLM call, returns {"ok":true,"status":"live"}", 200 when the HTTP server is up and
     * unauthenticated. Deliberately NOT `/readyz`, which 503s when an unrelated channel account
     * (Telegram, ...) fails its deep readiness check — irrelevant to whether we can chat. (The docs
     * also warn never to "ping" `/v1/chat/completions`: each such call creates a 4-22 KB session.)
     */
    fun health(baseUrl: String, cb: (Boolean) -> Unit) {
        Thread({
            val ok = runCatching {
                http.newCall(Request.Builder().url("${baseUrl.trimEnd('/')}/health").get().build())
                    .execute().use { it.code == 200 }
            }.getOrElse { Log.w(TAG, "/health failed: ${it.message}"); false }
            main.post { cb(ok) }
        }, "clawptt-health").apply { isDaemon = true }.start()
    }
}
