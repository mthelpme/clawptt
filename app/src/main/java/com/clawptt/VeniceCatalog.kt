package com.clawptt

import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Fetches Venice.ai's live TTS model + voice catalog (GET /models?type=tts) so the settings UI can
 * offer real pickers instead of hand-typed model/voice strings. Cached in memory per API key.
 */
object VeniceCatalog {

    data class Model(val id: String, val voices: List<String>, val defaultVoice: String)

    @Volatile private var cache: List<Model>? = null
    @Volatile private var cacheKey: String = ""

    // Shares the app-wide dispatcher/pool via [Net.base]; the short timeouts here are ours alone.
    private val http: OkHttpClient = Net.base.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS).callTimeout(25, TimeUnit.SECONDS).build()
    private val main = Handler(Looper.getMainLooper())

    fun clear() { cache = null; cacheKey = "" }

    /** Loads the TTS catalog (cached). `onResult` runs on the main thread; null = fetch failed. */
    fun load(key: String, onResult: (List<Model>?) -> Unit) {
        cache?.let { if (cacheKey == key) { onResult(it); return } }
        Thread {
            val models = runCatching {
                val req = Request.Builder()
                    .url("https://api.venice.ai/api/v1/models?type=tts")
                    .addHeader("Authorization", "Bearer $key").get().build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@runCatching null
                    val arr = JSONObject(resp.body!!.string()).getJSONArray("data")
                    (0 until arr.length()).mapNotNull { i ->
                        val o = arr.getJSONObject(i)
                        val spec = o.optJSONObject("model_spec") ?: return@mapNotNull null
                        val vArr = spec.optJSONArray("voices") ?: return@mapNotNull null
                        val voices = (0 until vArr.length()).map { vArr.getString(it) }
                        if (voices.isEmpty()) return@mapNotNull null
                        Model(o.getString("id"), voices, spec.optString("default_voice", voices.first()))
                    }.sortedBy { it.id }
                }
            }.getOrNull()
            if (models != null) { cache = models; cacheKey = key }
            main.post { onResult(models) }
        }.start()
    }
}

/**
 * Best-effort gender for a Venice voice name, so the picker can group instead of listing 54 names.
 *
 * Venice's catalog returns names and nothing else — its schema has no gender, language or accent
 * field — so this is inferred, from three sources of decreasing confidence: Kokoro encodes it in the
 * name, MiniMax spells it out in words, and human-name models need a table.
 *
 * Anything not confidently known stays [UNKNOWN] rather than being guessed. An ungrouped voice is a
 * smaller annoyance than a mislabelled one, and Venice adds voices without telling anyone — so the
 * table going stale leaves new voices merely unsorted.
 */
object VoiceGender {
    const val FEMALE = 'F'
    const val MALE = 'M'
    const val UNKNOWN = '?'

    /** Kokoro: `<language><sex>_name` — af_sky is American Female, bm_george British Male. */
    private val KOKORO = Regex("^[a-z][fm]_")
    /** MiniMax describes the speaker outright: CalmWoman, DeepVoiceMan, SweetGirl. */
    private val SAYS_FEMALE = Regex("woman|girl|female|lady")
    private val SAYS_MALE = Regex("man\\b|guy|boy|male|knight|uncle|father|grandpa")

    private val FEMALE_NAMES = setOf(
        "alice", "anna", "aria", "ashley", "aurora", "britney", "charlotte", "elise", "elizabeth",
        "emma", "eva", "jess", "jessica", "laura", "leah", "lily", "luna", "matilda", "mia",
        "olivia", "priya", "rachel", "sarah", "serena", "siobhan", "sohee", "tara", "valentina",
        "vicky", "vivian", "zoe",
    )
    private val MALE_NAMES = setOf(
        "aiden", "bill", "blade", "brian", "callum", "carl", "charlie", "chris", "cliff", "craig",
        "dan", "daniel", "davi", "dylan", "edward", "eric", "george", "hades", "jack", "kent",
        "leo", "liam", "mark", "maximilian", "richard", "rico", "roger", "ronald", "ryan",
        "sergio", "theodore", "will", "zac",
    )

    fun of(voice: String): Char {
        val low = voice.trim().lowercase()
        if (low.length > 1 && KOKORO.containsMatchIn(low)) return low[1].uppercaseChar()
        // Female first: "woman" contains "man", and the word test would otherwise claim it.
        if (SAYS_FEMALE.containsMatchIn(low)) return FEMALE
        if (SAYS_MALE.containsMatchIn(low)) return MALE
        // Split so "Ono_Anna" and "Uncle_Fu" are matched on the part that carries the name.
        for (token in low.split('_', '-')) {
            if (token in FEMALE_NAMES) return FEMALE
            if (token in MALE_NAMES) return MALE
        }
        return UNKNOWN
    }

    /** Female, then male, then everything unrecognised — the order the picker lists them in. */
    fun rank(g: Char) = when (g) { FEMALE -> 0; MALE -> 1; else -> 2 }
}
