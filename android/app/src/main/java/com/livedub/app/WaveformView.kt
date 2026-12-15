package com.livedub.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.sin

/**
 * Animated multi-color audio waveform bars for the LiveDub home hero card.
 * Automatically pauses its animator when hidden or detached to save battery.
 */
class WaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val barCount = 11
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var phase = 0f

    private val animator = ValueAnimator.ofFloat(0f, (2.0 * PI).toFloat()).apply {
        duration = 1400L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }

    private val barColors = intArrayOf(
        0xFF38BDF8.toInt(), // cyan
        0xFF4F9CF9.toInt(),
        0xFFEC4899.toInt(), // pink
        0xFF38BDF8.toInt(),
        0xFF6366F1.toInt(), // indigo
        0xFFEC4899.toInt(),
        0xFF38BDF8.toInt(),
        0xFFA855F7.toInt(), // purple
        0xFFEC4899.toInt(),
        0xFF38BDF8.toInt(),
        0xFFF43F5E.toInt()  // rose
    )

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (isShown && !animator.isStarted) {
            animator.start()
        }
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && isShown) {
            if (!animator.isStarted) animator.start()
        } else {
            animator.cancel()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val slotW = w / barCount
        val barW = slotW * 0.48f
        val radius = barW / 2f
        val minH = h * 0.28f
        val maxH = h * 0.92f
        val cy = h / 2f

        for (i in 0 until barCount) {
            val wave = ((sin((phase - i * 0.55f).toDouble()) + 1.0) * 0.5).toFloat()
            val barH = minH + (maxH - minH) * wave
            val cx = slotW * (i + 0.5f)
            val top = cy - barH / 2f
            val bottom = cy + barH / 2f
            rect.set(cx - barW / 2f, top, cx + barW / 2f, bottom)

            val topColor = barColors[i % barColors.size]
            paint.shader = LinearGradient(
                cx, top, cx, bottom,
                topColor, 0xFF8B5CF6.toInt(),
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(rect, radius, radius, paint)
        }
    }
}
