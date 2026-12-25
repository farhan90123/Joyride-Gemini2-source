package inc.`fun`.joyride.gemini

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

enum class ProcessingMode {
    SINGLE_KEY,
    MULTI_KEY_PARALLEL,
    DEGRADED_RECOVERY,
    OFFLINE
}

enum class TaskPriority {
    HIGH, NORMAL, LOW
}

data class ScheduledSubtask(
    val id: String,
    val model: String,
    val body: JSONObject,
    val priority: TaskPriority = TaskPriority.NORMAL,
    val dedupKey: String? = null,
    val timeoutMs: Long = 30_000L
)

data class SubtaskResult(
    val taskId: String,
    val keyId: String?,
    val keyLabel: String?,
    val response: JSONObject?,
    val error: ClassifiedGeminiError?,
    val latencyMs: Long,
    val attempts: Int
) {
    val succeeded: Boolean get() = response != null && error == null
}

data class ParallelBatchResult(
    val results: List<SubtaskResult>,
    val wallClockMs: Long,
    val sequentialEstimateMs: Long,
    val usedDistinctKeys: Int,
    val modeUsed: ProcessingMode
) {
    val measuredSpeedup: Double
        get() = if (wallClockMs <= 0L) 1.0 else sequentialEstimateMs.toDouble() / wallClockMs.toDouble()
}

data class SchedulerMetrics(
    val totalRegisteredKeys: Int = 0,
    val activeConnections: Int = 0,
    val activeWorkers: Int = 0,
    val requestsInProgress: Int = 0,
    val completedRequests: Long = 0,
    val failedRequests: Long = 0,
    val rateLimitHits: Long = 0,
    val avgResponseLatencyMs: Double = 0.0,
    val lastMeasuredSpeedup: Double = 1.0,
    val processingMode: ProcessingMode = ProcessingMode.OFFLINE,
    val sharedQuotaWarning: Boolean = false
)

/**
 * Intelligent multi-key adaptive scheduler and concurrent worker pool.
 *
 * - Scales workers dynamically with eligible API keys and actual workload.
 * - Scores keys by current load, EMA latency, backoff state, error rate, and model compatibility.
 * - Dispatches independent subtasks concurrently across distinct keys when beneficial.
 * - Deduplicates identical in-flight requests to avoid wasting quota.
 * - Respects Google HTTP 429 Retry-After headers and quota policies.
 * - Tracks real measured wall-clock vs sequential latency for honest performance reporting.
 */
