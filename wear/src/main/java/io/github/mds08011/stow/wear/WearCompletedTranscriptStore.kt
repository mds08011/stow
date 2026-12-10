package io.github.mds08011.stow.wear

import android.annotation.SuppressLint
import android.content.Context
import io.github.mds08011.stow.wearcommon.WearCompletedQueue
import io.github.mds08011.stow.wearcommon.WearProtocol

/**
 * Persists standalone LTE/Wi-Fi transcripts on the watch until Phone Stow confirms they are
 * saved in Phone Stow's History ([WearProtocol.STATUS_SYNCED]).
 */
object WearCompletedTranscriptStore {

    private const val PREFS_NAME = "StowWearPrefs"
    private const val PREF_COMPLETED_QUEUE = "completed_transcript_queue"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun load(context: Context): List<WearProtocol.CompletedTranscript> =
        WearCompletedQueue.parse(prefs(context).getString(PREF_COMPLETED_QUEUE, null))

    @Synchronized
    fun enqueue(context: Context, item: WearProtocol.CompletedTranscript): Boolean {
        val next = WearCompletedQueue.enqueue(load(context), item)
        return save(context, next)
    }

    @Synchronized
    fun findById(context: Context, noteId: String?): WearProtocol.CompletedTranscript? {
        if (noteId.isNullOrBlank()) return null
        return load(context).firstOrNull { it.noteId == noteId }
    }

    @Synchronized
    fun removeById(context: Context, noteId: String): List<WearProtocol.CompletedTranscript> {
        val current = load(context)
        val next = WearCompletedQueue.removeById(current, noteId)
        if (next.size != current.size) {
            save(context, next)
        }
        return next
    }

    fun pendingCount(context: Context): Int = load(context).size

    @SuppressLint("ApplySharedPref")
    private fun save(context: Context, items: List<WearProtocol.CompletedTranscript>): Boolean =
        prefs(context).edit()
            .putString(PREF_COMPLETED_QUEUE, WearCompletedQueue.serialize(items))
            .commit()
}
