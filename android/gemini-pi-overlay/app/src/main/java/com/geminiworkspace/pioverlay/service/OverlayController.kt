package com.geminiworkspace.pioverlay.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import com.geminiworkspace.pioverlay.data.SessionClusterer
import com.geminiworkspace.pioverlay.data.StreamUiState
import com.geminiworkspace.pioverlay.ui.OverlayViewBuilder
import kotlin.math.abs

/**
 * Renders the Pi Mode pseudo-overlay using TYPE_ACCESSIBILITY_OVERLAY (when hosted by
 * AccessibilityService — zero SYSTEM_ALERT_WINDOW needed) or TYPE_APPLICATION_OVERLAY fallback.
 *
 * Calibrated against real Gemini App (`com.google.android.googlequicksearchbox`) DOM geometry:
 * 1. Exact screen-space coordinates (`fitInsetsTypes = 0` on API 30+) matching `boundsInScreen`.
 * 2. Safe viewport clipping between `assistant_robin_chat_header_container.bottom` and
 *    `assistant_chat_history_footer.top` (never bleeds over TopBar, Composer, or IME).
 * 3. Inline pseudo-insertion:
 *    - AGENT_CARD_HEADER: sits in the empty right header band opposite "Thinking / 正在深入思考".
 *    - MESSAGE_TURN_BOTTOM: docks neatly at the bottom-right edge of the latest assistant turn.
 *    - VIEWPORT_TOP_DOCK: docks just below the TopBar on zero-state screens.
 * 4. Fling fade-out + settle fade-in debounce to avoid IPC lag during fast scrolling.
 */
