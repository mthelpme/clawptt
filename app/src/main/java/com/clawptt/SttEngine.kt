package com.clawptt

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Records mic audio while the PTT button is held, transcribes on release.
 *  - VOSK: fully on-device (default). Feeds PCM to a Vosk recognizer live.
 *  - GATEWAY / OPENAI_WHISPER: buffers PCM, POSTs a WAV to a Whisper endpoint on release.
 */
class SttEngine(private val ctx: Context, private val cfg: Config) {

    companion object {
        const val SAMPLE_RATE = 16000
        /** Mono speech at 16 kHz: 32 kbps AAC is transparent for transcription and ~8x smaller than WAV. */
        private const val AAC_BITRATE = 32000
        fun modelDir(ctx: Context) = File(ctx.filesDir, "vosk-model")
        fun isVoskModelReady(ctx: Context) = isVoskModelReady(modelDir(ctx))
        /** Same readiness check against an arbitrary dir — used to verify a fresh download's staging dir. */
        fun isVoskModelReady(dir: File) = File(dir, "conf/model.conf").exists()
    }

    @Volatile private var recording = false
    private var recordThread: Thread? = null
    private var voskThread: Thread? = null
    private val voskQueue = java.util.concurrent.LinkedBlockingQueue<ByteArray>()   // capture → Vosk hand-off
    private val pcm = ByteArrayOutputStream()

    private val modelLock = Any()
    @Volatile private var voskModel: Model? = null   // cached across turns (heavy to load); prewarm sets it off-thread
    private var recognizer: Recognizer? = null
    @Volatile private var lastPartial = ""

    /** Live partial transcript from the on-device Vosk recognizer (Vosk mode, or cloud-mode preview). */
    var onPartial: ((String) -> Unit)? = null

    /** Lazily load + cache the Vosk model (once). Returns null if the model isn't installed. */
    private fun ensureModel(): Model? {
        if (!isVoskModelReady(ctx)) return null
        synchronized(modelLock) {
            if (voskModel == null) voskModel = Model(modelDir(ctx).absolutePath)
            return voskModel
        }
    }

    /** Pre-load the model in the background so the first live-preview turn isn't delayed/clipped. */
    fun prewarm() { if (voskModel == null && isVoskModelReady(ctx)) Thread { runCatching { ensureModel() } }.start() }

    fun release() {
        synchronized(modelLock) {
            runCatching { recognizer?.close() }; runCatching { voskModel?.close() }
            recognizer = null; voskModel = null
        }
    }

    // Explicit generous timeouts. Only setting callTimeout left OkHttp's 10s default read/write
    // timeouts in force, which is too short for self-hosted Whisper over cellular (slow audio
    // upload + slow response) — that caused a SocketTimeout "timeout" ~10s in on mobile data.
    // Derived from the shared root [Net.base] (one dispatcher/pool app-wide); timeouts stay ours.
    private val http: OkHttpClient = Net.base.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .callTimeout(150, TimeUnit.SECONDS)
        .build()

