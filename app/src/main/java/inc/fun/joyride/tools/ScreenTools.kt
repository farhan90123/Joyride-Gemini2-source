package inc.`fun`.joyride.tools

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import inc.`fun`.joyride.skydive.SkydiveWindows
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/** Helper to serialize Android AccessibilityNodeInfo trees cleanly and compactly for Gemini. */
object AccessibilitySnapshot {

    data class NodeSummary(
        val index: Int,
        val text: String,
        val contentDesc: String,
        val viewId: String,
        val className: String,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val checked: Boolean?,
        val focused: Boolean,
        val bounds: Rect
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", index)
            .apply {
                if (text.isNotBlank()) put("text", text.take(120))
                if (contentDesc.isNotBlank()) put("desc", contentDesc.take(120))
                if (viewId.isNotBlank()) put("view_id", viewId.substringAfterLast('/'))
                put("class", className.substringAfterLast('.'))
                if (clickable) put("clickable", true)
                if (editable) put("editable", true)
                if (scrollable) put("scrollable", true)
                if (checked != null) put("checked", checked)
                if (focused) put("focused", true)
                put("bounds", JSONArray().put(bounds.left).put(bounds.top).put(bounds.right).put(bounds.bottom))
                put("center", JSONArray().put(bounds.centerX()).put(bounds.centerY()))
            }
    }

    fun collectNodes(ax: SkydiveWindows, maxNodes: Int = 80): List<NodeSummary> {
        val root = ax.rootInActiveWindow ?: return emptyList()
        val out = mutableListOf<NodeSummary>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var index = 0
        while (queue.isNotEmpty() && out.size < maxNodes) {
            val node = queue.removeFirst()
            val text = if (node.isPassword) "[PASSWORD]" else node.text?.toString().orEmpty().trim()
            val desc = node.contentDescription?.toString().orEmpty().trim()
            val viewId = node.viewIdResourceName.orEmpty()
            val interesting = text.isNotEmpty() || desc.isNotEmpty() ||
                node.isClickable || node.isEditable || node.isScrollable || node.isFocused
            if (interesting && node.isVisibleToUser) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (!rect.isEmpty) {
                    out.add(
                        NodeSummary(
                            index = index++,
                            text = text,
                            contentDesc = desc,
                            viewId = viewId,
                            className = node.className?.toString().orEmpty(),
                            clickable = node.isClickable,
                            editable = node.isEditable,
                            scrollable = node.isScrollable,
                            checked = if (node.isCheckable) node.isChecked else null,
                            focused = node.isFocused,
                            bounds = rect
                        )
                    )
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::addLast)
            }
        }
        return out
    }

    fun findBestNode(
        root: AccessibilityNodeInfo?,
        query: String,
        byViewId: String? = null
    ): AccessibilityNodeInfo? {
        if (root == null) return null
        val q = query.trim().lowercase()
        val idQuery = byViewId?.trim()?.lowercase().orEmpty()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var best: AccessibilityNodeInfo? = null
        var bestScore = 0
        var visited = 0
        while (queue.isNotEmpty() && visited < 250) {
            visited++
            val node = queue.removeFirst()
            val text = node.text?.toString().orEmpty().trim().lowercase()
            val desc = node.contentDescription?.toString().orEmpty().trim().lowercase()
            val vid = node.viewIdResourceName.orEmpty().lowercase()
            var score = 0
            if (idQuery.isNotEmpty() && (vid == idQuery || vid.endsWith("/$idQuery"))) score += 100
            if (q.isNotEmpty()) {
                when {
                    text == q || desc == q -> score += 80
                    text.startsWith(q) || desc.startsWith(q) -> score += 50
                    text.contains(q) || desc.contains(q) -> score += 30
                }
            }
            if (score > 0 && node.isVisibleToUser) {
                if (node.isClickable || node.isEditable) score += 10
                if (score > bestScore) {
                    bestScore = score
                    best = node
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let(queue::addLast)
        }
        return best
    }

    fun signature(ax: SkydiveWindows): String {
        val pkg = ax.rootInActiveWindow?.packageName?.toString().orEmpty()
        val nodes = collectNodes(ax, 30)
        return "$pkg|${nodes.joinToString(";") { "${it.text}:${it.contentDesc}:${it.bounds.left},${it.bounds.top}" }}"
    }
}

class GetCurrentAppTool : AgentTool {
    override val name = "get_current_app"
    override val description = "Returns the foreground app package name, screen size, orientation, and keyboard visibility."
    override val category = ToolCategory.SCREEN_OBSERVATION
    override val requiresAccessibility = true
    override val parametersSchema = ToolRegistry.schemaObject()

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val ax = ctx.accessibility!!
        val target = runCatching { ax.target() }.getOrNull()
        val pkg = target?.app ?: ax.rootInActiveWindow?.packageName?.toString().orEmpty()
        val orientation = if (ctx.screenWidth > ctx.screenHeight) "landscape" else "portrait"
        return ToolResult.ok(
            name,
            JSONObject()
                .put("package", pkg)
                .put("window_id", target?.id ?: -1)
                .put("keyboard_visible", target?.keyboard != null)
                .put("editable_focused", target?.editor != null || target?.input != null)
                .put("screen_width", ctx.screenWidth)
                .put("screen_height", ctx.screenHeight)
                .put("orientation", orientation)
        )
    }
}

