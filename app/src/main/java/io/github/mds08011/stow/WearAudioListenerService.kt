package io.github.mds08011.stow

import android.content.Context
import android.os.PowerManager
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import io.github.mds08011.stow.wearcommon.WearProtocol
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * Receives 16 kHz mono AAC recordings streamed from Stow Wear over Wearable ChannelClient
 * and hands them into [RecordingService] for Groq transcription and History storage.
 *
 * Streams synchronously on WearableListenerService's background HandlerThread while holding
 * a bounded WakeLock so GMSCore keeps the service bound and the CPU stays awake until the
 * file is safely on disk and handed to [RecordingService].
 */
class WearAudioListenerService : WearableListenerService() {

    companion object {
        private const val TAG = "StowWearListener"
        private const val PREF_RECENT_WATCH_IDS = "recent_watch_note_ids"
        private const val MAX_RECENT_IDS = 32
        private const val STREAM_TIMEOUT_SECONDS = 20L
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

    override fun onChannelOpened(channel: ChannelClient.Channel) {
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
            val prefs = appContext.getSharedPreferences(RecordingService.PREFS_NAME, Context.MODE_PRIVATE)
            if (isDuplicateNoteId(prefs.getString(PREF_RECENT_WATCH_IDS, null), meta.noteId)) {
                Log.i(TAG, "Ignoring duplicate watch note ${meta.noteId}")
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

                if (totalBytes <= 0L) {
                    partFile.delete()
                    WearStatusSender.send(
                        appContext,
                        nodeId,
                        meta.noteId,
                        WearProtocol.STATUS_ERROR,
                        "Empty watch recording"
                    )
                    return
                }

                if (destFile.exists()) destFile.delete()
                if (!partFile.renameTo(destFile)) {
                    partFile.copyTo(destFile, overwrite = true)
                    partFile.delete()
                }

                val updatedIds = recordNoteId(prefs.getString(PREF_RECENT_WATCH_IDS, null), meta.noteId)
                prefs.edit().putString(PREF_RECENT_WATCH_IDS, updatedIds).apply()

                Log.i(TAG, "Received watch note ${meta.noteId} ($totalBytes bytes, ${meta.durationSeconds}s)")
                WearStatusSender.send(appContext, nodeId, meta.noteId, WearProtocol.STATUS_RECEIVED)

                RecordingService.ingestWatchAudio(
                    context = appContext,
                    file = destFile,
                    durationSeconds = meta.durationSeconds,
                    noteId = meta.noteId,
                    nodeId = nodeId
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

    private fun closeQuietly(channelClient: ChannelClient, channel: ChannelClient.Channel) {
        try {
            channelClient.close(channel)
        } catch (_: Exception) {
        }
    }
}
