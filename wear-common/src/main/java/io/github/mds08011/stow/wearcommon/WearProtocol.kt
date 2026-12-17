package io.github.mds08011.stow.wearcommon

import org.json.JSONObject
import java.nio.charset.StandardCharsets

/**
 * Shared wire contract between the Wear OS companion (:wear) and Phone Stow (:app).
 *
 * - Audio (watch -> phone when paired): ChannelClient on [AUDIO_CHANNEL_PREFIX]
 * - Config (phone -> watch for standalone LTE): DataClient on [CONFIG_DATA_PATH]
 * - Standalone transcript (watch -> phone for History sync): MessageClient on [TRANSCRIPT_MESSAGE_PATH]
 * - Status replies (phone -> watch): MessageClient on [STATUS_MESSAGE_PATH]
 */
object WearProtocol {

    /** Advertised by :app in res/values/wear.xml so :wear finds a phone with Stow installed. */
    const val CAPABILITY_PHONE_RECEIVER = "stow_phone_receiver"

    /** ChannelClient path prefix: /stow/v1/audio/<noteId>/<durationSeconds> */
    const val AUDIO_CHANNEL_PREFIX = "/stow/v1/audio/"

    /** MessageClient path for phone -> watch status updates. */
    const val STATUS_MESSAGE_PATH = "/stow/v1/status"

    /** DataClient path for phone -> watch Groq key, Jargon Dictionary, and optional Vikunja sync. */
    const val CONFIG_DATA_PATH = "/stow/v1/config"
    const val CONFIG_KEY_API_KEY = "api_key"
    const val CONFIG_KEY_JARGON = "api_jargon"
    const val CONFIG_KEY_UPDATED_AT = "updated_at"
    const val CONFIG_KEY_VIKUNJA_URL = "vikunja_url"
    const val CONFIG_KEY_VIKUNJA_TOKEN = "vikunja_token"
    const val CONFIG_KEY_VIKUNJA_PROJECT_ID = "vikunja_project_id"

    /** Optional note capture targets for watch dictations. */
    const val TARGET_NOTE = "note"
    const val TARGET_TASK = "task"

    /** MessageClient path for watch -> phone standalone transcript History sync (<= 90 KB). */
    const val TRANSCRIPT_MESSAGE_PATH = "/stow/v1/transcript"

    /** ChannelClient path prefix for oversized standalone transcripts (> 90 KB). */
    const val TRANSCRIPT_CHANNEL_PREFIX = "/stow/v1/transcript-stream/"

    /** Conservative cap below Play Services MessageClient's 100 KB payload limit. */
    const val MAX_MESSAGE_BYTES = 90_000

    /** Route labels recorded in Phone Stow's History for watch-originated notes. */
    const val WATCH_ROUTE_LABEL = "Watch mic"
    const val WATCH_STANDALONE_ROUTE_LABEL = "Watch mic (LTE/Wi-Fi)"

    /** Same 16 kHz mono AAC capture parameters used on the phone. */
    const val CAPTURE_SAMPLE_RATE = 16000
    const val CAPTURE_BIT_RATE = 32000

    const val STATUS_RECEIVED = "received"
    const val STATUS_TRANSCRIBING = "transcribing"
    const val STATUS_DONE = "done"
    const val STATUS_QUEUED = "queued"
    const val STATUS_SYNCED = "synced"
    const val STATUS_ERROR = "error"

    private const val MAX_DETAIL_CHARS = 160
    private val SAFE_ID_CHARS = Regex("[^A-Za-z0-9_-]")

    data class AudioChannelMeta(
        val noteId: String,
        val durationSeconds: Int,
        val target: String = TARGET_NOTE,
        val expectedBytes: Long = 0L,
        val recordedAtMillis: Long = 0L
    )

    data class WatchStatus(
        val noteId: String,
        val state: String,
        val detail: String = ""
    )

    data class CompletedTranscript(
        val noteId: String,
        val rawText: String,
        val durationSeconds: Int,
        val timestampMillis: Long,
        val model: String,
        val avgLogprob: Double? = null,
        val maxNoSpeechProb: Double? = null,
        val maxCompressionRatio: Double? = null,
        val target: String = TARGET_NOTE,
        val taskCreatedOnWatch: Boolean = false,
        /**
         * Groq requests the watch sent on its own, by model, that Phone Stow has not been
         * told about yet: the ones behind this note, plus any earlier ones that produced
         * no note. Phone Stow adds them to its usage count.
         */
        val groqRequests: Map<String, Int> = emptyMap()
    )

