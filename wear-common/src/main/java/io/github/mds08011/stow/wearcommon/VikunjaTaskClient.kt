package io.github.mds08011.stow.wearcommon

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Minimal, generic Vikunja REST client shared between :wear (optional standalone LTE task capture)
 * and :app (fallback task creation when a watch task note syncs via phone).
 *
 * Uses `PUT <baseUrl>/api/v1/projects/<projectId>/tasks` with a user-supplied HTTPS base URL
 * and least-privilege API token. Off unless explicitly configured by the user.
 */
object VikunjaTaskClient {

    private const val MAX_TITLE_CHARS = 120
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    data class Config(
        val baseUrl: String,
        val token: String,
        val projectId: Int
    ) {
        val isValid: Boolean
            get() = buildTasksEndpointUrl(baseUrl, projectId) != null && token.isNotBlank()
    }

    data class TaskPayload(
        val title: String,
        val description: String
    )

    sealed class Result {
        data class Created(val taskId: Long?) : Result()
        data class Failed(val message: String, val retryable: Boolean) : Result()
    }

    /**
     * Validates and builds `https://<host>[/base]/api/v1/projects/<projectId>/tasks`.
     * Rejects non-HTTPS URLs and non-positive project IDs.
     */
    fun buildTasksEndpointUrl(baseUrl: String, projectId: Int): String? {
        if (projectId <= 0) return null
        val trimmed = baseUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return null
        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        if (!parsed.isHttps) return null
        val root = parsed.toString().trimEnd('/')
        return if (root.endsWith("/api/v1")) {
            "$root/projects/$projectId/tasks"
        } else {
            "$root/api/v1/projects/$projectId/tasks"
        }
    }

    /**
     * Splits a dictated transcript into a concise single-line Vikunja task title (<= 120 chars)
     * and preserves the full transcript in the description when it is longer or multi-line.
     */
    fun buildTaskPayload(transcript: String): TaskPayload {
        val normalized = transcript.trim()
        val singleLine = normalized.replace(Regex("\\s+"), " ").trim()
        if (singleLine.length <= MAX_TITLE_CHARS) {
            return TaskPayload(title = singleLine, description = if (normalized != singleLine) normalized else "")
        }
        val cut = singleLine.take(MAX_TITLE_CHARS)
        val boundary = cut.lastIndexOf(' ').takeIf { it >= MAX_TITLE_CHARS / 2 } ?: MAX_TITLE_CHARS
        val title = cut.substring(0, boundary).trimEnd(',', ';', ':', ' ') + "…"
        return TaskPayload(title = title, description = normalized)
    }

    fun createTask(config: Config, transcript: String): Result {
        val text = transcript.trim()
        if (text.isEmpty()) return Result.Failed("Empty task text", retryable = false)
        val url = buildTasksEndpointUrl(config.baseUrl, config.projectId)
            ?: return Result.Failed("Invalid Vikunja URL or project ID", retryable = false)
        if (config.token.isBlank()) {
            return Result.Failed("Missing Vikunja API token", retryable = false)
        }

        val payload = buildTaskPayload(text)
        val bodyJson = JSONObject()
            .put("title", payload.title)
            .apply {
                if (payload.description.isNotBlank()) {
                    put("description", payload.description)
                }
            }
            .toString()

        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${config.token.trim()}")
            .header("Accept", "application/json")
            .put(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    val taskId = try {
                        val id = JSONObject(raw).optLong("id", -1L)
                        if (id > 0L) id else null
                    } catch (_: Exception) {
                        null
                    }
                    Result.Created(taskId)
                } else {
                    val retryable = response.code == 429 || response.code >= 500
                    Result.Failed("Vikunja HTTP ${response.code}", retryable = retryable)
                }
            }
        } catch (e: IOException) {
            Result.Failed("Vikunja network error: ${e.message ?: "offline"}", retryable = true)
        } catch (e: Exception) {
            Result.Failed("Vikunja error: ${e.message ?: "unknown"}", retryable = false)
        }
    }
}