class OverlayController(
    private val context: Context,
    private val useAccessibilityOverlay: Boolean,
    private val onRequestStop: () -> Unit,
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val builder = OverlayViewBuilder(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var rootContainer: FrameLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var attached = false

    private var expanded = false
    private var pinnedSessionId: String? = null
    private var showAllSessions = false
    private var expandedCallId: Long? = null
    private var lastState: StreamUiState = StreamUiState()
    private var lastAnchor: ViewportAnchor? = null
    private var userDragged = false

    private var manualX = 24
    private var manualY = 300
    private var lastPillMaxWidthPx: Int? = null

    private val flingSettleRunnable = Runnable {
        rootContainer?.animate()?.alpha(1f)?.setDuration(110L)?.start()
    }

    fun resetManualDrag() {
        userDragged = false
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
        lastState = state
        if (!attached) return
        rebuildContent()
    }

    fun updateViewportAnchor(anchor: ViewportAnchor?) {
        lastAnchor = anchor
        val container = rootContainer ?: return
        val lp = layoutParams ?: return
        if (!attached) return

        // Expanded drawer stays pinned cleanly inside the safe viewport without jumping on scroll
        if (expanded) {
            container.visibility = View.VISIBLE
            container.clipBounds = null
            val safeVp = anchor?.safeViewportRect
            if (safeVp != null && !userDragged) {
                val targetY = (safeVp.top + dp(8)).coerceAtLeast(dp(48))
                val targetX = dp(12)
                updateWindowPosition(container, lp, targetX, targetY)
            }
            return
        }

        if (userDragged || anchor == null) {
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

        val viewHeight = container.height.takeIf { it > 0 } ?: dp(36)
        val viewWidth = container.width.takeIf { it > 0 } ?: dp(200)
        val screenWidth = context.resources.displayMetrics.widthPixels

        val anchorRect = anchor.anchorRect
        val slotRect = anchor.actionBarSlotRect
        val desiredTop: Int
        val desiredEndMargin: Int
        val desiredMaxPillWidthPx: Int?

        when {
            anchor.anchorMode == AnchorMode.ACTION_BAR_INLINE && slotRect != null -> {
                // Center vertically in 👍 👎 Share Copy ⋯ [Pi] 🔊 and fit cleanly inside the open gap
                desiredTop = slotRect.centerY() - (viewHeight / 2)
                desiredEndMargin = (screenWidth - slotRect.right + dp(4)).coerceAtLeast(dp(8))
                desiredMaxPillWidthPx = (slotRect.width() - dp(8)).coerceAtLeast(dp(72))
            }
            anchorRect != null && anchor.anchorMode == AnchorMode.AGENT_CARD_HEADER -> {
                // Sits cleanly on the right side of the "正在深入思考 / Thinking" header row
                desiredTop = anchorRect.top + dp(6)
                desiredEndMargin = (screenWidth - anchorRect.right).coerceAtLeast(dp(12))
                desiredMaxPillWidthPx = null
            }
            anchorRect != null && anchor.anchorMode == AnchorMode.MESSAGE_TURN_BOTTOM -> {
                // Anchors flush to the bottom-right of the latest assistant response container
                desiredTop = (anchorRect.bottom - viewHeight - dp(6)).coerceAtLeast(anchorRect.top + dp(4))
                desiredEndMargin = (screenWidth - anchorRect.right).coerceAtLeast(dp(12))
                desiredMaxPillWidthPx = null
            }
            else -> {
                // Zero-state fallback: dock cleanly below Gemini TopBar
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

        // Completely outside safe viewport (above TopBar or below Composer/IME) -> hide
        if (desiredBottom <= safeVp.top || desiredTop >= safeVp.bottom) {
            container.visibility = View.GONE
            return
        }

        container.visibility = View.VISIBLE

        // Apply dynamic viewport clipping when partially crossing TopBar or Composer/IME edge
        val clipTop = (safeVp.top - desiredTop).coerceAtLeast(0)
        val clipBottom = (viewHeight - (desiredBottom - safeVp.bottom).coerceAtLeast(0))
            .coerceIn(clipTop, viewHeight)

        if (clipTop > 0 || clipBottom < viewHeight) {
            container.clipBounds = Rect(0, clipTop, viewWidth, clipBottom)
        } else {
            container.clipBounds = null
        }

        updateWindowPosition(container, lp, desiredEndMargin, desiredTop)
    }

    fun destroy() {
        mainHandler.removeCallbacks(flingSettleRunnable)
        detachOverlay()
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
                // Critical: prevent WindowManager from offsetting lp.y by status bar height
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

        val contentView: View = if (expanded) {
            container.clipBounds = null
            container.visibility = View.VISIBLE
            container.alpha = 1f
            builder.buildDrawer(
                state = lastState,
                cluster = cluster,
                showAllSessions = showAllSessions,
                expandedCallId = expandedCallId,
                isManualPosition = userDragged,
                onSnapToAnchor = {
                    userDragged = false
                    expanded = false
                    rebuildContent()
                    updateViewportAnchor(lastAnchor)
                },
                onCollapse = {
                    expanded = false
                    rebuildContent()
                    updateViewportAnchor(lastAnchor)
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
            )
        } else {
            builder.buildPill(
                state = lastState,
                cluster = cluster,
                maxWidthPx = lastPillMaxWidthPx,
                onToggleExpand = {
                    expanded = true
                    rebuildContent()
                    updateViewportAnchor(lastAnchor)
                },
            ).also { pill ->
                attachDragBehavior(pill)
            }
        }

        container.removeAllViews()
        container.addView(contentView)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragBehavior(target: View) {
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
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (touchStartX - event.rawX).toInt()
                    val dy = (event.rawY - touchStartY).toInt()
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                        dragged = true
                        userDragged = true
                        container.clipBounds = null
                        lp.x = (initialX + dx).coerceAtLeast(8)
                        lp.y = (initialY + dy).coerceAtLeast(48)
                        manualX = lp.x
                        manualY = lp.y
                        try {
                            windowManager.updateViewLayout(container, lp)
                        } catch (_: Exception) {
                        }
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_UP -> dragged
                else -> false
            }
        }
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
}
