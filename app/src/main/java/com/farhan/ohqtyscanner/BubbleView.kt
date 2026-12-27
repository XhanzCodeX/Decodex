package com.farhan.ohqtyscanner

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView

/**
 * Bubble floating: badan kaca gelap, cincin gradien yang berputar pelan,
 * dua gelombang pulse yang memancar, dan ikon sparkle vektor.
 * Semua digambar dengan paint yang dibuat sekali (tanpa alokasi per frame).
 */
class BubbleView(context: Context, private var pal: Ui.Palette) : FrameLayout(context) {

    private val d = resources.displayMetrics.density
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.8f * d }
    private val pulsePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.4f * d }
    private val sweepMatrix = Matrix()
    private var sweep: SweepGradient? = null
    private var phase = 0f

    private val icon = IconView(context, IconView.Icon.SPARKLE, pal.accent)
    private val label = TextView(context).apply {
        text = "AI"; textSize = 8.5f; letterSpacing = 0.16f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        gravity = Gravity.CENTER
    }

    /** Radius badan bubble (dp). Sisa ruang di jendela dipakai untuk gelombang pulse. */
    private val bodyR = 29f * d
    private var art = Logo.bubble(resources, pal.accent)
    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    init {
        setWillNotDraw(false)
        applyPalette(pal)
        loopAnimator(2800L, reverse = false) { phase = it; invalidate() }
    }

    fun applyPalette(p: Ui.Palette) {
        pal = p
        art = Logo.bubble(resources, p.accent)
        icon.set(IconView.Icon.SPARKLE, p.accent)
        label.setTextColor(Ui.alpha(p.accent, 200))
        pulsePaint.color = p.accent
        rebuildShaders()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildShaders()
    }

    private fun rebuildShaders() {
        if (width <= 0 || height <= 0) return
        val cx = width / 2f; val cy = height / 2f
        haloPaint.shader = RadialGradient(
            cx, cy, bodyR * 1.55f,
            intArrayOf(Ui.alpha(pal.accent, 70), Ui.alpha(pal.accent, 0)), null, Shader.TileMode.CLAMP
        )
        bodyPaint.shader = LinearGradient(
            cx, cy - bodyR, cx, cy + bodyR, pal.surfaceHi, pal.bgDeep, Shader.TileMode.CLAMP
        )
        sweep = SweepGradient(
            cx, cy,
            intArrayOf(pal.accent, Ui.alpha(pal.accent2, 50), Ui.alpha(pal.accent, 40), pal.accent),
            floatArrayOf(0f, 0.45f, 0.8f, 1f)
        )
        ringPaint.shader = sweep
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f; val cy = height / 2f
        val maxExtra = (width / 2f) - bodyR - 1f * d
        // dua gelombang pulse, berselang setengah siklus
        for (k in 0..1) {
            val t = (phase + k * 0.5f) % 1f
            pulsePaint.alpha = ((1f - t) * 95).toInt()
            canvas.drawCircle(cx, cy, bodyR + maxExtra * t, pulsePaint)
        }
        canvas.drawCircle(cx, cy, bodyR * 1.55f, haloPaint)
        canvas.drawCircle(cx, cy, bodyR, bodyPaint)
        canvas.drawBitmap(art, null, RectF(cx - bodyR, cy - bodyR, cx + bodyR, cy + bodyR), artPaint)
        sweep?.let {
            sweepMatrix.setRotate(phase * 360f, cx, cy); it.setLocalMatrix(sweepMatrix)
        }
        canvas.drawCircle(cx, cy, bodyR - ringPaint.strokeWidth / 2f, ringPaint)
    }
}
