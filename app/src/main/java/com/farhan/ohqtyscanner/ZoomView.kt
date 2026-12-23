package com.farhan.ohqtyscanner

import android.content.Context
import android.graphics.*
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View

/** Lihat detail foto: cubit untuk zoom, geser untuk pindah, ketuk dua kali untuk zoom cepat. */
class ZoomView(context: Context, initial: Bitmap) : View(context) {
    var bitmap: Bitmap = initial
        set(value) { field = value; invalidate() }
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

    companion object {
        /** Unsharp mask 3x3: menegaskan tepi serat. Detail yang hilang karena buram tidak bisa kembali. */
        fun sharpen(src: Bitmap, amount: Float = 1.2f): Bitmap {
            val w = src.width
            val h = src.height
            val input = IntArray(w * h)
            src.getPixels(input, 0, w, 0, 0, w, h)
            val out = input.copyOf()
            for (y in 1 until h - 1) for (x in 1 until w - 1) {
                val i = y * w + x
                var result = 0xFF shl 24
                for (shift in intArrayOf(16, 8, 0)) {
                    var sum = 0
                    for (dy in -1..1) for (dx in -1..1) sum += (input[i + dy * w + dx] shr shift) and 0xFF
                    val c = (input[i] shr shift) and 0xFF
                    val v = (c + amount * (c - sum / 9f)).toInt().coerceIn(0, 255)
                    result = result or (v shl shift)
                }
                out[i] = result
            }
            return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
        }
    }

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
