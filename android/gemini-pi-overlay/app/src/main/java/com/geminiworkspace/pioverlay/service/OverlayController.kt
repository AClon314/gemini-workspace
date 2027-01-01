package com.geminiworkspace.pioverlay.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import com.geminiworkspace.pioverlay.data.CallStatus
import com.geminiworkspace.pioverlay.data.SessionClusterer
import com.geminiworkspace.pioverlay.data.StreamUiState
import com.geminiworkspace.pioverlay.ui.OverlayViewBuilder
import com.geminiworkspace.pioverlay.ui.TraceScope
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
 *    - ACTION_BAR_INLINE: when the turn completes, collapses cleanly into the open slot inside
 *      the 👍 👎 Share Copy ⋯ [Pi] 🔊 action bar.
 *    - AGENT_CARD_HEADER / MESSAGE_TURN_BOTTOM / VIEWPORT_TOP_DOCK: smooth fallbacks.
 */
class OverlayController(
    private val context: Context,
    private val useAccessibilityOverlay: Boolean,
    @Suppress("unused") private val onRequestStop: () -> Unit,
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val builder = OverlayViewBuilder(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var rootContainer: FrameLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var attached = false

    private var expanded = false
    private var selectedScope = TraceScope.THIS_TURN
    private var liveCanvasMinimizedForTurn = false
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

    private val flingSettleRunnable = Runnable {
        rootContainer?.animate()?.alpha(1f)?.setDuration(110L)?.start()
    }

    private val liveTickRunnable = object : Runnable {
        override fun run() {
            liveTickScheduled = false
            if (!attached || !showingLiveCanvas || expanded) return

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

            rebuildContent()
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
        showingLiveCanvas = false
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
        updateViewportAnchor(lastAnchor)
    }

    fun setVisible(shouldShow: Boolean) {
        if (shouldShow == attached) return
        if (shouldShow) {
            if (!useAccessibilityOverlay && !Settings.canDrawOverlays(context)) return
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
        rebuildContent()
        if (showingLiveCanvas && !expanded) {
            scheduleLiveTick()
        }
    }

    fun updateViewportAnchor(anchor: ViewportAnchor?) {
        val streamingNow = anchor?.isStreaming == true
        if (streamingNow && !wasStreaming) {
            // New streaming turn started -> re-enable inline live canvas automatically
            liveCanvasMinimizedForTurn = false
        }
        val prevThreadKey = lastAnchor?.activeThreadKey
        val nextThreadKey = anchor?.activeThreadKey
        if (nextThreadKey != prevThreadKey && nextThreadKey != null) {
            expandedCallId = null
            liveCanvasMinimizedForTurn = false
            streamingBaselineCallId = lastState.calls
                .filter { it.status != CallStatus.RUNNING }
                .maxOfOrNull { it.id } ?: 0L
        }
        wasStreaming = streamingNow
        lastAnchor = anchor

        val container = rootContainer ?: return
        val lp = layoutParams ?: return
        if (!attached) return

        // Expanded Trace Drawer stays pinned cleanly inside the safe viewport unless dragged
        if (expanded) {
            showingLiveCanvas = false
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

        if (userDragged || anchor == null) {
            if (showingLiveCanvas) {
                showingLiveCanvas = false
                rebuildContent()
            }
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

        val safeVp = anchor.safeViewportRect
        if (safeVp == null) {
            container.visibility = View.VISIBLE
            container.clipBounds = null
            return
        }

        val screenWidth = context.resources.displayMetrics.widthPixels

        // Mode 0: Left Navigation Drawer open -> show "会话 Trace" bar inside drawer
        val drawerRect = anchor.drawerRect
        if (anchor.anchorMode == AnchorMode.DRAWER_THREAD_BAR && drawerRect != null) {
            if (showingLiveCanvas) {
                showingLiveCanvas = false
                activeCanvasRect = null
                mainHandler.removeCallbacks(liveTickRunnable)
                liveTickScheduled = false
            }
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

        // Mode A: Inline Pi Live Canvas in the whitespace below Gemini's streaming/thinking turn
        val canvasRect = anchor.liveCanvasRect
        if (anchor.anchorMode == AnchorMode.STREAMING_CANVAS && canvasRect != null && !liveCanvasMinimizedForTurn) {
            val prevCanvas = activeCanvasRect
            val sizeChanged = prevCanvas == null ||
                abs(prevCanvas.width() - canvasRect.width()) > dp(8) ||
                abs(prevCanvas.height() - canvasRect.height()) > dp(24)
            activeCanvasRect = Rect(canvasRect)

            val needsRebuild = !showingLiveCanvas || sizeChanged
            showingLiveCanvas = true
            if (needsRebuild) {
                rebuildContent()
                scheduleLiveTick()
            }

            container.visibility = View.VISIBLE
            container.clipBounds = null
            val desiredEndMargin = (screenWidth - canvasRect.right).coerceAtLeast(dp(12))
            updateWindowPosition(container, lp, desiredEndMargin, canvasRect.top)
            return
        }

        // Transitioning out of Live Canvas -> switch back to compact pill cleanly
        if (showingLiveCanvas) {
            showingLiveCanvas = false
            activeCanvasRect = null
            mainHandler.removeCallbacks(liveTickRunnable)
            liveTickScheduled = false
            rebuildContent()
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
        val anchorRect = anchor.anchorRect
        val slotRect = anchor.actionBarSlotRect
        val topBarSlot = anchor.topBarSlotRect
        val desiredTop: Int
        val desiredEndMargin: Int
        val desiredMaxPillWidthPx: Int?
        var clipToSafeViewport = true

        when {
            anchor.anchorMode == AnchorMode.ACTION_BAR_INLINE && slotRect != null -> {
                desiredTop = slotRect.centerY() - (viewHeight / 2)
                desiredEndMargin = (screenWidth - slotRect.right + dp(4)).coerceAtLeast(dp(8))
                desiredMaxPillWidthPx = (slotRect.width() - dp(8)).coerceAtLeast(dp(72))
            }
            topBarSlot != null -> {
                // Dock cleanly inside Gemini's empty TopBar slot (between model title and right icons) — zero overlap with AI answer text
                desiredTop = topBarSlot.centerY() - (viewHeight / 2)
                desiredEndMargin = (screenWidth - topBarSlot.right).coerceAtLeast(dp(12))
                desiredMaxPillWidthPx = (topBarSlot.width() - dp(4)).coerceAtLeast(dp(72))
                clipToSafeViewport = false
            }
            anchorRect != null && anchor.anchorMode == AnchorMode.MESSAGE_TURN_BOTTOM -> {
                desiredTop = (anchorRect.bottom - viewHeight - dp(6)).coerceAtLeast(anchorRect.top + dp(4))
                desiredEndMargin = (screenWidth - anchorRect.right).coerceAtLeast(dp(12))
                desiredMaxPillWidthPx = null
            }
            else -> {
                desiredTop = safeVp.top + dp(8)
                desiredEndMargin = dp(16)
                desiredMaxPillWidthPx = null
            }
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
        mainHandler.postDelayed(liveTickRunnable, 160L)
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
        val windowType = if (useAccessibilityOverlay) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }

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

        val container = FrameLayout(context)
        rootContainer = container
        layoutParams = params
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
            attached = false
        }
    }

    private fun detachOverlay() {
        mainHandler.removeCallbacks(liveTickRunnable)
        liveTickScheduled = false
        showingLiveCanvas = false
        val container = rootContainer ?: return
        try {
            windowManager.removeView(container)
        } catch (_: Exception) {
        }
        rootContainer = null
        layoutParams = null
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
                builder.buildDrawer(
                    state = lastState,
                    cluster = cluster,
                    scope = selectedScope,
                    activeThreadKey = lastAnchor?.activeThreadKey,
                    activeThreadTitle = lastAnchor?.activeThreadTitle,
                    activeTurnHash = lastAnchor?.activeTurnHash,
                    activePromptPreview = lastAnchor?.activePromptPreview,
                    domSubagentCount = lastAnchor?.domSubagentCount ?: 0,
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
                        rebuildContent()
                        updateViewportAnchor(lastAnchor)
                        container.post { if (!expanded) updateViewportAnchor(lastAnchor) }
                    },
                    onCollapse = {
                        expanded = false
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
            showingLiveCanvas && activeCanvasRect != null -> {
                val rect = activeCanvasRect!!
                val now = SystemClock.uptimeMillis()
                val elapsedMap = HashMap<Long, Long>()
                for (call in lastState.calls.take(6)) {
                    val start = callFirstSeenUptimeMs[call.id] ?: now
                    elapsedMap[call.id] = (now - start).coerceAtLeast(call.durationMs)
                }
                builder.buildLiveCanvas(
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
                    onToggleCall = { id ->
                        expandedCallId = if (expandedCallId == id) null else id
                        rebuildContent()
                    },
                    onOpenFullDrawer = {
                        expanded = true
                        rebuildContent()
                        updateViewportAnchor(lastAnchor)
                    },
                    onMinimize = {
                        liveCanvasMinimizedForTurn = true
                        showingLiveCanvas = false
                        rebuildContent()
                        updateViewportAnchor(lastAnchor)
                    },
                )
            }
            else -> {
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
