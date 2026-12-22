package com.farhan.ohqtyscanner

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import kotlin.random.Random

/**
 * Hujan matrix yang ringan: tanpa alokasi per frame, update ~15 fps,
 * otomatis berhenti menggambar saat view tidak terlihat.
 */
class MatrixRainView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val charSize = 11f * density
    private val step = charSize * 1.55f
    private val trailLen = 7
    private val glyphs = "01アイウエオカキクケコ<>|#@{}=+".toCharArray()

    private val head = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = charSize; typeface = Typeface.MONOSPACE
    }
    private val trail = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = charSize; typeface = Typeface.MONOSPACE
    }

    private var drops = FloatArray(0)
    private var speeds = FloatArray(0)
    private var columns = 0

    /** Jeda antar frame (ms). Lebih besar = lebih hemat baterai. */
    var frameDelay = 66L

    init { setColor(Color.rgb(0, 232, 122)) }

    fun setColor(color: Int) {
        head.color = Ui.mix(color, Color.WHITE, 0.55f)
        trail.color = color
        invalidate()
    }

    private val tick = object : Runnable {
        override fun run() {
            if (isShown && columns > 0) { advance(); invalidate() }
            postDelayed(this, frameDelay)
        }
    }

    private fun resetDrop(i: Int, initial: Boolean) {
        val h = height.toFloat()
        drops[i] = if (initial) Random.nextFloat() * h else -Random.nextFloat() * h * 0.6f
        speeds[i] = 0.35f + Random.nextFloat() * 0.9f
    }

    private fun advance() {
        val h = height.toFloat()
        for (i in 0 until columns) {
            drops[i] += step * speeds[i]
            if (drops[i] - trailLen * step > h) resetDrop(i, false)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        columns = (w / step).toInt().coerceAtLeast(1)
        drops = FloatArray(columns)
        speeds = FloatArray(columns)
        for (i in 0 until columns) resetDrop(i, true)
    }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        for (i in 0 until columns) {
            val x = i * step + step * 0.12f
            val y = drops[i]
            if (y in 0f..h) {
                head.alpha = 255
                canvas.drawText(glyphs, Random.nextInt(glyphs.size), 1, x, y, head)
            }
            for (t in 1..trailLen) {
                val ty = y - t * step
                if (ty < 0f || ty > h) continue
                trail.alpha = (190 - t * 25).coerceAtLeast(12)
                canvas.drawText(glyphs, Random.nextInt(glyphs.size), 1, x, ty, trail)
            }
        }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); removeCallbacks(tick); post(tick) }
    override fun onDetachedFromWindow() { removeCallbacks(tick); super.onDetachedFromWindow() }
}
