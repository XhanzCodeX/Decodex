package com.farhan.ohqtyscanner

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View

/**
 * Overlay layar penuh: layar digelapkan, pengguna menyeret kotak untuk memilih
 * bagian yang mau di-scan. Bagian di dalam kotak tetap terang.
 */
class RegionSelectView(
    context: Context,
    private val accent: Int,
    private val hint: String,
    private val onSelected: (Rect) -> Unit
) : View(context) {

    private val d = resources.displayMetrics.density
    private val dim = Paint().apply { color = 0xAA000000.toInt() }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accent; style = Paint.Style.STROKE; strokeWidth = 2.5f * d
    }
    private val fill = Paint().apply { color = (accent and 0x00FFFFFF) or 0x14000000 }
    private val handle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); textSize = 14f * d; textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setShadowLayer(4f * d, 0f, 0f, 0xFF000000.toInt())
    }

    private var sx = 0f; private var sy = 0f
    private var cx = 0f; private var cy = 0f
    private var dragging = false

    private fun sel() = RectF(minOf(sx, cx), minOf(sy, cy), maxOf(sx, cx), maxOf(sy, cy))

    override fun onDraw(c: Canvas) {
        if (!dragging) {
            c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dim)
            c.drawText(hint, width / 2f, height * 0.42f, text)
            return
        }
        val r = sel()
        c.save()
        c.clipOutRect(r)
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dim)
        c.restore()
        c.drawRect(r, fill)
        c.drawRect(r, border)
        val h = 5f * d
        for ((x, y) in listOf(r.left to r.top, r.right to r.top, r.left to r.bottom, r.right to r.bottom))
            c.drawCircle(x, y, h, handle)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { sx = e.x; sy = e.y; cx = e.x; cy = e.y; dragging = true; invalidate() }
            MotionEvent.ACTION_MOVE -> { cx = e.x.coerceIn(0f, width.toFloat()); cy = e.y.coerceIn(0f, height.toFloat()); invalidate() }
            MotionEvent.ACTION_UP -> {
                cx = e.x.coerceIn(0f, width.toFloat()); cy = e.y.coerceIn(0f, height.toFloat())
                val r = sel()
                dragging = false
                if (r.width() < 24 * d || r.height() < 24 * d) { invalidate(); return true }
                // Ubah ke koordinat layar
                val loc = IntArray(2); getLocationOnScreen(loc)
                onSelected(Rect(
                    (r.left + loc[0]).toInt(), (r.top + loc[1]).toInt(),
                    (r.right + loc[0]).toInt(), (r.bottom + loc[1]).toInt()
                ))
            }
            MotionEvent.ACTION_CANCEL -> { dragging = false; invalidate() }
        }
        return true
    }
}
