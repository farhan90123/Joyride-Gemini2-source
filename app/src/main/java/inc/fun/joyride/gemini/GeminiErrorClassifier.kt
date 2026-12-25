package inc.`fun`.joyride.gemini

import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException

/**
 * Classifies Gemini API, network, tool, and runtime errors into actionable
 * categories so the scheduler and agent coordinator can recover autonomously.
 */
enum class GeminiErrorKind {
    INVALID_API_KEY,
    UNAVAILABLE_CREDENTIALS,
    RATE_LIMITED,
    QUOTA_EXHAUSTED,
    TIMEOUT,
    NETWORK_DISCONNECTED,
    SERVER_ERROR,
    UNSUPPORTED_MODEL,
    INVALID_REQUEST,
    MALFORMED_RESPONSE,
    TOOL_EXECUTION_FAILED,
    ACCESSIBILITY_DISCONNECTED,
    PERMISSION_DENIED,
    CANCELLED,
    UNKNOWN
}

data class ClassifiedGeminiError(
    val kind: GeminiErrorKind,
    val httpCode: Int? = null,
    val userMessage: String,
    val retryable: Boolean,
    val switchKeyEligible: Boolean,
    val suggestedBackoffMs: Long = 0L,
    val retryAfterMs: Long? = null
)

class GeminiApiException(
    val classified: ClassifiedGeminiError,
    cause: Throwable? = null
) : IOException(classified.userMessage, cause)

object GeminiErrorClassifier {

    fun classifyHttp(
        httpCode: Int,
        body: String?,
        retryAfterHeader: String? = null
    ): ClassifiedGeminiError {
        val parsed = runCatching { JSONObject(body.orEmpty()).optJSONObject("error") }.getOrNull()
        val status = parsed?.optString("status").orEmpty().uppercase()
        val apiMessage = parsed?.optString("message").orEmpty()
        val rawMessage = apiMessage.lowercase()
        val retryAfterMs = parseRetryAfterMs(retryAfterHeader, parsed)
        val details = parsed?.optJSONArray("details")
        val reasons = buildSet {
            for (i in 0 until (details?.length() ?: 0)) {
                val detail = details?.optJSONObject(i) ?: continue
                detail.optString("reason").takeIf { it.isNotBlank() }?.let(::add)
                detail.optJSONObject("errorCode")
                    ?.optString("reason")
                    ?.takeIf { it.isNotBlank() }
                    ?.let(::add)
            }
        }
        val isRateLimited = httpCode == 429 || status == "RESOURCE_EXHAUSTED" ||
            reasons.any { it.uppercase() in setOf("RATE_LIMIT_EXCEEDED", "QUOTA_EXCEEDED", "USER_RATE_LIMIT_EXCEEDED") }
        val isTransientStatus = status in setOf("ABORTED", "INTERNAL", "UNAVAILABLE", "DEADLINE_EXCEEDED")

        return when {
            httpCode == 401 || (httpCode == 400 && rawMessage.contains("api key not valid")) ||
                rawMessage.contains("api_key_invalid") || status == "UNAUTHENTICATED" -> {
                ClassifiedGeminiError(
                    kind = GeminiErrorKind.INVALID_API_KEY,
                    httpCode = httpCode,
                    userMessage = "API key was rejected by Gemini. Check or replace this key.",
                    retryable = false,
                    switchKeyEligible = true
                )
            }
            httpCode == 403 || status == "PERMISSION_DENIED" -> {
                ClassifiedGeminiError(
                    kind = GeminiErrorKind.INVALID_API_KEY,
                    httpCode = httpCode,
                    userMessage = "API key does not have permission for this Gemini request (HTTP $httpCode).",
                    retryable = false,
                    switchKeyEligible = true
                )
            }
            isRateLimited -> {
                val isDailyQuota = rawMessage.contains("per day") || rawMessage.contains("daily") ||
                    rawMessage.contains("billing") || rawMessage.contains("quota exceeded for quota metric")
                if (isDailyQuota && retryAfterMs == null) {
                    ClassifiedGeminiError(
                        kind = GeminiErrorKind.QUOTA_EXHAUSTED,
                        httpCode = httpCode,
                        userMessage = "Gemini quota exhausted for this key.",
                        retryable = false,
                        switchKeyEligible = true,
                        suggestedBackoffMs = 60_000L
                    )
                } else {
                    val wait = (retryAfterMs ?: 4_000L).coerceIn(1_000L, 120_000L)
                    ClassifiedGeminiError(
                        kind = GeminiErrorKind.RATE_LIMITED,
                        httpCode = httpCode,
                        userMessage = "Gemini rate limit reached (HTTP $httpCode). Backing off.",
                        retryable = true,
                        switchKeyEligible = true,
                        suggestedBackoffMs = wait,
                        retryAfterMs = retryAfterMs
                    )
                }
            }
            httpCode == 404 || rawMessage.contains("model") && rawMessage.contains("not found") -> {
                ClassifiedGeminiError(
                    kind = GeminiErrorKind.UNSUPPORTED_MODEL,
                    httpCode = httpCode,
                    userMessage = "Selected Gemini model is unavailable for this API key (HTTP $httpCode).",
                    retryable = false,
                    switchKeyEligible = true
                )
            }
            isTransientStatus || retryAfterMs != null -> {
                val wait = (retryAfterMs ?: 1_000L).coerceIn(1_000L, 120_000L)
                ClassifiedGeminiError(
                    kind = GeminiErrorKind.SERVER_ERROR,
                    httpCode = httpCode,
                    userMessage = "Gemini reported a temporary error (HTTP $httpCode). Retrying with backoff.",
                    retryable = true,
                    switchKeyEligible = true,
                    suggestedBackoffMs = wait,
                    retryAfterMs = retryAfterMs
                )
            }
            httpCode == 400 -> {
                val detail = redactKey(apiMessage)
                    .replace(Regex("\\s+"), " ")
                    .take(240)
                ClassifiedGeminiError(
                    kind = GeminiErrorKind.INVALID_REQUEST,
                    httpCode = httpCode,
                    userMessage = if (detail.isBlank()) {
                        "Gemini rejected the request format (HTTP 400)."
                    } else {
                        "Gemini rejected the request (HTTP 400): $detail"
                    },
                    retryable = false,
                    switchKeyEligible = false
                )
            }
            httpCode in 500..599 -> {
                ClassifiedGeminiError(
                    kind = GeminiErrorKind.SERVER_ERROR,
                    httpCode = httpCode,
                    userMessage = "Gemini service temporarily unavailable (HTTP $httpCode).",
                    retryable = true,
                    switchKeyEligible = true,
                    suggestedBackoffMs = retryAfterMs ?: 2_000L,
                    retryAfterMs = retryAfterMs
                )
            }
            else -> {
                ClassifiedGeminiError(
                    kind = GeminiErrorKind.UNKNOWN,
                    httpCode = httpCode,
                    userMessage = "Gemini request failed (HTTP $httpCode).",
                    retryable = false,
                    switchKeyEligible = false
                )
            }
        }
    }