class AdaptiveApiScheduler(
    private val keyStore: GeminiKeyStore,
    private val transport: GeminiTransport,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val maxRetriesPerTask: Int = 2
) {
    private val inProgress = AtomicInteger(0)
    private val activeWorkers = AtomicInteger(0)
    private val completed = AtomicLong(0)
    private val failed = AtomicLong(0)
    private val rateLimits = AtomicLong(0)
    private val latencySumMs = AtomicLong(0)
    private val latencyCount = AtomicLong(0)
    @Volatile private var lastSpeedup = 1.0
    private val roundRobin = AtomicInteger(0)
    private val inFlightDedup = ConcurrentHashMap<String, Deferred<SubtaskResult>>()

    private val _metrics = MutableStateFlow(snapshot())
    val metrics: StateFlow<SchedulerMetrics> = _metrics.asStateFlow()

    init {
        keyStore.addListener { _metrics.value = snapshot() }
    }

    fun snapshot(): SchedulerMetrics {
        val now = clock()
        val entries = keyStore.listEntries()
        val eligible = entries.filter { isEligibleNow(it, null, now) }
        val enabled = entries.filter { it.enabled && it.validationStatus != KeyValidationStatus.INVALID }
        val groups = enabled.map { it.projectGroup }.filter { it.isNotBlank() }
        val sharedWarning = groups.size > groups.toSet().size
        val mode = when {
            enabled.isEmpty() -> ProcessingMode.OFFLINE
            eligible.isEmpty() -> ProcessingMode.DEGRADED_RECOVERY
            eligible.size >= 2 -> ProcessingMode.MULTI_KEY_PARALLEL
            else -> ProcessingMode.SINGLE_KEY
        }
        val count = latencyCount.get()
        val avg = if (count > 0) latencySumMs.get().toDouble() / count else 0.0
        return SchedulerMetrics(
            totalRegisteredKeys = entries.size,
            activeConnections = eligible.size,
            activeWorkers = activeWorkers.get(),
            requestsInProgress = inProgress.get(),
            completedRequests = completed.get(),
            failedRequests = failed.get(),
            rateLimitHits = rateLimits.get(),
            avgResponseLatencyMs = avg,
            lastMeasuredSpeedup = lastSpeedup,
            processingMode = mode,
            sharedQuotaWarning = sharedWarning
        )
    }

    private fun isEligibleNow(entry: ApiKeyEntry, model: String?, now: Long): Boolean {
        if (!entry.enabled) return false
        if (entry.validationStatus == KeyValidationStatus.INVALID) return false
        if (entry.backoffUntilMs > now) return false
        if (model != null && entry.compatibleModels.isNotEmpty()) {
            val clean = model.removePrefix("models/")
            if (clean !in entry.compatibleModels) return false
        }
        return true
    }

    /**
     * Rank eligible keys using utilization, EMA latency, recent failure rate,
     * and optional distinct-project preference for concurrent subtasks.
     */
    private fun pickBestKey(
        model: String,
        excludedIds: Set<String>,
        avoidGroups: Set<String> = emptySet()
    ): ApiKeyEntry? {
        val now = clock()
        val all = keyStore.listEntries()
        val candidates = all.filter { isEligibleNow(it, model, now) && it.id !in excludedIds }
        if (candidates.isEmpty()) return null

        val offset = Math.floorMod(roundRobin.getAndIncrement(), candidates.size)
        return candidates.withIndex().minByOrNull { (idx, entry) ->
            val groupPenalty = if (entry.projectGroup.isNotBlank() && entry.projectGroup in avoidGroups) 500.0 else 0.0
            val loadPenalty = entry.activeRequests * 1_000.0
            val latencyScore = if (entry.avgLatencyMs > 0.0) entry.avgLatencyMs else 200.0
            val failRate = if (entry.totalRequests > 0) entry.failedRequests.toDouble() / entry.totalRequests else 0.0
            val failPenalty = failRate * 800.0
            val tieBreak = ((idx - offset + candidates.size) % candidates.size) * 1.0
            groupPenalty + loadPenalty + latencyScore + failPenalty + tieBreak
        }?.value
    }

    /** Execute a single Gemini request with adaptive key selection and bounded recovery. */
    suspend fun executeSingle(task: ScheduledSubtask): SubtaskResult {
        val dedup = task.dedupKey
        if (!dedup.isNullOrBlank()) {
            val existing = inFlightDedup[dedup]
            if (existing != null) return existing.await()
        }
        return coroutineScope {
            if (!dedup.isNullOrBlank()) {
                val deferred = async { runWithRecovery(task, emptySet()) }
                val prev = inFlightDedup.putIfAbsent(dedup, deferred)
                if (prev != null) {
                    deferred.cancel()
                    return@coroutineScope prev.await()
                }
                try {
                    deferred.await()
                } finally {
                    inFlightDedup.remove(dedup, deferred)
                }
            } else {
                runWithRecovery(task, emptySet())
            }
        }
    }

    /**
     * Execute multiple independent subtasks concurrently, scaling workers dynamically
     * up to the number of healthy API keys (or 1 worker in single-key mode).
     */
    suspend fun executeParallel(
        subtasks: List<ScheduledSubtask>,
        preferredGroups: Boolean = true
    ): ParallelBatchResult {
        if (subtasks.isEmpty()) {
            return ParallelBatchResult(emptyList(), 0L, 0L, 0, snapshot().processingMode)
        }
        if (subtasks.size == 1) {
            val started = clock()
            val single = executeSingle(subtasks.first())
            val wall = (clock() - started).coerceAtLeast(1L)
            return ParallelBatchResult(
                results = listOf(single),
                wallClockMs = wall,
                sequentialEstimateMs = single.latencyMs.coerceAtLeast(1L),
                usedDistinctKeys = if (single.keyId != null) 1 else 0,
                modeUsed = ProcessingMode.SINGLE_KEY
            )
        }

        val now = clock()
        val usableKeys = keyStore.listEntries().filter {
            it.enabled && it.validationStatus != KeyValidationStatus.INVALID && it.backoffUntilMs <= now
        }
        val workerCount = min(subtasks.size, maxOf(1, usableKeys.size))
        val modeUsed = if (workerCount >= 2) ProcessingMode.MULTI_KEY_PARALLEL else ProcessingMode.SINGLE_KEY
        val batchStart = clock()

        val sorted = subtasks.sortedBy { it.priority.ordinal }
        val usedGroups = ConcurrentHashMap.newKeySet<String>()

        val results = coroutineScope {
            val semaphore = kotlinx.coroutines.sync.Semaphore(workerCount)
            sorted.map { task ->
                async {
                    semaphore.acquire()
                    activeWorkers.incrementAndGet()
                    _metrics.value = snapshot()
                    try {
                        val avoid = if (preferredGroups) usedGroups.toSet() else emptySet()
                        val res = runWithRecovery(task, avoid)
                        res.keyId?.let { id ->
                            keyStore.listEntries().firstOrNull { it.id == id }?.projectGroup
                                ?.takeIf { it.isNotBlank() }?.let { usedGroups.add(it) }
                        }
                        res
                    } finally {
                        activeWorkers.decrementAndGet()
                        semaphore.release()
                        _metrics.value = snapshot()
                    }
                }
            }.awaitAll()
        }

        val wall = (clock() - batchStart).coerceAtLeast(1L)
        val seqEstimate = results.sumOf { it.latencyMs }.coerceAtLeast(1L)
        val distinctKeys = results.mapNotNull { it.keyId }.toSet().size
        if (workerCount >= 2 && results.size >= 2) {
            lastSpeedup = seqEstimate.toDouble() / wall.toDouble()
            _metrics.value = snapshot()
        }
        return ParallelBatchResult(
            results = results,
            wallClockMs = wall,
            sequentialEstimateMs = seqEstimate,
            usedDistinctKeys = distinctKeys,
            modeUsed = modeUsed
        )
    }

    private suspend fun runWithRecovery(
        task: ScheduledSubtask,
        avoidGroups: Set<String>
    ): SubtaskResult {
        val triedKeys = mutableSetOf<String>()
        var attempts = 0
        var lastError: ClassifiedGeminiError? = null
        var lastKeyId: String? = null
        var lastKeyLabel: String? = null
        val totalStart = clock()

        inProgress.incrementAndGet()
        _metrics.value = snapshot()
        try {
            val usableKeyCount = keyStore.listEntries().count {
                it.enabled && it.validationStatus != KeyValidationStatus.INVALID &&
                    (it.compatibleModels.isEmpty() || task.model.removePrefix("models/") in it.compatibleModels)
            }
            val maxAttempts = usableKeyCount.coerceAtLeast(1) *
                (maxRetriesPerTask.coerceAtLeast(0) + 1)
            var retryPass = 0

            while (attempts < maxAttempts) {
                currentCoroutineContext().ensureActive()
                val keyEntry = pickBestKey(task.model, triedKeys, avoidGroups)
                    ?: pickBestKey(task.model, triedKeys, emptySet())

                if (keyEntry == null) {
                    val retryableKeys = keyStore.listEntries().filter {
                        it.enabled && it.validationStatus != KeyValidationStatus.INVALID &&
                            (it.compatibleModels.isEmpty() || task.model.removePrefix("models/") in it.compatibleModels)
                    }
                    if (retryableKeys.isEmpty()) {
                        lastError = lastError ?: ClassifiedGeminiError(
                            kind = GeminiErrorKind.UNAVAILABLE_CREDENTIALS,
                            userMessage = "No eligible Gemini API keys are available. Check your key settings.",
                            retryable = false,
                            switchKeyEligible = false
                        )
                        break
                    }
                    if (lastError?.retryable != true || attempts >= maxAttempts) break

                    val now = clock()
                    val nextBackoff = retryableKeys
                        .map { it.backoffUntilMs }
                        .filter { it > now }
                        .minOrNull()
                    val waitMs = if (nextBackoff != null) {
                        nextBackoff - now
                    } else {
                        lastError?.suggestedBackoffMs?.takeIf { it > 0L }
                            ?: (500L * (1L shl retryPass.coerceIn(0, 4))).coerceAtMost(8_000L)
                    }
                    sleep(waitMs)
                    triedKeys.clear()
                    retryPass++
                    continue
                }

                attempts++
                lastKeyId = keyEntry.id
                lastKeyLabel = keyEntry.label
                triedKeys.add(keyEntry.id)
                val secret = keyStore.getSecret(keyEntry.id) ?: run {
                    continue
                }

                val reqStart = clock()
                keyStore.markRequestStarted(keyEntry.id, reqStart)
                try {
                    val response = transport.generateContent(secret, task.model, task.body, task.timeoutMs)
                    val latency = (clock() - reqStart).coerceAtLeast(1L)
                    keyStore.markRequestFinished(keyEntry.id, latency, null, clock())
                    completed.incrementAndGet()
                    latencySumMs.addAndGet(latency)
                    latencyCount.incrementAndGet()
                    return SubtaskResult(
                        taskId = task.id,
                        keyId = keyEntry.id,
                        keyLabel = keyEntry.label,
                        response = response,
                        error = null,
                        latencyMs = latency,
                        attempts = attempts
                    )
                } catch (e: CancellationException) {
                    keyStore.markRequestFinished(keyEntry.id, (clock() - reqStart).coerceAtLeast(1L), null, clock())
                    throw e
                } catch (e: Throwable) {
                    val latency = (clock() - reqStart).coerceAtLeast(1L)
                    val classified = GeminiErrorClassifier.classifyThrowable(e)
                    keyStore.markRequestFinished(keyEntry.id, latency, classified, clock())
                    lastError = classified
                    if (classified.kind == GeminiErrorKind.RATE_LIMITED ||
                        classified.kind == GeminiErrorKind.QUOTA_EXHAUSTED) {
                        rateLimits.incrementAndGet()
                    }
                    if (!classified.retryable && !classified.switchKeyEligible) {
                        break
                    }
                }
            }
            failed.incrementAndGet()
            return SubtaskResult(
                taskId = task.id,
                keyId = lastKeyId,
                keyLabel = lastKeyLabel,
                response = null,
                error = lastError,
                latencyMs = (clock() - totalStart).coerceAtLeast(1L),
                attempts = attempts
            )
        } finally {
            inProgress.decrementAndGet()
            _metrics.value = snapshot()
        }
    }
}
