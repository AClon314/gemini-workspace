package com.geminiworkspace.pioverlay.service

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Minimal event-driven foreground detector.
 * Requests ONLY TYPE_WINDOW_STATE_CHANGED and canRetrieveWindowContent=false so it never
 * inspects screen text or PII—strictly tracks whether the Gemini APK is in the foreground.
 */
class GeminiFocusAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        _isServiceConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return
        // Ignore system UI transient overlays (status bar, IME, our own overlay)
        if (pkg == packageName || pkg == "com.android.systemui" || pkg.contains("inputmethod")) {
            return
        }
        _foregroundPackage.value = pkg
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        _isServiceConnected.value = false
        super.onDestroy()
    }

    companion object {
        const val GEMINI_PACKAGE = "com.google.android.apps.bard"
        const val GOOGLE_APP_PACKAGE = "com.google.android.googlequicksearchbox"

        private val _isServiceConnected = MutableStateFlow(false)
        val isServiceConnected: StateFlow<Boolean> = _isServiceConnected.asStateFlow()

        private val _foregroundPackage = MutableStateFlow<String?>(null)
        val foregroundPackage: StateFlow<String?> = _foregroundPackage.asStateFlow()

        fun isTargetGeminiPackage(pkg: String?, includeGoogleApp: Boolean): Boolean {
            if (pkg == null) return false
            if (pkg == GEMINI_PACKAGE) return true
            return includeGoogleApp && pkg == GOOGLE_APP_PACKAGE
        }
    }
}
