package io.github.mds08011.stow

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.android.gms.wearable.Wearable
import io.github.mds08011.stow.wearcommon.WearProtocol

/**
 * Status reply sender from Phone Stow back to the paired watch.
 * Tracks a monotonic per-note sequence synchronously so older transient failures or retries
 * (e.g. STATUS_RECEIVED / STATUS_TRANSCRIBING) can never overwrite a newer STATUS_DONE.
 */
object WearStatusSender {

    private const val TAG = "StowWearStatus"
    private const val MAX_RETRY_ATTEMPTS = 3
    private const val MAX_PENDING = 8
    private const val MAX_SEQ_ENTRIES = 64
    private const val PENDING_TTL_MS = 5L * 60 * 1000
    private val RETRY_DELAYS_MS = longArrayOf(2_000L, 5_000L, 12_000L)

    private data class PendingStatus(
        val nodeId: String,
        val noteId: String,
        val state: String,
        val detail: String,
        val seq: Long,
        val createdAtMillis: Long
    )

    private val lock = Any()
    private val pending = LinkedHashMap<String, PendingStatus>()
    private val latestSeq = LinkedHashMap<String, Long>()
    private var nextSeq = 0L
    private val mainHandler = Handler(Looper.getMainLooper())

    fun send(
        context: Context,
        nodeId: String,
        noteId: String,
        state: String,
        detail: String = ""
    ) {
        if (nodeId.isBlank() || noteId.isBlank()) return
        val appContext = context.applicationContext
        val seq = synchronized(lock) {
            val assigned = ++nextSeq
            latestSeq.remove(noteId)
            latestSeq[noteId] = assigned
            while (latestSeq.size > MAX_SEQ_ENTRIES) {
                val oldest = latestSeq.entries.firstOrNull()?.key ?: break
                latestSeq.remove(oldest)
            }
            // Synchronously supersede any older pending failure for this noteId.
            pending.remove(noteId)
            assigned
        }
        val status = PendingStatus(
            nodeId = nodeId,
            noteId = noteId,
            state = state,
            detail = detail,
            seq = seq,
            createdAtMillis = System.currentTimeMillis()
        )
        sendAttempt(appContext, status, attempt = 0)
    }

    /** Re-attempts any recent undelivered watch status messages when the watch reconnects. */
    fun flushPending(context: Context) {
        val appContext = context.applicationContext
        val now = System.currentTimeMillis()
        val snapshot = synchronized(lock) {
            pending.entries.removeIf {
                now - it.value.createdAtMillis > PENDING_TTL_MS ||
                    latestSeq[it.key] != it.value.seq
            }
            pending.values.toList()
        }
        for (status in snapshot) {
            sendAttempt(appContext, status, attempt = MAX_RETRY_ATTEMPTS)
        }
    }

    private fun isLatest(noteId: String, seq: Long): Boolean = synchronized(lock) {
        latestSeq[noteId] == seq
    }

    private fun rememberPendingIfLatest(status: PendingStatus): Boolean = synchronized(lock) {
        if (latestSeq[status.noteId] != status.seq) return@synchronized false
        pending.remove(status.noteId)
        pending[status.noteId] = status
        while (pending.size > MAX_PENDING) {
            val oldestKey = pending.entries.firstOrNull()?.key ?: break
            pending.remove(oldestKey)
        }
        true
    }

    private fun clearPending(noteId: String, seq: Long) {
        synchronized(lock) {
            val current = pending[noteId]
            if (current != null && current.seq <= seq) {
                pending.remove(noteId)
            }
        }
    }

    private fun sendAttempt(appContext: Context, status: PendingStatus, attempt: Int) {
        if (!isLatest(status.noteId, status.seq)) return
        try {
            val payload = WearProtocol.encodeStatus(
                WearProtocol.WatchStatus(
                    noteId = status.noteId,
                    state = status.state,
                    detail = status.detail
                )
            )
            Wearable.getMessageClient(appContext)
                .sendMessage(status.nodeId, WearProtocol.STATUS_MESSAGE_PATH, payload)
                .addOnSuccessListener {
                    clearPending(status.noteId, status.seq)
                }
                .addOnFailureListener { e ->
                    if (!rememberPendingIfLatest(status)) return@addOnFailureListener
                    Log.w(
                        TAG,
                        "Failed sending watch status (${status.state}) to ${status.nodeId} (attempt ${attempt + 1})",
                        e
                    )
                    if (attempt < MAX_RETRY_ATTEMPTS) {
                        val delayMs = RETRY_DELAYS_MS[attempt.coerceAtMost(RETRY_DELAYS_MS.lastIndex)]
                        mainHandler.postDelayed({
                            val stillPending = synchronized(lock) {
                                latestSeq[status.noteId] == status.seq &&
                                    pending[status.noteId]?.seq == status.seq
                            }
                            if (stillPending) {
                                sendAttempt(appContext, status, attempt + 1)
                            }
                        }, delayMs)
                    }
                }
        } catch (e: Exception) {
            Log.w(TAG, "Watch status send skipped", e)
            rememberPendingIfLatest(status)
        }
    }
}
