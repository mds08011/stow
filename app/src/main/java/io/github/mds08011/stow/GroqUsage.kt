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

    /** How loud the main-screen block should be. */
    enum class Level { NORMAL, WARN, OVER }

    /** A percentage against one limit, and when it next falls. */
    internal data class Quota(val percent: Int, val dropsAt: Long?)

    /** The main-screen block, how loud it is, and the full breakdown behind a tap. */
    data class Report(val text: String, val level: Level, val detail: String)

    const val WARN_PERCENT = 75

    fun report(context: Context, now: Long = System.currentTimeMillis()): Report =
        synchronized(this) {
            val state = load(context)
            prune(state, now)
            val (text, level) = compact(state, now, ::clock)
            Report(text, level, detail(state, now, ::clock))
        }

    /**
     * The block on the main screen: one line per kind of limit, the highest percentage
     * first, percentages only, and one "Updated" time. A line at [WARN_PERCENT] or more
     * also says when its worst figure next falls.
     */
    internal fun compact(
        state: Map<String, ModelState>,
        now: Long,
        clock: (Long) -> String
    ): Pair<String, Level> {
        val whisper = state.filterKeys(::isWhisper).values
        val chat = state.filterKeys { !isWhisper(it) }.values

        val audioHour = whisper.map { audioQuota(it, now, HOUR_MS, NEW_AUDIO_SECONDS_PER_HOUR) }.maxBy0()
        val audioDay = whisper.map { audioQuota(it, now, DAY_MS, NEW_AUDIO_SECONDS_PER_DAY) }.maxBy0()
        val polish = chat.map { requestQuota(it, now) }.maxBy0()
        val transcribe = whisper.map { requestQuota(it, now) }.maxBy0()

        val lines = listOfNotNull(
            line(listOf(
                Part("Audio this hour", "this hour", audioHour),
                Part("Audio today", "today", audioDay)
            ), clock),
            line(listOf(
                Part("Polish", "Polish", polish),
                Part("Transcribe", "Transcribe", transcribe)
            ), clock)
        ).sortedByDescending { it.first }

        if (lines.isEmpty()) return "Groq: nothing used today" to Level.NORMAL

        val top = lines.first().first
        val level = when {
            top >= 100 -> Level.OVER
            top >= WARN_PERCENT -> Level.WARN
            else -> Level.NORMAL
        }
        val updated = state.values.mapNotNull { m ->
            listOfNotNull(m.calls.maxOrNull(), m.header?.at).maxOrNull()
        }.maxOrNull()
        val text = (lines.map { it.second } + listOfNotNull(updated?.let { "Updated ${clock(it)}" }))
            .joinToString("\n")
        return text to level
    }

    /** One part of a line: its label when it leads, its label after a " · ", its figure. */
    private data class Part(val lead: String, val follow: String, val quota: Quota?)

    /**
     * Joins the non-zero parts of one line. The first part shown takes its full label, so
     * "Audio today 21%" when nothing was sent this hour, not "today 21%".
     */
    private fun line(parts: List<Part>, clock: (Long) -> String): Pair<Int, String>? {
        val shown = parts.filter { (it.quota?.percent ?: 0) > 0 }
        if (shown.isEmpty()) return null
        val body = shown.mapIndexed { i, p ->
            "${if (i == 0) p.lead else p.follow} ${p.quota!!.percent}%"
        }.joinToString(" · ")
        val worst = shown.maxBy { it.quota!!.percent }.quota!!
        val drops = worst.dropsAt
            ?.takeIf { worst.percent >= WARN_PERCENT }
            ?.let { " · drops ${clock(it)}" }
            .orEmpty()
        return worst.percent to body + drops
    }

    private fun List<Quota>.maxBy0(): Quota? = maxByOrNull { it.percent }

    private fun audioQuota(m: ModelState, now: Long, window: Long, limit: Int): Quota {
        val inWindow = m.audio.filter { now - it.first < window }
        val used = inWindow.sumOf { it.second }
        return Quota(pctOf(used, limit), inWindow.minOfOrNull { it.first }?.plus(window))
    }

    /** Stow's own count, unless Groq's org-wide header reports the new limit and more use. */
    private fun requestQuota(m: ModelState, now: Long): Quota {
        val local = m.calls.size
        val localDrop = m.calls.minOrNull()?.plus(DAY_MS)
        val h = freshNewLimitHeader(m, now)
        val headerUsed = h?.let { it.limit - it.remaining }
        return if (h != null && headerUsed!! >= local) {
            Quota(pctOf(headerUsed, h.limit), h.resetMs?.let { h.at + it })
        } else {
            Quota(pctOf(local, NEW_REQUESTS_PER_DAY), localDrop)
        }
    }

    /**
     * Groq's header, but only once it reports the new limit and only while its window is
     * open. Before 12/14 its refill rate is the old limit's, so "used" would understate.
     */
    private fun freshNewLimitHeader(m: ModelState, now: Long): HeaderSnapshot? = m.header
        ?.takeIf { it.limit <= NEW_REQUESTS_PER_DAY }
        ?.takeIf { it.resetMs == null || now < it.at + it.resetMs }

    /** The breakdown behind a tap: counts, and where each figure comes from. */
    internal fun detail(
        state: Map<String, ModelState>,
        now: Long,
        clock: (Long) -> String
    ): String {
        val active = state.filter { it.value.calls.isNotEmpty() || it.value.header != null }
        if (active.isEmpty()) return "Nothing sent to Groq in the last 24 hours."
        val blocks = active.toSortedMap().map { (model, m) ->
            val rows = mutableListOf<String>()
            val h = freshNewLimitHeader(m, now)
            val local = m.calls.size
            rows += if (h != null && h.limit - h.remaining >= local) {
                "Requests: ${h.limit - h.remaining} of ${h.limit} today, all apps (Groq)"
            } else {
                "Requests: $local of $NEW_REQUESTS_PER_DAY in 24 h, Stow only"
            }
            if (isWhisper(model)) {
                val hour = m.audio.filter { now - it.first < HOUR_MS }.sumOf { it.second }
                val day = m.audio.sumOf { it.second }
                rows += "Audio: ${minutes(hour)} of 30 min this hour, ${minutes(day)} of 120 min in 24 h, Stow only"
            }
            m.header?.let { rows += "Groq says ${it.remaining} of ${it.limit} requests left, all apps, at ${clock(it.at)}" }
            if (m.header == null && m.headersAbsentAt != null) rows += "Groq sent no request count"
            "${label(model)}\n" + rows.joinToString("\n") { "  $it" }
        }
        val notes = "Limits are Groq's Free tier from 12/14: 100 requests a day per model, " +
            "and for Whisper 30 min of audio an hour and 2 h a day. Groq reports no audio use, " +
            "so audio is Stow's count only, at 10 s minimum per note. Windows are rolling."
        return (blocks + notes).joinToString("\n\n")
    }

    /** Rounded up, like the minutes, so a figure never reads lower than the limit's count. */
    private fun pctOf(used: Int, limit: Int): Int = ((used * 100L + limit - 1) / limit).toInt()

    private fun minutes(seconds: Int): String = "${(seconds + 59) / 60}"

    private fun isWhisper(model: String) = model.startsWith("whisper", ignoreCase = true)

    internal fun label(model: String): String = when (model) {
        AudioTranscriber.MODEL_TURBO -> "Whisper turbo"
        AudioTranscriber.MODEL_LARGE -> "Whisper large"
        else -> model.substringAfterLast('/')
    }

    private fun clock(ms: Long): String = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(ms))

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
