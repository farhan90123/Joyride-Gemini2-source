package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.*
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import inc.`fun`.joyride.StartWidget
import inc.`fun`.joyride.gemini.*
import inc.`fun`.joyride.tools.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/**
 * Foreground service hosting the Gemini-powered Joyride AI agent session:
 * - AdaptiveScreenCapturer (MediaProjection + ImageReader + dHash change detection)
 * - GeminiAgentCoordinator (multi-step agent loop + adaptive multi-API scheduler)
 * - GeminiLiveVoiceClient (BidiGenerateContent WebSocket) or ModularVoicePipeline (STT + TTS)
 * - Existing SkydiveOverlays (pointer, ink, announcement banner, end pill) & SkydiveGesture
 */
class SkydiveForeground : android.app.Service() {
    companion object {
        private val current = MutableStateFlow<SkydiveForeground?>(null)
        val session = current.asStateFlow()
        val active get() = current.value
    }

    private val main = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val start = SystemClock.elapsedRealtime()

    private lateinit var ax: SkydiveWindows
    private lateinit var screen: Rect
    private var controls: SkydiveOverlays? = null
    private var gesture: SkydiveGesture? = null
    private var capturer: AdaptiveScreenCapturer? = null
    private var voiceController: VoiceSessionController? = null
    private var agentCoordinator: GeminiAgentCoordinator? = null
    private var toolRegistry: ToolRegistry? = null
    private var microphone: SessionMicrophone? = null

    internal val muted get() = microphone?.muted
    private var target: SkydiveWindows.Target? = null
    private var serial = 0L
    @Volatile var generation = -1L
        private set

