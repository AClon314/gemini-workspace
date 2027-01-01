package com.geminispace.pioverlay.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.geminispace.pioverlay.data.ActivityCallRecord
import com.geminispace.pioverlay.data.CallStatus
import com.geminispace.pioverlay.data.ClusterView
import com.geminispace.pioverlay.data.ConnectionState
import com.geminispace.pioverlay.data.SessionClusterer
import com.geminispace.pioverlay.data.StreamUiState
import org.json.JSONObject

data class OverlayPalette(
    val surface: Int,
    val tonal: Int,
    val card: Int,
    val border: Int,
    val text: Int,
    val muted: Int,
    val accent: Int,
    val accentSoft: Int,
    val accentText: Int,
    val ok: Int,
    val okSoft: Int,
    val err: Int,
    val errSoft: Int,
    val warn: Int,
    val codeBg: Int,
) {
    companion object {
        fun forContext(context: Context): OverlayPalette {
            val night = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            return if (night) {
                OverlayPalette(
                    surface = Color.parseColor("#EE1E1F20"),
                    tonal = Color.parseColor("#FF282A2C"),
                    card = Color.parseColor("#FF242628"),
                    border = Color.parseColor("#FF3C4043"),
                    text = Color.parseColor("#FFE3E3E3"),
                    muted = Color.parseColor("#FF9AA0A6"),
                    accent = Color.parseColor("#FFA8C7FA"),
                    accentSoft = Color.parseColor("#FF0842A0"),
                    accentText = Color.parseColor("#FFD3E3FD"),
                    ok = Color.parseColor("#FF6DD58C"),
                    okSoft = Color.parseColor("#FF133822"),
                    err = Color.parseColor("#FFF2B8B5"),
                    errSoft = Color.parseColor("#FF4C1B18"),
                    warn = Color.parseColor("#FFFDD663"),
                    codeBg = Color.parseColor("#FF131314"),
                )
            } else {
                OverlayPalette(
                    surface = Color.parseColor("#FAFFFFFF"),
                    tonal = Color.parseColor("#FFF0F4F9"),
                    card = Color.parseColor("#FFF8FAFD"),
                    border = Color.parseColor("#FFE3E6EC"),
                    text = Color.parseColor("#FF1F1F1F"),
                    muted = Color.parseColor("#FF5F6368"),
                    accent = Color.parseColor("#FF0B57D0"),
                    accentSoft = Color.parseColor("#FFD3E3FD"),
                    accentText = Color.parseColor("#FF041E49"),
                    ok = Color.parseColor("#FF146C2E"),
                    okSoft = Color.parseColor("#FFE6F4EA"),
                    err = Color.parseColor("#FFB3261E"),
                    errSoft = Color.parseColor("#FFFCE8E6"),
                    warn = Color.parseColor("#FFB06000"),
                    codeBg = Color.parseColor("#FFF0F4F9"),
                )
            }
        }
    }
}

enum class TraceScope {
    THIS_TURN,
    THIS_THREAD,
    ALL,
}

class OverlayViewBuilder(private val context: Context) {
    private val density = context.resources.displayMetrics.density
    private fun formatToksPerSec(rate: Double): String {
        return if (rate >= 100.0) {
            String.format(java.util.Locale.US, "%.0f tok/s", rate)
        } else {
            String.format(java.util.Locale.US, "%.1f tok/s", rate)
        }
    }

    private fun dp(v: Int): Int = (v * density).toInt()

