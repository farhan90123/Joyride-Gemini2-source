package inc.`fun`.joyride.gemini

import android.content.Context

enum class VoicePipelineMode {
    AUTO,
    LIVE_API,
    MODULAR_STT_TTS
}

/**
 * Persistent configuration for Gemini models, voice mode, and adaptive performance tuning.
 */
class GeminiPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("gemini_config", Context.MODE_PRIVATE)

    var agentModel: String
        get() = prefs.getString("agent_model", GeminiModels.DEFAULT_AGENT_MODEL) ?: GeminiModels.DEFAULT_AGENT_MODEL
        set(value) { prefs.edit().putString("agent_model", value.trim()).apply() }

    var fastModel: String
        get() = prefs.getString("fast_model", GeminiModels.DEFAULT_FAST_MODEL) ?: GeminiModels.DEFAULT_FAST_MODEL
        set(value) { prefs.edit().putString("fast_model", value.trim()).apply() }

    var liveModel: String
        get() = prefs.getString("live_model", GeminiModels.DEFAULT_LIVE_MODEL) ?: GeminiModels.DEFAULT_LIVE_MODEL
        set(value) { prefs.edit().putString("live_model", value.trim()).apply() }

    var voiceMode: VoicePipelineMode
        get() = runCatching {
            VoicePipelineMode.valueOf(prefs.getString("voice_mode", VoicePipelineMode.AUTO.name)!!)
        }.getOrDefault(VoicePipelineMode.AUTO)
        set(value) { prefs.edit().putString("voice_mode", value.name).apply() }

    var enableParallelSubtasks: Boolean
        get() = prefs.getBoolean("parallel_subtasks", true)
        set(value) { prefs.edit().putBoolean("parallel_subtasks", value).apply() }

    var adaptiveCaptureIntervalMs: Long
        get() = prefs.getLong("capture_interval_ms", 1200L).coerceIn(500L, 5000L)
        set(value) { prefs.edit().putLong("capture_interval_ms", value.coerceIn(500L, 5000L)).apply() }

    var onboardingCompleted: Boolean
        get() = prefs.getBoolean("onboarding_completed", false)
        set(value) { prefs.edit().putBoolean("onboarding_completed", value).apply() }
}
