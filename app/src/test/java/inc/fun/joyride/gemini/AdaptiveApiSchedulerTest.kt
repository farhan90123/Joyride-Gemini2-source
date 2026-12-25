package inc.`fun`.joyride.gemini

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private class FakeGeminiTransport(
    private val handler: suspend (apiKey: String, model: String, body: JSONObject) -> JSONObject
) : GeminiTransport {
    override suspend fun listModels(apiKey: String): List<String> = listOf("gemini-helium", "gemini-3.5-flash-lite")
    override suspend fun validateKey(apiKey: String, preferredModel: String) =
        KeyValidationResult(true, KeyValidationStatus.VALID, setOf("gemini-helium", "gemini-3.5-flash-lite"))
    override suspend fun generateContent(apiKey: String, model: String, body: JSONObject, timeoutMs: Long) =
        handler(apiKey, model, body)
}

class AdaptiveApiSchedulerTest {

    @Test
    fun singleKeyExecutesNormally() = runBlocking {
        val store = GeminiKeyStore(InMemoryKeyStorage())
        store.addKey("test-api-key-single-1")
        val scheduler = AdaptiveApiScheduler(
            store,
            FakeGeminiTransport { _, _, _ -> JSONObject().put("ok", true) }
        )
        val res = scheduler.executeSingle(ScheduledSubtask("t1", "gemini-helium", JSONObject()))
        assertTrue(res.succeeded)
        assertEquals(ProcessingMode.SINGLE_KEY, scheduler.snapshot().processingMode)
        assertEquals(1L, scheduler.snapshot().completedRequests)
    }

    @Test
    fun multiKeyParallelExecutionMeasuresRealSpeedup() = runBlocking {
        val store = GeminiKeyStore(InMemoryKeyStorage())
        store.addKey("test-api-key-one-1", projectGroup = "proj-a")
        store.addKey("test-api-key-two-2", projectGroup = "proj-b")
        store.addKey("test-api-key-three-3", projectGroup = "proj-c")

        val scheduler = AdaptiveApiScheduler(
            store,
            FakeGeminiTransport { key, _, _ ->
                delay(120)
                JSONObject().put("key", key.takeLast(1))
            }
        )
        val tasks = (1..3).map { i -> ScheduledSubtask("sub-$i", "gemini-helium", JSONObject()) }
        val batch = scheduler.executeParallel(tasks)

        assertEquals(ProcessingMode.MULTI_KEY_PARALLEL, batch.modeUsed)
        assertEquals(3, batch.usedDistinctKeys)
        assertTrue(batch.results.all { it.succeeded })
        assertTrue("Expected speedup > 1.5x, got ${batch.measuredSpeedup}", batch.measuredSpeedup > 1.5)
    }

    @Test
    fun rateLimitOnOneKeyFailsOverToAnotherEligibleKey() = runBlocking {
        val store = GeminiKeyStore(InMemoryKeyStorage())
        store.addKey("test-api-key-bad-1")
        store.addKey("test-api-key-good-2")

        val calls = AtomicInteger(0)
        val scheduler = AdaptiveApiScheduler(
            store,
            FakeGeminiTransport { key, _, _ ->
                calls.incrementAndGet()
                if (key.endsWith("1")) {
                    throw GeminiApiException(
                        GeminiErrorClassifier.classifyHttp(429, """{"error":{"status":"RESOURCE_EXHAUSTED","message":"Rate limit"}}""", "5")
                    )
                }
                JSONObject().put("recovered", true)
            },
            sleep = {}
        )
        val res = scheduler.executeSingle(ScheduledSubtask("failover", "gemini-helium", JSONObject()))
        assertTrue(res.succeeded)
        assertEquals(true, res.response?.getBoolean("recovered"))
        assertEquals(1L, scheduler.snapshot().rateLimitHits)
    }

    @Test
    fun triesAllConfiguredKeysBeforeReturningFailure() = runBlocking {
        val store = GeminiKeyStore(InMemoryKeyStorage())
        (1..5).forEach { i -> store.addKey("test-api-key-pool-$i") }

        val calls = AtomicInteger(0)
        val scheduler = AdaptiveApiScheduler(
            store,
            FakeGeminiTransport { key, _, _ ->
                calls.incrementAndGet()
                if (!key.endsWith("5")) {
                    throw GeminiApiException(
                        GeminiErrorClassifier.classifyHttp(
                            429,
                            """{"error":{"status":"RESOURCE_EXHAUSTED","message":"Rate limit"}}""",
                            "5"
                        )
                    )
                }
                JSONObject().put("recovered", true)
            },
            sleep = {}
        )

        val result = scheduler.executeSingle(ScheduledSubtask("all-keys", "gemini-helium", JSONObject()))

        assertTrue(result.succeeded)
        assertEquals(5, result.attempts)
        assertEquals(5, calls.get())
    }

