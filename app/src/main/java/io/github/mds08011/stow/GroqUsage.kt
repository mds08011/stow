package io.github.mds08011.stow

import android.content.Context
import okhttp3.Headers
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Today's Groq usage against the Free tier limits that start on 2026-12-14: 100 requests
 * a day per model, and for Whisper 30 minutes of audio an hour and 2 hours a day.
 *
 * Two sources, and the line on screen says which one each figure came from:
 *
 * - **Stow's own count.** Every successful request, and every second of audio sent,
 *   kept for 24 hours. Rolling windows, because Groq does not say where its day or hour
 *   starts. Audio is counted as Groq bills it, 10 seconds minimum per request. This is
 *   the only audio figure there is: Groq sends no header for audio seconds.
 * - **Groq's headers.** `x-ratelimit-limit-requests` and `-remaining-requests` are the
 *   requests-per-day budget for the whole organization, so they include stow-ios,
 *   stow-web, splice, sluice and Moshi on the same key. Until 12/14 the limit they report
 *   is the old, larger one, and its "used" figure refills too fast to compare with 100,
 *   so the header is shown as Groq's own "left" count. Once the header's limit is 100 or
 *   less, it is the org-wide figure and is used for the percentage whenever it is higher
 *   than Stow's own count.
 *
 * Groq documents the request headers for chat. Whether Whisper responses carry them is
 * not documented; the first Whisper call settles it, and the line says so either way.
 */
object GroqUsage {

    const val NEW_REQUESTS_PER_DAY = 100
    const val NEW_AUDIO_SECONDS_PER_HOUR = 30 * 60
    const val NEW_AUDIO_SECONDS_PER_DAY = 2 * 60 * 60

    /** Groq bills a shorter clip as 10 seconds, and counts it against the limit as such. */
    const val MIN_BILLED_AUDIO_SECONDS = 10

    private const val HOUR_MS = 60 * 60 * 1000L
    private const val DAY_MS = 24 * HOUR_MS

    private const val PREFS = "GroqUsage"
    private const val KEY_STATE = "state"

    /** One model's requests and audio in the last 24 hours, plus Groq's last word on it. */
    data class ModelState(
        val calls: MutableList<Long> = mutableListOf(),
        val audio: MutableList<Pair<Long, Int>> = mutableListOf(),
        var header: HeaderSnapshot? = null,
        /** A response arrived with no request headers. Only meaningful when [header] is null. */
        var headersAbsentAt: Long? = null
    )

    data class HeaderSnapshot(
        val limit: Int,
        val remaining: Int,
        val resetMs: Long?,
        val at: Long
    )

    // ---- recording -------------------------------------------------------------------

    /**
     * Records one response from Groq. Headers are kept from every response, a 429
     * included, because they are always sent. The request and its audio count only when
     * [success], since a refused request is not charged.
     */
    fun record(
        context: Context,
        model: String,
        headers: Headers,
        success: Boolean,
        audioSeconds: Int = 0,
        now: Long = System.currentTimeMillis()
    ) {
        val raw = headers.names()
            .filter { it.startsWith("x-ratelimit", ignoreCase = true) }
            .joinToString(" ") { "$it=${headers[it]}" }
        android.util.Log.i("GroqUsage", "model=$model success=$success headers=${raw.ifEmpty { "none" }}")
        synchronized(this) {
            val state = load(context)
            apply(
                state, model, now, success, audioSeconds,
                limit = headers["x-ratelimit-limit-requests"],
                remaining = headers["x-ratelimit-remaining-requests"],
                reset = headers["x-ratelimit-reset-requests"]
            )
            save(context, state)
        }
    }

    internal fun apply(
        state: MutableMap<String, ModelState>,
        model: String,
        now: Long,
        success: Boolean,
        audioSeconds: Int,
        limit: String?,
        remaining: String?,
        reset: String?
    ) {
        val m = state.getOrPut(model.trim()) { ModelState() }
        val lim = limit?.trim()?.toIntOrNull()
        val rem = remaining?.trim()?.toIntOrNull()
        if (lim != null && rem != null) {
            m.header = HeaderSnapshot(lim, rem, parseDuration(reset), now)
        } else if (m.header == null) {
            m.headersAbsentAt = now
        }
        if (success) {
            m.calls += now
            if (audioSeconds > 0) m.audio += now to maxOf(audioSeconds, MIN_BILLED_AUDIO_SECONDS)
        }
        prune(state, now)
    }

    internal fun prune(state: MutableMap<String, ModelState>, now: Long) {
        state.values.forEach { m ->
            m.calls.removeAll { now - it >= DAY_MS }
            m.audio.removeAll { now - it.first >= DAY_MS }
        }
    }

    /** Groq's reset values look like `2m59.56s`, `7.66s`, `1h2m` or `250ms`. */
    internal fun parseDuration(value: String?): Long? {
        val v = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val part = Regex("""(\d+(?:\.\d+)?)(ms|h|m|s)""")
        var ms = 0.0
        var matched = 0
        part.findAll(v).forEach {
            matched += it.value.length
            val n = it.groupValues[1].toDouble()
            ms += when (it.groupValues[2]) {
                "h" -> n * 3_600_000
                "m" -> n * 60_000
                "s" -> n * 1000
                else -> n
            }
        }
        return if (matched == v.length) ms.toLong() else null
    }

