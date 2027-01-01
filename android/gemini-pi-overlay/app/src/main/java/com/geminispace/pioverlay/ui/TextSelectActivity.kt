package com.geminispace.pioverlay.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Lightweight translucent floating sheet hosted in a real Activity (with DecorView)
 * so Android renders native left/right teardrop selection handles and the native
 * floating ActionMode toolbar (Copy, Select All, Share, etc.), which Android blocks
 * on TYPE_ACCESSIBILITY_OVERLAY windows.
 */
class TextSelectActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        renderIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        renderIntent(intent)
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun renderIntent(intent: Intent) {
        val title = intent.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: "Gemini Trace"
        val body = intent.getStringExtra(EXTRA_BODY) ?: ""
        val p = OverlayPalette.forContext(this)
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        fun rounded(fill: Int, stroke: Int? = null, radiusDp: Int = 16): GradientDrawable =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radiusDp * density
                setColor(fill)
                if (stroke != null) setStroke(dp(1), stroke)
            }

        val maxCardWidth = minOf(dp(420), (resources.displayMetrics.widthPixels * 0.94f).toInt())
        val maxBodyHeight = (resources.displayMetrics.heightPixels * 0.62f).toInt()

        val root = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setPadding(dp(12), dp(24), dp(12), dp(24))
            setOnClickListener { finish() }
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(p.surface, p.border, 20)
            elevation = dp(12).toFloat()
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                maxCardWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )

            // Header bar
            addView(LinearLayout(this@TextSelectActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(10), dp(10), dp(8))

                addView(LinearLayout(this@TextSelectActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(8)
                    }
                    addView(TextView(this@TextSelectActivity).apply {
                        text = title
                        setTextColor(p.text)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    addView(TextView(this@TextSelectActivity).apply {
                        text = "长按文字可拖动左右选区柄（复制 / 全选 / 分享）"
                        setTextColor(p.muted)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                })

                addView(TextView(this@TextSelectActivity).apply {
                    text = "复制全部"
                    setTextColor(p.accent)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    background = rounded(p.accentSoft, null, 12)
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    setOnClickListener { view ->
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText(title, body))
                        val tv = view as TextView
                        tv.text = "已复制"
                        tv.postDelayed({ tv.text = "复制全部" }, 1_200L)
                    }
                })

                addView(TextView(this@TextSelectActivity).apply {
                    text = "✕"
                    gravity = Gravity.CENTER
                    setTextColor(p.text)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    background = rounded(p.tonal, null, 20)
                    layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                        marginStart = dp(8)
                    }
                    setOnClickListener { finish() }
                })
            })

            // Scrollable native selectable TextView (real Activity DecorView -> full native handles & floating toolbar)
            val scrollView = object : ScrollView(this@TextSelectActivity) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val constrained = MeasureSpec.makeMeasureSpec(maxBodyHeight, MeasureSpec.AT_MOST)
                    super.onMeasure(widthMeasureSpec, constrained)
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    setMargins(dp(12), 0, dp(12), dp(12))
                }
                background = rounded(p.codeBg, p.border, 12)
                isFillViewport = true

                addView(TextView(this@TextSelectActivity).apply {
                    text = body
                    setTextColor(p.text)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = Typeface.MONOSPACE
                    setLineSpacing(dp(3).toFloat(), 1f)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    setTextIsSelectable(true)
                    isFocusable = true
                    isFocusableInTouchMode = true
                })
            }
            addView(scrollView)
        }

        root.addView(card)
        setContentView(root)
    }

    companion object {
        private const val EXTRA_TITLE = "extra_title"
        private const val EXTRA_BODY = "extra_body"

        fun launch(context: Context, title: String, body: String) {
            val intent = Intent(context, TextSelectActivity::class.java).apply {
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_BODY, body)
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
