package io.github.mds08011.stow

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import io.github.mds08011.stow.wearcommon.WearProtocol
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * Receives two kinds of watch-originated handoffs from Stow Wear:
 * 1. Raw 16 kHz mono AAC recordings over Wearable ChannelClient (Bluetooth-tethered mode),
 *    handed into [RecordingService] for Groq transcription.
 * 2. Completed transcripts over Wearable MessageClient (standalone LTE/Wi-Fi mode), saved
 *    directly into [TranscriptionHistory] with a "Transcription ready" + Copy notification.
 *
 * Streams synchronously on WearableListenerService's background HandlerThread while holding
 * a bounded WakeLock so GMSCore keeps the service bound and the CPU stays awake until the
 * file is safely on disk.
 */
class WearAudioListenerService : WearableListenerService() {

    companion object {
        private const val TAG = "StowWearListener"
        private const val PREF_RECENT_AUDIO_IDS = "recent_watch_audio_ids"
        private const val PREF_RECENT_TRANSCRIPT_IDS = "recent_watch_transcript_ids"
        private const val MAX_RECENT_IDS = 32
        private const val STREAM_TIMEOUT_SECONDS = 20L
        private const val MAX_TRANSCRIPT_STREAM_BYTES = 2 * 1024 * 1024
        private const val WAKELOCK_TIMEOUT_MS = 2L * 60 * 1000

        internal fun isDuplicateNoteId(csv: String?, noteId: String): Boolean {
            if (csv.isNullOrBlank() || noteId.isBlank()) return false
            return csv.split(',').any { it == noteId }
        }

        internal fun recordNoteId(csv: String?, noteId: String, maxSize: Int = MAX_RECENT_IDS): String {
            val existing = csv.orEmpty().split(',').filter { it.isNotBlank() && it != noteId }
            val combined = existing + noteId
            return combined.takeLast(maxSize).joinToString(",")
        }
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        if (messageEvent.path != WearProtocol.TRANSCRIPT_MESSAGE_PATH) return
        val transcript = WearProtocol.decodeTranscript(messageEvent.data) ?: return
        handleStandaloneTranscript(transcript, messageEvent.sourceNodeId)
    }

    @android.annotation.SuppressLint("ApplySharedPref")
    private fun handleStandaloneTranscript(
        transcript: WearProtocol.CompletedTranscript,
        nodeId: String
    ) {
        val appContext = applicationContext
        val prefs = appContext.getSharedPreferences(RecordingService.PREFS_NAME, Context.MODE_PRIVATE)

        if (isDuplicateNoteId(prefs.getString(PREF_RECENT_TRANSCRIPT_IDS, null), transcript.noteId)) {
            Log.i(TAG, "Ignoring duplicate standalone watch transcript ${transcript.noteId}")
            WearStatusSender.send(appContext, nodeId, transcript.noteId, WearProtocol.STATUS_SYNCED)
            return
        }

        val entry = TranscriptionHistory.add(
            context = appContext,
            rawText = transcript.rawText,
            polishedText = null,
            durationSeconds = transcript.durationSeconds,
            timestampMillis = transcript.timestampMillis.takeIf { it > 0L } ?: System.currentTimeMillis(),
            routeLabel = WearProtocol.WATCH_STANDALONE_ROUTE_LABEL,
            routeSampleRate = WearProtocol.CAPTURE_SAMPLE_RATE,
            avgLogprob = transcript.avgLogprob,
            maxNoSpeechProb = transcript.maxNoSpeechProb,
            maxCompressionRatio = transcript.maxCompressionRatio,
            audioPath = null,
            model = transcript.model.ifBlank { null }
        ) ?: run {
            WearStatusSender.send(appContext, nodeId, transcript.noteId, WearProtocol.STATUS_SYNCED)
            return
        }
        if (!TranscriptionHistory.flush()) {
            Log.e(TAG, "History disk flush failed for standalone note ${transcript.noteId}; withholding SYNCED ACK")
            return
        }

        val updatedIds = recordNoteId(prefs.getString(PREF_RECENT_TRANSCRIPT_IDS, null), transcript.noteId)
        prefs.edit().putString(PREF_RECENT_TRANSCRIPT_IDS, updatedIds).commit()

        WearStatusSender.send(appContext, nodeId, transcript.noteId, WearProtocol.STATUS_SYNCED)
        WearConfigSync.sync(appContext)
        WebhookDropClient.enqueueWatchTranscript(
            context = appContext,
            noteId = transcript.noteId,
            text = transcript.rawText,
            recordedAtMillis = entry.timestampMillis,
            durationSeconds = transcript.durationSeconds,
            route = WearProtocol.WATCH_STANDALONE_ROUTE_LABEL,
            model = transcript.model,
            target = transcript.target,
            taskCreatedOnWatch = transcript.taskCreatedOnWatch
        )
        Log.i(TAG, "Synced standalone watch note ${transcript.noteId} into History (${entry.id})")

        val phoneBusy = RecordingService.liveState != RecordingService.LIVE_IDLE || RecordingService.uploadInFlight
        val uiVisible = prefs.getBoolean(RecordingService.PREF_UI_VISIBLE, false)

        if (!phoneBusy) {
            prefs.edit()
                .putString(RecordingService.PREF_PENDING_RESULT_ID, entry.id)
                .putBoolean(RecordingService.PREF_PENDING_RESULT_RAW_ONLY, true)
                .apply()
        }

        if (uiVisible && !phoneBusy) {
            val broadcast = Intent(RecordingService.BROADCAST_STATE).apply {
                setPackage(appContext.packageName)
                putExtra(RecordingService.EXTRA_STATE, RecordingService.STATE_SUCCESS)
                putExtra(RecordingService.EXTRA_TEXT, transcript.rawText)
                putExtra(RecordingService.EXTRA_DURATION, transcript.durationSeconds)
                putExtra(RecordingService.EXTRA_ENTRY_ID, entry.id)
                putExtra(RecordingService.EXTRA_SKIP_AUTO_POLISH, true)
            }
            appContext.sendBroadcast(broadcast)
        } else {
            if (!phoneBusy && transcript.rawText.isNotBlank()) {
                copyToClipboardAsync(appContext, transcript.rawText)
            }
            RecordingService.showResultReadyNotification(appContext, transcript.rawText, entry.id)
        }
    }

