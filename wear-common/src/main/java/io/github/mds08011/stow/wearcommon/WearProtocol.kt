package io.github.mds08011.stow.wearcommon

import org.json.JSONObject
import java.nio.charset.StandardCharsets

/**
 * Shared wire contract between the Wear OS companion (:wear) and Phone Stow (:app).
 *
 * Audio travels from watch to phone over Wearable ChannelClient on paths starting with
 * [AUDIO_CHANNEL_PREFIX]. Phone Stow replies over MessageClient on [STATUS_MESSAGE_PATH]
 * with a small JSON payload so the watch can show progress and a short preview snippet.
 */
object WearProtocol {

    /** Advertised by :app in res/values/wear.xml so :wear finds a phone with Stow installed. */
    const val CAPABILITY_PHONE_RECEIVER = "stow_phone_receiver"

    /** ChannelClient path prefix: /stow/v1/audio/<noteId>/<durationSeconds> */
    const val AUDIO_CHANNEL_PREFIX = "/stow/v1/audio/"

    /** MessageClient path for phone -> watch status updates. */
    const val STATUS_MESSAGE_PATH = "/stow/v1/status"

    /** Route label recorded in Phone Stow's History for watch-originated audio. */
    const val WATCH_ROUTE_LABEL = "Watch mic"

    /** Same 16 kHz mono AAC capture parameters used on the phone. */
    const val CAPTURE_SAMPLE_RATE = 16000
    const val CAPTURE_BIT_RATE = 32000

    const val STATUS_RECEIVED = "received"
    const val STATUS_TRANSCRIBING = "transcribing"
    const val STATUS_DONE = "done"
    const val STATUS_QUEUED = "queued"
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

    private fun stringOrEmpty(obj: JSONObject, key: String): String =
        if (obj.isNull(key)) "" else obj.optString(key, "").trim()

    /** Single-line compact preview suitable for a watch status line. */
    fun previewSnippet(text: String, maxLen: Int = 96): String {
        val collapsed = text.replace(Regex("\\s+"), " ").trim()
        if (collapsed.length <= maxLen) return collapsed
        return collapsed.take(maxLen).trimEnd() + "…"
    }
}
