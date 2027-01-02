package com.geminispace.geminitrace.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.abs
import com.geminispace.geminitrace.data.ActivityCallRecord
import com.geminispace.geminitrace.data.SessionClusterer
import com.geminispace.geminitrace.data.StreamUiState
import com.geminispace.geminitrace.service.ViewportAnchor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class TraceDrawerSnapshot(
    val streamState: StreamUiState = StreamUiState(),
    val anchor: ViewportAnchor? = null,
    val streamingBaselineCallId: Long = 0L,
)

object TraceDrawerBridge {
    private val _snapshot = MutableStateFlow(TraceDrawerSnapshot())
    val snapshot: StateFlow<TraceDrawerSnapshot> = _snapshot.asStateFlow()

    @Volatile
    var onDrawerVisibilityChanged: ((Boolean) -> Unit)? = null

    @Volatile
    var onEmergencyKill: (((String) -> Unit) -> Unit)? = null

    fun update(streamState: StreamUiState, anchor: ViewportAnchor?, streamingBaselineCallId: Long) {
        _snapshot.value = TraceDrawerSnapshot(
            streamState = streamState,
            anchor = anchor,
            streamingBaselineCallId = streamingBaselineCallId,
        )
    }

    fun notifyDrawerVisible(visible: Boolean) {
        onDrawerVisibilityChanged?.invoke(visible)
    }
}

/**
 * Translucent floating Activity hosting the expanded Gemini Trace drawer.
 * Because it runs inside a real Activity with a DecorView, TextViews inside ARGUMENTS
 * and OUTPUT PREVIEW natively support Android's left/right selection handles and
 * floating ActionMode toolbar (Copy / Select All / Share) without a separate text sheet.
 */
