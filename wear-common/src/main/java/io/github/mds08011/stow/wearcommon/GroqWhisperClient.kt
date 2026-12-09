package io.github.mds08011.stow.wearcommon

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Direct Groq Whisper client for standalone Wear OS transcription over Wi-Fi or LTE when
 * Phone Stow is out of Bluetooth range.
 *
 * Uses the exact same request parameters and Turbo -> Large 429 fallback as Phone Stow,
 * kept under its own filename so Stow Web's parity checker on `AudioTranscriber.kt` stays
 * unaffected.
 */
object GroqWhisperClient {

    const val MODEL_TURBO = "whisper-large-v3-turbo"
    const val MODEL_LARGE = "whisper-large-v3"
    const val MAX_UPLOAD_BYTES = 24L * 1024 * 1024

    private const val TRANSCRIPTION_URL = "https://api.groq.com/openai/v1/audio/transcriptions"
    private const val CONNECT_TIMEOUT_SECONDS = 30L
    private const val READ_TIMEOUT_SECONDS = 180L
    private const val WRITE_TIMEOUT_SECONDS = 120L

    data class ParsedTranscript(
        val text: String,
        val avgLogprob: Double?,
        val maxNoSpeechProb: Double?,
        val maxCompressionRatio: Double?
    )

    sealed class Result {
        data class Success(val parsed: ParsedTranscript, val model: String) : Result()
        data class Failure(val message: String, val retryable: Boolean) : Result()
    }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    fun buildRequest(file: File, apiKey: String, jargon: String, model: String): Request {
        val prompt = jargon.trim()
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", file.name, file.asRequestBody("audio/mp4".toMediaType()))
            .addFormDataPart("model", model)
            .addFormDataPart("language", "en")
            .addFormDataPart("temperature", "0")
            .addFormDataPart("response_format", "verbose_json")
            .apply {
                if (prompt.isNotEmpty()) {
                    addFormDataPart("prompt", prompt)
                }
            }
            .build()

        return Request.Builder()
            .url(TRANSCRIPTION_URL)
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .post(body)
            .build()
    }

    fun parseVerboseJson(body: String): ParsedTranscript? {
        val json = try {
            JSONObject(body)
        } catch (_: Exception) {
            return null
        }
        val text = if (json.isNull("text")) "" else json.optString("text", "")
        if (text.isBlank()) return null

        val segments = json.optJSONArray("segments")
            ?: return ParsedTranscript(text, null, null, null)

        val logprobs = ArrayList<Double>(segments.length())
        var maxNoSpeech = Double.NaN
        var maxCompression = Double.NaN

        for (i in 0 until segments.length()) {
            val segment = segments.optJSONObject(i) ?: continue
            val logprob = WearProtocol.optFiniteDouble(segment, "avg_logprob")
            if (logprob != null) logprobs.add(logprob)

            val noSpeech = WearProtocol.optFiniteDouble(segment, "no_speech_prob")
            if (noSpeech != null && (maxNoSpeech.isNaN() || noSpeech > maxNoSpeech)) {
                maxNoSpeech = noSpeech
            }

            val compression = WearProtocol.optFiniteDouble(segment, "compression_ratio")
            if (compression != null && (maxCompression.isNaN() || compression > maxCompression)) {
                maxCompression = compression
            }
        }

        return ParsedTranscript(
            text = text,
            avgLogprob = if (logprobs.isEmpty()) null else logprobs.average(),
            maxNoSpeechProb = if (maxNoSpeech.isNaN()) null else maxNoSpeech,
            maxCompressionRatio = if (maxCompression.isNaN()) null else maxCompression
        )
    }

    /**
     * Blocking transcription call for background worker threads.
     * Tries [MODEL_TURBO] first (with one transient network retry) and falls back to
     * [MODEL_LARGE] once on HTTP 429.
     */
    fun transcribeBlocking(file: File, apiKey: String, jargon: String): Result {
        if (!file.exists() || file.length() == 0L) {
            return Result.Failure("Saved audio missing", retryable = false)
        }
        if (file.length() > MAX_UPLOAD_BYTES) {
            return Result.Failure("Recording too large (>24 MB)", retryable = false)
        }
        if (apiKey.isBlank()) {
            return Result.Failure("Sync API key from phone Stow", retryable = true)
        }

        val first = executeModel(file, apiKey, jargon, MODEL_TURBO)
        if (first is ModelOutcome.RateLimited) {
            return when (val fallback = executeModel(file, apiKey, jargon, MODEL_LARGE)) {
                is ModelOutcome.Ok -> Result.Success(fallback.parsed, MODEL_LARGE)
                is ModelOutcome.RateLimited ->
                    Result.Failure("Groq rate limit — retry later", retryable = true)
                is ModelOutcome.Fail -> Result.Failure(fallback.message, fallback.retryable)
            }
        }
        return when (first) {
            is ModelOutcome.Ok -> Result.Success(first.parsed, MODEL_TURBO)
            is ModelOutcome.Fail -> Result.Failure(first.message, first.retryable)
            is ModelOutcome.RateLimited ->
                Result.Failure("Groq rate limit — retry later", retryable = true)
        }
    }

    private sealed class ModelOutcome {
        data class Ok(val parsed: ParsedTranscript) : ModelOutcome()
        object RateLimited : ModelOutcome()
        data class Fail(val message: String, val retryable: Boolean) : ModelOutcome()
    }

    private fun executeModel(
        file: File,
        apiKey: String,
        jargon: String,
        model: String
    ): ModelOutcome {
        val request = try {
            buildRequest(file, apiKey, jargon, model)
        } catch (_: Exception) {
            return ModelOutcome.Fail("Invalid Groq API key", retryable = false)
        }

        var lastIoError: IOException? = null
        for (attempt in 0..1) {
            try {
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (response.code == 429) return ModelOutcome.RateLimited
                    if (response.code == 401 || response.code == 403) {
                        return ModelOutcome.Fail("Groq key rejected — check phone", retryable = false)
                    }
                    if (response.code == 413) {
                        return ModelOutcome.Fail("Recording too large", retryable = false)
                    }
                    if (response.code >= 500) {
                        return ModelOutcome.Fail("Groq server error (${response.code})", retryable = true)
                    }
                    if (!response.isSuccessful) {
                        return ModelOutcome.Fail("Groq error ${response.code}", retryable = false)
                    }
                    val parsed = parseVerboseJson(body)
                        ?: return ModelOutcome.Fail("Empty response from Groq", retryable = true)
                    return ModelOutcome.Ok(parsed)
                }
            } catch (e: IOException) {
                lastIoError = e
                if (attempt == 0) {
                    try {
                        Thread.sleep(2000L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }
        return ModelOutcome.Fail(
            lastIoError?.message?.takeIf { it.isNotBlank() }?.let { "Network: $it" } ?: "Network error",
            retryable = true
        )
    }
}
