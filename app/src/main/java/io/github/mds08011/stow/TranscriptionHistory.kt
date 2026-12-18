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

    /** The file as it was before the last write. One copy, replaced on every write. */
    private const val BACKUP_SUFFIX = ".bak"

    /** A history file that could not be read is kept under this name, never written over. */
    private const val SET_ASIDE_PREFIX = "stow_history.unreadable-"
    private const val MAX_SET_ASIDE = 3

    private const val BACKUP_FORMAT = "stow-backup"
    private const val BACKUP_VERSION = 1

    // Whisper's own decode-failure thresholds (openai/whisper transcribe.py).
    internal const val LOGPROB_LIMIT = -1.0
    internal const val NO_SPEECH_LIMIT = 0.6
    internal const val COMPRESSION_RATIO_LIMIT = 2.4

    @Volatile
    private var cache: List<Entry>? = null

    /**
     * The history file exists but could not be read, and no copy of it could be set aside.
     * While this holds, nothing is written over it: new notes stay in memory, [flush]
     * reports failure, and every save tries the file again.
     */
    @Volatile
    private var diskUntrusted: Boolean = false

    private const val NOTICE_PREFS = "StowHistoryNotice"
    private const val KEY_NOTICE = "load_notice"

    /**
     * What a load had to do to a file it could not read, for the screen to say once,
     * cleared by reading it. Null when History loaded cleanly. Kept in preferences and
     * not in memory: the load that finds the trouble may run in the service with the
     * screen closed, and the process may be gone before the screen is next opened.
     */
    fun consumeLoadNotice(context: Context): String? {
        val prefs = context.getSharedPreferences(NOTICE_PREFS, Context.MODE_PRIVATE)
        val notice = prefs.getString(KEY_NOTICE, null)?.takeIf { it.isNotBlank() } ?: return null
        prefs.edit().remove(KEY_NOTICE).apply()
        return notice
    }

    private fun postLoadNotice(context: Context, notice: String) {
        try {
            context.getSharedPreferences(NOTICE_PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_NOTICE, notice).apply()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private val writeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "stow-history-writer")
    }

    /**
     * The text of the line that marks a recording with nothing in it. The recording left
     * the Retry queue without a transcript, and this says where it went.
     */
    const val NOTHING_RECORDED_TEXT = "No speech recorded"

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

    /** Null while app storage is not there, as it can be before the phone is unlocked. */
    private fun historyFile(context: Context): File? {
        val documentsDir = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: return null
        if (!documentsDir.exists()) {
            documentsDir.mkdirs()
        }
        return File(documentsDir, HISTORY_FILE_NAME)
    }

    private fun legacyLogFile(context: Context): File? {
        val documentsDir = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: return null
        return File(documentsDir, LEGACY_LOG_FILE_NAME)
    }

    @Synchronized
    private fun loadEntries(context: Context): List<Entry> {
        cache?.let { return it }
        val file = try {
            historyFile(context)
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
        if (file == null) {
            // Not "no history": storage could not be reached, so whatever is on it stays.
            diskUntrusted = true
            cache = emptyList()
            return emptyList()
        }
        val disk = loadFromDisk(file)
        diskUntrusted = !disk.safeToOverwrite
        disk.notice?.let { postLoadNotice(context, it) }
        if (disk.fileExisted) {
            cache = disk.entries
            // Entries were left out and the whole file is kept aside. Write the readable
            // ones back now, so the next start does not find the same bad entry and set
            // the same file aside again.
            if (disk.needsRewrite) saveEntries(context, disk.entries)
            return disk.entries
        }
        val migrated = try {
            migrateLegacyLog(context)
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
        cache = migrated
        if (migrated.isNotEmpty()) saveEntries(context, migrated)
        return migrated
    }

    /** What [loadFromDisk] found. Exposed for unit tests. */
    internal data class DiskLoad(
        val entries: List<Entry>,
        /**
         * False when the file exists, could not be read in full, and could not be set
         * aside either. Writing then would destroy the only copy.
         */
        val safeToOverwrite: Boolean,
        /** A history file, or the copy a write leaves behind, was there to read. */
        val fileExisted: Boolean,
        /** Plain words for the screen when something was set aside or left out. */
        val notice: String?,
        /** The file on disk still holds an entry that will not parse, and is kept aside. */
        val needsRewrite: Boolean = false
    )

    internal fun backupFile(file: File): File = File(file.parentFile, file.name + BACKUP_SUFFIX)

    private fun tempFile(file: File): File = File(file.parentFile, "${file.name}.tmp")

    /**
     * Reads the history file without ever treating a read failure as "no history".
     *
     * Until 2.9.0 a file that failed to read or parse once loaded as an empty list, and
     * the next note was then written over it. Now a file that cannot be read in full is
     * kept as it is under another name before anything else happens. One entry that will
     * not parse is left out and the rest are kept. A file that will not parse at all
     * falls back to the copy the last write left behind.
     */
    internal fun loadFromDisk(file: File, now: Long = System.currentTimeMillis()): DiskLoad {
        val backup = backupFile(file)
        if (!file.exists()) {
            // A write renames the old file to the backup, then the new one into place.
            // A kill between the two leaves the new one complete under its temp name.
            for (candidate in listOf(tempFile(file), backup)) {
                val found = readWhole(candidate) ?: continue
                return DiskLoad(found, safeToOverwrite = true, fileExisted = true, notice = null)
            }
            return DiskLoad(emptyList(), safeToOverwrite = true, fileExisted = false, notice = null)
        }

        val text = try {
            file.readText()
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
        // Stow never writes a blank file, so a blank one was cut short by something else.
        val parsed = text?.takeIf { it.isNotBlank() }?.let {
            try {
                parseJsonTolerant(it)
            } catch (e: Exception) {
                e.printStackTrace()
                null
            }
        }
        if (parsed != null && parsed.skipped == 0) {
            return DiskLoad(parsed.entries, safeToOverwrite = true, fileExisted = true, notice = null)
        }

        if (parsed != null) {
            // Most of it reads. Keep a copy of the whole file, carry on with what parsed.
            val kept = setAside(file, now, move = false)
            val left = if (parsed.skipped == 1) "1 note" else "${parsed.skipped} notes"
            val notice = if (kept != null) {
                "History: $left could not be read and ${if (parsed.skipped == 1) "was" else "were"} left out. " +
                    "The file as it was is kept as ${kept.name}."
            } else {
                "History: $left could not be read. Stow could not keep a copy of the file, " +
                    "so new notes are not being saved to History yet."
            }
            return DiskLoad(
                entries = parsed.entries,
                safeToOverwrite = kept != null,
                fileExisted = true,
                notice = notice,
                needsRewrite = kept != null
            )
        }

        val kept = setAside(file, now, move = true)
        val fromBackup = readWhole(backup)
        val notice = when {
            kept == null ->
                "History could not be read, and Stow could not set the file aside. " +
                    "New notes are not being saved to History yet."
            fromBackup != null ->
                "History could not be read. The file is kept as ${kept.name}, and History " +
                    "is back to its last good copy, which may be missing the newest note."
            else ->
                "History could not be read. The file is kept as ${kept.name}, and History starts empty."
        }
        return DiskLoad(
            entries = fromBackup ?: emptyList(),
            safeToOverwrite = kept != null,
            fileExisted = true,
            notice = notice
        )
    }

    /** The entries of a file that reads and parses in full, or null. */
    private fun readWhole(file: File): List<Entry>? {
        if (!file.exists()) return null
        return try {
            val text = file.readText()
            if (text.isBlank()) return null
            parseJsonTolerant(text).takeIf { it.skipped == 0 }?.entries
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Keeps [file] exactly as it is under a dated name beside it, by rename when [move]
     * and by copy otherwise. Returns the kept file, or null when neither worked. Only the
     * newest [MAX_SET_ASIDE] are kept, so a file that keeps failing cannot fill storage.
     */
    private fun setAside(file: File, now: Long, move: Boolean): File? {
        val dir = file.parentFile ?: return null
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(now))
        var target = File(dir, "$SET_ASIDE_PREFIX$stamp.json")
        var n = 2
        while (target.exists()) {
            target = File(dir, "$SET_ASIDE_PREFIX$stamp-$n.json")
            n++
        }
        val done = try {
            if (move && file.renameTo(target)) {
                true
            } else {
                file.copyTo(target, overwrite = false)
                true
            }
        } catch (e: Exception) {
            e.printStackTrace()
            target.delete()
            false
        }
        if (!done) return null
        try {
            // By name: the name carries the time it was set aside. A renamed file keeps
            // the modified time of its last write, which says nothing about that.
            dir.listFiles { f -> f.name.startsWith(SET_ASIDE_PREFIX) }
                ?.sortedByDescending { it.name }
                ?.drop(MAX_SET_ASIDE)
                ?.forEach { if (it != target) it.delete() }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return target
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
            null
        }
        if (file == null) {
            lastWriteSucceeded = false
            return
        }
        var toWrite = entries
        if (diskUntrusted) {
            // The file could not be read earlier. Try again before every write, and write
            // only once it reads or has been set aside, with what it held merged back in.
            val again = loadFromDisk(file)
            if (!again.safeToOverwrite) {
                lastWriteSucceeded = false
                return
            }
            diskUntrusted = false
            again.notice?.let { postLoadNotice(context, it) }
            toWrite = mergeEntries(entries, again.entries).entries
            cache = toWrite
        }
        val snapshot = toWrite.toList()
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
     * Writes via a sibling temp file and renames it into place, so a process kill mid-write
     * never leaves stow_history.json truncated. The file being replaced is kept as the one
     * previous copy, `stow_history.json.bak`, which [loadFromDisk] falls back to.
     * Exposed for unit tests.
     */
    internal fun writeAtomically(file: File, content: String) {
        file.parentFile?.let { if (!it.exists()) it.mkdirs() }
        val tmp = tempFile(file)
        try {
            // Synced to storage before either rename, so a power cut cannot leave the
            // new name pointing at a file whose contents never reached the disk.
            java.io.FileOutputStream(tmp).use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            // A blank file is never worth keeping over a good earlier copy.
            if (file.exists() && file.length() > 0L) {
                val backup = backupFile(file)
                if (!file.renameTo(backup)) {
                    try {
                        file.copyTo(backup, overwrite = true)
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
            }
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

    /** Strict: one entry that will not parse fails the lot. Loading uses [parseJsonTolerant]. */
    internal fun parseJson(json: String): List<Entry> {
        if (json.isBlank()) return emptyList()
        val array = JSONArray(json)
        val list = ArrayList<Entry>(array.length())
        for (i in 0 until array.length()) {
            list.add(entryFromJson(array.getJSONObject(i)))
        }
        return list
    }

    internal data class TolerantParse(val entries: List<Entry>, val skipped: Int)

    /**
     * Reads every entry it can and counts the ones it cannot. Throws only when the text
     * is not a JSON array at all.
     */
    internal fun parseJsonTolerant(json: String): TolerantParse {
        if (json.isBlank()) return TolerantParse(emptyList(), 0)
        return parseArrayTolerant(JSONArray(json))
    }

    private fun parseArrayTolerant(array: JSONArray): TolerantParse {
        val list = ArrayList<Entry>(array.length())
        var skipped = 0
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i)
            val entry = try {
                obj?.let { entryFromJson(it) }
            } catch (e: Exception) {
                null
            }
            if (entry == null || entry.id.isBlank()) skipped++ else list.add(entry)
        }
        return TolerantParse(list, skipped)
    }

    private fun entryFromJson(obj: JSONObject): Entry {
        val duration = if (obj.isNull("durationSeconds")) null else obj.optInt("durationSeconds")
        // isNull() already covers both a missing key and an explicit null, so the
        // single-argument optString is enough — passing a null fallback made Kotlin
        // infer Nothing? for the parameter.
        val polished = if (obj.isNull("polishedText")) null else obj.optString("polishedText")
        // Absent in entries written before route capture existed; null is correct there.
        val routeLabel = if (obj.isNull("routeLabel")) null else obj.optString("routeLabel")
        val routeRate = if (obj.isNull("routeSampleRate")) null else obj.optInt("routeSampleRate")
        return Entry(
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
    }

    // region Backup and import

    /** What an import did, for the screen to report. */
    data class ImportResult(
        val added: Int,
        val alreadyHere: Int,
        val unreadable: Int,
        /** Jargon carried in the backup, or null. The caller decides whether to use it. */
        val jargon: String?,
        /** Custom presets carried in the backup, as `id`, `name`, `prompt` objects. */
        val customPresets: JSONArray?
    )

    internal data class MergeResult(val entries: List<Entry>, val added: Int, val alreadyHere: Int)

    /**
     * [existing] plus every entry of [incoming] it does not already hold, newest first.
     * An entry is already held when its id matches, or when it came from the same watch
     * note. What is already here is never changed by a merge.
     */
    internal fun mergeEntries(existing: List<Entry>, incoming: List<Entry>): MergeResult {
        val ids = existing.mapTo(HashSet()) { it.id }
        val noteIds = existing.mapNotNullTo(HashSet()) { it.sourceNoteId }
        val merged = ArrayList<Entry>(existing.size + incoming.size)
        merged.addAll(existing)
        var added = 0
        var alreadyHere = 0
        for (entry in incoming) {
            val known = entry.id in ids || (entry.sourceNoteId != null && entry.sourceNoteId in noteIds)
            if (known) {
                alreadyHere++
                continue
            }
            ids.add(entry.id)
            entry.sourceNoteId?.let { noteIds.add(it) }
            merged.add(entry)
            added++
        }
        // Stable, so notes sharing a timestamp keep the order they were in.
        return MergeResult(merged.sortedByDescending { it.timestampMillis }, added, alreadyHere)
    }

    /**
     * Every note as one JSON document that [importBackup] reads back, with jargon and
     * custom presets when given. It never carries an API key or a token.
     */
    fun exportBackup(
        context: Context,
        appVersion: String,
        jargon: String?,
        customPresets: JSONArray?,
        now: Long = System.currentTimeMillis()
    ): String = buildBackup(loadEntries(context), appVersion, jargon, customPresets, now)

    internal fun buildBackup(
        entries: List<Entry>,
        appVersion: String,
        jargon: String?,
        customPresets: JSONArray?,
        now: Long
    ): String {
        val array = JSONArray()
        for (entry in entries) array.put(entryToJson(entry))
        return JSONObject().apply {
            put("format", BACKUP_FORMAT)
            put("version", BACKUP_VERSION)
            put("exportedAtMillis", now)
            put("app", appVersion)
            put("entries", array)
            jargon?.takeIf { it.isNotBlank() }?.let { put("jargon", it) }
            customPresets?.takeIf { it.length() > 0 }?.let { put("customPresets", it) }
        }.toString(2)
    }

    internal data class ParsedBackup(
        val entries: List<Entry>,
        val unreadable: Int,
        val jargon: String?,
        val customPresets: JSONArray?
    )

    /**
     * Reads a backup made by [exportBackup], or a bare `stow_history.json`, such as a
     * file that was set aside. Throws [IllegalArgumentException] for anything else.
     */
    internal fun parseBackup(text: String): ParsedBackup {
        val trimmed = text.trim()
        if (trimmed.startsWith("[")) {
            val parsed = try {
                parseJsonTolerant(trimmed)
            } catch (e: Exception) {
                throw IllegalArgumentException("This file is not a Stow backup.")
            }
            return ParsedBackup(parsed.entries, parsed.skipped, null, null)
        }
        val root = try {
            JSONObject(trimmed)
        } catch (e: Exception) {
            throw IllegalArgumentException("This file is not a Stow backup.")
        }
        if (root.optString("format") != BACKUP_FORMAT) {
            throw IllegalArgumentException("This file is not a Stow backup.")
        }
        if (root.optInt("version", 0) > BACKUP_VERSION) {
            throw IllegalArgumentException("This backup was made by a newer Stow. Update Stow, then import it.")
        }
        val parsed = parseArrayTolerant(root.optJSONArray("entries") ?: JSONArray())
        return ParsedBackup(
            entries = parsed.entries,
            unreadable = parsed.skipped,
            jargon = if (root.isNull("jargon")) null else root.optString("jargon").takeIf { it.isNotBlank() },
            customPresets = root.optJSONArray("customPresets")
        )
    }

    /**
     * Adds the notes in [text] that History does not already hold and changes nothing
     * that is here. An imported note points at a recording only if that file is on this
     * phone, which it is not when the backup came from another install.
     */
    @Synchronized
    fun importBackup(context: Context, text: String): ImportResult {
        val backup = parseBackup(text)
        val incoming = backup.entries.map { entry ->
            val path = entry.audioPath
            if (path != null && !File(path).exists()) entry.copy(audioPath = null) else entry
        }
        val merged = mergeEntries(loadEntries(context), incoming)
        if (merged.added > 0) saveEntries(context, merged.entries)
        return ImportResult(merged.added, merged.alreadyHere, backup.unreadable, backup.jargon, backup.customPresets)
    }

    // endregion

    private fun migrateLegacyLog(context: Context): List<Entry> {
        val logFile = legacyLogFile(context) ?: return emptyList()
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
