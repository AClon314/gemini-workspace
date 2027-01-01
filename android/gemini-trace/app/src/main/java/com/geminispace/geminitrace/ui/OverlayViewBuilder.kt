package com.geminispace.geminitrace.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.geminispace.geminitrace.data.ActivityCallRecord
import com.geminispace.geminitrace.data.CallStatus
import com.geminispace.geminitrace.data.ClusterView
import com.geminispace.geminitrace.data.ConnectionState
import com.geminispace.geminitrace.data.SessionClusterer
import com.geminispace.geminitrace.data.StreamUiState
import org.json.JSONObject

data class OverlayPalette(
    val isDark: Boolean,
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
                // OLED pure black theme
                OverlayPalette(
                    isDark = true,
                    surface = Color.parseColor("#FF000000"),
                    tonal = Color.parseColor("#FF121315"),
                    card = Color.parseColor("#FF000000"),
                    border = Color.parseColor("#FF2C2F33"),
                    text = Color.parseColor("#FFF5F5F5"),
                    muted = Color.parseColor("#FFA0A6AD"),
                    accent = Color.parseColor("#FFA8C7FA"),
                    accentSoft = Color.parseColor("#FF0842A0"),
                    accentText = Color.parseColor("#FFD3E3FD"),
                    ok = Color.parseColor("#FF6DD58C"),
                    okSoft = Color.parseColor("#FF0E2B19"),
                    err = Color.parseColor("#FFF2B8B5"),
                    errSoft = Color.parseColor("#FF3B1412"),
                    warn = Color.parseColor("#FFFDD663"),
                    codeBg = Color.parseColor("#FF0A0A0A"),
                )
            } else {
                // Pure white high-contrast theme (E-Ink / 水墨屏 friendly)
                OverlayPalette(
                    isDark = false,
                    surface = Color.parseColor("#FFFFFFFF"),
                    tonal = Color.parseColor("#FFF0F0F0"),
                    card = Color.parseColor("#FFFFFFFF"),
                    border = Color.parseColor("#FFBDBDBD"),
                    text = Color.parseColor("#FF000000"),
                    muted = Color.parseColor("#FF3F3F3F"),
                    accent = Color.parseColor("#FF0B57D0"),
                    accentSoft = Color.parseColor("#FFE4EEFF"),
                    accentText = Color.parseColor("#FF000000"),
                    ok = Color.parseColor("#FF0D5C24"),
                    okSoft = Color.parseColor("#FFE8F5EC"),
                    err = Color.parseColor("#FFA51B14"),
                    errSoft = Color.parseColor("#FFFCEAE8"),
                    warn = Color.parseColor("#FF8F4B00"),
                    codeBg = Color.parseColor("#FFF6F6F6"),
                )
            }
        }
    }
}

enum class TraceScope {
    THIS_TURN,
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

