package io.github.mds08011.stow.wear

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import io.github.mds08011.stow.wearcommon.WearPendingQueue
import io.github.mds08011.stow.wearcommon.WearProtocol
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Foreground microphone and transfer service for Stow Wear.
 *
 * Records 16 kHz mono AAC (.m4a) locally, attaches a Wear Ongoing Activity so the user can
 * lower their wrist mid-note and tap the mic indicator to return, checkpoints every recording
 * into [WearAudioQueueStore], and sends it to Phone Stow over Bluetooth or directly to Groq
 * over LTE/Wi-Fi when the phone is left behind.
 */
class WearRecordingService : Service() {

    private var mediaRecorder: MediaRecorder? = null
    private var currentFile: File? = null
    private var currentNoteId: String? = null
    private var currentTarget: String = WearProtocol.TARGET_NOTE
    private var recordStartElapsed = 0L
    private var recordStartWallMillis = 0L
    private var wakeLock: PowerManager.WakeLock? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val transferExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "stow-wear-transfer")
    }

    @Volatile
    private var isRecording = false
    @Volatile
    private var isSending = false
    @Volatile
    private var needsReflush = false
    @Volatile
    private var pendingForceRetry = false
    private var lastStartId = 0

    companion object {
        private const val TAG = "StowWearService"
        private const val CHANNEL_ID = "StowWearChannel"
        private const val NOTIFICATION_ID = 101
        private const val WAKELOCK_TIMEOUT_MS = 10L * 60 * 1000
        private const val TRANSFER_INTERRUPTED_DETAIL = "Transfer interrupted"
        private const val NO_SPEECH_STATUS = "No speech heard"

        const val ACTION_START = "io.github.mds08011.stow.wear.ACTION_START"
        const val ACTION_STOP = "io.github.mds08011.stow.wear.ACTION_STOP"
        const val ACTION_RETRY_PENDING = "io.github.mds08011.stow.wear.ACTION_RETRY_PENDING"
        const val EXTRA_FORCE_RETRY = "extra_force_retry"
        const val EXTRA_TARGET = "extra_target"
        const val BROADCAST_STATE = "io.github.mds08011.stow.wear.STATE_UPDATE"

        @Volatile
        var liveTargetMode: String = WearProtocol.TARGET_NOTE
            private set

        fun toggleTargetMode() {
            liveTargetMode = if (liveTargetMode == WearProtocol.TARGET_TASK) {
                WearProtocol.TARGET_NOTE
            } else {
                WearProtocol.TARGET_TASK
            }
        }

        const val LIVE_IDLE = "idle"
        const val LIVE_RECORDING = "recording"
        const val LIVE_SENDING = "sending"

        @Volatile
        var liveState: String = LIVE_IDLE
            private set

        @Volatile
        var liveStartElapsed: Long = 0L
            private set

        @Volatile
        var liveStatusText: String = "Tap to record"
            private set

        /** Full transcript text from standalone LTE mode (or snippet from phone) for tap-to-read. */
        @Volatile
        var liveLastTranscript: String? = null
            private set

        @Volatile
        var liveLastNoteId: String? = null
            private set

        /** Note id for which a definitive phone reply has already updated [liveStatusText]. */
        @Volatile
        private var livePhoneStatusNoteId: String? = null

        fun isCapturing(): Boolean = liveState == LIVE_RECORDING

        fun onPhoneStatus(context: Context, status: WearProtocol.WatchStatus) {
            if (status.state == WearProtocol.STATUS_SYNCED) {
                PhoneTransferClient.markTranscriptSynced(status.noteId)
                WearCompletedTranscriptStore.removeById(context, status.noteId)
                if (liveState != LIVE_RECORDING) {
                    val snippet = if (liveLastNoteId == status.noteId) {
                        liveLastTranscript?.let { WearProtocol.previewSnippet(it, maxLen = 72) }
                    } else {
                        null
                    }
                    liveStatusText = if (!snippet.isNullOrBlank()) {
                        "Synced: $snippet"
                    } else {
                        "Synced to phone"
                    }
                }
                broadcastUpdate(context)
                WearSurfaceUpdater.refreshAll(context)
                return
            }

            // Strictly allowlist phone statuses that confirm Phone Stow durably owns the audio.
            // Never delete watch audio on STATUS_ERROR or any unknown status.
            if (WearProtocol.isWatchAudioDeletionAllowed(status.state)) {
                PhoneTransferClient.markAcknowledged(status.noteId)
                WearAudioQueueStore.acknowledgeById(context, status.noteId)
            } else {
                PhoneTransferClient.clearAwaitingAck(status.noteId)
            }

            val text = when (status.state) {
                WearProtocol.STATUS_RECEIVED -> "On phone · transcribing…"
                WearProtocol.STATUS_TRANSCRIBING -> "Transcribing on phone…"
                WearProtocol.STATUS_DONE -> {
                    val snippet = status.detail.takeIf { it.isNotBlank() }
                    if (snippet != null) "Done: $snippet" else "Done · ready on phone"
                }
                WearProtocol.STATUS_QUEUED ->
                    status.detail.ifBlank { "Queued on phone (offline)" }
                WearProtocol.STATUS_ERROR ->
                    status.detail.ifBlank { "Phone error — open Stow" }
                else -> return
            }

            val currentNote = liveLastNoteId
            if (liveState != LIVE_RECORDING && (currentNote == null || currentNote == status.noteId)) {
                livePhoneStatusNoteId = status.noteId
                liveStatusText = text
                if (status.state == WearProtocol.STATUS_DONE && status.detail.isNotBlank()) {
                    liveLastTranscript = status.detail
                }
            }
            if (status.state == WearProtocol.STATUS_DONE) {
                vibrateDone(context)
            }
            broadcastUpdate(context)
            WearSurfaceUpdater.refreshAll(context)
        }

        fun notifyAutoFlushResult(context: Context, result: PhoneTransferClient.FlushResult) {
            if (liveState == LIVE_RECORDING) return
            when (result) {
                is PhoneTransferClient.FlushResult.Sent -> {
                    if (result.count > 0 && result.lastNoteId != livePhoneStatusNoteId) {
                        liveLastNoteId = result.lastNoteId
                        liveStatusText = if (result.count == 1) {
                            "Sent · transcribing on phone…"
                        } else {
                            "Sent ${result.count} notes to phone"
                        }
                    }
                }
                is PhoneTransferClient.FlushResult.SyncedTranscripts -> {
                    liveStatusText = if (result.count == 1) {
                        "Syncing 1 note to phone…"
                    } else {
                        "Syncing ${result.count} notes to phone…"
                    }
                }
                is PhoneTransferClient.FlushResult.TranscribedDirectly -> {
                    if (result.count > 0) {
                        liveLastNoteId = result.lastNoteId
                        liveLastTranscript = result.lastText
                        val prefix = when {
                            result.taskCreatedOnWatch -> "Task saved: "
                            result.syncedToPhone -> "Done: "
                            else -> "Done (LTE): "
                        }
                        liveStatusText = prefix + WearProtocol.previewSnippet(result.lastText, maxLen = 72) +
                            PhoneTransferClient.noSpeechSuffix(result.noSpeechCount)
                        vibrateDone(context)
                    } else if (result.noSpeechCount > 0) {
                        liveStatusText = NO_SPEECH_STATUS
                    }
                }
                is PhoneTransferClient.FlushResult.Waiting -> {
                    if (result.remaining > 0) {
                        liveStatusText = "${result.reason} (${result.remaining} queued)"
                    }
                }
            }
            broadcastUpdate(context)
            WearSurfaceUpdater.refreshAll(context)
        }

        internal fun broadcastUpdate(context: Context) {
            val intent = Intent(BROADCAST_STATE).setPackage(context.packageName)
            context.sendBroadcast(intent)
        }

        private fun vibrator(context: Context): Vibrator? = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)
                    ?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
        } catch (_: Exception) {
            null
        }

        private fun vibrateStart(context: Context) {
            try {
                vibrator(context)?.vibrate(
                    VibrationEffect.createOneShot(25L, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } catch (_: Exception) {
            }
        }

        private fun vibrateStop(context: Context) {
            try {
                vibrator(context)?.vibrate(
                    VibrationEffect.createWaveform(longArrayOf(0L, 20L, 45L, 20L), -1)
                )
            } catch (_: Exception) {
            }
        }

        private fun vibrateDone(context: Context) {
            try {
                vibrator(context)?.vibrate(
                    VibrationEffect.createOneShot(45L, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } catch (_: Exception) {
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_START -> startRecording(
                WearProtocol.sanitizeTarget(intent.getStringExtra(EXTRA_TARGET) ?: liveTargetMode)
            )
            ACTION_STOP -> stopRecording()
            ACTION_RETRY_PENDING -> retryPending(
                forceRetry = intent.getBooleanExtra(EXTRA_FORCE_RETRY, true)
            )
            else -> {
                if (!isRecording && !isSending) stopSelf(lastStartId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        if (isRecording) {
            try {
                mediaRecorder?.release()
            } catch (_: Exception) {
            }
            mediaRecorder = null
            isRecording = false
        }
        isSending = false
        needsReflush = false
        settleState()
        broadcastUpdate(this)
        WearSurfaceUpdater.refreshAll(this)
        releaseWakeLock()
        transferExecutor.shutdown()
        super.onDestroy()
    }

    private fun startRecording(target: String = WearProtocol.TARGET_NOTE) {
        if (isRecording) return
        currentTarget = WearProtocol.sanitizeTarget(target)
        createNotificationChannel()
        acquireWakeLock()

        val startElapsed = SystemClock.elapsedRealtime()
        val notification = buildRecordingNotification(startElapsed)
        try {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } catch (e: Exception) {
            Log.e(TAG, "Could not enter microphone foreground state", e)
            liveStatusText = "Could not start mic"
            restoreSendingNotificationIfNeeded()
            settleState()
            broadcastUpdate(this)
            WearSurfaceUpdater.refreshAll(this)
            stopIfIdle()
            return
        }

        val noteId = "w_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
        val file = File(WearAudioQueueStore.audioDir(this), "audio_$noteId.m4a")

        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

        try {
            recorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioChannels(1)
                setAudioSamplingRate(WearProtocol.CAPTURE_SAMPLE_RATE)
                setAudioEncodingBitRate(WearProtocol.CAPTURE_BIT_RATE)
                setOutputFile(file.absolutePath)
                prepare()
                start()
            }
            mediaRecorder = recorder
            currentFile = file
            currentNoteId = noteId
            recordStartElapsed = startElapsed
            recordStartWallMillis = System.currentTimeMillis()
            isRecording = true
            liveStartElapsed = startElapsed
            liveState = LIVE_RECORDING
            liveLastTranscript = null
            liveStatusText = "Recording…"
            vibrateStart(this)
            broadcastUpdate(this)
            WearSurfaceUpdater.refreshAll(this)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start watch recording", e)
            try {
                recorder.release()
            } catch (_: Exception) {
            }
            file.delete()
            mediaRecorder = null
            currentFile = null
            currentNoteId = null
            isRecording = false
            liveStatusText = "Mic error — try again"
            restoreSendingNotificationIfNeeded()
            settleState()
            broadcastUpdate(this)
            WearSurfaceUpdater.refreshAll(this)
            stopIfIdle()
        }
    }

    private fun stopRecording() {
        if (!isRecording) {
            stopIfIdle()
            return
        }

        val durationSeconds = ((SystemClock.elapsedRealtime() - recordStartElapsed) / 1000L)
            .toInt()
            .coerceAtLeast(1)
        val file = currentFile
        val noteId = currentNoteId

        try {
            mediaRecorder?.apply {
                stop()
                release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "MediaRecorder stop failed", e)
            try {
                mediaRecorder?.release()
            } catch (_: Exception) {
            }
            file?.delete()
            mediaRecorder = null
            currentFile = null
            currentNoteId = null
            isRecording = false
            liveStatusText = "Recording too short"
            restoreSendingNotificationIfNeeded()
            settleState()
            broadcastUpdate(this)
            WearSurfaceUpdater.refreshAll(this)
            stopIfIdle()
            return
        }

        mediaRecorder = null
        currentFile = null
        currentNoteId = null
        val capturedAtMillis = recordStartWallMillis.takeIf { it > 0L } ?: System.currentTimeMillis()
        recordStartWallMillis = 0L
        isRecording = false

        if (file == null || !file.exists() || file.length() == 0L || noteId == null) {
            file?.delete()
            liveStatusText = "Empty recording"
            restoreSendingNotificationIfNeeded()
            settleState()
            broadcastUpdate(this)
            WearSurfaceUpdater.refreshAll(this)
            stopIfIdle()
            return
        }

        val saved = WearAudioQueueStore.enqueue(
            this,
            WearPendingQueue.Item(
                noteId = noteId,
                path = file.absolutePath,
                durationSeconds = durationSeconds,
                recordedAtMillis = capturedAtMillis,
                target = currentTarget
            )
        )
        currentTarget = WearProtocol.TARGET_NOTE
        if (!saved) {
            liveStatusText = "Storage full — could not save"
            restoreSendingNotificationIfNeeded()
            settleState()
            broadcastUpdate(this)
            WearSurfaceUpdater.refreshAll(this)
            stopIfIdle()
            return
        }
        vibrateStop(this)
        liveLastNoteId = noteId
        flushPendingAsync(forceRetry = false)
    }

    private fun retryPending(forceRetry: Boolean) {
        if (isRecording) return
        createNotificationChannel()
        acquireWakeLock()
        try {
            startForeground(
                NOTIFICATION_ID,
                buildSendingNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not enter dataSync foreground state", e)
            releaseWakeLock()
            stopIfIdle()
            return
        }
        val nothingWaiting = WearAudioQueueStore.waitingCount(this) == 0 &&
            WearCompletedTranscriptStore.pendingCount(this) == 0
        if (nothingWaiting) {
            liveStatusText = "Tap to record"
            settleState()
            broadcastUpdate(this)
            WearSurfaceUpdater.refreshAll(this)
            stopIfIdle()
            return
        }
        flushPendingAsync(forceRetry = forceRetry)
    }

    private fun flushPendingAsync(forceRetry: Boolean) {
        if (isSending) {
            needsReflush = true
            if (forceRetry) pendingForceRetry = true
            settleState()
            liveStatusText = "Sending…"
            updateNotification(buildSendingNotification())
            broadcastUpdate(this)
            WearSurfaceUpdater.refreshAll(this)
            return
        }

        isSending = true
        needsReflush = false
        pendingForceRetry = false
        liveState = LIVE_SENDING
        liveStatusText = "Sending…"
        updateNotification(buildSendingNotification())
        broadcastUpdate(this)
        WearSurfaceUpdater.refreshAll(this)

        transferExecutor.execute {
            var lastResult: PhoneTransferClient.FlushResult = PhoneTransferClient.FlushResult.Sent(0, null)
            var runForce = forceRetry
            try {
                while (true) {
                    lastResult = PhoneTransferClient.flushQueue(
                        context = this,
                        forceRetryAwaitingAck = runForce
                    )
                    if (!needsReflush) break
                    needsReflush = false
                    runForce = pendingForceRetry
                    pendingForceRetry = false
                }
            } catch (e: Exception) {
                Log.w(TAG, "Unexpected error while flushing watch queue", e)
                val remaining = WearAudioQueueStore.waitingCount(this)
                lastResult = PhoneTransferClient.FlushResult.Waiting("Waiting for phone", remaining, 0)
            } finally {
                mainHandler.post {
                    isSending = false
                    if (needsReflush && !isRecording) {
                        val nextForce = pendingForceRetry
                        needsReflush = false
                        pendingForceRetry = false
                        flushPendingAsync(forceRetry = nextForce)
                        return@post
                    }
                    if (!isRecording) {
                        when (val result = lastResult) {
                            is PhoneTransferClient.FlushResult.Sent -> {
                                if (result.count > 0 && result.lastNoteId != livePhoneStatusNoteId) {
                                    liveLastNoteId = result.lastNoteId
                                    liveStatusText = if (result.count == 1) {
                                        "Sent · transcribing on phone…"
                                    } else {
                                        "Sent ${result.count} notes to phone"
                                    }
                                }
                            }
                            is PhoneTransferClient.FlushResult.SyncedTranscripts -> {
                                liveStatusText = if (result.count == 1) {
                                    "Syncing 1 note to phone…"
                                } else {
                                    "Syncing ${result.count} notes to phone…"
                                }
                            }
                            is PhoneTransferClient.FlushResult.TranscribedDirectly -> {
                                if (result.count > 0) {
                                    liveLastNoteId = result.lastNoteId
                                    liveLastTranscript = result.lastText
                                    val prefix = when {
                                        result.taskCreatedOnWatch -> "Task saved: "
                                        result.syncedToPhone -> "Done: "
                                        else -> "Done (LTE): "
                                    }
                                    liveStatusText = prefix + WearProtocol.previewSnippet(result.lastText, maxLen = 72) +
                                        PhoneTransferClient.noSpeechSuffix(result.noSpeechCount)
                                    vibrateDone(this@WearRecordingService)
                                } else if (result.noSpeechCount > 0) {
                                    liveStatusText = NO_SPEECH_STATUS
                                }
                            }
                            is PhoneTransferClient.FlushResult.Waiting -> {
                                liveStatusText = "${result.reason} (${result.remaining} queued)"
                            }
                        }
                    }
                    settleState()
                    broadcastUpdate(this)
                    WearSurfaceUpdater.refreshAll(this)
                    stopIfIdle()
                }
            }
        }
    }

    private fun restoreSendingNotificationIfNeeded() {
        if (!isRecording && isSending) {
            updateNotification(buildSendingNotification())
        }
    }

    private fun settleState() {
        liveState = when {
            isRecording -> LIVE_RECORDING
            isSending -> LIVE_SENDING
            else -> LIVE_IDLE
        }
    }

    private fun stopIfIdle() {
        if (isRecording || isSending) return
        releaseWakeLock()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf(lastStartId)
    }

    private fun buildRecordingNotification(startElapsed: Long): Notification {
        val touchIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, WearMainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Stow")
            .setContentText("Recording")
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(touchIntent)

        try {
            val ongoingStatus = Status.Builder()
                .addTemplate("Recording #time#")
                .addPart("time", Status.StopwatchPart(startElapsed))
                .build()
            val ongoingActivity = OngoingActivity.Builder(applicationContext, NOTIFICATION_ID, builder)
                .setStaticIcon(R.drawable.ic_stat_mic)
                .setTouchIntent(touchIntent)
                .setStatus(ongoingStatus)
                .build()
            ongoingActivity.apply(applicationContext)
        } catch (e: Exception) {
            Log.w(TAG, "OngoingActivity setup skipped", e)
        }

        return builder.build()
    }

    private fun buildSendingNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Stow")
            .setContentText("Sending / transcribing…")
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setOngoing(true)
            .build()

    private fun updateNotification(notification: Notification) {
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIFICATION_ID, notification)
        } catch (_: Exception) {
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Stow Wear Recording",
                NotificationManager.IMPORTANCE_LOW
            )
        )
    }

    private fun acquireWakeLock() {
        try {
            val wl = wakeLock ?: (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StowWear:Record")
                .apply { setReferenceCounted(false) }
                .also { wakeLock = it }
            wl.acquire(WAKELOCK_TIMEOUT_MS)
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
    }
}
