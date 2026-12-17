package io.github.mds08011.stow

import org.json.JSONArray
import org.json.JSONObject

/**
 * Planning for a recording too long or too large for Groq to take in one request.
 *
 * Such a recording is sent as pieces, one after another, and the transcripts are joined.
 * Two limits make a recording too big, and either is enough:
 *
 * - Size. Groq refuses a file over about 25 MB.
 * - Length. The Free tier allows each model 30 minutes of audio an hour, so one request
 *   longer than that can never pass, however small the file.
 *
 * Each piece is cut where the speaker pauses when a pause can be found near the planned
 * cut, and at the planned cut when one cannot. Every finished piece is written down at
 * once (see [Progress]), so a retry after a rate limit or a lost connection carries on
 * from the first unfinished piece and never pays for a finished one twice.
 *
 * The original recording is not touched by any of this. It stays in the queue until the
 * last piece is transcribed and the joined note is saved.
 *
 * Everything here is plain arithmetic and text so it runs in unit tests. The Android
 * media work is in [AudioSplitter].
 */
object AudioPieces {

    /** A recording longer than this is sent in pieces. */
    const val SPLIT_OVER_SECONDS = 20 * 60

    /** So is one larger than this, whatever its length. */
    const val SPLIT_OVER_BYTES = 20L * 1024 * 1024

    /** No piece is planned longer than this. */
    const val PIECE_MAX_MS = 10 * 60 * 1000L

    /** A piece stops here even when its planned end has not come. */
    const val PIECE_MAX_BYTES = 18L * 1024 * 1024

    /** Halving a refused piece stops here. Below it the trouble is not the size. */
    const val PIECE_MIN_MS = 60 * 1000L

    /** How far each side of a planned cut to look for a pause. */
    const val QUIET_SEARCH_MS = 15_000L

    /** A pause is at least this long. */
    const val QUIET_MIN_RUN_MS = 300L

    /** A pause this close to where the piece starts is no place to cut it. */
    const val MIN_TAIL_MS = 5_000L

    /**
     * A recording whose length the queue does not know is measured once it is this large.
     * At Stow's own bitrate this is about a quarter of an hour.
     */
    const val MEASURE_OVER_BYTES = 4L * 1024 * 1024

    /** Whether a recording has to go in pieces. [durationSeconds] may be 0 for unknown. */
    fun needsSplitting(bytes: Long, durationSeconds: Int): Boolean =
        bytes > SPLIT_OVER_BYTES || durationSeconds > SPLIT_OVER_SECONDS

    /**
     * Where the piece starting at [startMs] should end. What is left is divided evenly,
     * so a 21 minute recording goes as three pieces of 7 and not as 10, 10 and 1.
     */
    fun targetEnd(startMs: Long, totalMs: Long, maxPieceMs: Long): Long {
        val remaining = totalMs - startMs
        if (remaining <= 0) return totalMs
        val limit = maxPieceMs.coerceAtLeast(1)
        if (remaining <= limit) return totalMs
        val pieces = (remaining + limit - 1) / limit
        return startMs + remaining / pieces
    }

    /** How many pieces are still to go from [startMs], the one starting there included. */
    fun piecesLeft(startMs: Long, totalMs: Long, maxPieceMs: Long): Int {
        val remaining = totalMs - startMs
        if (remaining <= 0) return 0
        val limit = maxPieceMs.coerceAtLeast(1)
        return ((remaining + limit - 1) / limit).toInt()
    }

    /**
     * The piece length to try after Groq refused a whole recording as too large: half of
     * it, and never more than [PIECE_MAX_MS]. Null when the recording is too short for
     * halving to be the answer.
     */
    fun pieceMaxAfterRefusal(durationMs: Long): Long? =
        minOf(PIECE_MAX_MS, durationMs / 2).takeIf { it >= PIECE_MIN_MS }

    /**
     * The piece length a run starts with. Normally [PIECE_MAX_MS]. After Groq refused the
     * whole recording it is [forced], half its length. A length halved further by an
     * earlier run is not carried over below half the recording: one run's refusals do
     * not leave every later run sending slivers.
     */
    fun startingPieceMs(saved: Long, forced: Long?, totalMs: Long): Long {
        val floor = pieceMaxAfterRefusal(totalMs) ?: PIECE_MIN_MS
        val wanted = if (forced != null) minOf(saved, forced) else saved
        return wanted.coerceIn(minOf(floor, PIECE_MAX_MS), PIECE_MAX_MS)
    }

