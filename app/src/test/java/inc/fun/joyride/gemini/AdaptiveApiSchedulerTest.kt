package inc.`fun`.joyride.gemini

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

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
        store.addKey("AIzaSingleKey0000000000000001")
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
        store.addKey("AIzaKeyOne0000000000000000001", projectGroup = "proj-a")
        store.addKey("AIzaKeyTwo0000000000000000002", projectGroup = "proj-b")
        store.addKey("AIzaKeyThree00000000000000003", projectGroup = "proj-c")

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
        store.addKey("AIzaBadKey0000000000000000001")
        store.addKey("AIzaGoodKey000000000000000002")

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
    fun detectsSharedQuotaWarningAndRedactsKeys() {
        val store = GeminiKeyStore(InMemoryKeyStorage())
        store.addKey("AIzaSharedA000000000000000001", projectGroup = "same-project")
        store.addKey("AIzaSharedB000000000000000002", projectGroup = "same-project")
        val scheduler = AdaptiveApiScheduler(
            store,
            FakeGeminiTransport { _, _, _ -> JSONObject() }
        )
        assertTrue(scheduler.snapshot().sharedQuotaWarning)

        val leaked = "Error with key AIzaSyD1234567890ABCDEFGHIJKLMNOPQR"
        val scrubbed = GeminiErrorClassifier.redactKey(leaked)
        assertFalse(scrubbed.contains("AIzaSyD"))
        assertTrue(scrubbed.contains("[REDACTED_KEY]"))
    }
}
