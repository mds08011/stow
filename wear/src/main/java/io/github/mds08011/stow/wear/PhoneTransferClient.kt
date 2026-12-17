package io.github.mds08011.stow.wear

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Wearable
import io.github.mds08011.stow.wearcommon.GroqWhisperClient
import io.github.mds08011.stow.wearcommon.VikunjaTaskClient
import io.github.mds08011.stow.wearcommon.WearPendingQueue
import io.github.mds08011.stow.wearcommon.WearProtocol
import java.io.File
import java.io.FileInputStream
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Coordinates delivery of watch recordings and standalone transcripts:
 *
 * 1. Completed standalone transcripts sync over MessageClient to any reachable Phone Stow node
 *    (Bluetooth OR Wear Cloud Sync over LTE/Wi-Fi).
 * 2. Queued .m4a recordings prefer a nearby (Bluetooth) Phone Stow node via ChannelClient
 *    for lowest watch battery use.
 * 3. When no nearby Bluetooth phone node is present (phone left behind, even if Cloud Sync
 *    lists a non-nearby node), queued .m4a recordings transcribe directly to Groq over the
 *    watch's LTE/Wi-Fi connection and immediately push the resulting text to any reachable
 *    phone node (or hold it in [WearCompletedTranscriptStore] until reconnected).
 */
object PhoneTransferClient {

    private const val TAG = "StowWearTransfer"
    private const val CAPABILITY_TIMEOUT_SECONDS = 4L
    private const val CHANNEL_TIMEOUT_SECONDS = 15L
    private const val MESSAGE_TIMEOUT_SECONDS = 10L
    private const val ACK_RETRY_COOLDOWN_MS = 20_000L
    private const val LTE_WAKE_WAIT_MS = 5_000L

    private val transferLock = Any()
    private val awaitingAckAtElapsed = ConcurrentHashMap<String, Long>()
    private val awaitingSyncAckAtElapsed = ConcurrentHashMap<String, Long>()
    /** Notes already streamed to Phone Stow over BT; avoids duplicate Vikunja creation on LTE fallback. */
    private val attemptedBluetoothNoteIds = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    sealed class FlushResult {
        data class Sent(val count: Int, val lastNoteId: String?) : FlushResult()
        data class SyncedTranscripts(val count: Int) : FlushResult()
        data class TranscribedDirectly(
            val count: Int,
            val lastNoteId: String?,
            val lastText: String,
            val syncedToPhone: Boolean,
            val taskCreatedOnWatch: Boolean = false,
            /** Recordings Groq heard nothing in. They are finished with and saved nowhere. */
            val noSpeechCount: Int = 0
        ) : FlushResult()
        data class Waiting(val reason: String, val remaining: Int, val sentBeforeFailure: Int) : FlushResult()
    }

    private data class PhoneNodes(
        /** Direct Bluetooth neighbor — required for ChannelClient audio streaming. */
        val nearbyNodeId: String?,
        /** Nearby or Wear Cloud Sync reachable node — sufficient for small transcript messages. */
        val anyReachableNodeId: String?,
        /** Human-readable reason when Phone Stow is not reachable at all. */
        val missingReason: String
    )

    fun markAcknowledged(noteId: String) {
        awaitingAckAtElapsed.remove(noteId)
        attemptedBluetoothNoteIds.remove(noteId)
    }

    fun clearAwaitingAck(noteId: String) {
        awaitingAckAtElapsed.remove(noteId)
    }

    fun markTranscriptSynced(noteId: String) {
        awaitingSyncAckAtElapsed.remove(noteId)
    }

    fun isAwaitingFreshAck(noteId: String, nowElapsed: Long = SystemClock.elapsedRealtime()): Boolean {
        val sentAt = awaitingAckAtElapsed[noteId] ?: return false
        return nowElapsed - sentAt < ACK_RETRY_COOLDOWN_MS
    }

    private fun isAwaitingFreshSyncAck(noteId: String, nowElapsed: Long): Boolean {
        val sentAt = awaitingSyncAckAtElapsed[noteId] ?: return false
        return nowElapsed - sentAt < ACK_RETRY_COOLDOWN_MS
    }

