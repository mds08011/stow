package io.github.mds08011.stow

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Handles [RemoteInput] wrist voice replies and quick-action taps posted by [WristBridgeService].
 * Validates that [EXTRA_REPLY_URL] shares the same HTTPS origin as the configured Bridge SSE URL
 * before sending the user's bearer token.
 */
class WristReplyReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "StowWristReply"
        const val ACTION_WRIST_REPLY = "io.github.mds08011.stow.ACTION_WRIST_REPLY"
        const val KEY_TEXT_REPLY = "key_wrist_text_reply"
        const val EXTRA_REQUEST_ID = "extra_request_id"
        const val EXTRA_REPLY_URL = "extra_reply_url"
        const val EXTRA_ACTION_NAME = "extra_action_name"
        const val EXTRA_NOTIFICATION_ID = "extra_notification_id"
        const val EXTRA_EXPIRES_AT = "extra_expires_at"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "stow-wrist-reply")
        }
        // Bounded under Android's ~10 s BroadcastReceiver goAsync() ANR window.
        private val client: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .writeTimeout(3, TimeUnit.SECONDS)
                .readTimeout(4, TimeUnit.SECONDS)
                .callTimeout(8, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_WRIST_REPLY) return
        val appContext = context.applicationContext
        val requestId = intent.getStringExtra(EXTRA_REQUEST_ID).orEmpty().trim()
        val replyUrl = intent.getStringExtra(EXTRA_REPLY_URL).orEmpty().trim()
        val actionName = intent.getStringExtra(EXTRA_ACTION_NAME).orEmpty().trim()
        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0)
        val expiresAtMillis = intent.getLongExtra(EXTRA_EXPIRES_AT, 0L)
        val remoteInputBundle = RemoteInput.getResultsFromIntent(intent)
        val replyText = remoteInputBundle?.getCharSequence(KEY_TEXT_REPLY)?.toString().orEmpty().trim()

        if (requestId.isEmpty() || replyUrl.isEmpty()) return

        if (expiresAtMillis > 0L && System.currentTimeMillis() > expiresAtMillis) {
            Log.i(TAG, "Refusing late reply to expired prompt $requestId")
            updateNotification(appContext, notificationId, "Prompt expired", "Reply was not sent", autoDismissMs = 2_500L)
            return
        }

        val pendingResult = goAsync()
        executor.execute {
            try {
                val cfg = BridgeConfig.load(appContext)
                if (!BridgeConfig.sameOrigin(cfg.bridgeSseUrl, replyUrl)) {
                    Log.w(TAG, "Blocked wrist reply to mismatched origin for $requestId")
                    updateNotification(appContext, notificationId, "Blocked", "Reply URL did not match bridge origin")
                    return@execute
                }

                val effectiveAction = if (replyText.isNotEmpty()) {
                    WristBridgeProtocol.ACTION_REPLY
                } else {
                    actionName.ifEmpty { WristBridgeProtocol.ACTION_REPLY }
                }
                val payload = WristBridgeProtocol.buildReplyJson(
                    requestId = requestId,
                    action = effectiveAction,
                    replyText = replyText,
                    repliedAtMillis = System.currentTimeMillis()
                )

                val reqBuilder = Request.Builder()
                    .url(replyUrl)
                    .header("Accept", "application/json")
                    .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                if (cfg.bearerToken.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer ${cfg.bearerToken}")
                }

                client.newCall(reqBuilder.build()).execute().use { response ->
                    if (response.isSuccessful) {
                        Log.i(TAG, "Sent wrist reply for $requestId ($effectiveAction)")
                        val summary = if (replyText.isNotEmpty()) replyText else effectiveAction
                        updateNotification(appContext, notificationId, "Reply sent", summary, autoDismissMs = 2_500L)
                    } else {
                        Log.w(TAG, "Wrist reply failed for $requestId: HTTP ${response.code}")
                        updateNotification(appContext, notificationId, "Reply failed", "Server returned HTTP ${response.code}")
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Wrist reply error for $requestId", e)
                updateNotification(appContext, notificationId, "Reply failed", e.message ?: "Network error")
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun updateNotification(
        context: Context,
        notificationId: Int,
        title: String,
        text: String,
        autoDismissMs: Long = 0L
    ) {
        if (notificationId == 0) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val notification = NotificationCompat.Builder(context, WristBridgeService.PROMPT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle(title)
            .setContentText(text)
            .setSilent(true)
            .setAutoCancel(true)
            .apply {
                if (autoDismissMs > 0L) setTimeoutAfter(autoDismissMs)
            }
            .build()
        try {
            manager.notify(notificationId, notification)
        } catch (_: SecurityException) {
        }
    }
}
