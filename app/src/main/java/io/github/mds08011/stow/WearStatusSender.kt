package io.github.mds08011.stow

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.Wearable
import io.github.mds08011.stow.wearcommon.WearProtocol

/**
 * Best-effort status reply from Phone Stow back to the paired watch.
 * Never throws or blocks transcription if the watch is out of range.
 */
object WearStatusSender {

    private const val TAG = "StowWearStatus"

    fun send(
        context: Context,
        nodeId: String,
        noteId: String,
        state: String,
        detail: String = ""
    ) {
        if (nodeId.isBlank() || noteId.isBlank()) return
        try {
            val payload = WearProtocol.encodeStatus(
                WearProtocol.WatchStatus(noteId = noteId, state = state, detail = detail)
            )
            Wearable.getMessageClient(context.applicationContext)
                .sendMessage(nodeId, WearProtocol.STATUS_MESSAGE_PATH, payload)
                .addOnFailureListener { e ->
                    Log.w(TAG, "Failed sending watch status ($state) to $nodeId", e)
                }
        } catch (e: Exception) {
            Log.w(TAG, "Watch status send skipped", e)
        }
    }
}
