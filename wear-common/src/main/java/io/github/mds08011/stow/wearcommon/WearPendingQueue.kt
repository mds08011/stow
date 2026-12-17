package io.github.mds08011.stow.wearcommon

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure queue operations for watch recordings waiting to transfer to Phone Stow.
 *
 * Stored as JSON in SharedPreferences on the watch. Kept free of Android framework types
 * so queue edge cases can be unit-tested off-device.
 */
object WearPendingQueue {

    data class Item(
        val noteId: String,
        val path: String,
        val durationSeconds: Int,
        val recordedAtMillis: Long,
        val target: String = WearProtocol.TARGET_NOTE,
        /**
         * Groq turned this recording down for good when the watch sent it on its own, or
         * it is too large to send. The watch does not send it to Groq again. It still
         * goes to Phone Stow over Bluetooth, where it can be seen and dealt with.
         */
        val directRejected: Boolean = false
    )

    fun parse(json: String?): List<Item> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val array = JSONArray(json)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.optJSONObject(i) ?: return@mapNotNull null
                val noteId = if (obj.isNull("noteId")) "" else obj.optString("noteId", "").trim()
                val path = if (obj.isNull("path")) "" else obj.optString("path", "").trim()
                if (noteId.isEmpty() || path.isEmpty()) {
                    null
                } else {
                    Item(
                        noteId = noteId,
                        path = path,
                        durationSeconds = obj.optInt("duration", 0).coerceAtLeast(0),
                        recordedAtMillis = obj.optLong("recordedAt", 0L),
                        target = WearProtocol.sanitizeTarget(WearProtocol.stringOrEmpty(obj, "target")),
                        directRejected = obj.optBoolean("directRejected", false)
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun serialize(items: List<Item>): String {
        val array = JSONArray()
        for (item in items) {
            array.put(
                JSONObject()
                    .put("noteId", item.noteId)
                    .put("path", item.path)
                    .put("duration", item.durationSeconds)
                    .put("recordedAt", item.recordedAtMillis)
                    .put("target", WearProtocol.sanitizeTarget(item.target))
                    .apply { if (item.directRejected) put("directRejected", true) }
            )
        }
        return array.toString()
    }

    fun enqueue(items: List<Item>, item: Item): List<Item> =
        items.filter { it.noteId != item.noteId && it.path != item.path } + item

    fun removeById(items: List<Item>, noteId: String): List<Item> =
        items.filter { it.noteId != noteId }

    fun markDirectRejected(items: List<Item>, noteId: String): List<Item> =
        items.map { if (it.noteId == noteId) it.copy(directRejected = true) else it }
}
