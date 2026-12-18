package io.github.mds08011.stow

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import android.content.pm.ServiceInfo
import io.github.mds08011.stow.wearcommon.WearProtocol
import okhttp3.*
import java.io.File
import java.io.IOException

class RecordingService : Service() {

    private var mediaRecorder: MediaRecorder? = null
    private var audioFile: File? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** One long recording at a time goes to Groq piece by piece on this thread. */
    private val pieceExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    /** The newest start command seen. See [stopIfIdle]. */
    private var lastStartId = 0
    /**
     * Notes that landed while a newer recording was under way, and so were never shown.
     * Counted into the next result's "earlier ones are in History" message.
     */
    private var landedUnseen = 0
    /** Guards the hand-off between "is an upload running" and "what does it send next". */
    private val chainLock = Any()
    private val wakeLockGuard = Any()
    private var uploadWakeLock: android.os.PowerManager.WakeLock? = null
    /** Microphone and sample rate per recording, held from stop until its note is saved. */
    private val routes = java.util.concurrent.ConcurrentHashMap<String, Pair<String?, Int?>>()
    // Shared with the re-transcribe path for its timeouts. See AudioTranscriber.client.
    private val client get() = AudioTranscriber.client
    @Volatile
    private var isRecording = false
    private var startTimeMillis = 0L