    fun dotView(color: Int, sizeDp: Int = 8, pulsing: Boolean = false): View = View(context).apply {
        val sz = dp(sizeDp)
        layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
        if (pulsing) {
            M3Motion.attachBreathingPulse(this)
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
            hasActiveScope -> "追踪"
            state.calls.isNotEmpty() -> "${state.calls.size} 条"
            else -> "追踪"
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

        // Material Design 3 48dp touch target wrapper around a compact 32dp visual pill
        // so it aligns cleanly with Gemini's native top-bar icons without sacrificing tap ergonomics.
        val visualPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            minimumHeight = dp(32)
            minimumWidth = dp(58)
            background = roundedBg(p.surface, p.border, 16)
            elevation = if (p.isDark) dp(3).toFloat() else 0f
            setPadding(dp(11), dp(5), dp(12), dp(5))

            addView(dotView(dotColor, 7, pulsing = runningForDot > 0))

            addView(TextView(context).apply {
                text = label
                setTextColor(p.text)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                fontFeatureSettings = "tnum"
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = textMaxWidth
                setPadding(dp(7), 0, 0, 0)
            })
        }

        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            minimumWidth = dp(64)
            setPadding(0, dp(4), 0, dp(4))
            setOnClickListener { onToggleExpand() }
            addView(visualPill)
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
        onSelectionActive: (Boolean) -> Unit = {},
        onOpenFullDrawer: () -> Unit,
        onEmergencyKill: (() -> Unit)? = null,
    ): LinearLayout {
        val p = OverlayPalette.forContext(context)
        // Strictly scope live execution canvas to THIS single turn only (never mix earlier turns)
        val visibleCalls = state.calls.filter { call ->
            (activeTurnHash != null && call.binding?.turnHash == activeTurnHash) ||
                call.id > streamingBaselineCallId ||
                call.status == CallStatus.RUNNING
        }.take(20)

        val turnRunningCount = visibleCalls.count { it.status == CallStatus.RUNNING }
        val dotColor = when {
            turnRunningCount > 0 -> p.accent
            state.connectionState == ConnectionState.CONNECTED -> p.ok
            else -> p.warn
        }

        val headerTitle = when {
            turnRunningCount > 0 -> "执行中 · $turnRunningCount"
            else -> "追踪 · ${visibleCalls.size}"
        }

        val maxScrollBody = (maxCanvasHeightPx - dp(52)).coerceAtLeast(dp(84))

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(p.surface, p.border, 20)
            elevation = if (p.isDark) dp(2).toFloat() else 0f
            layoutParams = ViewGroup.LayoutParams(canvasWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT)

            // Whisper-clean single-action header bar (entire header opens full drawer)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(10), dp(12), dp(8))
                setOnClickListener { onOpenFullDrawer() }

                addView(dotView(dotColor, 7, pulsing = turnRunningCount > 0))

                addView(TextView(context).apply {
                    text = headerTitle
                    setTextColor(p.text)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    fontFeatureSettings = "tnum"
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(8)
                    }
                })

                if (toksPerSec != null && toksPerSec > 0.1) {
                    addView(TextView(context).apply {
                        text = formatToksPerSec(toksPerSec)
                        setTextColor(p.accent)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        typeface = Typeface.MONOSPACE
                        fontFeatureSettings = "tnum"
                        background = roundedBg(p.tonal, p.border, 10)
                        setPadding(dp(7), dp(3), dp(7), dp(3))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { marginEnd = dp(6) }
                    })
                }

                if (turnRunningCount > 0 && onEmergencyKill != null) {
                    addView(emergencyKillPill(p, onEmergencyKill))
                }

