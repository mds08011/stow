package io.github.mds08011.stow.wear

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import io.github.mds08011.stow.wearcommon.WearPendingQueue
import io.github.mds08011.stow.wearcommon.WearProtocol
import java.io.File

/**
 * Persists watch-recorded audio waiting for confirmed delivery to Phone Stow.
 * Files live in app-private filesDir/audio so Android never evicts them under storage pressure,
 * and queue writes use synchronous commit() so a sudden process kill cannot orphan audio.
 */
object WearAudioQueueStore {

    private const val PREFS_NAME = "StowWearPrefs"
    private const val PREF_QUEUE = "pending_audio_queue"
    private const val PREF_ASKED_NOTIFICATIONS = "asked_notifications"
    private const val PREF_UNREPORTED_REQUESTS = "unreported_groq_requests"
    private const val AUDIO_DIR = "audio"

    fun audioDir(context: Context): File =
        File(context.filesDir, AUDIO_DIR).apply { mkdirs() }

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun loadExisting(context: Context): List<WearPendingQueue.Item> {
        val raw = WearPendingQueue.parse(prefs(context).getString(PREF_QUEUE, null))
        val existing = raw.filter { File(it.path).exists() && File(it.path).length() > 0L }
        if (existing.size != raw.size) {
            save(context, existing)
        }
        return existing
    }

    @Synchronized
    fun enqueue(context: Context, item: WearPendingQueue.Item): Boolean {
        val next = WearPendingQueue.enqueue(loadExisting(context), item)
        return save(context, next)
    }

    /**
     * Removes [noteId] from the queue and deletes its local watch file once Phone Stow has
     * confirmed receipt. Returns true if a matching item was present.
     */
    @Synchronized
    fun acknowledgeById(context: Context, noteId: String): Boolean {
        val current = loadExisting(context)
        val match = current.firstOrNull { it.noteId == noteId } ?: return false
        val next = WearPendingQueue.removeById(current, noteId)
        save(context, next)
        try {
            File(match.path).delete()
        } catch (_: Exception) {
        }
        return true
    }

    fun waitingCount(context: Context): Int = loadExisting(context).size

    /**
     * Marks a recording Groq turned down for good, so the watch does not send it to Groq
     * again. It stays queued for Phone Stow over Bluetooth.
     */
    @Synchronized
    fun markDirectRejected(context: Context, noteId: String): Boolean =
        save(context, WearPendingQueue.markDirectRejected(loadExisting(context), noteId))

    /**
     * Groq requests the watch has sent that Phone Stow has not been told about: the ones
     * that produced no note, such as a blank recording. They ride along with the next
     * note that syncs.
     */
    @Synchronized
    fun unreportedRequests(context: Context): Map<String, Int> =
        WearProtocol.requestsFromJson(prefs(context).getString(PREF_UNREPORTED_REQUESTS, null))

    @Synchronized
    fun addUnreportedRequests(context: Context, requests: Map<String, Int>) {
        if (requests.isEmpty()) return
        val next = WearProtocol.addRequests(unreportedRequests(context), requests)
        prefs(context).edit()
            .putString(PREF_UNREPORTED_REQUESTS, WearProtocol.requestsToJson(next).toString())
            .apply()
    }

    @Synchronized
    fun clearUnreportedRequests(context: Context) {
        prefs(context).edit().remove(PREF_UNREPORTED_REQUESTS).apply()
    }

    fun hasAskedNotificationPermission(context: Context): Boolean =
        prefs(context).getBoolean(PREF_ASKED_NOTIFICATIONS, false)

    fun markAskedNotificationPermission(context: Context) {
        prefs(context).edit().putBoolean(PREF_ASKED_NOTIFICATIONS, true).apply()
    }

    @SuppressLint("ApplySharedPref")
    private fun save(context: Context, items: List<WearPendingQueue.Item>): Boolean =
        prefs(context).edit()
            .putString(PREF_QUEUE, WearPendingQueue.serialize(items))
            .commit()
}
