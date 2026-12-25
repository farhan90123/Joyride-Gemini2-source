package inc.`fun`.joyride.gemini

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Interface for Gemini REST operations so the scheduler and agent can be
 * thoroughly tested on JVM without live network access.
 */
interface GeminiTransport {
    suspend fun listModels(apiKey: String): List<String>
    suspend fun validateKey(apiKey: String, preferredModel: String): KeyValidationResult
    suspend fun generateContent(
        apiKey: String,
        model: String,
        body: JSONObject,
        timeoutMs: Long = 30_000L
    ): JSONObject
}

data class KeyValidationResult(
    val valid: Boolean,
    val status: KeyValidationStatus,
    val compatibleModels: Set<String> = emptySet(),
    val error: ClassifiedGeminiError? = null,
    val latencyMs: Long = 0L
)

/**
 * Official Google Gemini REST API client using OkHttp and the x-goog-api-key header
 * (compatible with both standard and Authorization API keys).
 */
class GeminiHttpClient(
    private val baseUrl: String = "https://generativelanguage.googleapis.com/v1beta"
) : GeminiTransport {

    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val baseClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    override suspend fun listModels(apiKey: String): List<String> = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$baseUrl/models?pageSize=100")
            .header("x-goog-api-key", apiKey.trim())
            .get()
            .build()
        try {
            baseClient.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw GeminiApiException(
                        GeminiErrorClassifier.classifyHttp(
                            response.code, text, response.header("Retry-After")
                        )
                    )
                }
                val models = JSONObject(text).optJSONArray("models") ?: JSONArray()
                buildList {
                    for (i in 0 until models.length()) {
                        val m = models.optJSONObject(i) ?: continue
                        val name = m.optString("name").removePrefix("models/")
                        if (name.isNotBlank()) add(name)
                    }
                }
            }
        } catch (e: GeminiApiException) {
            throw e
        } catch (e: Exception) {
            throw GeminiApiException(GeminiErrorClassifier.classifyThrowable(e), e)
        }
    }

    override suspend fun validateKey(
        apiKey: String,
        preferredModel: String
    ): KeyValidationResult = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val clean = apiKey.trim()
        if (clean.isEmpty()) {
            return@withContext KeyValidationResult(
                valid = false,
                status = KeyValidationStatus.INVALID,
                error = ClassifiedGeminiError(
                    kind = GeminiErrorKind.INVALID_API_KEY,
                    userMessage = "API key is empty.",
                    retryable = false,
                    switchKeyEligible = false
                )
            )
        }
        try {
            val models = listModels(clean)
            val compatible = models.filter { it.startsWith("gemini") }.toSet()
            val latency = System.currentTimeMillis() - started
            val hasPreferred = preferredModel.isBlank() || compatible.isEmpty() ||
                compatible.contains(preferredModel.removePrefix("models/"))
            if (!hasPreferred) {
                return@withContext KeyValidationResult(
                    valid = true,
                    status = KeyValidationStatus.VALID,
                    compatibleModels = compatible,
                    latencyMs = latency
                )
            }
            KeyValidationResult(
                valid = true,
                status = KeyValidationStatus.VALID,
                compatibleModels = compatible,
                latencyMs = latency
            )
        } catch (e: GeminiApiException) {
            val latency = System.currentTimeMillis() - started
            val status = when (e.classified.kind) {
                GeminiErrorKind.INVALID_API_KEY -> KeyValidationStatus.INVALID
                GeminiErrorKind.RATE_LIMITED, GeminiErrorKind.QUOTA_EXHAUSTED -> KeyValidationStatus.QUOTA_LIMITED
                GeminiErrorKind.NETWORK_DISCONNECTED, GeminiErrorKind.TIMEOUT -> KeyValidationStatus.NETWORK_ERROR
                GeminiErrorKind.UNSUPPORTED_MODEL -> KeyValidationStatus.UNSUPPORTED_MODEL
                else -> KeyValidationStatus.INVALID
            }
            KeyValidationResult(
                valid = false,
                status = status,
                error = e.classified,
                latencyMs = latency
            )
        }
    }

    override suspend fun generateContent(
        apiKey: String,
        model: String,
        body: JSONObject,
        timeoutMs: Long
    ): JSONObject = withContext(Dispatchers.IO) {
        val modelId = model.removePrefix("models/").trim()
        val client = if (timeoutMs == 45_000L) baseClient else baseClient.newBuilder()
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs + 10_000L, TimeUnit.MILLISECONDS)
            .build()
        val request = Request.Builder()
            .url("$baseUrl/models/$modelId:generateContent")
            .header("x-goog-api-key", apiKey.trim())
            .post(body.toString().toRequestBody(jsonType))
            .build()
        try {
            client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw GeminiApiException(
                        GeminiErrorClassifier.classifyHttp(
                            response.code, text, response.header("Retry-After")
                        )
                    )
                }
                try {
                    JSONObject(text)
                } catch (parseErr: Exception) {
                    throw GeminiApiException(
                        ClassifiedGeminiError(
                            kind = GeminiErrorKind.MALFORMED_RESPONSE,
                            httpCode = response.code,
                            userMessage = "Received invalid JSON from Gemini.",
                            retryable = true,
                            switchKeyEligible = true,
                            suggestedBackoffMs = 1_000L
                        ),
                        parseErr
                    )
                }
            }
        } catch (e: GeminiApiException) {
            throw e
        } catch (e: Exception) {
            throw GeminiApiException(GeminiErrorClassifier.classifyThrowable(e), e)
        }
    }

    fun shutdown() {
        baseClient.dispatcher.executorService.shutdown()
        baseClient.connectionPool.evictAll()
    }
}