    @Test
    fun waitsForRateLimitBackoffThenRetriesThePool() = runBlocking {
        val store = GeminiKeyStore(InMemoryKeyStorage())
        store.addKey("test-api-key-wait-1")
        store.addKey("test-api-key-wait-2")

        val clock = AtomicLong(1_000L)
        val callsByKey = ConcurrentHashMap<String, AtomicInteger>()
        val scheduler = AdaptiveApiScheduler(
            store,
            FakeGeminiTransport { key, _, _ ->
                val calls = callsByKey.computeIfAbsent(key) { AtomicInteger() }.incrementAndGet()
                if (calls == 1) {
                    throw GeminiApiException(
                        GeminiErrorClassifier.classifyHttp(
                            429,
                            """{"error":{"status":"RESOURCE_EXHAUSTED","message":"Rate limit"}}""",
                            "5"
                        )
                    )
                }
                JSONObject().put("recovered", true)
            },
            clock = clock::get,
            sleep = { duration -> clock.addAndGet(duration) }
        )

        val result = scheduler.executeSingle(ScheduledSubtask("retry-pool", "gemini-helium", JSONObject()))

        assertTrue(result.succeeded)
        assertEquals(3, result.attempts)
        assertTrue("Should honor Retry-After before retrying", clock.get() >= 6_000L)
    }

    @Test
    fun retriesHttp400OnlyWhenGeminiMarksItAsTransient() = runBlocking {
        val transientError =
            """{"error":{"code":400,"status":"UNAVAILABLE","message":"Temporary backend issue"}}"""
        val transientClassification = GeminiErrorClassifier.classifyHttp(400, transientError)
        assertTrue(transientClassification.retryable)
        assertEquals(GeminiErrorKind.SERVER_ERROR, transientClassification.kind)

        val invalidRequest =
            """{"error":{"code":400,"status":"INVALID_ARGUMENT","message":"Invalid request"}}"""
        val invalidClassification = GeminiErrorClassifier.classifyHttp(400, invalidRequest)
        assertFalse(invalidClassification.retryable)
        assertFalse(invalidClassification.switchKeyEligible)

        val store = GeminiKeyStore(InMemoryKeyStorage())
        store.addKey("test-api-key-transient-400-1")
        val clock = AtomicLong(1_000L)
        val calls = AtomicInteger(0)
        val scheduler = AdaptiveApiScheduler(
            store,
            FakeGeminiTransport { _, _, _ ->
                if (calls.incrementAndGet() == 1) {
                    throw GeminiApiException(transientClassification)
                }
                JSONObject().put("recovered", true)
            },
            clock = clock::get,
            sleep = { duration -> clock.addAndGet(duration) }
        )

        val result = scheduler.executeSingle(ScheduledSubtask("transient-400", "gemini-helium", JSONObject()))

        assertTrue(result.succeeded)
        assertEquals(2, result.attempts)
        assertEquals(2, calls.get())
        assertTrue(clock.get() >= 2_000L)
    }

    @Test
    fun exposesSanitizedReasonForPermanentHttp400() {
        val apiKey = "AIza" + "Abcdefghijklmnopqrstuvwxyz1234567890"
        val body = JSONObject()
            .put(
                "error",
                JSONObject()
                    .put("status", "INVALID_ARGUMENT")
                    .put("message", "Invalid temperature for model using key $apiKey")
            )
            .toString()

        val classified = GeminiErrorClassifier.classifyHttp(400, body)

        assertTrue(classified.userMessage.contains("Invalid temperature for model"))
        assertFalse(classified.userMessage.contains(apiKey))
        assertFalse(classified.retryable)
    }

    @Test
    fun detectsSharedQuotaWarningAndRedactsKeys() {
        val store = GeminiKeyStore(InMemoryKeyStorage())
        store.addKey("test-api-key-shared-a", projectGroup = "same-project")
        store.addKey("test-api-key-shared-b", projectGroup = "same-project")
        val scheduler = AdaptiveApiScheduler(
            store,
            FakeGeminiTransport { _, _, _ -> JSONObject() }
        )
        assertTrue(scheduler.snapshot().sharedQuotaWarning)

        val fakeApiKey = "AIza" + "SyD1234567890ABCDEFGHIJKLMNOPQR"
        val leaked = "Error with key $fakeApiKey"
        val scrubbed = GeminiErrorClassifier.redactKey(leaked)
        assertFalse(scrubbed.contains("AIzaSyD"))
        assertTrue(scrubbed.contains("[REDACTED_KEY]"))
    }
}