class GetAccessibilityTreeTool : AgentTool {
    override val name = "get_accessibility_tree"
    override val description = "Reads visible interactive UI elements, labels, view IDs, and screen bounds from the active window."
    override val category = ToolCategory.SCREEN_OBSERVATION
    override val requiresAccessibility = true
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf("max_nodes" to ToolRegistry.prop("INTEGER", "Maximum number of elements to return (default 60)."))
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val ax = ctx.accessibility!!
        val max = args.optInt("max_nodes", 60).coerceIn(10, 150)
        val pkg = ax.rootInActiveWindow?.packageName?.toString().orEmpty()
        val nodes = AccessibilitySnapshot.collectNodes(ax, max)
        val arr = JSONArray()
        nodes.forEach { arr.put(it.toJson()) }
        return ToolResult.ok(
            name,
            JSONObject()
                .put("package", pkg)
                .put("element_count", nodes.size)
                .put("elements", arr)
        )
    }
}

class FindUiElementTool : AgentTool {
    override val name = "find_ui_element"
    override val description = "Finds a visible UI element semantically by text, content description, or view ID."
    override val category = ToolCategory.SCREEN_OBSERVATION
    override val requiresAccessibility = true
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf(
            "query" to ToolRegistry.prop("STRING", "Visible text or content description to match."),
            "view_id" to ToolRegistry.prop("STRING", "Optional Android view resource ID suffix.")
        )
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val ax = ctx.accessibility!!
        val query = args.optString("query")
        val viewId = args.optString("view_id")
        if (query.isBlank() && viewId.isBlank()) {
            return ToolResult.failed(name, "Provide either query or view_id.")
        }
        val node = AccessibilitySnapshot.findBestNode(ax.rootInActiveWindow, query, viewId)
            ?: return ToolResult.failed(name, "No visible element matched '$query' / '$viewId'.")
        val r = Rect()
        node.getBoundsInScreen(r)
        return ToolResult.ok(
            name,
            JSONObject()
                .put("found", true)
                .put("text", node.text?.toString().orEmpty())
                .put("desc", node.contentDescription?.toString().orEmpty())
                .put("view_id", node.viewIdResourceName.orEmpty())
                .put("clickable", node.isClickable)
                .put("editable", node.isEditable)
                .put("scrollable", node.isScrollable)
                .put("bounds", JSONArray().put(r.left).put(r.top).put(r.right).put(r.bottom))
                .put("center_x", r.centerX())
                .put("center_y", r.centerY())
        )
    }
}

class CaptureScreenTool : AgentTool {
    override val name = "capture_screen"
    override val description = "Captures the current screen frame and returns its dimensions, timestamp, and perceptual change hash."
    override val category = ToolCategory.SCREEN_OBSERVATION
    override val requiresScreenCapture = true
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf("force" to ToolRegistry.prop("BOOLEAN", "Bypass adaptive throttling to capture immediately."))
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val pkg = ctx.accessibility?.rootInActiveWindow?.packageName?.toString().orEmpty()
        val prevHash = ctx.capturer!!.latestFrame()?.dHash
        val frame = ctx.capturer!!.captureFrame(force = args.optBoolean("force", true), packageName = pkg)
            ?: return ToolResult.unavailable(name, "No screen frame available yet.")
        return ToolResult.ok(
            name,
            JSONObject()
                .put("timestamp_ms", frame.timestampMs)
                .put("width", frame.width)
                .put("height", frame.height)
                .put("bytes", frame.jpegBytes.size)
                .put("dhash", frame.dHash.toULong().toString(16))
                .put("changed_from_previous", FrameHasher.hasMeaningfulChange(prevHash, frame.dHash))
                .put("package", frame.packageName)
        )
    }
}

class ObserveScreenTool : AgentTool {
    override val name = "observe_screen"
    override val description = "Combines foreground app info, visible UI accessibility elements, and adaptive screen capture state."
    override val category = ToolCategory.SCREEN_OBSERVATION
    override val requiresAccessibility = true
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf("include_visual_analysis" to ToolRegistry.prop("BOOLEAN", "Also run Gemini vision analysis on the screenshot."))
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val ax = ctx.accessibility!!
        val pkg = ax.rootInActiveWindow?.packageName?.toString().orEmpty()
        val nodes = AccessibilitySnapshot.collectNodes(ax, 50)
        val arr = JSONArray()
        nodes.forEach { arr.put(it.toJson()) }
        val data = JSONObject()
            .put("package", pkg)
            .put("element_count", nodes.size)
            .put("elements", arr)

