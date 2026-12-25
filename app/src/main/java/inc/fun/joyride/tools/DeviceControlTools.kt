package inc.`fun`.joyride.tools

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.view.KeyEvent
import org.json.JSONObject

class AdjustVolumeTool : AgentTool {
    override val name = "adjust_volume"
    override val description = "Gets, sets (0-100%), or steps device volume for media, ring, alarm, or notification streams."
    override val category = ToolCategory.DEVICE_CONTROL
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf(
            "stream" to ToolRegistry.prop("STRING", "Audio stream.", listOf("media", "ring", "alarm", "notification")),
            "action" to ToolRegistry.prop("STRING", "Volume action.", listOf("get", "up", "down", "set", "mute", "unmute")),
            "percent" to ToolRegistry.prop("INTEGER", "Target percentage 0..100 when action is 'set'.")
        ),
        required = listOf("action")
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val am = ctx.appContext.getSystemService(AudioManager::class.java)
            ?: return ToolResult.unavailable(name, "AudioManager unavailable.")
        val stream = when (args.optString("stream").lowercase()) {
            "ring" -> AudioManager.STREAM_RING
            "alarm" -> AudioManager.STREAM_ALARM
            "notification" -> AudioManager.STREAM_NOTIFICATION
            else -> AudioManager.STREAM_MUSIC
        }
        val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
        when (args.optString("action").lowercase()) {
            "up" -> am.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            "down" -> am.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            "mute" -> am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
            "unmute" -> am.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
            "set" -> {
                val pct = args.optInt("percent", 50).coerceIn(0, 100)
                val target = (max * pct / 100f).toInt().coerceIn(0, max)
                am.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI)
            }
            "get" -> Unit
            else -> return ToolResult.failed(name, "Unsupported volume action.")
        }
        val cur = am.getStreamVolume(stream)
        return ToolResult.ok(
            name,
            JSONObject()
                .put("stream", args.optString("stream").ifBlank { "media" })
                .put("level", cur)
                .put("max", max)
                .put("percent", (cur * 100f / max).toInt())
        )
    }
}

class MediaControlTool : AgentTool {
    override val name = "media_control"
    override val description = "Sends media playback commands: play, pause, toggle, next, or previous."
    override val category = ToolCategory.DEVICE_CONTROL
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf("command" to ToolRegistry.prop("STRING", "Media command.", listOf("play", "pause", "toggle", "next", "previous"))),
        required = listOf("command")
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val am = ctx.appContext.getSystemService(AudioManager::class.java)
            ?: return ToolResult.unavailable(name, "AudioManager unavailable.")
        val keyCode = when (args.optString("command").lowercase()) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> return ToolResult.failed(name, "Unknown media command.")
        }
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        return ToolResult.ok(name, JSONObject().put("command", args.optString("command")))
    }
}

class SetBrightnessTool : AgentTool {
    override val name = "set_brightness"
    override val description = "Gets or sets screen brightness (0-100%). If WRITE_SETTINGS is not granted, opens the Android permission screen."
    override val category = ToolCategory.DEVICE_CONTROL
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf("percent" to ToolRegistry.prop("INTEGER", "Desired brightness 0..100 (omit to only read current value)."))
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val cr = ctx.appContext.contentResolver
        val current = runCatching { Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS) }.getOrDefault(-1)
        if (!args.has("percent")) {
            return ToolResult.ok(
                name,
                JSONObject()
                    .put("raw", current)
                    .put("percent", if (current >= 0) (current * 100f / 255f).toInt() else -1)
                    .put("can_write", Settings.System.canWrite(ctx.appContext))
            )
        }
        if (!Settings.System.canWrite(ctx.appContext)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_WRITE_SETTINGS,
                Uri.parse("package:${ctx.appContext.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { ctx.appContext.startActivity(intent) }
            return ToolResult.permissionRequired(
                name,
                "Modify System Settings permission is required to change brightness. Permission screen opened."
            )
        }
        val pct = args.optInt("percent", 50).coerceIn(0, 100)
        val raw = (pct * 255f / 100f).toInt().coerceIn(1, 255)
        Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, raw)
        return ToolResult.ok(name, JSONObject().put("percent", pct).put("raw", raw))
    }
}

