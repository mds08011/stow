package io.github.mds08011.stow

import io.github.mds08011.stow.wearcommon.WearProtocol
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure JSON retry queue for outgoing Webhook Drops (and optional phone-side Vikunja task fallback)
 * when the configured endpoint is temporarily unreachable. Kept free of Android framework types
 * so queue operations can be unit-tested off-device.
 */
object WebhookDropQueue {

    const val MAX_ITEMS = 50

    data class Item(
        val noteId: String,
        val text: String,
        val recordedAtMillis: Long,
        val durationSeconds: Int,
        val route: String,
        val model: String,
        val target: String = WearProtocol.TARGET_NOTE,
        val taskCreatedOnWatch: Boolean = false,
        val webhookPending: Boolean = true,
        val vikunjaPending: Boolean = false
    )

    fun parse(json: String?): List<Item> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val array = JSONArray(json)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.optJSONObject(i) ?: return@mapNotNull null
                val noteId = optString(obj, "note_id")
                val text = if (obj.isNull("text")) "" else obj.optString("text", "")
                if (noteId.isEmpty() || text.isBlank()) {
                    null
                } else {
                    Item(
                        noteId = noteId,
                        text = text,
                        recordedAtMillis = obj.optLong("recorded_at", 0L).coerceAtLeast(0L),
                        durationSeconds = obj.optInt("duration_seconds", 0).coerceAtLeast(0),
                        route = optString(obj, "route"),
                        model = optString(obj, "model"),
                        target = WearProtocol.sanitizeTarget(optString(obj, "target")),
                        taskCreatedOnWatch = obj.optBoolean("task_created_on_watch", false),
                        webhookPending = obj.optBoolean("webhook_pending", true),
                        vikunjaPending = obj.optBoolean("vikunja_pending", false)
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
                    .put("note_id", item.noteId)
                    .put("text", item.text)
                    .put("recorded_at", item.recordedAtMillis)
                    .put("duration_seconds", item.durationSeconds)
                    .put("route", item.route)
                    .put("model", item.model)
                    .put("target", WearProtocol.sanitizeTarget(item.target))
                    .put("task_created_on_watch", item.taskCreatedOnWatch)
                    .put("webhook_pending", item.webhookPending)
                    .put("vikunja_pending", item.vikunjaPending)
            )
        }
        return array.toString()
    }

    fun enqueue(items: List<Item>, item: Item, maxItems: Int = MAX_ITEMS): List<Item> {
        if (!item.webhookPending && !item.vikunjaPending) return items
        val deduped = items.filter { it.noteId != item.noteId } + item
        return if (deduped.size <= maxItems) deduped else deduped.takeLast(maxItems)
    }

    fun updateOrRemove(items: List<Item>, updated: Item): List<Item> {
        if (!updated.webhookPending && !updated.vikunjaPending) {
            return items.filter { it.noteId != updated.noteId }
        }
        return items.map { if (it.noteId == updated.noteId) updated else it }
    }

    fun buildWebhookPayloadJson(item: Item): String = JSONObject()
        .put("note_id", item.noteId)
        .put("text", item.text)
        .put("recorded_at", item.recordedAtMillis)
        .put("duration_seconds", item.durationSeconds)
        .put("route", item.route)
        .put("model", item.model)
        .put("target", WearProtocol.sanitizeTarget(item.target))
        .put("task_created_on_watch", item.taskCreatedOnWatch)
        .toString()

    private fun optString(obj: JSONObject, key: String): String =
        if (obj.isNull(key)) "" else obj.optString(key, "").trim()
}
