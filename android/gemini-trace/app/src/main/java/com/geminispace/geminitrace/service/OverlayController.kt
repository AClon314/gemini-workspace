package com.geminispace.geminitrace.service

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ScrollView
import com.geminispace.geminitrace.data.ActivityCallRecord
import com.geminispace.geminitrace.data.CallStatus
import com.geminispace.geminitrace.data.GeminiTraceConfig
import com.geminispace.geminitrace.data.SessionClusterer
import com.geminispace.geminitrace.data.StreamUiState
import com.geminispace.geminitrace.ui.M3Motion
import com.geminispace.geminitrace.ui.OverlayViewBuilder
import com.geminispace.geminitrace.ui.TraceDrawerActivity
import com.geminispace.geminitrace.ui.TraceDrawerBridge
import com.geminispace.geminitrace.ui.TraceScope
import kotlin.math.abs

/**
 * Renders the pinned top-right Pi Mode pill, drawer thread bar, and live streaming canvas
 * using TYPE_ACCESSIBILITY_OVERLAY (zero SYSTEM_ALERT_WINDOW).
 *
 * The top-right pill is strictly non-draggable and pinned to Gemini's toolbar / safeViewport.
 * Tapping the pill launches the translucent floating [TraceDrawerActivity] so the entire
 * expanded trace drawer has a real Activity DecorView with native Android text selection.
 */
