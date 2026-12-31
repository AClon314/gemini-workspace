package com.geminiworkspace.pioverlay.service

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import com.geminiworkspace.pioverlay.data.ActivityStreamClient
import com.geminiworkspace.pioverlay.data.ConfigStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Core AccessibilityService for the no-root, no-repack pseudo-overlay architecture:
 * - Tracks Gemini APK foreground state & scrollable container / anchor node bounds.
 * - Directly hosts a TYPE_ACCESSIBILITY_OVERLAY window (no SYSTEM_ALERT_WINDOW needed).
 * - Clips to parentRect viewport and fades during fast flings to avoid rubber-band lag.
 */
class GeminiFocusAccessibilityService : AccessibilityService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var configStore: ConfigStore
    private lateinit var streamClient: ActivityStreamClient
    private lateinit var overlayController: OverlayController
    private val nodeTracker = GeminiNodeTracker()

    private var overlayManuallyDisabled = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        configStore = ConfigStore(this)
        streamClient = ActivityStreamClient(serviceScope)
        overlayController = OverlayController(
            context = this,
            useAccessibilityOverlay = true,
            onRequestStop = {
                overlayManuallyDisabled = true
                overlayController.setVisible(false)
            },
        )

        _isServiceConnected.value = true
        instance = this
        reloadConfigAndReconnect()

        serviceScope.launch {
            streamClient.state.collect { uiState ->
                overlayController.render(uiState)
            }
        }
    }

    fun reloadConfigAndReconnect() {
        if (!::configStore.isInitialized) return
        overlayManuallyDisabled = false
        val cfg = configStore.load()
        streamClient.start(cfg)
        val isGemini = isTargetGeminiPackage(_foregroundPackage.value, cfg.includeGoogleApp)
        overlayController.setVisible(!cfg.onlyOverGemini || isGemini)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !::configStore.isInitialized) return
        val pkg = event.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return
        if (pkg == packageName || pkg == "com.android.systemui" || pkg.contains("inputmethod")) {
            return
        }

        val cfg = configStore.load()
        val isTarget = isTargetGeminiPackage(pkg, cfg.includeGoogleApp)

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val prevPkg = _foregroundPackage.value
            _foregroundPackage.value = pkg
            if (prevPkg != pkg) {
                nodeTracker.clearCache()
                if (isTarget) {
                    overlayManuallyDisabled = false
                }
            }
            val shouldShow = !overlayManuallyDisabled && (!cfg.onlyOverGemini || isTarget)
            overlayController.setVisible(shouldShow)
            if (shouldShow && isTarget) {
                val anchor = nodeTracker.refreshFromRoot(rootInActiveWindow, pkg, forceScan = true)
                _lastNodeDebug.value = anchor.debugInfo
                overlayController.updateViewportAnchor(anchor)
            }
            return
        }

        if (!isTarget || overlayManuallyDisabled) return

        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                val anchor = nodeTracker.onScrollEvent(rootInActiveWindow, pkg)
                _lastNodeDebug.value = anchor.debugInfo
                overlayController.updateViewportAnchor(anchor)
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                val anchor = nodeTracker.refreshFromRoot(rootInActiveWindow, pkg, forceScan = false)
                _lastNodeDebug.value = anchor.debugInfo
                overlayController.updateViewportAnchor(anchor)
            }
        }
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        _isServiceConnected.value = false
        nodeTracker.clearCache()
        if (::streamClient.isInitialized) streamClient.stop()
        if (::overlayController.isInitialized) overlayController.destroy()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val GEMINI_PACKAGE = "com.google.android.apps.bard"
        const val GOOGLE_APP_PACKAGE = "com.google.android.googlequicksearchbox"

        @Volatile
        private var instance: GeminiFocusAccessibilityService? = null

        private val _isServiceConnected = MutableStateFlow(false)
        val isServiceConnected: StateFlow<Boolean> = _isServiceConnected.asStateFlow()

        private val _foregroundPackage = MutableStateFlow<String?>(null)
        val foregroundPackage: StateFlow<String?> = _foregroundPackage.asStateFlow()

        private val _lastNodeDebug = MutableStateFlow("Open Gemini APK after enabling Accessibility to probe DOM nodes.")
        val lastNodeDebug: StateFlow<String> = _lastNodeDebug.asStateFlow()

        fun notifyConfigChanged() {
            instance?.reloadConfigAndReconnect()
        }

        fun isTargetGeminiPackage(pkg: String?, includeGoogleApp: Boolean): Boolean {
            if (pkg == null) return false
            if (pkg == GEMINI_PACKAGE) return true
            return includeGoogleApp && pkg == GOOGLE_APP_PACKAGE
        }
    }
}