    // ---- reporting -------------------------------------------------------------------

    /** The usage block for the main screen, or a one-line placeholder before any call. */
    fun summary(context: Context, now: Long = System.currentTimeMillis()): String =
        synchronized(this) {
            val state = load(context)
            prune(state, now)
            summarize(state, now, ::clock)
        }

    internal fun summarize(
        state: Map<String, ModelState>,
        now: Long,
        clock: (Long) -> String
    ): String {
        val active = state.filter { it.value.calls.isNotEmpty() || it.value.header != null }
        if (active.isEmpty()) return "Groq use vs 12/14 Free limits: nothing sent in the last 24 h."
        val lines = mutableListOf("Groq vs 12/14 Free limits, last 24 h:")
        active.toSortedMap().forEach { (model, m) -> lines += modelLine(model, m, now, clock) }
        return lines.joinToString("\n")
    }

    private fun modelLine(model: String, m: ModelState, now: Long, clock: (Long) -> String): String {
        val local = m.calls.size
        val h = m.header
        // The header is the org-wide figure only once Groq reports the new limit; until
        // then its refill rate is the old one and "used" would understate the day.
        val headerUsed = h
            ?.takeIf { it.limit <= NEW_REQUESTS_PER_DAY }
            ?.takeIf { it.resetMs == null || now < it.at + it.resetMs }
            ?.let { it.limit - it.remaining }
        val orgWins = headerUsed != null && headerUsed >= local
        val used = if (orgWins) headerUsed!! else local
        val parts = mutableListOf(
            "${used}/$NEW_REQUESTS_PER_DAY req (${pct(used, NEW_REQUESTS_PER_DAY)})" +
                if (orgWins) " all apps" else " Stow only"
        )
        if (isWhisper(model)) {
            val hour = m.audio.filter { now - it.first < HOUR_MS }.sumOf { it.second }
            val day = m.audio.sumOf { it.second }
            parts += "audio ${minutes(hour)}/30 min hr (${pct(hour, NEW_AUDIO_SECONDS_PER_HOUR)})"
            parts += "${minutes(day)}/120 min day (${pct(day, NEW_AUDIO_SECONDS_PER_DAY)}), Stow only"
        }
        when {
            h != null && !orgWins ->
                parts += "Groq: ${h.remaining}/${h.limit} left all apps @${clock(h.at)}"
            h == null && m.headersAbsentAt != null ->
                parts += "Groq sends no request count"
        }
        return "${label(model)}: " + parts.joinToString(" · ")
    }

    /** Rounded up, like the minutes, so the line never reads lower than the limit's count. */
    private fun pct(used: Int, limit: Int): String = "${((used * 100L + limit - 1) / limit).toInt()}%"

    private fun minutes(seconds: Int): String = "${(seconds + 59) / 60}"

    private fun isWhisper(model: String) = model.startsWith("whisper", ignoreCase = true)

    internal fun label(model: String): String = when (model) {
        AudioTranscriber.MODEL_TURBO -> "Whisper turbo"
        AudioTranscriber.MODEL_LARGE -> "Whisper large"
        else -> model.substringAfterLast('/')
    }

    private fun clock(ms: Long): String = SimpleDateFormat("H:mm", Locale.getDefault()).format(Date(ms))

    // ---- storage ---------------------------------------------------------------------

    private fun load(context: Context): MutableMap<String, ModelState> =
        decode(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_STATE, null))

    private fun save(context: Context, state: Map<String, ModelState>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_STATE, encode(state)).apply()
    }

    internal fun encode(state: Map<String, ModelState>): String = JSONObject().apply {
        state.forEach { (model, m) ->
            put(model, JSONObject().apply {
                put("calls", JSONArray(m.calls))
                put("audio", JSONArray().apply {
                    m.audio.forEach { put(JSONArray().put(it.first).put(it.second)) }
                })
                m.header?.let {
                    put("header", JSONObject().apply {
                        put("limit", it.limit)
                        put("remaining", it.remaining)
                        it.resetMs?.let { r -> put("resetMs", r) }
                        put("at", it.at)
                    })
                }
                m.headersAbsentAt?.let { put("headersAbsentAt", it) }
            })
        }
    }.toString()

    internal fun decode(json: String?): MutableMap<String, ModelState> {
        val out = mutableMapOf<String, ModelState>()
        if (json.isNullOrBlank()) return out
        val root = try { JSONObject(json) } catch (e: Exception) { return out }
        root.keys().forEach { model ->
            val o = root.optJSONObject(model) ?: return@forEach
            val m = ModelState()
            o.optJSONArray("calls")?.let { a -> for (i in 0 until a.length()) m.calls += a.getLong(i) }
            o.optJSONArray("audio")?.let { a ->
                for (i in 0 until a.length()) {
                    val p = a.optJSONArray(i) ?: continue
                    m.audio += p.getLong(0) to p.getInt(1)
                }
            }
            o.optJSONObject("header")?.let {
                m.header = HeaderSnapshot(
                    it.getInt("limit"),
                    it.getInt("remaining"),
                    if (it.has("resetMs")) it.getLong("resetMs") else null,
                    it.getLong("at")
                )
            }
            if (o.has("headersAbsentAt")) m.headersAbsentAt = o.getLong("headersAbsentAt")
            out[model] = m
        }
        return out
    }
}
