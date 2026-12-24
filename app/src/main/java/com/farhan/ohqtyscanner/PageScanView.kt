package com.farhan.ohqtyscanner

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator

/** Animasi pindai: lembar halaman, sinar menyapu, dan baris yang menyala saat terbaca. */
class PageScanView(context: Context, private val accent: Int) : View(context) {
    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var progress = 0f
    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1400
        repeatCount = ValueAnimator.INFINITE
        repeatMode = ValueAnimator.REVERSE
        interpolator = AccelerateDecelerateInterpolator()
        addUpdateListener { progress = it.animatedValue as Float; invalidate() }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); animator.start() }
    override fun onDetachedFromWindow() { animator.cancel(); super.onDetachedFromWindow() }

    private fun tint(alpha: Int) = Color.argb(alpha, Color.red(accent), Color.green(accent), Color.blue(accent))

    override fun onDraw(canvas: Canvas) {
        val page = RectF(10 * d, 3 * d, width - 10 * d, height - 3 * d)
        paint.shader = null
        paint.style = Paint.Style.FILL
        paint.color = tint(18)
        canvas.drawRoundRect(page, 8 * d, 8 * d, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.2f * d
        paint.color = tint(110)
        canvas.drawRoundRect(page, 8 * d, 8 * d, paint)

        val beam = page.top + 6 * d + (page.height() - 12 * d) * progress
        paint.style = Paint.Style.FILL
        val widths = floatArrayOf(0.85f, 0.6f, 0.75f, 0.5f, 0.7f)
        val gap = page.height() / (widths.size + 1)
        widths.forEachIndexed { i, w ->
            val y = page.top + gap * (i + 1)
            val left = page.left + 9 * d
            paint.color = tint(if (y < beam) 220 else 70)
            canvas.drawRoundRect(RectF(left, y - 1.5f * d, left + (page.width() - 18 * d) * w, y + 1.5f * d),
                2 * d, 2 * d, paint)
        }

        paint.shader = LinearGradient(0f, beam - 14 * d, 0f, beam, tint(0), tint(80), Shader.TileMode.CLAMP)
        canvas.drawRect(page.left, maxOf(page.top, beam - 14 * d), page.right, beam, paint)
        paint.shader = null
        paint.color = accent
        canvas.drawRoundRect(RectF(2 * d, beam - d, width - 2 * d, beam + d), d, d, paint)
    }
}