    /** The next smaller piece length after Groq refused a piece, or null at the floor. */
    fun halved(maxPieceMs: Long): Long? = (maxPieceMs / 2).takeIf { it >= PIECE_MIN_MS }

    /** How loud the recording is at one moment. [rms] is on any scale, as long as it is one. */
    data class Level(val atMs: Long, val rms: Double)

    /**
     * The middle of the quietest pause in [levels], or null when there is no real pause.
     *
     * A pause is a stretch of at least [minRunMs] that is clearly quieter than the speech
     * around it: under half the middle loudness of the whole stretch searched. Among
     * pauses about as quiet as each other, the one nearest [targetMs] wins.
     */
    fun quietestCut(levels: List<Level>, targetMs: Long, minRunMs: Long = QUIET_MIN_RUN_MS): Long? {
        val sorted = levels.filter { !it.rms.isNaN() }.sortedBy { it.atMs }
        if (sorted.size < 4) return null
        val median = sorted.map { it.rms }.sorted()[sorted.size / 2]

        data class Run(val centreMs: Long, val mean: Double)
        val runs = ArrayList<Run>()
        var end = 0
        var sum = 0.0
        for (start in sorted.indices) {
            if (end < start) {
                end = start
                sum = 0.0
            }
            // Grow the run until it spans a whole pause.
            while (end < sorted.size && sorted[end].atMs - sorted[start].atMs < minRunMs) {
                sum += sorted[end].rms
                end++
            }
            if (end >= sorted.size) break
            val count = end - start
            if (count > 0) {
                runs += Run((sorted[start].atMs + sorted[end].atMs) / 2, sum / count)
            }
            sum -= sorted[start].rms
        }
        if (runs.isEmpty()) return null

        val quietest = runs.minOf { it.mean }
        // Speech all the way through: cutting here is no better than cutting anywhere.
        if (quietest > median * 0.5) return null
        // "About as quiet": within half as much again, or all of them when it is silence.
        val asQuiet = quietest * 1.5 + 1e-9
        return runs.filter { it.mean <= asQuiet }
            .minByOrNull { kotlin.math.abs(it.centreMs - targetMs) }
            ?.centreMs
    }

    /** One transcribed piece. [text] is empty when Groq heard no speech in it. */
    data class Piece(
        val endMs: Long,
        val model: String,
        val text: String,
        val avgLogprob: Double? = null,
        val maxNoSpeechProb: Double? = null,
        val maxCompressionRatio: Double? = null
    )

    /**
     * What has been transcribed of one recording so far. [sourceBytes] and
     * [sourceModified] tie it to that recording: progress kept for some other file under
     * the same name is never used.
     */
    data class Progress(
        val sourceBytes: Long,
        val sourceModified: Long,
        val maxPieceMs: Long = PIECE_MAX_MS,
        val pieces: List<Piece> = emptyList()
    ) {
        /** The next piece starts here. */
        val doneUntilMs: Long get() = pieces.lastOrNull()?.endMs ?: 0L

        fun plus(piece: Piece): Progress = copy(pieces = pieces + piece)
    }

    fun encode(progress: Progress): String = JSONObject().apply {
        put("sourceBytes", progress.sourceBytes)
        put("sourceModified", progress.sourceModified)
        put("maxPieceMs", progress.maxPieceMs)
        put("pieces", JSONArray().apply {
            progress.pieces.forEach { p ->
                put(JSONObject().apply {
                    put("endMs", p.endMs)
                    put("model", p.model)
                    put("text", p.text)
                    p.avgLogprob?.let { put("avgLogprob", it) }
                    p.maxNoSpeechProb?.let { put("maxNoSpeechProb", it) }
                    p.maxCompressionRatio?.let { put("maxCompressionRatio", it) }
                })
            }
        })
    }.toString()

