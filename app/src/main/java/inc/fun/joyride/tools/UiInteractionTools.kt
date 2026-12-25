package inc.`fun`.joyride.tools

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import inc.`fun`.joyride.skydive.SkydiveEditor
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import kotlin.coroutines.resume

private suspend fun dispatchGestureSuspend(
    ctx: ToolContext,
    method: String,
    params: JSONObject,
    width: Int = ctx.screenWidth,
    height: Int = ctx.screenHeight
): Boolean {
    val g = ctx.gesture ?: return false
    return suspendCancellableCoroutine { cont ->
        g.apply(method, params, width.coerceAtLeast(1), height.coerceAtLeast(1)) { ok ->
            if (cont.isActive) cont.resume(ok)
        }
    }
}

private fun toPixel(value: Double, total: Int, normalized: Boolean): Int =
    if (normalized) ((value.coerceIn(0.0, 1000.0) / 1000.0) * total).toInt().coerceIn(0, total - 1)
    else value.toInt().coerceIn(0, total - 1)

class TapElementTool : AgentTool {
    override val name = "tap_element"
    override val description = "Taps a UI element semantically by text, description, or view_id (falls back to coordinate gesture if needed)."
    override val category = ToolCategory.UI_INTERACTION
    override val requiresAccessibility = true
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf(
            "query" to ToolRegistry.prop("STRING", "Visible text or content description of element to tap."),
            "view_id" to ToolRegistry.prop("STRING", "Optional Android view resource ID.")
        )
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val ax = ctx.accessibility!!
        val query = args.optString("query")
        val viewId = args.optString("view_id")
        val node = AccessibilitySnapshot.findBestNode(ax.rootInActiveWindow, query, viewId)
            ?: return ToolResult.failed(name, "Element not found: '$query' / '$viewId'. Try analyze_screenshot or tap_coordinates.")
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        ctx.overlays?.point(bounds.centerX().toFloat(), bounds.centerY().toFloat(), true)

        // Prefer semantic ACTION_CLICK walking up to clickable parent.
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 5) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return ToolResult.ok(
                    name,
                    JSONObject()
                        .put("method", "semantic_click")
                        .put("x", bounds.centerX())
                        .put("y", bounds.centerY()),
                    hint = "Call wait_for_ui_change or observe_screen to verify."
                )
            }
            cur = cur.parent
            depth++
        }
        // Fallback to gesture tap at center coordinates.
        val ok = dispatchGestureSuspend(
            ctx, "click",
            JSONObject().put("x", bounds.centerX()).put("y", bounds.centerY())
        )
        return if (ok) ToolResult.ok(
            name,
            JSONObject().put("method", "gesture_fallback").put("x", bounds.centerX()).put("y", bounds.centerY()),
            hint = "Call observe_screen to verify the tap took effect."
        ) else ToolResult.failed(name, "Tap gesture was cancelled or rejected.")
    }
}

class TapCoordinatesTool : AgentTool {
    override val name = "tap_coordinates"
    override val description = "Taps specific screen coordinates (pixel or normalized 0..1000 space)."
    override val category = ToolCategory.UI_INTERACTION
    override val requiresAccessibility = true
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf(
            "x" to ToolRegistry.prop("NUMBER", "X coordinate."),
            "y" to ToolRegistry.prop("NUMBER", "Y coordinate."),
            "normalized" to ToolRegistry.prop("BOOLEAN", "If true, x/y are in 0..1000 normalized range (default false).")
        ),
        required = listOf("x", "y")
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val norm = args.optBoolean("normalized", false)
        val x = toPixel(args.optDouble("x"), ctx.screenWidth, norm)
        val y = toPixel(args.optDouble("y"), ctx.screenHeight, norm)
        val ok = dispatchGestureSuspend(ctx, "click", JSONObject().put("x", x).put("y", y))
        return if (ok) ToolResult.ok(name, JSONObject().put("x", x).put("y", y))
        else ToolResult.failed(name, "Tap at ($x, $y) failed or was cancelled.")
    }
}

class LongPressTool : AgentTool {
    override val name = "long_press"
    override val description = "Long-presses at screen coordinates for context menus or drag initiation."
    override val category = ToolCategory.UI_INTERACTION
    override val requiresAccessibility = true
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf(
            "x" to ToolRegistry.prop("NUMBER", "X coordinate."),
            "y" to ToolRegistry.prop("NUMBER", "Y coordinate."),
            "normalized" to ToolRegistry.prop("BOOLEAN", "If true, x/y are 0..1000.")
        ),
        required = listOf("x", "y")
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val norm = args.optBoolean("normalized", false)
        val x = toPixel(args.optDouble("x"), ctx.screenWidth, norm)
        val y = toPixel(args.optDouble("y"), ctx.screenHeight, norm)
        val ok = dispatchGestureSuspend(
            ctx, "click",
            JSONObject().put("x", x).put("y", y).put("mouse_button", "right")
        )
        return if (ok) ToolResult.ok(name, JSONObject().put("x", x).put("y", y))
        else ToolResult.failed(name, "Long press failed.")
    }
}