    fun flushQueue(
        context: Context,
        forceRetryAwaitingAck: Boolean = false,
        onItemSent: (WearPendingQueue.Item) -> Unit = {}
    ): FlushResult = synchronized(transferLock) {
        val appContext = context.applicationContext
        val now = SystemClock.elapsedRealtime()
        val nodes = findPhoneNodes(appContext)

        // Sync any waiting standalone transcripts first (works over Bluetooth or Cloud Sync).
        val pendingTranscriptsBefore = WearCompletedTranscriptStore.pendingCount(appContext)
        val syncedTranscriptIds = if (nodes.anyReachableNodeId != null && pendingTranscriptsBefore > 0) {
            syncCompletedTranscriptsToPhone(
                appContext,
                nodes.anyReachableNodeId,
                nodes.nearbyNodeId,
                forceRetryAwaitingAck,
                now
            )
        } else {
            emptySet()
        }
        val syncedTranscriptCount = syncedTranscriptIds.size

        val queue = WearAudioQueueStore.loadExisting(appContext)
        val eligible = if (forceRetryAwaitingAck) {
            queue
        } else {
            queue.filter { !isAwaitingFreshAck(it.noteId, now) }
        }

        if (eligible.isEmpty()) {
            return when {
                syncedTranscriptCount > 0 -> FlushResult.SyncedTranscripts(syncedTranscriptCount)
                pendingTranscriptsBefore > 0 && nodes.anyReachableNodeId == null ->
                    FlushResult.Waiting(nodes.missingReason, pendingTranscriptsBefore, 0)
                pendingTranscriptsBefore > 0 && forceRetryAwaitingAck ->
                    FlushResult.Waiting("Could not sync to phone", pendingTranscriptsBefore, 0)
                else -> FlushResult.Sent(0, null)
            }
        }

        // Path 1: Nearby Bluetooth Phone Stow — stream .m4a directly to phone.
        if (nodes.nearbyNodeId != null) {
            return streamAudioToPhone(appContext, nodes.nearbyNodeId, eligible, onItemSent)
        }

        // Path 2: No nearby Bluetooth phone — transcribe directly over watch LTE/Wi-Fi.
        // Give Wear OS LTE Automatic a brief bounded window to finish waking if no default
        // validated network is active yet right after Bluetooth disconnects.
        val apiKey = WearConfigStore.getApiKey(appContext)
        val jargon = WearConfigStore.getJargon(appContext)
        // A recording Groq already turned down for good is not sent to it again. It
        // waits for the phone.
        val direct = directCandidates(eligible)
        if (direct.isEmpty()) {
            return FlushResult.Waiting(nodes.missingReason, eligible.size, 0)
        }
        val hasDirectNet = isDirectInternetAvailable(appContext) ||
            (apiKey.isNotBlank() && waitForInternetBriefly(appContext, LTE_WAKE_WAIT_MS))
        if (apiKey.isNotBlank() && hasDirectNet) {
            return transcribeDirectlyOverInternet(appContext, direct, apiKey, jargon, onItemSent)
        }

        val reason = when {
            apiKey.isBlank() && hasDirectNet ->
                "Open Stow on phone to sync key"
            else -> nodes.missingReason
        }
        return FlushResult.Waiting(reason, eligible.size, 0)
    }

    /**
     * A recording Groq heard nothing in is deleted on the watch only when it is this
     * short. Anything longer might be speech too quiet to transcribe, so it is kept for
     * the phone. Exposed for unit tests.
     */
    internal const val NO_SPEECH_DROP_MAX_SECONDS = 10

    internal fun dropOnNoSpeech(durationSeconds: Int): Boolean =
        durationSeconds <= NO_SPEECH_DROP_MAX_SECONDS

    /** One status line for a run that transcribed some notes and heard nothing in others. */
    internal fun noSpeechSuffix(noSpeechCount: Int): String = when {
        noSpeechCount <= 0 -> ""
        noSpeechCount == 1 -> " · 1 had no speech"
        else -> " · $noSpeechCount had no speech"
    }

    /** The recordings the watch may still send to Groq on its own. Exposed for unit tests. */
    internal fun directCandidates(items: List<WearPendingQueue.Item>): List<WearPendingQueue.Item> =
        items.filter { !it.directRejected }

