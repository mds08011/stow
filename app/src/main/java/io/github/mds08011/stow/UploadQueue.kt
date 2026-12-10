package io.github.mds08011.stow

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * Recordings that still need a successful upload. New ones join at the back, and so does
 * one whose retry fails.
 *
 * Until v2.8.4 there was one slot (`failed_audio_path`), so a second failure took the
 * pointer away from the first: its audio stayed on disk with nothing in the app leading
 * to it, and was pruned a few notes later. Two notes dictated back to back in a dead zone
 * meant one lost note. Every failure now joins this list and stays until it is
 * transcribed.
 *
 * Stored as a JSON array in SharedPreferences, like the rest of Stow's state. The list
 * operations are pure functions so they can be unit tested.
 */
object UploadQueue {

    data class Item(
        val path: String,
        val durationSeconds: Int,
        val addedAtMillis: Long,
        val watchNoteId: String = "",
        val watchNodeId: String = "",
        val watchTarget: String = "",
        val recordedAtMillis: Long = 0L
    )

    const val PREF_QUEUE = "upload_queue"

    fun parse(json: String?): List<Item> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val array = JSONArray(json)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.optJSONObject(i) ?: return@mapNotNull null
                val path = obj.optString("path", "")
                if (path.isEmpty()) {
                    null
                } else {
                    Item(
                        path = path,
                        durationSeconds = obj.optInt("duration", 0),
                        addedAtMillis = obj.optLong("addedAt", 0L),
                        watchNoteId = if (obj.isNull("watchNoteId")) "" else obj.optString("watchNoteId", ""),
                        watchNodeId = if (obj.isNull("watchNodeId")) "" else obj.optString("watchNodeId", ""),
                        watchTarget = if (obj.isNull("watchTarget")) "" else obj.optString("watchTarget", ""),
                        recordedAtMillis = obj.optLong("recordedAt", 0L).coerceAtLeast(0L)
                    )
                }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun serialize(items: List<Item>): String {
        val array = JSONArray()
        for (item in items) {
            val obj = JSONObject()
                .put("path", item.path)
                .put("duration", item.durationSeconds)
                .put("addedAt", item.addedAtMillis)
            if (item.watchNoteId.isNotEmpty()) obj.put("watchNoteId", item.watchNoteId)
            if (item.watchNodeId.isNotEmpty()) obj.put("watchNodeId", item.watchNodeId)
            if (item.watchTarget.isNotEmpty()) obj.put("watchTarget", item.watchTarget)
            if (item.recordedAtMillis > 0L) obj.put("recordedAt", item.recordedAtMillis)
            array.put(obj)
        }
        return array.toString()
    }

    /**
     * Puts [item] at the back. A recording already in the list moves to the back, which
     * is what happens when a retry fails: the others get their turn first next time, so
     * one recording that can never succeed does not block the rest.
     */
    fun addOrMoveToBack(items: List<Item>, item: Item): List<Item> =
        items.filter { it.path != item.path } + item

    fun remove(items: List<Item>, path: String): List<Item> =
        items.filter { it.path != path }

    /**
     * The list with a pre-2.8.4 single failure folded in at the front, so an upgrade
     * does not drop the retry that was waiting.
     */
    fun withLegacy(items: List<Item>, legacyPath: String?, legacyDuration: Int): List<Item> {
        if (legacyPath.isNullOrEmpty() || items.any { it.path == legacyPath }) return items
        return listOf(Item(legacyPath, legacyDuration, 0L)) + items
    }

    /**
     * Least time between two sends the screen starts on its own. A connection that drops
     * and returns every few seconds, on the edge of coverage, would otherwise start a send
     * each time it came back.
     */
    const val AUTO_SEND_GAP_MILLIS = 60_000L

    /**
     * Automatic sends that may fail in a row before Stow stops trying until a tap. On the
     * edge of coverage each try can upload a long note twice, and Retry is still there.
     */
    const val AUTO_SEND_MAX_FAILURES = 3

    /**
     * Whether the screen should send the queue without a tap: signal is back, or Stow
     * came to the front. One try for each, and only when nothing else is going on.
     *
     * - Something is waiting, and the last failure is one that sending again could fix
     *   (no signal, a dropped connection, a rate limit, a server error), never a rejected
     *   key or a file too large.
     * - Not while recording, uploading or polishing.
     * - Not before Groq's wait has passed, and not within [AUTO_SEND_GAP_MILLIS] of the
     *   last automatic send.
     * - Not after [AUTO_SEND_MAX_FAILURES] automatic sends in a row have failed.
     * - Online, with a key.
     */
    fun shouldAutoSend(
        waiting: Int,
        retryable: Boolean,
        busy: Boolean,
        retryAt: Long,
        lastAutoAt: Long,
        online: Boolean,
        hasKey: Boolean,
        now: Long,
        failuresInARow: Int = 0
    ): Boolean = waiting > 0 &&
        failuresInARow < AUTO_SEND_MAX_FAILURES &&
        retryable &&
        !busy &&
        retryAt <= now &&
        now - lastAutoAt >= AUTO_SEND_GAP_MILLIS &&
        online &&
        hasKey

    fun load(prefs: SharedPreferences): List<Item> = withLegacy(
        parse(prefs.getString(PREF_QUEUE, null)),
        prefs.getString(RecordingService.PREF_FAILED_AUDIO_PATH, null),
        prefs.getInt(RecordingService.PREF_FAILED_AUDIO_DURATION, 0)
    )

    /**
     * Reads the list, applies [transform] and writes the result, as one step. The queue
     * is changed from the main thread and from network threads, and a read on one that
     * straddles a write on the other would put back an item the other had just removed.
     */
    @Synchronized
    fun update(prefs: SharedPreferences, transform: (List<Item>) -> List<Item>): List<Item> {
        val before = load(prefs)
        val after = transform(before)
        if (after != before || prefs.contains(RecordingService.PREF_FAILED_AUDIO_PATH)) {
            save(prefs, after)
        }
        return after
    }

    /**
     * Synchronous commit variant used when taking durable phone ownership of watch audio
     * before acknowledging receipt back to the watch.
     */
    @Synchronized
    @android.annotation.SuppressLint("ApplySharedPref")
    fun updateCommit(prefs: SharedPreferences, transform: (List<Item>) -> List<Item>): Boolean {
        val before = load(prefs)
        val after = transform(before)
        return prefs.edit()
            .putString(PREF_QUEUE, serialize(after))
            .remove(RecordingService.PREF_FAILED_AUDIO_PATH)
            .remove(RecordingService.PREF_FAILED_AUDIO_DURATION)
            .commit()
    }

    /** Writes the list and retires the legacy keys, which [load] has already folded in. */
    private fun save(prefs: SharedPreferences, items: List<Item>) {
        prefs.edit()
            .putString(PREF_QUEUE, serialize(items))
            .remove(RecordingService.PREF_FAILED_AUDIO_PATH)
            .remove(RecordingService.PREF_FAILED_AUDIO_DURATION)
            .apply()
    }
}