class OverlayController(
    private val context: Context,
    private val onEmergencyKill: (() -> Unit)? = null,
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val builder = OverlayViewBuilder(context)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootContainer: FrameLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var liveCanvasContainer: FrameLayout? = null
    private var liveCanvasParams: WindowManager.LayoutParams? = null
    private var attached = false
    private var drawerActivityOpen = false

    private var wasStreaming = false
    private var expandedLiveCallId: Long? = null
    private var lastState: StreamUiState = StreamUiState()
    private var lastAnchor: ViewportAnchor? = null
    private var lastPillMaxWidthPx: Int? = null
    private var activeCanvasRect: Rect? = null
    private var activeDrawerBarRect: Rect? = null
    private var showingLiveCanvas = false
    private var showingDrawerBar = false
    private var streamingBaselineCallId: Long = 0L

    init {
        TraceDrawerBridge.onDrawerVisibilityChanged = { visible ->
            mainHandler.post {
                drawerActivityOpen = visible
                if (visible) {
                    detachLiveCanvas()
                    rootContainer?.visibility = View.INVISIBLE
                } else if (attached) {
                    rebuildContent()
                    updateViewportAnchor(lastAnchor)
                }
            }
        }
    }

    fun setStreamingBaselineCallId(baselineId: Long) {
        streamingBaselineCallId = baselineId
        TraceDrawerBridge.update(lastState, lastAnchor, streamingBaselineCallId)
    }

    // Live streaming token reveal + ticking elapsed timers for Pi Live Canvas
    private val callFirstSeenUptimeMs = HashMap<Long, Long>()
    private val revealProgress = HashMap<Long, Int>()
    private var cursorVisible = true
    private var liveTickScheduled = false
    private var liveRefreshIntervalMs: Long = GeminiTraceConfig.DEFAULT_LIVE_REFRESH_MS

    // Live canvas scroll & transition state: stay pinned to top only while user is at top
    private var liveCanvasUserTouching = false
    private var liveCanvasTextSelecting = false
    private var liveCanvasLastScrollUptimeMs = 0L
    private var liveCanvasSavedScrollY = 0
    private var liveCanvasPinnedToTop = true
    private var liveCanvasLastTopCallId: Long? = null
    private var liveCanvasLastContentHeight = 0
    private var liveCanvasEntering = false
    private var liveCanvasExiting = false

    private fun aggregateServerToksPerSec(calls: List<ActivityCallRecord>): Double? {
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
        if (!drawerActivityOpen) {
            val container = rootContainer ?: return@Runnable
            container.animate().cancel()
            if (M3Motion.animatorsEnabled()) {
                container.animate()
                    .alpha(1f)
                    .setDuration(M3Motion.PILL_FLING_SHOW_MS)
                    .setInterpolator(M3Motion.EMPHASIZED_DECELERATE)
                    .start()
            } else {
                container.alpha = 1f
            }
        }
    }

    private fun hasCurrentTurnCalls(anchor: ViewportAnchor?): Boolean {
        if (anchor == null) return false
        val turnHash = anchor.activeTurnHash
        return lastState.calls.any { call ->
            (turnHash != null && call.binding?.turnHash == turnHash) ||
                (anchor.isStreaming && call.id > streamingBaselineCallId) ||
                call.status == CallStatus.RUNNING
        }
    }

    private val liveTickRunnable = object : Runnable {
        override fun run() {
            liveTickScheduled = false
            if (!attached || !showingLiveCanvas || drawerActivityOpen) return
            val hasRunning = lastState.calls.any { it.status == CallStatus.RUNNING }
            if ((lastAnchor?.isStreaming != true && !hasRunning) || !hasCurrentTurnCalls(lastAnchor)) {
                detachLiveCanvas(animate = true)
                return
            }

            cursorVisible = !cursorVisible
            var needsAnotherTick = false
            for (call in lastState.calls.take(20)) {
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

    fun onOrientationChanged() {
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
        if (attached && !drawerActivityOpen) {
            rebuildContent()
        }
    }

    fun onThemeChanged() {
        if (!attached || drawerActivityOpen) return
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
        for (call in state.calls.take(24)) {
            if (!callFirstSeenUptimeMs.containsKey(call.id)) {
                callFirstSeenUptimeMs[call.id] = now
                revealProgress[call.id] = 12
            }
        }
        lastState = state
        TraceDrawerBridge.update(lastState, lastAnchor, streamingBaselineCallId)
        if (!attached || drawerActivityOpen) return
        rebuildContent()
        val anchor = lastAnchor
        if (anchor != null && !showingDrawerBar) {
            updateLiveCanvasWindow(anchor, anchor.safeViewportRect, context.resources.displayMetrics.widthPixels)
        }
        if (showingLiveCanvas) {
            rebuildLiveCanvasContent()
            scheduleLiveTick()
        }
    }

    fun updateViewportAnchor(anchor: ViewportAnchor?) {
        val streamingNow = anchor?.isStreaming == true
        val prevWasStreaming = wasStreaming
        val prevThreadKey = lastAnchor?.activeThreadKey
        val nextThreadKey = anchor?.activeThreadKey
        val prevTurnHash = lastAnchor?.activeTurnHash
        val nextTurnHash = anchor?.activeTurnHash
        if (nextThreadKey != prevThreadKey && nextThreadKey != null) {
            expandedLiveCallId = null
            streamingBaselineCallId = lastState.calls
                .filter { it.status != CallStatus.RUNNING }
                .maxOfOrNull { it.id } ?: 0L
        }
        wasStreaming = streamingNow
        lastAnchor = anchor
        TraceDrawerBridge.update(lastState, lastAnchor, streamingBaselineCallId)

        val container = rootContainer ?: return
        val lp = layoutParams ?: return
        if (!attached) return

        if (drawerActivityOpen) {
            detachLiveCanvas()
            container.visibility = View.INVISIBLE
            return
        }

        if ((prevWasStreaming && !streamingNow) || nextTurnHash != prevTurnHash || nextThreadKey != prevThreadKey) {
            rebuildContent()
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
            activeDrawerBarRect = Rect(
                drawerRect.left + dp(16),
                drawerRect.bottom - dp(96),
                drawerRect.left + dp(16) + barWidth,
                drawerRect.bottom - dp(36),
            )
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

        // Independent Live Streaming Canvas Window
        updateLiveCanvasWindow(anchor, safeVp, screenWidth)

        // Fast fling fade-out -> settle fade-in (M3 asymmetric curves)
        if (anchor.isFlinging) {
            mainHandler.removeCallbacks(flingSettleRunnable)
            if (container.alpha > 0.1f) {
                container.animate().cancel()
                if (M3Motion.animatorsEnabled()) {
                    container.animate()
                        .alpha(0f)
                        .setDuration(M3Motion.PILL_FLING_HIDE_MS)
                        .setInterpolator(M3Motion.STANDARD_ACCELERATE)
                        .start()
                } else {
                    container.alpha = 0f
                }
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
        // Top-right pill is docked to the top bar area and must never disappear when keyboard/composer grows.
        val clipToSafeViewport = false

        // Strictly pinned in the top-right (TopBar slot or safeViewport top-right), never draggable
        if (topBarSlot != null) {
            desiredTop = topBarSlot.centerY() - (viewHeight / 2)
            desiredEndMargin = (screenWidth - topBarSlot.right).coerceAtLeast(dp(12))
            desiredMaxPillWidthPx = (topBarSlot.width() - dp(4)).coerceAtLeast(dp(72))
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
        TraceDrawerBridge.onDrawerVisibilityChanged = null
        mainHandler.removeCallbacks(flingSettleRunnable)
        mainHandler.removeCallbacks(liveTickRunnable)
        liveTickScheduled = false
        detachOverlay()
    }

    private fun openTraceDrawer(scope: TraceScope) {
        TraceDrawerBridge.update(lastState, lastAnchor, streamingBaselineCallId)
        TraceDrawerActivity.launch(context, scope)
    }

    fun setLiveRefreshIntervalMs(intervalMs: Long) {
        val clamped = intervalMs.coerceIn(
            GeminiTraceConfig.MIN_LIVE_REFRESH_MS,
            GeminiTraceConfig.MAX_LIVE_REFRESH_MS,
        )
        if (liveRefreshIntervalMs == clamped) return
        liveRefreshIntervalMs = clamped
        if (liveTickScheduled) {
            mainHandler.removeCallbacks(liveTickRunnable)
            liveTickScheduled = false
            scheduleLiveTick()
        }
    }

    private fun scheduleLiveTick() {
        if (liveTickScheduled) return
        liveTickScheduled = true
        mainHandler.postDelayed(liveTickRunnable, liveRefreshIntervalMs)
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
            x = dp(16)
            y = dp(96)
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
            Log.d("GeminiTrace", "attachOverlay succeeded: type=$windowType x=${params.x} y=${params.y}")
            updateViewportAnchor(lastAnchor)
        } catch (e: Exception) {
            Log.e("GeminiTrace", "attachOverlay failed: ${e.javaClass.simpleName}: ${e.message}", e)
            rootContainer = null
            layoutParams = null
            attached = false
        }
    }

    private fun updateLiveCanvasWindow(anchor: ViewportAnchor, safeVp: Rect?, screenWidth: Int) {
        val canvasRect = anchor.liveCanvasRect
        val hasRunningCall = lastState.calls.any { it.status == CallStatus.RUNNING }
        val isLive = anchor.isStreaming || hasRunningCall
        if (!isLive || !anchor.isViewingActiveTurn || !hasCurrentTurnCalls(anchor) || canvasRect == null || drawerActivityOpen) {
            detachLiveCanvas(animate = !drawerActivityOpen)
            return
        }

        val prevCanvas = activeCanvasRect
        val sizeChanged = prevCanvas == null ||
            abs(prevCanvas.width() - canvasRect.width()) > dp(8) ||
            abs(prevCanvas.height() - canvasRect.height()) > dp(24)
        activeCanvasRect = Rect(canvasRect)

        val wasShowing = showingLiveCanvas && !liveCanvasExiting
        attachLiveCanvas()
        val liveContainer = liveCanvasContainer ?: return
        val liveLp = liveCanvasParams ?: return

        if (!wasShowing || sizeChanged) {
            rebuildLiveCanvasContent(force = !wasShowing)
            scheduleLiveTick()
        }

        val targetAlpha: Float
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
            targetAlpha = if (anchor.isFlinging) 0f else fraction.coerceIn(0.15f, 1f)
        } else {
            liveContainer.visibility = View.VISIBLE
            liveContainer.clipBounds = null
            targetAlpha = if (anchor.isFlinging) 0f else 1f
        }

        if (!wasShowing && M3Motion.animatorsEnabled()) {
            liveCanvasEntering = true
            liveContainer.animate().cancel()
            liveContainer.alpha = 0f
            liveContainer.translationY = -dp(8).toFloat()
            liveContainer.animate()
                .alpha(targetAlpha)
                .translationY(0f)
                .setDuration(M3Motion.LIVE_CANVAS_ENTER_MS)
                .setInterpolator(M3Motion.EMPHASIZED_DECELERATE)
                .withEndAction {
                    liveCanvasEntering = false
                }
                .start()
        } else if (!liveCanvasEntering && !liveCanvasExiting) {
            liveContainer.alpha = targetAlpha
            liveContainer.translationY = 0f
        }

        val desiredEndMargin = (screenWidth - canvasRect.right).coerceAtLeast(dp(12))
        updateWindowPosition(liveContainer, liveLp, desiredEndMargin, canvasRect.top)
    }

    private fun attachLiveCanvas() {
        if (liveCanvasContainer != null) {
            if (liveCanvasExiting) {
                liveCanvasExiting = false
                liveCanvasContainer?.animate()?.cancel()
            }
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
        val container = object : FrameLayout(context) {
            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                if (liveCanvasExiting) return false
                return super.dispatchTouchEvent(ev)
            }
        }
        try {
            windowManager.addView(container, params)
            liveCanvasContainer = container
            liveCanvasParams = params
            liveCanvasExiting = false
            showingLiveCanvas = true
        } catch (e: Exception) {
            Log.e("GeminiTrace", "Failed to add live canvas overlay", e)
        }
    }

    private fun detachLiveCanvas(animate: Boolean = false) {
        mainHandler.removeCallbacks(liveTickRunnable)
        liveTickScheduled = false
        showingLiveCanvas = false
        activeCanvasRect = null
        liveCanvasUserTouching = false
        liveCanvasTextSelecting = false
        liveCanvasLastScrollUptimeMs = 0L
        liveCanvasSavedScrollY = 0
        liveCanvasPinnedToTop = true
        liveCanvasLastTopCallId = null
        liveCanvasLastContentHeight = 0
        liveCanvasEntering = false
        val container = liveCanvasContainer ?: return
        if (animate && M3Motion.animatorsEnabled() && container.visibility == View.VISIBLE && !liveCanvasExiting) {
            liveCanvasExiting = true
            container.animate().cancel()
            container.animate()
                .alpha(0f)
                .translationY(-dp(8).toFloat())
                .setDuration(M3Motion.LIVE_CANVAS_EXIT_MS)
                .setInterpolator(M3Motion.EMPHASIZED_ACCELERATE)
                .withEndAction {
                    if (liveCanvasExiting && liveCanvasContainer === container) {
                        removeLiveCanvasWindowNow(container)
                    }
                }
                .start()
            return
        }
        container.animate().cancel()
        removeLiveCanvasWindowNow(container)
    }

    private fun removeLiveCanvasWindowNow(container: FrameLayout) {
        liveCanvasExiting = false
        liveCanvasEntering = false
        try {
            windowManager.removeView(container)
        } catch (_: Exception) {
        }
        if (liveCanvasContainer === container) {
            liveCanvasContainer = null
            liveCanvasParams = null
        }
    }

    private fun rebuildLiveCanvasContent(force: Boolean = false) {
        val container = liveCanvasContainer ?: return
        val rect = activeCanvasRect ?: return
        val now = SystemClock.uptimeMillis()
        if (!force && (liveCanvasUserTouching || liveCanvasTextSelecting || now - liveCanvasLastScrollUptimeMs < 350L)) {
            return
        }

        val oldScroll = container.findViewWithTag<ScrollView>(OverlayViewBuilder.TAG_LIVE_CANVAS_SCROLL)
        if (oldScroll != null) {
            liveCanvasSavedScrollY = oldScroll.scrollY.coerceAtLeast(0)
            liveCanvasPinnedToTop = liveCanvasSavedScrollY <= dp(6)
            oldScroll.getChildAt(0)?.height?.takeIf { it > 0 }?.let {
                liveCanvasLastContentHeight = it
            }
        }

        val prevTopCallId = liveCanvasLastTopCallId
        val prevContentHeight = liveCanvasLastContentHeight
        val activeTurnHash = lastAnchor?.activeTurnHash
        val currentTopCallId = lastState.calls.firstOrNull { call ->
            (activeTurnHash != null && call.binding?.turnHash == activeTurnHash) ||
                call.id > streamingBaselineCallId ||
                call.status == CallStatus.RUNNING
        }?.id
        liveCanvasLastTopCallId = currentTopCallId

        val cluster = SessionClusterer.cluster(lastState.calls, null)
        val elapsedMap = HashMap<Long, Long>()
        for (call in lastState.calls.take(20)) {
            val start = callFirstSeenUptimeMs[call.id] ?: now
            elapsedMap[call.id] = (now - start).coerceAtLeast(call.durationMs)
        }
        val liveView = builder.buildLiveCanvas(
            state = lastState,
            cluster = cluster,
            activeTurnHash = activeTurnHash,
            streamingBaselineCallId = streamingBaselineCallId,
            canvasWidthPx = rect.width(),
            maxCanvasHeightPx = rect.height(),
            expandedCallId = expandedLiveCallId,
            liveElapsedMs = elapsedMap,
            revealChars = revealProgress,
            cursorVisible = cursorVisible,
            toksPerSec = currentTurnToksPerSec(allowThreadFallback = false),
            onToggleCall = { id ->
                liveCanvasTextSelecting = false
                expandedLiveCallId = if (expandedLiveCallId == id) null else id
                rebuildLiveCanvasContent(force = true)
            },
            onSelectionActive = { active ->
                liveCanvasTextSelecting = active
            },
            onOpenFullDrawer = { openTraceDrawer(TraceScope.THIS_TURN) },
            onEmergencyKill = onEmergencyKill,
        )
        liveCanvasUserTouching = false
        container.removeAllViews()
        container.addView(liveView)

        val newScroll = liveView.findViewWithTag<ScrollView>(OverlayViewBuilder.TAG_LIVE_CANVAS_SCROLL)
        if (newScroll != null) {
            var restoringScroll = false
            newScroll.setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                        liveCanvasUserTouching = true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        liveCanvasUserTouching = false
                        liveCanvasSavedScrollY = v.scrollY.coerceAtLeast(0)
                        liveCanvasPinnedToTop = liveCanvasSavedScrollY <= dp(6)
                        liveCanvasLastScrollUptimeMs = SystemClock.uptimeMillis()
                    }
                }
                false
            }
            newScroll.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
                if (!restoringScroll && scrollY != oldScrollY) {
                    liveCanvasSavedScrollY = scrollY.coerceAtLeast(0)
                    liveCanvasPinnedToTop = liveCanvasSavedScrollY <= dp(6)
                    liveCanvasLastScrollUptimeMs = SystemClock.uptimeMillis()
                }
            }
            val shouldRestore = !liveCanvasPinnedToTop && liveCanvasSavedScrollY > 0
            val newCallPrepended = prevTopCallId != null && currentTopCallId != null && currentTopCallId != prevTopCallId
            val baseSavedY = liveCanvasSavedScrollY
            newScroll.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (newScroll.viewTreeObserver.isAlive) {
                        newScroll.viewTreeObserver.removeOnPreDrawListener(this)
                    }
                    val newContentHeight = newScroll.getChildAt(0)?.height ?: 0
                    if (shouldRestore) {
                        val delta = if (newCallPrepended && prevContentHeight > 0 && newContentHeight > prevContentHeight) {
                            newContentHeight - prevContentHeight
                        } else {
                            0
                        }
                        val maxScroll = (newContentHeight - newScroll.height).coerceAtLeast(0)
                        val targetY = (baseSavedY + delta).coerceIn(0, maxScroll)
                        restoringScroll = true
                        newScroll.scrollTo(0, targetY)
                        restoringScroll = false
                        liveCanvasSavedScrollY = targetY
                        liveCanvasPinnedToTop = targetY <= dp(6)
                    }
                    if (newContentHeight > 0) {
                        liveCanvasLastContentHeight = newContentHeight
                    }
                    return true
                }
            })
        }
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
        attached = false
    }

    private fun rebuildContent() {
        val container = rootContainer ?: return
        val cluster = SessionClusterer.cluster(lastState.calls, null)

        val contentView: View = if (showingDrawerBar && activeDrawerBarRect != null) {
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
                    openTraceDrawer(TraceScope.ALL)
                },
            )
        } else {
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
                    val scope = if (turnCalls.isNotEmpty() || lastAnchor?.isStreaming == true) {
                        TraceScope.THIS_TURN
                    } else {
                        TraceScope.ALL
                    }
                    openTraceDrawer(scope)
                },
            )
        }

        container.removeAllViews()
        container.addView(contentView)
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
}
