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

    /** DataClient path for phone -> watch Groq key & Jargon Dictionary sync. */
    const val CONFIG_DATA_PATH = "/stow/v1/config"
    const val CONFIG_KEY_API_KEY = "api_key"
    const val CONFIG_KEY_JARGON = "api_jargon"
    const val CONFIG_KEY_UPDATED_AT = "updated_at"

    /** MessageClient path for watch -> phone standalone transcript History sync. */
    const val TRANSCRIPT_MESSAGE_PATH = "/stow/v1/transcript"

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
        val durationSeconds: Int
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
        val maxCompressionRatio: Double? = null
    )

    /** Builds a ChannelClient path carrying the watch note id and duration in seconds. */
    fun buildAudioChannelPath(noteId: String, durationSeconds: Int): String {
        val safeId = sanitizeId(noteId)
        val clampedDuration = durationSeconds.coerceAtLeast(0)
        return "$AUDIO_CHANNEL_PREFIX$safeId/$clampedDuration"
    }

    /** Parses a ChannelClient path created by [buildAudioChannelPath], or null if invalid. */
    fun parseAudioChannelPath(path: String?): AudioChannelMeta? {
        if (path.isNullOrBlank() || !path.startsWith(AUDIO_CHANNEL_PREFIX)) return null
        val rest = path.removePrefix(AUDIO_CHANNEL_PREFIX)
        val parts = rest.split('/')
        if (parts.size != 2) return null
        val noteId = parts[0].trim()
        if (noteId.isEmpty() || SAFE_ID_CHARS.containsMatchIn(noteId)) return null
        val duration = parts[1].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        return AudioChannelMeta(noteId = noteId, durationSeconds = duration)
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
        transcript.avgLogprob?.let { json.put("avgLogprob", it) }
        transcript.maxNoSpeechProb?.let { json.put("maxNoSpeechProb", it) }
        transcript.maxCompressionRatio?.let { json.put("maxCompressionRatio", it) }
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
                maxCompressionRatio = optFiniteDouble(json, "maxCompressionRatio")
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
