package inc.`fun`.joyride.tools

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

class ListInstalledAppsTool : AgentTool {
    override val name = "list_installed_apps"
    override val description = "Lists launchable installed apps (subject to Android package visibility)."
    override val category = ToolCategory.APP_MANAGEMENT
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf("filter" to ToolRegistry.prop("STRING", "Optional case-insensitive label or package filter."))
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val pm = ctx.appContext.packageManager
        val filter = args.optString("filter").trim().lowercase()
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        val arr = JSONArray()
        for (ri in activities.sortedBy { it.loadLabel(pm).toString().lowercase() }) {
            val label = ri.loadLabel(pm).toString()
            val pkg = ri.activityInfo.packageName
            if (filter.isNotEmpty() && !label.lowercase().contains(filter) && !pkg.lowercase().contains(filter)) {
                continue
            }
            arr.put(JSONObject().put("label", label).put("package", pkg))
            if (arr.length() >= 80) break
        }
        return ToolResult.ok(name, JSONObject().put("count", arr.length()).put("apps", arr))
    }
}

class OpenAppTool : AgentTool {
    override val name = "open_app"
    override val description = "Launches an installed Android app by exact package name or fuzzy display label."
    override val category = ToolCategory.APP_MANAGEMENT
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf(
            "package_name" to ToolRegistry.prop("STRING", "Optional exact Android package name."),
            "app_name" to ToolRegistry.prop("STRING", "Display name of the app, e.g. 'Instagram', 'Settings', 'YouTube'.")
        )
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val pm = ctx.appContext.packageManager
        val pkgArg = args.optString("package_name").trim()
        val nameArg = args.optString("app_name").trim()
        if (pkgArg.isEmpty() && nameArg.isEmpty()) {
            return ToolResult.failed(name, "Provide package_name or app_name.")
        }

        val resolvedPkg = if (pkgArg.isNotEmpty() && pm.getLaunchIntentForPackage(pkgArg) != null) {
            pkgArg
        } else {
            val query = nameArg.ifEmpty { pkgArg }.lowercase()
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val matches = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            val exact = matches.firstOrNull {
                it.loadLabel(pm).toString().equals(query, ignoreCase = true) ||
                    it.activityInfo.packageName.equals(query, ignoreCase = true)
            }
            val partial = matches.firstOrNull {
                it.loadLabel(pm).toString().lowercase().contains(query) ||
                    it.activityInfo.packageName.lowercase().contains(query)
            }
            (exact ?: partial)?.activityInfo?.packageName
        }

        if (resolvedPkg == null) {
            return ToolResult.failed(name, "No launchable app found matching '${nameArg.ifEmpty { pkgArg }}'.")
        }
        val launch = pm.getLaunchIntentForPackage(resolvedPkg)
            ?: return ToolResult.failed(name, "App '$resolvedPkg' has no launcher activity.")
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.appContext.startActivity(launch)
            ToolResult.ok(
                name,
                JSONObject().put("launched_package", resolvedPkg),
                hint = "Call wait_for_ui_change then observe_screen to verify the app opened."
            )
        } catch (e: Exception) {
            ToolResult.failed(name, "Android blocked launching $resolvedPkg: ${e.message}")
        }
    }
}

class OpenUrlTool : AgentTool {
    override val name = "open_url"
    override val description = "Opens an HTTP/HTTPS URL or supported app deep link via Android."
    override val category = ToolCategory.APP_MANAGEMENT
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf("url" to ToolRegistry.prop("STRING", "Full URL including scheme (e.g. https://...).")),
        required = listOf("url")
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val raw = args.optString("url").trim()
        val uri = runCatching { Uri.parse(raw) }.getOrNull()
        if (uri == null || uri.scheme.isNullOrBlank()) {
            return ToolResult.failed(name, "Invalid URL: $raw")
        }
        return try {
            ctx.appContext.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            ToolResult.ok(name, JSONObject().put("url", raw))
        } catch (_: ActivityNotFoundException) {
            ToolResult.failed(name, "No app on this device can open $raw")
        }
    }
}
