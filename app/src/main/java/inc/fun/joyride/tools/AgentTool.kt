package inc.`fun`.joyride.tools

import android.content.Context
import inc.`fun`.joyride.skydive.SkydiveGesture
import inc.`fun`.joyride.skydive.SkydiveOverlays
import inc.`fun`.joyride.skydive.SkydiveWindows
import org.json.JSONArray
import org.json.JSONObject

enum class ToolCategory {
    SCREEN_OBSERVATION,
    UI_INTERACTION,
    APP_MANAGEMENT,
    DEVICE_CONTROL,
    CONTENT_COMMUNICATION,
    FILES_MEDIA
}

enum class ToolRiskLevel {
    SAFE,
    CONFIRM_REQUIRED
}

/**
 * Structured outcome returned by every Android tool back to Gemini.
 * Distinguishes definite failures from unknown outcomes (e.g. timed-out actions).
 */
data class ToolResult(
    val toolName: String,
    val status: Status,
    val data: JSONObject = JSONObject(),
    val error: String? = null,
    val unknownOutcome: Boolean = false,
    val verificationHint: String? = null
) {
    enum class Status {
        OK,
        FAILED,
        PERMISSION_REQUIRED,
        UNAVAILABLE,
        CONFIRMATION_REQUIRED,
        UNKNOWN_OUTCOME
    }

    fun toJson(): JSONObject = JSONObject()
        .put("tool", toolName)
        .put("status", status.name.lowercase())
        .put("data", data)
        .apply {
            if (!error.isNullOrBlank()) put("error", error)
            if (unknownOutcome) put("unknown_outcome", true)
            if (!verificationHint.isNullOrBlank()) put("verification_hint", verificationHint)
        }

    companion object {
        fun ok(tool: String, data: JSONObject = JSONObject(), hint: String? = null) =
            ToolResult(tool, Status.OK, data, verificationHint = hint)

        fun failed(tool: String, message: String, data: JSONObject = JSONObject()) =
            ToolResult(tool, Status.FAILED, data, error = message)

        fun permissionRequired(tool: String, message: String, data: JSONObject = JSONObject()) =
            ToolResult(tool, Status.PERMISSION_REQUIRED, data, error = message)

        fun unavailable(tool: String, message: String) =
            ToolResult(tool, Status.UNAVAILABLE, error = message)

        fun unknown(tool: String, message: String, hint: String = "Observe the screen before retrying.") =
            ToolResult(tool, Status.UNKNOWN_OUTCOME, error = message, unknownOutcome = true, verificationHint = hint)
    }
}

/**
 * Runtime context passed to every tool invocation.
 */
interface ToolContext {
    val appContext: Context
    val accessibility: SkydiveWindows?
    val gesture: SkydiveGesture?
    val overlays: SkydiveOverlays?
    val capturer: AdaptiveScreenCapturer?
    val screenWidth: Int
    val screenHeight: Int
    suspend fun requestConfirmation(summary: String): Boolean
    suspend fun analyzeScreenshotWithGemini(prompt: String, frame: CapturedFrame): JSONObject
}

interface AgentTool {
    val name: String
    val description: String
    val category: ToolCategory
    val riskLevel: ToolRiskLevel get() = ToolRiskLevel.SAFE
    val parametersSchema: JSONObject
    val requiresAccessibility: Boolean get() = false
    val requiresScreenCapture: Boolean get() = false

    suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult

    /** Convert this tool into a Gemini-compatible FunctionDeclaration JSON object. */
    fun toFunctionDeclaration(): JSONObject = JSONObject()
        .put("name", name)
        .put("description", description)
        .put("parameters", parametersSchema)
}

/**
 * Modular registry allowing new Android tools to be added without changing
 * the Gemini API client or agent loop.
 */
class ToolRegistry(tools: List<AgentTool> = emptyList()) {
    private val map = linkedMapOf<String, AgentTool>()

    init {
        tools.forEach(::register)
    }

    fun register(tool: AgentTool) {
        map[tool.name] = tool
    }

    fun get(name: String): AgentTool? = map[name]

    fun listAll(): List<AgentTool> = map.values.toList()

    fun listByCategory(category: ToolCategory): List<AgentTool> =
        map.values.filter { it.category == category }

    /**
     * Build the `tools` array expected by Gemini generateContent and Live API setup.
     */
    fun toGeminiToolsArray(): JSONArray {
        val declarations = JSONArray()
        for (tool in map.values) {
            declarations.put(tool.toFunctionDeclaration())
        }
        return JSONArray().put(JSONObject().put("functionDeclarations", declarations))
    }

    suspend fun execute(name: String, args: JSONObject, ctx: ToolContext): ToolResult {
        val tool = map[name] ?: return ToolResult.failed(name, "Unknown tool: $name")
        if (tool.requiresAccessibility && ctx.accessibility == null) {
            return ToolResult.permissionRequired(
                name,
                "Joyride Controls (Accessibility Service) is not connected. Enable it in Android Accessibility settings."
            )
        }
        if (tool.requiresScreenCapture && ctx.capturer == null) {
            return ToolResult.permissionRequired(
                name,
                "Screen observation is not active. Start a session to grant screen capture access."
            )
        }
        if (tool.riskLevel == ToolRiskLevel.CONFIRM_REQUIRED) {
            val summary = args.optString("confirmation_summary")
                .ifBlank { "Allow Joy to execute '$name'?" }
            if (!ctx.requestConfirmation(summary)) {
                return ToolResult(
                    toolName = name,
                    status = ToolResult.Status.CONFIRMATION_REQUIRED,
                    error = "User declined confirmation for $name."
                )
            }
        }
        return try {
            tool.execute(args, ctx)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: SecurityException) {
            ToolResult.permissionRequired(name, "Permission denied by Android: ${e.message ?: "security restriction"}")
        } catch (e: Exception) {
            ToolResult.failed(name, "Tool execution error: ${e.javaClass.simpleName}: ${e.message.orEmpty()}")
        }
    }

    companion object {
        fun schemaObject(
            properties: Map<String, JSONObject> = emptyMap(),
            required: List<String> = emptyList()
        ): JSONObject {
            val propsObj = JSONObject()
            for ((k, v) in properties) propsObj.put(k, v)
            return JSONObject()
                .put("type", "OBJECT")
                .put("properties", propsObj)
                .apply {
                    if (required.isNotEmpty()) put("required", JSONArray(required))
                }
        }

        fun prop(type: String, description: String, enumValues: List<String>? = null): JSONObject =
            JSONObject()
                .put("type", type)
                .put("description", description)
                .apply {
                    if (!enumValues.isNullOrEmpty()) put("enum", JSONArray(enumValues))
                }
    }
}
