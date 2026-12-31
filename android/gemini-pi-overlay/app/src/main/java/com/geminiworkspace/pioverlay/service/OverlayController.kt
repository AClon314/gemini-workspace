package com.geminiworkspace.pioverlay.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.provider.Settings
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
 * Addresses the 3 key visual & interaction challenges from the handoff spec:
 * 1. Viewport clipping against parentRect so the overlay never bleeds over Gemini's TopBar/Composer.
 * 2. Fling fade-out + settle fade-in debounce to avoid rubber-band lag during fast scrolling.
 * 3. Tightly-wrapped non-focusable window + TouchSlop drag detection so underlying scroll stays smooth.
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
    private var manualY = 180

    private val flingSettleRunnable = Runnable {
        rootContainer?.animate()?.alpha(1f)?.setDuration(110L)?.start()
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

        // Expanded drawer stays pinned cleanly without jumping on scroll
        if (expanded || userDragged || anchor == null) {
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

        val parentRect = anchor.parentRect
        val anchorRect = anchor.anchorRect

        // Fallback to neat corner dock when no scrollable anchor is exposed
        if (parentRect == null || anchorRect == null) {
            container.visibility = View.VISIBLE
            container.clipBounds = null
            return
        }

        val viewHeight = container.height.takeIf { it > 0 } ?: dp(44)
        val viewWidth = container.width.takeIf { it > 0 } ?: dp(220)

        // Position just inside the bottom-right of the latest turn anchor
        val desiredTop = (anchorRect.bottom - viewHeight - dp(8)).coerceAtLeast(anchorRect.top)
        val desiredBottom = desiredTop + viewHeight

        // Completely outside parent scrollable viewport -> hide so it never bleeds over TopBar/Composer
        if (desiredBottom <= parentRect.top || desiredTop >= parentRect.bottom) {
            container.visibility = View.GONE
            return
        }

        container.visibility = View.VISIBLE

        // Apply dynamic viewport clipping when partially crossing top or bottom edge of parentRect
        val clipTop = (parentRect.top - desiredTop).coerceAtLeast(0)
        val clipBottom = (viewHeight - (desiredBottom - parentRect.bottom).coerceAtLeast(0))
            .coerceIn(clipTop, viewHeight)

        if (clipTop > 0 || clipBottom < viewHeight) {
            container.clipBounds = Rect(0, clipTop, viewWidth, clipBottom)
        } else {
            container.clipBounds = null
        }

        // Update WindowManager position (TOP|END gravity)
        val screenWidth = context.resources.displayMetrics.widthPixels
        val desiredEndMargin = (screenWidth - parentRect.right + dp(12)).coerceAtLeast(dp(12))
        if (lp.y != desiredTop || lp.x != desiredEndMargin) {
            lp.x = desiredEndMargin
            lp.y = desiredTop
            try {
                windowManager.updateViewLayout(container, lp)
            } catch (_: Exception) {
            }
        }
    }

    fun destroy() {
        mainHandler.removeCallbacks(flingSettleRunnable)
        detachOverlay()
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
            // Non-focusable & tightly wrapped so underlying Gemini list/input/dialogs stay unaffected
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = manualX
            y = manualY
        }

        val container = FrameLayout(context)
        rootContainer = container
        layoutParams = params
        attached = true
        rebuildContent()
        try {
            windowManager.addView(container, params)
            updateViewportAnchor(lastAnchor)
        } catch (_: Exception) {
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
                onToggleExpand = {
                    expanded = true
                    rebuildContent()
                },
                onClose = {
                    onRequestStop()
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
