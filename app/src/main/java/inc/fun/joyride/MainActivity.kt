package inc.`fun`.joyride

import android.Manifest
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.app.StatusBarManager
import android.content.*
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.*
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.animation.DecelerateInterpolator
import android.widget.*
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.ComponentActivity
import inc.`fun`.joyride.art.*
import inc.`fun`.joyride.gemini.GeminiRuntime
import inc.`fun`.joyride.gemini.ui.GeminiOnboardingView
import inc.`fun`.joyride.gemini.ui.GeminiSettingsActivity
import inc.`fun`.joyride.skydive.SkydiveForeground
import inc.`fun`.joyride.skydive.SkydiveWindows
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

class MainActivity : ComponentActivity() {
    private enum class Page { WELCOME, GEMINI_SETUP, ACCESS, HOME }
    private val keyStore by lazy { GeminiRuntime.keyStore(applicationContext) }
    private val setup by lazy { getSharedPreferences("setup", MODE_PRIVATE) }
    private val live get() = SkydiveForeground.active != null
    private val connected get() = SkydiveWindows.instance != null
    private val controls by lazy { ComponentName(this, SkydiveWindows::class.java) }
    private val accessGuide = AccessGuide.current()
    private val controlsEnabled get() = connected || isServiceEnabled(contentResolver, controls)
    private val controlsWait = ControlsWait()
    private val main = Handler(Looper.getMainLooper())
    private val reconnectTimeout = Runnable { refresh() }
    private val back = OnBackInvokedCallback { goBack() }
    private lateinit var container: ScrollView
    private lateinit var pages: FrameLayout
    private val current get() = pages.getChildAt(pages.childCount - 1)
    private lateinit var page: Page
    private var unwrapped = false
    private enum class AccessStep { INTRO, GUIDE, RETRY }
    private var accessStep = AccessStep.INTRO
    private var widgetStart = false
    private var offerWidget = false
    private var pendingStart = false
    private var pendingTask = ""
    private var popup: PopupMenu? = null
    private var dialog: AlertDialog? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        container = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            setOnApplyWindowInsetsListener { v, insets ->
                val safe = insets.getInsets(
                    WindowInsets.Type.systemBars() or
                        WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
                )
                val pad = ((windowManager.currentWindowMetrics.bounds.width() - safe.left - safe.right - dp(520)) / 2).coerceAtLeast(0)
                v.setPadding(safe.left + pad, safe.top, safe.right + pad, safe.bottom)
                insets
            }
        }
        pages = FrameLayout(this)
        container.addView(pages, MATCH_PARENT, MATCH_PARENT)
        setContentView(container)
        unwrapped = state?.getBoolean("unwrapped") == true
        accessStep = state?.getString("accessStep")?.let(AccessStep::valueOf) ?: AccessStep.INTRO
        pendingStart = state?.getBoolean("pendingStart") == true
        pendingTask = state?.getString("pendingTask").orEmpty()
        controlsWait.deadline = state?.getLong("controlsDeadline") ?: 0L
        widgetStart = state?.getBoolean("widgetStart") ?: isWidgetStart(intent)
        val saved = state?.getString("page")?.let(Page::valueOf)
        show(
            when {
                live -> Page.HOME
                saved != null -> saved
                !setup.getBoolean("welcomed", false) -> Page.WELCOME
                !keyStore.hasUsableKey -> Page.GEMINI_SETUP
                !setup.getBoolean("finished", false) -> Page.ACCESS
                else -> Page.HOME
            }
        )
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("page", page.name)
        out.putBoolean("unwrapped", (current as? WelcomeView)?.unwrapped ?: unwrapped)
        out.putString("accessStep", accessStep.name)
        out.putBoolean("widgetStart", widgetStart)
        out.putBoolean("pendingStart", pendingStart)
        out.putString("pendingTask", pendingTask)
        out.putLong("controlsDeadline", controlsWait.deadline)
    }

    private fun show(next: Page, rebuild: Boolean = false) {
        if (::page.isInitialized && page == next && !rebuild) return
        offerWidget = false
        page = next
        val intro = (current as? WelcomeView)?.takeIf {
            next == Page.GEMINI_SETUP && it.width > 0 && ValueAnimator.areAnimatorsEnabled()
        }
        if (intro == null) pages.removeAllViews()
        val screen = when (next) {
            Page.WELCOME -> WelcomeView(this, unwrapped) {
                unwrapped = true
                setup.edit().putBoolean("welcomed", true).apply()
                show(Page.GEMINI_SETUP)
            }
            Page.GEMINI_SETUP -> GeminiOnboardingView(this, ::goBack) {
                if (setup.getBoolean("finished", false)) show(Page.HOME)
                else show(Page.ACCESS)
            }
            Page.ACCESS -> SetupView(this, true, ::goBack, ::enableAccess, ::skip)
            Page.HOME -> HomeView(
                this,
                { if (live) SkydiveForeground.active?.end() else startVoice("") },
                ::options
            ) {
                startActivity(Intent(this, GeminiSettingsActivity::class.java))
            }
        }
        pages.addView(screen, MATCH_PARENT, MATCH_PARENT)
        if (intro != null) {
            intro.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            screen.setBackgroundColor(Color.BLACK)
            screen.translationX = intro.width.toFloat()
            screen.animate().translationX(0f).setDuration(300).setInterpolator(DecelerateInterpolator())
                .withEndAction { pages.removeView(intro) }.start()
        }
        container.scrollTo(0, 0)
        onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back)
        if (next == Page.GEMINI_SETUP || next == Page.ACCESS)
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
        refresh()
    }

    private fun goBack() {
        when (page) {
            Page.GEMINI_SETUP -> {
                if (keyStore.hasUsableKey && setup.getBoolean("finished", false)) show(Page.HOME)
                else { unwrapped = true; show(Page.WELCOME) }
            }
            Page.ACCESS -> {
                if (accessStep != AccessStep.INTRO && controlsEnabled) return finishSetup()
                when (accessStep) {
                    AccessStep.RETRY -> showAccessGuide()
                    AccessStep.GUIDE -> {
                        accessStep = AccessStep.INTRO
                        show(Page.ACCESS, rebuild = true)
                    }
                    AccessStep.INTRO -> if (pendingStart) skip() else show(Page.GEMINI_SETUP)
                }
            }
            else -> Unit
        }
    }

    private fun refresh() {
        if ((page == Page.ACCESS || page == Page.HOME) && !keyStore.hasUsableKey && !live) {
            pendingStart = false
            controlsWait.deadline = 0L
            return show(Page.GEMINI_SETUP)
        }
        if (page == Page.ACCESS && (accessStep != AccessStep.INTRO || pendingStart) && controlsEnabled) return finishSetup()
        when (val view = current) {
            is SetupView -> {
                val title = "I can use any app you ask me to"
                val controlsName = getString(R.string.controls_name)
                if (controlsEnabled) view.show(title, "You can turn off $controlsName in Accessibility at any time.", "Continue")
                else if (accessStep != AccessStep.INTRO)
                    view.showAccessHelp(accessStep == AccessStep.RETRY, ::openAppInfo, ::showAccessGuide, accessGuide)
                else view.show(title, getString(R.string.enable_controls, controlsName), "Enable app access", canSkip = true)
            }
            is HomeView -> {
                if (controlsWait.deadline != 0L && visible.value === this) {
                    main.removeCallbacks(reconnectTimeout)
                    when (controlsWait.advance(SystemClock.uptimeMillis(), connected, controlsEnabled)) {
                        ControlsWait.Result.ENABLE -> return show(Page.ACCESS)
                        ControlsWait.Result.WAIT -> main.postAtTime(reconnectTimeout, controlsWait.deadline)
                        ControlsWait.Result.READY -> requestVoicePermissions()
                        ControlsWait.Result.TIMEOUT -> {
                            pendingStart = false
                            message = getString(R.string.controls_timeout)
                        }
                        ControlsWait.Result.IDLE -> Unit
                    }
                }
                if (!widgetStart && !live && !pendingStart && message.isEmpty() && visible.value === this) {
                    offerWidget = offerWidget || StartWidget.takeOffer(this, setup)
                }
                val metrics = GeminiRuntime.scheduler(this).snapshot()
                val keyBadge = when {
                    live -> message
                    controlsWait.deadline != 0L -> getString(R.string.controls_wait)
                    message.isNotEmpty() -> message
                    else -> "Gemini ready · ${metrics.activeConnections} key(s) · ${GeminiRuntime.preferences(this).agentModel}"
                }
                view.show(live, pendingStart, keyBadge, if (offerWidget) ::addWidget else null)
            }
        }
    }

    private fun showAccessGuide() {
        accessStep = AccessStep.GUIDE
        refresh()
    }

    private fun openAppInfo() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            accessStep = AccessStep.RETRY
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Touch and hold Joyride, then tap App info.", Toast.LENGTH_LONG).show()
        }
    }

    private fun enableAccess() {
        if (controlsEnabled) return finishSetup()
        try {
            startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .putExtra(":settings:fragment_args_key", controls.flattenToString())
            )
            accessStep = AccessStep.GUIDE
            val hint = if (accessGuide == AccessGuide.ANDROID) R.string.controls_hint else R.string.galaxy_hint
            Toast.makeText(this, getString(hint, getString(R.string.controls_name)), Toast.LENGTH_LONG).show()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Open Accessibility in Android Settings.", Toast.LENGTH_LONG).show()
        }
    }

    private fun skip() {
        pendingStart = false
        finishSetup()
    }

    private fun finishSetup() {
        accessStep = AccessStep.INTRO
        setup.edit().putBoolean("finished", true).apply()
        val resumeStart = pendingStart
        val task = pendingTask
        pendingStart = false
        pendingTask = ""
        show(Page.HOME)
        if (resumeStart) startVoice(task)
    }

    private fun addWidget() {
        offerWidget = false
        refresh()
        if (!StartWidget.requestPin(this, setup)) {
            dialog = AlertDialog.Builder(this).setTitle(R.string.add_widget).setMessage(R.string.manual_widget)
                .setPositiveButton(android.R.string.ok, null).show()
        }
    }

    private fun addTile() {
        val manager = getSystemService(StatusBarManager::class.java)
        if (manager == null) {
            Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            return
        }
        manager.requestAddTileService(
            ComponentName(this, StartTile::class.java),
            getString(R.string.app_name),
            Icon.createWithResource(this, R.drawable.notification_cursor),
            mainExecutor
        ) { result ->
            when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> Unit
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                    Toast.makeText(this, R.string.tile_already_added, Toast.LENGTH_SHORT).show()
                else -> Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showTypeTaskDialog() {
        val input = EditText(this).apply {
            hint = "e.g. Open Settings and check battery level"
            minLines = 2
        }
        dialog = AlertDialog.Builder(this)
            .setTitle("Run Gemini Task")
            .setView(input)
            .setPositiveButton("Run") { _, _ ->
                val task = input.text.toString().trim()
                if (task.isEmpty()) return@setPositiveButton
                val session = SkydiveForeground.active
                if (session != null) session.submitInstruction(task)
                else startVoice(task)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun options(anchor: View) {
        if (pendingStart || popup != null) return
        val options = PopupMenu(this, anchor, Gravity.END, 0, R.style.InstantPopupMenu)
        val session = SkydiveForeground.active
        if (session != null) {
            val currentMuted = session.muted
            if (currentMuted != null) {
                options.menu.add(if (currentMuted) R.string.unmute_microphone else R.string.mute_microphone)
                    .setOnMenuItemClickListener {
                        session.setMicrophoneMuted(!currentMuted)
                        true
                    }
            }
            options.menu.add(R.string.gemini_type_task).setOnMenuItemClickListener {
                showTypeTaskDialog()
                true
            }
            options.menu.add(R.string.gemini_settings_title).setOnMenuItemClickListener {
                startActivity(Intent(this, GeminiSettingsActivity::class.java))
                true
            }
            options.setOnDismissListener { popup = null }
            popup = options
            return options.show()
        }
        options.menu.add(R.string.gemini_type_task).setOnMenuItemClickListener {
            showTypeTaskDialog()
            true
        }
        options.menu.add(R.string.gemini_settings_title).setOnMenuItemClickListener {
            startActivity(Intent(this, GeminiSettingsActivity::class.java))
            true
        }
        options.menu.add(R.string.add_widget).setOnMenuItemClickListener {
            addWidget()
            true
        }
        options.menu.add(R.string.add_tile).setOnMenuItemClickListener {
            addTile()
            true
        }
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            options.menu.add(R.string.replay_setup).setOnMenuItemClickListener {
                unwrapped = false
                show(Page.WELCOME)
                true
            }
        }
        options.menu.add(R.string.sign_out).setOnMenuItemClickListener {
            keyStore.clearAll()
            setup.edit().remove("finished").apply()
            message = ""
            show(Page.GEMINI_SETUP)
            true
        }
        options.setOnDismissListener { popup = null }
        popup = options
        options.show()
    }

    private fun startVoice(task: String) {
        if (page != Page.HOME || live || pendingStart) return
        offerWidget = false
        message = ""
        if (!keyStore.hasUsableKey) return show(Page.GEMINI_SETUP)
        pendingTask = task
        pendingStart = true
        controlsWait.begin(SystemClock.uptimeMillis())
        refresh()
    }

    private fun requestVoicePermissions() {
        if (pendingTask.isEmpty() &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE)
        } else share()
    }

    private fun share() {
        val manager = getSystemService(MediaProjectionManager::class.java)!!
        val prompt = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        startActivityForResult(prompt, SCREEN)
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        if (code != MICROPHONE || !pendingStart) return
        if (grants.firstOrNull() == PackageManager.PERMISSION_GRANTED) share()
        else {
            pendingStart = false
            message = "Allow microphone access to start a voice session."
            refresh()
        }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code != SCREEN || !pendingStart) return
        val task = pendingTask
        pendingStart = false
        pendingTask = ""
        if (result == RESULT_OK && data != null && keyStore.hasUsableKey && !live) {
            if (!connected) message = getString(R.string.controls_timeout)
            else startForegroundService(
                Intent(this, SkydiveForeground::class.java)
                    .putExtra("projection", data)
                    .putExtra("task", task)
            )
        }
        refresh()
    }

    private fun isWidgetStart(source: Intent) = source.component?.className == "$packageName.WidgetStart" &&
        source.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        widgetStart = isWidgetStart(intent)
    }

    override fun onResume() {
        super.onResume()
        visible.value = this
        refresh()
        if (widgetStart) {
            widgetStart = false
            if (page == Page.HOME && !live && !pendingStart) {
                dialog?.dismiss()
                startVoice("")
            }
        }
    }

    override fun onPause() {
        main.removeCallbacks(reconnectTimeout)
        popup?.dismiss()
        offerWidget = false
        visible.compareAndSet(this, null)
        super.onPause()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    companion object {
        internal fun isServiceEnabled(resolver: ContentResolver, service: ComponentName): Boolean {
            val enabled = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            return enabled?.split(':')?.any { ComponentName.unflattenFromString(it) == service } == true
        }

        private const val MICROPHONE = 1
        private const val SCREEN = 2
        private val visible = MutableStateFlow<MainActivity?>(null)
        private var message = ""

        fun update(text: String? = null) {
            if (text != null) message = text
            visible.value?.refresh()
        }

        /** Request explicit user confirmation for sensitive actions when activity is reachable. */
        suspend fun awaitUserConfirmation(summary: String): Boolean {
            val activity = withTimeoutOrNull(15_000L) { visible.filterNotNull().first() } ?: return false
            return suspendCancellableCoroutine { cont ->
                activity.runOnUiThread {
                    val d = AlertDialog.Builder(activity)
                        .setTitle("Confirm Action")
                        .setMessage(summary)
                        .setPositiveButton("Allow") { _, _ ->
                            if (cont.isActive) cont.resumeWith(Result.success(true))
                        }
                        .setNegativeButton("Deny") { _, _ ->
                            if (cont.isActive) cont.resumeWith(Result.success(false))
                        }
                        .setOnCancelListener {
                            if (cont.isActive) cont.resumeWith(Result.success(false))
                        }
                        .show()
                    cont.invokeOnCancellation { activity.runOnUiThread { d.dismiss() } }
                }
            }
        }
    }
}
