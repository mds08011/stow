package io.github.mds08011.stow

import android.content.Context
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Structured local transcription history.
 * Stored as JSON under app-specific Documents; migrates the legacy plain-text log once.
 *
 * Reads are served from an in-memory cache and writes are serialised onto a background
 * thread, so callers on the UI thread never block on file IO. Both the activity and the
 * recording service run in the same process, so a single cache is authoritative.
 */
object TranscriptionHistory {

    private const val HISTORY_FILE_NAME = "stow_history.json"
    private const val LEGACY_LOG_FILE_NAME = "Stow_Log.txt"

    // Whisper's own decode-failure thresholds (openai/whisper transcribe.py).
    internal const val LOGPROB_LIMIT = -1.0
    internal const val NO_SPEECH_LIMIT = 0.6
    internal const val COMPRESSION_RATIO_LIMIT = 2.4

    @Volatile
    private var cache: List<Entry>? = null

    private val writeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "stow-history-writer")
    }

    data class Entry(
        val id: String,
        val timestampMillis: Long,
        val durationSeconds: Int?,
        val rawText: String,
        val polishedText: String?,
        /** Microphone actually routed to, e.g. "Phone mic". Null for entries predating v2.6. */
        val routeLabel: String? = null,
        /** Capture sample rate requested for this recording, in Hz. */
        val routeSampleRate: Int? = null,
        /** Decoding statistics from verbose_json; null for entries predating v2.6. */
        val avgLogprob: Double? = null,
        val maxNoSpeechProb: Double? = null,
        val maxCompressionRatio: Double? = null,
        /**
         * The recording this note came from, retained for a while so a bad transcription
         * can be re-run or shared. The file may be gone — check before offering it.
         */
        val audioPath: String? = null,
        /**
         * The Whisper model that produced [rawText]. Null for entries predating 2.8.8,
         * all of which were turbo, and for text that never came from a recording.
         */
        val model: String? = null,
        /**
         * Stable watch-originated note ID used to deduplicate replays across crashes
         * and across Bluetooth + standalone LTE sync paths. Null for phone notes.
         */
        val sourceNoteId: String? = null
    ) {

        /** "Whisper turbo" or "Whisper large", or null when not recorded. */
        fun modelLabel(): String? = model?.takeIf { it.isNotBlank() }?.let { GroqUsage.label(it) }

        /**
         * A short reason this transcription is probably unreliable, or null.
         *
         * Thresholds are the ones OpenAI's own Whisper implementation uses to decide a decode
         * has failed (`logprob_threshold`, `no_speech_threshold`, `compression_ratio_threshold`
         * in `transcribe.py`). They are a starting point and will want tuning against real
         * recordings. Checked worst-symptom-first.
         */
        fun qualityWarning(): String? = when {
            maxCompressionRatio != null && maxCompressionRatio > COMPRESSION_RATIO_LIMIT ->
                "repetitive output"
            maxNoSpeechProb != null && maxNoSpeechProb > NO_SPEECH_LIMIT ->
                "mostly silence or noise"
            avgLogprob != null && avgLogprob < LOGPROB_LIMIT ->
                "low confidence"
            else -> null
        }


        /** "Phone mic · 16 kHz", or null when the route was never recorded. */
        fun formattedRoute(): String? {
            val label = routeLabel?.takeIf { it.isNotBlank() }
            val rate = routeSampleRate?.takeIf { it > 0 }?.let { "${it / 1000} kHz" }
            return when {
                label != null && rate != null -> "$label · $rate"
                label != null -> label
                rate != null -> "Unknown mic · $rate"
                else -> null
            }
        }

        fun displayText(): String {
            return polishedText?.takeIf { it.isNotBlank() } ?: rawText
        }

        fun preview(maxLen: Int = 80): String {
            val text = displayText().replace('\n', ' ').trim()
            return if (text.length <= maxLen) text else text.take(maxLen).trimEnd() + "…"
        }

        fun formattedTimestamp(): String {
            return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                .format(Date(timestampMillis))
        }

        fun formattedDuration(): String? {
            val secs = durationSeconds ?: return null
            if (secs < 0) return null
            val m = secs / 60
            val s = secs % 60
            return if (m > 0) "${m}m ${s}s" else "${s}s"
        }

        fun toExportBlock(): String {
            val sb = StringBuilder()
            sb.append("--- ").append(formattedTimestamp())
            formattedDuration()?.let { sb.append(" · ").append(it) }
            if (!polishedText.isNullOrBlank()) {
                sb.append(" (polished)")
            }
            sb.append(" ---\n")
            formattedRoute()?.let { sb.append("[Mic] ").append(it).append("\n") }
            modelLabel()?.let { sb.append("[Model] ").append(it).append("\n") }
            sb.append(displayText().trim()).append("\n")
            if (!polishedText.isNullOrBlank() && polishedText != rawText) {
                sb.append("\n[Raw]\n").append(rawText.trim()).append("\n")
            }
            return sb.toString()
        }
    }

    // add, update and delete each read the list, change it and write it back. They are
    // synchronized as a whole because the service adds from a network thread while the
    // screen updates from the main thread, and an unguarded overlap drops one of the two.
    @Synchronized
    fun add(
        context: Context,
        rawText: String,
        polishedText: String? = null,
        durationSeconds: Int? = null,
        timestampMillis: Long = System.currentTimeMillis(),
        routeLabel: String? = null,
        routeSampleRate: Int? = null,
        avgLogprob: Double? = null,
        maxNoSpeechProb: Double? = null,
        maxCompressionRatio: Double? = null,
        audioPath: String? = null,
        model: String? = null,
        sourceNoteId: String? = null
    ): Entry? {
        val raw = rawText.trim()
        if (raw.isBlank()) return null
        val polished = polishedText?.trim()?.takeIf { it.isNotEmpty() }
        val cleanSourceNoteId = sourceNoteId?.trim()?.takeIf { it.isNotEmpty() }
        val candidate = Entry(
            id = UUID.randomUUID().toString(),
            timestampMillis = timestampMillis,
            durationSeconds = durationSeconds,
            rawText = raw,
            polishedText = polished,
            routeLabel = routeLabel?.takeIf { it.isNotBlank() },
            routeSampleRate = routeSampleRate?.takeIf { it > 0 },
            avgLogprob = avgLogprob,
            maxNoSpeechProb = maxNoSpeechProb,
            maxCompressionRatio = maxCompressionRatio,
            audioPath = audioPath?.takeIf { it.isNotBlank() },
            model = model?.takeIf { it.isNotBlank() },
            sourceNoteId = cleanSourceNoteId
        )
        val existingEntries = loadEntries(context)
        val (updatedEntries, resultEntry, inserted) = addOrReuseEntry(existingEntries, candidate)
        if (inserted || !lastWriteSucceeded) {
            saveEntries(context, updatedEntries)
        }
        return resultEntry
    }

    internal data class AddOrReuseResult(
        val entries: List<Entry>,
        val entry: Entry,
        val inserted: Boolean
    )

    /**
     * Pure dedup helper exposed for unit tests: when [candidate] carries a [Entry.sourceNoteId]
     * that is already present in [entries], returns the existing entry without inserting a duplicate.
     */
    internal fun addOrReuseEntry(entries: List<Entry>, candidate: Entry): AddOrReuseResult {
        val noteId = candidate.sourceNoteId?.takeIf { it.isNotBlank() }
        if (noteId != null) {
            val existing = entries.firstOrNull { it.sourceNoteId == noteId }
            if (existing != null) {
                return AddOrReuseResult(entries, existing, inserted = false)
            }
        }
        val next = ArrayList<Entry>(entries.size + 1)
        next.add(candidate)
        next.addAll(entries)
        return AddOrReuseResult(next, candidate, inserted = true)
    }

    @Synchronized
    fun update(context: Context, entry: Entry): Boolean {
        val entries = loadEntries(context).toMutableList()
        val index = entries.indexOfFirst { it.id == entry.id }
        if (index < 0) return false
        entries[index] = entry
        saveEntries(context, entries)
        return true
    }

    @Synchronized
    fun delete(context: Context, id: String): Boolean {
        val entries = loadEntries(context).toMutableList()
        val removed = entries.removeAll { it.id == id }
        if (removed) {
            saveEntries(context, entries)
        }
        return removed
    }

    fun getAll(context: Context): List<Entry> = loadEntries(context)

    fun getById(context: Context, id: String): Entry? =
        loadEntries(context).firstOrNull { it.id == id }

    fun getBySourceNoteId(context: Context, sourceNoteId: String): Entry? {
        val clean = sourceNoteId.trim()
        if (clean.isEmpty()) return null
        return loadEntries(context).firstOrNull { it.sourceNoteId == clean }
    }

    fun search(context: Context, query: String): List<Entry> =
        filterEntries(loadEntries(context), query)

    /** Exposed for tests: the matching rule behind [search]. */
    internal fun filterEntries(entries: List<Entry>, query: String): List<Entry> {
        val q = query.trim()
        if (q.isEmpty()) return entries
        val lower = q.lowercase(Locale.getDefault())
        return entries.filter { entry ->
            entry.rawText.lowercase(Locale.getDefault()).contains(lower) ||
                (entry.polishedText?.lowercase(Locale.getDefault())?.contains(lower) == true) ||
                entry.formattedTimestamp().contains(q)
        }
    }

    fun exportAll(context: Context): String {
        val entries = loadEntries(context)
        if (entries.isEmpty()) return "No recording history found."
        return entries.joinToString("\n") { it.toExportBlock() }
    }

    fun exportOne(entry: Entry): String = entry.toExportBlock()

    /** @deprecated Prefer [add] with structured fields. Kept for callers during migration. */
    fun append(context: Context, text: String, polished: Boolean = false) {
        if (polished) {
            // Legacy polished-only lines: store as polished with same raw for completeness.
            add(context, rawText = text, polishedText = text, durationSeconds = null)
        } else {
            add(context, rawText = text, polishedText = null, durationSeconds = null)
        }
    }

    fun readAll(context: Context): String = exportAll(context)

    private fun historyFile(context: Context): File {
        val documentsDir = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
        if (documentsDir != null && !documentsDir.exists()) {
            documentsDir.mkdirs()
        }
        return File(documentsDir, HISTORY_FILE_NAME)
    }

    private fun legacyLogFile(context: Context): File {
        val documentsDir = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
        return File(documentsDir, LEGACY_LOG_FILE_NAME)
    }

    @Synchronized
    private fun loadEntries(context: Context): List<Entry> {
        cache?.let { return it }
        val loaded = try {
            val file = historyFile(context)
            if (file.exists()) {
                parseJson(file.readText())
            } else {
                val migrated = migrateLegacyLog(context)
                if (migrated.isNotEmpty()) {
                    cache = migrated
                    saveEntries(context, migrated)
                }
                migrated
            }
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
        cache = loaded
        return loaded
    }

    @Volatile
    private var lastWriteSucceeded: Boolean = true

    @Synchronized
    private fun saveEntries(context: Context, entries: List<Entry>) {
        cache = entries
        // Resolve the file on the calling thread (it needs the Context), serialise and write
        // on the writer thread so the UI never blocks on a full rewrite.
        val file = try {
            historyFile(context)
        } catch (e: Exception) {
            e.printStackTrace()
            lastWriteSucceeded = false
            return
        }
        val snapshot = entries.toList()
        writeExecutor.execute {
            try {
                writeAtomically(file, serializeEntries(snapshot))
                lastWriteSucceeded = true
            } catch (e: Exception) {
                lastWriteSucceeded = false
                e.printStackTrace()
            }
        }
    }

    /**
     * Waits for any queued history writes to finish on disk. Call from a background thread
     * before a service stops itself, so the process is not reclaimed mid-flush.
     * Returns true only when the disk write completed without error or timeout.
     */
    fun flush(timeoutMillis: Long = 5_000L): Boolean {
        return try {
            writeExecutor.submit {}.get(timeoutMillis, TimeUnit.MILLISECONDS)
            lastWriteSucceeded
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    /**
     * Writes via a sibling temp file and renames over [file], so a process kill mid-write
     * never leaves stow_history.json truncated. Exposed for unit tests.
     */
    internal fun writeAtomically(file: File, content: String) {
        file.parentFile?.let { if (!it.exists()) it.mkdirs() }
        val tmp = File(file.parentFile, "${file.name}.tmp")
        try {
            tmp.writeText(content)
            if (!tmp.renameTo(file)) {
                // Rare fallback if the filesystem refuses an overwrite rename.
                file.writeText(content)
                tmp.delete()
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    /** Exposed for tests: the exact JSON written to disk. */
    internal fun serializeEntries(entries: List<Entry>): String {
        val array = JSONArray()
        for (entry in entries) {
            array.put(entryToJson(entry))
        }
        return array.toString(2)
    }

    /** Absent keys and NaN both mean "not measured", never 0.0. */
    private fun optDoubleOrNull(obj: JSONObject, key: String): Double? {
        if (obj.isNull(key)) return null
        val value = obj.optDouble(key, Double.NaN)
        return if (value.isNaN()) null else value
    }

    private fun entryToJson(entry: Entry): JSONObject {
        return JSONObject().apply {
            put("id", entry.id)
            put("timestampMillis", entry.timestampMillis)
            if (entry.durationSeconds != null) {
                put("durationSeconds", entry.durationSeconds)
            } else {
                put("durationSeconds", JSONObject.NULL)
            }
            put("rawText", entry.rawText)
            if (entry.polishedText != null) {
                put("polishedText", entry.polishedText)
            } else {
                put("polishedText", JSONObject.NULL)
            }
            // Written only when known, so entries predating route capture stay compact.
            entry.routeLabel?.let { put("routeLabel", it) }
            entry.routeSampleRate?.let { put("routeSampleRate", it) }
            entry.avgLogprob?.let { put("avgLogprob", it) }
            entry.maxNoSpeechProb?.let { put("maxNoSpeechProb", it) }
            entry.maxCompressionRatio?.let { put("maxCompressionRatio", it) }
            entry.audioPath?.let { put("audioPath", it) }
            entry.model?.let { put("model", it) }
            entry.sourceNoteId?.let { put("sourceNoteId", it) }
        }
    }

    internal fun parseJson(json: String): List<Entry> {
        if (json.isBlank()) return emptyList()
        val array = JSONArray(json)
        val list = ArrayList<Entry>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            val duration = if (obj.isNull("durationSeconds")) null else obj.optInt("durationSeconds")
            // isNull() already covers both a missing key and an explicit null, so the
            // single-argument optString is enough — passing a null fallback made Kotlin
            // infer Nothing? for the parameter.
            val polished = if (obj.isNull("polishedText")) null else obj.optString("polishedText")
            // Absent in entries written before route capture existed; null is correct there.
            val routeLabel = if (obj.isNull("routeLabel")) null else obj.optString("routeLabel")
            val routeRate = if (obj.isNull("routeSampleRate")) null else obj.optInt("routeSampleRate")
            list.add(
                Entry(
                    id = obj.getString("id"),
                    timestampMillis = obj.getLong("timestampMillis"),
                    durationSeconds = duration,
                    rawText = obj.getString("rawText"),
                    polishedText = polished?.takeIf { it.isNotBlank() },
                    routeLabel = routeLabel?.takeIf { it.isNotBlank() },
                    routeSampleRate = routeRate?.takeIf { it > 0 },
                    avgLogprob = optDoubleOrNull(obj, "avgLogprob"),
                    maxNoSpeechProb = optDoubleOrNull(obj, "maxNoSpeechProb"),
                    maxCompressionRatio = optDoubleOrNull(obj, "maxCompressionRatio"),
                    audioPath = if (obj.isNull("audioPath")) {
                        null
                    } else {
                        obj.optString("audioPath").takeIf { it.isNotBlank() }
                    },
                    model = if (obj.isNull("model")) null else obj.optString("model").takeIf { it.isNotBlank() },
                    sourceNoteId = if (obj.isNull("sourceNoteId")) null else obj.optString("sourceNoteId").takeIf { it.isNotBlank() }
                )
            )
        }
        return list
    }

    private fun migrateLegacyLog(context: Context): List<Entry> {
        val logFile = legacyLogFile(context)
        if (!logFile.exists()) return emptyList()
        return try {
            parseLegacyLog(logFile.readText())
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }

    /** Exposed for tests: parses the pre-JSON plain-text log format. */
    internal fun parseLegacyLog(content: String): List<Entry> {
        return try {
            if (content.isBlank()) return emptyList()

            val headerRegex = Regex("""^---\s*(\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2})(?:\s*\((polished)\))?\s*---\s*$""")
            val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
            val entries = mutableListOf<Entry>()
            var currentTs = System.currentTimeMillis()
            var currentPolished = false
            val body = StringBuilder()

            fun flush() {
                val text = body.toString().trim()
                if (text.isNotEmpty()) {
                    entries.add(
                        Entry(
                            id = UUID.randomUUID().toString(),
                            timestampMillis = currentTs,
                            durationSeconds = null,
                            rawText = text,
                            polishedText = if (currentPolished) text else null
                        )
                    )
                }
                body.clear()
            }

            for (line in content.lines()) {
                val match = headerRegex.matchEntire(line.trim())
                if (match != null) {
                    flush()
                    currentTs = try {
                        dateFormat.parse(match.groupValues[1])?.time ?: System.currentTimeMillis()
                    } catch (_: Exception) {
                        System.currentTimeMillis()
                    }
                    currentPolished = match.groupValues.getOrNull(2) == "polished"
                } else {
                    if (body.isNotEmpty()) body.append('\n')
                    body.append(line)
                }
            }
            flush()

            // Newest first to match new storage order
            entries.sortedByDescending { it.timestampMillis }
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }
}