    companion object {
        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val ACTION_PAUSE = "ACTION_PAUSE"
        const val ACTION_RESUME = "ACTION_RESUME"
        const val ACTION_RETRY_UPLOAD = "ACTION_RETRY_UPLOAD"
        const val ACTION_INGEST_WATCH_AUDIO = "ACTION_INGEST_WATCH_AUDIO"
        const val EXTRA_API_KEY = "EXTRA_API_KEY"
        const val EXTRA_JARGON = "EXTRA_JARGON"
        /** When true, skip clipboard so the UI can polish first, then copy the final text. */
        const val EXTRA_DEFER_CLIPBOARD = "EXTRA_DEFER_CLIPBOARD"
        const val EXTRA_WATCH_FILE_PATH = "EXTRA_WATCH_FILE_PATH"
        const val EXTRA_WATCH_DURATION = "EXTRA_WATCH_DURATION"
        const val EXTRA_WATCH_NOTE_ID = "EXTRA_WATCH_NOTE_ID"
        const val EXTRA_WATCH_NODE_ID = "EXTRA_WATCH_NODE_ID"
        const val EXTRA_WATCH_TARGET = "EXTRA_WATCH_TARGET"
        const val EXTRA_WATCH_RECORDED_AT = "EXTRA_WATCH_RECORDED_AT"
        /** Watch dictations stay raw-only even when Phone Stow has auto-polish enabled. */
        const val EXTRA_SKIP_AUTO_POLISH = "EXTRA_SKIP_AUTO_POLISH"
        /** True when the service already wrote this note to the clipboard on the main thread. */
        const val EXTRA_ALREADY_COPIED = "EXTRA_ALREADY_COPIED"
        
        const val BROADCAST_STATE = "io.github.mds08011.stow.STATE_UPDATE"
        const val EXTRA_STATE = "EXTRA_STATE"
        const val EXTRA_TEXT = "EXTRA_TEXT"
        const val EXTRA_USAGE = "EXTRA_USAGE"
        const val EXTRA_DURATION = "EXTRA_DURATION"
        /** Id of the history entry the service already saved for this transcription. */
        const val EXTRA_ENTRY_ID = "EXTRA_ENTRY_ID"
        /** The microphone actually routed to, resolved after start() rather than guessed. */
        const val EXTRA_ROUTE_LABEL = "EXTRA_ROUTE_LABEL"
        const val EXTRA_ROUTE_SAMPLE_RATE = "EXTRA_ROUTE_SAMPLE_RATE"

        const val PREFS_NAME = "StowPrefs"
        /** Set when a transcription was saved but no UI has shown it yet. */
        const val PREF_PENDING_RESULT_ID = "pending_result_id"
        /** True when the pending result came from Stow Wear and must stay raw-only. */
        const val PREF_PENDING_RESULT_RAW_ONLY = "pending_result_raw_only"
        /** True when the service already copied the pending result to the clipboard. */
        const val PREF_PENDING_RESULT_COPIED = "pending_result_copied"
        /** MainActivity keeps this current so the service knows whether to notify. */
        const val PREF_UI_VISIBLE = "ui_visible"
        /**
         * The single failed upload that versions before 2.8.4 remembered. Read once by
         * [UploadQueue.load], which folds it into the queue, and never written again.
         */
        const val PREF_FAILED_AUDIO_PATH = "failed_audio_path"
        const val PREF_FAILED_AUDIO_DURATION = "failed_audio_duration"
        /** On STATE_SUCCESS: how many notes this run of retries transcribed, when over one. */
        const val EXTRA_BATCH_COUNT = "EXTRA_BATCH_COUNT"
        /** Epoch millis before which a retry would just burn another rate-limit slot. */
        const val PREF_FAILED_RETRY_AT = "failed_retry_at"
        /**
         * Whether the last failure is one that sending again could fix by itself: no
         * signal, a dropped connection, a rate limit or a server error. Not a rejected
         * key or a file too large, which would only fail again. Read by the screen
         * before it sends the queue on its own.
         */
        const val PREF_FAILED_AUTO_SEND = "failed_auto_send"
        /** On ACTION_RETRY_UPLOAD: send without taking over the screen. See [quietRun]. */
        const val EXTRA_QUIET = "EXTRA_QUIET"
        /** On STATE_QUIET_DONE: true when the run stopped on a failure. */
        const val EXTRA_FAILED = "EXTRA_FAILED"

        /**
         * Set the moment recording stops, before the first upload attempt. Survives the
         * process being killed mid-upload, which is the one window where audio exists on
         * disk but nothing in the app points at it. Cleared on success, and on a clean
         * failure, when the recording joins [UploadQueue] instead.
         */
        const val PREF_PENDING_AUDIO_PATH = "pending_audio_path"
        const val PREF_PENDING_AUDIO_DURATION = "pending_audio_duration"
        const val PREF_PENDING_AUDIO_AT = "pending_audio_at"

        // --- Live state -----------------------------------------------------------
        //
        // What the service is doing right now, for the two things that cannot rely on
        // having heard every broadcast: MainActivity, whose receiver is unregistered
        // whenever the screen is off or another app is in front, and the Quick Settings
        // tile, which has no binding to this service.
        //
        // Held in memory on purpose. The activity, the tile and the service share one
        // process, so if that process dies this resets to idle with it. The preference
        // flag this replaces (`is_recording`) survived the process and could say
        // "recording" forever after a crash.

        const val LIVE_IDLE = "idle"
        const val LIVE_RECORDING = "recording"
        const val LIVE_PAUSED = "paused"
        const val LIVE_UPLOADING = "uploading"

        @Volatile
        var liveState: String = LIVE_IDLE
            private set
        @Volatile
        private var liveAccumulatedMillis = 0L
        @Volatile
        private var liveSegmentStartElapsed = 0L
        /**
         * This run was started by the screen on its own, when signal came back, not by a
         * tap. It never takes over the screen or the clipboard: the notes go to History
         * and the screen hears [STATE_QUIET_DONE]. A recording that stops meanwhile makes
         * the run an ordinary one, because that note is one the user is waiting for.
         * Read by the screen so that coming back mid-run leaves the result where it is.
         */
        @Volatile
        var quietRun = false
            private set
        @Volatile
        var liveRouteLabel: String? = null
            private set
        @Volatile
        var liveRouteSampleRate: Int? = null
            private set

        /**
         * The last error broadcast, kept until a screen has shown it. An upload that fails
         * while Stow is in the background broadcasts into an unregistered receiver.
         * MainActivity reads this on its way back and clears it.
         */
        @Volatile
        var liveLastError: String? = null

        /**
         * True while an upload, or a run of them, is in flight. Separate from [liveState]
         * because a new recording can be started while the last one is still uploading,
         * and then the state reads "recording".
         */
        @Volatile
        var uploadInFlight = false
            private set

        /** True from start to stop, paused or not. */
        fun isCapturing(): Boolean = liveState == LIVE_RECORDING || liveState == LIVE_PAUSED

        /** Recorded time so far with paused stretches excluded. This is what the timer shows. */
        fun liveActiveMillis(
            nowElapsed: Long = android.os.SystemClock.elapsedRealtime()
        ): Long = activeMillis(liveState, liveAccumulatedMillis, liveSegmentStartElapsed, nowElapsed)

        /** Pure form of [liveActiveMillis], separate so it can be unit tested. */
        internal fun activeMillis(
            state: String,
            accumulatedMillis: Long,
            segmentStartElapsed: Long,
            nowElapsed: Long
        ): Long = when (state) {
            LIVE_RECORDING -> accumulatedMillis + (nowElapsed - segmentStartElapsed).coerceAtLeast(0L)
            LIVE_PAUSED -> accumulatedMillis
            else -> 0L
        }

        /**
         * Groq refuses a file over about 25 MB. A recording under this may still go in
         * one request, which is the fallback when it cannot be cut into pieces.
         */
        private const val MAX_UPLOAD_BYTES = 24L * 1024 * 1024

        private const val CANNOT_SPLIT_MESSAGE =
            "Stow could not split this recording into pieces. The audio was kept."

        const val AUDIO_FILE_PREFIX = "audio_"
        const val WATCH_FILE_PREFIX = "audio_watch_"
        const val AUDIO_FILE_SUFFIX = ".m4a"
        private const val RETRY_DELAY_MILLIS = 2000L
        /** Longer than AudioTranscriber's 5-minute read timeout; renewed per upload. */
        private const val UPLOAD_WAKELOCK_TIMEOUT_MILLIS = 6L * 60 * 1000

        /** Longest wait worth counting down before telling the user to come back later. */
        private const val MAX_RETRY_WAIT_SECONDS = 900L
        private const val MIN_RETRY_WAIT_SECONDS = 3L
        /** Fallbacks when the server says a retry is worth attempting but not when. */
        private const val DEFAULT_RATE_LIMIT_WAIT_SECONDS = 12L
        private const val DEFAULT_SERVER_ERROR_WAIT_SECONDS = 6L

        /** Matches Groq's prose form: "try again in 7.66s" or "try again in 2m59.56s". */
        private val RETRY_PROSE = Regex("""try again in (?:(\d+)m)?([\d.]+)s""", RegexOption.IGNORE_CASE)

        /**
         * How long until a retry could actually succeed.
         *
         * Groq answers this two ways and neither is reliable alone: a `Retry-After`
         * header, and prose in the error body. Take whichever is larger, then round up —
         * retrying a moment early just burns another slot. Ported from Stow Web, which
         * hit this first; see docs/parity.md.
         *
         * Returns 0 when a retry is pointless (4xx that is not 429).
         */
        fun retryAfterSeconds(headerValue: String?, body: String?, status: Int): Long {
            val retryable = status == 429 || status >= 500
            if (!retryable) return 0

            var wait = headerValue?.trim()?.toDoubleOrNull()?.takeIf { it > 0 } ?: 0.0

            RETRY_PROSE.find(body.orEmpty())?.let { m ->
                val minutes = m.groupValues[1].toLongOrNull() ?: 0L
                val seconds = m.groupValues[2].toDoubleOrNull() ?: 0.0
                wait = maxOf(wait, minutes * 60 + seconds)
            }

            if (wait <= 0.0) {
                wait = if (status == 429) {
                    DEFAULT_RATE_LIMIT_WAIT_SECONDS.toDouble()
                } else {
                    DEFAULT_SERVER_ERROR_WAIT_SECONDS.toDouble()
                }
            }
            return Math.ceil(wait).toLong()
                .coerceAtLeast(MIN_RETRY_WAIT_SECONDS)
                .coerceAtMost(MAX_RETRY_WAIT_SECONDS)
        }

        /**
         * Groq's own sentence from an error body, for a refusal whose status alone does
         * not say which limit was hit. Empty when the body does not carry one.
         */
        internal fun groqSaid(body: String?): String {
            if (body.isNullOrBlank()) return ""
            val message = try {
                val error = org.json.JSONObject(body).optJSONObject("error")
                if (error == null || error.isNull("message")) "" else error.optString("message", "")
            } catch (e: Exception) {
                ""
            }.trim()
            if (message.isEmpty()) return ""
            return "\nGroq said: " + if (message.length <= 240) message else message.take(240).trimEnd() + "…"
        }

        /**
         * True when Groq's refusal is about the one recording and not about the key, the
         * model, a limit or a passing fault on Groq's side. The recordings behind such a
         * one are still worth sending, so it steps aside and the run carries on.
         */
        internal fun refusalIsTheRecordings(status: Int, body: String? = null): Boolean =
            status in 400..499 && status !in NOT_THE_RECORDING && !refusalNamesTheModel(body)

        /**
         * Groq retires models with a 400 whose code is `model_decommissioned`, and names
         * an unknown one with `model_not_found`. Every recording would get that answer.
         */
        private fun refusalNamesTheModel(body: String?): Boolean {
            if (body.isNullOrBlank()) return false
            val error = try {
                org.json.JSONObject(body).optJSONObject("error")
            } catch (e: Exception) {
                null
            } ?: return false
            if (error.isNull("code")) return false
            return (error.opt("code") as? String)?.startsWith("model_") == true
        }

        /**
         * Whether Groq's answer takes the recording out of the queue as one with nothing
         * in it: its "too short" refusal, and a file too small to hold speech. Both.
         */
        internal fun leavesAsEmpty(status: Int, body: String?, bytes: Long): Boolean =
            status == 400 && TranscriptionResponse.isAudioTooShort(body) && isEmptyRecording(bytes)

        /** Key, key, model or address, three passing faults, rate limit. */
        private val NOT_THE_RECORDING = setOf(401, 403, 404, 408, 409, 425, 429)

        /**
         * One line for the end of a run about recordings that stepped aside during it.
         * [others] is true when the line follows the failure of a different recording.
         */
        internal fun setAsideNote(count: Int, others: Boolean): String = when {
            count <= 0 -> ""
            others && count == 1 -> "Groq also refused 1 other recording. It stays under Retry.\n"
            others -> "Groq also refused $count other recordings. They stay under Retry.\n"
            count == 1 -> "Groq refused 1 recording. It stays under Retry.\n"
            else -> "Groq refused $count recordings. They stay under Retry.\n"
        }

        /** Turns a non-2xx into something worth reading, rather than a status plus JSON. */
        fun describeApiError(status: Int, body: String?): String = when {
            status == 401 || status == 403 ->
                "Your Groq API key was rejected. Check it in Settings."
            status == 413 ->
                "Groq refused this recording as too large. The audio was kept." + groqSaid(body)
            status == 429 ->
                "Groq rate limit reached on both Whisper models. The audio was kept — retry when the timer runs out."
            status >= 500 ->
                "Groq had a server error ($status). The audio was kept; try again shortly."
            else ->
                "API error $status" + (body?.takeIf { it.isNotBlank() }?.let { "\n$it" }.orEmpty())
        }

        /** Requested capture rate. Reported as-is; MediaRecorder may not honour it. */
        const val CAPTURE_SAMPLE_RATE = 16000
        /** getRoutedDevice() is briefly null right after start(); retry once. */
        private const val ROUTE_RETRY_DELAY_MILLIS = 150L
        private const val TAG = "StowAudio"

        /** For the screen, and for the watch's one status line. */
        private const val NO_SPEECH_MESSAGE = "No speech heard. Nothing was saved."
        private const val NO_SPEECH_SHORT = "No speech heard"

        /** A recording with no audio in it: empty, or too short for Groq to take. */
        private const val NOTHING_RECORDED_MESSAGE =
            "No speech recorded. The recording was empty, so it is not sent again. History has a line for it."
        private const val NOTHING_RECORDED_WAITING =
            "A waiting recording was empty. History has a line for it."
        private const val NOTHING_RECORDED_UNMARKED =
            "No speech recorded, but History could not be written. The recording was kept."

        /**
         * About four seconds at the capture bit rate. A tap and an instant stop leaves a
         * file of a few KB: the container and no sound.
         */
        internal const val EMPTY_AUDIO_MAX_BYTES = 16L * 1024

        /**
         * Whether Groq's "too short" may take a recording out of the queue. Groq's word
         * alone is not enough: a file large enough to hold speech stays under Retry,
         * where its audio can still be shared, whatever Groq made of it.
         */
        internal fun isEmptyRecording(bytes: Long): Boolean = bytes <= EMPTY_AUDIO_MAX_BYTES

        /**
         * The History line for a recording with nothing in it keeps the audio only when
         * there is any: a file of no bytes has nothing to play or share.
         */
        internal fun emptyRecordingAudioPath(path: String, bytes: Long): String? =
            path.takeIf { bytes > 0L }

        /** Under the audio folder: the progress of recordings sent in pieces. */
        private const val PIECES_DIR_NAME = "pieces"

        /** A recording's stated length and its last frame differ by a little. */
        private const val PIECE_END_SLACK_MS = 2_000L
        private const val NO_SPEECH_WAITING = "A waiting note had no speech in it. Nothing was saved."

        /** Raw verbose_json bodies, kept for troubleshooting a bad transcription. */
        const val RESPONSES_DIR = "responses"
        private const val MAX_STORED_RESPONSES = 20

        /**
         * Recent recordings are kept so a bad transcription can be re-run or shared.
         * A missing file is normal, never an error: they are pruned after a few notes.
         */
        const val MAX_RETAINED_AUDIO = 5

        /** Folder under filesDir that recordings are written to. See [audioDir]. */
        const val AUDIO_DIR_NAME = "audio"

        /**
         * Where recordings are written.
         *
         * App-private internal storage, which Android never clears on its own. Until
         * v2.8.4 this was externalCacheDir, which the system may empty whenever the phone
         * runs short of space, and a recording that has not been transcribed yet is the
         * one file Stow cannot afford to lose that way.
         *
         * filesDir is covered by Android's automatic backup where the cache was not, so
         * res/xml/backup_rules.xml and data_extraction_rules.xml exclude this folder.
         */
        fun audioDir(context: Context): File =
            File(context.filesDir, AUDIO_DIR_NAME).apply { mkdirs() }

        /**
         * Every recording on the device: the current folder, plus the cache folder that
         * versions before 2.8.4 recorded into, whose files history entries still point at.
         */
        fun audioFiles(context: Context): List<File> = try {
            listOfNotNull(audioDir(context), context.externalCacheDir).flatMap { dir ->
                dir.listFiles { f ->
                    f.name.startsWith(AUDIO_FILE_PREFIX) && f.name.endsWith(AUDIO_FILE_SUFFIX)
                }?.toList().orEmpty()
            }
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }

        /**
         * Paths of recordings that have not been transcribed yet: every upload waiting
         * for a retry and the one that was in flight. Nothing that tidies up may delete these.
         */
        fun unsentAudioPaths(prefs: SharedPreferences): Set<String> =
            UploadQueue.load(prefs).map { it.path }.toSet() +
                setOfNotNull(prefs.getString(PREF_PENDING_AUDIO_PATH, null))
        private const val AUDIO_RETENTION_MILLIS = 7L * 24 * 60 * 60 * 1000

        private const val RECORDING_NOTIFICATION_ID = 1
        const val RESULT_NOTIFICATION_ID = 2
        private const val FAILED_NOTIFICATION_ID = 3
        private const val RECORDING_CHANNEL_ID = "StowChannel"
        private const val RESULT_CHANNEL_ID = "StowResultChannel"
        
        const val STATE_RECORDING = "ACTION_RECORDING_STARTED"
        const val STATE_LOADING = "ACTION_RECORDING_STOPPED"
        const val STATE_SUCCESS = "ACTION_RECORDING_SUCCESS"
        const val STATE_ERROR = "ACTION_RECORDING_ERROR"
        /** A quiet run is over. EXTRA_TEXT is the error when EXTRA_FAILED, else unset. */
        const val STATE_QUIET_DONE = "STATE_QUIET_DONE"
        const val STATE_STOPPED = "STATE_STOPPED"
        const val STATE_PAUSED = "STATE_PAUSED"
        const val STATE_RESUMED = "STATE_RESUMED"
        /** Follow-up once the routed device is known, so STATE_RECORDING stays instant. */
        const val STATE_ROUTE = "STATE_ROUTE"

        private data class WatchOrigin(
            val noteId: String,
            val nodeId: String,
            val target: String = WearProtocol.TARGET_NOTE,
            val recordedAtMillis: Long = 0L
        )

        private val watchOrigins = java.util.concurrent.ConcurrentHashMap<String, WatchOrigin>()

        internal fun isWatchAudioFile(path: String): Boolean =
            File(path).name.startsWith(WATCH_FILE_PREFIX)

        internal fun extractWatchNoteId(path: String): String? {
            val name = File(path).name
            if (!name.startsWith(WATCH_FILE_PREFIX) || !name.endsWith(AUDIO_FILE_SUFFIX)) return null
            return name
                .removePrefix(WATCH_FILE_PREFIX)
                .removeSuffix(AUDIO_FILE_SUFFIX)
                .trim()
                .takeIf { it.isNotEmpty() }
        }

        /**
         * Single-owner main-thread clipboard rule.
         * Never copies while a new recording is active. Watch notes are always copied by the
         * service on the main thread strictly before sending STATUS_DONE (with [EXTRA_ALREADY_COPIED]
         * passed to the UI to prevent double copies). Phone notes copy in the service unless
         * deferred for auto-polish or running in quiet retry mode.
         */
        internal fun shouldCopyToClipboard(
            deferClipboard: Boolean,
            isWatchNote: Boolean,
            isRecordingNow: Boolean = false,
            quietRunNow: Boolean = false
        ): Boolean {
            if (isRecordingNow) return false
            if (isWatchNote) return true
            return !quietRunNow && !deferClipboard
        }

        /**
         * Hands a completed recording received from Stow Wear into [RecordingService].
         * If Android 12+ refuses a background foreground-service start (e.g. battery
         * optimization not yet disabled), the file is still queued in [UploadQueue] so
         * opening Stow sends it automatically and nothing is lost.
         */
        fun ingestWatchAudio(
            context: Context,
            file: File,
            durationSeconds: Int,
            noteId: String,
            nodeId: String,
            target: String = WearProtocol.TARGET_NOTE,
            recordedAtMillis: Long = 0L
        ) {
            val cleanTarget = WearProtocol.sanitizeTarget(target)
            val safeRecordedAt = recordedAtMillis.coerceAtLeast(0L)
            watchOrigins[file.absolutePath] = WatchOrigin(noteId, nodeId, cleanTarget, safeRecordedAt)
            val intent = Intent(context, RecordingService::class.java).apply {
                action = ACTION_INGEST_WATCH_AUDIO
                putExtra(EXTRA_WATCH_FILE_PATH, file.absolutePath)
                putExtra(EXTRA_WATCH_DURATION, durationSeconds)
                putExtra(EXTRA_WATCH_NOTE_ID, noteId)
                putExtra(EXTRA_WATCH_NODE_ID, nodeId)
                putExtra(EXTRA_WATCH_TARGET, cleanTarget)
                putExtra(EXTRA_WATCH_RECORDED_AT, safeRecordedAt)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                android.util.Log.w(TAG, "Background watch ingest refused; queuing for next open", e)
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val item = UploadQueue.Item(
                    path = file.absolutePath,
                    durationSeconds = durationSeconds,
                    addedAtMillis = System.currentTimeMillis(),
                    watchNoteId = noteId,
                    watchNodeId = nodeId,
                    watchTarget = cleanTarget,
                    recordedAtMillis = safeRecordedAt
                )
                UploadQueue.update(prefs) { UploadQueue.addOrMoveToBack(it, item) }
                prefs.edit().putBoolean(PREF_FAILED_AUTO_SEND, true).apply()
                WearStatusSender.send(
                    context,
                    nodeId,
                    noteId,
                    WearProtocol.STATUS_QUEUED,
                    "Saved on phone — open Stow"
                )
                notifyWatchQueuedFallback(context)
            }
        }

        /**
         * Posts the "Transcription ready" notification with a one-tap "Copy" action
         * (via [QuickCopyActivity]) so the user can copy without switching away from Moshi.
         */
        fun showResultReadyNotification(context: Context, text: String, entryId: String? = null) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val manager = context.getSystemService(NotificationManager::class.java)
                    manager.createNotificationChannel(
                        NotificationChannel(
                            RESULT_CHANNEL_ID,
                            "Stow Transcription Ready",
                            NotificationManager.IMPORTANCE_DEFAULT
                        )
                    )
                }
                val openIntent = Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                val pendingIntent = PendingIntent.getActivity(
                    context,
                    0,
                    openIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                val preview = text.replace('\n', ' ').trim().let {
                    if (it.length <= 80) it else it.take(80).trimEnd() + "…"
                }
                val builder = NotificationCompat.Builder(context, RESULT_CHANNEL_ID)
                    .setContentTitle("Transcription ready")
                    .setContentText(preview)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(preview))
                    .setSmallIcon(android.R.drawable.ic_menu_edit)
                    .setContentIntent(pendingIntent)
                    .setLocalOnly(true)
                    .setAutoCancel(true)