class DoubleTapTool : AgentTool {
    override val name = "double_tap"
    override val description = "Double-taps at screen coordinates."
    override val category = ToolCategory.UI_INTERACTION
    override val requiresAccessibility = true
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf(
            "x" to ToolRegistry.prop("NUMBER", "X coordinate."),
            "y" to ToolRegistry.prop("NUMBER", "Y coordinate."),
            "normalized" to ToolRegistry.prop("BOOLEAN", "If true, x/y are 0..1000.")
        ),
        required = listOf("x", "y")
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val norm = args.optBoolean("normalized", false)
        val x = toPixel(args.optDouble("x"), ctx.screenWidth, norm)
        val y = toPixel(args.optDouble("y"), ctx.screenHeight, norm)
        val p = JSONObject().put("x", x).put("y", y)
        val ok1 = dispatchGestureSuspend(ctx, "click", p)
        kotlinx.coroutines.delay(90L)
        val ok2 = dispatchGestureSuspend(ctx, "click", p)
        return if (ok1 && ok2) ToolResult.ok(name, JSONObject().put("x", x).put("y", y))
        else ToolResult.failed(name, "Double tap did not complete cleanly.")
    }
}

class SwipeScreenTool : AgentTool {
    override val name = "swipe_screen"
    override val description = "Swipes in a direction (up, down, left, right) or between explicit coordinates."
    override val category = ToolCategory.UI_INTERACTION
    override val requiresAccessibility = true
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf(
            "direction" to ToolRegistry.prop("STRING", "Optional swipe direction.", listOf("up", "down", "left", "right")),
            "from_x" to ToolRegistry.prop("NUMBER", "Start X pixel."),
            "from_y" to ToolRegistry.prop("NUMBER", "Start Y pixel."),
            "to_x" to ToolRegistry.prop("NUMBER", "End X pixel."),
            "to_y" to ToolRegistry.prop("NUMBER", "End Y pixel.")
        )
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val w = ctx.screenWidth
        val h = ctx.screenHeight
        val (fx, fy, tx, ty) = when (args.optString("direction").lowercase()) {
            "up" -> listOf(w / 2, (h * 0.72).toInt(), w / 2, (h * 0.25).toInt())
            "down" -> listOf(w / 2, (h * 0.28).toInt(), w / 2, (h * 0.75).toInt())
            "left" -> listOf((w * 0.80).toInt(), h / 2, (w * 0.20).toInt(), h / 2)
            "right" -> listOf((w * 0.20).toInt(), h / 2, (w * 0.80).toInt(), h / 2)
            else -> listOf(
                args.optInt("from_x", w / 2), args.optInt("from_y", h / 2),
                args.optInt("to_x", w / 2), args.optInt("to_y", h / 4)
            )
        }
        val ok = dispatchGestureSuspend(
            ctx, "drag",
            JSONObject().put("from_x", fx).put("from_y", fy).put("to_x", tx).put("to_y", ty)
        )
        return if (ok) ToolResult.ok(
            name,
            JSONObject().put("from_x", fx).put("from_y", fy).put("to_x", tx).put("to_y", ty)
        ) else ToolResult.failed(name, "Swipe gesture failed.")
    }
}

class ScrollScreenTool : AgentTool {
    override val name = "scroll_screen"
    override val description = "Scrolls the active scrollable container forward or backward (prefers semantic scroll action)."
    override val category = ToolCategory.UI_INTERACTION
    override val requiresAccessibility = true
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf("direction" to ToolRegistry.prop("STRING", "Scroll direction.", listOf("down", "up", "left", "right"))),
        required = listOf("direction")
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val dir = args.optString("direction").lowercase()
        val ax = ctx.accessibility!!
        val root = ax.rootInActiveWindow
        if (root != null && (dir == "down" || dir == "up")) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty() && visited < 120) {
                visited++
                val n = queue.removeFirst()
                if (n.isScrollable) {
                    val action = if (dir == "down") AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    if (n.performAction(action)) {
                        return ToolResult.ok(name, JSONObject().put("method", "semantic_scroll").put("direction", dir))
                    }
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let(queue::addLast)
            }
        }
        // Gesture fallback.
        val swipeDir = when (dir) {
            "down" -> "up"
            "up" -> "down"
            "left" -> "right"
            else -> "left"
        }
        return SwipeScreenTool().execute(JSONObject().put("direction", swipeDir), ctx)
    }
}

class DragAndDropTool : AgentTool {
    override val name = "drag_and_drop"
    override val description = "Drags from (from_x, from_y) to (to_x, to_y)."
    override val category = ToolCategory.UI_INTERACTION
    override val requiresAccessibility = true
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf(
            "from_x" to ToolRegistry.prop("NUMBER", "Start X pixel."),
            "from_y" to ToolRegistry.prop("NUMBER", "Start Y pixel."),
            "to_x" to ToolRegistry.prop("NUMBER", "End X pixel."),
            "to_y" to ToolRegistry.prop("NUMBER", "End Y pixel.")
        ),
        required = listOf("from_x", "from_y", "to_x", "to_y")
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val ok = dispatchGestureSuspend(
            ctx, "drag",
            JSONObject()
                .put("from_x", args.optInt("from_x"))
                .put("from_y", args.optInt("from_y"))
                .put("to_x", args.optInt("to_x"))
                .put("to_y", args.optInt("to_y"))
        )
        return if (ok) ToolResult.ok(name) else ToolResult.failed(name, "Drag gesture failed.")
    }
}