    private fun streamAudioToPhone(
        appContext: Context,
        nodeId: String,
        eligible: List<WearPendingQueue.Item>,
        onItemSent: (WearPendingQueue.Item) -> Unit
    ): FlushResult {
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

            val path = WearProtocol.buildAudioChannelPath(
                noteId = item.noteId,
                durationSeconds = item.durationSeconds,
                target = item.target,
                expectedBytes = file.length(),
                recordedAtMillis = item.recordedAtMillis
            )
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
                // Close only OutputStream so Play Services flushes to EOF cleanly before
                // the phone closes the channel on its side.
                out.use { output ->
                    FileInputStream(file).use { input ->
                        input.copyTo(output, bufferSize = 16 * 1024)
                    }
                    output.flush()
                }

                awaitingAckAtElapsed[item.noteId] = SystemClock.elapsedRealtime()
                attemptedBluetoothNoteIds.add(item.noteId)
                sentCount++
                lastNoteId = item.noteId
                onItemSent(item)
                Log.i(TAG, "Streamed watch note ${item.noteId} (${item.durationSeconds}s) to node $nodeId")
            } catch (e: Exception) {
                Log.w(TAG, "Bluetooth transfer failed for ${item.noteId}", e)
                val remaining = WearAudioQueueStore.waitingCount(appContext)
                return FlushResult.Waiting("Waiting for phone", remaining, sentCount)
            }
        }

        return FlushResult.Sent(sentCount, lastNoteId)
    }

    private fun transcribeDirectlyOverInternet(
        appContext: Context,
        eligible: List<WearPendingQueue.Item>,
        apiKey: String,
        jargon: String,
        onItemSent: (WearPendingQueue.Item) -> Unit
    ): FlushResult {
        var doneCount = 0
        var lastNoteId: String? = null
        var lastText = ""
        var lastTaskCreated = false
        var lastErrorReason: String? = null
        var noSpeechCount = 0
        val vikunjaConfig = WearConfigStore.getVikunjaConfig(appContext)

        for (item in eligible) {
            val file = File(item.path)
            if (!file.exists() || file.length() == 0L) {
                WearAudioQueueStore.acknowledgeById(appContext, item.noteId)
                awaitingAckAtElapsed.remove(item.noteId)
                attemptedBluetoothNoteIds.remove(item.noteId)
                continue
            }

            when (val result = GroqWhisperClient.transcribeBlocking(file, apiKey, jargon)) {
                is GroqWhisperClient.Result.Success -> {
                    var taskCreatedOnWatch = false
                    val safeForWatchTask = !attemptedBluetoothNoteIds.contains(item.noteId)
                    if (item.target == WearProtocol.TARGET_TASK && vikunjaConfig != null && safeForWatchTask) {
                        when (
                            val taskRes = VikunjaTaskClient.createTask(
                                config = vikunjaConfig,
                                transcript = result.parsed.text,
                                noteId = item.noteId,
                                reconcileBeforeCreate = true
                            )
                        ) {
                            is VikunjaTaskClient.Result.Created -> {
                                taskCreatedOnWatch = true
                                Log.i(TAG, "Created Vikunja task ${taskRes.taskId ?: ""} from watch note ${item.noteId}")
                            }
                            is VikunjaTaskClient.Result.Failed -> {
                                Log.w(TAG, "Direct watch Vikunja task failed for ${item.noteId}: ${taskRes.message}")
                            }
                        }
                    }
                    val completed = WearProtocol.CompletedTranscript(
                        noteId = item.noteId,
                        rawText = result.parsed.text,
                        durationSeconds = item.durationSeconds,
                        timestampMillis = item.recordedAtMillis,
                        model = result.model,
                        avgLogprob = result.parsed.avgLogprob,
                        maxNoSpeechProb = result.parsed.maxNoSpeechProb,
                        maxCompressionRatio = result.parsed.maxCompressionRatio,
                        target = item.target,
                        taskCreatedOnWatch = taskCreatedOnWatch,
                        // This note's requests, plus earlier ones that produced no note.
                        groqRequests = WearProtocol.addRequests(
                            WearAudioQueueStore.unreportedRequests(appContext),
                            result.requests
                        )
                    )
                    // Never delete the watch's .m4a unless the transcript commit() succeeded on disk.
                    if (!WearCompletedTranscriptStore.enqueue(appContext, completed)) {
                        Log.e(TAG, "Failed persisting completed transcript for ${item.noteId}; keeping audio")
                        WearAudioQueueStore.addUnreportedRequests(appContext, result.requests)
                        val remaining = WearAudioQueueStore.waitingCount(appContext)
                        return FlushResult.Waiting("Storage full on watch", remaining, doneCount)
                    }
                    WearAudioQueueStore.clearUnreportedRequests(appContext)
                    WearAudioQueueStore.acknowledgeById(appContext, item.noteId)
                    awaitingAckAtElapsed.remove(item.noteId)
                    attemptedBluetoothNoteIds.remove(item.noteId)

                    doneCount++
                    lastNoteId = item.noteId
                    lastText = result.parsed.text
                    lastTaskCreated = taskCreatedOnWatch
                    onItemSent(item)
                    Log.i(TAG, "Transcribed watch note ${item.noteId} directly via ${result.model}")
                }
                is GroqWhisperClient.Result.NoSpeech -> {
                    // Groq listened and heard nothing. Until 2.9.0 this stayed queued as a
                    // failure, blocked every note behind it and was sent again on every
                    // flush, a request each time. It is finished: nothing to save.
                    // A few seconds of nothing is a stray tap and is dropped. A longer one
                    // is parked instead: the watch does not send it to Groq again, and the
                    // phone gets one more try at it over Bluetooth before it is let go.
                    WearAudioQueueStore.addUnreportedRequests(appContext, result.requests)
                    if (dropOnNoSpeech(item.durationSeconds)) {
                        WearAudioQueueStore.acknowledgeById(appContext, item.noteId)
                        awaitingAckAtElapsed.remove(item.noteId)
                        attemptedBluetoothNoteIds.remove(item.noteId)
                        Log.i(TAG, "No speech in watch note ${item.noteId}; dropped it")
                    } else {
                        WearAudioQueueStore.markDirectRejected(appContext, item.noteId)
                        Log.i(TAG, "No speech in watch note ${item.noteId} (${item.durationSeconds}s); kept for the phone")
                    }
                    noSpeechCount++
                }
                is GroqWhisperClient.Result.Failure -> {
                    Log.w(TAG, "Direct Groq upload failed for ${item.noteId}: ${result.message}")
                    WearAudioQueueStore.addUnreportedRequests(appContext, result.requests)
                    lastErrorReason = result.message
                    if (result.itemSpecific && !result.retryable) {
                        // This one recording is the problem. Park it so it is not sent to
                        // Groq again, and carry on so later notes are never stranded.
                        WearAudioQueueStore.markDirectRejected(appContext, item.noteId)
                        continue
                    }
                    val remaining = WearAudioQueueStore.waitingCount(appContext)
                    return FlushResult.Waiting(result.message, remaining, doneCount)
                }
            }
        }

        if (doneCount == 0 && noSpeechCount == 0 && lastErrorReason != null) {
            val remaining = WearAudioQueueStore.waitingCount(appContext)
            return FlushResult.Waiting(lastErrorReason, remaining, 0)
        }

        // Best-effort immediate sync over Cloud Sync or Bluetooth if a phone node is reachable.
        var syncedLastNote = false
        val postNodes = findPhoneNodes(appContext)
        if (postNodes.anyReachableNodeId != null) {
            val syncedIds = syncCompletedTranscriptsToPhone(
                appContext,
                postNodes.anyReachableNodeId,
                postNodes.nearbyNodeId,
                forceRetry = true,
                nowElapsed = SystemClock.elapsedRealtime()
            )
            syncedLastNote = lastNoteId != null && lastNoteId in syncedIds
        }

        return FlushResult.TranscribedDirectly(
            count = doneCount,
            lastNoteId = lastNoteId,
            lastText = lastText,
            syncedToPhone = syncedLastNote,
            taskCreatedOnWatch = lastTaskCreated,
            noSpeechCount = noSpeechCount
        )
    }

    private fun syncCompletedTranscriptsToPhone(
        appContext: Context,
        anyReachableNodeId: String,
        nearbyNodeId: String?,
        forceRetry: Boolean,
        nowElapsed: Long
    ): Set<String> {
        val pending = WearCompletedTranscriptStore.load(appContext)
        if (pending.isEmpty()) return emptySet()
        val messageClient = Wearable.getMessageClient(appContext)
        val channelClient = Wearable.getChannelClient(appContext)
        val sentIds = linkedSetOf<String>()

        for (item in pending) {
            if (!forceRetry && isAwaitingFreshSyncAck(item.noteId, nowElapsed)) continue
            val payload = WearProtocol.encodeTranscript(item)
            try {
                if (payload.size <= WearProtocol.MAX_MESSAGE_BYTES) {
                    Tasks.await(
                        messageClient.sendMessage(anyReachableNodeId, WearProtocol.TRANSCRIPT_MESSAGE_PATH, payload),
                        MESSAGE_TIMEOUT_SECONDS,
                        TimeUnit.SECONDS
                    )
                } else if (nearbyNodeId != null) {
                    // Exceeds GMS MessageClient 100 KB limit: stream over Bluetooth ChannelClient.
                    val path = WearProtocol.buildTranscriptChannelPath(item.noteId)
                    val channel = Tasks.await(
                        channelClient.openChannel(nearbyNodeId, path),
                        CHANNEL_TIMEOUT_SECONDS,
                        TimeUnit.SECONDS
                    )
                    val out = Tasks.await(
                        channelClient.getOutputStream(channel),
                        CHANNEL_TIMEOUT_SECONDS,
                        TimeUnit.SECONDS
                    )
                    out.use { output ->
                        output.write(payload)
                        output.flush()
                    }
                } else {
                    Log.w(TAG, "Standalone transcript ${item.noteId} exceeds 90 KB; waiting for Bluetooth")
                    continue
                }
                awaitingSyncAckAtElapsed[item.noteId] = SystemClock.elapsedRealtime()
                sentIds.add(item.noteId)
                Log.i(TAG, "Pushed standalone transcript ${item.noteId} (${payload.size}B) to phone")
            } catch (e: Exception) {
                Log.w(TAG, "Could not sync standalone transcript ${item.noteId} yet", e)
            }
        }
        return sentIds
    }

    private fun waitForInternetBriefly(context: Context, timeoutMs: Long): Boolean {
        if (isDirectInternetAvailable(context)) return true
        val cm = try {
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        } catch (_: Exception) {
            return false
        }
        val latch = CountDownLatch(1)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                ) {
                    latch.countDown()
                }
            }
        }
        return try {
            cm.registerDefaultNetworkCallback(callback)
            if (isDirectInternetAvailable(context)) return true
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            isDirectInternetAvailable(context)
        } catch (_: Exception) {
            false
        } finally {
            try {
                cm.unregisterNetworkCallback(callback)
            } catch (_: Exception) {
            }
        }
    }

    private fun isDirectInternetAvailable(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Exception) {
            false
        }
    }

    private fun findPhoneNodes(context: Context): PhoneNodes {
        return try {
            val capInfo = Tasks.await(
                Wearable.getCapabilityClient(context)
                    .getCapability(WearProtocol.CAPABILITY_PHONE_RECEIVER, CapabilityClient.FILTER_REACHABLE),
                CAPABILITY_TIMEOUT_SECONDS,
                TimeUnit.SECONDS
            )
            val nearby = capInfo.nodes.firstOrNull { it.isNearby }?.id
            val any = nearby ?: capInfo.nodes.firstOrNull()?.id
            if (any != null) {
                PhoneNodes(nearbyNodeId = nearby, anyReachableNodeId = any, missingReason = "Waiting for phone")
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
                val reason = if (connected.isNotEmpty()) "Update Stow on phone" else "Waiting for phone"
                PhoneNodes(nearbyNodeId = null, anyReachableNodeId = null, missingReason = reason)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Phone node lookup failed", e)
            PhoneNodes(nearbyNodeId = null, anyReachableNodeId = null, missingReason = "Waiting for phone")
        }
    }
}