    /** `{"whisper-large-v3-turbo": 2}`. Models with no requests are left out. */
    fun requestsToJson(requests: Map<String, Int>): JSONObject {
        val obj = JSONObject()
        requests.forEach { (model, count) ->
            val name = model.trim()
            if (name.isNotEmpty() && count > 0) obj.put(name, count)
        }
        return obj
    }

    fun requestsFromJson(obj: JSONObject?): Map<String, Int> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, Int>()
        obj.keys().forEach { key ->
            val count = obj.optInt(key, 0)
            val name = key.trim()
            if (name.isNotEmpty() && count > 0) out[name] = count
        }
        return out
    }

    fun requestsFromJson(json: String?): Map<String, Int> {
        if (json.isNullOrBlank()) return emptyMap()
        return try {
            requestsFromJson(JSONObject(json))
        } catch (_: Exception) {
            emptyMap()
        }
    }

    /** Both counts added together, model by model. */
    fun addRequests(a: Map<String, Int>, b: Map<String, Int>): Map<String, Int> {
        val out = LinkedHashMap<String, Int>(a)
        b.forEach { (model, count) -> if (count > 0) out[model] = (out[model] ?: 0) + count }
        return out
    }

    fun sanitizeTarget(raw: String?): String =
        if (raw?.trim()?.lowercase() == TARGET_TASK) TARGET_TASK else TARGET_NOTE

    /**
     * Explicit allowlist of phone statuses that prove Phone Stow durably owns the watch audio
     * and authorize deleting the local .m4a copy on the watch. Never delete on error or unknown.
     */
    fun isWatchAudioDeletionAllowed(state: String?): Boolean = when (state) {
        STATUS_RECEIVED, STATUS_QUEUED, STATUS_DONE -> true
        else -> false
    }

    /**
     * Builds a ChannelClient path carrying note id, duration, target, expected byte length, and
     * capture-start timestamp so Phone Stow can reject truncated transfers and preserve capture time.
     */
    fun buildAudioChannelPath(
        noteId: String,
        durationSeconds: Int,
        target: String = TARGET_NOTE,
        expectedBytes: Long = 0L,
        recordedAtMillis: Long = 0L
    ): String {
        val safeId = sanitizeId(noteId)
        val clampedDuration = durationSeconds.coerceAtLeast(0)
        val cleanTarget = sanitizeTarget(target)
        val safeBytes = expectedBytes.coerceAtLeast(0L)
        val safeRecordedAt = recordedAtMillis.coerceAtLeast(0L)
        return when {
            safeBytes > 0L || safeRecordedAt > 0L ->
                "$AUDIO_CHANNEL_PREFIX$safeId/$clampedDuration/$cleanTarget/$safeBytes/$safeRecordedAt"
            cleanTarget != TARGET_NOTE ->
                "$AUDIO_CHANNEL_PREFIX$safeId/$clampedDuration/$cleanTarget"
            else ->
                "$AUDIO_CHANNEL_PREFIX$safeId/$clampedDuration"
        }
    }

    /** Parses a ChannelClient path created by [buildAudioChannelPath], or null if invalid. */
    fun parseAudioChannelPath(path: String?): AudioChannelMeta? {
        if (path.isNullOrBlank() || !path.startsWith(AUDIO_CHANNEL_PREFIX)) return null
        val rest = path.removePrefix(AUDIO_CHANNEL_PREFIX)
        val parts = rest.split('/')
        if (parts.size != 2 && parts.size != 3 && parts.size != 5) return null
        val noteId = parts[0].trim()
        if (noteId.isEmpty() || SAFE_ID_CHARS.containsMatchIn(noteId)) return null
        val duration = parts[1].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val target = if (parts.size >= 3) sanitizeTarget(parts[2]) else TARGET_NOTE
        val expectedBytes = if (parts.size == 5) {
            parts[3].toLongOrNull()?.takeIf { it >= 0L } ?: return null
        } else {
            0L
        }
        val recordedAt = if (parts.size == 5) {
            parts[4].toLongOrNull()?.takeIf { it >= 0L } ?: return null
        } else {
            0L
        }
        return AudioChannelMeta(
            noteId = noteId,
            durationSeconds = duration,
            target = target,
            expectedBytes = expectedBytes,
            recordedAtMillis = recordedAt
        )
    }

    fun buildTranscriptChannelPath(noteId: String): String =
        "$TRANSCRIPT_CHANNEL_PREFIX${sanitizeId(noteId)}"

    fun parseTranscriptChannelPath(path: String?): String? {
        if (path.isNullOrBlank() || !path.startsWith(TRANSCRIPT_CHANNEL_PREFIX)) return null
        val noteId = path.removePrefix(TRANSCRIPT_CHANNEL_PREFIX).trim()
        if (noteId.isEmpty() || SAFE_ID_CHARS.containsMatchIn(noteId)) return null
        return noteId
    }

    fun sanitizeId(raw: String): String {
        val cleaned = SAFE_ID_CHARS.replace(raw.trim(), "")
        return cleaned.ifEmpty { "note" }.take(48)
    }

    fun encodeStatus(status: WatchStatus): ByteArray {
        val detail = status.detail.replace('\n', ' ').trim().let {
            if (it.length <= MAX_DETAIL_CHARS) it else it.take(MAX_DETAIL_CHARS).trimEnd() + "…"
        }
        val json = JSONObject()
            .put("id", sanitizeId(status.noteId))
            .put("state", status.state)
            .put("detail", detail)
            .toString()
        return json.toByteArray(StandardCharsets.UTF_8)
    }

    fun decodeStatus(bytes: ByteArray?): WatchStatus? {
        if (bytes == null || bytes.isEmpty()) return null
        return try {
            val json = JSONObject(String(bytes, StandardCharsets.UTF_8))
            val id = stringOrEmpty(json, "id")
            val state = stringOrEmpty(json, "state")
            if (id.isEmpty() || state.isEmpty()) return null
            WatchStatus(
                noteId = id,
                state = state,
                detail = stringOrEmpty(json, "detail")
            )
        } catch (_: Exception) {
            null
        }
    }

    fun encodeTranscript(transcript: CompletedTranscript): ByteArray {
        val json = JSONObject()
            .put("id", sanitizeId(transcript.noteId))
            .put("rawText", transcript.rawText)
            .put("duration", transcript.durationSeconds.coerceAtLeast(0))
            .put("timestamp", transcript.timestampMillis)
            .put("model", transcript.model)
            .put("target", sanitizeTarget(transcript.target))
            .put("taskCreatedOnWatch", transcript.taskCreatedOnWatch)
        transcript.avgLogprob?.let { json.put("avgLogprob", it) }
        transcript.maxNoSpeechProb?.let { json.put("maxNoSpeechProb", it) }
        transcript.maxCompressionRatio?.let { json.put("maxCompressionRatio", it) }
        if (transcript.groqRequests.isNotEmpty()) {
            json.put("groqRequests", requestsToJson(transcript.groqRequests))
        }
        return json.toString().toByteArray(StandardCharsets.UTF_8)
    }

    fun decodeTranscript(bytes: ByteArray?): CompletedTranscript? {
        if (bytes == null || bytes.isEmpty()) return null
        return try {
            val json = JSONObject(String(bytes, StandardCharsets.UTF_8))
            val id = stringOrEmpty(json, "id")
            val rawText = if (json.isNull("rawText")) "" else json.optString("rawText", "")
            if (id.isEmpty() || rawText.isBlank()) return null
            CompletedTranscript(
                noteId = id,
                rawText = rawText,
                durationSeconds = json.optInt("duration", 0).coerceAtLeast(0),
                timestampMillis = json.optLong("timestamp", 0L).coerceAtLeast(0L),
                model = stringOrEmpty(json, "model"),
                avgLogprob = optFiniteDouble(json, "avgLogprob"),
                maxNoSpeechProb = optFiniteDouble(json, "maxNoSpeechProb"),
                maxCompressionRatio = optFiniteDouble(json, "maxCompressionRatio"),
                target = sanitizeTarget(stringOrEmpty(json, "target")),
                taskCreatedOnWatch = json.optBoolean("taskCreatedOnWatch", false),
                groqRequests = requestsFromJson(json.optJSONObject("groqRequests"))
            )
        } catch (_: Exception) {
            null
        }
    }

    /** Single-line compact preview suitable for a watch status line. */
    fun previewSnippet(text: String, maxLen: Int = 96): String {
        val collapsed = text.replace(Regex("\\s+"), " ").trim()
        if (collapsed.length <= maxLen) return collapsed
        return collapsed.take(maxLen).trimEnd() + "…"
    }

    internal fun stringOrEmpty(obj: JSONObject, key: String): String =
        if (obj.isNull(key)) "" else obj.optString(key, "").trim()

    internal fun optFiniteDouble(obj: JSONObject, key: String): Double? {
        if (obj.isNull(key)) return null
        val v = obj.optDouble(key, Double.NaN)
        return if (v.isNaN() || v.isInfinite()) null else v
    }
}
