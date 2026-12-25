package inc.`fun`.joyride.tools

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class ReadClipboardTool : AgentTool {
    override val name = "read_clipboard"
    override val description = "Reads plain text currently stored on the Android clipboard (when permitted by OS focus)."
    override val category = ToolCategory.CONTENT_COMMUNICATION
    override val parametersSchema = ToolRegistry.schemaObject()

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val cm = ctx.appContext.getSystemService(ClipboardManager::class.java)
            ?: return ToolResult.unavailable(name, "ClipboardManager unavailable.")
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx.appContext)?.toString()
        return if (text != null) ToolResult.ok(name, JSONObject().put("text", text.take(4096)))
        else ToolResult.ok(name, JSONObject().put("text", "").put("note", "Clipboard is empty or restricted while in background."))
    }
}

class WriteClipboardTool : AgentTool {
    override val name = "write_clipboard"
    override val description = "Copies text to the Android clipboard."
    override val category = ToolCategory.CONTENT_COMMUNICATION
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf("text" to ToolRegistry.prop("STRING", "Text to copy.")),
        required = listOf("text")
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val text = args.optString("text")
        val cm = ctx.appContext.getSystemService(ClipboardManager::class.java)
            ?: return ToolResult.unavailable(name, "ClipboardManager unavailable.")
        cm.setPrimaryClip(ClipData.newPlainText("Joyride", text))
        return ToolResult.ok(name, JSONObject().put("length", text.length))
    }
}

class ShareContentTool : AgentTool {
    override val name = "share_content"
    override val description = "Opens the Android share sheet with text content."
    override val category = ToolCategory.CONTENT_COMMUNICATION
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf(
            "text" to ToolRegistry.prop("STRING", "Text or URL to share."),
            "title" to ToolRegistry.prop("STRING", "Optional chooser title.")
        ),
        required = listOf("text")
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, args.optString("text"))
        }
        val chooser = Intent.createChooser(send, args.optString("title").ifBlank { "Share" })
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.appContext.startActivity(chooser)
        return ToolResult.ok(name)
    }
}

class PrepareMessageTool : AgentTool {
    override val name = "prepare_message"
    override val description = "Prepares an SMS draft in the default messaging app for user review. Never auto-sends without confirmation."
    override val category = ToolCategory.CONTENT_COMMUNICATION
    override val riskLevel = ToolRiskLevel.CONFIRM_REQUIRED
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf(
            "recipient" to ToolRegistry.prop("STRING", "Phone number of recipient."),
            "body" to ToolRegistry.prop("STRING", "Draft message text."),
            "confirmation_summary" to ToolRegistry.prop("STRING", "Human-readable description shown to user.")
        ),
        required = listOf("recipient", "body")
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val to = args.optString("recipient").trim()
        val body = args.optString("body")
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(to)}")).apply {
            putExtra("sms_body", body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            ctx.appContext.startActivity(intent)
            ToolResult.ok(name, JSONObject().put("draft_opened", true).put("recipient", to))
        } catch (e: Exception) {
            ToolResult.failed(name, "Could not open messaging app: ${e.message}")
        }
    }
}

class ListAccessibleFilesTool : AgentTool {
    override val name = "list_accessible_files"
    override val description = "Lists files accessible under app-scoped storage or public Downloads/Documents when allowed by Android."
    override val category = ToolCategory.FILES_MEDIA
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf("directory" to ToolRegistry.prop("STRING", "Directory scope.", listOf("app", "downloads", "documents")))
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val dir = when (args.optString("directory").lowercase()) {
            "downloads" -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            "documents" -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
            else -> ctx.appContext.getExternalFilesDir(null) ?: ctx.appContext.filesDir
        }
        val files = dir?.listFiles()?.sortedByDescending { it.lastModified() }?.take(50) ?: emptyList()
        val arr = JSONArray()
        for (f in files) {
            arr.put(
                JSONObject()
                    .put("name", f.name)
                    .put("path", f.absolutePath)
                    .put("is_directory", f.isDirectory)
                    .put("size_bytes", f.length())
                    .put("last_modified", f.lastModified())
            )
        }
        return ToolResult.ok(
            name,
            JSONObject()
                .put("directory", dir?.absolutePath.orEmpty())
                .put("count", arr.length())
                .put("files", arr)
        )
    }
}

class FindFilesTool : AgentTool {
    override val name = "find_files"
    override val description = "Searches accessible directories for files matching a name substring."
    override val category = ToolCategory.FILES_MEDIA
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf("query" to ToolRegistry.prop("STRING", "Filename substring to search for.")),
        required = listOf("query")
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val q = args.optString("query").trim().lowercase()
        val roots = listOfNotNull(
            ctx.appContext.getExternalFilesDir(null),
            ctx.appContext.filesDir,
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        ).distinct()
        val arr = JSONArray()
        for (root in roots) {
            root.listFiles()?.forEach { f ->
                if (arr.length() < 40 && f.name.lowercase().contains(q)) {
                    arr.put(
                        JSONObject()
                            .put("name", f.name)
                            .put("path", f.absolutePath)
                            .put("size_bytes", f.length())
                    )
                }
            }
        }
        return ToolResult.ok(name, JSONObject().put("query", q).put("matches", arr))
    }
}

class GetFileMetadataTool : AgentTool {
    override val name = "get_file_metadata"
    override val description = "Returns metadata (name, size, MIME type, last modified) for an accessible file path."
    override val category = ToolCategory.FILES_MEDIA
    override val parametersSchema = ToolRegistry.schemaObject(
        mapOf("path" to ToolRegistry.prop("STRING", "Absolute path of the file.")),
        required = listOf("path")
    )

    override suspend fun execute(args: JSONObject, ctx: ToolContext): ToolResult {
        val f = File(args.optString("path"))
        if (!f.exists() || !f.canRead()) {
            return ToolResult.failed(name, "File does not exist or is not readable under Android scoped storage.")
        }
        val ext = f.extension.lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        return ToolResult.ok(
            name,
            JSONObject()
                .put("name", f.name)
                .put("path", f.absolutePath)
                .put("size_bytes", f.length())
                .put("mime_type", mime)
                .put("is_directory", f.isDirectory)
                .put("last_modified", f.lastModified())
        )
    }
}
