package io.github.mds08011.stow.wearcommon

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure JSON queue for standalone watch transcripts waiting to sync back into Phone Stow's
 * History once Bluetooth/Data Layer connectivity returns.
 */
object WearCompletedQueue {

    fun parse(json: String?): List<WearProtocol.CompletedTranscript> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val array = JSONArray(json)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.optJSONObject(i) ?: return@mapNotNull null
                val noteId = WearProtocol.stringOrEmpty(obj, "id")
                val rawText = if (obj.isNull("rawText")) "" else obj.optString("rawText", "")
                if (noteId.isEmpty() || rawText.isBlank()) {
                    null
                } else {
                    WearProtocol.CompletedTranscript(
                        noteId = noteId,
                        rawText = rawText,
                        durationSeconds = obj.optInt("duration", 0).coerceAtLeast(0),
                        timestampMillis = obj.optLong("timestamp", 0L).coerceAtLeast(0L),
                        model = WearProtocol.stringOrEmpty(obj, "model"),
                        avgLogprob = WearProtocol.optFiniteDouble(obj, "avgLogprob"),
                        maxNoSpeechProb = WearProtocol.optFiniteDouble(obj, "maxNoSpeechProb"),
                        maxCompressionRatio = WearProtocol.optFiniteDouble(obj, "maxCompressionRatio"),
                        target = WearProtocol.sanitizeTarget(WearProtocol.stringOrEmpty(obj, "target")),
                        taskCreatedOnWatch = obj.optBoolean("taskCreatedOnWatch", false),
                        groqRequests = WearProtocol.requestsFromJson(obj.optJSONObject("groqRequests"))
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun serialize(items: List<WearProtocol.CompletedTranscript>): String {
        val array = JSONArray()
        for (item in items) {
            val obj = JSONObject()
                .put("id", item.noteId)
                .put("rawText", item.rawText)
                .put("duration", item.durationSeconds.coerceAtLeast(0))
                .put("timestamp", item.timestampMillis)
                .put("model", item.model)
                .put("target", WearProtocol.sanitizeTarget(item.target))
                .put("taskCreatedOnWatch", item.taskCreatedOnWatch)
            item.avgLogprob?.let { obj.put("avgLogprob", it) }
            item.maxNoSpeechProb?.let { obj.put("maxNoSpeechProb", it) }
            item.maxCompressionRatio?.let { obj.put("maxCompressionRatio", it) }
            if (item.groqRequests.isNotEmpty()) {
                obj.put("groqRequests", WearProtocol.requestsToJson(item.groqRequests))
            }
            array.put(obj)
        }
        return array.toString()
    }

    fun enqueue(
        items: List<WearProtocol.CompletedTranscript>,
        item: WearProtocol.CompletedTranscript
    ): List<WearProtocol.CompletedTranscript> =
        items.filter { it.noteId != item.noteId } + item

    fun removeById(
        items: List<WearProtocol.CompletedTranscript>,
        noteId: String
    ): List<WearProtocol.CompletedTranscript> =
        items.filter { it.noteId != noteId }
}
