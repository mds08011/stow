package io.github.mds08011.stow

import android.app.NotificationManager
import android.content.Context
import android.util.Log
import androidx.core.app.NotificationCompat
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Durable offline retry queue for outgoing [WristReplyReceiver] replies.
 * Pure serialization/pruning helpers stay free of Android framework calls for JVM unit tests;
 * persistence uses synchronous [android.content.SharedPreferences.Editor.commit] so a reply
 * spoken from the watch is never lost if the phone is offline or killed under Doze.
 */
object WristReplyQueue {

    private const val TAG = "StowWristReplyQueue"
    private const val PREF_PENDING_REPLIES = "bridge_pending_replies_json"
    private const val PREF_REPLIED_IDS = "bridge_replied_prompt_ids"
    const val MAX_ITEMS = 20
    private const val MAX_REPLIED_IDS = 64

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val lock = Any()
    private val flushLock = Any()
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "stow-wrist-reply-flush")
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

    data class PendingReply(
        val requestId: String,
        val replyUrl: String,
        val action: String,
        val replyText: String,
        val repliedAtMillis: Long,
        val expiresAtMillis: Long = 0L,
        val notificationId: Int = 0
    ) {
        fun isExpired(nowMillis: Long): Boolean =
            expiresAtMillis > 0L && nowMillis > expiresAtMillis
    }

    enum class SendOutcome {
        SENT,
        ALREADY_ACCEPTED,
        EXPIRED,
        RETRYABLE_ERROR,
        PERMANENT_ERROR
    }

    fun parse(json: String?): List<PendingReply> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val array = JSONArray(json)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.optJSONObject(i) ?: return@mapNotNull null
                val id = optString(obj, "id")
                val url = optString(obj, "reply_url")
                val action = optString(obj, "action").ifEmpty { WristBridgeProtocol.ACTION_REPLY }
                if (id.isEmpty() || url.isEmpty()) {
                    null
                } else {
                    PendingReply(
                        requestId = id,
                        replyUrl = url,
                        action = action,
                        replyText = if (obj.isNull("reply_text")) "" else obj.optString("reply_text", ""),
                        repliedAtMillis = obj.optLong("replied_at", 0L).coerceAtLeast(0L),
                        expiresAtMillis = obj.optLong("expires_at", 0L).coerceAtLeast(0L),
                        notificationId = obj.optInt("notification_id", 0)
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun serialize(items: List<PendingReply>): String {
        val array = JSONArray()
        for (item in items) {
            array.put(
                JSONObject()
                    .put("id", item.requestId)
                    .put("reply_url", item.replyUrl)
                    .put("action", item.action)
                    .put("reply_text", item.replyText)
                    .put("replied_at", item.repliedAtMillis)
                    .put("expires_at", item.expiresAtMillis)
                    .put("notification_id", item.notificationId)
            )
        }
        return array.toString()
    }

    fun enqueue(items: List<PendingReply>, item: PendingReply, maxItems: Int = MAX_ITEMS): List<PendingReply> {
        val deduped = items.filter { it.requestId != item.requestId } + item
        return if (deduped.size <= maxItems) deduped else deduped.takeLast(maxItems)
    }

    fun remove(items: List<PendingReply>, requestId: String): List<PendingReply> =
        items.filter { it.requestId != requestId }

    fun pruneExpired(items: List<PendingReply>, nowMillis: Long): Pair<List<PendingReply>, List<PendingReply>> {
        val expired = mutableListOf<PendingReply>()
        val valid = mutableListOf<PendingReply>()
        for (item in items) {
            if (item.isExpired(nowMillis)) expired.add(item) else valid.add(item)
        }
        return valid to expired
    }

    fun classifyHttpStatus(code: Int): SendOutcome = when {
        code in 200..299 -> SendOutcome.SENT
        code == 409 -> SendOutcome.ALREADY_ACCEPTED
        code == 410 -> SendOutcome.EXPIRED
        code == 408 || code == 429 || code >= 500 -> SendOutcome.RETRYABLE_ERROR
        else -> SendOutcome.PERMANENT_ERROR
    }

    internal fun parseRepliedIds(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val trimmed = raw.trim()
        if (trimmed.startsWith("[")) {
            return try {
                val arr = JSONArray(trimmed)
                (0 until arr.length()).mapNotNull { i ->
                    if (arr.isNull(i)) null else arr.optString(i, "").trim().takeIf { it.isNotEmpty() }
                }
            } catch (_: Exception) {
                emptyList()
            }
        }
        return trimmed.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }

    internal fun isRepliedId(raw: String?, requestId: String): Boolean {
        if (raw.isNullOrBlank() || requestId.isBlank()) return false
        return parseRepliedIds(raw).any { it == requestId }
    }

    internal fun recordRepliedId(raw: String?, requestId: String, maxSize: Int = MAX_REPLIED_IDS): String {
        val existing = parseRepliedIds(raw).filter { it != requestId }
        val combined = (existing + requestId).takeLast(maxSize)
        val arr = JSONArray()
        for (id in combined) arr.put(id)
        return arr.toString()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(RecordingService.PREFS_NAME, Context.MODE_PRIVATE)

    /** True if [requestId] was already answered OR is currently queued for offline retry. */
    fun hasReplied(context: Context, requestId: String): Boolean = synchronized(lock) {
        val p = prefs(context)
        if (isRepliedId(p.getString(PREF_REPLIED_IDS, null), requestId)) return@synchronized true
        parse(p.getString(PREF_PENDING_REPLIES, null)).any { it.requestId == requestId }
    }

    fun pendingCount(context: Context): Int = synchronized(lock) {
        parse(prefs(context).getString(PREF_PENDING_REPLIES, null)).size
    }

    @android.annotation.SuppressLint("ApplySharedPref")
    fun enqueueCommit(context: Context, item: PendingReply): Boolean {
        val appContext = context.applicationContext
        return synchronized(lock) {
            val p = prefs(appContext)
            val current = parse(p.getString(PREF_PENDING_REPLIES, null))
            val next = enqueue(current, item)
            p.edit().putString(PREF_PENDING_REPLIES, serialize(next)).commit()
        }
    }

    @android.annotation.SuppressLint("ApplySharedPref")
    fun markCompletedCommit(context: Context, requestId: String, recordAsReplied: Boolean): Boolean {
        val appContext = context.applicationContext
        return synchronized(lock) {
            val p = prefs(appContext)
            val current = parse(p.getString(PREF_PENDING_REPLIES, null))
            val next = remove(current, requestId)
            val editor = p.edit().putString(PREF_PENDING_REPLIES, serialize(next))
            if (recordAsReplied) {
                val updatedIds = recordRepliedId(p.getString(PREF_REPLIED_IDS, null), requestId)
                editor.putString(PREF_REPLIED_IDS, updatedIds)
            }
            editor.commit()
        }
    }

    fun sendOnce(context: Context, item: PendingReply): SendOutcome {
        val appContext = context.applicationContext
        if (item.isExpired(System.currentTimeMillis())) {
            return SendOutcome.EXPIRED
        }
        val cfg = BridgeConfig.load(appContext)
        if (!BridgeConfig.sameOrigin(cfg.bridgeSseUrl, item.replyUrl)) {
            Log.w(TAG, "Blocked queued wrist reply to mismatched origin for ${item.requestId}")
            return SendOutcome.PERMANENT_ERROR
        }
        val payload = WristBridgeProtocol.buildReplyJson(
            requestId = item.requestId,
            action = item.action,
            replyText = item.replyText,
            repliedAtMillis = item.repliedAtMillis
        )
        val reqBuilder = Request.Builder()
            .url(item.replyUrl)
            .header("Accept", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
        if (cfg.bearerToken.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${cfg.bearerToken}")
        }
        return try {
            client.newCall(reqBuilder.build()).execute().use { response ->
                classifyHttpStatus(response.code)
            }
        } catch (e: IOException) {
            Log.w(TAG, "Transient network error sending wrist reply ${item.requestId}: ${e.message}")
            SendOutcome.RETRYABLE_ERROR
        } catch (e: Exception) {
            Log.w(TAG, "Unexpected error sending wrist reply ${item.requestId}", e)
            SendOutcome.PERMANENT_ERROR
        }
    }

    /**
     * Serialized single-item delivery executed under [flushLock] so [WristReplyReceiver]
     * and [flushBlocking] never race or overwrite a settled "Reply sent" notification.
     */
    fun deliverPendingBlocking(context: Context, requestId: String): SendOutcome = synchronized(flushLock) {
        val appContext = context.applicationContext
        val item = synchronized(lock) {
            parse(prefs(appContext).getString(PREF_PENDING_REPLIES, null))
                .firstOrNull { it.requestId == requestId }
        } ?: return@synchronized SendOutcome.ALREADY_ACCEPTED

        val outcome = sendOnce(appContext, item)
        when (outcome) {
            SendOutcome.SENT, SendOutcome.ALREADY_ACCEPTED -> {
                markCompletedCommit(appContext, item.requestId, recordAsReplied = true)
                val summary = if (item.replyText.isNotEmpty()) item.replyText else item.action
                updateReplyNotification(appContext, item.notificationId, "Reply sent", summary, autoDismissMs = 2_500L)
            }
            SendOutcome.EXPIRED -> {
                markCompletedCommit(appContext, item.requestId, recordAsReplied = false)
                updateReplyNotification(appContext, item.notificationId, "Prompt expired", "Reply was not sent", autoDismissMs = 2_500L)
            }
            SendOutcome.PERMANENT_ERROR -> {
                markCompletedCommit(appContext, item.requestId, recordAsReplied = false)
                updateReplyNotification(appContext, item.notificationId, "Reply failed", "Server rejected reply")
            }
            SendOutcome.RETRYABLE_ERROR -> {
                updateReplyNotification(appContext, item.notificationId, "Reply queued", "Will retry while prompt stays open")
            }
        }
        outcome
    }

    fun flushAsync(context: Context) {
        val appContext = context.applicationContext
        executor.execute {
            flushBlocking(appContext)
        }
    }

    @android.annotation.SuppressLint("ApplySharedPref")
    fun flushBlocking(context: Context): Int = synchronized(flushLock) {
        val appContext = context.applicationContext
        val now = System.currentTimeMillis()
        val (valid, expired) = synchronized(lock) {
            val p = prefs(appContext)
            val current = parse(p.getString(PREF_PENDING_REPLIES, null))
            val split = pruneExpired(current, now)
            if (split.second.isNotEmpty()) {
                p.edit().putString(PREF_PENDING_REPLIES, serialize(split.first)).commit()
            }
            split
        }
        for (item in expired) {
            Log.i(TAG, "Dropped expired queued wrist reply ${item.requestId}")
            updateReplyNotification(appContext, item.notificationId, "Prompt expired", "Queued reply was not sent", autoDismissMs = 2_500L)
        }
        if (valid.isEmpty()) return@synchronized 0

        for (item in valid) {
            when (sendOnce(appContext, item)) {
                SendOutcome.SENT, SendOutcome.ALREADY_ACCEPTED -> {
                    markCompletedCommit(appContext, item.requestId, recordAsReplied = true)
                    val summary = if (item.replyText.isNotEmpty()) item.replyText else item.action
                    updateReplyNotification(appContext, item.notificationId, "Reply sent", summary, autoDismissMs = 2_500L)
                }
                SendOutcome.EXPIRED -> {
                    markCompletedCommit(appContext, item.requestId, recordAsReplied = false)
                    updateReplyNotification(appContext, item.notificationId, "Prompt expired", "Reply was not sent", autoDismissMs = 2_500L)
                }
                SendOutcome.PERMANENT_ERROR -> {
                    markCompletedCommit(appContext, item.requestId, recordAsReplied = false)
                    updateReplyNotification(appContext, item.notificationId, "Reply failed", "Server rejected reply")
                }
                SendOutcome.RETRYABLE_ERROR -> {
                    // Stop draining on transient failure; will retry on reconnect or next flush.
                    return@synchronized pendingCount(appContext)
                }
            }
        }
        pendingCount(appContext)
    }

    internal fun updateReplyNotification(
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

    private fun optString(obj: JSONObject, key: String): String =
        if (obj.isNull(key)) "" else obj.optString(key, "").trim()
}
