package io.github.mds08011.stow

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.RemoteInput
import java.util.concurrent.Executors

/**
 * Handles [RemoteInput] wrist voice replies and quick-action taps posted by [WristBridgeService].
 * Validates same-origin and expiry, durably persists the pending reply to [WristReplyQueue]
 * BEFORE returning from [onReceive], and attempts immediate delivery with offline retry within expiry.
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

        private val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "stow-wrist-reply")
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

        val now = System.currentTimeMillis()
        if (expiresAtMillis > 0L && now > expiresAtMillis) {
            Log.i(TAG, "Refusing late reply to expired prompt $requestId")
            WristReplyQueue.updateReplyNotification(
                appContext,
                notificationId,
                "Prompt expired",
                "Reply was not sent",
                autoDismissMs = 2_500L
            )
            return
        }

        val cfg = BridgeConfig.load(appContext)
        if (!BridgeConfig.sameOrigin(cfg.bridgeSseUrl, replyUrl)) {
            Log.w(TAG, "Blocked wrist reply to mismatched origin for $requestId")
            WristReplyQueue.updateReplyNotification(
                appContext,
                notificationId,
                "Blocked",
                "Reply URL did not match bridge origin"
            )
            return
        }

        val effectiveAction = if (replyText.isNotEmpty()) {
            WristBridgeProtocol.ACTION_REPLY
        } else {
            actionName.ifEmpty { WristBridgeProtocol.ACTION_REPLY }
        }
        val pendingItem = WristReplyQueue.PendingReply(
            requestId = requestId,
            replyUrl = replyUrl,
            action = effectiveAction,
            replyText = replyText,
            repliedAtMillis = now,
            expiresAtMillis = expiresAtMillis,
            notificationId = notificationId
        )

        // Durably persist before returning from onReceive so process death or offline Doze
        // never drops a spoken wrist reply; WristBridgeService retries it within expiry.
        WristReplyQueue.enqueueCommit(appContext, pendingItem)

        val pendingResult = goAsync()
        executor.execute {
            try {
                when (WristReplyQueue.deliverPendingBlocking(appContext, requestId)) {
                    WristReplyQueue.SendOutcome.SENT,
                    WristReplyQueue.SendOutcome.ALREADY_ACCEPTED ->
                        Log.i(TAG, "Sent wrist reply for $requestId ($effectiveAction)")
                    WristReplyQueue.SendOutcome.EXPIRED ->
                        Log.i(TAG, "Wrist reply expired before delivery for $requestId")
                    WristReplyQueue.SendOutcome.PERMANENT_ERROR ->
                        Log.w(TAG, "Wrist reply permanently rejected for $requestId")
                    WristReplyQueue.SendOutcome.RETRYABLE_ERROR ->
                        Log.w(TAG, "Wrist reply queued for retry for $requestId")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Wrist reply error for $requestId; kept in retry queue", e)
                WristReplyQueue.updateReplyNotification(
                    appContext,
                    notificationId,
                    "Reply queued",
                    "Will retry while prompt stays open"
                )
            } finally {
                pendingResult.finish()
            }
        }
    }
}
