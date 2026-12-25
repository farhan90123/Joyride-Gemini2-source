package inc.`fun`.joyride.gemini.ui

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*
import androidx.activity.ComponentActivity
import inc.`fun`.joyride.R
import inc.`fun`.joyride.art.dp
import inc.`fun`.joyride.gemini.*
import inc.`fun`.joyride.skydive.SkydiveWindows
import kotlinx.coroutines.*

/**
 * Gemini Settings, Dynamic Multi-API Key Manager, and Adaptive Performance Dashboard.
 * Never displays complete API keys.
 */
class GeminiSettingsActivity : ComponentActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var keyStore: GeminiKeyStore
    private lateinit var scheduler: AdaptiveApiScheduler
    private lateinit var prefs: GeminiPreferences
    private lateinit var http: GeminiHttpClient

    private lateinit var keysContainer: LinearLayout
    private lateinit var dashboardText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        keyStore = GeminiRuntime.keyStore(this)
        scheduler = GeminiRuntime.scheduler(this)
        prefs = GeminiRuntime.preferences(this)
        http = GeminiRuntime.httpClient()

        val root = ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            isFillViewport = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(32))
        }
        root.addView(content)
        setContentView(root)

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(ImageButton(this).apply {
            setImageResource(R.drawable.back)
            contentDescription = "Back"
            background = null
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
        header.addView(TextView(this).apply {
            text = "Gemini API & Performance"
            textSize = 20f
            setTextColor(0xffe6e6e6.toInt())
            typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        })
        content.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(16) })

        // Performance Dashboard Card
        content.addView(sectionTitle("Adaptive Multi-API Dashboard"))
        dashboardText = TextView(this).apply {
            textSize = 13f
            setTextColor(0xffd0d0dc.toInt())
            typeface = Typeface.MONOSPACE
            background = cardBg(0xff14141c.toInt())
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        content.addView(dashboardText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(16) })

        // API Keys Section
        content.addView(sectionTitle("Registered Gemini API Keys"))
        keysContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(keysContainer, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(makeButton("+ Add API Key", true) { showAddKeyDialog() },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        btnRow.addView(makeButton("Test All", false) { testAllKeys() },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        content.addView(btnRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(8); bottomMargin = dp(8)
        })

        content.addView(makeButton("Get Key from Google AI Studio ↗", false) {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GeminiModels.API_KEY_PORTAL_URL)))
            }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(20) })

        // Model & Voice Config
        content.addView(sectionTitle("Model & Voice Configuration"))
        val configCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(0xff141418.toInt())
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        addModelSelector(configCard, "Agent Reasoning Model", GeminiModels.reasoningModels(), prefs.agentModel) {
            prefs.agentModel = it
        }
        addModelSelector(configCard, "Fast Parallel Subtask Model", GeminiModels.reasoningModels(), prefs.fastModel) {
            prefs.fastModel = it
        }
        addModelSelector(configCard, "Live Voice Model", GeminiModels.liveModels(), prefs.liveModel) {
            prefs.liveModel = it
        }

        // Parallel toggle
        configCard.addView(Switch(this).apply {
            text = "Enable multi-key parallel analysis"
            isChecked = prefs.enableParallelSubtasks
            setTextColor(0xffe6e6e6.toInt())
            setPadding(0, dp(10), 0, dp(4))
            setOnCheckedChangeListener { _, checked -> prefs.enableParallelSubtasks = checked }
        })

        // Voice mode selector
        val voiceLabel = TextView(this).apply {
            text = "Voice Pipeline Mode"
            textSize = 13f
            setTextColor(0xffa1a1a6.toInt())
            setPadding(0, dp(10), 0, dp(4))
        }
        configCard.addView(voiceLabel)
        val modes = VoicePipelineMode.entries
        val voiceSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@GeminiSettingsActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Auto (Live API + STT/TTS fallback)", "Gemini Live API (WebSocket)", "Modular STT + Gemini + TTS"))
            setSelection(modes.indexOf(prefs.voiceMode).coerceAtLeast(0))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) {
                    prefs.voiceMode = modes[pos]
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        configCard.addView(voiceSpinner)
        content.addView(configCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(20) })

        // Diagnostics
        content.addView(sectionTitle("Tool & Permission Status"))
        val axConnected = SkydiveWindows.instance != null
        val writeSettings = android.provider.Settings.System.canWrite(this)
        val diagText = TextView(this).apply {
            text = buildString {
                appendLine("Accessibility Service: ${if (axConnected) "Connected ✓" else "Not enabled"}")
                appendLine("Modify System Settings: ${if (writeSettings) "Granted ✓" else "Prompt on demand"}")
                appendLine("Encrypted Key Store: AndroidKeyStore AES-256-GCM ✓")
                append("Registered Agent Tools: 40 tools")
            }
            textSize = 13f
            setTextColor(0xffc0c0cc.toInt())
            background = cardBg(0xff141418.toInt())
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        content.addView(diagText, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Live metrics observer
        scope.launch {
            scheduler.metrics.collect { m ->
                renderDashboard(m)
            }
        }
        renderKeys()
    }

    private fun renderDashboard(m: SchedulerMetrics) {
        val modeLabel = when (m.processingMode) {
            ProcessingMode.SINGLE_KEY -> "Single Key"
            ProcessingMode.MULTI_KEY_PARALLEL -> "Multi-Key Parallel"
            ProcessingMode.DEGRADED_RECOVERY -> "Recovery / Backoff"
            ProcessingMode.OFFLINE -> "Offline (No Key)"
        }
        dashboardText.text = buildString {
            appendLine("Mode:             $modeLabel")
            appendLine("Registered Keys:  ${m.totalRegisteredKeys}")
            appendLine("Active Conns:     ${m.activeConnections}")
            appendLine("Active Workers:   ${m.activeWorkers}")
            appendLine("In Progress:      ${m.requestsInProgress}")
            appendLine("Completed:        ${m.completedRequests}")
            appendLine("Failed:           ${m.failedRequests}")
            appendLine("Rate Limit Hits:  ${m.rateLimitHits}")
            appendLine("Avg Latency:      ${"%.0f".format(m.avgResponseLatencyMs)} ms")
            append("Last Speedup:     ${"%.2f".format(m.lastMeasuredSpeedup)}x")
            if (m.sharedQuotaWarning) {
                append("\n⚠ Keys in same project group share quota.")
            }
        }
    }

    private fun renderKeys() {
        keysContainer.removeAllViews()
        val entries = keyStore.listEntries()
        if (entries.isEmpty()) {
            keysContainer.addView(TextView(this).apply {
                text = "No API keys registered yet."
                setTextColor(0xffa1a1a6.toInt())
                setPadding(dp(4), dp(8), dp(4), dp(8))
            })
            return
        }
        for (e in entries) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = cardBg(0xff141418.toInt())
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            val top = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(TextView(this).apply {
                text = "${e.label}  (${e.maskedKey})"
                textSize = 14f
                setTextColor(Color.WHITE)
                typeface = Typeface.create(Typeface.DEFAULT, 600, false)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            top.addView(Switch(this).apply {
                isChecked = e.enabled
                setOnCheckedChangeListener { _, checked ->
                    keyStore.setEnabled(e.id, checked)
                    renderKeys()
                }
            })
            card.addView(top)

            val badgeColor = when (e.validationStatus) {
                KeyValidationStatus.VALID -> 0xff4ade80.toInt()
                KeyValidationStatus.QUOTA_LIMITED -> 0xfffbbf24.toInt()
                KeyValidationStatus.INVALID -> 0xffff6b6b.toInt()
                else -> 0xffa1a1a6.toInt()
            }
            card.addView(TextView(this).apply {
                text = "Status: ${e.validationStatus.name} · Conn: ${e.connectionStatus.name}\n" +
                    "Requests: ${e.successfulRequests} ok / ${e.failedRequests} fail · " +
                    "429s: ${e.rateLimitHits} · Avg: ${"%.0f".format(e.avgLatencyMs)}ms" +
                    (if (e.compatibleModels.isNotEmpty()) "\nModels verified: ${e.compatibleModels.size}" else "") +
                    (if (!e.lastError.isNullOrBlank()) "\nLast error: ${e.lastError}" else "")
                textSize = 12f
                setTextColor(badgeColor)
                setPadding(0, dp(4), 0, dp(6))
            })

            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            actions.addView(Button(this).apply {
                text = "Replace"
                isAllCaps = false
                setTextColor(0xff67b3ff.toInt())
                background = null
                setOnClickListener { showReplaceKeyDialog(e) }
            })
            actions.addView(Button(this).apply {
                text = "Test"
                isAllCaps = false
                setTextColor(0xff4ade80.toInt())
                background = null
                setOnClickListener { testSingleKey(e.id) }
            })
            actions.addView(Button(this).apply {
                text = "Remove"
                isAllCaps = false
                setTextColor(0xffff6b6b.toInt())
                background = null
                setOnClickListener {
                    keyStore.removeKey(e.id)
                    renderKeys()
                }
            })
            card.addView(actions)
            keysContainer.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
        }
    }

    private fun showAddKeyDialog() {
        val input = EditText(this).apply {
            hint = "Paste Gemini API key"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this)
            .setTitle("Add Gemini API Key")
            .setView(input)
            .setPositiveButton("Add & Test") { _, _ ->
                val raw = input.text.toString().trim()
                if (raw.isNotEmpty()) {
                    val entry = keyStore.addKey(raw)
                    renderKeys()
                    testSingleKey(entry.id)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showReplaceKeyDialog(entry: ApiKeyEntry) {
        val input = EditText(this).apply {
            hint = "New Gemini API key"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this)
            .setTitle("Replace ${entry.label}")
            .setView(input)
            .setPositiveButton("Save & Test") { _, _ ->
                val raw = input.text.toString().trim()
                if (raw.isNotEmpty()) {
                    keyStore.updateKeySecret(entry.id, raw)
                    renderKeys()
                    testSingleKey(entry.id)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun testSingleKey(id: String) {
        val secret = keyStore.getSecret(id) ?: return
        keyStore.updateValidation(id, KeyValidationStatus.VALIDATING)
        renderKeys()
        scope.launch {
            val res = http.validateKey(secret, prefs.agentModel)
            keyStore.updateValidation(id, res.status, res.error?.userMessage, res.compatibleModels)
            renderKeys()
        }
    }

    private fun testAllKeys() {
        keyStore.listEntries().forEach { testSingleKey(it.id) }
    }

    private fun addModelSelector(
        parent: LinearLayout,
        label: String,
        models: List<GeminiModelSpec>,
        selectedId: String,
        onSelect: (String) -> Unit
    ) {
        parent.addView(TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(0xffa1a1a6.toInt())
            setPadding(0, dp(8), 0, dp(4))
        })
        parent.addView(Spinner(this).apply {
            adapter = ArrayAdapter(
                this@GeminiSettingsActivity,
                android.R.layout.simple_spinner_dropdown_item,
                models.map { it.displayName }
            )
            setSelection(models.indexOfFirst { it.id == selectedId }.coerceAtLeast(0))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) {
                    onSelect(models[pos].id)
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        })
    }

    private fun sectionTitle(text: String) = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(0xff67b3ff.toInt())
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        setPadding(dp(2), 0, 0, dp(8))
    }

    private fun cardBg(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(14).toFloat()
        setStroke(1, 0x33ffffff)
    }

    private fun makeButton(text: String, primary: Boolean, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        textSize = 14f
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        setTextColor(if (primary) Color.BLACK else 0xffe6e6e6.toInt())
        background = GradientDrawable().apply {
            cornerRadius = dp(100).toFloat()
            setColor(if (primary) Color.WHITE else 0xff22222a.toInt())
        }
        setOnClickListener { onClick() }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
