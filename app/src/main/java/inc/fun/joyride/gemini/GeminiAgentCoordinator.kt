package inc.`fun`.joyride.gemini

import android.util.Base64
import inc.`fun`.joyride.tools.CapturedFrame
import inc.`fun`.joyride.tools.ToolContext
import inc.`fun`.joyride.tools.ToolRegistry
import inc.`fun`.joyride.tools.ToolResult
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class AgentPhase {
    IDLE,
    PLANNING,
    OBSERVING,
    THINKING,
    ACTING,
    VERIFYING,
    WAITING_CONFIRMATION,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class AgentStep(
    val index: Int,
    val description: String,
    val completed: Boolean = false
)

data class ActionRecord(
    val timestampMs: Long,
    val toolName: String,
    val argsSummary: String,
    val status: String,
    val summary: String
)

data class AgentUiState(
    val phase: AgentPhase = AgentPhase.IDLE,
    val goal: String = "",
    val statusMessage: String = "",
    val steps: List<AgentStep> = emptyList(),
    val lastReply: String = "",
    val lastError: String? = null,
    val activeTool: String? = null,
    val iteration: Int = 0
)

/**
 * Central Gemini AI agent coordinator.
 *
 * Implements the autonomous agent loop:
 *   Understand -> Plan -> Observe -> Act -> Verify -> Continue
 *
 * Features:
 * - Preserves short-term conversation memory and action history across tool calls.
 * - Uses AdaptiveApiScheduler for single-key or multi-key parallel subtask analysis.
 * - Dynamically replans on unexpected UI state or new user steering instructions.
 * - Distinguishes failed actions from unknown outcomes (never blindly retries uncertain edits).
 * - Prevents infinite retry loops with bounded steps and consecutive-error limits.
 */
class GeminiAgentCoordinator(
    private val scheduler: AdaptiveApiScheduler,
    private val tools: ToolRegistry,
    private val agentModelProvider: () -> String,
    private val fastModelProvider: () -> String,
    private val parallelEnabledProvider: () -> Boolean,
    private val maxIterations: Int = 18,
    private val maxConsecutiveErrors: Int = 3
) {
    private val _state = MutableStateFlow(AgentUiState())
    val state: StateFlow<AgentUiState> = _state.asStateFlow()

    private val conversationHistory = mutableListOf<JSONObject>()
    private val actionHistory = mutableListOf<ActionRecord>()
    private val memoryLock = Any()
    private var currentJob: Job? = null
    @Volatile private var pendingSteering: String? = null

    private val systemPrompt = """
        You are Joy, an independent Gemini-powered Android AI agent inside the Joyride app.
        Your goal is to help the user accomplish tasks on their Android phone safely, accurately, and fast.

        Operating loop: Understand -> Plan -> Observe -> Act -> Verify -> Continue.
        Rules:
        1. Always observe the current screen (`observe_screen` or `get_accessibility_tree`) before tapping blindly.
        2. Prefer semantic tools (`tap_element`, `scroll_screen`, `open_app`) over raw coordinates.
        3. Use `analyze_screenshot` when accessibility info is missing, ambiguous, or visually driven.
        4. After state-changing actions, verify the result (`wait_for_ui_change` or `verify_action` or `observe_screen`).
        5. Never retry an action with `unknown_outcome: true` without first observing the current screen.
        6. For sensitive external actions (sending messages, deleting important data, purchases), ask for confirmation or use `prepare_message`.
        7. Keep final spoken/text replies concise, clear, and helpful.
        8. Use `show_annotation` sparingly to tell the user what you are doing on screen.
    """.trimIndent()

    fun cancelActiveTask() {
        currentJob?.cancel()
        currentJob = null
        pendingSteering = null
        _state.value = _state.value.copy(
            phase = AgentPhase.CANCELLED,
            statusMessage = "Task stopped.",
            activeTool = null
        )
    }

    fun clearHistory() {
        synchronized(memoryLock) {
            conversationHistory.clear()
            actionHistory.clear()
        }
        _state.value = AgentUiState()
    }

    /**
     * Deliver a new instruction while a task may already be running.
     * If running, queues steering guidance so the next iteration adapts without losing context.
     */
    fun steerOrRun(
        scope: CoroutineScope,
        instruction: String,
        toolContext: ToolContext,
        onSpokenReply: (String) -> Unit = {},
        onComplete: (AgentUiState) -> Unit = {}
    ) {
        val clean = instruction.trim()
        if (clean.isEmpty()) return
        if (currentJob?.isActive == true) {
            pendingSteering = clean
            _state.value = _state.value.copy(
                statusMessage = "Adapting plan to new instruction…"
            )
            return
        }
        currentJob = scope.launch {
            val finalState = runTask(clean, toolContext, onSpokenReply)
            onComplete(finalState)
        }
    }

    /**
     * Optional multi-key parallel visual + context pre-analysis when >= 2 API keys are active.
     * Runs two genuinely independent analysis subtasks concurrently:
     *   1. Visual layout & element summary (on latest screenshot)
     *   2. Action plan / intent decomposition (on user instruction + history)
     */
    private suspend fun parallelPreAnalyze(
        goal: String,
        frame: CapturedFrame?
    ): String? {
        if (!parallelEnabledProvider() || frame == null) return null
        val snap = scheduler.snapshot()
        if (snap.activeConnections < 2) return null

        val fastModel = fastModelProvider()
        val imgB64 = Base64.encodeToString(frame.jpegBytes, Base64.NO_WRAP)

        val visualTask = ScheduledSubtask(
            id = "pre-visual-${UUID.randomUUID()}",
            model = fastModel,
            priority = TaskPriority.HIGH,
            body = JSONObject().put(
                "contents",
                JSONArray().put(
                    JSONObject().put("role", "user").put(
                        "parts",
                        JSONArray()
                            .put(
                                JSONObject().put(
                                    "text",
                                    "Summarize the current Android screen in 2-3 concise bullet points: active app, dialogs, and primary buttons visible."
                                )
                            )
                            .put(
                                JSONObject().put(
                                    "inlineData",
                                    JSONObject().put("mimeType", "image/jpeg").put("data", imgB64)
                                )
                            )
                    )
                )
            )
        )

        val planTask = ScheduledSubtask(
            id = "pre-plan-${UUID.randomUUID()}",
            model = fastModel,
            priority = TaskPriority.HIGH,
            body = JSONObject().put(
                "contents",
                JSONArray().put(
                    JSONObject().put("role", "user").put(
                        "parts",
                        JSONArray().put(
                            JSONObject().put(
                                "text",
                                "Break this Android task into 2-5 concise ordered steps. No markdown fluff.\nTask: $goal"
                            )
                        )
                    )
                )
            )
        )

        val batch = scheduler.executeParallel(listOf(visualTask, planTask))
        val visualText = batch.results.firstOrNull { it.taskId == visualTask.id }?.response?.let(::extractText).orEmpty()
        val planText = batch.results.firstOrNull { it.taskId == planTask.id }?.response?.let(::extractText).orEmpty()
        if (visualText.isBlank() && planText.isBlank()) return null

        val parsedSteps = planText.lines()
            .map { it.trim().removePrefix("-").removePrefix("*").replace(Regex("^\\d+[.)]\\s*"), "").trim() }
            .filter { it.length > 3 }
            .take(6)
            .mapIndexed { idx, s -> AgentStep(idx, s) }
        if (parsedSteps.isNotEmpty()) {
            _state.value = _state.value.copy(steps = parsedSteps)
        }

        return buildString {
            appendLine("[Parallel pre-analysis completed via ${batch.usedDistinctKeys} key(s), ${batch.wallClockMs}ms wall / ${batch.sequentialEstimateMs}ms seq]")
            if (visualText.isNotBlank()) appendLine("Current screen: $visualText")
            if (planText.isNotBlank()) appendLine("Suggested plan:\n$planText")
        }.trim()
    }

    suspend fun analyzeScreenshot(prompt: String, frame: CapturedFrame): JSONObject {
        val imgB64 = Base64.encodeToString(frame.jpegBytes, Base64.NO_WRAP)
        val body = JSONObject().put(
            "contents",
            JSONArray().put(
                JSONObject().put("role", "user").put(
                    "parts",
                    JSONArray()
                        .put(JSONObject().put("text", prompt))
                        .put(
                            JSONObject().put(
                                "inlineData",
                                JSONObject().put("mimeType", "image/jpeg").put("data", imgB64)
                            )
                        )
                )
            )
        )
        val result = scheduler.executeSingle(
            ScheduledSubtask(
                id = "vision-${UUID.randomUUID()}",
                model = fastModelProvider(),
                body = body,
                priority = TaskPriority.HIGH
            )
        )
        return if (result.succeeded) {
            JSONObject()
                .put("analysis", extractText(result.response!!))
                .put("frame_width", frame.width)
                .put("frame_height", frame.height)
                .put("key_used", result.keyLabel.orEmpty())
                .put("latency_ms", result.latencyMs)
        } else {
            JSONObject()
                .put("error", result.error?.userMessage ?: "Vision analysis failed.")
        }
    }

    suspend fun runTask(
        goal: String,
        toolContext: ToolContext,
        onSpokenReply: (String) -> Unit = {}
    ): AgentUiState {
        _state.value = AgentUiState(
            phase = AgentPhase.PLANNING,
            goal = goal,
            statusMessage = "Understanding request…"
        )

        val currentFrame = toolContext.capturer?.captureFrame(force = true)
        val preAnalysis = runCatching { parallelPreAnalyze(goal, currentFrame) }.getOrNull()

        val initialUserText = buildString {
            append(goal)
            if (!preAnalysis.isNullOrBlank()) {
                append("\n\n")
                append(preAnalysis)
            }
        }
        val initialParts = JSONArray().put(JSONObject().put("text", initialUserText))
        if (currentFrame != null) {
            initialParts.put(
                JSONObject().put(
                    "inlineData",
                    JSONObject()
                        .put("mimeType", "image/jpeg")
                        .put("data", Base64.encodeToString(currentFrame.jpegBytes, Base64.NO_WRAP))
                )
            )
        }

        synchronized(memoryLock) {
            conversationHistory.add(JSONObject().put("role", "user").put("parts", initialParts))
            trimHistoryLocked()
        }

        var consecutiveErrors = 0
        val geminiTools = tools.toGeminiToolsArray()

        for (step in 1..maxIterations) {
            currentCoroutineContext().ensureActive()

            // Inject live user steering instruction if one arrived mid-task.
            val steering = pendingSteering
            if (!steering.isNullOrBlank()) {
                pendingSteering = null
                synchronized(memoryLock) {
                    conversationHistory.add(
                        JSONObject().put("role", "user").put(
                            "parts",
                            JSONArray().put(JSONObject().put("text", "New user instruction while running: $steering"))
                        )
                    )
                    trimHistoryLocked()
                }
            }

            _state.value = _state.value.copy(
                phase = AgentPhase.THINKING,
                statusMessage = "Thinking (step $step)…",
                iteration = step,
                activeTool = null
            )

            val requestBody = JSONObject()
                .put(
                    "systemInstruction",
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
                )
                .put("contents", snapshotHistory())
                .put("tools", geminiTools)
                .put(
                    "generationConfig",
                    JSONObject().put("temperature", 0.2)
                )

            val apiResult = scheduler.executeSingle(
                ScheduledSubtask(
                    id = "agent-step-$step-${UUID.randomUUID()}",
                    model = agentModelProvider(),
                    body = requestBody,
                    priority = TaskPriority.HIGH
                )
            )

            if (!apiResult.succeeded) {
                consecutiveErrors++
                val msg = apiResult.error?.userMessage ?: "Gemini request failed."
                _state.value = _state.value.copy(
                    lastError = msg,
                    statusMessage = "Recovering: $msg"
                )
                if (consecutiveErrors >= maxConsecutiveErrors) {
                    val failState = _state.value.copy(
                        phase = AgentPhase.FAILED,
                        statusMessage = msg,
                        lastError = msg
                    )
                    _state.value = failState
                    return failState
                }
                delay(1_200L * consecutiveErrors)
                continue
            }

            val candidate = apiResult.response!!.optJSONArray("candidates")?.optJSONObject(0)
            val content = candidate?.optJSONObject("content")
            val parts = content?.optJSONArray("parts") ?: JSONArray()

            // Append model turn verbatim to keep functionCall/functionResponse pairing valid.
            if (content != null) {
                synchronized(memoryLock) {
                    conversationHistory.add(content)
                    trimHistoryLocked()
                }
            }

            val functionCalls = mutableListOf<Pair<String, JSONObject>>()
            val textBuilder = StringBuilder()
            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                p.optString("text").takeIf { it.isNotBlank() }?.let { textBuilder.append(it) }
                p.optJSONObject("functionCall")?.let { fc ->
                    val name = fc.optString("name")
                    val args = fc.optJSONObject("args") ?: JSONObject()
                    if (name.isNotBlank()) functionCalls.add(name to args)
                }
            }

            if (functionCalls.isEmpty()) {
                val reply = textBuilder.toString().trim().ifEmpty { "Done." }
                onSpokenReply(reply)
                val done = _state.value.copy(
                    phase = AgentPhase.COMPLETED,
                    statusMessage = "Completed",
                    lastReply = reply,
                    lastError = null,
                    activeTool = null
                )
                _state.value = done
                return done
            }

            // Execute requested tools and return structured functionResponse parts.
            val responseParts = JSONArray()
            var anyToolFailed = false
            for ((toolName, args) in functionCalls) {
                currentCoroutineContext().ensureActive()
                _state.value = _state.value.copy(
                    phase = AgentPhase.ACTING,
                    activeTool = toolName,
                    statusMessage = "Running $toolName…"
                )
                toolContext.overlays?.announce(toolName.replace('_', ' '))

                val outcome = tools.execute(toolName, args, toolContext)
                if (outcome.status != ToolResult.Status.OK) anyToolFailed = true

                synchronized(memoryLock) {
                    actionHistory.add(
                        ActionRecord(
                            timestampMs = System.currentTimeMillis(),
                            toolName = toolName,
                            argsSummary = args.toString().take(120),
                            status = outcome.status.name,
                            summary = outcome.error ?: "ok"
                        )
                    )
                    if (actionHistory.size > 60) actionHistory.removeAt(0)
                }

                responseParts.put(
                    JSONObject().put(
                        "functionResponse",
                        JSONObject()
                            .put("name", toolName)
                            .put("response", outcome.toJson())
                    )
                )
            }

            synchronized(memoryLock) {
                conversationHistory.add(JSONObject().put("role", "user").put("parts", responseParts))
                trimHistoryLocked()
            }

            consecutiveErrors = if (anyToolFailed) consecutiveErrors + 1 else 0
            if (consecutiveErrors >= maxConsecutiveErrors + 2) {
                val failState = _state.value.copy(
                    phase = AgentPhase.FAILED,
                    statusMessage = "Stopped after repeated tool failures.",
                    lastError = "Multiple consecutive actions failed."
                )
                _state.value = failState
                return failState
            }
        }

        val limitState = _state.value.copy(
            phase = AgentPhase.COMPLETED,
            statusMessage = "Reached step limit ($maxIterations). Check progress on screen.",
            lastReply = "I reached the maximum number of steps for this task."
        )
        _state.value = limitState
        return limitState
    }

    fun getActionHistory(): List<ActionRecord> = synchronized(memoryLock) { actionHistory.toList() }

    private fun snapshotHistory(): JSONArray = synchronized(memoryLock) {
        val arr = JSONArray()
        for (item in conversationHistory) arr.put(item)
        arr
    }

    private fun trimHistoryLocked() {
        // Keep last 24 turns so mobile memory & token usage stay bounded.
        while (conversationHistory.size > 24) {
            conversationHistory.removeAt(0)
        }
    }

    private fun extractText(response: JSONObject): String {
        val parts = response.optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts") ?: return ""
        return buildString {
            for (i in 0 until parts.length()) {
                val t = parts.optJSONObject(i)?.optString("text").orEmpty()
                if (t.isNotBlank()) append(t)
            }
        }.trim()
    }
}
