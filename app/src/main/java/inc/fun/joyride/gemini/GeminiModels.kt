package inc.`fun`.joyride.gemini

/**
 * Modular Gemini model registry and capability metadata.
 * Models are configurable and never hardcoded into business logic.
 * Capabilities can be dynamically merged with live results from GET /v1beta/models.
 */
data class GeminiModelSpec(
    val id: String,
    val displayName: String,
    val role: ModelRole,
    val supportsVision: Boolean = true,
    val supportsAudioInput: Boolean = true,
    val supportsFunctionCalling: Boolean = true,
    val supportsLiveApi: Boolean = false,
    val supportsThinking: Boolean = false,
    val maxInputTokens: Int = 1_048_576,
    val description: String = ""
)

enum class ModelRole {
    AGENT_REASONING,
    FAST_SUBTASK,
    LIVE_VOICE
}

object GeminiModels {
    const val DEFAULT_AGENT_MODEL = "gemini-helium"
    const val DEFAULT_FAST_MODEL = "gemini-3.5-flash-lite"
    const val DEFAULT_LIVE_MODEL = "gemini-live-1"
    const val API_KEY_PORTAL_URL = "https://aistudio.google.com/apikey"

    val builtIn: List<GeminiModelSpec> = listOf(
        GeminiModelSpec(
            id = "gemini-helium",
            displayName = "Gemini Helium (Recommended)",
            role = ModelRole.AGENT_REASONING,
            supportsVision = true,
            supportsAudioInput = true,
            supportsFunctionCalling = true,
            supportsLiveApi = false,
            supportsThinking = true,
            maxInputTokens = 1_048_576,
            description = "Balanced intelligence and speed for parallel agents, computer use, and multimodal reasoning."
        ),
        GeminiModelSpec(
            id = "gemini-4-neon",
            displayName = "Gemini 4 Neon (Fast)",
            role = ModelRole.AGENT_REASONING,
            supportsVision = true,
            supportsAudioInput = true,
            supportsFunctionCalling = true,
            supportsLiveApi = false,
            supportsThinking = true,
            maxInputTokens = 1_048_576,
            description = "Faster Gemini 4 responses for interactive device control."
        ),
        GeminiModelSpec(
            id = "gemini-4-carbon",
            displayName = "Gemini 4 Carbon (Deep Reasoning)",
            role = ModelRole.AGENT_REASONING,
            supportsVision = true,
            supportsAudioInput = true,
            supportsFunctionCalling = true,
            supportsLiveApi = false,
            supportsThinking = true,
            maxInputTokens = 1_048_576,
            description = "Frontier reasoning model for complex multi-step planning."
        ),
        GeminiModelSpec(
            id = "gemini-3.8-flash",
            displayName = "Gemini 3.8 Flash",
            role = ModelRole.AGENT_REASONING,
            supportsVision = true,
            supportsAudioInput = true,
            supportsFunctionCalling = true,
            supportsLiveApi = false,
            supportsThinking = true,
            maxInputTokens = 1_048_576,
            description = "Fast, capable everyday multimodal model."
        ),
        GeminiModelSpec(
            id = "gemini-3.5-flash-lite",
            displayName = "Gemini 3.5 Flash-Lite",
            role = ModelRole.FAST_SUBTASK,
            supportsVision = true,
            supportsAudioInput = true,
            supportsFunctionCalling = true,
            supportsLiveApi = false,
            supportsThinking = false,
            maxInputTokens = 1_048_576,
            description = "Ultra-low latency model for parallel analysis and UI classification subtasks."
        ),
        GeminiModelSpec(
            id = "gemini-live-1",
            displayName = "Gemini Live 1 (Real-Time Voice)",
            role = ModelRole.LIVE_VOICE,
            supportsVision = true,
            supportsAudioInput = true,
            supportsFunctionCalling = true,
            supportsLiveApi = true,
            supportsThinking = false,
            maxInputTokens = 128_000,
            description = "Production real-time bidirectional voice & screen model on BidiGenerateContent."
        ),
        GeminiModelSpec(
            id = "gemini-4-live",
            displayName = "Gemini 4 Live (WebSocket)",
            role = ModelRole.LIVE_VOICE,
            supportsVision = true,
            supportsAudioInput = true,
            supportsFunctionCalling = true,
            supportsLiveApi = true,
            supportsThinking = false,
            maxInputTokens = 128_000,
            description = "Legacy real-time WebSocket model compatible with BidiGenerateContent."
        )
    )

    private val byId = builtIn.associateBy { it.id }

    fun find(modelId: String): GeminiModelSpec? = byId[modelId.removePrefix("models/")]

    fun reasoningModels(): List<GeminiModelSpec> =
        builtIn.filter { !it.supportsLiveApi }

    fun liveModels(): List<GeminiModelSpec> =
        builtIn.filter { it.supportsLiveApi }

    /**
     * Merge dynamic model IDs returned by GET /v1beta/models with known metadata.
     */
    fun mergeDiscovered(discoveredIds: Collection<String>): List<GeminiModelSpec> {
        val merged = linkedMapOf<String, GeminiModelSpec>()
        for (spec in builtIn) merged[spec.id] = spec
        for (raw in discoveredIds) {
            val clean = raw.removePrefix("models/").trim()
            if (clean.isEmpty() || !clean.startsWith("gemini")) continue
            if (clean !in merged) {
                val isLive = clean.contains("live", ignoreCase = true)
                merged[clean] = GeminiModelSpec(
                    id = clean,
                    displayName = clean,
                    role = if (isLive) ModelRole.LIVE_VOICE else ModelRole.AGENT_REASONING,
                    supportsLiveApi = isLive,
                    description = "Discovered from your Gemini API key."
                )
            }
        }
        return merged.values.toList()
    }
}
