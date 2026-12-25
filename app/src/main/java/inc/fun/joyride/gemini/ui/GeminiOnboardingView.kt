package inc.`fun`.joyride.gemini.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*
import inc.`fun`.joyride.R
import inc.`fun`.joyride.art.dp
import inc.`fun`.joyride.gemini.*
import kotlinx.coroutines.*

/**
 * First-launch Gemini API Onboarding screen.
 * Supports pasting one or dynamically adding unlimited Gemini API keys,
 * validating each against the real Gemini API, selecting a model, and
 * saving securely via AndroidKeyStore AES-256-GCM encryption.
 */
internal class GeminiOnboardingView(
    context: Context,
    private val back: () -> Unit,
    private val onComplete: () -> Unit
) : LinearLayout(context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private fun dp(value: Int) = context.dp(value)
    private val keyStore = GeminiRuntime.keyStore(context)
    private val prefs = GeminiRuntime.preferences(context)
    private val http = GeminiRuntime.httpClient()

    private val rowsContainer = LinearLayout(context).apply { orientation = VERTICAL }
    private val keyRows = mutableListOf<KeyRow>()
    private val statusBanner = TextView(context).apply {
        textSize = 13f
        setTextColor(0xffa1a1a6.toInt())
        gravity = Gravity.CENTER
        setPadding(0, dp(6), 0, dp(6))
    }
    private val modelSpinner = Spinner(context)
    private val continueBtn = makePill("Save & Continue", primary = true) { handleContinue() }

    private val reasoningModels = GeminiModels.reasoningModels()

    private data class KeyRow(
        val index: Int,
        val container: LinearLayout,
        val input: EditText,
        val statusLabel: TextView,
        val testButton: Button,
        val removeButton: Button,
        var validatedKey: String? = null,
        var validationModels: Set<String> = emptySet(),
        var valid: Boolean = false
    )

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.BLACK)
        setPadding(dp(24), dp(12), dp(24), dp(24))

        // Top back button
        addView(ImageButton(context).apply {
            setImageResource(R.drawable.back)
            contentDescription = "Back"
            background = null
            setOnClickListener { back() }
        }, LayoutParams(dp(48), dp(48)).apply { marginStart = -dp(12) })

        addView(TextView(context).apply {
            text = "Powered by Google Gemini"
            textSize = 24f
            setTextColor(0xffe6e6e6.toInt())
            typeface = Typeface.create(Typeface.DEFAULT, 600, false)
            gravity = Gravity.CENTER
            isAccessibilityHeading = true
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        addView(TextView(context).apply {
            text = "Add one Gemini API key to get started, or add more keys for adaptive parallel processing. Keys are encrypted on-device."
            textSize = 14f
            setTextColor(0xffa1a1a6.toInt())
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(12))
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Get API Key button linking directly to Google AI Studio
        addView(makePill("Get API Key from Google AI Studio ↗", primary = false) {
            runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GeminiModels.API_KEY_PORTAL_URL)))
            }.onFailure {
                Toast.makeText(context, GeminiModels.API_KEY_PORTAL_URL, Toast.LENGTH_LONG).show()
            }
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(16) })

        // Dynamic API key rows container
        addView(rowsContainer, LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // "+ Add Another API Key" button (unlimited!)
        addView(makePill("+ Add Another API Key", primary = false) {
            addKeyRow()
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8); bottomMargin = dp(16) })

        // Model selector
        addView(TextView(context).apply {
            text = "Default Agent Model"
            textSize = 13f
            setTextColor(0xffa1a1a6.toInt())
            setPadding(dp(4), 0, 0, dp(4))
        })
        modelSpinner.apply {
            background = cardBg(0xff1a1a22.toInt())
            setPadding(dp(12), dp(8), dp(12), dp(8))
            adapter = ArrayAdapter(
                context,
                android.R.layout.simple_spinner_dropdown_item,
                reasoningModels.map { it.displayName }
            ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            val currentIdx = reasoningModels.indexOfFirst { it.id == prefs.agentModel }.coerceAtLeast(0)
            setSelection(currentIdx)
        }
        addView(modelSpinner, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(12) })

        addView(statusBanner, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(continueBtn, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })

        // Pre-populate rows for any existing keys, or start with API Key 1.
        val existing = keyStore.listEntries()
        if (existing.isEmpty()) {
            addKeyRow()
        } else {
            existing.forEach { entry ->
                val row = addKeyRow()
                row.input.hint = "${entry.label} (${entry.maskedKey}) — saved"
                row.statusLabel.text = "Saved • ${entry.validationStatus.name}"
                row.statusLabel.setTextColor(
                    if (entry.validationStatus == KeyValidationStatus.VALID) 0xff4ade80.toInt()
                    else 0xffa1a1a6.toInt()
                )
            }
        }
    }

    private fun addKeyRow(): KeyRow {
        val number = keyRows.size + 1
        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            background = cardBg(0xff141418.toInt())
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val titleRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val label = TextView(context).apply {
            text = "API Key $number"
            textSize = 14f
            setTextColor(0xffe6e6e6.toInt())
            typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        }
        val statusLabel = TextView(context).apply {
            text = "Not validated"
            textSize = 12f
            setTextColor(0xffa1a1a6.toInt())
            gravity = Gravity.END
        }
        titleRow.addView(label, LayoutParams(0, WRAP_CONTENT, 1f))
        titleRow.addView(statusLabel, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        card.addView(titleRow)

        val input = EditText(context).apply {
            hint = "Paste Gemini API key (AIza…)"
            setHintTextColor(0xff666670.toInt())
            setTextColor(Color.WHITE)
            textSize = 14f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
            background = cardBg(0xff0b0b0e.toInt())
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        card.addView(input, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })

        val actions = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.END
        }
        val testBtn = Button(context).apply {
            text = "Test Connection"
            isAllCaps = false
            textSize = 13f
            setTextColor(0xff67b3ff.toInt())
            background = null
        }
        val removeBtn = Button(context).apply {
            text = "Remove"
            isAllCaps = false
            textSize = 13f
            setTextColor(0xffff6b6b.toInt())
            background = null
            visibility = if (number == 1) View.GONE else View.VISIBLE
        }
        actions.addView(removeBtn)
        actions.addView(testBtn)
        card.addView(actions, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) })

        val row = KeyRow(number, card, input, statusLabel, testBtn, removeBtn)
        testBtn.setOnClickListener { validateRow(row) }
        removeBtn.setOnClickListener {
            keyRows.remove(row)
            rowsContainer.removeView(card)
            renumberRows()
        }

        keyRows.add(row)
        rowsContainer.addView(card, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })
        renumberRows()
        return row
    }

    private fun renumberRows() {
        keyRows.forEachIndexed { idx, row ->
            val header = row.container.getChildAt(0) as LinearLayout
            (header.getChildAt(0) as TextView).text = "API Key ${idx + 1}"
            row.removeButton.visibility = if (keyRows.size > 1) View.VISIBLE else View.GONE
        }
    }

    private fun selectedModelId(): String =
        reasoningModels.getOrNull(modelSpinner.selectedItemPosition)?.id ?: GeminiModels.DEFAULT_AGENT_MODEL

    private fun validateRow(row: KeyRow) {
        val raw = row.input.text.toString().trim()
        if (raw.isEmpty()) {
            row.statusLabel.text = "Enter a key first"
            row.statusLabel.setTextColor(0xfffbbf24.toInt())
            return
        }
        row.testButton.isEnabled = false
        row.statusLabel.text = "Validating…"
        row.statusLabel.setTextColor(0xff67b3ff.toInt())
        scope.launch {
            val result = http.validateKey(raw, selectedModelId())
            row.testButton.isEnabled = true
            if (result.valid) {
                row.valid = true
                row.validatedKey = raw
                row.validationModels = result.compatibleModels
                row.statusLabel.text = "Connected ✓ (${result.latencyMs}ms)"
                row.statusLabel.setTextColor(0xff4ade80.toInt())
            } else {
                row.valid = false
                row.statusLabel.text = result.error?.kind?.name ?: "Invalid"
                row.statusLabel.setTextColor(0xffff6b6b.toInt())
                statusBanner.text = result.error?.userMessage ?: "Validation failed."
            }
        }
    }

    private fun handleContinue() {
        val modelId = selectedModelId()
        prefs.agentModel = modelId

        val newKeys = keyRows.mapNotNull { row ->
            val raw = row.input.text.toString().trim()
            if (raw.isNotEmpty()) row to raw else null
        }

        if (newKeys.isEmpty() && keyStore.hasUsableKey) {
            prefs.onboardingCompleted = true
            onComplete()
            return
        }
        if (newKeys.isEmpty()) {
            statusBanner.text = "Paste at least one Gemini API key to continue."
            statusBanner.setTextColor(0xfffbbf24.toInt())
            return
        }

        continueBtn.isEnabled = false
        statusBanner.text = "Validating key(s) with Gemini…"
        statusBanner.setTextColor(0xff67b3ff.toInt())

        scope.launch {
            var anyValid = false
            for ((row, raw) in newKeys) {
                val res = if (row.valid && row.validatedKey == raw) {
                    KeyValidationResult(true, KeyValidationStatus.VALID, row.validationModels)
                } else {
                    http.validateKey(raw, modelId)
                }
                if (res.valid) {
                    anyValid = true
                    val entry = keyStore.addKey(raw)
                    keyStore.updateValidation(entry.id, KeyValidationStatus.VALID, null, res.compatibleModels)
                    row.statusLabel.text = "Connected ✓"
                    row.statusLabel.setTextColor(0xff4ade80.toInt())
                } else {
                    row.statusLabel.text = res.error?.kind?.name ?: "Failed"
                    row.statusLabel.setTextColor(0xffff6b6b.toInt())
                    statusBanner.text = res.error?.userMessage ?: "Key rejected by Gemini."
                }
            }
            continueBtn.isEnabled = true
            if (anyValid) {
                prefs.onboardingCompleted = true
                onComplete()
            }
        }
    }

    override fun onDetachedFromWindow() {
        scope.cancel()
        super.onDetachedFromWindow()
    }

    private fun cardBg(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(14).toFloat()
        setStroke(1, 0x33ffffff)
    }

    private fun makePill(label: String, primary: Boolean, onClick: () -> Unit) = Button(context).apply {
        text = label
        isAllCaps = false
        textSize = if (primary) 16f else 14f
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        minimumHeight = dp(if (primary) 54 else 46)
        setTextColor(if (primary) Color.BLACK else 0xffe6e6e6.toInt())
        background = GradientDrawable().apply {
            cornerRadius = dp(100).toFloat()
            setColor(if (primary) Color.WHITE else 0xff22222a.toInt())
        }
        setOnClickListener { onClick() }
    }
}