    /**
     * Progress read back, or null when there is none to trust: no file, a file that will
     * not parse, one kept for a different recording, or one whose pieces are out of order.
     */
    fun decode(text: String?, sourceBytes: Long, sourceModified: Long): Progress? {
        if (text.isNullOrBlank()) return null
        return try {
            val root = JSONObject(text)
            if (root.getLong("sourceBytes") != sourceBytes) return null
            if (root.getLong("sourceModified") != sourceModified) return null
            val maxPieceMs = root.optLong("maxPieceMs", PIECE_MAX_MS)
                .coerceIn(PIECE_MIN_MS, PIECE_MAX_MS)
            val array = root.optJSONArray("pieces") ?: JSONArray()
            val pieces = ArrayList<Piece>(array.length())
            var last = 0L
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                val endMs = o.getLong("endMs")
                if (endMs <= last) return null
                last = endMs
                pieces += Piece(
                    endMs = endMs,
                    model = o.optString("model", ""),
                    text = o.optString("text", ""),
                    avgLogprob = o.optDouble("avgLogprob", Double.NaN).takeIf { !it.isNaN() },
                    maxNoSpeechProb = o.optDouble("maxNoSpeechProb", Double.NaN).takeIf { !it.isNaN() },
                    maxCompressionRatio = o.optDouble("maxCompressionRatio", Double.NaN).takeIf { !it.isNaN() }
                )
            }
            Progress(sourceBytes, sourceModified, maxPieceMs, pieces)
        } catch (e: Exception) {
            null
        }
    }

    /**
     * The pieces' transcripts as one note, or empty when no piece had speech in it.
     *
     * A piece Groq heard nothing in leaves a line saying which stretch that was. It may
     * be a real silence. It may also be a stretch that did not survive the cutting, and
     * a note with a hole in it must not read as if it were whole.
     */
    fun joinText(pieces: List<Piece>): String {
        if (pieces.none { it.text.isNotBlank() }) return ""
        val parts = ArrayList<String>(pieces.size)
        var start = 0L
        for (p in pieces) {
            val text = p.text.trim()
            parts += if (text.isNotEmpty()) text else "[No speech heard from ${clock(start)} to ${clock(p.endMs)}]"
            start = p.endMs
        }
        return parts.joinToString(" ")
    }

    /** A position in a recording, as 9:05 or 1:09:05. */
    internal fun clock(ms: Long): String {
        val seconds = (ms / 1000).coerceAtLeast(0)
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return if (h > 0) String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(java.util.Locale.US, "%d:%02d", m, s)
    }

    /**
     * The joined note with the same quality figures a whole recording gets: confidence
     * averaged over the pieces by their length, and the worst piece's silence and
     * repetition figures. Null when no piece had any speech in it.
     */
    fun combined(pieces: List<Piece>): TranscriptionResponse.Parsed? {
        val text = joinText(pieces)
        if (text.isEmpty()) return null
        var weighted = 0.0
        var weight = 0L
        var start = 0L
        for (p in pieces) {
            val length = (p.endMs - start).coerceAtLeast(1)
            start = p.endMs
            if (p.text.isBlank()) continue
            p.avgLogprob?.let {
                weighted += it * length
                weight += length
            }
        }
        val spoken = pieces.filter { it.text.isNotBlank() }
        return TranscriptionResponse.Parsed(
            text = text,
            avgLogprob = if (weight > 0) weighted / weight else null,
            maxNoSpeechProb = spoken.mapNotNull { it.maxNoSpeechProb }.maxOrNull(),
            maxCompressionRatio = spoken.mapNotNull { it.maxCompressionRatio }.maxOrNull()
        )
    }

    /** The model that transcribed the most of the recording, for the note's label. */
    fun mainModel(pieces: List<Piece>, fallback: String): String {
        val byModel = HashMap<String, Long>()
        var start = 0L
        for (p in pieces) {
            val length = (p.endMs - start).coerceAtLeast(1)
            start = p.endMs
            if (p.model.isNotBlank()) byModel[p.model] = (byModel[p.model] ?: 0L) + length
        }
        return byModel.maxByOrNull { it.value }?.key ?: fallback
    }

    /**
     * What to say when a run stops part way: how much is done and kept. Empty before the
     * first piece is done, when there is nothing to add to the reason.
     */
    fun stoppedNote(progress: Progress, totalMs: Long): String {
        val done = progress.pieces.size
        if (done == 0) return ""
        val total = done + piecesLeft(progress.doneUntilMs, totalMs, progress.maxPieceMs)
        return "$done of $total pieces of this recording are transcribed and kept. " +
            "Retry carries on from piece ${done + 1}.\n"
    }
}
