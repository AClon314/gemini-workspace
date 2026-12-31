package com.geminiworkspace.pioverlay.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import com.geminiworkspace.pioverlay.data.SessionClusterer
import com.geminiworkspace.pioverlay.data.StreamUiState
import com.geminiworkspace.pioverlay.ui.OverlayViewBuilder
import kotlin.math.abs

class OverlayController(
    private val context: Context,
    private val onRequestStop: () -> Unit,
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val builder = OverlayViewBuilder(context)

    private var rootContainer: FrameLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var visible = false

    private var expanded = false
    private var pinnedSessionId: String? = null
    private var showAllSessions = false
    private var expandedCallId: Long? = null
    private var lastState: StreamUiState = StreamUiState()

    private var pillX = 24
    private var pillY = 160

    fun setVisible(shouldShow: Boolean) {
        if (shouldShow == visible) return
        if (shouldShow) {
            if (!Settings.canDrawOverlays(context)) return
            attachOverlay()
        } else {
            detachOverlay()
        }
    }

    fun render(state: StreamUiState) {
        lastState = state
        if (!visible) return
        rebuildContent()
    }

    fun destroy() {
        detachOverlay()
    }

    private fun attachOverlay() {
        if (rootContainer != null) return
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // Non-focusable so we never steal input focus from Gemini's native composer or dialogs
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = pillX
            y = pillY
        }

        val container = FrameLayout(context)
        rootContainer = container
        layoutParams = params
        visible = true
        rebuildContent()
        try {
            windowManager.addView(container, params)
        } catch (_: Exception) {
            rootContainer = null
            layoutParams = null
            visible = false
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
        visible = false
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun rebuildContent() {
        val container = rootContainer ?: return
        val cluster = SessionClusterer.cluster(lastState.calls, pinnedSessionId)

        val contentView: View = if (expanded) {
            builder.buildDrawer(
                state = lastState,
                cluster = cluster,
                showAllSessions = showAllSessions,
                expandedCallId = expandedCallId,
                onCollapse = {
                    expanded = false
                    rebuildContent()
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
                    if (abs(dx) > 10 || abs(dy) > 10) {
                        dragged = true
                        lp.x = (initialX + dx).coerceAtLeast(8)
                        lp.y = (initialY + dy).coerceAtLeast(48)
                        pillX = lp.x
                        pillY = lp.y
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
}
