package io.github.mds08011.stow

import android.content.Context
import android.util.Log
import io.github.mds08011.stow.wearcommon.VikunjaTaskClient
import io.github.mds08011.stow.wearcommon.WearProtocol
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Forwards watch-originated (or manually dropped) transcripts to the user's configured HTTPS
 * Webhook Drop URL (e.g. a Tailscale-only endpoint) and/or Vikunja project when target="task",
 * with a durable retry queue so offline drops are never lost.
 */
object WebhookDropClient {

    private const val TAG = "StowWebhookDrop"
    private const val PREF_QUEUE_JSON = "bridge_drop_queue_json"
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    private val lock = Any()
    private val flushLock = Any()
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "stow-webhook-drop")
    }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(RecordingService.PREFS_NAME, Context.MODE_PRIVATE)

    fun pendingCount(context: Context): Int = synchronized(lock) {
        WebhookDropQueue.parse(prefs(context).getString(PREF_QUEUE_JSON, null)).size
    }

    fun clearPending(context: Context) {
        synchronized(lock) {
            prefs(context).edit().remove(PREF_QUEUE_JSON).apply()
        }
    }

    /**
     * Durably enqueues a watch transcript for webhook drop and/or phone-side Vikunja task
     * creation if configured, using synchronous [android.content.SharedPreferences.Editor.commit]
     * so callers can safely acknowledge watch receipt only after persistence succeeds.
     *
     * Returns `true` when no destination is configured or persistence succeeded; `false` if
     * disk commit failed.
     */
    @android.annotation.SuppressLint("ApplySharedPref")
    fun enqueueWatchTranscript(
        context: Context,
        noteId: String,
        text: String,
        recordedAtMillis: Long,
        durationSeconds: Int,
        route: String,
        model: String,
        target: String = WearProtocol.TARGET_NOTE,
        taskCreatedOnWatch: Boolean = false,
        flushImmediately: Boolean = true,
        preserveExisting: Boolean = false
    ): Boolean {
        val appContext = context.applicationContext
        val cfg = BridgeConfig.load(appContext)
        val cleanTarget = WearProtocol.sanitizeTarget(target)
        val needWebhook = cfg.autoDropWatchNotes && cfg.hasValidDropWebhook
        val needVikunja = cleanTarget == WearProtocol.TARGET_TASK &&
            !taskCreatedOnWatch &&
            cfg.vikunjaConfig != null
        if (!needWebhook && !needVikunja) return true
        if (text.isBlank()) return true

        val item = WebhookDropQueue.Item(
            noteId = WearProtocol.sanitizeId(noteId),
            text = text.trim(),
            recordedAtMillis = recordedAtMillis,
            durationSeconds = durationSeconds.coerceAtLeast(0),
            route = route,
            model = model,
            target = cleanTarget,
            taskCreatedOnWatch = taskCreatedOnWatch,
            webhookPending = needWebhook,
            vikunjaPending = needVikunja
        )

        val committed = synchronized(lock) {
            val p = prefs(appContext)
            val current = WebhookDropQueue.parse(p.getString(PREF_QUEUE_JSON, null))
            val next = if (preserveExisting) {
                WebhookDropQueue.enqueueIfAbsent(current, item)
            } else {
                WebhookDropQueue.enqueue(current, item)
            }
            p.edit().putString(PREF_QUEUE_JSON, WebhookDropQueue.serialize(next)).commit()
        }
        if (committed && flushImmediately) {
            flushAsync(appContext)
        }
        return committed
    }

    fun flushAsync(context: Context, onFinished: ((remaining: Int) -> Unit)? = null) {
        val appContext = context.applicationContext
        executor.execute {
            val remaining = flushBlocking(appContext)
            onFinished?.invoke(remaining)
        }
    }

    fun flushBlocking(context: Context): Int = synchronized(flushLock) {
        val appContext = context.applicationContext
        val cfg = BridgeConfig.load(appContext)
        val snapshot = synchronized(lock) {
            WebhookDropQueue.parse(prefs(appContext).getString(PREF_QUEUE_JSON, null))
        }
        if (snapshot.isEmpty()) return@synchronized 0

        for (item in snapshot) {
            var updated = item

            if (updated.vikunjaPending) {
                val vk = cfg.vikunjaConfig
                if (vk == null) {
                    updated = updated.copy(vikunjaPending = false)
                } else {
                    // Always reconcile by source note ID before creating so neither a lost
                    // phone/watch response nor a watch restart across BT->LTE creates a duplicate.
                    val shouldReconcile = updated.noteId.isNotBlank()
                    if (!updated.vikunjaAttempted) {
                        updated = updated.copy(vikunjaAttempted = true)
                        persistItemUpdate(appContext, updated)
                    }
                    when (
                        val res = VikunjaTaskClient.createTask(
                            config = vk,
                            transcript = updated.text,
                            noteId = updated.noteId,
                            reconcileBeforeCreate = shouldReconcile
                        )
                    ) {
                        is VikunjaTaskClient.Result.Created -> {
                            Log.i(
                                TAG,
                                "Vikunja task ${res.taskId ?: ""} ready for ${updated.noteId}" +
                                    if (res.deduplicated) " (reconciled existing)" else ""
                            )
                            updated = updated.copy(
                                vikunjaPending = false,
                                taskCreatedOnPhone = true,
                                vikunjaTaskId = res.taskId
                            )
                        }
                        is VikunjaTaskClient.Result.Failed -> {
                            Log.w(TAG, "Vikunja task drop failed for ${updated.noteId}: ${res.message}")
                            if (!res.retryable) {
                                updated = updated.copy(vikunjaPending = false)
                            } else {
                                // Phone owns task creation for this note; pause queue draining
                                // so FIFO order is preserved and the receiver never races us.
                                persistItemUpdate(appContext, updated)
                                return@synchronized pendingCount(appContext)
                            }
                        }
                    }
                }
            }

            if (updated.webhookPending) {
                if (!cfg.hasValidDropWebhook) {
                    updated = updated.copy(webhookPending = false)
                } else {
                    when (postWebhook(cfg.dropWebhookUrl, cfg.bearerToken, updated)) {
                        PostResult.SENT -> {
                            Log.i(TAG, "Dropped note ${updated.noteId} to webhook")
                            updated = updated.copy(webhookPending = false)
                        }
                        PostResult.PERMANENT_ERROR -> {
                            Log.w(TAG, "Dropping ${updated.noteId} from webhook queue after permanent error")
                            updated = updated.copy(webhookPending = false)
                        }
                        PostResult.RETRYABLE_ERROR -> {
                            // Stop draining further webhook items on transient failure to preserve order.
                            persistItemUpdate(appContext, updated)
                            return@synchronized pendingCount(appContext)
                        }
                    }
                }
            }

            persistItemUpdate(appContext, updated)
        }

        pendingCount(appContext)
    }

    @android.annotation.SuppressLint("ApplySharedPref")
    private fun persistItemUpdate(context: Context, updated: WebhookDropQueue.Item) {
        synchronized(lock) {
            val p = prefs(context)
            val current = WebhookDropQueue.parse(p.getString(PREF_QUEUE_JSON, null))
            val next = WebhookDropQueue.updateOrRemove(current, updated)
            p.edit().putString(PREF_QUEUE_JSON, WebhookDropQueue.serialize(next)).commit()
        }
    }

    private enum class PostResult { SENT, RETRYABLE_ERROR, PERMANENT_ERROR }

    private fun postWebhook(url: String, bearerToken: String, item: WebhookDropQueue.Item): PostResult {
        val body = WebhookDropQueue.buildWebhookPayloadJson(item).toRequestBody(JSON_MEDIA_TYPE)
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .post(body)
        if (bearerToken.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer $bearerToken")
        }
        return try {
            client.newCall(reqBuilder.build()).execute().use { response ->
                when {
                    response.isSuccessful -> PostResult.SENT
                    response.code == 429 || response.code >= 500 -> {
                        Log.w(TAG, "Webhook HTTP ${response.code} for ${item.noteId} (retryable)")
                        PostResult.RETRYABLE_ERROR
                    }
                    else -> {
                        Log.w(TAG, "Webhook HTTP ${response.code} for ${item.noteId} (non-retryable)")
                        PostResult.PERMANENT_ERROR
                    }
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "Webhook network error for ${item.noteId}: ${e.message}")
            PostResult.RETRYABLE_ERROR
        } catch (e: Exception) {
            Log.w(TAG, "Webhook unexpected error for ${item.noteId}", e)
            PostResult.PERMANENT_ERROR
        }
    }
}