class TraceDrawerActivity : Activity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var builder: OverlayViewBuilder
    private lateinit var rootFrame: FrameLayout

    private var selectedScope: TraceScope = TraceScope.THIS_TURN
    private var pinnedSessionId: String? = null
    private var showAllSessions: Boolean = false
    private var expandedCallId: Long? = null
    private var latestSnapshot: TraceDrawerSnapshot = TraceDrawerBridge.snapshot.value

    private var drawerUserTouching = false
    private var drawerLastScrollUptimeMs = 0L
    private var drawerSavedScrollY = 0
    private var drawerPinnedToTop = true
    private var drawerLastTopCallId: Long? = null
    private var drawerLastContentHeight = 0
    private var pendingEnterAnimation = true
    private var drawerEnterAnimating = false
    private var drawerOffsetX = 0f
    private var drawerOffsetY = 0f
    private var lastHandleTapUptimeMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        }
        builder = OverlayViewBuilder(this)
        selectedScope = parseScope(intent.getStringExtra(EXTRA_SCOPE))

        val density = resources.displayMetrics.density
        val padH = (12 * density).toInt()
        val padV = (28 * density).toInt()

        rootFrame = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            clipChildren = false
            clipToPadding = false
            setPadding(padH, padV, padH, padV)
            setOnClickListener { finish() }
        }
        setContentView(rootFrame)

        uiScope.launch {
            TraceDrawerBridge.snapshot.collect { snap ->
                latestSnapshot = snap
                val scrollingRecently = drawerUserTouching || SystemClock.uptimeMillis() - drawerLastScrollUptimeMs < 350L
                if (!hasActiveTextSelection(rootFrame) && !scrollingRecently && !drawerEnterAnimating) {
                    rebuildDrawer()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        selectedScope = parseScope(intent.getStringExtra(EXTRA_SCOPE))
        drawerOffsetX = 0f
        drawerOffsetY = 0f
        pendingEnterAnimation = true
        rebuildDrawer(resetScroll = true)
    }

    override fun onResume() {
        super.onResume()
        TraceDrawerBridge.notifyDrawerVisible(true)
    }

    override fun onPause() {
        TraceDrawerBridge.notifyDrawerVisible(false)
        super.onPause()
    }

    override fun onDestroy() {
        TraceDrawerBridge.notifyDrawerVisible(false)
        uiScope.cancel()
        super.onDestroy()
    }

    override fun finish() {
        super.finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun rebuildDrawer(resetScroll: Boolean = false) {
        val snap = latestSnapshot
        val state = snap.streamState
        val anchor = snap.anchor
        val cluster = SessionClusterer.cluster(state.calls, pinnedSessionId)

        if (resetScroll) {
            drawerSavedScrollY = 0
            drawerPinnedToTop = true
            drawerLastContentHeight = 0
            drawerLastTopCallId = null
        } else {
            val oldScroll = rootFrame.findViewWithTag<ScrollView>(OverlayViewBuilder.TAG_DRAWER_SCROLL)
            if (oldScroll != null) {
                drawerSavedScrollY = oldScroll.scrollY.coerceAtLeast(0)
                drawerPinnedToTop = drawerSavedScrollY <= dp(6)
                oldScroll.getChildAt(0)?.height?.takeIf { it > 0 }?.let {
                    drawerLastContentHeight = it
                }
            }
        }

        val prevTopCallId = drawerLastTopCallId
        val prevContentHeight = drawerLastContentHeight
        val currentTopCallId = state.calls.firstOrNull()?.id
        drawerLastTopCallId = currentTopCallId

        val drawerView = builder.buildDrawer(
            state = state,
            cluster = cluster,
            scope = selectedScope,
            activeThreadKey = anchor?.activeThreadKey,
            activeThreadTitle = anchor?.activeThreadTitle,
            activeTurnHash = anchor?.activeTurnHash,
            activePromptPreview = anchor?.activePromptPreview,
            domSubagentCount = anchor?.domSubagentCount ?: 0,
            turnToksPerSec = computeServerToksPerSec(state.calls, anchor, snap.streamingBaselineCallId),
            turnIsStreaming = anchor?.isStreaming == true,
            showAllSessions = showAllSessions,
            expandedCallId = expandedCallId,
            onSelectScope = { nextScope ->
                selectedScope = nextScope
                rebuildDrawer(resetScroll = true)
            },
            onOpenSettings = {
                val intent = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                runCatching { startActivity(intent) }
                finish()
            },
            onCollapse = { finish() },
            onPinSession = { sid ->
                showAllSessions = false
                pinnedSessionId = sid
                rebuildDrawer(resetScroll = true)
            },
            onShowAll = {
                showAllSessions = true
                rebuildDrawer(resetScroll = true)
            },
            onToggleCall = { id ->
                expandedCallId = if (expandedCallId == id) null else id
                rebuildDrawer()
            },
            onEmergencyKill = TraceDrawerBridge.onEmergencyKill?.let { handler ->
                { handler { } }
            },
        ).apply {
            isClickable = true
        }

        val lp = FrameLayout.LayoutParams(
            drawerView.layoutParams?.width ?: ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
        )
        drawerUserTouching = false
        rootFrame.removeAllViews()
        rootFrame.addView(drawerView, lp)
        drawerView.translationX = drawerOffsetX
        drawerView.translationY = drawerOffsetY

        attachDrawerDragHandle(drawerView)

        if (pendingEnterAnimation) {
            pendingEnterAnimation = false
            if (M3Motion.animatorsEnabled()) {
                drawerEnterAnimating = true
                drawerView.alpha = 0f
                drawerView.translationY = drawerOffsetY + dp(14).toFloat()
                drawerView.scaleX = 0.97f
                drawerView.scaleY = 0.97f
                drawerView.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        if (drawerView.viewTreeObserver.isAlive) {
                            drawerView.viewTreeObserver.removeOnPreDrawListener(this)
                        }
                        drawerView.pivotX = drawerView.width * 0.5f
                        drawerView.pivotY = drawerView.height.toFloat()
                        drawerView.animate()
                            .alpha(1f)
                            .translationY(drawerOffsetY)
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(M3Motion.DRAWER_ENTER_MS)
                            .setInterpolator(M3Motion.EMPHASIZED_DECELERATE)
                            .withEndAction {
                                drawerEnterAnimating = false
                            }
                            .start()
                        return true
                    }
                })
            }
        }

        val newScroll = drawerView.findViewWithTag<ScrollView>(OverlayViewBuilder.TAG_DRAWER_SCROLL)
        if (newScroll != null) {
            var restoringScroll = false
            newScroll.setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                        drawerUserTouching = true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        drawerUserTouching = false
                        drawerSavedScrollY = v.scrollY.coerceAtLeast(0)
                        drawerPinnedToTop = drawerSavedScrollY <= dp(6)
                        drawerLastScrollUptimeMs = SystemClock.uptimeMillis()
                    }
                }
                false
            }
            newScroll.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
                if (!restoringScroll && scrollY != oldScrollY) {
                    drawerSavedScrollY = scrollY.coerceAtLeast(0)
                    drawerPinnedToTop = drawerSavedScrollY <= dp(6)
                    drawerLastScrollUptimeMs = SystemClock.uptimeMillis()
                }
            }
            val shouldRestore = !resetScroll && !drawerPinnedToTop && drawerSavedScrollY > 0
            val newCallPrepended = prevTopCallId != null && currentTopCallId != null && currentTopCallId != prevTopCallId
            val baseSavedY = drawerSavedScrollY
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
                        drawerSavedScrollY = targetY
                        drawerPinnedToTop = targetY <= dp(6)
                    }
                    if (newContentHeight > 0) {
                        drawerLastContentHeight = newContentHeight
                    }
                    return true
                }
            })
        }
    }

    private fun attachDrawerDragHandle(drawerView: View) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val dragListener = object : View.OnTouchListener {
            private var downRawX = 0f
            private var downRawY = 0f
            private var startOffX = 0f
            private var startOffY = 0f
            private var dragging = false

            override fun onTouch(v: View, ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        drawerView.animate().cancel()
                        drawerEnterAnimating = false
                        downRawX = ev.rawX
                        downRawY = ev.rawY
                        startOffX = drawerOffsetX
                        startOffY = drawerOffsetY
                        dragging = false
                        drawerUserTouching = true
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.rawX - downRawX
                        val dy = ev.rawY - downRawY
                        if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                            dragging = true
                        }
                        if (dragging) {
                            val clamped = clampDrawerOffset(drawerView, startOffX + dx, startOffY + dy)
                            drawerOffsetX = clamped.first
                            drawerOffsetY = clamped.second
                            drawerView.translationX = drawerOffsetX
                            drawerView.translationY = drawerOffsetY
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        drawerUserTouching = false
                        drawerLastScrollUptimeMs = SystemClock.uptimeMillis()
                        if (!dragging && ev.actionMasked == MotionEvent.ACTION_UP) {
                            val now = SystemClock.uptimeMillis()
                            if (now - lastHandleTapUptimeMs <= 320L && (drawerOffsetX != 0f || drawerOffsetY != 0f)) {
                                lastHandleTapUptimeMs = 0L
                                drawerOffsetX = 0f
                                drawerOffsetY = 0f
                                drawerView.animate()
                                    .translationX(0f)
                                    .translationY(0f)
                                    .setDuration(180L)
                                    .setInterpolator(M3Motion.EMPHASIZED_DECELERATE)
                                    .start()
                            } else {
                                lastHandleTapUptimeMs = now
                            }
                        }
                        dragging = false
                        return true
                    }
                }
                return false
            }
        }
        drawerView.findViewWithTag<View>(OverlayViewBuilder.TAG_DRAWER_DRAG_HANDLE)
            ?.setOnTouchListener(dragListener)
        drawerView.findViewWithTag<View>(OverlayViewBuilder.TAG_DRAWER_HEADER)
            ?.setOnTouchListener(dragListener)
    }

    private fun clampDrawerOffset(drawerView: View, rawX: Float, rawY: Float): Pair<Float, Float> {
        val parentW = rootFrame.width.toFloat()
        val parentH = rootFrame.height.toFloat()
        if (parentW <= 0f || parentH <= 0f || drawerView.width <= 0 || drawerView.height <= 0) {
            return rawX to rawY
        }
        val keepVisibleX = dp(72).toFloat()
        val minTop = dp(12).toFloat()
        val keepHeaderVisibleBottom = dp(64).toFloat()

        val minTx = keepVisibleX - drawerView.right.toFloat()
        val maxTx = parentW - keepVisibleX - drawerView.left.toFloat()
        val minTy = minTop - drawerView.top.toFloat()
        val maxTy = parentH - keepHeaderVisibleBottom - drawerView.top.toFloat()

        val clampedX = if (minTx <= maxTx) rawX.coerceIn(minTx, maxTx) else 0f
        val clampedY = if (minTy <= maxTy) rawY.coerceIn(minTy, maxTy) else 0f
        return clampedX to clampedY
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun computeServerToksPerSec(
        calls: List<ActivityCallRecord>,
        anchor: ViewportAnchor?,
        streamingBaselineCallId: Long,
    ): Double? {
        val turnHash = anchor?.activeTurnHash
        val turnCalls = calls.filter { call ->
            (turnHash != null && call.binding?.turnHash == turnHash) ||
                (anchor?.isStreaming == true && call.id > streamingBaselineCallId)
        }
        aggregateServerToksPerSec(turnCalls)?.let { return it }
        val threadKey = anchor?.activeThreadKey ?: return null
        val threadCalls = calls.filter { it.binding?.threadKey == threadKey }
        return aggregateServerToksPerSec(threadCalls)
    }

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

    private fun hasActiveTextSelection(view: View): Boolean {
        if (view is TextView && view.hasSelection()) return true
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (hasActiveTextSelection(view.getChildAt(i))) return true
            }
        }
        return false
    }

    private fun parseScope(raw: String?): TraceScope = when (raw) {
        TraceScope.ALL.name -> TraceScope.ALL
        else -> TraceScope.THIS_TURN
    }

    companion object {
        private const val EXTRA_SCOPE = "extra_scope"

        fun launch(context: Context, scope: TraceScope) {
            val intent = Intent(context, TraceDrawerActivity::class.java).apply {
                putExtra(EXTRA_SCOPE, scope.name)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
                )
            }
            runCatching { context.startActivity(intent) }
        }
    }
}
