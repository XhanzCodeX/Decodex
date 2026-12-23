package com.farhan.ohqtyscanner

import android.content.Context
import android.graphics.*
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View

/** Lihat detail foto: cubit untuk zoom, geser untuk pindah, ketuk dua kali untuk zoom cepat. */
class ZoomView(context: Context, private val bitmap: Bitmap) : View(context) {
    private val matrix2 = Matrix()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var scale = 1f
    private var tx = 0f
    private var ty = 0f

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoomTo(scale * d.scaleFactor, d.focusX, d.focusY)
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            tx -= dx
            ty -= dy
            invalidate()
            return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            zoomTo(if (scale > 1.5f) 1f else 3f, e.x, e.y)
            return true
        }
    })

    private fun zoomTo(target: Float, fx: Float, fy: Float) {
        val next = target.coerceIn(1f, 8f)
        val k = next / scale
        // Titik di bawah jari tetap di tempatnya.
        tx = (fx - width / 2f) * (1 - k) + tx * k
        ty = (fy - height / 2f) * (1 - k) + ty * k
        scale = next
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val s = minOf(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height) * scale
        val maxX = maxOf(0f, (bitmap.width * s - width) / 2)
        val maxY = maxOf(0f, (bitmap.height * s - height) / 2)
        tx = tx.coerceIn(-maxX, maxX)
        ty = ty.coerceIn(-maxY, maxY)
        matrix2.setScale(s, s)
        matrix2.postTranslate((width - bitmap.width * s) / 2 + tx, (height - bitmap.height * s) / 2 + ty)
        canvas.drawBitmap(bitmap, matrix2, paint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        pinch.onTouchEvent(e)
        gestures.onTouchEvent(e)
        return true
    }
}
