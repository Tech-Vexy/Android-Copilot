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
import com.copilot.android.core.security.AdvancedProtectionPolicy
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
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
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

        if (AdvancedProtectionPolicy.automationUnavailableMessage(applicationContext) != null) {
            contextProvider.updateScreenText(null)
            return
        }

        val rootNode = rootInActiveWindow
        if (rootNode == null) {
            contextProvider.updateScreenText(null)
            return
        }
        val texts = linkedSetOf<String>()
        try {
            collectText(rootNode, texts, 0, maxDepth = MAX_CONTENT_DEPTH)
        } finally {
            rootNode.recycle()
        }
        val textList = texts.toList()
        contextProvider.updateScreenText(
            DeviceContextSnapshot.ScreenText(
                nodeCount = textList.size,
                visibleText = SensitiveAppGuard.redactScreenLines(textList),
                maxDepth = MAX_CONTENT_DEPTH,
            )
        )
    }

    private fun collectText(
        node: AccessibilityNodeInfo?,
        result: MutableSet<String>,
        depth: Int,
        maxDepth: Int,
    ) {
        node ?: return
        if (depth > maxDepth || result.size >= 80) return
        // Password fields are excluded entirely — their content must never
        // reach the prompt pipeline.
        if (node.isPassword) return
        val text = node.text?.toString()
        val desc = node.contentDescription?.toString()
        listOfNotNull(text, desc).forEach { t ->
            if (t.isNotBlank()) result.add(t)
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
        if (isShieldedNow() || isAdvancedProtectionRestricted()) {
            Timber.w("Global action blocked by screen-access policy")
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
        return clickNode(text = text)
    }

    fun clickNode(
        text: String? = null,
        contentDescription: String? = null,
        viewId: String? = null,
    ): Boolean {
        if (isShieldedNow() || isAdvancedProtectionRestricted()) return false
        if (listOf(text, contentDescription, viewId).all { it.isNullOrBlank() }) return false
        val root = rootInActiveWindow ?: return false
        return try {
            clickMatchingNode(root, text, contentDescription, viewId, 0)
        } catch (e: Exception) {
            Timber.e(e, "clickNode failed")
            false
        } finally {
            root.recycle()
        }
    }

    private fun clickMatchingNode(
        node: AccessibilityNodeInfo,
        text: String?,
        contentDescription: String?,
        viewId: String?,
        depth: Int,
    ): Boolean {
        if (depth > MAX_NODE_SEARCH_DEPTH) return false

        val matches = (!text.isNullOrBlank() && node.text?.contains(text, ignoreCase = true) == true) ||
            (!contentDescription.isNullOrBlank() &&
                node.contentDescription?.contains(contentDescription, ignoreCase = true) == true) ||
            (!viewId.isNullOrBlank() && node.viewIdResourceName == viewId)
        if (matches && clickNodeOrClickableAncestor(node)) return true

        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            try {
                if (clickMatchingNode(child, text, contentDescription, viewId, depth + 1)) return true
            } finally {
                child.recycle()
            }
        }
        return false
    }

    private fun clickNodeOrClickableAncestor(node: AccessibilityNodeInfo): Boolean {
        var current = node
        var ownsCurrent = false
        repeat(MAX_CLICK_ANCESTOR_DEPTH) {
            if (current.isClickable) {
                val clicked = try {
                    current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                } finally {
                    if (ownsCurrent) current.recycle()
                }
                return clicked
            }

            val parent = current.parent
            if (ownsCurrent) current.recycle()
            current = parent ?: return false
            ownsCurrent = true
        }
        if (ownsCurrent) current.recycle()
        return false
    }

    fun typeText(text: String): Boolean {
        if (isShieldedNow() || isAdvancedProtectionRestricted()) return false
        if (isPasswordFieldFocused()) {
            Timber.w("typeText blocked — focused field is a password input")
            return false
        }
        val root = rootInActiveWindow ?: return false
        return try {
            val focusedNode = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
            try {
                if (focusedNode.isPassword) {
                    Timber.w("typeText blocked — focused field is a password input")
                    return false
                }
                val args = android.os.Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                focusedNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            } finally {
                focusedNode.recycle()
            }
        } catch (e: Exception) {
            Timber.e(e, "typeText failed")
            false
        } finally {
            root.recycle()
        }
    }

    /** True when the currently focused input field is a password field. */
    fun isPasswordFieldFocused(): Boolean {
        val root = rootInActiveWindow ?: return false
        return try {
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            try {
                focused?.isPassword == true
            } finally {
                focused?.recycle()
            }
        } catch (e: Exception) {
            Timber.w(e, "isPasswordFieldFocused failed")
            false
        } finally {
            root.recycle()
        }
    }

    // -----------------------------------------------------------------------
    // Screen node tree — structured UI inspection for the agent
    // -----------------------------------------------------------------------

    /** One interactive/labelled node from the active window's accessibility tree. */
    data class ScreenNode(
        val index: Int,
        val text: String?,
        val contentDescription: String?,
        val className: String?,
        val viewId: String?,
        val clickable: Boolean,
        val editable: Boolean,
        val bounds: String?,
    )

    /**
     * Returns a bounded, flattened list of meaningful nodes in the active
     * window. Callers are responsible for privacy-shield/policy checks.
     */
    fun getScreenNodes(maxNodes: Int = MAX_SCREEN_NODES): List<ScreenNode> {
        val root = rootInActiveWindow ?: return emptyList()
        val out = mutableListOf<ScreenNode>()
        return try {
            collectNodes(root, out, maxNodes, 0)
            out
        } finally {
            root.recycle()
        }
    }

    private fun collectNodes(
        node: AccessibilityNodeInfo,
        out: MutableList<ScreenNode>,
        maxNodes: Int,
        depth: Int,
    ) {
        if (out.size >= maxNodes || depth > MAX_CONTENT_DEPTH) return
        // Password subtrees are excluded — credentials must not reach the agent.
        if (node.isPassword) return

        val text = node.text?.toString()?.take(NODE_TEXT_LIMIT)
            ?.let(SensitiveAppGuard::redactForDisplay)
        val desc = node.contentDescription?.toString()?.take(NODE_TEXT_LIMIT)
            ?.let(SensitiveAppGuard::redactForDisplay)
        val isInteresting = !text.isNullOrBlank() ||
            !desc.isNullOrBlank() ||
            node.isClickable ||
            node.isEditable ||
            node.isScrollable

        if (isInteresting) {
            val rect = android.graphics.Rect()
            node.getBoundsInScreen(rect)
            out += ScreenNode(
                index = out.size,
                text = text?.takeIf { it.isNotBlank() },
                contentDescription = desc?.takeIf { it.isNotBlank() },
                className = node.className?.toString()?.substringAfterLast('.'),
                viewId = node.viewIdResourceName,
                clickable = node.isClickable,
                editable = node.isEditable,
                bounds = "${rect.left},${rect.top}-${rect.right},${rect.bottom}",
            )
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try {
                collectNodes(child, out, maxNodes, depth + 1)
            } finally {
                child.recycle()
            }
        }
    }

    /** Takes a screenshot and returns it as a Bitmap. Requires API 30+. */
    fun takeScreenshotCompat(callback: (Bitmap?) -> Unit) {
        val foregroundPackage = contextProvider.snapshot.value.foregroundApp?.packageName
        if (SensitiveAppGuard.isProtected(foregroundPackage) || isAdvancedProtectionRestricted()) {
            Timber.w("Screenshot blocked by screen-access policy for %s", foregroundPackage)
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

    private fun isAdvancedProtectionRestricted(): Boolean =
        AdvancedProtectionPolicy.automationUnavailableMessage(applicationContext) != null

    // -----------------------------------------------------------------------
    // Singleton access
    // -----------------------------------------------------------------------

    companion object {
        private const val CONTENT_THROTTLE_MS = 200L
        private const val MAX_NODE_SEARCH_DEPTH = 30
        private const val MAX_CLICK_ANCESTOR_DEPTH = 10
        private const val MAX_SCREEN_NODES = 60
        private const val NODE_TEXT_LIMIT = 80
        /**
         * Maximum depth for screen-text collection and node inspection.
         * Modern apps (especially those using Jetpack Compose) can have deep view
         * hierarchies. 12 gives good coverage without excessive recursion overhead.
         */
        private const val MAX_CONTENT_DEPTH = 12

        @Volatile
        var instance: CopilotAccessibilityService? = null
            private set

        val isConnected: Boolean get() = instance != null
    }
}
