package com.farhan.ohqtyscanner

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import kotlin.random.Random

/** Layar pembuka 5 detik: logo DECODEX muncul huruf demi huruf, lalu disambar petir. */
class SplashView(context: Context, private val accent: Int) : View(context) {
    private val logo = Logo.themed(resources, accent)
    private val d = resources.displayMetrics.density
    // Batas kanan tiap huruf D-E-C-O-D-E-X sebagai bagian dari lebar gambar.
    private val edges = floatArrayOf(0f, 0.22f, 0.32f, 0.43f, 0.57f, 0.66f, 0.76f, 1f)
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val boltPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dst = RectF()
    private val bolt = Path()
    private var ms = 0f
    private var lastShape = -1
    private val animator = ValueAnimator.ofFloat(0f, 5000f).apply {
        duration = 5000L
        interpolator = LinearInterpolator()
        addUpdateListener { ms = it.animatedValue as Float; invalidate() }
    }
    private val finish = Runnable { (parent as? ViewGroup)?.removeView(this) }

    init {
        isClickable = true // sentuhan tidak tembus ke layar di bawahnya
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animator.start()
        postDelayed(finish, 5000L)
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        removeCallbacks(finish)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val w = width * 0.9f
        val h = w * logo.height / logo.width
        dst.set((width - w) / 2f, (height - h) / 2f, (width + w) / 2f, (height + h) / 2f)

        // Huruf ke-i mulai muncul di detik 0,3 + 0,4 x i.
        for (i in 0 until 7) {
            val t = ((ms - 300f - i * 400f) / 350f).coerceIn(0f, 1f)
            if (t <= 0f) continue
            val left = dst.left + w * edges[i]
            val right = dst.left + w * edges[i + 1]
            canvas.save()
            canvas.clipRect(left, dst.top, right, dst.bottom)
            canvas.translate(0f, (1f - t) * 18f * d)
            bitmapPaint.alpha = (255 * t).toInt()
            canvas.drawBitmap(logo, null, dst, bitmapPaint)
            canvas.restore()
        }

        // Petir setelah semua huruf muncul.
        if (ms < 3300f) return
        val frame = (ms / 90f).toInt()
        if (frame % 6 >= 4) return // jeda singkat supaya berkedip
        if (frame != lastShape) {
            lastShape = frame
            shape()
        }
        boltPaint.color = accent; boltPaint.alpha = 100; boltPaint.strokeWidth = 7f * d
        canvas.drawPath(bolt, boltPaint)
        boltPaint.color = Color.WHITE; boltPaint.alpha = 230; boltPaint.strokeWidth = 1.6f * d
        canvas.drawPath(bolt, boltPaint)
    }

    private fun shape() {
        bolt.reset()
        repeat(3) {
            var x = dst.left + dst.width() * Random.nextFloat()
            var y = dst.top - 40f * d
            bolt.moveTo(x, y)
            while (y < dst.bottom + 20f * d) {
                x += (Random.nextFloat() - 0.5f) * 40f * d
                y += (dst.height() + 60f * d) / 7f
                bolt.lineTo(x, y)
            }
        }
    }
}
