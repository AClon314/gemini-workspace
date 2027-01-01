package com.geminispace.pioverlay.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import com.geminispace.pioverlay.data.ActivityCallRecord
import com.geminispace.pioverlay.data.SessionClusterer
import com.geminispace.pioverlay.data.StreamUiState
import com.geminispace.pioverlay.service.ViewportAnchor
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
            setPadding(padH, padV, padH, padV)
            setOnClickListener { finish() }
        }
        setContentView(rootFrame)

        uiScope.launch {
            TraceDrawerBridge.snapshot.collect { snap ->
                latestSnapshot = snap
                if (!hasActiveTextSelection(rootFrame)) {
                    rebuildDrawer()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        selectedScope = parseScope(intent.getStringExtra(EXTRA_SCOPE))
        rebuildDrawer()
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
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun rebuildDrawer() {
        val snap = latestSnapshot
        val state = snap.streamState
        val anchor = snap.anchor
        val cluster = SessionClusterer.cluster(state.calls, pinnedSessionId)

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
                rebuildDrawer()
            },
            onCollapse = { finish() },
            onPinSession = { sid ->
                showAllSessions = false
                pinnedSessionId = sid
                rebuildDrawer()
            },
            onShowAll = {
                showAllSessions = true
                rebuildDrawer()
            },
            onToggleCall = { id ->
                expandedCallId = if (expandedCallId == id) null else id
                rebuildDrawer()
            },
        ).apply {
            isClickable = true
        }

        val lp = FrameLayout.LayoutParams(
            drawerView.layoutParams?.width ?: ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        )
        rootFrame.removeAllViews()
        rootFrame.addView(drawerView, lp)
    }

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
        TraceScope.THIS_THREAD.name -> TraceScope.THIS_THREAD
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
