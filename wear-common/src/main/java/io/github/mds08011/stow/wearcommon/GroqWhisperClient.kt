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

    /**
     * Every result carries [requests]: how many requests this call put on the wire, by
     * model, whatever became of them. Phone Stow adds them to its usage count.
     */
    sealed class Result {
        abstract val requests: Map<String, Int>

        data class Success(
            val parsed: ParsedTranscript,
            val model: String,
            override val requests: Map<String, Int> = emptyMap()
        ) : Result()

        /**
         * Groq answered and heard nothing. The recording is finished with: sending the
         * same audio again gives the same answer and costs another request.
         */
        data class NoSpeech(
            val model: String,
            override val requests: Map<String, Int> = emptyMap()
        ) : Result()

        /**
         * [itemSpecific] means this one recording is the problem, such as one too large to
         * send, so the ones behind it are still worth trying. A rejected key is not.
         */
        data class Failure(
            val message: String,
            val retryable: Boolean,
            val itemSpecific: Boolean = false,
            override val requests: Map<String, Int> = emptyMap()
        ) : Result()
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
     * True when [body] is a well-formed answer whose transcript is empty: Groq listened
     * and heard no speech. A body that does not parse, or has no `text` at all, is a
     * broken answer and not this.
     */
    fun isNoSpeech(body: String?): Boolean {
        if (body.isNullOrBlank()) return false
        val json = try {
            JSONObject(body)
        } catch (_: Exception) {
            return false
        }
        if (!json.has("text") || json.isNull("text")) return false
        val text = json.opt("text") as? String ?: return false
        return text.isBlank()
    }

    /**
     * True when [body] is Groq's refusal of a recording with no audio in it, such as a
     * tap and an instant stop: a 400 with the code `audio_too_short`. The same file gets
     * the same answer every time.
     */
    fun isAudioTooShort(body: String?): Boolean {
        if (body.isNullOrBlank()) return false
        val error = try {
            JSONObject(body).optJSONObject("error")
        } catch (_: Exception) {
            null
        } ?: return false
        if (error.isNull("code")) return false
        return (error.opt("code") as? String) == "audio_too_short"
    }

    /**
     * Blocking transcription call for background worker threads.
     * Tries [MODEL_TURBO] first (with one transient network retry) and falls back to
     * [MODEL_LARGE] once on HTTP 429.
     */
    fun transcribeBlocking(file: File, apiKey: String, jargon: String): Result {
        if (!file.exists() || file.length() == 0L) {
            return Result.Failure("Saved audio missing", retryable = false, itemSpecific = true)
        }
        if (file.length() > MAX_UPLOAD_BYTES) {
            return Result.Failure("Recording too large (>24 MB)", retryable = false, itemSpecific = true)
        }
        if (apiKey.isBlank()) {
            return Result.Failure("Sync API key from phone Stow", retryable = true)
        }

        val requests = LinkedHashMap<String, Int>()
        val first = executeModel(file, apiKey, jargon, MODEL_TURBO, requests)
        val (last, model) = if (first is ModelOutcome.RateLimited) {
            executeModel(file, apiKey, jargon, MODEL_LARGE, requests) to MODEL_LARGE
        } else {
            first to MODEL_TURBO
        }
        return resultFor(last, model, requests)
    }

    /** What one model's last word means for the recording. Exposed for unit tests. */
    internal fun resultFor(outcome: ModelOutcome, model: String, requests: Map<String, Int>): Result =
        when (outcome) {
            is ModelOutcome.Ok -> Result.Success(outcome.parsed, model, requests)
            is ModelOutcome.NoSpeech -> Result.NoSpeech(model, requests)
            is ModelOutcome.RateLimited ->
                Result.Failure("Groq rate limit — retry later", retryable = true, requests = requests)
            is ModelOutcome.Fail ->
                Result.Failure(outcome.message, outcome.retryable, outcome.itemSpecific, requests)
        }

    /**
     * What a 2xx-or-not answer from Groq means, before any retry. Exposed for unit tests
     * so the blank-transcript rule can be checked without a network.
     */
    internal fun outcomeFor(status: Int, body: String): ModelOutcome = when {
        status == 429 -> ModelOutcome.RateLimited
        status == 401 || status == 403 ->
            ModelOutcome.Fail("Groq key rejected — check phone", retryable = false)
        status == 413 -> ModelOutcome.Fail("Recording too large", retryable = false, itemSpecific = true)
        status >= 500 -> ModelOutcome.Fail("Groq server error ($status)", retryable = true)
        // A timeout or a clash on Groq's side says nothing about the recording.
        status == 408 || status == 409 || status == 425 ->
            ModelOutcome.Fail("Groq error $status", retryable = true)
        // The model or the address is gone. That stops every recording, not this one.
        status == 404 -> ModelOutcome.Fail("Groq error 404", retryable = false)
        // Nothing was recorded. Parked, like any refusal of the one recording, so the
        // phone takes it over Bluetooth and marks it in History.
        status == 400 && isAudioTooShort(body) ->
            ModelOutcome.Fail("No speech recorded", retryable = false, itemSpecific = true)
        status !in 200..299 -> ModelOutcome.Fail("Groq error $status", retryable = false, itemSpecific = true)
        else -> {
            val parsed = parseVerboseJson(body)
            when {
                parsed != null -> ModelOutcome.Ok(parsed)
                isNoSpeech(body) -> ModelOutcome.NoSpeech
                else -> ModelOutcome.Fail("Empty response from Groq", retryable = true)
            }
        }
    }

    internal sealed class ModelOutcome {
        data class Ok(val parsed: ParsedTranscript) : ModelOutcome()
        object RateLimited : ModelOutcome()
        object NoSpeech : ModelOutcome()
        data class Fail(
            val message: String,
            val retryable: Boolean,
            val itemSpecific: Boolean = false
        ) : ModelOutcome()
    }

    private fun executeModel(
        file: File,
        apiKey: String,
        jargon: String,
        model: String,
        requests: MutableMap<String, Int>
    ): ModelOutcome {
        val request = try {
            buildRequest(file, apiKey, jargon, model)
        } catch (_: Exception) {
            return ModelOutcome.Fail("Invalid Groq API key", retryable = false)
        }

        var lastIoError: IOException? = null
        for (attempt in 0..1) {
            // Counted as it goes out: a request whose answer is lost may still be charged.
            requests[model] = (requests[model] ?: 0) + 1
            try {
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    return outcomeFor(response.code, body)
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
