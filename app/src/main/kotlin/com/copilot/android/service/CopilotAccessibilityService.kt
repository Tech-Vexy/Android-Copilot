package com.copilot.android.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.copilot.android.core.context.DeviceContextProvider
import com.copilot.android.core.context.DeviceContextSnapshot
import com.copilot.android.core.security.SensitiveAppGuard
import dagger.hilt.android.AndroidEntryPoint
import timber.log.Timber
import javax.inject.Inject

/**
 * Accessibility Service that:
 *  1. Reads foreground app identity and visible screen text into [DeviceContextProvider]
 *  2. Provides [performClick], [performScroll], [typeText] action APIs for the Device Action Agent
 *  3. Exposes [takeScreenshotCompat] for the Content Agent's image description tool (API 30+)
 *
 * Companion object acts as a singleton handle so the rest of the app can call its APIs
 * without needing a bound-service connection.
 */
@AndroidEntryPoint
class CopilotAccessibilityService : AccessibilityService() {

    @Inject
    lateinit var contextProvider: DeviceContextProvider

    // -----------------------------------------------------------------------
    // Lifecycle
    // -----------------------------------------------------------------------

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceInfo = serviceInfo.apply {
            eventTypes = AccessibilityEvent.TYPES_ALL_MASK
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_REQUEST_ENHANCED_WEB_ACCESSIBILITY or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            notificationTimeout = 100L
        }
        instance = this
        Timber.i("CopilotAccessibilityService connected")
    }

    override fun onInterrupt() {
        Timber.w("CopilotAccessibilityService interrupted")
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
    }

    // -----------------------------------------------------------------------
    // Event handling — push updates into DeviceContextProvider
    // -----------------------------------------------------------------------

    @Volatile
    private var lastContentUpdateAtMs = 0L

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        val packageName = event.packageName?.toString() ?: return
        if (packageName == applicationContext.packageName) return // ignore our own UI

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                lastContentUpdateAtMs = System.currentTimeMillis()
                updateContext(packageName)
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                val now = System.currentTimeMillis()
                if (now - lastContentUpdateAtMs < CONTENT_THROTTLE_MS) return
                lastContentUpdateAtMs = now
                updateContext(packageName)
            }
        }
    }

    private fun updateContext(packageName: String) {
        val appLabel = try {
            val pm = applicationContext.packageManager
            pm.getApplicationInfo(packageName, 0).loadLabel(pm).toString()
        } catch (e: Exception) { packageName }

        contextProvider.updateForegroundApp(
            DeviceContextSnapshot.ForegroundApp(
                packageName = packageName,
                activityName = null,
                appLabel = appLabel,
            )
        )

        val shieldDecision = SensitiveAppGuard.evaluate(packageName)
        if (shieldDecision.isBlocked) {
            contextProvider.updatePrivacyShield(
                DeviceContextSnapshot.PrivacyShield(
                    active = true,
                    packageName = packageName,
                    appLabel = appLabel,
                    reason = shieldDecision.reason,
                )
            )
            contextProvider.updateScreenText(null)
            Timber.i("Privacy shield active for %s", packageName)
            return
        }

        contextProvider.updatePrivacyShield(
            DeviceContextSnapshot.PrivacyShield(active = false)
        )

        val rootNode = rootInActiveWindow
        if (rootNode == null) {
            contextProvider.updateScreenText(null)
            return
        }
        val texts = mutableListOf<String>()
        collectText(rootNode, texts, 0, maxDepth = 8)
        contextProvider.updateScreenText(
            DeviceContextSnapshot.ScreenText(
                nodeCount = texts.size,
                visibleText = texts,
                maxDepth = 8,
            )
        )
        rootNode.recycle()
    }

    private fun collectText(
        node: AccessibilityNodeInfo?,
        result: MutableList<String>,
        depth: Int,
        maxDepth: Int,
    ) {
        node ?: return
        if (depth > maxDepth || result.size >= 80) return
        val text = node.text?.toString()
        val desc = node.contentDescription?.toString()
        listOfNotNull(text, desc).forEach { t ->
            if (t.isNotBlank() && !result.contains(t)) result.add(t)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try {
                collectText(child, result, depth + 1, maxDepth)
            } finally {
                child.recycle()
            }
        }
    }

    // -----------------------------------------------------------------------
    // Action APIs — called by DeviceActionAgent tools
    // -----------------------------------------------------------------------

    private fun isShieldedNow(): Boolean {
        val packageName = contextProvider.snapshot.value.foregroundApp?.packageName
        return SensitiveAppGuard.isProtected(packageName)
    }

    fun performGlobal(action: Int): Boolean {
        if (isShieldedNow()) {
            Timber.w("Global action blocked by privacy shield")
            return false
        }
        return try {
            performGlobalAction(action)
        } catch (e: Exception) {
            Timber.e(e, "performGlobalAction $action failed")
            false
        }
    }

    fun clickNodeWithText(text: String): Boolean {
        if (isShieldedNow()) return false
        val root = rootInActiveWindow ?: return false
        return try {
            val nodes = root.findAccessibilityNodeInfosByText(text)
            val clickable = nodes?.firstOrNull {
                it.isClickable || it.parent?.isClickable == true
            }
            clickable?.let {
                (it.takeIf { n -> n.isClickable } ?: it.parent)
                    .performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } == true
        } catch (e: Exception) {
            Timber.e(e, "clickNodeWithText failed")
            false
        } finally {
            root.recycle()
        }
    }

    fun typeText(text: String): Boolean {
        if (isShieldedNow()) return false
        val root = rootInActiveWindow ?: return false
        return try {
            val focusedNode = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            val args = android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            focusedNode?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) == true
        } catch (e: Exception) {
            Timber.e(e, "typeText failed")
            false
        } finally {
            root.recycle()
        }
    }

    /** Takes a screenshot and returns it as a Bitmap. Requires API 30+. */
    fun takeScreenshotCompat(callback: (Bitmap?) -> Unit) {
        val foregroundPackage = contextProvider.snapshot.value.foregroundApp?.packageName
        if (SensitiveAppGuard.isProtected(foregroundPackage)) {
            Timber.w("Screenshot blocked by privacy shield for %s", foregroundPackage)
            callback(null)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                applicationContext.mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        callback(Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, null))
                        screenshot.hardwareBuffer.close()
                    }

                    override fun onFailure(errorCode: Int) {
                        Timber.w("Screenshot failed errorCode=%d", errorCode)
                        callback(null)
                    }
                }
            )
        } else {
            callback(null)
        }
    }

    // -----------------------------------------------------------------------
    // Singleton access
    // -----------------------------------------------------------------------

    companion object {
        private const val CONTENT_THROTTLE_MS = 200L

        @Volatile
        var instance: CopilotAccessibilityService? = null
            private set

        val isConnected: Boolean get() = instance != null
    }
}