class ToggleFlashlightTool : AgentTool {
    override val name = "toggle_flashlight"
    override val description = "Turns the rear camera flashlight (torch) on or off."
    override val category = ToolCategory.DEVICE_CONTROL
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf("enabled" to ToolRegistry.prop("BOOLEAN", "True to turn flashlight on, false to turn off.")),
        required = listOf("enabled")
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val cm = ctx.appContext.getSystemService(CameraManager::class.java)
            ?: return ToolResult.unavailable(name, "CameraManager unavailable.")
        val enabled = args.optBoolean("enabled", false)
        val torchId = cm.cameraIdList.firstOrNull { id ->
            val chars = cm.getCameraCharacteristics(id)
            chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: return ToolResult.unavailable(name, "No rear flashlight found on this device.")
        return try {
            cm.setTorchMode(torchId, enabled)
            ToolResult.ok(name, JSONObject().put("enabled", enabled))
        } catch (e: Exception) {
            ToolResult.failed(name, "Could not toggle flashlight: ${e.message}")
        }
    }
}

class OpenSystemSettingsTool : AgentTool {
    override val name = "open_system_settings"
    override val description = "Opens an Android Settings panel (wifi, bluetooth, display, sound, battery, accessibility, app_info, or general)."
    override val category = ToolCategory.DEVICE_CONTROL
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf(
            "panel" to ToolRegistry.prop(
                "STRING", "Settings panel to open.",
                listOf("wifi", "bluetooth", "display", "sound", "battery", "accessibility", "app_info", "general")
            )
        ),
        required = listOf("panel")
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val action = when (args.optString("panel").lowercase()) {
            "wifi" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound" -> Settings.ACTION_SOUND_SETTINGS
            "battery" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            "app_info" -> Settings.ACTION_APPLICATION_DETAILS_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        val intent = if (action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS) {
            Intent(action, Uri.fromParts("package", ctx.appContext.packageName, null))
        } else Intent(action)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.appContext.startActivity(intent)
        return ToolResult.ok(name, JSONObject().put("panel", args.optString("panel")))
    }
}

class OpenNotificationsTool : AgentTool {
    override val name = "open_notifications"
    override val description = "Pulls down the Android notification shade."
    override val category = ToolCategory.DEVICE_CONTROL
    override val requiresAccessibility = true
    override val parametersSchema = ToolRegistry.schemaObject()
    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult =
        if (ctx.accessibility!!.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS))
            ToolResult.ok(name) else ToolResult.failed(name, "Could not open notifications.")
}

class OpenQuickSettingsTool : AgentTool {
    override val name = "open_quick_settings"
    override val description = "Opens the Android Quick Settings panel."
    override val category = ToolCategory.DEVICE_CONTROL
    override val requiresAccessibility = true
    override val parametersSchema = ToolRegistry.schemaObject()
    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult =
        if (ctx.accessibility!!.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS))
            ToolResult.ok(name) else ToolResult.failed(name, "Could not open Quick Settings.")
}

class GetDeviceStatusTool : AgentTool {
    override val name = "get_device_status"
    override val description = "Returns battery percentage, charging status, network type, storage free space, orientation, and Android version."
    override val category = ToolCategory.DEVICE_CONTROL
    override val parametersSchema = ToolRegistry.schemaObject()

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val context = ctx.appContext
        val batIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = batIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL

        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val network = when {
            caps == null -> "offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }

        val stat = StatFs(Environment.getDataDirectory().path)
        val freeMb = stat.availableBytes / (1024 * 1024)
        val totalMb = stat.totalBytes / (1024 * 1024)

        return ToolResult.ok(
            name,
            JSONObject()
                .put("battery_percent", if (level >= 0 && scale > 0) level * 100 / scale else -1)
                .put("charging", charging)
                .put("network", network)
                .put("storage_free_mb", freeMb)
                .put("storage_total_mb", totalMb)
                .put("android_sdk", Build.VERSION.SDK_INT)
                .put("orientation", if (ctx.screenWidth > ctx.screenHeight) "landscape" else "portrait")
                .put("screen_width", ctx.screenWidth)
                .put("screen_height", ctx.screenHeight)
        )
    }
}
