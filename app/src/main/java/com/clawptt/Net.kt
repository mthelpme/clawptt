package com.clawptt

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * The app's single OkHttp root. Every HTTP user (gateway stream, STT, TTS, the two catalogs, the
 * Vosk model download) derives its client via `Net.base.newBuilder()...build()` instead of
 * constructing its own `OkHttpClient` — an OkHttpClient owns a dispatcher (thread pool),
 * connection pool and cache, so ~7 independent instances meant ~7 idle thread pools and no
 * connection reuse between, say, the Whisper upload and the chat stream on the same host.
 *
 * `newBuilder()` SHARES the dispatcher, connection pool and cache with `base`, but timeouts
 * (connect/read/write/call) are copied and then owned by the derived client — so each site keeps
 * setting exactly the timeouts it needs (the streaming client's `callTimeout(0)` + 5-min read, the
 * catalogs' 15s/25s, etc.); only the construction root changed. Values not overridden by a site
 * inherit the ones set here (15s connect / 30s read); OkHttp's 10s defaults apply to the rest.
 */
object Net {
    val base: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
