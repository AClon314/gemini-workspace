package com.geminispace.pioverlay.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import com.geminispace.pioverlay.data.CallStatus
import com.geminispace.pioverlay.data.SessionClusterer
import com.geminispace.pioverlay.data.StreamUiState
import com.geminispace.pioverlay.ui.OverlayViewBuilder
import com.geminispace.pioverlay.ui.TraceScope
import kotlin.math.abs

/**
 * Renders the Pi Mode pseudo-overlay using TYPE_ACCESSIBILITY_OVERLAY (zero SYSTEM_ALERT_WINDOW).
 *
 * Calibrated against real Gemini App (`com.google.android.googlequicksearchbox`) DOM geometry:
 * 1. Exact screen-space coordinates (`fitInsetsTypes = 0` on API 30+) matching `boundsInScreen`.
 * 2. Safe viewport clipping between `assistant_robin_chat_header_container.bottom` and
 *    `assistant_chat_history_footer.top` (never bleeds over TopBar, Composer, or IME).
 * 3. Adaptive Pi Agent modes:
 *    - STREAMING_CANVAS: while Gemini is responding and whitespace remains below the active turn,
 *      renders an inline Gemini-aesthetic Pi live command console with streaming token reveal.
 *    - VIEWPORT_TOP_DOCK: history pill stays stably pinned in the top-right toolbar slot.
 *    - DRAWER_THREAD_BAR: session trace bar inside the left navigation drawer.
 */
