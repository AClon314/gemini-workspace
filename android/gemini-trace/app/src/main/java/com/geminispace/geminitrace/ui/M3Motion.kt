package com.geminispace.geminitrace.ui

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.view.View
import android.view.animation.PathInterpolator

/**
 * Zero-dependency Material Design 3 motion tokens and helpers for programmatic Views.
 * Uses native Android PathInterpolator (API 21+) and respects system animator scale (API 26+).
 */
object M3Motion {
    // M3 official easing curves (https://m3.material.io/styles/motion/easing-and-duration/tokens-specs)
    val EMPHASIZED_DECELERATE = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)
    val EMPHASIZED_ACCELERATE = PathInterpolator(0.3f, 0f, 0.8f, 0.15f)
    val STANDARD = PathInterpolator(0.2f, 0f, 0f, 1f)
    val STANDARD_ACCELERATE = PathInterpolator(0.3f, 0f, 1f, 1f)

    // Compressed utility durations tuned for a high-frequency developer trace overlay
    const val DRAWER_ENTER_MS = 150L
    const val LIVE_CANVAS_ENTER_MS = 150L
    const val LIVE_CANVAS_EXIT_MS = 100L
    const val PILL_FLING_HIDE_MS = 100L
    const val PILL_FLING_SHOW_MS = 150L
    const val RUNNING_DOT_PULSE_MS = 800L

    fun animatorsEnabled(): Boolean = ValueAnimator.areAnimatorsEnabled()

    /**
     * Attaches a lifecycle-safe alpha breathing pulse to a status dot.
     * Automatically starts on window attach and cancels on detach so no animator leaks.
     */
    fun attachBreathingPulse(view: View) {
        if (!animatorsEnabled()) return
        var pulseAnimator: ObjectAnimator? = null
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                if (!animatorsEnabled()) {
                    v.alpha = 1f
                    return
                }
                pulseAnimator?.cancel()
                pulseAnimator = ObjectAnimator.ofFloat(v, View.ALPHA, 1f, 0.32f).apply {
                    duration = RUNNING_DOT_PULSE_MS
                    interpolator = STANDARD
                    repeatMode = ValueAnimator.REVERSE
                    repeatCount = ValueAnimator.INFINITE
                    start()
                }
            }

            override fun onViewDetachedFromWindow(v: View) {
                pulseAnimator?.cancel()
                pulseAnimator = null
                v.alpha = 1f
            }
        })
    }
}