    fun classifyThrowable(error: Throwable): ClassifiedGeminiError = when (error) {
        is GeminiApiException -> error.classified
        is CancellationException -> ClassifiedGeminiError(
            kind = GeminiErrorKind.CANCELLED,
            userMessage = "Request cancelled.",
            retryable = false,
            switchKeyEligible = false
        )
        is SocketTimeoutException -> ClassifiedGeminiError(
            kind = GeminiErrorKind.TIMEOUT,
            userMessage = "Gemini request timed out.",
            retryable = true,
            switchKeyEligible = true,
            suggestedBackoffMs = 1_500L
        )
        is UnknownHostException -> ClassifiedGeminiError(
            kind = GeminiErrorKind.NETWORK_DISCONNECTED,
            userMessage = "No internet connection or cannot reach Gemini.",
            retryable = true,
            switchKeyEligible = false,
            suggestedBackoffMs = 3_000L
        )
        is IOException -> ClassifiedGeminiError(
            kind = GeminiErrorKind.NETWORK_DISCONNECTED,
            userMessage = "Network error communicating with Gemini.",
            retryable = true,
            switchKeyEligible = false,
            suggestedBackoffMs = 2_000L
        )
        else -> ClassifiedGeminiError(
            kind = GeminiErrorKind.UNKNOWN,
            userMessage = "Unexpected error: ${error.javaClass.simpleName}",
            retryable = false,
            switchKeyEligible = false
        )
    }

    private fun parseRetryAfterMs(header: String?, errorObj: JSONObject?): Long? {
        if (!header.isNullOrBlank()) {
            header.trim().toLongOrNull()?.let { return it * 1000L }
        }
        val details = errorObj?.optJSONArray("details") ?: return null
        for (i in 0 until details.length()) {
            val d = details.optJSONObject(i) ?: continue
            val delay = d.optString("retryDelay")
            if (delay.endsWith("s")) {
                delay.removeSuffix("s").toDoubleOrNull()?.let {
                    return (it * 1000.0).toLong().coerceAtLeast(0L)
                }
            }
        }
        return null
    }

    /** Scrub potential API keys from any log or UI string. */
    fun redactKey(text: String, keys: Collection<String> = emptyList()): String {
        var out = text.replace(Regex("AIza[0-9A-Za-z_\\-]{20,}"), "[REDACTED_KEY]")
        for (k in keys) {
            if (k.length >= 8) out = out.replace(k, maskKey(k))
        }
        return out
    }

    fun maskKey(key: String): String {
        val clean = key.trim()
        if (clean.length <= 8) return "••••"
        return "${clean.take(4)}••••${clean.takeLast(4)}"
    }
}
