package io.github.mds08011.stow.wear

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Wearable
import io.github.mds08011.stow.wearcommon.WearPendingQueue
import io.github.mds08011.stow.wearcommon.WearProtocol
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Streams queued .m4a recordings from the watch to Phone Stow over Wearable ChannelClient.
 *
 * Only closes the channel's [OutputStream] on send (never forcefully closing the channel
 * mid-delivery) and keeps the local watch file queued until Phone Stow confirms receipt via
 * [WearProtocol.STATUS_RECEIVED] (or a later status). If an ACK never arrives within
 * [ACK_RETRY_COOLDOWN_MS] (or the user taps Retry), the file is resent safely — Phone Stow
 * deduplicates by noteId.
 */
object PhoneTransferClient {

    private const val TAG = "StowWearTransfer"
    private const val CAPABILITY_TIMEOUT_SECONDS = 5L
    private const val CHANNEL_TIMEOUT_SECONDS = 15L
    private const val ACK_RETRY_COOLDOWN_MS = 20_000L

    private val transferLock = Any()
    private val awaitingAckAtElapsed = ConcurrentHashMap<String, Long>()

    sealed class FlushResult {
        data class Sent(val count: Int, val lastNoteId: String?) : FlushResult()
        data class Waiting(val reason: String, val remaining: Int, val sentBeforeFailure: Int) : FlushResult()
    }

    private sealed class PhoneNodeLookup {
        data class Found(val nodeId: String) : PhoneNodeLookup()
        data class Missing(val reason: String) : PhoneNodeLookup()
    }

    fun markAcknowledged(noteId: String) {
        awaitingAckAtElapsed.remove(noteId)
    }

    fun clearAwaitingAck(noteId: String) {
        awaitingAckAtElapsed.remove(noteId)
    }

    fun isAwaitingFreshAck(noteId: String, nowElapsed: Long = SystemClock.elapsedRealtime()): Boolean {
        val sentAt = awaitingAckAtElapsed[noteId] ?: return false
        return nowElapsed - sentAt < ACK_RETRY_COOLDOWN_MS
    }

    fun flushQueue(
        context: Context,
        forceRetryAwaitingAck: Boolean = false,
        onItemSent: (WearPendingQueue.Item) -> Unit = {}
    ): FlushResult = synchronized(transferLock) {
        val appContext = context.applicationContext
        val now = SystemClock.elapsedRealtime()
        val queue = WearAudioQueueStore.loadExisting(appContext)
        val eligible = if (forceRetryAwaitingAck) {
            queue
        } else {
            queue.filter { !isAwaitingFreshAck(it.noteId, now) }
        }
        if (eligible.isEmpty()) return FlushResult.Sent(0, null)

        val nodeId = when (val lookup = findPhoneNode(appContext)) {
            is PhoneNodeLookup.Found -> lookup.nodeId
            is PhoneNodeLookup.Missing -> return FlushResult.Waiting(lookup.reason, eligible.size, 0)
        }

        val channelClient = Wearable.getChannelClient(appContext)
        var sentCount = 0
        var lastNoteId: String? = null

        for (item in eligible) {
            val file = File(item.path)
            if (!file.exists() || file.length() == 0L) {
                WearAudioQueueStore.acknowledgeById(appContext, item.noteId)
                awaitingAckAtElapsed.remove(item.noteId)
                continue
            }

            val path = WearProtocol.buildAudioChannelPath(item.noteId, item.durationSeconds)
            try {
                val channel = Tasks.await(
                    channelClient.openChannel(nodeId, path),
                    CHANNEL_TIMEOUT_SECONDS,
                    TimeUnit.SECONDS
                )
                val out = Tasks.await(
                    channelClient.getOutputStream(channel),
                    CHANNEL_TIMEOUT_SECONDS,
                    TimeUnit.SECONDS
                )
                // Close only OutputStream so Play Services flushes the full stream to EOF
                // before the phone closes the channel on its side.
                out.use { output ->
                    FileInputStream(file).use { input ->
                        input.copyTo(output, bufferSize = 16 * 1024)
                    }
                    output.flush()
                }

                awaitingAckAtElapsed[item.noteId] = SystemClock.elapsedRealtime()
                sentCount++
                lastNoteId = item.noteId
                onItemSent(item)
                Log.i(TAG, "Streamed watch note ${item.noteId} (${item.durationSeconds}s) to node $nodeId")
            } catch (e: Exception) {
                Log.w(TAG, "Transfer failed for ${item.noteId}", e)
                val remaining = WearAudioQueueStore.waitingCount(appContext)
                return FlushResult.Waiting("Waiting for phone", remaining, sentCount)
            }
        }

        FlushResult.Sent(sentCount, lastNoteId)
    }

    private fun findPhoneNode(context: Context): PhoneNodeLookup {
        return try {
            val capInfo = Tasks.await(
                Wearable.getCapabilityClient(context)
                    .getCapability(WearProtocol.CAPABILITY_PHONE_RECEIVER, CapabilityClient.FILTER_REACHABLE),
                CAPABILITY_TIMEOUT_SECONDS,
                TimeUnit.SECONDS
            )
            val node = capInfo.nodes.firstOrNull { it.isNearby } ?: capInfo.nodes.firstOrNull()
            if (node != null) {
                PhoneNodeLookup.Found(node.id)
            } else {
                val connected = try {
                    Tasks.await(
                        Wearable.getNodeClient(context).connectedNodes,
                        CAPABILITY_TIMEOUT_SECONDS,
                        TimeUnit.SECONDS
                    )
                } catch (_: Exception) {
                    emptyList()
                }
                if (connected.isNotEmpty()) {
                    PhoneNodeLookup.Missing("Update Stow on phone")
                } else {
                    PhoneNodeLookup.Missing("Waiting for phone")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Phone node lookup failed", e)
            PhoneNodeLookup.Missing("Waiting for phone")
        }
    }
}