    private val locked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = end("Screen locked")
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "stop" -> { end(); stopSelf(); return START_NOT_STICKY }
            "task" -> {
                val prompt = intent.getStringExtra("task").orEmpty()
                if (prompt.isNotBlank()) submitInstruction(prompt)
                return START_NOT_STICKY
            }
        }
        if (active != null) {
            val task = intent?.getStringExtra("task").orEmpty()
            if (task.isNotBlank()) submitInstruction(task)
            return START_NOT_STICKY
        }

        val projection = intent?.getParcelableExtra("projection", Intent::class.java)
        val task = intent?.getStringExtra("task").orEmpty()
        val access = SkydiveWindows.instance
        if (access == null || projection == null) { stopSelf(); return START_NOT_STICKY }

        val keyPair = GeminiRuntime.bestLiveApiKey(this)
        if (keyPair == null) {
            MainActivity.update("Add a valid Gemini API key first.")
            stopSelf()
            return START_NOT_STICKY
        }

        ax = access
        ax.dismissEndAlert()
        val manager = getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(
            NotificationChannel("session", getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW)
        )
        val stop = PendingIntent.getService(
            this, 0, Intent(this, javaClass).setAction("stop"), PendingIntent.FLAG_IMMUTABLE
        )
        val note = Notification.Builder(this, "session")
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(getString(R.string.session_active))
            .setContentText("Gemini agent active · Tap to stop")
            .setContentIntent(stop)
            .setOngoing(true)
            .build()
        val isVoice = task.isEmpty()
        val audioType = if (isVoice) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or audioType)

        current.value = this
        registerReceiver(locked, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)

        try {
            val prefs = GeminiRuntime.preferences(this)
            val scheduler = GeminiRuntime.scheduler(this)
            screen = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            controls = SkydiveOverlays(ax, 3_500L)
            gesture = SkydiveGesture(ax, screen, controls!!, 15_000L)
            toolRegistry = DefaultToolRegistry.create()
            agentCoordinator = GeminiAgentCoordinator(
                scheduler = scheduler,
                tools = toolRegistry!!,
                agentModelProvider = { prefs.agentModel },
                fastModelProvider = { prefs.fastModel },
                parallelEnabledProvider = { prefs.enableParallelSubtasks }
            )

            capturer = AdaptiveScreenCapturer(
                context = this,
                projectionData = projection,
                screenWidth = screen.width(),
                screenHeight = screen.height(),
                onProjectionStopped = { main.post { end("Screen sharing stopped") } }
            ).also {
                it.minIntervalMs = prefs.adaptiveCaptureIntervalMs
                it.start()
            }

            microphone = if (isVoice) SessionMicrophone(
                record = { enabled, applied ->
                    voiceController?.setMuted(!enabled)
                    applied()
                },
                status = { if (active === this) MainActivity.update(getString(it)) }
            ) else null

            // Observe agent phase changes and mirror them to overlay & MainActivity.
            serviceScope.launch {
                agentCoordinator!!.state.collect { st ->
                    if (active !== this@SkydiveForeground) return@collect
                    if (st.statusMessage.isNotBlank()) {
                        MainActivity.update(st.statusMessage)
                    }
                    if (st.phase == AgentPhase.ACTING && !st.activeTool.isNullOrBlank()) {
                        controls?.announce(st.activeTool.replace('_', ' '))
                    }
                }
            }

            MainActivity.update(getString(R.string.connecting))
            StartWidget.refresh(this)
            ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)

            if (isVoice) {
                startVoicePipeline(keyPair.second, prefs)
            } else {
                controls?.connected(false)
                MainActivity.update(getString(R.string.working))
                submitInstruction(task)
            }

            // Safety max session cap: 15 minutes.
            main.postDelayed({ end(getString(R.string.pill_timeout), timedOut = true) }, 15 * 60 * 1000L)
            Log.i("Joyride", "Gemini session started in ${SystemClock.elapsedRealtime() - start} ms")
        } catch (e: Exception) {
            Log.e("Joyride", "Failed to start Gemini session", e)
            end("Could not start session. Check Accessibility and screen capture permissions.")
        }
        return START_NOT_STICKY
    }

    private fun startVoicePipeline(apiKey: String, prefs: GeminiPreferences) {
        val useModular = {
            if (active === this) {
                voiceController?.close()
                voiceController = ModularVoicePipeline(
                    context = applicationContext,
                    onUtterance = { text -> submitInstruction(text) },
                    onStatus = { if (active === this) MainActivity.update(it) }
                ).also {
                    it.start()
                    it.setMuted(microphone?.muted ?: false)
                }
                controls?.connected(true)
                microphone?.connect()
            }
        }

        when (prefs.voiceMode) {
            VoicePipelineMode.MODULAR_STT_TTS -> useModular()
            VoicePipelineMode.AUTO, VoicePipelineMode.LIVE_API -> {
                val live = GeminiLiveVoiceClient(
                    apiKey = apiKey,
                    model = prefs.liveModel,
                    tools = toolRegistry!!,
                    toolContextProvider = { buildToolContext() },
                    onStatus = { if (active === this) MainActivity.update(it) },
                    onTranscript = { text -> controls?.announce(text.take(80)) },
                    onFallbackRequired = { reason ->
                        main.post {
                            if (active === this) {
                                MainActivity.update(reason)
                                if (prefs.voiceMode == VoicePipelineMode.AUTO) useModular()
                            }
                        }
                    }
                )
                voiceController = live
                live.start()
                controls?.connected(true)
                microphone?.connect()
            }
        }
    }

    private fun buildToolContext(): ToolContext = object : ToolContext {
        override val appContext: Context = this@SkydiveForeground.applicationContext
        override val accessibility: SkydiveWindows? = SkydiveWindows.instance
        override val gesture: SkydiveGesture? = this@SkydiveForeground.gesture
        override val overlays: SkydiveOverlays? = this@SkydiveForeground.controls
        override val capturer: AdaptiveScreenCapturer? = this@SkydiveForeground.capturer
        override val screenWidth: Int get() = if (::screen.isInitialized) screen.width() else 1080
        override val screenHeight: Int get() = if (::screen.isInitialized) screen.height() else 2400

        override suspend fun requestConfirmation(summary: String): Boolean {
            controls?.announce("Confirmation needed: $summary")
            return MainActivity.awaitUserConfirmation(summary)
        }

        override suspend fun analyzeScreenshotWithGemini(prompt: String, frame: CapturedFrame): JSONObject =
            agentCoordinator?.analyzeScreenshot(prompt, frame)
                ?: JSONObject().put("error", "Agent coordinator unavailable.")
    }

    fun submitInstruction(instruction: String) {
        val coord = agentCoordinator ?: return
        coord.steerOrRun(
            scope = serviceScope,
            instruction = instruction,
            toolContext = buildToolContext(),
            onSpokenReply = { reply ->
                voiceController?.speak(reply)
                controls?.announce(reply.take(100))
            }
        )
    }

    internal fun setMicrophoneMuted(value: Boolean) {
        if (active === this) microphone?.mute(value)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::screen.isInitialized) observe()
    }

    fun observe() {
        if (active !== this) return
        val bounds = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        val resized = bounds != screen
        val next = runCatching { ax.target() }.getOrNull()
        if (!resized && target == next) return
        if (resized) {
            screen.set(bounds)
        }
        controls?.targetChanged(next != null)
        target = next
        interruptInput()
    }

    fun interruptInput() {
        generation = if (target == null) -1L else ++serial
        gesture?.cancel()
    }

    fun end(reason: String? = null, timedOut: Boolean = false) {
        if (active !== this) return
        current.value = null
        ax.clearBinding()
        generation = -1
        main.removeCallbacksAndMessages(null)
        agentCoordinator?.cancelActiveTask()
        voiceController?.close()
        voiceController = null
        capturer?.close()
        capturer = null
        gesture?.cancel()
        runCatching { unregisterReceiver(locked) }
        serviceScope.cancel()
        val pillShown = try {
            timedOut && reason != null && controls?.showEndPill(reason) == true
        } catch (e: RuntimeException) {
            Log.w("Joyride", "Could not show timeout message", e)
            false
        }
        if (!pillShown) controls?.close()
        StartWidget.refresh(this)
        if (reason == null) StartWidget.sessionCompleted(this)
        MainActivity.update(reason.orEmpty())
        if (reason != null && !pillShown) Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
        Log.i("Joyride", reason ?: "Gemini session ended")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        end()
        super.onDestroy()
    }
}
