package com.farhan.ohqtyscanner

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.widget.ImageView
import kotlin.random.Random

/** Logo dengan kilatan petir singkat tiap ~2 detik. Di sela kilatan tidak menggambar ulang. */
class LightningLogoView(context: Context, private val accent: Int) : ImageView(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val bolts = listOf(Path(), Path())
    private var framesLeft = 0
    private val d = resources.displayMetrics.density

    private val tick = object : Runnable {
        override fun run() {
            if (framesLeft == 0) framesLeft = 5
            framesLeft--
            if (framesLeft > 0) bolts.forEach { shape(it) }
            invalidate()
            postDelayed(this, if (framesLeft > 0) 60L else Random.nextLong(1600L, 2800L))
        }
    }

    private fun shape(path: Path) {
        path.reset()
        if (width == 0 || height == 0) return
        var x = width * (0.08f + Random.nextFloat() * 0.84f)
        var y = 0f
        path.moveTo(x, y)
        while (y < height) {
            x += (Random.nextFloat() - 0.5f) * 30f * d
            y += height / 6f
            path.lineTo(x, y)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (framesLeft <= 0) return
        for (bolt in bolts) {
            paint.color = accent; paint.alpha = 90; paint.strokeWidth = 5f * d
            canvas.drawPath(bolt, paint)
            paint.color = Color.WHITE; paint.alpha = 220; paint.strokeWidth = 1.3f * d
            canvas.drawPath(bolt, paint)
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        removeCallbacks(tick)
        framesLeft = 0
        if (visibility == VISIBLE) postDelayed(tick, 900L)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(tick)
        super.onDetachedFromWindow()
    }
}
