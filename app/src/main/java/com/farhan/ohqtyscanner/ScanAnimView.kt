package com.farhan.ohqtyscanner

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.view.View

/** Foto yang sedang dipindai: garis pindai bergerak + sudut bingkai, warna ikut tema. */
class ScanAnimView(context: Context, private val bitmap: Bitmap, private val accent: Int) : View(context) {
    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var progress = 0f
    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1100
        repeatCount = ValueAnimator.INFINITE
        repeatMode = ValueAnimator.REVERSE
        addUpdateListener { progress = it.animatedValue as Float; invalidate() }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); animator.start() }
    override fun onDetachedFromWindow() { animator.cancel(); super.onDetachedFromWindow() }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val side = minOf(bitmap.width, bitmap.height)
        val src = Rect((bitmap.width - side) / 2, (bitmap.height - side) / 2,
            (bitmap.width + side) / 2, (bitmap.height + side) / 2)
        val inset = 6 * d
        val dst = RectF(inset, inset, w - inset, h - inset)

        canvas.save()
        canvas.clipPath(Path().apply { addRoundRect(dst, 10 * d, 10 * d, Path.Direction.CW) })
        paint.shader = null
        paint.style = Paint.Style.FILL
        paint.alpha = 255
        canvas.drawBitmap(bitmap, src, dst, paint)
        val y = dst.top + dst.height() * progress
        val rgb = accent and 0x00FFFFFF
        paint.shader = LinearGradient(0f, y - 24 * d, 0f, y + 24 * d,
            intArrayOf(rgb, rgb or (0x70 shl 24), rgb), null, Shader.TileMode.CLAMP)
        canvas.drawRect(dst.left, y - 24 * d, dst.right, y + 24 * d, paint)
        paint.shader = null
        paint.color = accent
        canvas.drawRect(dst.left, y - d, dst.right, y + d, paint)
        canvas.restore()

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3 * d
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = accent
        val len = 22 * d
        val e = 2 * d
        for ((x, sx) in listOf(e to 1, w - e to -1)) for ((cy, sy) in listOf(e to 1, h - e to -1)) {
            canvas.drawLine(x, cy, x + sx * len, cy, paint)
            canvas.drawLine(x, cy, x, cy + sy * len, paint)
        }
    }
}
