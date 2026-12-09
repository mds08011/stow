package io.github.mds08011.stow.wear

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import io.github.mds08011.stow.wearcommon.WearPendingQueue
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
    fun enqueue(context: Context, item: WearPendingQueue.Item): List<WearPendingQueue.Item> {
        val next = WearPendingQueue.enqueue(loadExisting(context), item)
        save(context, next)
        return next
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

    fun hasAskedNotificationPermission(context: Context): Boolean =
        prefs(context).getBoolean(PREF_ASKED_NOTIFICATIONS, false)

    fun markAskedNotificationPermission(context: Context) {
        prefs(context).edit().putBoolean(PREF_ASKED_NOTIFICATIONS, true).apply()
    }

    @SuppressLint("ApplySharedPref")
    private fun save(context: Context, items: List<WearPendingQueue.Item>) {
        prefs(context).edit()
            .putString(PREF_QUEUE, WearPendingQueue.serialize(items))
            .commit()
    }
}