                if (!entryId.isNullOrBlank()) {
                    val copyIntent = Intent(context, QuickCopyActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                        putExtra(EXTRA_ENTRY_ID, entryId)
                    }
                    val copyPendingIntent = PendingIntent.getActivity(
                        context,
                        RESULT_NOTIFICATION_ID + 100,
                        copyIntent,
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                    builder.addAction(android.R.drawable.ic_menu_set_as, "Copy", copyPendingIntent)
                }

                val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                manager.notify(RESULT_NOTIFICATION_ID, builder.build())
            } catch (_: Exception) {
            }
        }

        private fun notifyWatchQueuedFallback(context: Context) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val manager = context.getSystemService(NotificationManager::class.java)
                    manager.createNotificationChannel(
                        NotificationChannel(
                            RESULT_CHANNEL_ID,
                            "Stow Transcription Ready",
                            NotificationManager.IMPORTANCE_DEFAULT
                        )
                    )
                }
                val pendingIntent = PendingIntent.getActivity(
                    context,
                    FAILED_NOTIFICATION_ID,
                    Intent(context, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                val text = "Watch note saved on phone. Tap to open Stow and transcribe."
                val notification = NotificationCompat.Builder(context, RESULT_CHANNEL_ID)
                    .setContentTitle("Watch note received")
                    .setLocalOnly(true)
                    .setContentText(text)
                    .setSmallIcon(R.drawable.ic_stat_mic)
                    .setContentIntent(pendingIntent)
                    .setAutoCancel(true)
                    .build()
                (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                    .notify(FAILED_NOTIFICATION_ID, notification)
            } catch (_: Exception) {
            }
        }
    }

    /** Recordings still to send in the current run of retries, after the one in flight. */
    private val retryRun = java.util.concurrent.ConcurrentLinkedDeque<UploadQueue.Item>()
    /** Notes transcribed so far in the current run. */
    @Volatile
    private var runSuccesses = 0
    /** Recordings Groq refused in the current run that stepped aside for the ones behind. */
    @Volatile
    private var runSetAside = 0

    @Volatile
    private var apiKey: String = ""
    @Volatile
    private var jargon: String = ""
    @Volatile
    private var deferClipboard: Boolean = false

    @Volatile
    private var isPaused = false
    /** Recording time excluding paused stretches, so usage and duration stay honest. */
    private var accumulatedActiveMillis = 0L
    private var segmentStartMillis = 0L

    /** The microphone this recording actually used; stored on the history entry. */
    private var routeLabel: String? = null
    private var routeSampleRate: Int? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent != null) {
            when (intent.action) {
                ACTION_START -> {
                    apiKey = intent.getStringExtra(EXTRA_API_KEY) ?: ""
                    jargon = intent.getStringExtra(EXTRA_JARGON) ?: ""
                    deferClipboard = intent.getBooleanExtra(EXTRA_DEFER_CLIPBOARD, false)
                    startRecording()
                }
                ACTION_STOP -> stopRecording()
                ACTION_PAUSE -> pauseRecording()
                ACTION_RESUME -> resumeRecording()
                ACTION_RETRY_UPLOAD -> {
                    apiKey = intent.getStringExtra(EXTRA_API_KEY) ?: ""
                    jargon = intent.getStringExtra(EXTRA_JARGON) ?: ""
                    deferClipboard = intent.getBooleanExtra(EXTRA_DEFER_CLIPBOARD, false)
                    retryUpload(quiet = intent.getBooleanExtra(EXTRA_QUIET, false))
                }
                ACTION_INGEST_WATCH_AUDIO -> ingestWatchAudioCommand(intent)
            }
            // A stop, pause or resume that found nothing to act on, for instance from a
            // screen whose state was stale. Do not leave the service started for it.
            when (intent.action) {
                ACTION_STOP, ACTION_PAUSE, ACTION_RESUME -> stopIfIdle()
            }
        }
        return START_NOT_STICKY
    }

    /** Copies this recording's clock into the companion so other components can read it. */
    private fun publishLive(state: String) {
        liveAccumulatedMillis = accumulatedActiveMillis
        liveSegmentStartElapsed = segmentStartMillis
        liveState = state
    }

    /** Runs [block] on the main thread: now if already there, otherwise posted. */
    private fun onMain(block: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    /**
     * Works the live state out from what the service is actually doing. Recording wins
     * over uploading, because the two can overlap and the recording is what the screen
     * and the tile have to show. Main thread only, like everything else that writes
     * [liveState], so a network thread cannot overwrite a recording that just started.
     */
    private fun settleLiveState() {
        liveState = when {
            isRecording && isPaused -> LIVE_PAUSED
            isRecording -> LIVE_RECORDING
            uploadInFlight -> LIVE_UPLOADING
            else -> LIVE_IDLE
        }
    }

    /**
     * Stops the service only when it is neither recording nor uploading. Main thread only.
     *
     * stopSelf(startId), not stopSelf(): if a newer start command is already on its way
     * (Start tapped as an upload ends), Android then keeps the service alive for it. A
     * bare stopSelf() would destroy the service straight after that command had started
     * the recorder.
     */
    private fun stopIfIdle() {
        if (isRecording || uploadInFlight) return
        stopForeground(true)
        stopSelf(lastStartId)
    }

    override fun onDestroy() {
        // Only reachable mid-recording if the system destroys the service without killing
        // the process. Release the recorder so the tile and the activity are not left
        // showing a recording that nothing is making.
        if (isRecording) {
            try {
                mediaRecorder?.release()
            } catch (e: Exception) {
                e.printStackTrace()
            }
            mediaRecorder = null
            isRecording = false
            isPaused = false
            settleLiveState()
        }
        releaseUploadWakeLock()
        super.onDestroy()
    }

    private fun acquireUploadWakeLock() {
        synchronized(wakeLockGuard) {
            try {
                val wl = uploadWakeLock
                    ?: (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
                        .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Stow:Upload")
                        .apply { setReferenceCounted(false) }
                        .also { uploadWakeLock = it }
                wl.acquire(UPLOAD_WAKELOCK_TIMEOUT_MILLIS)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun releaseUploadWakeLock() {
        synchronized(wakeLockGuard) {
            try {
                uploadWakeLock?.let { if (it.isHeld) it.release() }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun startRecording() {
        if (isRecording) return
        
        createNotificationChannel()
        
        val notification = buildRecordingNotification(paused = false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(RECORDING_NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(RECORDING_NOTIFICATION_ID, notification)
        }

        // A new take supersedes any unclaimed previous result.
        prefs().edit()
            .remove(PREF_PENDING_RESULT_ID)
            .remove(PREF_PENDING_RESULT_RAW_ONLY)
            .remove(PREF_PENDING_RESULT_COPIED)
            .apply()
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .cancel(RESULT_NOTIFICATION_ID)

        // Unique name so a failed upload's audio survives the next recording (see retryUpload).
        audioFile = File(
            audioDir(this),
            "$AUDIO_FILE_PREFIX${System.currentTimeMillis()}$AUDIO_FILE_SUFFIX"
        )

        mediaRecorder = MediaRecorder().apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            // Whisper resamples to 16 kHz mono anyway, so matching it costs no accuracy and
            // cuts the upload to roughly 14 MB/hour — the difference between a note landing
            // and a note timing out on a weak site connection.
            setAudioChannels(1)
            setAudioSamplingRate(CAPTURE_SAMPLE_RATE)
            setAudioEncodingBitRate(32000)
            setOutputFile(audioFile?.absolutePath)

            try {
                prepare()
                start()
                isRecording = true
                isPaused = false
                accumulatedActiveMillis = 0L
                segmentStartMillis = android.os.SystemClock.elapsedRealtime()
                startTimeMillis = segmentStartMillis
                routeLabel = null
                routeSampleRate = null
                liveRouteLabel = null
                liveRouteSampleRate = null
                publishLive(LIVE_RECORDING)
                broadcastState(STATE_RECORDING)
                resolveRoutedDevice(retry = true)
            } catch (e: Exception) {
                e.printStackTrace()
                try {
                    release()
                } catch (_: Exception) {
                }
                mediaRecorder = null
                audioFile?.takeIf { it.exists() && it.length() == 0L }?.delete()
                audioFile = null
                broadcastState(STATE_ERROR, "Failed to start recording")
                // An upload may still be running, and it needs the service. Its
                // notification was replaced by the recording one a moment ago.
                restoreUploadingNotification()
                stopIfIdle()
            }
        }
    }

    /**
     * Asks MediaRecorder which input device it is actually using, rather than inferring it
     * from what happens to be connected. The previous indicator enumerated available input
     * devices and so reported "Bluetooth Mic" whenever a headset was merely paired, while
     * the built-in mic did the recording — see docs/audio-investigation-2026-07.md.
     */
    private fun resolveRoutedDevice(retry: Boolean) {
        val device = try {
            mediaRecorder?.routedDevice
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }

        if (device == null) {
            if (retry && isRecording) {
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                    { if (isRecording) resolveRoutedDevice(retry = false) },
                    ROUTE_RETRY_DELAY_MILLIS
                )
            } else if (isRecording) {
                // Never guess. An unknown route is reported as unknown.
                routeLabel = null
                routeSampleRate = CAPTURE_SAMPLE_RATE
                broadcastRoute()
            }
            return
        }

        routeLabel = describeDevice(device)
        routeSampleRate = CAPTURE_SAMPLE_RATE

        val deviceRates = try {
            device.sampleRates?.joinToString(",")?.ifEmpty { "unspecified" } ?: "unspecified"
        } catch (e: Exception) {
            "unavailable"
        }
        android.util.Log.i(
            TAG,
            "routed input: type=${device.type} label=$routeLabel " +
                "requestedRate=$CAPTURE_SAMPLE_RATE deviceRates=$deviceRates"
        )

        broadcastRoute()
    }

    private fun describeDevice(device: android.media.AudioDeviceInfo): String {
        val base = when (device.type) {
            android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Phone mic"
            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth (SCO)"
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired headset"
            android.media.AudioDeviceInfo.TYPE_USB_DEVICE,
            android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
            android.media.AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB"
            else -> "Other (type ${device.type})"
        }
        // The built-in mic's product name is just the phone model, which adds nothing.
        val product = try {
            device.productName?.toString()?.trim()
        } catch (e: Exception) {
            null
        }
        return if (!product.isNullOrEmpty() &&
            device.type != android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC
        ) {
            "$base · $product"
        } else {
            base
        }
    }

    private fun broadcastRoute() {
        liveRouteLabel = routeLabel
        liveRouteSampleRate = routeSampleRate
        val intent = Intent(BROADCAST_STATE).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATE, STATE_ROUTE)
            routeLabel?.let { putExtra(EXTRA_ROUTE_LABEL, it) }
            routeSampleRate?.let { putExtra(EXTRA_ROUTE_SAMPLE_RATE, it) }
        }
        sendBroadcast(intent)
    }

    private fun buildRecordingNotification(paused: Boolean): Notification {
        val stopPendingIntent = servicePendingIntent(ACTION_STOP, requestCode = 0)
        val builder = NotificationCompat.Builder(this, RECORDING_CHANNEL_ID)
            .setContentTitle("Stow")
            .setContentText(if (paused) "Recording paused" else "Recording in progress...")
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setLocalOnly(true)
            .setOngoing(true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            if (paused) {
                builder.addAction(
                    android.R.drawable.ic_media_play,
                    "Resume",
                    servicePendingIntent(ACTION_RESUME, requestCode = 2)
                )
            } else {
                builder.addAction(
                    android.R.drawable.ic_media_pause,
                    "Pause",
                    servicePendingIntent(ACTION_PAUSE, requestCode = 1)
                )
            }
        }
        builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop Recording", stopPendingIntent)
        return builder.build()
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, RecordingService::class.java).apply { this.action = action }
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun pauseRecording() {
        if (!isRecording || isPaused) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        try {
            mediaRecorder?.pause()
            isPaused = true
            accumulatedActiveMillis += android.os.SystemClock.elapsedRealtime() - segmentStartMillis
            publishLive(LIVE_PAUSED)
            updateRecordingNotification(paused = true)
            broadcastState(STATE_PAUSED, durationSeconds = activeSeconds())
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun resumeRecording() {
        if (!isRecording || !isPaused) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        try {
            mediaRecorder?.resume()
            isPaused = false
            segmentStartMillis = android.os.SystemClock.elapsedRealtime()
            publishLive(LIVE_RECORDING)
            updateRecordingNotification(paused = false)
            broadcastState(STATE_RESUMED, durationSeconds = activeSeconds())
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun updateRecordingNotification(paused: Boolean) {
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .notify(RECORDING_NOTIFICATION_ID, buildRecordingNotification(paused))
    }

    /** Elapsed recording time with paused stretches excluded. */
    private fun activeSeconds(): Int {
        val live = if (isPaused) 0L else android.os.SystemClock.elapsedRealtime() - segmentStartMillis
        return ((accumulatedActiveMillis + live) / 1000).toInt()
    }

    private fun stopRecording() {
        if (!isRecording) return

        try {
            mediaRecorder?.apply {
                stop()
                release()
            }
            val durationSeconds = activeSeconds()
            mediaRecorder = null
            isRecording = false
            isPaused = false

            val file = audioFile
            if (file == null) {
                settleLiveState()
                stopIfIdle()
                return
            }
            routes[file.absolutePath] = routeLabel to routeSampleRate

            // One upload at a time. If the last note is still on its way, this one joins
            // the queue behind it and the same run sends it. Starting a second upload
            // beside the first is what used to let one of them stop the service under
            // the other.
            val joined = synchronized(chainLock) {
                quietRun = false
                if (uploadInFlight) {
                    val item = UploadQueue.Item(
                        file.absolutePath,
                        durationSeconds,
                        System.currentTimeMillis()
                    )
                    UploadQueue.update(prefs()) { UploadQueue.addOrMoveToBack(it, item) }
                    retryRun.add(item)
                    true
                } else {
                    uploadInFlight = true
                    retryRun.clear()
                    runSuccesses = 0
                    runSetAside = 0
                    false
                }
            }
            settleLiveState()
            broadcastState(STATE_LOADING)

            if (!joined) {
                // Checkpoint before the upload, not after it fails. A recording that
                // joined the queue is already on record there.
                try {
                    markRecordingPending(file, durationSeconds)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                sendAudioToGroq(file, durationSeconds)
            }
            restoreUploadingNotification()
        } catch (e: Exception) {
            // Reached only when the recorder itself failed to stop, before any upload
            // was claimed, so there is no run of this call's to unwind.
            e.printStackTrace()
            try {
                mediaRecorder?.release()
            } catch (_: Exception) {
            }
            mediaRecorder = null
            audioFile?.takeIf { it.exists() && it.length() == 0L }?.delete()
            audioFile = null
            isRecording = false
            isPaused = false
            settleLiveState()
            broadcastState(STATE_ERROR, "Failed to stop recording")
            restoreUploadingNotification()
            stopIfIdle()
        }
    }

    /** Puts the uploading notification back when an upload is all that is going on. */
    private fun restoreUploadingNotification() {
        if (isRecording || !uploadInFlight) return
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(RECORDING_NOTIFICATION_ID, buildUploadingNotification())
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun buildUploadingNotification(): Notification =
        NotificationCompat.Builder(this, RECORDING_CHANNEL_ID)
            .setContentTitle("Stow")
            .setContentText("Uploading and Transcribing...")
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setLocalOnly(true)
            .setOngoing(true)
            .build()

    /**
     * Remembers a failed upload so the audio can be re-sent instead of thrown away. It
     * joins the queue, or moves to its back if it was already waiting. Clears the pending
     * marker for the same file: a clean failure is a known state, and a recording must
     * not be offered as both a retry and an unfinished recording.
     */
    private fun recordUploadFailure(
        file: File,
        durationSeconds: Int,
        retryAfterSeconds: Long = 0,
        autoSend: Boolean? = false
    ) {
        if (!file.exists()) return
        val prefs = prefs()
        val origin = watchOrigins[file.absolutePath]
        val item = UploadQueue.Item(
            path = file.absolutePath,
            durationSeconds = durationSeconds,
            addedAtMillis = System.currentTimeMillis(),
            watchNoteId = origin?.noteId.orEmpty(),
            watchNodeId = origin?.nodeId.orEmpty(),
            watchTarget = origin?.target.orEmpty(),
            recordedAtMillis = origin?.recordedAtMillis ?: 0L
        )
        UploadQueue.update(prefs) { UploadQueue.addOrMoveToBack(it, item) }
        clearRecordingPending(file)
        val edit = prefs.edit()
        if (retryAfterSeconds > 0) {
            edit.putLong(PREF_FAILED_RETRY_AT, System.currentTimeMillis() + retryAfterSeconds * 1000)
        } else {
            edit.remove(PREF_FAILED_RETRY_AT)
        }
        // Null keeps what the last failure said.
        autoSend?.let { edit.putBoolean(PREF_FAILED_AUTO_SEND, it) }
        edit.apply()
    }

    /** A recording that was transcribed leaves the queue. Groq answered, so no wait applies. */
    private fun clearUploadFailure(file: File) {
        val prefs = prefs()
        UploadQueue.update(prefs) { UploadQueue.remove(it, file.absolutePath) }
        prefs.edit().remove(PREF_FAILED_RETRY_AT).apply()
    }

    /**
     * One failed upload: keep the audio, say why, and stop. A failure ends the whole run,
     * because whatever stopped this recording (no signal, a rate limit, a rejected key)
     * would stop the ones behind it too. They stay in the queue.
     */
    private fun failUpload(
        file: File,
        durationSeconds: Int,
        message: String,
        retryAfterSeconds: Long = 0,
        /** Sending again later could succeed with nobody fixing anything. Null: no change. */
        autoSend: Boolean? = false
    ) {
        // On the calling thread, at once: the audio is on record and the run is over.
        recordUploadFailure(file, durationSeconds, retryAfterSeconds, autoSend)
        watchOrigins[file.absolutePath]?.let { origin ->
            val status = if (autoSend == true) WearProtocol.STATUS_QUEUED else WearProtocol.STATUS_ERROR
            val detail = if (autoSend == true) {
                "Queued on phone — will retry"
            } else {
                WearProtocol.previewSnippet(message, maxLen = 80)
            }
            WearStatusSender.send(this@RecordingService, origin.nodeId, origin.noteId, status, detail)
        }
        val landed = runSuccesses
        val aside = setAsideNote(runSetAside, others = true)
        synchronized(chainLock) {
            retryRun.clear()
            uploadInFlight = false
        }
        releaseUploadWakeLock()
        // On the main thread, where recordings start and stop, so that "is a recording
        // under way" cannot change between asking and acting on the answer.
        onMain {
            val earlierCount = landed + landedUnseen
            landedUnseen = 0
            val earlier = when (earlierCount) {
                0 -> ""
                1 -> "1 earlier note was transcribed and saved to History.\n"
                else -> "$earlierCount earlier notes were transcribed and saved to History.\n"
            } + aside
            settleLiveState()
            if (isRecording || uploadInFlight) {
                // A newer recording, or its upload, has the screen. It is not
                // interrupted. MainActivity shows the reason with the next result or
                // on its next return, and the Retry button will be there.
                liveLastError = earlier + message
            } else if (quietRun) {
                // Nobody asked for this run, so its failure does not take the screen.
                // The Retry button is still there, and the toast says why.
                // Away from the screen, no notification either: the reason waits for the
                // next return, like any failure the screen missed.
                quietRun = false
                if (prefs().getBoolean(PREF_UI_VISIBLE, false)) {
                    // The toast carries the whole message, so nothing is held for later.
                    liveLastError = null
                    sendQuietDone(failed = true, text = earlier + message)
                } else {
                    liveLastError = earlier + message
                }
            } else {
                broadcastState(STATE_ERROR, earlier + message)
                // With Stow in front, the screen already says it. Otherwise this is the
                // only sign: until 2.8.6 a failure while away waited silently for a reopen.
                if (!prefs().getBoolean(PREF_UI_VISIBLE, false)) {
                    showUploadFailedNotification(earlier + message)
                }
            }
            stopIfIdle()
        }
    }

    /**
     * Groq refused this one recording, and would refuse it again. It keeps its audio and
     * its place under Retry, at the back, and the run carries on with the recordings
     * behind it: one bad file must not hold up the rest. With nothing behind it, this is
     * an ordinary failure and the screen says why.
     *
     * When the run then ends on a note, the reason is held for the screen, which shows
     * it with that note or on its next return.
     */
    private fun stepAside(file: File, durationSeconds: Int, message: String) {
        val next = synchronized(chainLock) {
            var candidate = retryRun.poll()
            while (candidate != null && !File(candidate.path).exists()) {
                candidate = retryRun.poll()
            }
            candidate
        }
        if (next == null) {
            failUpload(file, durationSeconds, message)
            return
        }
        recordUploadFailure(file, durationSeconds, autoSend = false)
        watchOrigins[file.absolutePath]?.let { origin ->
            WearStatusSender.send(
                this,
                origin.nodeId,
                origin.noteId,
                WearProtocol.STATUS_ERROR,
                WearProtocol.previewSnippet(message, maxLen = 80)
            )
        }
        runSetAside++
        liveLastError = setAsideNote(runSetAside, others = false) + message
        android.util.Log.i(TAG, "a refused recording stepped aside; ${retryRun.size + 1} still to send")
        sendAudioToGroq(File(next.path), next.durationSeconds)
    }

    /**
     * A recording Groq heard no speech in is finished with, not failed. It leaves the
     * queue, nothing is saved to History, and the run carries on with whatever is behind
     * it. The audio file is not deleted here: it ages out with the other kept recordings.
     *
     * [nothingRecorded] is the recording with no audio in it at all: a file of no bytes,
     * or one Groq refuses as too short. It leaves the queue the same way, and History
     * gets one line for it, so a note that was dictated and never arrived can be traced.
     */
    private fun finishNoSpeech(file: File, durationSeconds: Int = 0, nothingRecorded: Boolean = false) {
        var keptAudio: String? = null
        if (nothingRecorded) {
            keptAudio = try {
                emptyRecordingAudioPath(file.absolutePath, file.length())
            } catch (e: Exception) {
                file.absolutePath
            }
            val marked = markNothingRecorded(file, durationSeconds, keptAudio)
            if (!marked && keptAudio != null) {
                // Without the line nothing would point at the file. It stays in the queue.
                failUpload(file, durationSeconds, NOTHING_RECORDED_UNMARKED)
                return
            }
            if (keptAudio == null) {
                try {
                    file.delete()
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
        val origin = watchOrigins.remove(file.absolutePath)
        try {
            routes.remove(file.absolutePath)
            clearUploadFailure(file)
            clearRecordingPending(file)
            cleanupAudioCache(keepPath = keptAudio)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        val shortLine = if (nothingRecorded) TranscriptionHistory.NOTHING_RECORDED_TEXT else NO_SPEECH_SHORT
        // The watch gave up its copy when the phone took the audio, so this is only for
        // its status line. Not STATUS_DONE: there is no transcript to show or buzz for.
        if (origin != null && origin.nodeId.isNotBlank()) {
            WearStatusSender.send(this, origin.nodeId, origin.noteId, WearProtocol.STATUS_ERROR, shortLine)
        }

        val next = synchronized(chainLock) {
            var candidate = retryRun.poll()
            while (candidate != null && !File(candidate.path).exists()) {
                candidate = retryRun.poll()
            }
            if (candidate == null) uploadInFlight = false
            candidate
        }
        if (next != null) {
            sendAudioToGroq(File(next.path), next.durationSeconds)
            return
        }
        releaseUploadWakeLock()

        val landed = runSuccesses
        onMain {
            settleLiveState()
            if (isRecording || uploadInFlight) {
                // A newer recording, or its upload, has the screen. There is nothing of
                // this one to show. Earlier notes of the run are in History.
                landedUnseen += landed
            } else if (quietRun) {
                quietRun = false
                val batch = landed + landedUnseen
                landedUnseen = 0
                // With nothing else landed, the toast is the only word on where the
                // waiting note went.
                val waiting = if (nothingRecorded) NOTHING_RECORDED_WAITING else NO_SPEECH_WAITING
                sendQuietDone(failed = false, text = if (batch == 0) waiting else null, count = batch)
            } else {
                val earlierCount = landed + landedUnseen
                landedUnseen = 0
                val earlier = when (earlierCount) {
                    0 -> ""
                    1 -> "1 earlier note was transcribed and saved to History.\n"
                    else -> "$earlierCount earlier notes were transcribed and saved to History.\n"
                } + setAsideNote(runSetAside, others = true)
                broadcastState(
                    STATE_ERROR,
                    earlier + if (nothingRecorded) NOTHING_RECORDED_MESSAGE else NO_SPEECH_MESSAGE
                )
                // Away from the screen this is the only sign, as for a failed upload. A
                // watch note already says so on the watch.
                if (origin == null && !prefs().getBoolean(PREF_UI_VISIBLE, false)) {
                    showNoSpeechNotification(nothingRecorded)
                }
            }
            stopIfIdle()
        }
    }

    /**
     * Puts the History line for a recording with nothing in it. [keptAudio] is the file
     * the line points at, or null for a file of no bytes. False when the line could not
     * be put.
     */
    private fun markNothingRecorded(file: File, durationSeconds: Int, keptAudio: String?): Boolean {
        val path = file.absolutePath
        return try {
            val route = routes[path] ?: if (isWatchAudioFile(path)) {
                WearProtocol.WATCH_ROUTE_LABEL to WearProtocol.CAPTURE_SAMPLE_RATE
            } else {
                null
            }
            val origin = watchOrigins[path]
            // A phone recording has no note id to tell a second try from the first.
            val already = keptAudio != null && TranscriptionHistory.getAll(this).any {
                it.audioPath == keptAudio && it.rawText == TranscriptionHistory.NOTHING_RECORDED_TEXT
            }
            if (already) return TranscriptionHistory.flush()
            val entry = TranscriptionHistory.add(
                context = this,
                rawText = TranscriptionHistory.NOTHING_RECORDED_TEXT,
                durationSeconds = durationSeconds.takeIf { it > 0 },
                timestampMillis = origin?.recordedAtMillis?.takeIf { it > 0L }
                    ?: file.lastModified().takeIf { it > 0L }
                    ?: System.currentTimeMillis(),
                routeLabel = route?.first,
                routeSampleRate = route?.second,
                audioPath = keptAudio,
                sourceNoteId = origin?.noteId?.takeIf { it.isNotBlank() } ?: extractWatchNoteId(path)
            )
            // On disk, or it does not count: the line is all that points at the file.
            entry != null && TranscriptionHistory.flush()
        } catch (e: Exception) {
            android.util.Log.w(TAG, "could not mark an empty recording in History", e)
            false
        }
    }

    /**
     * Checkpoints a recording the instant it stops, before any upload is attempted.
     * If the process is killed mid-upload — the one case a failure callback cannot cover —
     * this is what lets the next launch offer the audio back instead of stranding it.
     */
    @Suppress("ApplySharedPref")
    private fun markRecordingPending(file: File, durationSeconds: Int) {
        // There is one checkpoint. If it still names an earlier recording, that one was
        // cut off mid-upload and never claimed, and overwriting the pointer would orphan
        // its audio. It joins the queue first.
        val prefs = prefs()
        val earlier = prefs.getString(PREF_PENDING_AUDIO_PATH, null)
        if (earlier != null && earlier != file.absolutePath && File(earlier).exists()) {
            val item = UploadQueue.Item(
                earlier,
                prefs.getInt(PREF_PENDING_AUDIO_DURATION, 0),
                prefs.getLong(PREF_PENDING_AUDIO_AT, 0L)
            )
            UploadQueue.update(prefs) { UploadQueue.addOrMoveToBack(it, item) }
        }
        prefs.edit()
            .putString(PREF_PENDING_AUDIO_PATH, file.absolutePath)
            .putInt(PREF_PENDING_AUDIO_DURATION, durationSeconds)
            .putLong(PREF_PENDING_AUDIO_AT, System.currentTimeMillis())
            .commit()   // synchronous: the process may not survive to flush an apply()
    }

    /** Only for [file]: a retry of an older recording must not clear a newer checkpoint. */
    private fun clearRecordingPending(file: File) {
        if (prefs().getString(PREF_PENDING_AUDIO_PATH, null) != file.absolutePath) return
        prefs().edit()
            .remove(PREF_PENDING_AUDIO_PATH)
            .remove(PREF_PENDING_AUDIO_DURATION)
            .remove(PREF_PENDING_AUDIO_AT)
            .apply()
    }

    /**
     * Keeps the raw API response beside the note so a bad transcription can be analysed
     * later. Stored as a file rather than on the history entry, which is read on every
     * history operation and must stay small.
     */
    private fun storeRawResponse(entryId: String, body: String) {
        try {
            val dir = File(getExternalFilesDir(android.os.Environment.DIRECTORY_DOCUMENTS), RESPONSES_DIR)
            if (!dir.exists() && !dir.mkdirs()) return
            File(dir, "$entryId.json").writeText(body)

            val stored = dir.listFiles { f -> f.name.endsWith(".json") } ?: return
            if (stored.size > MAX_STORED_RESPONSES) {
                stored.sortedBy { it.lastModified() }
                    .take(stored.size - MAX_STORED_RESPONSES)
                    .forEach { it.delete() }
            }
        } catch (e: Exception) {
            // Diagnostics are never worth failing a transcription over.
            e.printStackTrace()
        }
    }

    /**
     * Retains the most recent few recordings instead of deleting on success, so a bad
     * transcription can be re-run or shared rather than being unreproducible. Anything
     * beyond the cap, or older than the retention window, is dropped — as is anything the
     * pending retry still needs, which is always kept.
     */
    private fun cleanupAudioCache(keepPath: String?) {
        try {
            val files = audioFiles(this)
            if (files.isEmpty()) return

            val cutoff = System.currentTimeMillis() - AUDIO_RETENTION_MILLIS
            val keep = files
                .sortedByDescending { it.lastModified() }
                .take(MAX_RETAINED_AUDIO)
                .filter { it.lastModified() >= cutoff }
                .map { it.absolutePath }
                .toMutableSet()

            keepPath?.let { keep.add(it) }
            keep.addAll(unsentAudioPaths(prefs()))

            files.forEach { if (it.absolutePath !in keep) it.delete() }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /**
     * Sends everything in the queue, front first, one upload at a time. Each note is
     * saved to history as it lands. Only the last one is handed to the screen.
     */
    private fun retryUpload(quiet: Boolean = false) {
        // Already sending. A second run over the same files would upload the one in
        // flight twice. The service is in the foreground already, so returning is safe.
        // A quiet request still hears back, so the screen drops its "Sending" line.
        if (uploadInFlight) {
            if (quiet) sendQuietDone(failed = false)
            return
        }
        // The failure it reported is being acted on.
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .cancel(FAILED_NOTIFICATION_ID)

        createNotificationChannel()
        // Before anything that might stop the service: one started with
        // startForegroundService has to enter the foreground before it may stop.
        // dataSync, not microphone, because nothing is being recorded on this path. If a
        // recording is running, the service is in the foreground for that already.
        if (!isRecording) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    RECORDING_NOTIFICATION_ID,
                    buildUploadingNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(RECORDING_NOTIFICATION_ID, buildUploadingNotification())
            }
        }

        val prefs = prefs()
        val present = UploadQueue.update(prefs) { queue -> queue.filter { File(it.path).exists() } }
        if (present.isEmpty()) {
            prefs.edit().remove(PREF_FAILED_RETRY_AT).apply()
            if (quiet) {
                sendQuietDone(failed = false)
            } else if (!isRecording) {
                broadcastState(STATE_ERROR, "Saved audio is no longer available")
            }
            stopIfIdle()
            return
        }

        // A recording that goes in pieces takes the longest and is the likeliest to stop
        // at a rate limit, so it goes after the ones that take one request each.
        val run = present.sortedBy { goesInPieces(File(it.path), it.durationSeconds) }
        for (queued in run) {
            if (queued.watchNoteId.isNotBlank() && !watchOrigins.containsKey(queued.path)) {
                watchOrigins[queued.path] = WatchOrigin(
                    noteId = queued.watchNoteId,
                    nodeId = queued.watchNodeId,
                    target = WearProtocol.sanitizeTarget(queued.watchTarget),
                    recordedAtMillis = queued.recordedAtMillis
                )
            }
        }
        val first = run.first()
        synchronized(chainLock) {
            uploadInFlight = true
            retryRun.clear()
            retryRun.addAll(run.drop(1))
            runSuccesses = 0
            runSetAside = 0
            // A quiet run never starts under a recording; the screen checks, and so does this.
            quietRun = quiet && !isRecording
        }
        // Whatever an earlier failure said, this run is about to answer it afresh.
        liveLastError = null
        settleLiveState()
        if (!isRecording && !quietRun) broadcastState(STATE_LOADING)
        sendAudioToGroq(File(first.path), first.durationSeconds)
    }

    /**
     * Ingests a watch-recorded .m4a into the phone's existing upload/retry/history pipeline.
     * Reuses the phone's API key, Jargon Dictionary, Turbo/Large fallback, and offline queue.
     */
    private fun ingestWatchAudioCommand(intent: Intent) {
        createNotificationChannel()
        if (!isRecording) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    RECORDING_NOTIFICATION_ID,
                    buildUploadingNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(RECORDING_NOTIFICATION_ID, buildUploadingNotification())
            }
        }

        val path = intent.getStringExtra(EXTRA_WATCH_FILE_PATH)
        val durationSeconds = intent.getIntExtra(EXTRA_WATCH_DURATION, 0).coerceAtLeast(0)
        val noteId = intent.getStringExtra(EXTRA_WATCH_NOTE_ID).orEmpty()
        val nodeId = intent.getStringExtra(EXTRA_WATCH_NODE_ID).orEmpty()
        val target = WearProtocol.sanitizeTarget(intent.getStringExtra(EXTRA_WATCH_TARGET))
        val recordedAtMillis = intent.getLongExtra(EXTRA_WATCH_RECORDED_AT, 0L).coerceAtLeast(0L)
        val file = path?.let { File(it) }
        // A file of no bytes goes on: it is marked in History and the watch is told.
        if (file == null || !file.exists()) {
            stopIfIdle()
            return
        }

        val prefs = prefs()
        apiKey = prefs.getString("api_key", "").orEmpty()
        jargon = prefs.getString("api_jargon", "").orEmpty()
        if (!isRecording && !uploadInFlight) {
            deferClipboard = false
        }

        routes[file.absolutePath] = WearProtocol.WATCH_ROUTE_LABEL to WearProtocol.CAPTURE_SAMPLE_RATE
        if (noteId.isNotBlank() && nodeId.isNotBlank()) {
            watchOrigins[file.absolutePath] = WatchOrigin(noteId, nodeId, target, recordedAtMillis)
        }

        if (apiKey.isBlank()) {
            recordUploadFailure(file, durationSeconds, autoSend = false)
            if (noteId.isNotBlank() && nodeId.isNotBlank()) {
                WearStatusSender.send(
                    this,
                    nodeId,
                    noteId,
                    WearProtocol.STATUS_ERROR,
                    "Add Groq API key in Stow on phone"
                )
            }
            if (!prefs.getBoolean(PREF_UI_VISIBLE, false)) {
                showUploadFailedNotification("Watch note saved, but your Groq API key is missing.")
            }
            stopIfIdle()
            return
        }

        val joined = synchronized(chainLock) {
            if (uploadInFlight) {
                val item = UploadQueue.Item(
                    path = file.absolutePath,
                    durationSeconds = durationSeconds,
                    addedAtMillis = System.currentTimeMillis(),
                    watchNoteId = noteId,
                    watchNodeId = nodeId,
                    watchTarget = target,
                    recordedAtMillis = recordedAtMillis
                )
                UploadQueue.update(prefs) { UploadQueue.addOrMoveToBack(it, item) }
                retryRun.add(item)
                true
            } else {
                quietRun = false
                uploadInFlight = true
                retryRun.clear()
                runSuccesses = 0
                runSetAside = 0
                false
            }
        }
        settleLiveState()
        if (!isRecording) broadcastState(STATE_LOADING)

        if (joined) {
            if (noteId.isNotBlank() && nodeId.isNotBlank()) {
                WearStatusSender.send(this, nodeId, noteId, WearProtocol.STATUS_QUEUED, "Waiting in phone queue")
            }
        } else {
            try {
                markRecordingPending(file, durationSeconds)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            sendAudioToGroq(file, durationSeconds)
        }
        restoreUploadingNotification()
    }

    /**
     * Sends one recording. [model] is null for a fresh send, and the model is then chosen
     * from the usage count (see [GroqUsage.chooseModel]): turbo, or large when turbo is
     * out, or the other way round. The network retry keeps the model it had. A 429 tries
     * the other model once, [switched], before the recording goes back in the queue.
     */
    private fun sendAudioToGroq(
        file: File,
        durationSeconds: Int,
        attempt: Int = 0,
        model: String? = null,
        switched: Boolean = false,
        /** Sent in one request whatever its size: cutting it into pieces did not work. */
        whole: Boolean = false
    ) {
        acquireUploadWakeLock()

        if (attempt == 0 && !switched) {
            watchOrigins[file.absolutePath]?.let { origin ->
                WearStatusSender.send(
                    this,
                    origin.nodeId,
                    origin.noteId,
                    WearProtocol.STATUS_TRANSCRIBING
                )
            }
        }

        // Nothing was written to the file. Known without the network, and Groq would
        // only refuse it, on this try and on every one after it.
        if (file.exists() && file.length() == 0L) {
            // The History write is kept off the main thread, as it is for a transcript.
            try {
                pieceExecutor.execute {
                    try {
                        finishNoSpeech(file, durationSeconds, nothingRecorded = true)
                    } catch (e: Exception) {
                        failUpload(file, durationSeconds, "Error: ${e.message}")
                    }
                }
            } catch (e: java.util.concurrent.RejectedExecutionException) {
                finishNoSpeech(file, durationSeconds, nothingRecorded = true)
            }
            return
        }

        if (!isNetworkAvailable()) {
            failUpload(file, durationSeconds, "Error: No active internet connection found.", autoSend = true)
            return
        }

        // Too long or too large for one request, or already part way through: in pieces.
        if (!whole && attempt == 0 && model == null && shouldSendInPieces(file, durationSeconds)) {
            sendInPieces(file, durationSeconds)
            return
        }

        val chosen = model ?: try {
            GroqUsage.chooseModel(this, durationSeconds).also { choice ->
                choice.reason?.let { android.util.Log.i(TAG, "sending to ${choice.model}: $it") }
            }.model
        } catch (e: Exception) {
            // The usage store is a convenience; a fault in it never blocks a note.
            android.util.Log.w(TAG, "model choice failed", e)
            AudioTranscriber.MODEL_TURBO
        }

        // Shared with the re-transcribe path so the two cannot drift apart, and the same
        // for both models: jargon goes in as the prompt either way. Building it can throw,
        // for instance on a key with a character a header cannot carry, and an exception
        // here would otherwise leave the run marked as in flight for good.
        val request = try {
            AudioTranscriber.buildRequest(
                file = file,
                apiKey = apiKey,
                jargon = jargon,
                model = chosen
            )
        } catch (e: Exception) {
            failUpload(file, durationSeconds, "Error: could not build the request. Check the API key in Settings.")
            return
        }

        // Counted as it goes out. An upload that times out after Groq has the audio, or an
        // answer lost on the way back, may still have been charged.
        try {
            GroqUsage.recordSent(this, chosen)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "usage record failed", e)
        }

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                // One automatic retry: field connectivity drops out for a moment far more
                // often than it is genuinely unavailable. Do not stopSelf here — the service
                // has to stay alive to make the second attempt.
                if (attempt == 0) {
                    mainHandler.postDelayed({
                        sendAudioToGroq(
                            file,
                            durationSeconds,
                            attempt = 1,
                            model = chosen,
                            switched = switched,
                            whole = whole
                        )
                    }, RETRY_DELAY_MILLIS)
                    return
                }
                failUpload(file, durationSeconds, "Error: ${e.message}", autoSend = true)
            }

            override fun onResponse(call: Call, response: Response) {
                // Once this method has been entered OkHttp never calls onFailure, so an
                // exception escaping from it would leave the service running with nothing
                // to end it. Every step below either finishes or fails the upload.
                val responseBody = try {
                    response.body?.string()
                } catch (e: Exception) {
                    failUpload(
                        file,
                        durationSeconds,
                        "Error: the connection dropped while reading Groq's answer.",
                        autoSend = true
                    )
                    return
                }

                val rateLimited = response.code == 429
                val wait = if (response.isSuccessful) 0L else retryAfterSeconds(
                    response.header("retry-after"),
                    responseBody,
                    response.code
                )

                // Before anything can fail the upload: a 429's headers are worth keeping
                // too, and so is its wait, which keeps the next note off this model.
                // Charged when Groq answered 200, whether or not the body parses.
                try {
                    GroqUsage.record(
                        this@RecordingService,
                        chosen,
                        response.headers,
                        success = response.isSuccessful,
                        audioSeconds = durationSeconds,
                        refusedForSeconds = if (rateLimited) wait else 0
                    )
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "usage record failed", e)
                }

                // A tap and an instant stop. Until 2.9.0 this stayed in the Retry queue
                // as "API error 400" and was refused again on every retry. A file large
                // enough to hold speech is not taken at Groq's word: it stays in the queue.
                if (leavesAsEmpty(response.code, responseBody, file.length())) {
                    finishNoSpeech(file, durationSeconds, nothingRecorded = true)
                    return
                }

                if (!response.isSuccessful || responseBody == null) {
                    // A rate limit is per model, so the other one may well take it. Once,
                    // and not to a model Groq has already refused and not yet freed.
                    if (rateLimited && !switched) {
                        val other = GroqUsage.otherWhisper(chosen)
                        val otherRefused = try {
                            GroqUsage.isRefused(this@RecordingService, other)
                        } catch (e: Exception) {
                            false
                        }
                        if (!otherRefused) {
                            android.util.Log.i(TAG, "429 from $chosen, trying $other")
                            sendAudioToGroq(file, durationSeconds, model = other, switched = true, whole = whole)
                            return
                        }
                    }
                    // Groq will not take it whole. Whatever limit it hit, half is under it
                    // more often than not, and nothing is lost by trying.
                    if (response.code == 413 && !whole) {
                        val pieceMaxMs = try {
                            AudioSplitter.durationMs(file)?.let { AudioPieces.pieceMaxAfterRefusal(it) }
                        } catch (e: Exception) {
                            null
                        }
                        if (pieceMaxMs != null) {
                            android.util.Log.i(TAG, "413 for the whole recording, sending it in pieces")
                            sendInPieces(file, durationSeconds, pieceMaxMs)
                            return
                        }
                    }
                    // Keep the audio: a 429 or a transient 5xx is worth retrying by hand,
                    // but not before the server says a retry could succeed. After a 429
                    // that is when either model frees, since the retry goes to that one.
                    val countdown = if (rateLimited) {
                        try {
                            GroqUsage.secondsUntilAnyWhisperFree(this@RecordingService)
                        } catch (e: Exception) {
                            0L
                        }.takeIf { it > 0 } ?: wait
                    } else {
                        wait
                    }
                    // The recording itself is what Groq will not take. The ones behind
                    // it are sent all the same.
                    if (refusalIsTheRecordings(response.code, responseBody)) {
                        stepAside(file, durationSeconds, describeApiError(response.code, responseBody))
                        return
                    }
                    // A wait means Groq said a later try could work: a 429 or a 5xx.
                    failUpload(
                        file,
                        durationSeconds,
                        describeApiError(response.code, responseBody),
                        countdown,
                        autoSend = wait > 0
                    )
                    return
                }

                // Groq listened and heard nothing. Until 2.9.0 this went back to the Retry
                // queue as "Error parsing response" and cost a request on every retry.
                if (TranscriptionResponse.isNoSpeech(responseBody)) {
                    finishNoSpeech(file)
                    return
                }

                val parsed = try {
                    TranscriptionResponse.parse(responseBody)
                } catch (e: Exception) {
                    null
                }
                if (parsed == null) {
                    failUpload(file, durationSeconds, "Error parsing response")
                    return
                }
                finishTranscribed(file, durationSeconds, chosen, parsed, responseBody)
            }
        })
    }

    // region A recording sent in pieces

    /** Where the progress of a recording sent in pieces is kept between tries. */
    private fun pieceProgressFile(file: File): File =
        File(File(audioDir(this), PIECES_DIR_NAME).apply { mkdirs() }, file.name + ".json")

    /**
     * Whether [file] has to go to Groq in pieces. The queue's own length is trusted when
     * it has one. A large recording of unknown length is measured.
     */
    private fun goesInPieces(file: File, durationSeconds: Int): Boolean = try {
        val bytes = file.length()
        val seconds = if (durationSeconds > 0 || bytes <= AudioPieces.MEASURE_OVER_BYTES) {
            durationSeconds
        } else {
            ((AudioSplitter.durationMs(file) ?: 0L) / 1000).toInt()
        }
        AudioPieces.needsSplitting(bytes, seconds)
    } catch (e: Exception) {
        false
    }

    /** As [goesInPieces], and also a recording already part way through its pieces. */
    private fun shouldSendInPieces(file: File, durationSeconds: Int): Boolean = try {
        pieceProgressFile(file).exists() || goesInPieces(file, durationSeconds)
    } catch (e: Exception) {
        false
    }

    /**
     * Sends a long recording piece by piece, off the caller's thread. [maxPieceMs] is set
     * when Groq has just refused the whole recording and a shorter piece is to be tried.
     */
    private fun sendInPieces(file: File, durationSeconds: Int, maxPieceMs: Long? = null) {
        acquireUploadWakeLock()
        // Set once the joined note has been handed over for saving. A fault after that
        // must not put a recording that is already in History back in the queue.
        val handedOver = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            pieceExecutor.execute {
                try {
                    runPieces(file, durationSeconds, maxPieceMs, handedOver)
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "sending in pieces failed", e)
                    if (!handedOver.get()) {
                        failUpload(file, durationSeconds, CANNOT_SPLIT_MESSAGE, autoSend = false)
                    }
                }
            }
        } catch (e: Exception) {
            failUpload(file, durationSeconds, CANNOT_SPLIT_MESSAGE, autoSend = false)
        }
    }

    /** What one piece came to. */
    private sealed class PieceResult {
        /** Transcribed. [parsed] is null when Groq heard no speech in the piece. */
        class Done(val parsed: TranscriptionResponse.Parsed?, val model: String) : PieceResult()

        /** Groq refused the piece as too large. */
        class TooLarge(val body: String?) : PieceResult()

        /**
         * The run stops here. The pieces done so far are kept. [pieceRejected] means Groq
         * turned the piece itself down, as it would a file it cannot read.
         */
        class Stop(
            val message: String,
            val waitSeconds: Long,
            val autoSend: Boolean,
            val pieceRejected: Boolean = false
        ) : PieceResult()
    }

    /**
     * The splitting did not work for this recording. When nothing of it is transcribed
     * yet and it is small enough for one request, it goes whole, as every recording did
     * before pieces, and Groq decides. Otherwise it stays in the queue with [message].
     */
    private fun cannotSplit(
        file: File,
        durationSeconds: Int,
        progress: AudioPieces.Progress,
        progressFile: File,
        message: String
    ) {
        if (progress.pieces.isEmpty() && file.length() <= MAX_UPLOAD_BYTES) {
            android.util.Log.i(TAG, "could not send in pieces, sending whole: $message")
            progressFile.delete()
            sendAudioToGroq(file, durationSeconds, whole = true)
        } else {
            failUpload(file, durationSeconds, message, autoSend = false)
        }
    }

    private fun runPieces(
        file: File,
        durationSeconds: Int,
        forcedMaxPieceMs: Long?,
        handedOver: java.util.concurrent.atomic.AtomicBoolean
    ) {
        val progressFile = pieceProgressFile(file)
        dropStalePieceProgress(keep = progressFile)
        var progress = AudioPieces.decode(
            try { progressFile.takeIf { it.exists() }?.readText() } catch (e: Exception) { null },
            file.length(),
            file.lastModified()
        ) ?: AudioPieces.Progress(file.length(), file.lastModified())

        val totalMs = AudioSplitter.durationMs(file)
        if (totalMs == null) {
            cannotSplit(
                file,
                durationSeconds,
                progress,
                progressFile,
                "Stow could not read this recording to split it. The audio was kept."
            )
            return
        }
        progress = progress.copy(
            maxPieceMs = AudioPieces.startingPieceMs(progress.maxPieceMs, forcedMaxPieceMs, totalMs)
        )
        // Written before the first piece goes, so a retry knows this recording goes in
        // pieces even when Groq has already refused it whole.
        savePieceProgress(progressFile, progress)

        val pieceDir = File(cacheDir, PIECES_DIR_NAME).apply { mkdirs() }
        // One run at a time uses this folder, so anything in it was left by a run that died.
        pieceDir.listFiles()?.forEach { it.delete() }
        val pieceFile = File(pieceDir, "piece_" + file.name)
        try {
            while (totalMs - progress.doneUntilMs > PIECE_END_SLACK_MS) {
                if (!isNetworkAvailable()) {
                    failUpload(
                        file,
                        durationSeconds,
                        AudioPieces.stoppedNote(progress, totalMs) + "Error: No active internet connection found.",
                        autoSend = true
                    )
                    return
                }
                val startMs = progress.doneUntilMs
                val plannedEnd = AudioPieces.targetEnd(startMs, totalMs, progress.maxPieceMs)
                val endMs = if (plannedEnd >= totalMs) {
                    totalMs
                } else {
                    // At a pause when there is one close by, so no word is cut in two. Not
                    // past the piece limit: after a refusal the limit is the whole point.
                    val pause = try {
                        AudioPieces.quietestCut(
                            AudioSplitter.levelsAround(file, plannedEnd, AudioPieces.QUIET_SEARCH_MS),
                            plannedEnd
                        )
                    } catch (e: Exception) {
                        null
                    }
                    pause?.takeIf {
                        it > startMs + AudioPieces.MIN_TAIL_MS &&
                            it <= startMs + progress.maxPieceMs &&
                            it < totalMs
                    } ?: plannedEnd
                }
                val cut = try {
                    AudioSplitter.cut(file, startMs, endMs, pieceFile, AudioPieces.PIECE_MAX_BYTES)
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "could not cut a piece", e)
                    cannotSplit(
                        file,
                        durationSeconds,
                        progress,
                        progressFile,
                        AudioPieces.stoppedNote(progress, totalMs) + CANNOT_SPLIT_MESSAGE
                    )
                    return
                }
                // The audio ran out before the file said it would. Settled below.
                if (cut.bytes == 0L || cut.endMs <= startMs) break
                val pieceSeconds = ((cut.endMs - startMs + 999) / 1000).toInt().coerceAtLeast(1)

                when (val result = transcribePiece(pieceFile, pieceSeconds)) {
                    is PieceResult.Done -> {
                        progress = progress.plus(
                            AudioPieces.Piece(
                                endMs = cut.endMs,
                                model = result.model,
                                text = result.parsed?.text.orEmpty(),
                                avgLogprob = result.parsed?.avgLogprob,
                                maxNoSpeechProb = result.parsed?.maxNoSpeechProb,
                                maxCompressionRatio = result.parsed?.maxCompressionRatio
                            )
                        )
                        savePieceProgress(progressFile, progress)
                    }
                    is PieceResult.TooLarge -> {
                        val smaller = AudioPieces.halved(progress.maxPieceMs)
                        if (smaller == null) {
                            failUpload(
                                file,
                                durationSeconds,
                                AudioPieces.stoppedNote(progress, totalMs) + describeApiError(413, result.body),
                                autoSend = false
                            )
                            return
                        }
                        progress = progress.copy(maxPieceMs = smaller)
                        savePieceProgress(progressFile, progress)
                    }
                    is PieceResult.Stop -> {
                        if (result.pieceRejected && progress.pieces.isEmpty() && file.length() <= MAX_UPLOAD_BYTES) {
                            // Groq would not read the first piece. The cutting may be at
                            // fault, so the recording goes as it was recorded.
                            cannotSplit(file, durationSeconds, progress, progressFile, result.message)
                            return
                        }
                        failUpload(
                            file,
                            durationSeconds,
                            AudioPieces.stoppedNote(progress, totalMs) + result.message,
                            result.waitSeconds,
                            autoSend = result.autoSend
                        )
                        return
                    }
                }
            }
        } finally {
            pieceFile.delete()
        }

        // Anything short of the whole recording is a failure, never a shorter note: the
        // audio stays in the queue and the pieces done stay on record.
        if (progress.pieces.isEmpty() || totalMs - progress.doneUntilMs > PIECE_END_SLACK_MS) {
            cannotSplit(
                file,
                durationSeconds,
                progress,
                progressFile,
                AudioPieces.stoppedNote(progress, totalMs) +
                    "Stow could not read this recording to the end. The audio was kept."
            )
            return
        }
        val parsed = AudioPieces.combined(progress.pieces)
        if (parsed == null) {
            // Groq heard nothing in any piece. For a recording sent whole that is taken
            // as silence, because Groq heard the recording itself. Here it heard pieces
            // Stow cut, so it is not taken on trust: the recording goes whole if it can,
            // and otherwise stays in the queue.
            if (file.length() <= MAX_UPLOAD_BYTES) {
                progressFile.delete()
                sendAudioToGroq(file, durationSeconds, whole = true)
            } else {
                failUpload(
                    file,
                    durationSeconds,
                    "Groq heard no speech in any piece of this recording. The audio was kept.",
                    autoSend = false
                )
            }
            return
        }
        handedOver.set(true)
        val saved = finishTranscribed(
            file,
            durationSeconds,
            AudioPieces.mainModel(progress.pieces, AudioTranscriber.MODEL_TURBO),
            parsed,
            AudioPieces.encode(progress)
        )
        // Only once the note is in History. Until then a retry reuses every piece.
        if (saved) progressFile.delete()
    }

    /** One piece to Groq and back, on this thread. Mirrors what a whole recording gets. */
    private fun transcribePiece(piece: File, pieceSeconds: Int): PieceResult {
        var model = try {
            GroqUsage.chooseModel(this, pieceSeconds).model
        } catch (e: Exception) {
            AudioTranscriber.MODEL_TURBO
        }
        var switched = false
        var networkTries = 0
        while (true) {
            // Every try can run to the network timeout, so every try renews the lock.
            acquireUploadWakeLock()
            val request = try {
                AudioTranscriber.buildRequest(file = piece, apiKey = apiKey, jargon = jargon, model = model)
            } catch (e: Exception) {
                return PieceResult.Stop(
                    "Error: could not build the request. Check the API key in Settings.",
                    0,
                    autoSend = false
                )
            }
            try {
                GroqUsage.recordSent(this, model)
            } catch (e: Exception) {
                android.util.Log.w(TAG, "usage record failed", e)
            }
            val response = try {
                client.newCall(request).execute()
            } catch (e: IOException) {
                // One automatic retry, as for a whole recording.
                if (networkTries++ == 0) {
                    try {
                        Thread.sleep(RETRY_DELAY_MILLIS)
                    } catch (interrupted: InterruptedException) {
                        return PieceResult.Stop("Error: ${e.message}", 0, autoSend = true)
                    }
                    continue
                }
                return PieceResult.Stop("Error: ${e.message}", 0, autoSend = true)
            }
            val code = response.code
            val ok = response.isSuccessful
            val body = try {
                response.body?.string()
            } catch (e: Exception) {
                response.close()
                return PieceResult.Stop(
                    "Error: the connection dropped while reading Groq's answer.",
                    0,
                    autoSend = true
                )
            }
            val rateLimited = code == 429
            val wait = if (ok) 0L else retryAfterSeconds(response.header("retry-after"), body, code)
            try {
                GroqUsage.record(
                    this,
                    model,
                    response.headers,
                    success = ok,
                    audioSeconds = pieceSeconds,
                    refusedForSeconds = if (rateLimited) wait else 0
                )
            } catch (e: Exception) {
                android.util.Log.w(TAG, "usage record failed", e)
            }
            response.close()

            if (ok && body != null) {
                if (TranscriptionResponse.isNoSpeech(body)) return PieceResult.Done(null, model)
                val parsed = try {
                    TranscriptionResponse.parse(body)
                } catch (e: Exception) {
                    null
                } ?: return PieceResult.Stop("Error parsing response", 0, autoSend = false)
                return PieceResult.Done(parsed, model)
            }
            if (code == 413) return PieceResult.TooLarge(body)
            if (rateLimited && !switched) {
                val other = GroqUsage.otherWhisper(model)
                val otherRefused = try {
                    GroqUsage.isRefused(this, other)
                } catch (e: Exception) {
                    false
                }
                if (!otherRefused) {
                    android.util.Log.i(TAG, "429 from $model for a piece, trying $other")
                    model = other
                    switched = true
                    continue
                }
            }
            val countdown = if (rateLimited) {
                try {
                    GroqUsage.secondsUntilAnyWhisperFree(this)
                } catch (e: Exception) {
                    0L
                }.takeIf { it > 0 } ?: wait
            } else {
                wait
            }
            return PieceResult.Stop(
                describeApiError(code, body),
                countdown,
                autoSend = wait > 0,
                // Not the key and not a limit: Groq did not like the file.
                pieceRejected = refusalIsTheRecordings(code, body)
            )
        }
    }

    private fun savePieceProgress(progressFile: File, progress: AudioPieces.Progress) {
        try {
            val tmp = File(progressFile.parentFile, progressFile.name + ".tmp")
            tmp.writeText(AudioPieces.encode(progress))
            if (!tmp.renameTo(progressFile)) {
                progressFile.writeText(AudioPieces.encode(progress))
                tmp.delete()
            }
        } catch (e: Exception) {
            // Without it a retry starts this recording again from its first piece.
            android.util.Log.w(TAG, "could not save piece progress", e)
        }
    }

    /** Progress kept for a recording that is gone, discarded or already transcribed. */
    private fun dropStalePieceProgress(keep: File) {
        try {
            val dir = File(audioDir(this), PIECES_DIR_NAME)
            val waiting = unsentAudioPaths(prefs()).map { File(it).name + ".json" }.toSet() + keep.name
            dir.listFiles()?.forEach { if (it.name !in waiting) it.delete() }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // endregion

    /**
     * Groq returned a transcript: save it to History and end or continue the run. Shared
     * by a recording sent whole and one sent in pieces, where [parsed] is the pieces
     * joined. True once the note is saved. False when saving failed and the recording
     * went back in the queue.
     */
    private fun finishTranscribed(
        file: File,
        durationSeconds: Int,
        chosen: String,
        parsed: TranscriptionResponse.Parsed,
        responseBody: String
    ): Boolean {
        // Save history here, not in the UI: the activity may already be stopped
        // (screen off, another app) and would never receive the broadcast, which
        // used to lose the transcription outright. MainActivity updates this same
        // entry with polished/edited text later.
        val entry: TranscriptionHistory.Entry?
        try {
            val route = routes[file.absolutePath] ?: if (isWatchAudioFile(file.absolutePath)) {
                WearProtocol.WATCH_ROUTE_LABEL to WearProtocol.CAPTURE_SAMPLE_RATE
            } else {
                null
            }
            val originForTimestamp = watchOrigins[file.absolutePath]
            val sourceWatchNoteId = originForTimestamp?.noteId?.takeIf { it.isNotBlank() }
                ?: extractWatchNoteId(file.absolutePath)
            val capturedAt = originForTimestamp?.recordedAtMillis?.takeIf { it > 0L }
                ?: System.currentTimeMillis()
            entry = TranscriptionHistory.add(
                context = this@RecordingService,
                rawText = parsed.text,
                polishedText = null,
                durationSeconds = durationSeconds,
                timestampMillis = capturedAt,
                routeLabel = route?.first,
                routeSampleRate = route?.second,
                avgLogprob = parsed.avgLogprob,
                maxNoSpeechProb = parsed.maxNoSpeechProb,
                maxCompressionRatio = parsed.maxCompressionRatio,
                audioPath = file.absolutePath,
                model = chosen,
                sourceNoteId = sourceWatchNoteId
            )
        } catch (e: Exception) {
            // Nothing was saved, so the recording goes back in the queue.
            failUpload(file, durationSeconds, "Error parsing response")
            return false
        }
        val text = parsed.text
        val watchOrigin = watchOrigins.remove(file.absolutePath)
        val effectiveWatchNoteId = watchOrigin?.noteId?.takeIf { it.isNotBlank() }
            ?: extractWatchNoteId(file.absolutePath)
        val isWatchNote = watchOrigin != null || isWatchAudioFile(file.absolutePath)
        if (isWatchNote) {
            WebhookDropClient.enqueueWatchTranscript(
                context = this@RecordingService,
                noteId = effectiveWatchNoteId ?: entry?.id ?: file.nameWithoutExtension,
                text = text,
                recordedAtMillis = entry?.timestampMillis ?: System.currentTimeMillis(),
                durationSeconds = durationSeconds,
                route = WearProtocol.WATCH_ROUTE_LABEL,
                model = chosen,
                target = watchOrigin?.target ?: WearProtocol.TARGET_NOTE,
                taskCreatedOnWatch = false,
                preserveExisting = true
            )
        }

        // The note is saved. From here nothing may send this recording back to
        // the queue: a retry would upload it again and save it a second time.
        var newTotalUsage = -1
        try {
            routes.remove(file.absolutePath)
            clearUploadFailure(file)
            clearRecordingPending(file)
            // Keep this recording explicitly: it is the one the note points at.
            cleanupAudioCache(keepPath = file.absolutePath)
            if (entry != null) {
                storeRawResponse(entry.id, responseBody)
                android.util.Log.i(
                    TAG,
                    "decode stats: avgLogprob=${parsed.avgLogprob} " +
                        "maxNoSpeech=${parsed.maxNoSpeechProb} " +
                        "maxCompression=${parsed.maxCompressionRatio} " +
                        "warning=${entry.qualityWarning()}"
                )
            }
            // GroqUsage was updated when the response arrived; this only tells
            // the screen to redraw the usage line.
            newTotalUsage = durationSeconds
            // Ensure stow_history.json is flushed atomically before the service
            // stops itself and Android can reclaim the idle process.
            TranscriptionHistory.flush()
        } catch (e: Exception) {
            e.printStackTrace()
        }
        runSuccesses++

        val shouldNotifyWatch = isWatchNote && watchOrigin != null && watchOrigin.nodeId.isNotBlank()

        // More waiting in the same run: move straight on. The screen hears about
        // the last note only. Taking the next one and declaring the run over
        // happen under one lock, so a recording that stops at this moment either
        // joins this run or starts its own.
        val next = synchronized(chainLock) {
            var candidate = retryRun.poll()
            while (candidate != null && !File(candidate.path).exists()) {
                candidate = retryRun.poll()
            }
            if (candidate == null) uploadInFlight = false
            candidate
        }
        if (next != null) {
            // Mid-chain watch note: evaluate live recording state on the main thread,
            // copy strictly before STATUS_DONE, and chain immediately to the next upload.
            if (isWatchNote) {
                onMain {
                    if (text.isNotBlank() &&
                        shouldCopyToClipboard(
                            deferClipboard = deferClipboard,
                            isWatchNote = true,
                            isRecordingNow = isRecording,
                            quietRunNow = quietRun
                        )
                    ) {
                        tryCopyToClipboard(text)
                    }
                    if (shouldNotifyWatch && watchOrigin != null) {
                        WearStatusSender.send(
                            this@RecordingService,
                            watchOrigin.nodeId,
                            watchOrigin.noteId,
                            WearProtocol.STATUS_DONE,
                            WearProtocol.previewSnippet(text)
                        )
                    }
                }
            }
            sendAudioToGroq(File(next.path), next.durationSeconds)
            return true
        }
        releaseUploadWakeLock()

        // The run is over, and uploadInFlight is already false. Decide clipboard
        // ownership, pending-result state, STATUS_DONE, and UI broadcast in one
        // main-thread pass so recording/visibility transitions cannot race them.
        val landed = runSuccesses
        onMain {
            settleLiveState()
            if (isRecording || uploadInFlight) {
                // A newer recording, or its upload, has the screen. This note is
                // in History. Never clobber clipboard while recording is active,
                // but still copy a completed watch note if only another upload started.
                landedUnseen += landed
                if (!isRecording && isWatchNote && text.isNotBlank()) {
                    tryCopyToClipboard(text)
                }
                if (entry != null) showResultReadyNotification(text, entry.id)
                if (shouldNotifyWatch && watchOrigin != null) {
                    WearStatusSender.send(
                        this@RecordingService,
                        watchOrigin.nodeId,
                        watchOrigin.noteId,
                        WearProtocol.STATUS_DONE,
                        WearProtocol.previewSnippet(text)
                    )
                }
            } else if (quietRun) {
                quietRun = false
                val batch = landed + landedUnseen
                landedUnseen = 0
                if (isWatchNote) {
                    if (text.isNotBlank() &&
                        shouldCopyToClipboard(
                            deferClipboard = deferClipboard,
                            isWatchNote = true,
                            isRecordingNow = false,
                            quietRunNow = true
                        )
                    ) {
                        tryCopyToClipboard(text)
                    }
                    if (shouldNotifyWatch && watchOrigin != null) {
                        WearStatusSender.send(
                            this@RecordingService,
                            watchOrigin.nodeId,
                            watchOrigin.noteId,
                            WearProtocol.STATUS_DONE,
                            WearProtocol.previewSnippet(text)
                        )
                    }
                }
                sendQuietDone(failed = false, count = batch)
                // Away from the screen, the note is the only sign it was sent.
                // Tapping it opens Stow as it was, with the note in History.
                if (entry != null && !prefs().getBoolean(PREF_UI_VISIBLE, false)) {
                    showResultReadyNotification(text, entry.id)
                }
            } else {
                val batch = landed + landedUnseen
                landedUnseen = 0
                val uiVisible = prefs().getBoolean(PREF_UI_VISIBLE, false)
                val copied = if (text.isNotBlank() &&
                    shouldCopyToClipboard(
                        deferClipboard = deferClipboard,
                        isWatchNote = isWatchNote,
                        isRecordingNow = false,
                        quietRunNow = false
                    )
                ) {
                    tryCopyToClipboard(text)
                } else {
                    false
                }

                if (entry != null) {
                    // Only trust service copy to suppress consumePendingResult() when
                    // Stow was visible; background setPrimaryClip may be silently ignored
                    // on stricter Android builds, so foreground open refreshes clipboard.
                    prefs().edit()
                        .putString(PREF_PENDING_RESULT_ID, entry.id)
                        .putBoolean(PREF_PENDING_RESULT_RAW_ONLY, isWatchNote)
                        .putBoolean(PREF_PENDING_RESULT_COPIED, copied && uiVisible)
                        .apply()
                }

                if (shouldNotifyWatch && watchOrigin != null) {
                    WearStatusSender.send(
                        this@RecordingService,
                        watchOrigin.nodeId,
                        watchOrigin.noteId,
                        WearProtocol.STATUS_DONE,
                        WearProtocol.previewSnippet(text)
                    )
                }

                broadcastState(
                    STATE_SUCCESS,
                    text,
                    newTotalUsage,
                    durationSeconds,
                    entry?.id,
                    batchCount = batch,
                    skipAutoPolish = isWatchNote,
                    alreadyCopied = copied
                )

                // Keep the notification with one-tap Copy as a fallback whenever
                // the UI is not visible.
                if (entry != null && !uiVisible) {
                    showResultReadyNotification(text, entry.id)
                }
            }
            stopIfIdle()
        }
        return true
    }

    /** The end of a quiet run, for the screen to toast about and redraw Retry and usage. */
    private fun sendQuietDone(failed: Boolean, text: String? = null, count: Int = 0) {
        sendBroadcast(Intent(BROADCAST_STATE).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATE, STATE_QUIET_DONE)
            putExtra(EXTRA_FAILED, failed)
            if (text != null) putExtra(EXTRA_TEXT, text)
            putExtra(EXTRA_BATCH_COUNT, count)
        })
    }

    private fun broadcastState(
        state: String,
        text: String? = null,
        usage: Int = -1,
        durationSeconds: Int = -1,
        entryId: String? = null,
        batchCount: Int = 0,
        skipAutoPolish: Boolean = false,
        alreadyCopied: Boolean = false
    ) {
        // An error or a success changes what the service is doing, so the live state is
        // worked out again here, before the broadcast, and not at each exit.
        if (state == STATE_ERROR) {
            liveLastError = text
            settleLiveState()
        } else if (state == STATE_SUCCESS) {
            settleLiveState()
        }
        val intent = Intent(BROADCAST_STATE).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATE, state)
            if (text != null) {
                putExtra(EXTRA_TEXT, text)
            }
            if (usage != -1) {
                putExtra(EXTRA_USAGE, usage)
            }
            if (durationSeconds >= 0) {
                putExtra(EXTRA_DURATION, durationSeconds)
            }
            if (entryId != null) {
                putExtra(EXTRA_ENTRY_ID, entryId)
            }
            if (batchCount > 1) {
                putExtra(EXTRA_BATCH_COUNT, batchCount)
            }
            if (skipAutoPolish) {
                putExtra(EXTRA_SKIP_AUTO_POLISH, true)
            }
            if (alreadyCopied) {
                putExtra(EXTRA_ALREADY_COPIED, true)
            }
        }
        sendBroadcast(intent)
    }

    private fun prefs(): SharedPreferences =
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Tappable hand-off when the transcription finished with no UI on screen. */
    /** Tapping it opens Stow, where the Retry button and the reason are waiting. */
    /** A recording made away from the screen came back with no words in it. */
    private fun showNoSpeechNotification(nothingRecorded: Boolean = false) {
        val pendingIntent = PendingIntent.getActivity(
            this,
            FAILED_NOTIFICATION_ID,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, RESULT_CHANNEL_ID)
            .setContentTitle(if (nothingRecorded) TranscriptionHistory.NOTHING_RECORDED_TEXT else NO_SPEECH_SHORT)
            .setContentText(
                if (nothingRecorded) {
                    "The last recording was empty. History has a line for it."
                } else {
                    "Nothing was saved from the last recording."
                }
            )
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentIntent(pendingIntent)
            .setLocalOnly(true)
            .setAutoCancel(true)
            .build()
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(FAILED_NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            // Notification permission refused: the screen says so on return.
        }
    }

    private fun showUploadFailedNotification(message: String) {
        val pendingIntent = PendingIntent.getActivity(
            this,
            FAILED_NOTIFICATION_ID,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = message.replace('\n', ' ').trim() + " The audio is kept. Tap to open Stow and retry."
        val notification = NotificationCompat.Builder(this, RESULT_CHANNEL_ID)
            .setContentTitle("Upload failed")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentIntent(pendingIntent)
            .setLocalOnly(true)
            .setAutoCancel(true)
            .build()
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(FAILED_NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            // Notification permission refused: the Retry button is still there on return.
        }
    }

    private fun showResultReadyNotification(text: String, entryId: String? = null) {
        showResultReadyNotification(this, text, entryId)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    RECORDING_CHANNEL_ID,
                    "Stow Recording Channel",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
            // Default importance: this one has to be noticeable, since it fires only when
            // the app is not on screen and is the user's only route back to the result.
            manager.createNotificationChannel(
                NotificationChannel(
                    RESULT_CHANNEL_ID,
                    "Stow Transcription Ready",
                    NotificationManager.IMPORTANCE_DEFAULT
                )
            )
        }
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    private fun isNetworkAvailable(): Boolean {
        val connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = connectivityManager.activeNetwork ?: return false
        val activeNetwork = connectivityManager.getNetworkCapabilities(network) ?: return false
        // Capability-based rather than transport-based so VPN-only active networks
        // (Tailscale, WireGuard, corporate VPNs) are not misreported as offline.
        return activeNetwork.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun tryCopyToClipboard(text: String): Boolean {
        return try {
            copyToClipboard(text)
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText("Transcription", text)
        clipboard.setPrimaryClip(clip)
    }
}