        val frame = ctx.capturer?.captureFrame(force = false, packageName = pkg)
        if (frame != null) {
            data.put("frame_timestamp_ms", frame.timestampMs)
                .put("frame_width", frame.width)
                .put("frame_height", frame.height)
            if (args.optBoolean("include_visual_analysis", false)) {
                val vision = ctx.analyzeScreenshotWithGemini(
                    "Briefly describe the visible app, screen state, dialogs, and key actionable UI elements with approximate positions.",
                    frame
                )
                data.put("visual_analysis", vision)
            }
        }
        return ToolResult.ok(name, data)
    }
}

class AnalyzeScreenshotTool : AgentTool {
    override val name = "analyze_screenshot"
    override val description = "Sends the current screenshot to Gemini vision to understand visual elements, icons, layout, or text missing from accessibility."
    override val category = ToolCategory.SCREEN_OBSERVATION
    override val requiresScreenCapture = true
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf("question" to ToolRegistry.prop("STRING", "What to analyze or locate on the screen.")),
        required = listOf("question")
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val question = args.optString("question").ifBlank { "Describe what is currently on the screen." }
        val pkg = ctx.accessibility?.rootInActiveWindow?.packageName?.toString().orEmpty()
        val frame = ctx.capturer!!.captureFrame(force = true, packageName = pkg)
            ?: return ToolResult.unavailable(name, "No screenshot available.")
        val analysis = ctx.analyzeScreenshotWithGemini(question, frame)
        return ToolResult.ok(name, analysis)
    }
}

class WaitForUiChangeTool : AgentTool {
    override val name = "wait_for_ui_change"
    override val description = "Waits up to timeout_ms for the active screen or UI hierarchy to change after an action."
    override val category = ToolCategory.SCREEN_OBSERVATION
    override val requiresAccessibility = true
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf("timeout_ms" to ToolRegistry.prop("INTEGER", "Max milliseconds to wait (500–10000, default 3000)."))
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val ax = ctx.accessibility!!
        val timeout = args.optLong("timeout_ms", 3_000L).coerceIn(500L, 10_000L)
        val startSig = AccessibilitySnapshot.signature(ax)
        val startHash = ctx.capturer?.latestFrame()?.dHash
        val started = System.currentTimeMillis()
        while (System.currentTimeMillis() - started < timeout) {
            delay(250L)
            val nowSig = AccessibilitySnapshot.signature(ax)
            val frame = ctx.capturer?.captureFrame(force = true)
            val visualChanged = frame != null && FrameHasher.hasMeaningfulChange(startHash, frame.dHash)
            if (nowSig != startSig || visualChanged) {
                return ToolResult.ok(
                    name,
                    JSONObject()
                        .put("changed", true)
                        .put("elapsed_ms", System.currentTimeMillis() - started)
                        .put("package", ax.rootInActiveWindow?.packageName?.toString().orEmpty())
                        .put("visual_changed", visualChanged)
                        .put("accessibility_changed", nowSig != startSig)
                )
            }
        }
        return ToolResult.ok(
            name,
            JSONObject()
                .put("changed", false)
                .put("elapsed_ms", timeout)
                .put("package", ax.rootInActiveWindow?.packageName?.toString().orEmpty())
        )
    }
}

class VerifyActionTool : AgentTool {
    override val name = "verify_action"
    override val description = "Verifies whether an expected UI state or text is now visible on screen."
    override val category = ToolCategory.SCREEN_OBSERVATION
    override val requiresAccessibility = true
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf(
            "expected_text" to ToolRegistry.prop("STRING", "Optional text expected to appear on screen."),
            "expected_package" to ToolRegistry.prop("STRING", "Optional app package expected in foreground.")
        )
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val ax = ctx.accessibility!!
        val pkg = ax.rootInActiveWindow?.packageName?.toString().orEmpty()
        val expectedPkg = args.optString("expected_package")
        val expectedText = args.optString("expected_text")
        val pkgMatches = expectedPkg.isBlank() || pkg.contains(expectedPkg, ignoreCase = true)
        val textMatches = expectedText.isBlank() ||
            AccessibilitySnapshot.findBestNode(ax.rootInActiveWindow, expectedText) != null
        val history = ctx.capturer?.recentHistory().orEmpty()
        val visualDelta = if (history.size >= 2) {
            FrameHasher.hammingDistance(history[history.size - 2].dHash, history.last().dHash)
        } else -1
        return ToolResult.ok(
            name,
            JSONObject()
                .put("verified", pkgMatches && textMatches)
                .put("current_package", pkg)
                .put("package_matched", pkgMatches)
                .put("text_matched", textMatches)
                .put("recent_visual_delta", visualDelta)
        )
    }
}