    fun roundedBg(fillColor: Int, strokeColor: Int? = null, radiusDp: Int = 16): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * density
            setColor(fillColor)
            if (strokeColor != null) {
                setStroke(dp(1), strokeColor)
            }
        }

    fun dotView(color: Int, sizeDp: Int = 8): View = View(context).apply {
        val sz = dp(sizeDp)
        layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
    }

    fun buildPill(
        state: StreamUiState,
        cluster: ClusterView,
        maxWidthPx: Int? = null,
        turnCallCount: Int = 0,
        threadCallCount: Int = 0,
        scopedRunningCount: Int = 0,
        hasActiveScope: Boolean = false,
        turnToksPerSec: Double? = null,
        onToggleExpand: () -> Unit,
    ): LinearLayout {
        val p = OverlayPalette.forContext(context)
        val runningForDot = if (hasActiveScope) scopedRunningCount else cluster.runningCallCount
        val dotColor = when {
            runningForDot > 0 -> p.accent
            state.connectionState == ConnectionState.CONNECTED -> p.ok
            state.connectionState == ConnectionState.CONNECTING || state.connectionState == ConnectionState.RECONNECTING -> p.warn
            else -> p.err
        }

        val running = if (hasActiveScope) scopedRunningCount else cluster.runningCallCount
        val baseLabel = when {
            state.connectionState == ConnectionState.UNAUTHORIZED -> "鉴权"
            state.connectionState == ConnectionState.ERROR -> "离线"
            state.connectionState == ConnectionState.RECONNECTING || state.connectionState == ConnectionState.CONNECTING -> "连接…"
            running > 0 -> "⚡$running"
            turnCallCount > 0 -> "$turnCallCount 条"
            threadCallCount > 0 -> "$threadCallCount 条"
            hasActiveScope -> "Gemini"
            state.calls.isNotEmpty() -> "${state.calls.size} 条"
            else -> "Gemini"
        }
        val showToksInPill = turnToksPerSec != null &&
            turnToksPerSec > 0.1 &&
            state.connectionState == ConnectionState.CONNECTED &&
            (maxWidthPx == null || maxWidthPx >= dp(148))
        val label = if (showToksInPill) {
            "$baseLabel · ${formatToksPerSec(turnToksPerSec!!)}"
        } else {
            baseLabel
        }

        val textMaxWidth = if (maxWidthPx != null) {
            (maxWidthPx - dp(36)).coerceAtLeast(dp(48))
        } else {
            dp(190)
        }

        // Material Design 3 minimum touch target: 48dp height x >=64dp width
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            minimumWidth = dp(68)
            background = roundedBg(p.surface, p.border, 24)
            elevation = dp(4).toFloat()
            setPadding(dp(14), dp(10), dp(16), dp(10))
            setOnClickListener { onToggleExpand() }

            addView(dotView(dotColor, 8))

            addView(TextView(context).apply {
                text = label
                setTextColor(p.text)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = textMaxWidth
                setPadding(dp(8), 0, 0, 0)
            })
        }
    }

    /**
     * Inline Pi-style live execution console designed in Gemini's Material 3 language.
     * Renders directly in the empty whitespace below Gemini's thinking/streaming block,
     * showing live command execution with streaming token reveal and subtle Gemini tonal surfaces.
     */
    fun buildLiveCanvas(
        state: StreamUiState,
        cluster: ClusterView,
        activeTurnHash: String?,
        streamingBaselineCallId: Long,
        canvasWidthPx: Int,
        maxCanvasHeightPx: Int,
        expandedCallId: Long?,
        liveElapsedMs: Map<Long, Long>,
        revealChars: Map<Long, Int>,
        cursorVisible: Boolean,
        toksPerSec: Double? = null,
        onToggleCall: (Long) -> Unit,
        onOpenFullDrawer: () -> Unit,
    ): LinearLayout {
        val p = OverlayPalette.forContext(context)
        // Strictly scope live execution canvas to THIS single turn only (never mix earlier turns)
        val visibleCalls = state.calls.filter { call ->
            (activeTurnHash != null && call.binding?.turnHash == activeTurnHash) ||
                call.id > streamingBaselineCallId ||
                call.status == CallStatus.RUNNING
        }.take(6)

        val turnRunningCount = visibleCalls.count { it.status == CallStatus.RUNNING }
        val dotColor = when {
            turnRunningCount > 0 -> p.accent
            state.connectionState == ConnectionState.CONNECTED -> p.ok
            else -> p.warn
        }

        val headerTitle = when {
            turnRunningCount > 0 -> "Gemini Trace · 执行中 ($turnRunningCount)"
            visibleCalls.isNotEmpty() -> "Gemini Trace · 单次 (${visibleCalls.size})"
            else -> "Gemini Trace · 思考中"
        }

        val maxScrollBody = (maxCanvasHeightPx - dp(56)).coerceAtLeast(dp(84))

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(p.surface, p.border, 20)
            elevation = dp(2).toFloat()
            layoutParams = ViewGroup.LayoutParams(canvasWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)

            // Whisper-clean Gemini-style header bar
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(10), dp(10), dp(8))

                addView(dotView(dotColor, 7))

                addView(TextView(context).apply {
                    text = headerTitle
                    setTextColor(p.text)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(8)
                    }
                    setOnClickListener { onOpenFullDrawer() }
                })

                if (toksPerSec != null && toksPerSec > 0.1) {
                    addView(TextView(context).apply {
                        text = formatToksPerSec(toksPerSec)
                        setTextColor(p.accent)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        typeface = Typeface.MONOSPACE
                        background = roundedBg(p.tonal, p.border, 10)
                        setPadding(dp(7), dp(3), dp(7), dp(3))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { marginEnd = dp(6) }
                    })
                }

                addView(TextView(context).apply {
                    text = "Trace"
                    setTextColor(p.accent)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    background = roundedBg(p.accentSoft, null, 12)
                    setPadding(dp(9), dp(3), dp(9), dp(3))
                    setOnClickListener { onOpenFullDrawer() }
                })
            })

            val body = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, dp(12), dp(12))
            }

            if (visibleCalls.isEmpty()) {
                body.addView(TextView(context).apply {
                    val cursor = if (cursorVisible) " ▍" else ""
                    text = "等待工作区工具调用…$cursor"
                    setTextColor(p.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.MONOSPACE
                    background = roundedBg(p.codeBg, null, 12)
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                })
            } else {
                for ((idx, call) in visibleCalls.withIndex()) {
                    val isTop = idx == 0
                    val elapsed = if (call.status == CallStatus.RUNNING) {
                        liveElapsedMs[call.id] ?: call.durationMs
                    } else {
                        call.durationMs
                    }
                    body.addView(
                        buildLiveExecutionRow(
                            call = call,
                            isLatest = isTop,
                            expanded = expandedCallId == call.id,
                            elapsedMs = elapsed,
                            revealLimit = revealChars[call.id],
                            cursorVisible = cursorVisible,
                            p = p,
                            onClick = { onToggleCall(call.id) },
                        ),
                    )
                }
            }

            addView(object : ScrollView(context) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val constrained = MeasureSpec.makeMeasureSpec(maxScrollBody, MeasureSpec.AT_MOST)
                    super.onMeasure(widthMeasureSpec, constrained)
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                addView(body)
            })
        }
    }

    private fun buildLiveExecutionRow(
        call: ActivityCallRecord,
        isLatest: Boolean,
        expanded: Boolean,
        elapsedMs: Long,
        revealLimit: Int?,
        cursorVisible: Boolean,
        p: OverlayPalette,
        onClick: () -> Unit,
    ): LinearLayout {
        val isRunning = call.status == CallStatus.RUNNING
        val (glyph, glyphColor) = when (call.status) {
            CallStatus.RUNNING -> Pair("●", p.accent)
            CallStatus.OK -> Pair("✓", p.ok)
            CallStatus.ERROR -> Pair("✕", p.err)
        }
        val cmdLine = formatPiCommandLine(call)
        val fullStreamText = buildString {
            append(cmdLine)
            if (!isRunning && call.outputPreview.isNotBlank() && (isLatest || expanded)) {
                append("\n")
                append(call.outputPreview.trim().take(if (expanded) 900 else 220))
            }
        }
        val shownText = if (revealLimit != null && revealLimit < fullStreamText.length) {
            fullStreamText.take(revealLimit) + if (cursorVisible) "▍" else ""
        } else if (isRunning) {
            fullStreamText + if (cursorVisible) " ▍" else ""
        } else {
            fullStreamText
        }

        val rowBg = if (isRunning) p.tonal else p.card
        val rowBorder = if (isRunning) p.accent else p.border

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(rowBg, rowBorder, 14)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(6) }
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener { onClick() }

            // Compact tool title + live elapsed time
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL

                addView(TextView(context).apply {
                    text = glyph
                    setTextColor(glyphColor)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.DEFAULT_BOLD
                })

                addView(TextView(context).apply {
                    text = call.tool
                    setTextColor(p.text)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(6)
                    }
                })

                addView(TextView(context).apply {
                    val tokSuffix = call.toksPerSec?.takeIf { it > 0.1 }?.let { " · ${formatToksPerSec(it)}" } ?: ""
                    text = "${SessionClusterer.formatDuration(elapsedMs)}$tokSuffix"
                    setTextColor(if (isRunning) p.accent else p.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.MONOSPACE
                })
            })

            // Streaming command & output block
            if (shownText.isNotBlank()) {
                addView(TextView(context).apply {
                    text = shownText
                    setTextColor(p.text)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
                    typeface = Typeface.MONOSPACE
                    background = roundedBg(p.codeBg, null, 10)
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                    maxLines = if (expanded) 24 else if (isLatest || isRunning) 5 else 2
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(5) }
                })
            }
        }
    }

    private fun formatPiCommandLine(call: ActivityCallRecord): String {
        return try {
            val obj = JSONObject(call.argsJson)
            val cmd = obj.optString("CommandLine").takeIf { it.isNotBlank() }
                ?: obj.optString("command").takeIf { it.isNotBlank() }
            if (cmd != null) return "$ $cmd"
            val path = obj.optString("Path").takeIf { it.isNotBlank() }
                ?: obj.optString("path").takeIf { it.isNotBlank() }
            if (path != null) return "${call.tool} ${path.substringAfterLast('/')}"
            val summary = obj.optString("toolSummary").takeIf { it.isNotBlank() }
            if (summary != null) return summary
            SessionClusterer.extractArgHint(call.argsJson).ifBlank { call.tool }
        } catch (_: Exception) {
            SessionClusterer.extractArgHint(call.argsJson).ifBlank { call.tool }
        }
    }

    /**
     * Compact Gemini-styled "Session Trace" entry anchored inside the left navigation drawer
     * (always visible on tablets; appears when swiping open the drawer on phones).
     */
    fun buildDrawerThreadBar(
        threadTitle: String?,
        threadCallCount: Int,
        totalCallCount: Int,
        maxWidthPx: Int,
        onOpenThreadTraces: () -> Unit,
    ): LinearLayout {
        val p = OverlayPalette.forContext(context)
        val title = threadTitle?.take(22) ?: "当前会话"
        val badge = if (threadCallCount > 0) "$threadCallCount" else "$totalCallCount"
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(p.surface, p.border, 20)
            elevation = dp(4).toFloat()
            layoutParams = ViewGroup.LayoutParams(maxWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            setPadding(dp(14), dp(10), dp(12), dp(10))
            setOnClickListener { onOpenThreadTraces() }

            addView(dotView(if (threadCallCount > 0) p.accent else p.ok, 8))

            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(10)
                    marginEnd = dp(8)
                }
                addView(TextView(context).apply {
                    text = "会话 Trace"
                    setTextColor(p.text)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                })
                addView(TextView(context).apply {
                    text = title
                    setTextColor(p.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
            })

            addView(TextView(context).apply {
                text = "$badge 条 ›"
                setTextColor(p.accentText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                background = roundedBg(p.accentSoft, null, 12)
                setPadding(dp(9), dp(4), dp(9), dp(4))
            })
        }
    }

    fun buildDrawer(
        state: StreamUiState,
        cluster: ClusterView,
        scope: TraceScope,
        activeThreadKey: String?,
        activeThreadTitle: String?,
        activeTurnHash: String?,
        activePromptPreview: String?,
        domSubagentCount: Int = 0,
        turnToksPerSec: Double? = null,
        turnIsStreaming: Boolean = false,
        showAllSessions: Boolean,
        expandedCallId: Long?,
        isManualPosition: Boolean = false,
        onSelectScope: (TraceScope) -> Unit,
        onSnapToAnchor: (() -> Unit)? = null,
        onCollapse: () -> Unit,
        onPinSession: (String?) -> Unit,
        onShowAll: () -> Unit,
        onToggleCall: (Long) -> Unit,
    ): LinearLayout {
        val p = OverlayPalette.forContext(context)
        val screenWidth = context.resources.displayMetrics.widthPixels
        val screenHeight = context.resources.displayMetrics.heightPixels
        val drawerWidth = minOf(dp(360), (screenWidth * 0.92f).toInt())
        val maxBodyHeight = (screenHeight * 0.48f).toInt()

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(p.surface, p.border, 20)
            elevation = dp(10).toFloat()
            layoutParams = ViewGroup.LayoutParams(drawerWidth, ViewGroup.LayoutParams.WRAP_CONTENT)

            // Header (draggable handle)
            addView(LinearLayout(context).apply {
                tag = "drawer_drag_handle"
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(56)
                setPadding(dp(14), dp(6), dp(8), dp(6))

                addView(TextView(context).apply {
                    text = "⠿ Gemini Trace"
                    setTextColor(p.text)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })

                addView(statusPill(state.connectionState, p))

                if (isManualPosition && onSnapToAnchor != null) {
                    addView(TextView(context).apply {
                        text = "⌖"
                        gravity = Gravity.CENTER
                        minimumWidth = dp(48)
                        minimumHeight = dp(48)
                        setTextColor(p.accent)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                        background = roundedBg(p.accentSoft, null, 24)
                        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(6) }
                        setOnClickListener { onSnapToAnchor() }
                    })
                }

                addView(TextView(context).apply {
                    text = "▾"
                    gravity = Gravity.CENTER
                    minimumWidth = dp(48)
                    minimumHeight = dp(48)
                    setTextColor(p.text)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                    background = roundedBg(p.tonal, null, 24)
                    layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(6) }
                    setOnClickListener { onCollapse() }
                })
            })

            // Scope tabs: This Turn · This Chat · All
            val turnCalls = if (activeTurnHash != null) {
                state.calls.filter { it.binding?.turnHash == activeTurnHash }
            } else {
                emptyList()
            }
            val threadCalls = if (activeThreadKey != null) {
                state.calls.filter { it.binding?.threadKey == activeThreadKey }
            } else {
                emptyList()
            }

            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(12), 0, dp(12), dp(8))

                addView(chipButton("单次 (${turnCalls.size})", scope == TraceScope.THIS_TURN, p) {
                    onSelectScope(TraceScope.THIS_TURN)
                })
                addView(chipButton("本会话 (${threadCalls.size})", scope == TraceScope.THIS_THREAD, p) {
                    onSelectScope(TraceScope.THIS_THREAD)
                })
                addView(chipButton("全部 (${state.calls.size})", scope == TraceScope.ALL, p) {
                    onSelectScope(TraceScope.ALL)
                })
            })

            // Context subtitle banner when viewing This Turn or This Chat
            val approxChannels = turnCalls
                .map { it.mcpSessionId }
                .filter { it.isNotBlank() && it != "stateless" }
                .distinct()
                .size
            val subagentBadge = when {
                domSubagentCount > 0 -> " · 子代理: $domSubagentCount"
                approxChannels > 0 -> " · 本地通道: ≈$approxChannels"
                else -> ""
            }
            val toksBadge = if (turnToksPerSec != null && turnToksPerSec > 0.1) {
                val speed = formatToksPerSec(turnToksPerSec)
                if (turnIsStreaming) " · ⚡$speed" else " · $speed"
            } else {
                ""
            }
            if (scope == TraceScope.THIS_TURN && (!activePromptPreview.isNullOrBlank() || subagentBadge.isNotEmpty() || toksBadge.isNotEmpty())) {
                addView(TextView(context).apply {
                    val promptPart = if (!activePromptPreview.isNullOrBlank()) "Q: $activePromptPreview" else "单次执行"
                    text = "$promptPart$subagentBadge$toksBadge"
                    setTextColor(p.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    background = roundedBg(p.tonal, null, 10)
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { setMargins(dp(12), 0, dp(12), dp(8)) }
                })
            } else if (scope == TraceScope.THIS_THREAD && !activeThreadTitle.isNullOrBlank()) {
                addView(TextView(context).apply {
                    text = "会话: $activeThreadTitle"
                    setTextColor(p.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    background = roundedBg(p.tonal, null, 10)
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { setMargins(dp(12), 0, dp(12), dp(8)) }
                })
            }

            // Subagent / session lanes strip (shown in ALL mode)
            if (scope == TraceScope.ALL && cluster.lanes.isNotEmpty()) {
                val laneRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(dp(12), 0, dp(12), dp(8))
                }

                val followActive = !cluster.isPinned && !showAllSessions
                laneRow.addView(chipButton("Latest", followActive, p) { onPinSession(null) })
                laneRow.addView(chipButton("All (${state.calls.size})", showAllSessions, p) { onShowAll() })

                for (lane in cluster.lanes.take(8)) {
                    val active = !showAllSessions && cluster.focusedSessionId == lane.mcpSessionId
                    val suffix = if (lane.runningCount > 0) " · ${lane.runningCount}⚡" else " (${lane.callCount})"
                    val pinMark = if (cluster.isPinned && active) "📌 " else ""
                    laneRow.addView(chipButton("$pinMark${lane.shortId}$suffix", active, p) {
                        onPinSession(if (cluster.isPinned && active) null else lane.mcpSessionId)
                    })
                }

                addView(HorizontalScrollView(context).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(laneRow)
                })
            }

            // Error / Auth banner
            if (state.lastError != null && state.connectionState != ConnectionState.CONNECTED) {
                addView(TextView(context).apply {
                    text = state.lastError
                    setTextColor(p.err)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    background = roundedBg(p.errSoft, null, 12)
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { setMargins(dp(12), 0, dp(12), dp(8)) }
                })
            }

            // Calls list (scoped by Turn / Thread / All)
            val visibleCalls = when (scope) {
                TraceScope.THIS_TURN -> turnCalls
                TraceScope.THIS_THREAD -> threadCalls
                TraceScope.ALL -> if (showAllSessions || cluster.focusedSessionId == null) {
                    state.calls
                } else {
                    state.calls.filter { it.mcpSessionId == cluster.focusedSessionId }
                }
            }

            val listContainer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, dp(12), dp(12))
            }

            if (visibleCalls.isEmpty()) {
                val emptyMsg = when (scope) {
                    TraceScope.THIS_TURN -> "当前这一轮问答暂无已绑定的工具调用（新发起的问答会自动归档）。"
                    TraceScope.THIS_THREAD -> "当前会话暂无已绑定的工具调用，可切换到「全部」查看未归类历史记录。"
                    TraceScope.ALL -> if (state.connectionState == ConnectionState.CONNECTED) {
                        "Connected — waiting for Gemini MCP tool calls."
                    } else {
                        "No tool calls yet."
                    }
                }
                listContainer.addView(TextView(context).apply {
                    text = emptyMsg
                    setTextColor(p.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(20), dp(12), dp(20))
                })
            } else if (scope == TraceScope.THIS_THREAD) {
                // Group calls by Q&A turn inside the thread view!
                val grouped = LinkedHashMap<String, MutableList<ActivityCallRecord>>()
                for (c in visibleCalls.take(60)) {
                    val key = c.binding?.turnHash ?: "unknown"
                    grouped.getOrPut(key) { mutableListOf() }.add(c)
                }
                for ((_, groupCalls) in grouped) {
                    val promptLabel = groupCalls.firstOrNull()?.binding?.promptPreview
                        ?.takeIf { it.isNotBlank() } ?: "单轮问答"
                    listContainer.addView(TextView(context).apply {
                        text = "▸ $promptLabel (${groupCalls.size})"
                        setTextColor(p.accent)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(dp(4), dp(8), dp(4), dp(4))
                    })
                    for (call in groupCalls) {
                        listContainer.addView(
                            buildCallCard(call, expandedCallId == call.id, p) { onToggleCall(call.id) },
                        )
                    }
                }
            } else {
                for (call in visibleCalls.take(30)) {
                    listContainer.addView(
                        buildCallCard(call, expandedCallId == call.id, p) { onToggleCall(call.id) },
                    )
                }
            }

            addView(object : ScrollView(context) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val constrained = MeasureSpec.makeMeasureSpec(maxBodyHeight, MeasureSpec.AT_MOST)
                    super.onMeasure(widthMeasureSpec, constrained)
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                addView(listContainer)
            })
        }
    }

    private fun statusPill(conn: ConnectionState, p: OverlayPalette): TextView {
        val (label, bg, fg) = when (conn) {
            ConnectionState.CONNECTED -> Triple("Live", p.okSoft, p.ok)
            ConnectionState.CONNECTING, ConnectionState.RECONNECTING -> Triple("Sync…", p.tonal, p.warn)
            ConnectionState.UNAUTHORIZED -> Triple("Auth", p.errSoft, p.err)
            ConnectionState.ERROR -> Triple("Offline", p.errSoft, p.err)
            ConnectionState.IDLE -> Triple("Idle", p.tonal, p.muted)
        }
        return TextView(context).apply {
            text = label
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = roundedBg(bg, null, 12)
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }
    }

    private fun chipButton(label: String, active: Boolean, p: OverlayPalette, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            minimumHeight = dp(40)
            minimumWidth = dp(48)
            setTextColor(if (active) p.accentText else p.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            background = roundedBg(if (active) p.accentSoft else p.tonal, null, 20)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) }
            setOnClickListener { onClick() }
        }

    private fun buildCallCard(
        call: ActivityCallRecord,
        expanded: Boolean,
        p: OverlayPalette,
        onClick: () -> Unit,
    ): LinearLayout {
        val borderColor = when (call.status) {
            CallStatus.RUNNING -> p.accent
            CallStatus.ERROR -> p.err
            CallStatus.OK -> p.border
        }
        val (badgeText, badgeBg, badgeFg) = when (call.status) {
            CallStatus.RUNNING -> Triple("RUN", p.accentSoft, p.accentText)
            CallStatus.ERROR -> Triple("ERR", p.errSoft, p.err)
            CallStatus.OK -> Triple("OK", p.okSoft, p.ok)
        }

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(p.card, borderColor, 14)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(6) }

            // Summary row
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                setOnClickListener { onClick() }

                addView(TextView(context).apply {
                    text = badgeText
                    setTextColor(badgeFg)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    typeface = Typeface.DEFAULT_BOLD
                    background = roundedBg(badgeBg, null, 6)
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                })

                val hint = SessionClusterer.extractArgHint(call.argsJson)
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(8)
                        marginEnd = dp(8)
                    }
                    addView(TextView(context).apply {
                        text = call.tool
                        setTextColor(p.text)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        typeface = Typeface.MONOSPACE
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    if (hint.isNotEmpty()) {
                        addView(TextView(context).apply {
                            text = hint
                            setTextColor(p.muted)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                            typeface = Typeface.MONOSPACE
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        })
                    }
                })

                addView(TextView(context).apply {
                    val durText = if (call.status == CallStatus.RUNNING) "running" else SessionClusterer.formatDuration(call.durationMs)
                    val tokSuffix = call.toksPerSec?.takeIf { it > 0.1 }?.let { " · ${formatToksPerSec(it)}" } ?: ""
                    text = "$durText$tokSuffix"
                    setTextColor(p.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                })
            })

            if (expanded) {
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), 0, dp(10), dp(10))

                    addView(codeSection("ARGUMENTS", prettyJson(call.argsJson), call.tool, p))
                    val out = call.outputPreview.ifBlank {
                        if (call.status == CallStatus.RUNNING) "(running…)" else "(empty)"
                    }
                    addView(codeSection("OUTPUT PREVIEW", out, call.tool, p))
                })
            }
        }
    }

    private fun codeSection(title: String, body: String, toolName: String, p: OverlayPalette): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) }

            val sheetTitle = "$toolName · $title"
            val previewBody = if (body.length > 1_200) "${body.take(1_200)}\n…" else body

            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL

                addView(TextView(context).apply {
                    text = title
                    setTextColor(p.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    typeface = Typeface.DEFAULT_BOLD
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })

                addView(TextView(context).apply {
                    text = "选字"
                    setTextColor(p.accent)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    background = roundedBg(p.accentSoft, null, 8)
                    setPadding(dp(7), dp(2), dp(7), dp(2))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(6) }
                    setOnClickListener {
                        TextSelectActivity.launch(context, sheetTitle, body)
                    }
                })

                addView(TextView(context).apply {
                    text = "复制"
                    setTextColor(p.accent)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    background = roundedBg(p.tonal, p.border, 8)
                    setPadding(dp(7), dp(2), dp(7), dp(2))
                    setOnClickListener { view ->
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText(sheetTitle, body))
                        val tv = view as TextView
                        tv.text = "已复制"
                        tv.postDelayed({ tv.text = "复制" }, 1_200L)
                    }
                })
            })

            addView(TextView(context).apply {
                text = previewBody
                setTextColor(p.text)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                background = roundedBg(p.codeBg, null, 8)
                setPadding(dp(8), dp(6), dp(8), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(3) }
                setOnLongClickListener {
                    TextSelectActivity.launch(context, sheetTitle, body)
                    true
                }
            })
        }

    private fun prettyJson(raw: String): String = try {
        JSONObject(raw).toString(2)
    } catch (_: Exception) {
        raw
    }
}
