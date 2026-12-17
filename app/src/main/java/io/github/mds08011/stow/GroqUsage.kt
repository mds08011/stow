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
 * - **Stow's own count.** Every request sent, how each one ended, and every second of
 *   audio that was transcribed, kept for 24 hours. Rolling windows, because Groq does not
 *   say where its day or hour starts. Audio is counted as Groq bills it, 10 seconds
 *   minimum per request. This is the only audio figure there is: Groq sends no header
 *   for audio seconds. Requests the watch makes on its own are added when its note syncs.
 * - **Groq's headers.** `x-ratelimit-limit-requests` and `-remaining-requests` are the
 *   requests-per-day budget for the whole organization, so they include stow-ios,
 *   stow-web, splice, sluice and Moshi on the same key. Until 12/14 the limit they report
 *   is the old, larger one, and its "used" figure refills too fast to compare with 100,
 *   so the header is shown as Groq's own "left" count. Once the header's limit is 100 or
 *   less, it is the org-wide figure and is used for the percentage whenever it is higher
 *   than Stow's own count. The detail behind a tap shows both counts side by side, so
 *   "who spent it" can be read off: Groq's figure is every app, Stow's is this phone and
 *   its watch.
 *
 * Groq documents the request headers for chat. Whether Whisper responses carry them is
 * not documented; the first Whisper call settles it, and the line says so either way.
 *
 * The limits are per model, so Whisper turbo and Whisper large each have their own 30
 * minutes an hour and 2 hours a day. [chooseModel] uses that: a note goes to turbo unless
 * Stow's count says turbo would go past a limit, or Groq refused turbo and the wait it
 * gave has not run out, and then it goes to large. The same holds the other way round.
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
        var headersAbsentAt: Long? = null,
        /**
         * Groq refused this model with a 429 and said to wait until then. Cleared by the
         * next success or once it passes. Groq reports no audio use, so this is the only
         * sign of a limit Stow's own count missed, such as audio from another app.
         */
        var refusedUntil: Long? = null,
        /** Every request put on the wire, at the moment it was sent, the watch's included. */
        val sent: MutableList<Long> = mutableListOf(),
        /**
         * Requests sent that no answer has come back for. One still in flight is here for
         * a moment. One that stays is a request Groq may or may not have counted.
         */
        val open: MutableList<Long> = mutableListOf(),
        /** How many of [sent] the watch made on its own over LTE or Wi-Fi. */
        val watch: MutableList<Long> = mutableListOf()
    )

    data class HeaderSnapshot(
        val limit: Int,
        val remaining: Int,
        val resetMs: Long?,
        val at: Long
    )

    // ---- recording -------------------------------------------------------------------

    /**
     * Records one request at the moment it goes out, before any answer. [record] closes
     * it when Groq answers. Without this a request that timed out after the upload, or
     * whose answer was lost, was never counted at all.
     */
    fun recordSent(context: Context, model: String, now: Long = System.currentTimeMillis()) {
        synchronized(this) {
            val state = load(context)
            noteSent(state, model, now)
            save(context, state)
        }
    }

    internal fun noteSent(state: MutableMap<String, ModelState>, model: String, now: Long) {
        val m = state.getOrPut(model.trim()) { ModelState() }
        m.sent += now
        m.open += now
        prune(state, now)
    }

    /**
     * Adds what the watch spent on a note it transcribed on its own. [requests] is how
     * many requests it sent to each model, failed tries included. [okModel] is the model
     * that produced the transcript, and takes the note's audio.
     */
    fun recordWatch(
        context: Context,
        okModel: String?,
        requests: Map<String, Int>,
        audioSeconds: Int,
        at: Long,
        now: Long = System.currentTimeMillis()
    ) {
        synchronized(this) {
            val state = load(context)
            noteWatch(state, okModel, requests, audioSeconds, at, now)
            save(context, state)
        }
    }

    internal fun noteWatch(
        state: MutableMap<String, ModelState>,
        okModel: String?,
        requests: Map<String, Int>,
        audioSeconds: Int,
        at: Long,
        now: Long
    ) {
        val time = if (at in 1..now) at else now
        val counts = requests.mapKeys { it.key.trim() }.filterKeys { it.isNotEmpty() }.toMutableMap()
        val ok = okModel?.trim()?.takeIf { it.isNotEmpty() }
        // A transcript proves at least one request to its model, whatever the watch reported.
        if (ok != null && (counts[ok] ?: 0) < 1) counts[ok] = 1
        counts.forEach { (model, count) ->
            val n = count.coerceIn(0, MAX_WATCH_REQUESTS_PER_NOTE)
            if (n == 0) return@forEach
            val m = state.getOrPut(model) { ModelState() }
            repeat(n) {
                m.sent += time
                m.watch += time
            }
        }
        if (ok != null) {
            val m = state.getOrPut(ok) { ModelState() }
            m.calls += time
            if (audioSeconds > 0) m.audio += time to maxOf(audioSeconds, MIN_BILLED_AUDIO_SECONDS)
        }
        prune(state, now)
    }

    /** A note costs the watch four requests at most. Anything far past that is a bad report. */
    private const val MAX_WATCH_REQUESTS_PER_NOTE = 50

    /**
     * Records one response from Groq. Headers are kept from every response, a 429
     * included, because they are always sent. The request and its audio count only when
     * [success], since a refused request is not charged. [refusedForSeconds] is the wait
     * Groq gave with a 429; the model is avoided for that long.
     */
    fun record(
        context: Context,
        model: String,
        headers: Headers,
        success: Boolean,
        audioSeconds: Int = 0,
        refusedForSeconds: Long = 0,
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
                reset = headers["x-ratelimit-reset-requests"],
                refusedForMs = refusedForSeconds * 1000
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
        reset: String?,
        refusedForMs: Long = 0
    ) {
        val m = state.getOrPut(model.trim()) { ModelState() }
        // This answer closes the oldest request still waiting for one. With none waiting,
        // the caller did not report the send, and the answer stands for it.
        if (m.open.isNotEmpty()) m.open.removeAt(0) else m.sent += now
        if (success) {
            m.refusedUntil = null
        } else if (refusedForMs > 0) {
            m.refusedUntil = now + refusedForMs
        }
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
            m.sent.removeAll { now - it >= DAY_MS }
            m.open.removeAll { now - it >= DAY_MS }
            m.watch.removeAll { now - it >= DAY_MS }
            if (m.refusedUntil?.let { it <= now } == true) m.refusedUntil = null
        }
    }

    // ---- choosing a Whisper model ----------------------------------------------------

    /** The Whisper model a note goes to, and why it is not the usual one, for the log. */
    data class Choice(val model: String, val reason: String?)

    /** Turbo for large and large for turbo. Anything else is treated as turbo. */
    fun otherWhisper(model: String): String =
        if (model == AudioTranscriber.MODEL_TURBO) AudioTranscriber.MODEL_LARGE else AudioTranscriber.MODEL_TURBO

    fun chooseModel(
        context: Context,
        audioSeconds: Int,
        preferred: String = AudioTranscriber.MODEL_TURBO,
        now: Long = System.currentTimeMillis()
    ): Choice = synchronized(this) {
        val state = load(context)
        prune(state, now)
        choose(state, audioSeconds, now, preferred)
    }

    /** True while Groq's last 429 for [model] still applies. */
    fun isRefused(context: Context, model: String, now: Long = System.currentTimeMillis()): Boolean =
        synchronized(this) { refusedUntil(load(context)[model], now) != null }

    /**
     * Seconds until either Whisper model may be sent to again by Groq's word: 0 when one
     * of them was not refused. The Retry countdown uses this after both models said no,
     * because the next retry goes to whichever frees up first.
     */
    fun secondsUntilAnyWhisperFree(context: Context, now: Long = System.currentTimeMillis()): Long =
        synchronized(this) { untilAnyWhisperFree(load(context), now) }

    internal fun untilAnyWhisperFree(state: Map<String, ModelState>, now: Long): Long {
        val waits = WHISPER_MODELS.map { m -> refusedUntil(state[m], now)?.let { it - now } ?: 0L }
        return (waits.minOrNull() ?: 0L).let { (it + 999) / 1000 }
    }

    /**
     * [preferred] unless it is out and the other model is not. A model is out when Groq
     * refused it and the wait has not passed, or when this note would take it past 30
     * minutes in the rolling hour or 2 hours in the rolling day by Stow's count. When
     * both are out the note still goes somewhere, because Stow's count misses the
     * windows Groq actually uses: the preferred model unless Groq refused it, and
     * failing that, whichever Groq frees first. A 429 from there is handled by the
     * caller's switch to the other model.
     */
    internal fun choose(
        state: Map<String, ModelState>,
        audioSeconds: Int,
        now: Long,
        preferred: String = AudioTranscriber.MODEL_TURBO
    ): Choice {
        val other = otherWhisper(preferred)
        val whyNotPreferred = whyOut(state[preferred], audioSeconds, now)
            ?: return Choice(preferred, null)
        val whyNotOther = whyOut(state[other], audioSeconds, now)
        val because = "${label(preferred)} $whyNotPreferred"
        if (whyNotOther == null) return Choice(other, because)
        val both = "$because, ${label(other)} $whyNotOther"
        val preferredRefused = refusedUntil(state[preferred], now)
        val otherRefused = refusedUntil(state[other], now)
        return when {
            preferredRefused == null -> Choice(preferred, both)
            otherRefused == null -> Choice(other, both)
            otherRefused < preferredRefused -> Choice(other, both)
            else -> Choice(preferred, both)
        }
    }

    /** Why [m] cannot take [audioSeconds] more, or null when it can. */
    private fun whyOut(m: ModelState?, audioSeconds: Int, now: Long): String? {
        if (m == null) return null
        if (refusedUntil(m, now) != null) return "refused by Groq"
        val billed = maxOf(audioSeconds, MIN_BILLED_AUDIO_SECONDS)
        val hour = m.audio.filter { now - it.first < HOUR_MS }.sumOf { it.second }
        if (hour + billed > NEW_AUDIO_SECONDS_PER_HOUR) return "at its hourly audio limit"
        val day = m.audio.filter { now - it.first < DAY_MS }.sumOf { it.second }
        if (day + billed > NEW_AUDIO_SECONDS_PER_DAY) return "at its daily audio limit"
        return null
    }

    private fun refusedUntil(m: ModelState?, now: Long): Long? = m?.refusedUntil?.takeIf { it > now }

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
     * The block on the main screen, percentages only:
     *
     *     Turbo hour 84% · day 21% · drops 6:02 PM
     *     Large hour 0% · day 3%
     *     Requests: Polish 8% · Turbo 8%
     *     Updated 5:41 PM
     *
     * Both Whisper models get a line once either has been used, in that order every time,
     * because a note can go to either and the pair is what says where the next one goes.
     * A line at [WARN_PERCENT] or more says when its worst figure next falls, and a model
     * Groq refused says until when instead. The requests line shows only what was used.
     */
    internal fun compact(
        state: Map<String, ModelState>,
        now: Long,
        clock: (Long) -> String
    ): Pair<String, Level> {
        val whisperUsed = WHISPER_MODELS.any { model ->
            state[model]?.let { it.audio.isNotEmpty() || it.calls.isNotEmpty() || refusedUntil(it, now) != null } == true
        }
        val audioLines = if (whisperUsed) {
            WHISPER_MODELS.map { audioLine(shortLabel(it), state[it], now, clock) }
        } else {
            emptyList()
        }

        val chat = state.filterKeys { !isWhisper(it) }.values
        val polish = chat.map { requestQuota(it, now) }.maxBy0()
        val requests = line(
            listOf(Part("Requests: Polish", "Polish", polish)) +
                WHISPER_MODELS.map { model ->
                    val name = shortLabel(model)
                    Part("Requests: $name", name, state[model]?.let { requestQuota(it, now) })
                },
            clock
        )

        val lines = audioLines + listOfNotNull(requests)
        if (lines.isEmpty()) return "Groq: nothing used today" to Level.NORMAL

        val top = lines.maxOf { it.first }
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

    /** One Whisper model's audio line, zeros included. A refusal counts as 100%. */
    private fun audioLine(
        name: String,
        m: ModelState?,
        now: Long,
        clock: (Long) -> String
    ): Pair<Int, String> {
        val hour = m?.let { audioQuota(it, now, HOUR_MS, NEW_AUDIO_SECONDS_PER_HOUR) } ?: Quota(0, null)
        val day = m?.let { audioQuota(it, now, DAY_MS, NEW_AUDIO_SECONDS_PER_DAY) } ?: Quota(0, null)
        val worst = if (hour.percent >= day.percent) hour else day
        val refused = refusedUntil(m, now)
        val tail = when {
            refused != null -> " · out until ${clock(refused)}"
            worst.percent >= WARN_PERCENT && worst.dropsAt != null -> " · drops ${clock(worst.dropsAt)}"
            else -> ""
        }
        val score = if (refused != null) maxOf(100, worst.percent) else worst.percent
        return score to "$name hour ${hour.percent}% · day ${day.percent}%$tail"
    }

    /** One part of a line: its label when it leads, its label after a " · ", its figure. */
    private data class Part(val lead: String, val follow: String, val quota: Quota?)

    /**
     * Joins the non-zero parts of one line. The first part shown takes its full label, so
     * "Requests: Turbo 8%" when nothing was polished, not "Turbo 8%".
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
        val active = state.filter {
            it.value.calls.isNotEmpty() || it.value.sent.isNotEmpty() || it.value.header != null ||
                refusedUntil(it.value, now) != null
        }
        if (active.isEmpty()) return "Nothing sent to Groq in the last 24 hours."
        val blocks = active.toSortedMap().map { (model, m) ->
            val rows = mutableListOf<String>()
            val h = freshNewLimitHeader(m, now)
            val local = m.calls.size
            val groqCount = h != null && h.limit - h.remaining >= local
            rows += if (groqCount) {
                "Requests: ${h!!.limit - h.remaining} of ${h.limit} today, all apps (Groq)"
            } else {
                "Requests: $local of $NEW_REQUESTS_PER_DAY in 24 h, Stow only"
            }
            // Next to Groq's figure, never in place of it: the gap is the other apps.
            stowSentRow(m, always = groqCount)?.let { rows += it }
            if (isWhisper(model)) {
                val hour = m.audio.filter { now - it.first < HOUR_MS }.sumOf { it.second }
                val day = m.audio.sumOf { it.second }
                rows += "Audio: ${minutes(hour)} of 30 min this hour, ${minutes(day)} of 120 min in 24 h, Stow only"
            }
            m.header?.let { rows += "Groq says ${it.remaining} of ${it.limit} requests left, all apps, at ${clock(it.at)}" }
            refusedUntil(m, now)?.let { rows += "Groq refused it. Notes go to ${label(otherWhisper(model))} until ${clock(it)}" }
            if (m.header == null && m.headersAbsentAt != null) rows += "Groq sent no request count"
            "${label(model)}\n" + rows.joinToString("\n") { "  $it" }
        }
        val notes = "Limits are Groq's Free tier from 12/14: 100 requests a day per model, " +
            "and for Whisper 30 min of audio an hour and 2 h a day. Groq reports no audio use, " +
            "so audio is Stow's count only, at 10 s minimum per note. Windows are rolling. " +
            "A note goes to Whisper turbo unless this note would take it past an audio limit " +
            "or Groq refused it, and then to Whisper large, and the other way round. If Groq " +
            "refuses the model a note went to, Stow tries the other one once. Groq's request " +
            "count covers every app on the key. \"Stow sent\" is this phone, plus what the " +
            "watch sent on its own. \"No answer\" is a request that went out and never heard " +
            "back, which Groq may still have counted."
        return (blocks + notes).joinToString("\n\n")
    }

    /**
     * "Stow sent 61 in 24 h: 58 ok, 2 refused or failed, 1 no answer, 4 from the watch".
     * The breakdown shows only what is not zero. With nothing but clean requests the row
     * repeats the one above it, so it is left out unless [always].
     */
    private fun stowSentRow(m: ModelState, always: Boolean): String? {
        val sent = m.sent.size
        val ok = m.calls.size
        val noAnswer = m.open.size
        val bad = (sent - ok - noAnswer).coerceAtLeast(0)
        val watch = m.watch.size
        val parts = mutableListOf<String>()
        if (bad > 0 || noAnswer > 0) parts += "$ok ok"
        if (bad > 0) parts += "$bad refused or failed"
        if (noAnswer > 0) parts += "$noAnswer no answer"
        if (watch > 0) parts += "$watch from the watch"
        if (parts.isEmpty() && !always) return null
        val tail = if (parts.isEmpty()) "" else ": " + parts.joinToString(", ")
        return "Stow sent $sent in 24 h$tail"
    }

    /** Rounded up, like the minutes, so a figure never reads lower than the limit's count. */
    private fun pctOf(used: Int, limit: Int): Int = ((used * 100L + limit - 1) / limit).toInt()

    private fun minutes(seconds: Int): String = "${(seconds + 59) / 60}"

    private fun isWhisper(model: String) = model.startsWith("whisper", ignoreCase = true)

    private val WHISPER_MODELS = listOf(AudioTranscriber.MODEL_TURBO, AudioTranscriber.MODEL_LARGE)

    /** "Turbo" or "Large", for the main-screen block and history rows. */
    fun shortLabel(model: String): String = when (model) {
        AudioTranscriber.MODEL_TURBO -> "Turbo"
        AudioTranscriber.MODEL_LARGE -> "Large"
        else -> model.substringAfterLast('/')
    }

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
                m.refusedUntil?.let { put("refusedUntil", it) }
                put("sent", JSONArray(m.sent))
                if (m.open.isNotEmpty()) put("open", JSONArray(m.open))
                if (m.watch.isNotEmpty()) put("watch", JSONArray(m.watch))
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
            if (o.has("refusedUntil")) m.refusedUntil = o.getLong("refusedUntil")
            // State saved before 2.9.0 counted successes only, so those are all it sent.
            val sent = o.optJSONArray("sent")
            if (sent != null) {
                for (i in 0 until sent.length()) m.sent += sent.getLong(i)
            } else {
                m.sent += m.calls
            }
            o.optJSONArray("open")?.let { a -> for (i in 0 until a.length()) m.open += a.getLong(i) }
            o.optJSONArray("watch")?.let { a -> for (i in 0 until a.length()) m.watch += a.getLong(i) }
            out[model] = m
        }
        return out
    }
}