    fun start() {
        if (recording) return
        pcm.reset(); lastPartial = ""
        val isVosk = cfg.sttMode == Config.SttMode.VOSK
        if (isVosk && !isVoskModelReady(ctx)) throw RuntimeException("Vosk model not installed (Settings → Download model)")
        // Open the mic FIRST. The Vosk recognizer/model setup (~100-300ms) must NOT run before
        // startRecording, or it delays the mic and clips the first word. The AudioRecord's own buffer
        // holds audio from startRecording until the reader thread drains it, so nothing is lost.
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val bufSize = maxOf(minBuf, SAMPLE_RATE) // >= ~0.5s
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize
        )
        recording = true
        rec.startRecording()
        // Now build the live recognizer. Vosk mode: it's the transcriber (load the model). Cloud modes:
        // it's only a live preview — use the pre-warmed model if ready, never block the mic for it.
        val previewWanted = cfg.livePreview && cfg.sttMode != Config.SttMode.SPEECH_RECOGNIZER
        val model = if (isVosk) ensureModel() else voskModel
        voskQueue.clear()
        if ((isVosk || previewWanted) && model != null) {
            recognizer = Recognizer(model, SAMPLE_RATE.toFloat())
            // Vosk runs on ITS OWN thread, fed by a queue — so its (heavy) processing can never stall
            // the mic reader and drop samples. That dropping was corrupting the WAV sent to Venice.
            voskThread = Thread {
                val r = recognizer ?: return@Thread
                while (recording || voskQueue.isNotEmpty()) {
                    val chunk = voskQueue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                    runCatching {
                        r.acceptWaveForm(chunk, chunk.size)
                        val p = JSONObject(r.partialResult).optString("partial", "").trim()
                        if (p.isNotEmpty() && p != lastPartial) { lastPartial = p; onPartial?.invoke(p) }
                    }
                }
            }.also { it.start() }
        }
        recordThread = Thread {
            val buf = ByteArray(maxOf(minBuf, SAMPLE_RATE / 5))   // ~100ms reads
            val feedVosk = recognizer != null
            while (recording) {
                val n = rec.read(buf, 0, buf.size)
                if (n > 0) {
                    pcm.write(buf, 0, n)                          // capture is the ONLY work here — stays real-time
                    if (feedVosk) voskQueue.offer(buf.copyOf(n))  // hand off to the Vosk thread (copy: buf is reused)
                }
            }
            runCatching { rec.stop() }; rec.release()
        }.also { it.start() }
    }

    /** Discards the in-progress recording without transcribing (cancel mid-talk). */
    fun cancel() {
        recording = false
        recordThread?.join(2000); recordThread = null
        voskQueue.clear(); voskThread?.join(2000); voskThread = null   // stop the preview before closing r
        runCatching { recognizer?.close() }; recognizer = null   // keep the cached model
        lastPartial = ""; pcm.reset()
    }

    /** Blocking; call off the main thread. */
    fun stopAndTranscribe(): String {
        recording = false
        recordThread?.join(4000); recordThread = null   // capture done — pcm now holds the full clip
        val isVosk = cfg.sttMode == Config.SttMode.VOSK
        if (!isVosk) voskQueue.clear()                   // cloud preview: abandon the backlog, exit fast
        voskThread?.join(4000); voskThread = null        // Vosk mode: drains the queue → complete finalResult
        val r = recognizer; recognizer = null            // safe to close now: the Vosk thread has stopped
        voskQueue.clear()
        if (isVosk) {
            val res = r?.finalResult ?: "{}"
            r?.close()
            return JSONObject(res).optString("text", "").trim()
        }
        r?.close()   // cloud/file mode: the Vosk recognizer was only a live preview — discard it
        return when (cfg.sttMode) {
            Config.SttMode.GATEWAY -> {
                val base = cfg.sttBaseUrl.ifBlank { cfg.baseUrl }
                val tok = cfg.sttToken.ifBlank { cfg.token }
                whisper("$base/v1/audio/transcriptions", "Bearer $tok")
            }
            Config.SttMode.OPENAI_WHISPER -> whisper("https://api.openai.com/v1/audio/transcriptions", "Bearer ${cfg.openaiKey}")
            Config.SttMode.VENICE -> whisper("https://api.venice.ai/api/v1/audio/transcriptions", "Bearer ${cfg.veniceKey}", cfg.veniceSttModel)
            Config.SttMode.VOSK -> ""             // handled above (returns before this when)
            Config.SttMode.SPEECH_RECOGNIZER -> ""  // handled by SpeechRecognizerStt, not this path
        }
    }


    /**
     * Encodes the captured PCM to AAC in an MPEG-4 container, for upload instead of raw WAV.
     *
     * The dominant cost of a voice turn was shipping uncompressed 16 kHz WAV *after* the button was
     * released — a 20 s utterance is ~656 KB and took seconds to upload. The same audio as 32 kbps
     * mono AAC is ~80 KB, at **unchanged sample rate**, so transcription accuracy is untouched; only
     * the bytes on the wire shrink. Encoding is far faster than real time (a few hundred ms for a
     * long clip), so it is a large net win.
     *
     * Returns null if anything goes wrong; the caller falls back to WAV rather than losing the turn.
     */
    private fun pcmToM4a(pcm: ByteArray, sr: Int): File? {
        if (pcm.isEmpty()) return null
        val out = File(ctx.cacheDir, "stt.m4a")
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxing = false
        try {
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sr, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, AAC_BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 32 * 1024)
            }
            val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); start()
            }
            codec = c
            val m = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m

            val info = MediaCodec.BufferInfo()
            var track = -1
            var offset = 0
            var queuedEos = false
            var done = false
            // Presentation time must advance by real audio duration; a flat pts makes the clip look
            // zero-length to decoders and to some transcription backends.
            fun ptsFor(byteOffset: Int) = byteOffset.toLong() * 1_000_000L / (sr.toLong() * 2L)

            while (!done) {
                if (!queuedEos) {
                    val inIdx = c.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = c.getInputBuffer(inIdx)!!.apply { clear() }
                        val n = minOf(buf.capacity(), pcm.size - offset)
                        if (n <= 0) {
                            c.queueInputBuffer(inIdx, 0, 0, ptsFor(offset), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            queuedEos = true
                        } else {
                            buf.put(pcm, offset, n)
                            c.queueInputBuffer(inIdx, 0, n, ptsFor(offset), 0)
                            offset += n
                        }
                    }
                }
                val outIdx = c.dequeueOutputBuffer(info, 10_000)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = m.addTrack(c.outputFormat); m.start(); muxing = true
                } else if (outIdx >= 0) {
                    val enc = c.getOutputBuffer(outIdx)!!
                    // Codec-config bytes belong to the track format, not the sample stream.
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0 && muxing) {
                        enc.position(info.offset); enc.limit(info.offset + info.size)
                        m.writeSampleData(track, enc, info)
                    }
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    c.releaseOutputBuffer(outIdx, false)
                    if (eos) done = true
                }
            }
        } catch (e: Exception) {
            Log.w("ClawPTT", "AAC encode failed, falling back to WAV: ${e.message}")
            runCatching { codec?.stop() }; runCatching { codec?.release() }
            if (muxing) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            return null
        }
        // Order matters: the muxer writes the MP4 index on stop(), so the file is only readable after
        // this. Checking its length before stopping would accept a truncated clip.
        runCatching { codec?.stop() }; runCatching { codec?.release() }
        val stopped = muxing && runCatching { muxer?.stop() }.isSuccess
        runCatching { muxer?.release() }
        return if (stopped && out.length() > 0) out else null
    }

    private fun whisper(url: String, auth: String, model: String = "whisper-1"): String {
        val bytes = pcm.toByteArray()
        val ms = bytes.size / 2 * 1000L / SAMPLE_RATE
        // Compress before upload; fall back to WAV if the encoder or the endpoint won't take it.
        val m4a = pcmToM4a(bytes, SAMPLE_RATE)
        android.util.Log.i("ClawPTT", "STT captured ${bytes.size} bytes (~${ms}ms)" +
            (m4a?.let { " → ${it.length()} bytes m4a" } ?: " (wav)") + " → $url")
        return runCatching { post(url, auth, model, m4a) }
            .getOrElse { e ->
                if (m4a == null) throw e
                // The endpoint rejected the compressed clip (a self-hosted service without a decoder,
                // say). Retry once as WAV so a turn is never lost to the optimisation.
                Log.w("ClawPTT", "m4a upload failed (${e.message}); retrying as wav")
                post(url, auth, model, null)
            }
    }

    /** One transcription request. [m4a] null = send the raw PCM as WAV. */
    private fun post(url: String, auth: String, model: String, m4a: File?): String {
        val filePart = if (m4a != null) {
            MultipartBody.Part.createFormData("file", "audio.m4a", m4a.asRequestBody("audio/mp4".toMediaType()))
        } else {
            MultipartBody.Part.createFormData("file", "audio.wav",
                pcmToWav(pcm.toByteArray(), SAMPLE_RATE).toRequestBody("audio/wav".toMediaType()))
        }
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("model", model)
            .addPart(filePart)
            .apply {
                // Pin the language (default "en") so silent lead-in can't flip the transcript to another
                // language; temperature 0 makes Whisper less prone to hallucinating stock phrases on silence.
                if (cfg.sttLanguage.isNotBlank()) addFormDataPart("language", cfg.sttLanguage)
                addFormDataPart("temperature", "0")
            }
            .build()
        val req = Request.Builder().url(url).addHeader("Authorization", auth).post(body).build()
        http.newCall(req).execute().use { resp ->
            val t = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw RuntimeException("STT HTTP ${resp.code}: ${t.take(200)}")
            return JSONObject(t).optString("text", "").trim()
        }
    }

    private fun pcmToWav(data: ByteArray, sr: Int): ByteArray {
        val out = ByteArrayOutputStream()
        fun w(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun i(v: Int) { out.write(v and 0xff); out.write((v shr 8) and 0xff); out.write((v shr 16) and 0xff); out.write((v shr 24) and 0xff) }
        fun s(v: Int) { out.write(v and 0xff); out.write((v shr 8) and 0xff) }
        w("RIFF"); i(36 + data.size); w("WAVE"); w("fmt "); i(16); s(1); s(1); i(sr); i(sr * 2); s(2); s(16)
        w("data"); i(data.size); out.write(data)
        return out.toByteArray()
    }
}
