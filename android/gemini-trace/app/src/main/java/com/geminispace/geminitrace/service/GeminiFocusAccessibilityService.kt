package com.geminispace.geminitrace.service

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.geminispace.geminitrace.data.ActivityStreamClient
import com.geminispace.geminitrace.data.CallStatus
import com.geminispace.geminitrace.data.ConfigStore
import com.geminispace.geminitrace.data.I18n
import com.geminispace.geminitrace.data.StreamUiState
import com.geminispace.geminitrace.data.TraceBinding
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
 * - Recognizes Gemini Chat inside `com.google.android.googlequicksearchbox` (Robin MainActivity)
 *   via exact viewId lookup (`assistant_robin_chat_history_list`) so it shows ONLY on Gemini Chat
 *   and never leaks onto Google Search or Settings sub-screens.
 * - Directly hosts a TYPE_ACCESSIBILITY_OVERLAY window (no SYSTEM_ALERT_WINDOW needed).
 * - Clips to safeViewportRect (between Gemini TopBar and Bottom Composer) and fades during flings.
 */
class GeminiFocusAccessibilityService : AccessibilityService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var configStore: ConfigStore
    private lateinit var streamClient: ActivityStreamClient
    private lateinit var overlayController: OverlayController
    private val nodeTracker = GeminiNodeTracker()

    private var overlayManuallyDisabled = false
    private var notificationShadeOpen = false
    private var lastOrientation = Configuration.ORIENTATION_UNDEFINED
    private var lastNightMode = Configuration.UI_MODE_NIGHT_UNDEFINED
    private val mainHandler = Handler(Looper.getMainLooper())
    private val rotationRefreshRunnable = Runnable {
        if (!::configStore.isInitialized || notificationShadeOpen || overlayManuallyDisabled) return@Runnable
        val cfg = configStore.load()
        val root = rootInActiveWindow
        val pkg = root?.packageName?.toString() ?: _foregroundPackage.value
        if (pkg == "com.android.systemui") {
            overlayController.setVisible(false)
            return@Runnable
        }
        if (isCandidateGeminiPackage(pkg)) {
            nodeTracker.clearCache()
            val geminiRoot = findGeminiRootWindow(pkg ?: GOOGLE_APP_PACKAGE) ?: root
            val anchor = nodeTracker.refreshFromRoot(
                geminiRoot,
                pkg ?: GOOGLE_APP_PACKAGE,
                forceScan = true,
                hasRunningToolCall = hasRunningToolCall(),
            )
            _lastNodeDebug.value = anchor.debugInfo
            val shouldShow = !cfg.onlyOverGemini || anchor.isGeminiChatScreen
            overlayController.setVisible(shouldShow)
            if (shouldShow) {
                overlayController.updateViewportAnchor(anchor)
            }
        }
    }

    private fun hasRunningToolCall(): Boolean {
        return ::streamClient.isInitialized && streamClient.state.value.calls.any { it.status == CallStatus.RUNNING }
    }

    private fun isImePackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return lower.contains("inputmethod") ||
            lower.contains("honeyboard") ||
            lower.contains("keyboard") ||
            lower.contains("fcitx") ||
            lower.contains("trime") ||
            lower.contains("swiftkey") ||
            lower.contains("baidu.input") ||
            lower.contains("sogou") ||
            lower.contains("iflytek") ||
            lower.contains("gboard") ||
            lower.endsWith(".ime")
    }

    private fun findGeminiRootWindow(preferredPkg: String): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        val activePkg = active?.packageName?.toString()
        if (active != null && (activePkg == preferredPkg || isCandidateGeminiPackage(activePkg))) {
            return active
        }
        return try {
            windows?.firstOrNull { win ->
                win.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                    isCandidateGeminiPackage(win.root?.packageName?.toString())
            }?.root
        } catch (_: Exception) {
            null
        }
    }
    private data class ActiveTurnSession(
        val turnHash: String,
        val threadKey: String,
        val threadTitle: String,
        val promptPreview: String,
        val baselineMaxCallId: Long,
        val startedAtMs: Long,
    )

    private var lastAnchor: ViewportAnchor? = null
    private var streamingBaselineMaxCallId: Long = 0L
    private var wasStreaming: Boolean = false
    private var activeTurn: ActiveTurnSession? = null
    private var isInBackgroundOrLocked: Boolean = false
    private var pendingBackgroundEndReason: String = "left_gemini"
    private val submittedCallBindings = HashSet<Long>()

    private val foregroundEndDebounceRunnable = Runnable {
        val current = activeTurn ?: return@Runnable
        if (isInBackgroundOrLocked) return@Runnable
        if (hasRunningToolCall()) return@Runnable
        val anchor = lastAnchor
        if (anchor != null && anchor.isGeminiChatScreen && !anchor.domStreaming) {
            endActiveTurn("completed")
        }
    }

    private val backgroundEndGraceRunnable = Runnable {
        if (activeTurn == null) return@Runnable
        if (!isInBackgroundOrLocked) return@Runnable
        if (hasRunningToolCall()) {
            // Still executing a tool in the background; re-check after it completes
            return@Runnable
        }
        endActiveTurn(pendingBackgroundEndReason)
    }

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    onEnterBackgroundOrLock("screen_off")
                }
                Intent.ACTION_USER_PRESENT -> {
                    if (isCandidateGeminiPackage(_foregroundPackage.value)) {
                        isInBackgroundOrLocked = false
                        mainHandler.removeCallbacks(backgroundEndGraceRunnable)
                        mainHandler.removeCallbacks(rotationRefreshRunnable)
                        mainHandler.postDelayed(rotationRefreshRunnable, 220L)
                    }
                }
            }
        }
    }
    private var screenReceiverRegistered = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        configStore = ConfigStore(this)
        I18n.init(this, configStore.load().language)
        streamClient = ActivityStreamClient(serviceScope)
        overlayController = OverlayController(
            context = this,
            onEmergencyKill = { triggerEmergencyKill() },
        )
        com.geminispace.geminitrace.ui.TraceDrawerBridge.onEmergencyKill = { cb ->
            triggerEmergencyKill(cb)
        }

        _isServiceConnected.value = true
        instance = this
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            registerReceiver(screenStateReceiver, filter)
            screenReceiverRegistered = true
        }
        reloadConfigAndReconnect()

        serviceScope.launch {
            streamClient.state.collect { uiState ->
                val runningNow = uiState.calls.any { it.status == CallStatus.RUNNING }
                if (runningNow && lastAnchor?.isGeminiChatScreen == true && lastAnchor?.isStreaming != true && !overlayManuallyDisabled) {
                    val pkg = lastAnchor?.packageName ?: GOOGLE_APP_PACKAGE
                    val root = findGeminiRootWindow(pkg)
                    if (root != null) {
                        val refreshed = nodeTracker.refreshFromRoot(
                            root,
                            pkg,
                            forceScan = true,
                            hasRunningToolCall = true,
                        )
                        onAnchorUpdated(refreshed, configStore.load())
                    }
                }
                if (activeTurn != null) {
                    if (runningNow) {
                        mainHandler.removeCallbacks(foregroundEndDebounceRunnable)
                        mainHandler.removeCallbacks(backgroundEndGraceRunnable)
                    } else if (isInBackgroundOrLocked) {
                        // All background tool calls finished — close turn cleanly after short grace window
                        scheduleBackgroundTurnEnd(pendingBackgroundEndReason, delayMs = 12_000L)
                    } else if (lastAnchor?.isGeminiChatScreen == true && lastAnchor?.domStreaming != true) {
                        scheduleForegroundTurnEnd()
                    }
                }
                maybeBindLiveCalls(uiState)
                overlayController.render(uiState)
            }
        }
    }

    fun triggerEmergencyKill(onDone: ((String) -> Unit)? = null) {
        if (!::configStore.isInitialized || !::streamClient.isInitialized) return
        val cfg = configStore.load()
        streamClient.killAllRunning(cfg) { result ->
            val msg = result.getOrElse { "急停失败: ${it.message ?: "unknown"}" }
            android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
            onDone?.invoke(msg)
        }
    }

    fun reloadConfigAndReconnect() {
        if (!::configStore.isInitialized) return
        overlayManuallyDisabled = false
        val cfg = configStore.load()
        I18n.init(this, cfg.language)
        if (::overlayController.isInitialized) {
            overlayController.setLiveRefreshIntervalMs(cfg.clampedLiveRefreshIntervalMs)
        }
        streamClient.start(cfg)
        val pkg = _foregroundPackage.value ?: rootInActiveWindow?.packageName?.toString()
        if (pkg != null && _foregroundPackage.value == null) {
            _foregroundPackage.value = pkg
        }
        val candidate = isCandidateGeminiPackage(pkg)
        Log.d("GeminiTrace", "reloadConfigAndReconnect: pkg=$pkg candidate=$candidate onlyOverGemini=${cfg.onlyOverGemini}")
        if (!cfg.onlyOverGemini) {
            overlayController.setVisible(true)
        } else if (candidate) {
            val anchor = nodeTracker.refreshFromRoot(rootInActiveWindow, pkg ?: GOOGLE_APP_PACKAGE, forceScan = true)
            _lastNodeDebug.value = anchor.debugInfo
            Log.d("GeminiTrace", "reload anchor: isChat=${anchor.isGeminiChatScreen} ${anchor.debugInfo}")
            val shouldShow = anchor.isGeminiChatScreen
            overlayController.setVisible(shouldShow)
            if (shouldShow) overlayController.updateViewportAnchor(anchor)
        } else {
            overlayController.setVisible(false)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !::configStore.isInitialized) return
        val pkg = event.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return
        if (pkg == packageName || isImePackage(pkg)) {
            return
        }
        val sourceWindowType = try {
            event.source?.window?.type
        } catch (_: Exception) {
            null
        }
        if (sourceWindowType == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
            return
        }
        if (pkg == "com.android.systemui") {
            val activePkg = rootInActiveWindow?.packageName?.toString()
            val cls = event.className?.toString().orEmpty()
            val isShade = activePkg == "com.android.systemui" ||
                cls.contains("NotificationShade", ignoreCase = true) ||
                cls.contains("StatusBar", ignoreCase = true) ||
                cls.contains("QuickSettings", ignoreCase = true)
            if (isShade) {
                notificationShadeOpen = true
                overlayController.setVisible(false)
            }
            return
        }
        if (notificationShadeOpen) {
            val activePkg = rootInActiveWindow?.packageName?.toString()
            if (activePkg == "com.android.systemui") {
                overlayController.setVisible(false)
                return
            }
            notificationShadeOpen = false
        }

        val cfg = configStore.load()
        val isCandidate = isCandidateGeminiPackage(pkg)

        // Gemini posts a completion notification when a response finishes in the background or while locked.
        if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            if (isCandidate && activeTurn != null && !hasRunningToolCall()) {
                handleGeminiNotification(event)
            }
            return
        }

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (!isCandidate) {
                // Ignore transient popups / clipboard / autofill / keyboard overlays while Gemini stays active
                val activeAppPkg = rootInActiveWindow?.packageName?.toString()
                if (isCandidateGeminiPackage(activeAppPkg) || (activeAppPkg != null && isImePackage(activeAppPkg) && findGeminiRootWindow(GOOGLE_APP_PACKAGE) != null)) {
                    return
                }
            }

            val prevPkg = _foregroundPackage.value
            _foregroundPackage.value = pkg
            if (prevPkg != pkg) {
                nodeTracker.clearCache()
                if (isCandidate) {
                    overlayManuallyDisabled = false
                }
            }

            if (overlayManuallyDisabled) {
                overlayController.setVisible(false)
                return
            }

            if (!isCandidate) {
                onEnterBackgroundOrLock("left_gemini")
                overlayController.setVisible(!cfg.onlyOverGemini)
                if (!cfg.onlyOverGemini) overlayController.updateViewportAnchor(null)
                return
            }

            isInBackgroundOrLocked = false
            mainHandler.removeCallbacks(backgroundEndGraceRunnable)

            val root = findGeminiRootWindow(pkg) ?: rootInActiveWindow
            val anchor = nodeTracker.refreshFromRoot(root, pkg, forceScan = true, hasRunningToolCall = hasRunningToolCall())
            onAnchorUpdated(anchor, cfg)
            val shouldShow = !cfg.onlyOverGemini || anchor.isGeminiChatScreen
            // App-switch transitions animate Gemini's window bounds; always re-scan after transition settles
            // so the top-right pill never stays stuck at mid-animation coordinates.
            if (prevPkg != pkg || !shouldShow) {
                mainHandler.removeCallbacks(rotationRefreshRunnable)
                mainHandler.postDelayed(rotationRefreshRunnable, 280L)
                mainHandler.postDelayed(rotationRefreshRunnable, 680L)
            }
            return
        }

        if (!isCandidate || overlayManuallyDisabled) return

        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val clickedTitle = nodeTracker.tryExtractThreadClick(event.source)
                if (clickedTitle != null) {
                    Log.d("GeminiTrace", "Active thread switched via drawer click: $clickedTitle")
                    mainHandler.removeCallbacks(rotationRefreshRunnable)
                    mainHandler.postDelayed(rotationRefreshRunnable, 450L)
                }
            }
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                // Typing in multiline composer fires TYPE_VIEW_SCROLLED on EditText; never treat it as chat fling
                val evtCls = event.className?.toString().orEmpty()
                val srcCls = event.source?.className?.toString().orEmpty()
                if (evtCls.contains("EditText", ignoreCase = true) || srcCls.contains("EditText", ignoreCase = true)) {
                    return
                }
                val root = findGeminiRootWindow(pkg) ?: return
                val anchor = nodeTracker.onScrollEvent(root, pkg, hasRunningToolCall = hasRunningToolCall())
                onAnchorUpdated(anchor, cfg)
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                val root = findGeminiRootWindow(pkg) ?: return
                val anchor = nodeTracker.refreshFromRoot(root, pkg, forceScan = false, hasRunningToolCall = hasRunningToolCall())
                onAnchorUpdated(anchor, cfg)
            }
        }
    }

    private fun onAnchorUpdated(anchor: ViewportAnchor, cfg: com.geminispace.geminitrace.data.GeminiTraceConfig) {
        val runningNow = hasRunningToolCall()
        val turnJustStarted = anchor.isStreaming && !wasStreaming
        if (turnJustStarted) {
            // Snapshot highest call ID before this turn starts so only calls triggered during this turn get bound & shown
            streamingBaselineMaxCallId = streamClient.state.value.calls
                .filter { it.status != CallStatus.RUNNING }
                .maxOfOrNull { it.id } ?: 0L
            overlayController.setStreamingBaselineCallId(streamingBaselineMaxCallId)
        }

        // Start or lock active turn metadata when streaming starts on the latest turn
        if (anchor.isStreaming && anchor.isViewingActiveTurn) {
            val turnHash = anchor.activeTurnHash
            val threadKey = anchor.activeThreadKey
            if (turnHash != null && threadKey != null) {
                val cur = activeTurn
                if (cur == null || (turnJustStarted && cur.turnHash != turnHash)) {
                    startActiveTurn(
                        turnHash = turnHash,
                        threadKey = threadKey,
                        threadTitle = anchor.activeThreadTitle ?: threadKey,
                        promptPreview = anchor.activePromptPreview ?: "",
                        baselineMaxCallId = streamingBaselineMaxCallId,
                        cfg = cfg,
                    )
                }
            }
            mainHandler.removeCallbacks(foregroundEndDebounceRunnable)
        } else if (activeTurn != null && anchor.isGeminiChatScreen && !anchor.domStreaming && !runningNow) {
            // Gemini's Stop button disappeared and no tool call is running -> end turn promptly
            scheduleForegroundTurnEnd()
        }

        wasStreaming = anchor.isStreaming
        lastAnchor = anchor
        _lastNodeDebug.value = anchor.debugInfo
        val shouldShow = !cfg.onlyOverGemini || anchor.isGeminiChatScreen
        overlayController.setVisible(shouldShow)
        if (shouldShow) {
            overlayController.updateViewportAnchor(anchor)
            if (anchor.isStreaming || activeTurn != null) {
                maybeBindLiveCalls(streamClient.state.value)
            }
        }
    }

    private fun startActiveTurn(
        turnHash: String,
        threadKey: String,
        threadTitle: String,
        promptPreview: String,
        baselineMaxCallId: Long,
        cfg: com.geminispace.geminitrace.data.GeminiTraceConfig,
    ) {
        if (activeTurn != null && activeTurn?.turnHash != turnHash) {
            endActiveTurn("superseded")
        }
        mainHandler.removeCallbacks(foregroundEndDebounceRunnable)
        mainHandler.removeCallbacks(backgroundEndGraceRunnable)
        activeTurn = ActiveTurnSession(
            turnHash = turnHash,
            threadKey = threadKey,
            threadTitle = threadTitle,
            promptPreview = promptPreview,
            baselineMaxCallId = baselineMaxCallId,
            startedAtMs = SystemClock.uptimeMillis(),
        )
        Log.d("GeminiTrace", "Turn started: thread='$threadTitle' turn=$turnHash baseline=$baselineMaxCallId")
        streamClient.reportTurnLifecycle(
            config = cfg,
            event = "start",
            turnHash = turnHash,
            threadKey = threadKey,
            threadTitle = threadTitle,
            promptPreview = promptPreview,
        )
    }

    private fun endActiveTurn(reason: String) {
        mainHandler.removeCallbacks(foregroundEndDebounceRunnable)
        mainHandler.removeCallbacks(backgroundEndGraceRunnable)
        val ended = activeTurn ?: return
        activeTurn = null
        wasStreaming = false
        Log.d("GeminiTrace", "Turn ended ($reason): thread='${ended.threadTitle}' turn=${ended.turnHash}")
        if (::configStore.isInitialized && ::streamClient.isInitialized) {
            streamClient.reportTurnLifecycle(
                config = configStore.load(),
                event = "end",
                turnHash = ended.turnHash,
                threadKey = ended.threadKey,
                threadTitle = ended.threadTitle,
                promptPreview = ended.promptPreview,
                reason = reason,
            )
        }
    }

    private fun scheduleForegroundTurnEnd() {
        mainHandler.removeCallbacks(foregroundEndDebounceRunnable)
        mainHandler.postDelayed(foregroundEndDebounceRunnable, 450L)
    }

    private fun onEnterBackgroundOrLock(reason: String) {
        isInBackgroundOrLocked = true
        pendingBackgroundEndReason = reason
        if (activeTurn == null) return
        mainHandler.removeCallbacks(foregroundEndDebounceRunnable)
        if (!hasRunningToolCall()) {
            scheduleBackgroundTurnEnd(reason, delayMs = 6_000L)
        }
    }

    private fun scheduleBackgroundTurnEnd(reason: String, delayMs: Long) {
        pendingBackgroundEndReason = reason
        mainHandler.removeCallbacks(backgroundEndGraceRunnable)
        mainHandler.postDelayed(backgroundEndGraceRunnable, delayMs)
    }

    private fun handleGeminiNotification(event: AccessibilityEvent) {
        val notif = event.parcelableData as? Notification
        if (notif != null) {
            val isOngoing = (notif.flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
                (notif.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0
            if (isOngoing) return
        }
        val combinedText = buildString {
            event.text?.forEach { append(it).append(' ') }
            notif?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.let { append(it).append(' ') }
            notif?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.let { append(it) }
        }.lowercase()
        // Skip progress/thinking notifications if any
        if (combinedText.contains("thinking") ||
            combinedText.contains("generating") ||
            combinedText.contains("正在思考") ||
            combinedText.contains("正在生成")
        ) {
            return
        }
        if (isInBackgroundOrLocked || lastAnchor?.domStreaming != true) {
            Log.d("GeminiTrace", "Gemini completion notification detected; ending active turn immediately")
            endActiveTurn("background_notification")
        }
    }

    private fun maybeBindLiveCalls(uiState: StreamUiState) {
        val lockedTurn = activeTurn
        if (lockedTurn != null) {
            val toBind = uiState.calls.filter { call ->
                call.id > lockedTurn.baselineMaxCallId &&
                    call.binding == null &&
                    !submittedCallBindings.contains(call.id)
            }.map { call ->
                submittedCallBindings.add(call.id)
                TraceBinding(
                    callId = call.id,
                    threadKey = lockedTurn.threadKey,
                    threadTitle = lockedTurn.threadTitle,
                    turnHash = lockedTurn.turnHash,
                    promptPreview = lockedTurn.promptPreview,
                    source = "android",
                )
            }
            if (toBind.isNotEmpty()) {
                Log.d("GeminiTrace", "Binding ${toBind.size} calls to locked thread='${lockedTurn.threadTitle}' turn=${lockedTurn.turnHash}")
                streamClient.submitBindings(configStore.load(), toBind)
            }
            return
        }

        if (streamingBaselineMaxCallId == 0L && uiState.calls.isNotEmpty()) {
            streamingBaselineMaxCallId = uiState.calls
                .filter { it.status != CallStatus.RUNNING }
                .maxOfOrNull { it.id } ?: 0L
            overlayController.setStreamingBaselineCallId(streamingBaselineMaxCallId)
        }
        val anchor = lastAnchor ?: return
        if (!anchor.isStreaming || !anchor.isViewingActiveTurn) return
        val threadKey = anchor.activeThreadKey ?: return
        val threadTitle = anchor.activeThreadTitle ?: threadKey
        val turnHash = anchor.activeTurnHash ?: return
        val promptPreview = anchor.activePromptPreview ?: ""

        val toBind = uiState.calls.filter { call ->
            call.id > streamingBaselineMaxCallId &&
                call.binding == null &&
                !submittedCallBindings.contains(call.id)
        }.map { call ->
            submittedCallBindings.add(call.id)
            TraceBinding(
                callId = call.id,
                threadKey = threadKey,
                threadTitle = threadTitle,
                turnHash = turnHash,
                promptPreview = promptPreview,
                source = "android",
            )
        }
        if (toBind.isNotEmpty()) {
            Log.d("GeminiTrace", "Binding ${toBind.size} calls to thread='$threadTitle' turn=$turnHash")
            streamClient.submitBindings(configStore.load(), toBind)
        }
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::configStore.isInitialized) return
        val nightMode = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val orientationChanged = newConfig.orientation != lastOrientation
        val themeChanged = nightMode != lastNightMode
        if (orientationChanged || themeChanged) {
            lastOrientation = newConfig.orientation
            lastNightMode = nightMode
            nodeTracker.clearCache()
            if (orientationChanged) {
                overlayController.onOrientationChanged()
            } else {
                overlayController.onThemeChanged()
            }
            mainHandler.removeCallbacks(rotationRefreshRunnable)
            mainHandler.postDelayed(rotationRefreshRunnable, 280L)
            mainHandler.postDelayed(rotationRefreshRunnable, 650L)
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(rotationRefreshRunnable)
        mainHandler.removeCallbacks(foregroundEndDebounceRunnable)
        mainHandler.removeCallbacks(backgroundEndGraceRunnable)
        if (activeTurn != null) {
            endActiveTurn("service_destroyed")
        }
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenStateReceiver) }
            screenReceiverRegistered = false
        }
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

        fun isCandidateGeminiPackage(pkg: String?): Boolean {
            return pkg == GEMINI_PACKAGE || pkg == GOOGLE_APP_PACKAGE
        }

        fun isTargetGeminiPackage(pkg: String?): Boolean = pkg == GEMINI_PACKAGE || pkg == GOOGLE_APP_PACKAGE
    }
}