class TypeTextTool : AgentTool {
    override val name = "type_text"
    override val description = "Types text into the currently focused editable field (respects password field safety)."
    override val category = ToolCategory.UI_INTERACTION
    override val requiresAccessibility = true
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf("text" to ToolRegistry.prop("STRING", "Text to insert into focused editor.")),
        required = listOf("text")
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val text = args.optString("text")
        if (text.isEmpty()) return ToolResult.failed(name, "Text cannot be empty.")
        val ax = ctx.accessibility!!
        val target = runCatching { ax.target() }.getOrNull()
            ?: return ToolResult.failed(name, "No focused non-sensitive text field found.")
        val ok = SkydiveEditor.apply(ax, target, JSONObject(), text)
        return if (ok) ToolResult.ok(name, JSONObject().put("length", text.length))
        else ToolResult.failed(name, "Could not type text. Make sure a text input field is focused and not a password field.")
    }
}

class EditTextActionTool : AgentTool {
    override val name = "edit_text_action"
    override val description = "Performs an edit operation on the focused text field: select_all, backspace, delete, enter, or tab."
    override val category = ToolCategory.UI_INTERACTION
    override val requiresAccessibility = true
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf("action" to ToolRegistry.prop("STRING", "Edit action.", listOf("select_all", "clear", "backspace", "delete", "enter", "tab"))),
        required = listOf("action")
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val ax = ctx.accessibility!!
        val action = args.optString("action").lowercase()
        val target = runCatching { ax.target() }.getOrNull()
            ?: return ToolResult.failed(name, "No editable target focused.")
        if (action == "clear") {
            val node = ax.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return ToolResult.failed(name, "No focused input.")
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
            })
            return if (ok) ToolResult.ok(name, JSONObject().put("action", "clear"))
            else ToolResult.failed(name, "Failed to clear text.")
        }
        val key = if (action == "select_all") "ctrl+a" else action
        val ok = SkydiveEditor.apply(ax, target, JSONObject().put("key", key), null)
        return if (ok) ToolResult.ok(name, JSONObject().put("action", action))
        else ToolResult.failed(name, "Edit action '$action' failed.")
    }
}

class PressBackTool : AgentTool {
    override val name = "press_back"
    override val description = "Presses the Android Back button."
    override val category = ToolCategory.UI_INTERACTION
    override val requiresAccessibility = true
    override val parametersSchema = ToolRegistry.schemaObject()
    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult =
        if (ctx.accessibility!!.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
            ToolResult.ok(name) else ToolResult.failed(name, "Back action failed.")
}

class PressHomeTool : AgentTool {
    override val name = "press_home"
    override val description = "Navigates to the Android Home screen."
    override val category = ToolCategory.UI_INTERACTION
    override val requiresAccessibility = true
    override val parametersSchema = ToolRegistry.schemaObject()
    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult =
        if (ctx.accessibility!!.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
            ToolResult.ok(name) else ToolResult.failed(name, "Home action failed.")
}

class OpenRecentsTool : AgentTool {
    override val name = "open_recents"
    override val description = "Opens the Android Recent Apps overview."
    override val category = ToolCategory.UI_INTERACTION
    override val requiresAccessibility = true
    override val parametersSchema = ToolRegistry.schemaObject()
    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult =
        if (ctx.accessibility!!.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS))
            ToolResult.ok(name) else ToolResult.failed(name, "Recents action failed.")
}

class ShowAnnotationTool : AgentTool {
    override val name = "show_annotation"
    override val description = "Displays a short visual status banner or moves the floating pointer to show the user what Joy is focusing on."
    override val category = ToolCategory.UI_INTERACTION
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf(
            "message" to ToolRegistry.prop("STRING", "Short status message to show on screen."),
            "x" to ToolRegistry.prop("NUMBER", "Optional X coordinate for floating pointer."),
            "y" to ToolRegistry.prop("NUMBER", "Optional Y coordinate for floating pointer.")
        )
    )
    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val ov = ctx.overlays ?: return ToolResult.unavailable(name, "Overlay is not active.")
        val msg = args.optString("message")
        if (msg.isNotBlank()) ov.announce(msg)
        if (args.has("x") && args.has("y")) {
            ov.point(args.optDouble("x").toFloat(), args.optDouble("y").toFloat(), false)
        }
        return ToolResult.ok(name)
    }
}

class ClearAnnotationsTool : AgentTool {
    override val name = "clear_annotations"
    override val description = "Clears any ink drawings and status banner overlays."
    override val category = ToolCategory.UI_INTERACTION
    override val parametersSchema = ToolRegistry.schemaObject()
    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        ctx.overlays?.draw(JSONObject().put("clear", true), ctx.screenWidth, ctx.screenHeight)
        return ToolResult.ok(name)
    }
}
