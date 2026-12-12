package io.github.mds08011.stow

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Opt-in foreground service that holds a single lightweight HTTPS Server-Sent Events (SSE) stream
 * to the user's configured Wrist Reply Bridge URL (e.g. a Tailscale-only endpoint via
 * `tailscale serve`).
 *
 * Incoming `event: prompt` payloads are posted as high-priority Android notifications with a
 * [RemoteInput] "Reply" action and up to two quick-action buttons. Wear OS automatically mirrors
 * these notifications to a paired watch with native wrist voice dictation.
 */
class WristBridgeService : Service() {

    companion object {
        private const val TAG = "StowWristBridge"
        const val BRIDGE_CHANNEL_ID = "StowWristBridgeStatus"
        const val PROMPT_CHANNEL_ID = "StowWristPrompts"
        private const val FOREGROUND_NOTIFICATION_ID = 201
        private const val BACKOFF_MIN_MS = 2_000L
        private const val BACKOFF_MAX_MS = 60_000L
        /**
         * Bounded SSE read timeout so half-open sockets after Doze/NAT drops are detected
         * and reconnected cleanly (servers send `: keepalive` every <= 25 s).
         */
        internal const val SSE_READ_TIMEOUT_SECONDS = 75L
        private const val PREF_LAST_EVENT_ID = "bridge_last_event_id"

        const val ACTION_START = "io.github.mds08011.stow.WRIST_BRIDGE_START"
        const val ACTION_STOP = "io.github.mds08011.stow.WRIST_BRIDGE_STOP"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var connectionStatus: String = "Off"
            private set

        fun syncState(context: Context) {
            val appContext = context.applicationContext
            val cfg = BridgeConfig.load(appContext)
            if (cfg.bridgeEnabled && cfg.hasValidBridgeSse) {
                val intent = Intent(appContext, WristBridgeService::class.java).apply {
                    action = ACTION_START
                }
                try {
                    ContextCompat.startForegroundService(appContext, intent)
                } catch (e: Exception) {
                    Log.w(TAG, "Could not start WristBridgeService", e)
                }
            } else if (isRunning) {
                try {
                    appContext.stopService(Intent(appContext, WristBridgeService::class.java))
                } catch (_: Exception) {
                }
            } else {
                connectionStatus = "Off"
            }
        }

        fun ensureChannels(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            manager.createNotificationChannel(
                NotificationChannel(
                    BRIDGE_CHANNEL_ID,
                    "Stow Wrist Bridge",
                    NotificationManager.IMPORTANCE_MIN
                ).apply {
                    setShowBadge(false)
                }
            )
            manager.createNotificationChannel(
                NotificationChannel(
                    PROMPT_CHANNEL_ID,
                    "Stow Wrist Prompts",
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
        }

        fun showPromptNotification(context: Context, prompt: WristBridgeProtocol.PromptEvent) {
            val appContext = context.applicationContext
            ensureChannels(appContext)
            val notificationId = WristBridgeProtocol.notificationIdFor(prompt.id)

            val replyInput = RemoteInput.Builder(WristReplyReceiver.KEY_TEXT_REPLY)
                .setLabel("Speak or type reply")
                .build()

            val replyIntent = Intent(appContext, WristReplyReceiver::class.java).apply {
                action = WristReplyReceiver.ACTION_WRIST_REPLY
                putExtra(WristReplyReceiver.EXTRA_REQUEST_ID, prompt.id)
                putExtra(WristReplyReceiver.EXTRA_REPLY_URL, prompt.replyUrl)
                putExtra(WristReplyReceiver.EXTRA_ACTION_NAME, WristBridgeProtocol.ACTION_REPLY)
                putExtra(WristReplyReceiver.EXTRA_NOTIFICATION_ID, notificationId)
                putExtra(WristReplyReceiver.EXTRA_EXPIRES_AT, prompt.expiresAtMillis)
            }
            // RemoteInput requires FLAG_MUTABLE on Android 12+ so the system can attach reply text.
            val mutableFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
            val replyPendingIntent = PendingIntent.getBroadcast(
                appContext,
                notificationId * 10,
                replyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag
            )
            val replyAction = NotificationCompat.Action.Builder(
                R.drawable.ic_stat_mic,
                "Reply",
                replyPendingIntent
            )
                .addRemoteInput(replyInput)
                .setAllowGeneratedReplies(true)
                .build()

            val builder = NotificationCompat.Builder(appContext, PROMPT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_mic)
                .setContentTitle(prompt.title)
                .setContentText(prompt.body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(prompt.body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setAutoCancel(true)
                .addAction(replyAction)

            val wearableExtender = NotificationCompat.WearableExtender()
                .addAction(replyAction)

            prompt.actions.forEachIndexed { index, label ->
                val quickIntent = Intent(appContext, WristReplyReceiver::class.java).apply {
                    action = WristReplyReceiver.ACTION_WRIST_REPLY
                    putExtra(WristReplyReceiver.EXTRA_REQUEST_ID, prompt.id)
                    putExtra(WristReplyReceiver.EXTRA_REPLY_URL, prompt.replyUrl)
                    putExtra(WristReplyReceiver.EXTRA_ACTION_NAME, label)
                    putExtra(WristReplyReceiver.EXTRA_NOTIFICATION_ID, notificationId)
                    putExtra(WristReplyReceiver.EXTRA_EXPIRES_AT, prompt.expiresAtMillis)
                }
                val quickPi = PendingIntent.getBroadcast(
                    appContext,
                    notificationId * 10 + index + 1,
                    quickIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                val quickAction = NotificationCompat.Action.Builder(0, label, quickPi).build()
                builder.addAction(quickAction)
                wearableExtender.addAction(quickAction)
            }

            builder.extend(wearableExtender)

            try {
                (appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                    .notify(notificationId, builder.build())
            } catch (e: SecurityException) {
                Log.w(TAG, "Missing notification permission for wrist prompt", e)
            }
        }
    }

    private val runningFlag = AtomicBoolean(false)
    private val reconnectRequested = AtomicBoolean(false)
    private val wakeSignal = Object()
    private var workerThread: Thread? = null
    @Volatile
    private var activeCall: Call? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val sseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(SSE_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always enter foreground state immediately when started via startForegroundService()
        // so ACTION_STOP or disabled config never triggers ForegroundServiceDidNotStartInTimeException.
        ensureChannels(this)
        val initialStatus = if (intent?.action == ACTION_STOP) "Stopping…" else "Connecting…"
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    FOREGROUND_NOTIFICATION_ID,
                    buildStatusNotification(initialStatus),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(FOREGROUND_NOTIFICATION_ID, buildStatusNotification(initialStatus))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not enter foreground state for WristBridgeService", e)
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_STOP) {
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        val cfg = BridgeConfig.load(this)
        if (!cfg.bridgeEnabled || !cfg.hasValidBridgeSse) {
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        isRunning = true
        registerNetworkWake()

        if (runningFlag.compareAndSet(false, true)) {
            workerThread = Thread({ runSseLoop() }, "stow-wrist-bridge").apply { start() }
        } else {
            // Config may have changed; reconnect immediately without waiting for backoff.
            reconnectRequested.set(true)
            activeCall?.cancel()
            synchronized(wakeSignal) { wakeSignal.notifyAll() }
        }

        return START_STICKY
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        runningFlag.set(false)
        isRunning = false
        connectionStatus = "Off"
        activeCall?.cancel()
        activeCall = null
        unregisterNetworkWake()
        synchronized(wakeSignal) { wakeSignal.notifyAll() }
        workerThread?.interrupt()
        workerThread = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun runSseLoop() {
        var backoffMs = BACKOFF_MIN_MS
        try {
            while (runningFlag.get()) {
                reconnectRequested.set(false)
                val cfg = BridgeConfig.load(this)
                if (!cfg.bridgeEnabled || !cfg.hasValidBridgeSse) {
                    stopSelf()
                    return
                }

                if (!hasInternet()) {
                    updateStatus("Waiting for network")
                    waitForRetry(BACKOFF_MAX_MS)
                    continue
                }

                val reqBuilder = Request.Builder()
                    .url(cfg.bridgeSseUrl)
                    .header("Accept", "text/event-stream")
                    .header("Cache-Control", "no-cache")
                if (cfg.bearerToken.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer ${cfg.bearerToken}")
                }
                val lastEventId = loadLastEventId()
                if (lastEventId.isNotEmpty()) {
                    reqBuilder.header("Last-Event-ID", lastEventId)
                }

                val call = sseClient.newCall(reqBuilder.build())
                activeCall = call
                var shouldBackoff = false
                try {
                    call.execute().use { response ->
                        if (!response.isSuccessful) {
                            updateStatus("HTTP ${response.code} · retrying")
                            shouldBackoff = true
                            return@use
                        }
                        backoffMs = BACKOFF_MIN_MS
                        updateStatus("Connected")
                        // Flush any replies queued while offline or during Doze.
                        WristReplyQueue.flushAsync(this)
                        val body = response.body ?: run {
                            shouldBackoff = true
                            return@use
                        }
                        val reader = BufferedReader(InputStreamReader(body.byteStream(), StandardCharsets.UTF_8))
                        var eventType = "message"
                        var eventId: String? = null
                        val dataLines = StringBuilder()

                        while (runningFlag.get()) {
                            val line = reader.readLine() ?: break
                            when {
                                line.isEmpty() -> {
                                    if (dataLines.isNotEmpty()) {
                                        handleSseEvent(eventType, eventId, dataLines.toString().trim(), cfg.bridgeSseUrl)
                                        dataLines.setLength(0)
                                    } else if (!eventId.isNullOrBlank()) {
                                        saveLastEventId(eventId)
                                    }
                                    eventType = "message"
                                    eventId = null
                                }
                                line.startsWith(":") -> {
                                    // SSE keepalive comment resets readTimeout
                                }
                                line.startsWith("id:") -> {
                                    val candidate = line.removePrefix("id:").trim()
                                    if (!candidate.contains('\u0000')) {
                                        eventId = candidate
                                    }
                                }
                                line.startsWith("event:") -> {
                                    eventType = line.removePrefix("event:").trim()
                                }
                                line.startsWith("data:") -> {
                                    if (dataLines.isNotEmpty()) dataLines.append('\n')
                                    dataLines.append(line.removePrefix("data:").trimStart())
                                }
                            }
                        }
                        // Clean EOF from server/proxy: avoid 0ms tight reconnect spin loop.
                        if (runningFlag.get() && !reconnectRequested.get()) {
                            updateStatus("Reconnecting…")
                            shouldBackoff = true
                        }
                    }
                } catch (e: Exception) {
                    if (runningFlag.get() && !reconnectRequested.get()) {
                        Log.w(TAG, "Wrist bridge SSE disconnected: ${e.message}")
                        updateStatus("Reconnecting…")
                        shouldBackoff = true
                    }
                } finally {
                    activeCall = null
                }

                if (shouldBackoff && runningFlag.get() && !reconnectRequested.get()) {
                    waitForRetry(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(BACKOFF_MAX_MS)
                }
            }
        } finally {
            runningFlag.set(false)
        }
    }

    private fun handleSseEvent(eventType: String, eventId: String?, data: String, bridgeBaseUrl: String) {
        val explicitId = eventId?.trim().orEmpty()
        if (eventType != "prompt" && eventType != "message") {
            if (explicitId.isNotEmpty()) saveLastEventId(explicitId)
            return
        }
        val prompt = WristBridgeProtocol.parsePromptEvent(data, bridgeBaseUrl) ?: return
        val cursorId = explicitId.ifEmpty { prompt.id }
        if (cursorId.isNotEmpty()) {
            saveLastEventId(cursorId)
        }
        if (prompt.expiresAtMillis > 0L && System.currentTimeMillis() > prompt.expiresAtMillis) {
            Log.i(TAG, "Ignoring already-expired wrist prompt ${prompt.id}")
            return
        }
        if (WristReplyQueue.hasReplied(this, prompt.id)) {
            Log.i(TAG, "Ignoring already-answered replayed wrist prompt ${prompt.id}")
            return
        }
        Log.i(TAG, "Received wrist prompt ${prompt.id}: ${prompt.title}")
        showPromptNotification(this, prompt)
    }

    private fun loadLastEventId(): String =
        getSharedPreferences(RecordingService.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(PREF_LAST_EVENT_ID, "")
            .orEmpty()
            .trim()

    @android.annotation.SuppressLint("ApplySharedPref")
    private fun saveLastEventId(eventId: String) {
        val clean = eventId.trim()
        if (clean.isEmpty()) return
        getSharedPreferences(RecordingService.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_LAST_EVENT_ID, clean.take(128))
            .commit()
    }

    private fun updateStatus(status: String) {
        if (!runningFlag.get()) return
        connectionStatus = status
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(FOREGROUND_NOTIFICATION_ID, buildStatusNotification(status))
        } catch (_: Exception) {
        }
    }

    private fun buildStatusNotification(status: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, BRIDGE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle("Stow Wrist Bridge")
            .setContentText(status)
            .setOngoing(true)
            .setSilent(true)
            .setLocalOnly(true) // Never mirror the persistent bridge-status bar to the watch
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(openIntent)
            .build()
    }

    private fun waitForRetry(delayMs: Long) {
        synchronized(wakeSignal) {
            if (!runningFlag.get()) return
            try {
                wakeSignal.wait(delayMs)
            } catch (_: InterruptedException) {
            }
        }
    }

    private fun hasInternet(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun registerNetworkWake() {
        if (networkCallback != null) return
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    synchronized(wakeSignal) { wakeSignal.notifyAll() }
                    WristReplyQueue.flushAsync(this@WristBridgeService)
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (_: Exception) {
        }
    }

    private fun unregisterNetworkWake() {
        val cb = networkCallback ?: return
        networkCallback = null
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }
}
