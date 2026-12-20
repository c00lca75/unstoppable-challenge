package io.frostun.wallet

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.View
import android.view.animation.LinearInterpolator

/**
 * Thin editorial "privacy ribbon": a hairline with a slow luminous dot,
 * representing the shielded pool. Decorative only.
 */
class LedgerRibbonView(context: Context) : View(context) {
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = androidx.core.content.ContextCompat.getColor(context, R.color.fw_s3)
        strokeWidth = 1f
    }
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2f
        strokeCap = Paint.Cap.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = androidx.core.content.ContextCompat.getColor(context, R.color.fw_accent)
    }

    private var phase = 0f
    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 3200
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        animator.start()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val y = height / 2f
        if (w <= 0f) return
        canvas.drawLine(0f, y, w, y, linePaint)

        val x = phase * w
        val tail = w * 0.22f
        val start = (x - tail).coerceAtLeast(0f)
        trailPaint.shader = LinearGradient(
            start, y, x, y,
            (dotPaint.color and 0x00FFFFFF).let { rgb -> intArrayOf(rgb, rgb or 0x55000000, rgb) },
            floatArrayOf(0f, 0.75f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawLine(start, y, x, y, trailPaint)
        trailPaint.shader = null
        canvas.drawCircle(x, y, 2.4f, dotPaint)
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!animator.isRunning) animator.start()
    }
}
