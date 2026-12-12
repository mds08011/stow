package io.github.mds08011.stow.wearcommon

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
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
        data class Created(val taskId: Long?, val deduplicated: Boolean = false) : Result()
        data class Failed(val message: String, val retryable: Boolean) : Result()
    }

    /** Deterministic marker stored in Vikunja task descriptions for lost-response reconciliation. */
    fun noteIdMarker(noteId: String): String = "[stow_note_id:${noteId.trim()}]"

    /**
     * Builds the project tasks search endpoint used to check whether a source note ID already
     * produced a Vikunja task before retrying after an uncertain network outcome.
     */
    fun buildTasksSearchUrl(baseUrl: String, projectId: Int, query: String): String? {
        val base = buildTasksEndpointUrl(baseUrl, projectId) ?: return null
        val q = query.trim()
        if (q.isEmpty()) return null
        return base.toHttpUrlOrNull()
            ?.newBuilder()
            ?.addQueryParameter("s", q)
            ?.build()
            ?.toString()
    }

    /** Parses a Vikunja task list JSON array and returns the first task ID carrying [noteIdMarker]. */
    fun findTaskIdInSearchJson(json: String?, noteId: String): Long? {
        val cleanId = noteId.trim()
        if (json.isNullOrBlank() || cleanId.isEmpty()) return null
        val marker = noteIdMarker(cleanId)
        return try {
            val array = JSONArray(json)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val desc = if (obj.isNull("description")) "" else obj.optString("description", "")
                if (desc.contains(marker)) {
                    val id = obj.optLong("id", -1L)
                    if (id > 0L) return id
                }
            }
            null
        } catch (_: Exception) {
            null
        }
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
     * When [noteId] is provided, appends `[stow_note_id:<noteId>]` to the description so retries
     * and cross-device fallbacks can reconcile uncertain outcomes without creating duplicates.
     */
    fun buildTaskPayload(transcript: String, noteId: String? = null): TaskPayload {
        val normalized = transcript.trim()
        val singleLine = normalized.replace(Regex("\\s+"), " ").trim()
        val basePayload = if (singleLine.length <= MAX_TITLE_CHARS) {
            TaskPayload(title = singleLine, description = if (normalized != singleLine) normalized else "")
        } else {
            val cut = singleLine.take(MAX_TITLE_CHARS)
            val boundary = cut.lastIndexOf(' ').takeIf { it >= MAX_TITLE_CHARS / 2 } ?: MAX_TITLE_CHARS
            val title = cut.substring(0, boundary).trimEnd(',', ';', ':', ' ') + "…"
            TaskPayload(title = title, description = normalized)
        }
        val cleanId = noteId?.trim().orEmpty()
        if (cleanId.isEmpty()) return basePayload
        val marker = noteIdMarker(cleanId)
        val combinedDesc = if (basePayload.description.isBlank()) {
            marker
        } else {
            "${basePayload.description}\n\n$marker"
        }
        return basePayload.copy(description = combinedDesc)
    }

    sealed class SearchResult {
        data class Found(val taskId: Long) : SearchResult()
        object NotFound : SearchResult()
        data class Failed(val message: String, val retryable: Boolean) : SearchResult()
    }

    fun findExistingTask(config: Config, noteId: String): SearchResult {
        val cleanId = noteId.trim()
        if (cleanId.isEmpty() || config.token.isBlank()) {
            return SearchResult.Failed("Missing Vikunja search parameters", retryable = false)
        }
        val url = buildTasksSearchUrl(config.baseUrl, config.projectId, noteIdMarker(cleanId))
            ?: return SearchResult.Failed("Invalid Vikunja search URL", retryable = false)
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${config.token.trim()}")
            .header("Accept", "application/json")
            .get()
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val found = findTaskIdInSearchJson(response.body?.string(), cleanId)
                    if (found != null) SearchResult.Found(found) else SearchResult.NotFound
                } else {
                    val retryable = response.code == 429 || response.code >= 500
                    SearchResult.Failed("Vikunja search HTTP ${response.code}", retryable = retryable)
                }
            }
        } catch (e: IOException) {
            SearchResult.Failed("Vikunja search network error: ${e.message ?: "offline"}", retryable = true)
        } catch (e: Exception) {
            SearchResult.Failed("Vikunja search error: ${e.message ?: "unknown"}", retryable = false)
        }
    }

    fun createTask(
        config: Config,
        transcript: String,
        noteId: String? = null,
        reconcileBeforeCreate: Boolean = false
    ): Result {
        val text = transcript.trim()
        if (text.isEmpty()) return Result.Failed("Empty task text", retryable = false)
        val url = buildTasksEndpointUrl(config.baseUrl, config.projectId)
            ?: return Result.Failed("Invalid Vikunja URL or project ID", retryable = false)
        if (config.token.isBlank()) {
            return Result.Failed("Missing Vikunja API token", retryable = false)
        }

        val cleanId = noteId?.trim().orEmpty()
        if (reconcileBeforeCreate && cleanId.isNotEmpty()) {
            when (val search = findExistingTask(config, cleanId)) {
                is SearchResult.Found -> return Result.Created(search.taskId, deduplicated = true)
                is SearchResult.NotFound -> Unit
                is SearchResult.Failed -> return Result.Failed(search.message, retryable = search.retryable)
            }
        }

        val payload = buildTaskPayload(text, cleanId.ifEmpty { null })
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