    private fun copyToClipboardAsync(context: Context, text: String) {
        Handler(Looper.getMainLooper()).post {
            try {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Transcription", text))
            } catch (e: Exception) {
                Log.w(TAG, "Background clipboard copy failed; notification Copy fallback stays available", e)
            }
        }
    }

    @android.annotation.SuppressLint("ApplySharedPref")
    override fun onChannelOpened(channel: ChannelClient.Channel) {
        val transcriptStreamNoteId = WearProtocol.parseTranscriptChannelPath(channel.path)
        if (transcriptStreamNoteId != null) {
            receiveOversizedTranscriptChannel(channel, transcriptStreamNoteId)
            return
        }
        val meta = WearProtocol.parseAudioChannelPath(channel.path) ?: return
        val appContext = applicationContext
        val nodeId = channel.nodeId
        val channelClient = Wearable.getChannelClient(appContext)
        val wakeLock = try {
            (appContext.getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Stow:WearReceive")
                .apply {
                    setReferenceCounted(false)
                    acquire(WAKELOCK_TIMEOUT_MS)
                }
        } catch (_: Exception) {
            null
        }

        try {
            // Keep watch config fresh whenever watch and phone communicate.
            WearConfigSync.sync(appContext)

            val prefs = appContext.getSharedPreferences(RecordingService.PREFS_NAME, Context.MODE_PRIVATE)
            if (isDuplicateNoteId(prefs.getString(PREF_RECENT_AUDIO_IDS, null), meta.noteId)) {
                Log.i(TAG, "Ignoring duplicate watch audio ${meta.noteId}")
                closeQuietly(channelClient, channel)
                WearStatusSender.send(appContext, nodeId, meta.noteId, WearProtocol.STATUS_RECEIVED)
                return
            }

            val audioDir = RecordingService.audioDir(appContext)
            val partFile = File(audioDir, "audio_watch_${meta.noteId}.m4a.part")
            val destFile = File(audioDir, "audio_watch_${meta.noteId}.m4a")

            try {
                val inputStream = Tasks.await(
                    channelClient.getInputStream(channel),
                    STREAM_TIMEOUT_SECONDS,
                    TimeUnit.SECONDS
                )
                var totalBytes = 0L
                inputStream.use { input ->
                    FileOutputStream(partFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            totalBytes += read
                        }
                        output.flush()
                    }
                }
                closeQuietly(channelClient, channel)

                if (totalBytes <= 0L || (meta.expectedBytes > 0L && totalBytes != meta.expectedBytes)) {
                    Log.w(
                        TAG,
                        "Rejecting incomplete watch audio ${meta.noteId} (got=$totalBytes, expected=${meta.expectedBytes})"
                    )
                    partFile.delete()
                    WearStatusSender.send(
                        appContext,
                        nodeId,
                        meta.noteId,
                        WearProtocol.STATUS_ERROR,
                        "Transfer interrupted"
                    )
                    return
                }

                if (destFile.exists()) destFile.delete()
                if (!partFile.renameTo(destFile)) {
                    partFile.copyTo(destFile, overwrite = true)
                    partFile.delete()
                }

                // Durably checkpoint phone ownership in UploadQueue BEFORE acknowledging receipt.
                val queuedItem = UploadQueue.Item(
                    path = destFile.absolutePath,
                    durationSeconds = meta.durationSeconds,
                    addedAtMillis = System.currentTimeMillis(),
                    watchNoteId = meta.noteId,
                    watchNodeId = nodeId,
                    watchTarget = meta.target,
                    recordedAtMillis = meta.recordedAtMillis
                )
                val queueCommitted = UploadQueue.updateCommit(prefs) {
                    UploadQueue.addOrMoveToBack(it, queuedItem)
                }
                if (!queueCommitted) {
                    Log.e(TAG, "Failed committing UploadQueue for watch audio ${meta.noteId}; withholding ACK")
                    WearStatusSender.send(
                        appContext,
                        nodeId,
                        meta.noteId,
                        WearProtocol.STATUS_ERROR,
                        "Phone storage full"
                    )
                    return
                }
                prefs.edit().putBoolean(RecordingService.PREF_FAILED_AUTO_SEND, true).commit()

                val updatedIds = recordNoteId(prefs.getString(PREF_RECENT_AUDIO_IDS, null), meta.noteId)
                prefs.edit().putString(PREF_RECENT_AUDIO_IDS, updatedIds).commit()

                Log.i(TAG, "Durably queued watch note ${meta.noteId} ($totalBytes bytes, ${meta.durationSeconds}s)")
                WearStatusSender.send(appContext, nodeId, meta.noteId, WearProtocol.STATUS_RECEIVED)

                RecordingService.ingestWatchAudio(
                    context = appContext,
                    file = destFile,
                    durationSeconds = meta.durationSeconds,
                    noteId = meta.noteId,
                    nodeId = nodeId,
                    target = meta.target,
                    recordedAtMillis = meta.recordedAtMillis
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed receiving watch audio ${meta.noteId}", e)
                partFile.delete()
                closeQuietly(channelClient, channel)
                WearStatusSender.send(
                    appContext,
                    nodeId,
                    meta.noteId,
                    WearProtocol.STATUS_ERROR,
                    "Transfer interrupted"
                )
            }
        } finally {
            try {
                if (wakeLock?.isHeld == true) wakeLock.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun receiveOversizedTranscriptChannel(channel: ChannelClient.Channel, noteId: String) {
        val appContext = applicationContext
        val channelClient = Wearable.getChannelClient(appContext)
        try {
            val inputStream = Tasks.await(
                channelClient.getInputStream(channel),
                STREAM_TIMEOUT_SECONDS,
                TimeUnit.SECONDS
            )
            val bytes = inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_TRANSCRIPT_STREAM_BYTES) {
                        throw IllegalStateException("Oversized transcript stream for $noteId")
                    }
                    out.write(buf, 0, read)
                }
                out.toByteArray()
            }
            closeQuietly(channelClient, channel)
            val transcript = WearProtocol.decodeTranscript(bytes) ?: return
            handleStandaloneTranscript(transcript, channel.nodeId)
        } catch (e: Exception) {
            Log.w(TAG, "Failed receiving oversized standalone transcript $noteId", e)
            closeQuietly(channelClient, channel)
        }
    }

    private fun closeQuietly(channelClient: ChannelClient, channel: ChannelClient.Channel) {
        try {
            channelClient.close(channel)
        } catch (_: Exception) {
        }
    }
}
