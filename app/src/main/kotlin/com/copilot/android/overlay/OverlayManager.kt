package com.copilot.android.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.compositionContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.copilot.android.agent.orchestrator.AgentRunner
import com.copilot.android.core.tts.TtsManager
import com.copilot.android.data.prefs.CopilotPreferences
import com.copilot.android.ui.theme.AndroidCopilotTheme
import com.copilot.android.overlay.ui.OverlayRoot
import com.copilot.android.overlay.ui.OverlayViewModel
import com.copilot.android.voice.VoiceInputManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

/**
 * Manages the floating Compose overlay window using [WindowManager].
 * Handles:
 *  - Lifecycle plumbing for Compose inside a Service
 *  - Drag gesture on the collapsed FAB (disabled when the user locks position)
 *  - Expand/collapse transitions
 *  - Idle timeout auto-collapse
 *
 * [attach] is idempotent: [hide] removes the window but keeps the lifecycle
 * alive so a later [show] can re-attach without re-creating the
 * [LifecycleRegistry] (which would crash on a second ON_CREATE).
 */
@Singleton
class OverlayManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferences: CopilotPreferences,
    private val agentRunner: AgentRunner,
    private val voiceInputManager: VoiceInputManager,
    private val ttsManager: TtsManager,
) : LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {

    // -----------------------------------------------------------------------
    // Lifecycle plumbing (Compose requires a LifecycleOwner)
    // -----------------------------------------------------------------------

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    private var lifecycleStarted = false

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val viewModelStore = ViewModelStore()
    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    private val overlayViewModelFactory = object : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            create(modelClass, CreationExtras.Empty)

        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
            OverlayViewModel(agentRunner, voiceInputManager, ttsManager, preferences) as T
    }

    // -----------------------------------------------------------------------
    // Window state
    // -----------------------------------------------------------------------

    private val windowManager = context.getSystemService(WindowManager::class.java)
    private var composeView: ComposeView? = null
    private var isAttached = false
    private var compositionScope: CoroutineScope? = null

    private val params: WindowManager.LayoutParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_SECURE,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.BOTTOM or Gravity.END
        // 16dp side margin — matches the bottom sheet's 32dp total inset so
        // the expanded sheet sits symmetrically on any density.
        x = (16 * context.resources.displayMetrics.density).roundToInt()
        y = 200
    }

    // Set from preferences; when true the bubble cannot be dragged.
    @Volatile
    private var dragLocked = false

    init {
        // The manager is a singleton — one collector for the process lifetime.
        CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            preferences.isOverlayLocked.collect { dragLocked = it }
        }
    }

    // -----------------------------------------------------------------------
    // Public API
    // -----------------------------------------------------------------------

    fun attach(windowToken: IBinder? = null) {
        if (isAttached) return
        if (!Settings.canDrawOverlays(context)) {
            Timber.w("Cannot attach overlay: SYSTEM_ALERT_WINDOW permission not granted")
            return
        }

        if (!lifecycleStarted) {
            savedStateRegistryController.performAttach()
            savedStateRegistryController.performRestore(null)
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            lifecycleStarted = true
        }

        // Cancel any previous composition scope before starting a new one
        compositionScope?.cancel()
        val scope = CoroutineScope(AndroidUiDispatcher.Main + SupervisorJob())
        compositionScope = scope

        val view = ComposeView(context).also { composeView = it }
        view.setViewTreeLifecycleOwner(this)
        view.setViewTreeViewModelStoreOwner(this)
        view.setViewTreeSavedStateRegistryOwner(this)

        val recomposer = Recomposer(scope.coroutineContext)
        view.compositionContext = recomposer
        scope.launch { recomposer.runRecomposeAndApplyChanges() }

        val overlayViewModel = ViewModelProvider(viewModelStore, overlayViewModelFactory)
            .get(OverlayViewModel::class.java)

        view.setContent {
            val themeMode by preferences.theme.collectAsState(initial = "system")
            AndroidCopilotTheme(themeMode = themeMode) {
                OverlayRoot(
                    onDrag = { dx, dy -> moveOverlay(dx, dy) },
                    onExpandedChanged = { expanded -> updateFocusability(expanded) },
                    viewModel = overlayViewModel,
                )
            }
        }

        view.setOnTouchListener { _, event ->
            handleDragTouch(event)
            false
        }

        try {
            windowManager.addView(view, params)
            isAttached = true
            Timber.i("Overlay attached")
        } catch (e: Exception) {
            Timber.e(e, "Failed to attach overlay window")
            compositionScope?.cancel()
            compositionScope = null
            composeView = null
        }
    }

    /**
     * Toggles focusability so the expanded chat panel can receive soft keyboard input
     * while the collapsed FAB lets touches and keys pass through to underlying apps.
     */
    private fun updateFocusability(expanded: Boolean) {
        if (expanded) {
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            @Suppress("DEPRECATION")
            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            // Glassmorphism: blur whatever is behind the panel (Android 12+).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                params.flags = params.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
                params.blurBehindRadius = BLUR_BEHIND_RADIUS
            }
        } else {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL.inv()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                params.flags = params.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
            }
        }
        composeView?.let { view ->
            if (isAttached) {
                runCatching { windowManager.updateViewLayout(view, params) }
                    .onFailure { Timber.w(it, "Failed to update overlay focusability") }
            }
        }
    }

    /** Full teardown — used when the service is destroyed. */
    fun detach() {
        removeView()
        compositionScope?.cancel()
        compositionScope = null
        Timber.i("Overlay detached")
    }

    fun show() {
        if (!isAttached) attach()
    }

    /** Removes the window to free GPU but keeps lifecycle state for re-attach. */
    fun hide() {
        removeView()
        compositionScope?.cancel()
        compositionScope = null
    }

    // -----------------------------------------------------------------------
    // Internals
    // -----------------------------------------------------------------------

    private fun removeView() {
        val view = composeView ?: return
        try {
            view.disposeComposition()
        } catch (e: Exception) {
            Timber.w(e, "disposeComposition failed")
        }
        if (isAttached) {
            try {
                windowManager.removeView(view)
            } catch (e: Exception) {
                Timber.w(e, "removeView failed")
            }
            isAttached = false
        }
        composeView = null
    }

    // -----------------------------------------------------------------------
    // Drag handling
    // -----------------------------------------------------------------------

    private var dragStartX = 0f
    private var dragStartY = 0f
    private var initialParamX = 0
    private var initialParamY = 0

    private fun handleDragTouch(event: MotionEvent) {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                dragStartX = event.rawX
                dragStartY = event.rawY
                initialParamX = params.x
                initialParamY = params.y
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragLocked) return
                val dx = event.rawX - dragStartX
                val dy = event.rawY - dragStartY
                clampPosition(
                    (initialParamX - dx).roundToInt(),
                    (initialParamY - dy).roundToInt(),
                )
                composeView?.let { if (isAttached) windowManager.updateViewLayout(it, params) }
            }
        }
    }

    private fun moveOverlay(dx: Float, dy: Float) {
        if (dragLocked) return
        clampPosition(
            (params.x - dx).roundToInt(),
            (params.y - dy).roundToInt(),
        )
        composeView?.let {
            if (isAttached) windowManager.updateViewLayout(it, params)
        }
    }

    private fun clampPosition(targetX: Int, targetY: Int) {
        val metrics = context.resources.displayMetrics
        val maxX = (metrics.widthPixels - 120).coerceAtLeast(0)
        val maxY = (metrics.heightPixels - 160).coerceAtLeast(0)
        params.x = targetX.coerceIn(0, maxX)
        params.y = targetY.coerceIn(0, maxY)
    }

    private companion object {
        /** Backdrop blur radius for the expanded glass panel (API 31+). */
        const val BLUR_BEHIND_RADIUS = 48
    }
}