class OverlayController(
    private val context: Context,
    @Suppress("unused") private val onRequestStop: () -> Unit,
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val builder = OverlayViewBuilder(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var rootContainer: FrameLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var liveCanvasContainer: FrameLayout? = null
    private var liveCanvasParams: WindowManager.LayoutParams? = null
    private var attached = false

    private var expanded = false
    private var windowFocusable = false
    private var selectedScope = TraceScope.THIS_TURN
    private var wasStreaming = false
    private var pinnedSessionId: String? = null
    private var showAllSessions = false
    private var expandedCallId: Long? = null
    private var lastState: StreamUiState = StreamUiState()
    private var lastAnchor: ViewportAnchor? = null
    private var userDragged = false
    private var drawerDragged = false

    private var manualX = 24
    private var manualY = 300
    private var drawerManualX = 24
    private var drawerManualY = 200
    private var lastPillMaxWidthPx: Int? = null
    private var activeCanvasRect: Rect? = null
    private var activeDrawerBarRect: Rect? = null
    private var showingLiveCanvas = false
    private var showingDrawerBar = false
    private var streamingBaselineCallId: Long = 0L

    fun setStreamingBaselineCallId(baselineId: Long) {
        streamingBaselineCallId = baselineId
    }

    // Live streaming token reveal + ticking elapsed timers for Pi Live Canvas
    private val callFirstSeenUptimeMs = HashMap<Long, Long>()
    private val revealProgress = HashMap<Long, Int>()
    private var cursorVisible = true
    private var liveTickScheduled = false

    /**
     * Pure server-side throughput (tok/s) aggregated from qualifying tool calls (>=30 args tokens)
     * in the current turn (or thread fallback when idle).
     */
    private fun aggregateServerToksPerSec(calls: List<com.geminispace.pioverlay.data.ActivityCallRecord>): Double? {
        val valid = calls.filter { it.toksPerSec != null && it.toksPerSec > 0.1 }
        if (valid.isEmpty()) return null
        var totalTokens = 0L
        var totalGenMs = 0L
        for (c in valid) {
            val gm = c.genMs
            if (gm != null && gm > 0L && c.argsTokens > 0) {
                totalTokens += c.argsTokens
                totalGenMs += gm
            }
        }
        if (totalTokens > 0L && totalGenMs > 0L) {
            return totalTokens.toDouble() / (totalGenMs.toDouble() / 1000.0)
        }
        return valid.first().toksPerSec
    }

    private fun currentTurnToksPerSec(allowThreadFallback: Boolean = true): Double? {
        val anchor = lastAnchor
        val turnHash = anchor?.activeTurnHash
        val turnCalls = lastState.calls.filter { call ->
            (turnHash != null && call.binding?.turnHash == turnHash) ||
                (anchor?.isStreaming == true && call.id > streamingBaselineCallId)
        }
        aggregateServerToksPerSec(turnCalls)?.let { return it }
        if (!allowThreadFallback) return null
        val threadKey = anchor?.activeThreadKey ?: return null
        val threadCalls = lastState.calls.filter { it.binding?.threadKey == threadKey }
        return aggregateServerToksPerSec(threadCalls)
    }

    private val flingSettleRunnable = Runnable {
        rootContainer?.animate()?.alpha(1f)?.setDuration(110L)?.start()
    }

    private val liveTickRunnable = object : Runnable {
        override fun run() {
            liveTickScheduled = false
            if (!attached || !showingLiveCanvas || expanded) return
            if (lastAnchor?.isStreaming != true) {
                detachLiveCanvas()
                return
            }

            cursorVisible = !cursorVisible
            var needsAnotherTick = false
            for (call in lastState.calls.take(6)) {
                val targetLen = (call.argsJson.length + call.outputPreview.length).coerceAtMost(1_000)
                val current = revealProgress[call.id] ?: 0
                if (current < targetLen) {
                    revealProgress[call.id] = (current + 18).coerceAtMost(targetLen)
                    needsAnotherTick = true
                }
                if (call.status == CallStatus.RUNNING) {
                    needsAnotherTick = true
                }
            }
            if (lastAnchor?.isStreaming == true) {
                needsAnotherTick = true
            }

            rebuildLiveCanvasContent()
            if (needsAnotherTick) {
                scheduleLiveTick()
            }
        }
    }

    fun resetManualDrag() {
        userDragged = false
        drawerDragged = false
    }

    fun onOrientationChanged() {
        userDragged = false
        drawerDragged = false
        lastAnchor = null
        activeCanvasRect = null
        activeDrawerBarRect = null
        detachLiveCanvas()
        showingDrawerBar = false
        lastPillMaxWidthPx = null
        rootContainer?.let { container ->
            container.clipBounds = null
            container.visibility = View.INVISIBLE
        }
        layoutParams?.let { lp ->
            lp.x = -1
            lp.y = -1
        }
        if (attached) {
            rebuildContent()
        }
    }

    fun onThemeChanged() {
        if (!attached) return
        rebuildContent()
        if (showingLiveCanvas) rebuildLiveCanvasContent()
        updateViewportAnchor(lastAnchor)
    }

    fun setVisible(shouldShow: Boolean) {
        if (shouldShow == attached) return
        if (shouldShow) {
            attachOverlay()
        } else {
            detachOverlay()
        }
    }

    fun render(state: StreamUiState) {
        val now = SystemClock.uptimeMillis()
        for (call in state.calls.take(12)) {
            if (!callFirstSeenUptimeMs.containsKey(call.id)) {
                callFirstSeenUptimeMs[call.id] = now
                // Start new calls with a crisp typewriter token reveal
                revealProgress[call.id] = 12
            }
        }
        lastState = state
        if (!attached) return
        val container = rootContainer
        if (!(expanded && container != null && hasActiveTextSelection(container))) {
            rebuildContent()
        }
        if (showingLiveCanvas && !expanded) {
            rebuildLiveCanvasContent()
            scheduleLiveTick()
        }
    }

    fun updateViewportAnchor(anchor: ViewportAnchor?) {
        val streamingNow = anchor?.isStreaming == true
        val prevWasStreaming = wasStreaming
        val prevThreadKey = lastAnchor?.activeThreadKey
        val nextThreadKey = anchor?.activeThreadKey
        if (nextThreadKey != prevThreadKey && nextThreadKey != null) {
            expandedCallId = null
            streamingBaselineCallId = lastState.calls
                .filter { it.status != CallStatus.RUNNING }
                .maxOfOrNull { it.id } ?: 0L
        }
        wasStreaming = streamingNow
        lastAnchor = anchor

        val container = rootContainer ?: return
        val lp = layoutParams ?: return
        if (!attached) return

        // Refresh pill/drawer immediately when streaming finishes so finalized toks/s is rendered
        if (prevWasStreaming && !streamingNow && !(expanded && hasActiveTextSelection(container))) {
            rebuildContent()
        }

        // Expanded Trace Drawer stays pinned cleanly inside the safe viewport unless dragged
        if (expanded) {
            detachLiveCanvas()
            container.visibility = View.VISIBLE
            container.clipBounds = null
            if (drawerDragged) {
                updateWindowPosition(container, lp, drawerManualX, drawerManualY)
            } else {
                val safeVp = anchor?.safeViewportRect
                val targetY = ((safeVp?.top ?: dp(96)) + dp(8)).coerceAtLeast(dp(48))
                val targetX = dp(12)
                updateWindowPosition(container, lp, targetX, targetY)
            }
            return
        }

        if (anchor == null) {
            detachLiveCanvas()
            container.visibility = View.VISIBLE
            container.clipBounds = null
            return
        }

        val safeVp = anchor.safeViewportRect
        val screenWidth = context.resources.displayMetrics.widthPixels

        // Mode 0: Left Navigation Drawer open -> show "会话 Trace" bar inside drawer
        val drawerRect = anchor.drawerRect
        if (anchor.anchorMode == AnchorMode.DRAWER_THREAD_BAR && drawerRect != null) {
            detachLiveCanvas()
            val barWidth = (drawerRect.width() - dp(32)).coerceIn(dp(200), dp(340))
            val prev = activeDrawerBarRect
            val changed = !showingDrawerBar || prev == null || abs(prev.width() - barWidth) > dp(8)
            activeDrawerBarRect = Rect(drawerRect.left + dp(16), drawerRect.bottom - dp(96), drawerRect.left + dp(16) + barWidth, drawerRect.bottom - dp(36))
            showingDrawerBar = true
            if (changed) rebuildContent()

            container.visibility = View.VISIBLE
            container.clipBounds = null
            val desiredEndMargin = (screenWidth - (drawerRect.left + dp(16) + barWidth)).coerceAtLeast(dp(12))
            val desiredTop = (drawerRect.bottom - dp(84)).coerceAtLeast(dp(120))
            updateWindowPosition(container, lp, desiredEndMargin, desiredTop)
            return
        }

        if (showingDrawerBar) {
            showingDrawerBar = false
            activeDrawerBarRect = null
            rebuildContent()
        }

        // Independent Live Streaming Canvas Window (coexists with History Pill; auto-destroys when answer completes)
        updateLiveCanvasWindow(anchor, safeVp, screenWidth)

        if (userDragged) {
            container.visibility = View.VISIBLE
            container.clipBounds = null
            return
        }

        // Fast fling fade-out -> settle fade-in (avoids rubber-band lag)
        if (anchor.isFlinging) {
            mainHandler.removeCallbacks(flingSettleRunnable)
            if (container.alpha > 0.1f) {
                container.animate().cancel()
                container.alpha = 0f
            }
            mainHandler.postDelayed(flingSettleRunnable, 140L)
            return
        } else if (container.alpha < 1f) {
            mainHandler.removeCallbacks(flingSettleRunnable)
            mainHandler.postDelayed(flingSettleRunnable, 90L)
        }

        if (safeVp == null) {
            container.visibility = View.VISIBLE
            container.clipBounds = null
            return
        }

        val child = container.getChildAt(0)
        val (viewWidth, viewHeight) = if (child != null) {
            val wSpec = View.MeasureSpec.makeMeasureSpec(screenWidth, View.MeasureSpec.AT_MOST)
            val hSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            child.measure(wSpec, hSpec)
            val mw = child.measuredWidth.takeIf { it > 0 } ?: dp(80)
            val mh = child.measuredHeight.takeIf { it > 0 } ?: dp(48)
            mw to mh
        } else {
            (container.width.takeIf { it > 0 } ?: dp(80)) to (container.height.takeIf { it > 0 } ?: dp(48))
        }
        val topBarSlot = anchor.topBarSlotRect
        val desiredTop: Int
        val desiredEndMargin: Int
        val desiredMaxPillWidthPx: Int?
        var clipToSafeViewport = true

        // Always keep the history pill pinned cleanly in the top-right (TopBar slot or safeViewport top-right),
        // never following the bottom-of-answer action bar.
        if (topBarSlot != null) {
            desiredTop = topBarSlot.centerY() - (viewHeight / 2)
            desiredEndMargin = (screenWidth - topBarSlot.right).coerceAtLeast(dp(12))
            desiredMaxPillWidthPx = (topBarSlot.width() - dp(4)).coerceAtLeast(dp(72))
            clipToSafeViewport = false
        } else {
            desiredTop = safeVp.top + dp(8)
            desiredEndMargin = dp(16)
            desiredMaxPillWidthPx = null
        }

        if (desiredMaxPillWidthPx != lastPillMaxWidthPx) {
            lastPillMaxWidthPx = desiredMaxPillWidthPx
            rebuildContent()
        }

        val desiredBottom = desiredTop + viewHeight
        if (clipToSafeViewport && (desiredBottom <= safeVp.top || desiredTop >= safeVp.bottom)) {
            container.visibility = View.GONE
            return
        }

        container.visibility = View.VISIBLE

        if (clipToSafeViewport) {
            val clipTop = (safeVp.top - desiredTop).coerceAtLeast(0)
            val clipBottom = (viewHeight - (desiredBottom - safeVp.bottom).coerceAtLeast(0))
                .coerceIn(clipTop, viewHeight)
            if (clipTop > 0 || clipBottom < viewHeight) {
                container.clipBounds = Rect(0, clipTop, viewWidth, clipBottom)
            } else {
                container.clipBounds = null
            }
        } else {
            container.clipBounds = null
        }

        updateWindowPosition(container, lp, desiredEndMargin, desiredTop)
    }

    fun destroy() {
        mainHandler.removeCallbacks(flingSettleRunnable)
        mainHandler.removeCallbacks(liveTickRunnable)
        liveTickScheduled = false
        detachOverlay()
    }

    private fun scheduleLiveTick() {
        if (liveTickScheduled) return
        liveTickScheduled = true
        mainHandler.postDelayed(liveTickRunnable, 500L)
    }

    private fun updateWindowPosition(
        container: FrameLayout,
        lp: WindowManager.LayoutParams,
        x: Int,
        y: Int,
    ) {
        if (lp.x != x || lp.y != y) {
            lp.x = x
            lp.y = y
            try {
                windowManager.updateViewLayout(container, lp)
            } catch (_: Exception) {
            }
        }
    }

    private fun attachOverlay() {
        if (rootContainer != null) return
        val windowType = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = manualX
            y = manualY
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
            }
        }

        val container = object : FrameLayout(context) {
            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_OUTSIDE -> {
                        // Immediately yield focus back to Gemini / IME when tapping outside the drawer
                        if (windowFocusable) {
                            setWindowFocusable(false)
                        }
                    }
                    MotionEvent.ACTION_DOWN -> {
                        // Re-acquire window focus when interacting with expanded drawer so TextView selection works
                        if (expanded && !windowFocusable) {
                            setWindowFocusable(true)
                        }
                    }
                }
                return super.dispatchTouchEvent(ev)
            }

            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (expanded && event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    expanded = false
                    setWindowFocusable(false)
                    rebuildContent()
                    updateViewportAnchor(lastAnchor)
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }
        rootContainer = container
        layoutParams = params
        windowFocusable = false
        attached = true
        rebuildContent()
        try {
            windowManager.addView(container, params)
            Log.d("GeminiPiOverlay", "attachOverlay succeeded: type=$windowType x=${params.x} y=${params.y}")
            updateViewportAnchor(lastAnchor)
        } catch (e: Exception) {
            Log.e("GeminiPiOverlay", "attachOverlay failed: ${e.javaClass.simpleName}: ${e.message}", e)
            rootContainer = null
            layoutParams = null
            windowFocusable = false
            attached = false
        }
    }

    private fun setWindowFocusable(focusable: Boolean) {
        if (windowFocusable == focusable) return
        val container = rootContainer ?: return
        val lp = layoutParams ?: return
        windowFocusable = focusable
        lp.flags = if (focusable) {
            (lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()) or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        } else {
            (lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) and
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL.inv() and
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH.inv()
        }
        try {
            windowManager.updateViewLayout(container, lp)
        } catch (_: Exception) {
        }
    }

    private fun hasActiveTextSelection(view: View): Boolean {
        if (view is TextView && view.hasSelection()) return true
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (hasActiveTextSelection(view.getChildAt(i))) return true
            }
        }
        return false
    }

    private fun updateLiveCanvasWindow(anchor: ViewportAnchor, safeVp: Rect?, screenWidth: Int) {
        val canvasRect = anchor.liveCanvasRect
        // Live trace exists ONLY while AI is generating; once answer finishes, destroy it immediately
        if (!anchor.isStreaming || canvasRect == null) {
            detachLiveCanvas()
            return
        }

        val prevCanvas = activeCanvasRect
        val sizeChanged = prevCanvas == null ||
            abs(prevCanvas.width() - canvasRect.width()) > dp(8) ||
            abs(prevCanvas.height() - canvasRect.height()) > dp(24)
        activeCanvasRect = Rect(canvasRect)

        val wasShowing = showingLiveCanvas
        attachLiveCanvas()
        val liveContainer = liveCanvasContainer ?: return
        val liveLp = liveCanvasParams ?: return

        if (!wasShowing || sizeChanged) {
            rebuildLiveCanvasContent()
            scheduleLiveTick()
        }

        // Smooth viewport clipping + fade-out when user scrolls up to browse history
        if (safeVp != null) {
            val visTop = maxOf(canvasRect.top, safeVp.top)
            val visBottom = minOf(canvasRect.bottom, safeVp.bottom)
            val visHeight = (visBottom - visTop).coerceAtLeast(0)
            if (visHeight <= 0) {
                liveContainer.visibility = View.GONE
                return
            }
            liveContainer.visibility = View.VISIBLE
            val clipTop = (safeVp.top - canvasRect.top).coerceAtLeast(0)
            val clipBottom = (canvasRect.height() - (canvasRect.bottom - safeVp.bottom).coerceAtLeast(0))
                .coerceIn(clipTop, canvasRect.height().coerceAtLeast(1))
            if (clipTop > 0 || clipBottom < canvasRect.height()) {
                liveContainer.clipBounds = Rect(0, clipTop, canvasRect.width(), clipBottom)
            } else {
                liveContainer.clipBounds = null
            }
            val fraction = visHeight.toFloat() / canvasRect.height().coerceAtLeast(1)
            liveContainer.alpha = if (anchor.isFlinging) 0f else fraction.coerceIn(0.15f, 1f)
        } else {
            liveContainer.visibility = View.VISIBLE
            liveContainer.clipBounds = null
            liveContainer.alpha = if (anchor.isFlinging) 0f else 1f
        }

        val desiredEndMargin = (screenWidth - canvasRect.right).coerceAtLeast(dp(12))
        updateWindowPosition(liveContainer, liveLp, desiredEndMargin, canvasRect.top)
    }

    private fun attachLiveCanvas() {
        if (liveCanvasContainer != null) {
            showingLiveCanvas = true
            return
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(12)
            y = dp(240)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
            }
        }
        val container = FrameLayout(context)
        try {
            windowManager.addView(container, params)
            liveCanvasContainer = container
            liveCanvasParams = params
            showingLiveCanvas = true
        } catch (e: Exception) {
            Log.e("GeminiPiOverlay", "Failed to add live canvas overlay", e)
        }
    }

    private fun detachLiveCanvas() {
        mainHandler.removeCallbacks(liveTickRunnable)
        liveTickScheduled = false
        showingLiveCanvas = false
        activeCanvasRect = null
        val container = liveCanvasContainer ?: return
        try {
            windowManager.removeView(container)
        } catch (_: Exception) {
        }
        liveCanvasContainer = null
        liveCanvasParams = null
    }

    private fun rebuildLiveCanvasContent() {
        val container = liveCanvasContainer ?: return
        val rect = activeCanvasRect ?: return
        val cluster = SessionClusterer.cluster(lastState.calls, pinnedSessionId)
        val now = SystemClock.uptimeMillis()
        val elapsedMap = HashMap<Long, Long>()
        for (call in lastState.calls.take(6)) {
            val start = callFirstSeenUptimeMs[call.id] ?: now
            elapsedMap[call.id] = (now - start).coerceAtLeast(call.durationMs)
        }
        val liveView = builder.buildLiveCanvas(
            state = lastState,
            cluster = cluster,
            activeTurnHash = lastAnchor?.activeTurnHash,
            streamingBaselineCallId = streamingBaselineCallId,
            canvasWidthPx = rect.width(),
            maxCanvasHeightPx = rect.height(),
            expandedCallId = expandedCallId,
            liveElapsedMs = elapsedMap,
            revealChars = revealProgress,
            cursorVisible = cursorVisible,
            toksPerSec = currentTurnToksPerSec(allowThreadFallback = false),
            onToggleCall = { id ->
                expandedCallId = if (expandedCallId == id) null else id
                rebuildLiveCanvasContent()
            },
            onOpenFullDrawer = {
                expanded = true
                detachLiveCanvas()
                rebuildContent()
                updateViewportAnchor(lastAnchor)
            },
        )
        container.removeAllViews()
        container.addView(liveView)
    }

    private fun detachOverlay() {
        detachLiveCanvas()
        val container = rootContainer ?: return
        try {
            windowManager.removeView(container)
        } catch (_: Exception) {
        }
        rootContainer = null
        layoutParams = null
        windowFocusable = false
        attached = false
    }

    private fun rebuildContent() {
        val container = rootContainer ?: return
        val cluster = SessionClusterer.cluster(lastState.calls, pinnedSessionId)

        val contentView: View = when {
            expanded -> {
                container.clipBounds = null
                container.visibility = View.VISIBLE
                container.alpha = 1f
                setWindowFocusable(true)
                builder.buildDrawer(
                    state = lastState,
                    cluster = cluster,
                    scope = selectedScope,
                    activeThreadKey = lastAnchor?.activeThreadKey,
                    activeThreadTitle = lastAnchor?.activeThreadTitle,
                    activeTurnHash = lastAnchor?.activeTurnHash,
                    activePromptPreview = lastAnchor?.activePromptPreview,
                    domSubagentCount = lastAnchor?.domSubagentCount ?: 0,
                    turnToksPerSec = currentTurnToksPerSec(),
                    turnIsStreaming = lastAnchor?.isStreaming == true,
                    showAllSessions = showAllSessions,
                    expandedCallId = expandedCallId,
                    isManualPosition = userDragged || drawerDragged,
                    onSelectScope = { nextScope ->
                        selectedScope = nextScope
                        rebuildContent()
                    },
                    onSnapToAnchor = {
                        userDragged = false
                        drawerDragged = false
                        expanded = false
                        setWindowFocusable(false)
                        rebuildContent()
                        updateViewportAnchor(lastAnchor)
                        container.post { if (!expanded) updateViewportAnchor(lastAnchor) }
                    },
                    onCollapse = {
                        expanded = false
                        setWindowFocusable(false)
                        rebuildContent()
                        updateViewportAnchor(lastAnchor)
                        container.post { if (!expanded) updateViewportAnchor(lastAnchor) }
                    },
                    onPinSession = { sid ->
                        showAllSessions = false
                        pinnedSessionId = sid
                        rebuildContent()
                    },
                    onShowAll = {
                        showAllSessions = true
                        rebuildContent()
                    },
                    onToggleCall = { id ->
                        expandedCallId = if (expandedCallId == id) null else id
                        rebuildContent()
                    },
                ).also { drawerView ->
                    val dragHandle = drawerView.findViewWithTag<View>("drawer_drag_handle") ?: drawerView
                    attachDragBehavior(dragHandle, isDrawer = true)
                }
            }
            showingDrawerBar && activeDrawerBarRect != null -> {
                setWindowFocusable(false)
                val threadKey = lastAnchor?.activeThreadKey
                val threadCount = if (threadKey != null) {
                    lastState.calls.count { it.binding?.threadKey == threadKey }
                } else {
                    0
                }
                builder.buildDrawerThreadBar(
                    threadTitle = lastAnchor?.activeThreadTitle,
                    threadCallCount = threadCount,
                    totalCallCount = lastState.calls.size,
                    maxWidthPx = activeDrawerBarRect!!.width(),
                    onOpenThreadTraces = {
                        selectedScope = if (threadCount > 0) TraceScope.THIS_THREAD else TraceScope.ALL
                        expanded = true
                        rebuildContent()
                        updateViewportAnchor(lastAnchor)
                    },
                )
            }
            else -> {
                setWindowFocusable(false)
                val turnHash = lastAnchor?.activeTurnHash
                val threadKey = lastAnchor?.activeThreadKey
                val hasActiveScope = threadKey != null || turnHash != null
                val turnCalls = if (turnHash != null) {
                    lastState.calls.filter { it.binding?.turnHash == turnHash }
                } else {
                    emptyList()
                }
                val threadCalls = if (threadKey != null) {
                    lastState.calls.filter { it.binding?.threadKey == threadKey }
                } else {
                    emptyList()
                }
                val scopedRunningCount = when {
                    lastAnchor?.isStreaming == true -> lastState.calls.count {
                        it.status == CallStatus.RUNNING &&
                            ((turnHash != null && it.binding?.turnHash == turnHash) || it.id > streamingBaselineCallId)
                    }
                    turnCalls.isNotEmpty() -> turnCalls.count { it.status == CallStatus.RUNNING }
                    threadCalls.isNotEmpty() -> threadCalls.count { it.status == CallStatus.RUNNING }
                    else -> 0
                }
                builder.buildPill(
                    state = lastState,
                    cluster = cluster,
                    maxWidthPx = lastPillMaxWidthPx,
                    turnCallCount = turnCalls.size,
                    threadCallCount = threadCalls.size,
                    scopedRunningCount = scopedRunningCount,
                    hasActiveScope = hasActiveScope,
                    turnToksPerSec = currentTurnToksPerSec(),
                    onToggleExpand = {
                        selectedScope = when {
                            turnCalls.isNotEmpty() || lastAnchor?.isStreaming == true -> TraceScope.THIS_TURN
                            threadKey != null -> TraceScope.THIS_THREAD
                            else -> TraceScope.ALL
                        }
                        expanded = true
                        rebuildContent()
                        updateViewportAnchor(lastAnchor)
                    },
                ).also { pill ->
                    attachDragBehavior(pill)
                }
            }
        }

        container.removeAllViews()
        container.addView(contentView)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragBehavior(target: View, isDrawer: Boolean = false) {
        var initialX = 0
        var initialY = 0
        var touchStartX = 0f
        var touchStartY = 0f
        var dragged = false

        target.setOnTouchListener { _, event ->
            val lp = layoutParams ?: return@setOnTouchListener false
            val container = rootContainer ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = lp.x
                    initialY = lp.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    dragged = false
                    // Return true on drawer header so ACTION_MOVE events continue streaming
                    isDrawer
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (touchStartX - event.rawX).toInt()
                    val dy = (event.rawY - touchStartY).toInt()
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                        dragged = true
                        container.clipBounds = null
                        val maxX = (context.resources.displayMetrics.widthPixels - dp(64)).coerceAtLeast(8)
                        val maxY = (context.resources.displayMetrics.heightPixels - dp(80)).coerceAtLeast(48)
                        lp.x = (initialX + dx).coerceIn(8, maxX)
                        lp.y = (initialY + dy).coerceIn(48, maxY)
                        if (isDrawer) {
                            drawerDragged = true
                            drawerManualX = lp.x
                            drawerManualY = lp.y
                        } else {
                            userDragged = true
                            manualX = lp.x
                            manualY = lp.y
                        }
                        try {
                            windowManager.updateViewLayout(container, lp)
                        } catch (_: Exception) {
                        }
                        true
                    } else {
                        isDrawer
                    }
                }
                MotionEvent.ACTION_UP -> dragged
                else -> false
            }
        }
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
}