                addView(TextView(context).apply {
                    text = "›"
                    setTextColor(p.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    setPadding(dp(4), 0, dp(2), 0)
                })
            })

            val body = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, dp(12), dp(12))
            }

            for ((idx, call) in visibleCalls.withIndex()) {
                val isTop = idx == 0
                val seqNum = visibleCalls.size - idx
                val elapsed = if (call.status == CallStatus.RUNNING) {
                    liveElapsedMs[call.id] ?: call.durationMs
                } else {
                    call.durationMs
                }
                body.addView(
                    buildLiveExecutionRow(
                        call = call,
                        seqNum = seqNum,
                        isLatest = isTop,
                        expanded = expandedCallId == call.id,
                        elapsedMs = elapsed,
                        revealLimit = revealChars[call.id],
                        cursorVisible = cursorVisible,
                        p = p,
                        onClick = { onToggleCall(call.id) },
                        onSelectionActive = onSelectionActive,
                    ),
                )
            }

            addView(object : ScrollView(context) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val constrained = MeasureSpec.makeMeasureSpec(maxScrollBody, MeasureSpec.AT_MOST)
                    super.onMeasure(widthMeasureSpec, constrained)
                }
            }.apply {
                tag = TAG_LIVE_CANVAS_SCROLL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                addView(body)
            })
        }
    }

    private fun formatSingleLineMetrics(durationText: String, toksPerSec: Double?): String {
        val speed = toksPerSec?.takeIf { it > 0.1 }
        return if (speed != null) "$durationText · ${formatToksPerSec(speed)}" else durationText
    }

    private fun buildLiveExecutionRow(
        call: ActivityCallRecord,
        seqNum: Int,
        isLatest: Boolean,
        expanded: Boolean,
        elapsedMs: Long,
        revealLimit: Int?,
        cursorVisible: Boolean,
        p: OverlayPalette,
        onClick: () -> Unit,
        onSelectionActive: (Boolean) -> Unit = {},
    ): LinearLayout {
        val isRunning = call.status == CallStatus.RUNNING
        val (glyph, glyphColor) = when (call.status) {
            CallStatus.RUNNING -> Pair("●", p.accent)
            CallStatus.OK -> Pair("✓", p.ok)
            CallStatus.ERROR -> Pair("✕", p.err)
        }
        val argSummary = formatPiCommandLine(call)
        val metricsLine = formatSingleLineMetrics(SessionClusterer.formatDuration(elapsedMs), call.toksPerSec)
        val rowBg = if (isRunning) p.tonal else p.card
        val rowBorder = if (isRunning) p.accent else p.border

        // 1. Completed & collapsed: ultra-compact single-line row (tool_name + textarea + single-line ms/tok/s)
        if (!isRunning && !expanded) {
            val inlineText = argSummary.ifBlank {
                call.outputPreview.trim().replace('\n', ' ').take(120)
            }.replace('\n', ' ')

            return LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBg(rowBg, rowBorder, 12)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(5) }
                setPadding(dp(9), dp(7), dp(9), dp(7))
                setOnClickListener { onClick() }

                addView(TextView(context).apply {
                    text = glyph
                    setTextColor(glyphColor)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.DEFAULT_BOLD
                })

                addView(TextView(context).apply {
                    text = "#$seqNum"
                    setTextColor(p.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    typeface = Typeface.MONOSPACE
                    fontFeatureSettings = "tnum"
                    setPadding(dp(4), 0, 0, 0)
                })

                addView(TextView(context).apply {
                    text = call.tool
                    setTextColor(p.text)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(5), 0, 0, 0)
                })

                addView(TextView(context).apply {
                    text = inlineText
                    setTextColor(p.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f)
                    typeface = Typeface.MONOSPACE
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    if (inlineText.isNotBlank()) {
                        background = roundedBg(p.codeBg, null, 6)
                        setPadding(dp(5), dp(2), dp(5), dp(2))
                    }
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(6)
                        marginEnd = dp(6)
                    }
                })

                addView(TextView(context).apply {
                    text = metricsLine
                    setTextColor(p.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.2f)
                    typeface = Typeface.MONOSPACE
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                })
            }
        }

        // 2. Completed & expanded: stays in floating overlay with drag-to-select partial text + inline copy bar
        if (!isRunning && expanded) {
            val fullText = buildString {
                if (argSummary.isNotBlank()) {
                    append(argSummary)
                }
                if (call.outputPreview.isNotBlank()) {
                    if (isNotEmpty()) append("\n")
                    append(call.outputPreview.trim().take(1200))
                }
            }.ifBlank { call.argsJson.take(1200) }

            return LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg(rowBg, p.accent, 14)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(6) }
                setPadding(dp(10), dp(8), dp(10), dp(8))

                // Header (click to collapse)
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setOnClickListener {
                        onSelectionActive(false)
                        onClick()
                    }

                    addView(TextView(context).apply {
                        text = glyph
                        setTextColor(glyphColor)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        typeface = Typeface.DEFAULT_BOLD
                    })

                    addView(TextView(context).apply {
                        text = "#$seqNum"
                        setTextColor(p.muted)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                        typeface = Typeface.MONOSPACE
                        fontFeatureSettings = "tnum"
                        setPadding(dp(5), 0, 0, 0)
                    })

                    addView(TextView(context).apply {
                        text = call.tool
                        setTextColor(p.text)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginStart = dp(6)
                            marginEnd = dp(6)
                        }
                    })

                    addView(TextView(context).apply {
                        text = metricsLine
                        setTextColor(p.muted)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                        typeface = Typeface.MONOSPACE
                        fontFeatureSettings = "tnum"
                        maxLines = 1
                    })

                    addView(TextView(context).apply {
                        text = "▴"
                        setTextColor(p.muted)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        setPadding(dp(6), 0, 0, 0)
                    })
                })

                // Overlay-safe partial text selection (drag or tap word, no native ActionMode/Activity needed)
                var selStart = -1
                var selEnd = -1
                val highlightColor = if (p.isDark) Color.parseColor("#665E97F6") else Color.parseColor("#550B57D0")
                lateinit var selectionHint: TextView
                lateinit var copySelBtn: TextView

                fun updateSelectionUi(tv: TextView) {
                    val hasRange = selStart >= 0 && selEnd > selStart && selEnd <= fullText.length
                    if (hasRange) {
                        val spannable = SpannableString(fullText)
                        spannable.setSpan(
                            BackgroundColorSpan(highlightColor),
                            selStart,
                            selEnd,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                        )
                        tv.text = spannable
                        selectionHint.text = "已选 ${selEnd - selStart} 字"
                        copySelBtn.visibility = View.VISIBLE
                        onSelectionActive(true)
                    } else {
                        tv.text = fullText
                        selectionHint.text = "拖动可局部选字"
                        copySelBtn.visibility = View.GONE
                        onSelectionActive(false)
                    }
                }

                val selectableTv = TextView(context).apply {
                    text = fullText
                    setTextColor(p.text)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
                    typeface = Typeface.MONOSPACE
                    background = roundedBg(p.codeBg, p.border, 10)
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                    maxLines = 24
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(6) }

                    var anchorIdx = -1
                    var dragged = false
                    setOnTouchListener { v, ev ->
                        val tv = v as TextView
                        val idx = tv.getOffsetForPosition(ev.x, ev.y).coerceIn(0, fullText.length)
                        when (ev.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                tv.parent?.requestDisallowInterceptTouchEvent(true)
                                anchorIdx = idx
                                dragged = false
                                onSelectionActive(true)
                                true
                            }
                            MotionEvent.ACTION_MOVE -> {
                                if (anchorIdx >= 0 && idx != anchorIdx) {
                                    dragged = true
                                    selStart = minOf(anchorIdx, idx)
                                    selEnd = maxOf(anchorIdx, idx)
                                    updateSelectionUi(tv)
                                }
                                true
                            }
                            MotionEvent.ACTION_UP -> {
                                tv.parent?.requestDisallowInterceptTouchEvent(false)
                                if (!dragged && fullText.isNotEmpty()) {
                                    // Single tap selects token/word under finger (or clears if tapping inside active selection)
                                    if (selStart in 0 until selEnd && idx in selStart until selEnd) {
                                        selStart = -1
                                        selEnd = -1
                                    } else {
                                        val pIdx = idx.coerceIn(0, fullText.length - 1)
                                        var s = pIdx
                                        var e = pIdx + 1
                                        while (s > 0 && !fullText[s - 1].isWhitespace()) s--
                                        while (e < fullText.length && !fullText[e].isWhitespace()) e++
                                        selStart = s
                                        selEnd = e
                                    }
                                    updateSelectionUi(tv)
                                }
                                true
                            }
                            MotionEvent.ACTION_CANCEL -> {
                                tv.parent?.requestDisallowInterceptTouchEvent(false)
                                true
                            }
                            else -> false
                        }
                    }
                }
                addView(selectableTv)

                // Inline action strip for partial copy / full copy / collapse
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(6) }

                    selectionHint = TextView(context).apply {
                        text = "拖动可局部选字"
                        setTextColor(p.muted)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.2f)
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    addView(selectionHint)

                    copySelBtn = TextView(context).apply {
                        text = "复制选中"
                        visibility = View.GONE
                        setTextColor(p.accentText)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        background = roundedBg(p.accentSoft, null, 10)
                        setPadding(dp(8), dp(4), dp(8), dp(4))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { marginEnd = dp(6) }
                        setOnClickListener {
                            if (selStart >= 0 && selEnd > selStart && selEnd <= fullText.length) {
                                val snippet = fullText.substring(selStart, selEnd)
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("Gemini Trace Selection", snippet))
                                Toast.makeText(context, "已复制选中内容", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    addView(copySelBtn)

                    addView(TextView(context).apply {
                        text = "复制全部"
                        setTextColor(p.text)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f)
                        background = roundedBg(p.tonal, p.border, 10)
                        setPadding(dp(8), dp(4), dp(8), dp(4))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { marginEnd = dp(6) }
                        setOnClickListener {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("Gemini Trace Call", fullText))
                            Toast.makeText(context, "已复制全部", Toast.LENGTH_SHORT).show()
                        }
                    })

                    addView(TextView(context).apply {
                        text = "收起"
                        setTextColor(p.muted)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f)
                        background = roundedBg(p.tonal, p.border, 10)
                        setPadding(dp(8), dp(4), dp(8), dp(4))
                        setOnClickListener {
                            onSelectionActive(false)
                            onClick()
                        }
                    })
                })
            }
        }

        // 3. Running call: keep current multi-line layout, with single-line metrics (no ms/tok/s wrap)
        val fullStreamText = buildString {
            if (argSummary.isNotBlank()) {
                append(argSummary)
            }
        }
        val shownText = if (fullStreamText.isBlank()) {
            ""
        } else if (revealLimit != null && revealLimit < fullStreamText.length) {
            fullStreamText.take(revealLimit) + if (cursorVisible) "▍" else ""
        } else {
            fullStreamText + if (cursorVisible) " ▍" else ""
        }

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(rowBg, rowBorder, 14)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(6) }
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener { onClick() }

            // Compact tool title + single-line right-aligned metrics (no wrap)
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
                    text = "#$seqNum"
                    setTextColor(p.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    typeface = Typeface.MONOSPACE
                    fontFeatureSettings = "tnum"
                    setPadding(dp(5), 0, 0, 0)
                })

                addView(TextView(context).apply {
                    text = call.tool
                    setTextColor(p.text)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(6)
                        marginEnd = dp(8)
                    }
                })

                addView(TextView(context).apply {
                    text = metricsLine
                    setTextColor(p.accent)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f)
                    typeface = Typeface.MONOSPACE
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                })
            })

            if (shownText.isNotBlank()) {
                addView(TextView(context).apply {
                    text = shownText
                    setTextColor(p.text)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
                    typeface = Typeface.MONOSPACE
                    background = roundedBg(p.codeBg, null, 10)
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                    maxLines = if (expanded) 24 else 5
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
            if (path != null) return path.substringAfterLast('/')
            val summary = obj.optString("toolSummary").takeIf { it.isNotBlank() }
            if (summary != null) return summary
            SessionClusterer.extractArgHint(call.argsJson).takeIf { it.isNotBlank() && it != call.tool } ?: ""
        } catch (_: Exception) {
            SessionClusterer.extractArgHint(call.argsJson).takeIf { it.isNotBlank() && it != call.tool } ?: ""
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
        onSelectScope: (TraceScope) -> Unit,
        onOpenSettings: () -> Unit,
        onCollapse: () -> Unit,
        onPinSession: (String?) -> Unit,
        onShowAll: () -> Unit,
        onToggleCall: (Long) -> Unit,
        onEmergencyKill: (() -> Unit)? = null,
    ): LinearLayout {
        val p = OverlayPalette.forContext(context)
        val screenWidth = context.resources.displayMetrics.widthPixels
        val screenHeight = context.resources.displayMetrics.heightPixels
        val drawerWidth = minOf(dp(380), (screenWidth * 0.94f).toInt())
        val maxBodyHeight = (screenHeight * 0.58f).toInt()

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(p.surface, p.border, 20)
            elevation = if (p.isDark) dp(10).toFloat() else 0f
            layoutParams = ViewGroup.LayoutParams(drawerWidth, ViewGroup.LayoutParams.WRAP_CONTENT)

            // Header: connection dot merged into title, compact settings & close buttons
            val connDotColor = when (state.connectionState) {
                ConnectionState.CONNECTED -> if (cluster.runningCallCount > 0) p.accent else p.ok
                ConnectionState.CONNECTING, ConnectionState.RECONNECTING -> p.warn
                ConnectionState.UNAUTHORIZED, ConnectionState.ERROR -> p.err
                ConnectionState.IDLE -> p.muted
            }
            val connWarnSuffix = when (state.connectionState) {
                ConnectionState.CONNECTING, ConnectionState.RECONNECTING -> " · 连接中"
                ConnectionState.UNAUTHORIZED -> " · 需鉴权"
                ConnectionState.ERROR -> " · 离线"
                else -> ""
            }
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
                setPadding(dp(14), dp(6), dp(8), dp(6))

                addView(dotView(connDotColor, 8, pulsing = cluster.runningCallCount > 0))

                addView(TextView(context).apply {
                    text = "Gemini Trace$connWarnSuffix"
                    setTextColor(p.text)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(8)
                    }
                })

                if (cluster.runningCallCount > 0 && onEmergencyKill != null) {
                    addView(emergencyKillPill(p, onEmergencyKill))
                }

                addView(TextView(context).apply {
                    text = "⚙"
                    contentDescription = "设置"
                    gravity = Gravity.CENTER
                    minimumWidth = dp(40)
                    minimumHeight = dp(40)
                    setTextColor(p.text)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    background = roundedBg(p.tonal, if (p.isDark) null else p.border, 20)
                    layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginStart = dp(6) }
                    setOnClickListener { onOpenSettings() }
                })

                addView(TextView(context).apply {
                    text = "✕"
                    contentDescription = "关闭"
                    gravity = Gravity.CENTER
                    minimumWidth = dp(40)
                    minimumHeight = dp(40)
                    setTextColor(p.text)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    background = roundedBg(p.tonal, if (p.isDark) null else p.border, 20)
                    layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginStart = dp(6) }
                    setOnClickListener { onCollapse() }
                })
            })

            // Scope tabs: This Turn · All
            val turnCalls = if (activeTurnHash != null) {
                state.calls.filter { it.binding?.turnHash == activeTurnHash }
            } else {
                emptyList()
            }

            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(12), 0, dp(12), dp(8))

                val turnLabel = if (turnCalls.isNotEmpty()) "单次 (${turnCalls.size})" else "单次"
                val allLabel = if (state.calls.isNotEmpty()) "全部 (${state.calls.size})" else "全部"

                addView(chipButton(turnLabel, scope == TraceScope.THIS_TURN, p) {
                    onSelectScope(TraceScope.THIS_TURN)
                })
                addView(chipButton(allLabel, scope == TraceScope.ALL, p) {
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

            // Calls list (scoped by Turn / All)
            val visibleCalls = when (scope) {
                TraceScope.THIS_TURN -> turnCalls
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
                    TraceScope.THIS_TURN -> "本轮暂无工具调用"
                    TraceScope.ALL -> if (state.connectionState == ConnectionState.CONNECTED) {
                        "暂无工具调用"
                    } else {
                        "未连接"
                    }
                }
                listContainer.addView(TextView(context).apply {
                    text = emptyMsg
                    setTextColor(p.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(18), dp(12), dp(18))
                })
            } else {
                val shown = visibleCalls.take(30)
                for ((idx, call) in shown.withIndex()) {
                    val seqNum = if (scope == TraceScope.THIS_TURN) shown.size - idx else null
                    listContainer.addView(
                        buildCallCard(call, expandedCallId == call.id, p, seqNum = seqNum) { onToggleCall(call.id) },
                    )
                }
            }

            addView(object : ScrollView(context) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val constrained = MeasureSpec.makeMeasureSpec(maxBodyHeight, MeasureSpec.AT_MOST)
                    super.onMeasure(widthMeasureSpec, constrained)
                }
            }.apply {
                tag = TAG_DRAWER_SCROLL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                addView(listContainer)
            })
        }
    }

    private fun emergencyKillPill(p: OverlayPalette, onEmergencyKill: () -> Unit): TextView {
        var armed = false
        return TextView(context).apply {
            text = "急停"
            setTextColor(p.err)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = roundedBg(p.errSoft, p.err, 12)
            setPadding(dp(9), dp(4), dp(9), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6) }
            setOnClickListener {
                if (!armed) {
                    armed = true
                    text = "确认急停?"
                    postDelayed({
                        if (armed) {
                            armed = false
                            text = "急停"
                        }
                    }, 3_500L)
                } else {
                    armed = false
                    text = "停止中…"
                    isEnabled = false
                    onEmergencyKill()
                }
            }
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

    private fun buildMetricsColumn(
        durationText: String,
        toksPerSec: Double?,
        isRunning: Boolean,
        p: OverlayPalette,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.END
        addView(TextView(context).apply {
            text = durationText
            setTextColor(if (isRunning) p.accent else p.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            gravity = Gravity.END
        })
        val speed = toksPerSec?.takeIf { it > 0.1 }
        if (speed != null) {
            addView(TextView(context).apply {
                text = formatToksPerSec(speed)
                setTextColor(p.muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
                gravity = Gravity.END
            })
        }
    }

    private fun buildCallCard(
        call: ActivityCallRecord,
        expanded: Boolean,
        p: OverlayPalette,
        seqNum: Int? = null,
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

                if (seqNum != null) {
                    addView(TextView(context).apply {
                        text = "#$seqNum"
                        setTextColor(p.muted)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                        typeface = Typeface.MONOSPACE
                        fontFeatureSettings = "tnum"
                        setPadding(0, 0, dp(6), 0)
                    })
                }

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

                val durText = if (call.status == CallStatus.RUNNING) "running" else SessionClusterer.formatDuration(call.durationMs)
                addView(buildMetricsColumn(
                    durationText = durText,
                    toksPerSec = call.toksPerSec,
                    isRunning = call.status == CallStatus.RUNNING,
                    p = p,
                ))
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

            val clipLabel = "$toolName · $title"
            val displayBody = if (body.length > 4_000) "${body.take(4_000)}\n…" else body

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
                    text = "复制"
                    setTextColor(p.accent)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    background = roundedBg(p.tonal, p.border, 8)
                    setPadding(dp(7), dp(2), dp(7), dp(2))
                    setOnClickListener { view ->
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText(clipLabel, body))
                        val tv = view as TextView
                        tv.text = "已复制"
                        tv.postDelayed({ tv.text = "复制" }, 1_200L)
                    }
                })
            })

            addView(TextView(context).apply {
                text = displayBody
                setTextColor(p.text)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.MONOSPACE
                setLineSpacing(dp(2).toFloat(), 1f)
                setTextIsSelectable(true)
                isFocusable = true
                isFocusableInTouchMode = true
                background = roundedBg(p.codeBg, null, 8)
                setPadding(dp(8), dp(6), dp(8), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(3) }
            })
        }

    private fun prettyJson(raw: String): String = try {
        JSONObject(raw).toString(2)
    } catch (_: Exception) {
        raw
    }

    companion object {
        const val TAG_LIVE_CANVAS_SCROLL = "live_canvas_scroll"
        const val TAG_DRAWER_SCROLL = "drawer_scroll"
    }
}
