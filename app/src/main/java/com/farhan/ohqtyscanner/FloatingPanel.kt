package com.farhan.ohqtyscanner

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import kotlin.math.PI
import kotlin.math.sin

/**
 * Panel menu floating: bisa digeser (lewat header), di-resize (grip / pinch).
 * Tampilan: tepi gradien tipis + kilau yang berputar pelan + glow lembut yang "bernapas".
 * Hanya beberapa stroke per frame dan semua shader dibuat sekali.
 */
class FloatingPanel(
    context: Context,
    private val rain: View,
    private val content: View,
    private val grip: View,
    private val baseWidthPx: Int,
    private val cornerPx: Float,
    private val accent: Int,
    private val accent2: Int,
    initialScale: Float,
    private val onScaleChanged: (scale: Float, isFinal: Boolean) -> Unit
) : FrameLayout(context) {

    companion object {
        const val MIN_SCALE = 0.6f
        const val MAX_SCALE = 1.8f
    }

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    var panelScale: Float = initialScale.coerceIn(MIN_SCALE, MAX_SCALE)
        private set

    /** Batas skala atas khusus panel ini (mis. supaya lebar tidak melebihi layar). */
    var maxScale: Float = MAX_SCALE

    var dragging: Boolean = false
        set(value) { field = value; invalidate() }

    private val gripSize = (dp(34f)).toInt()
    private val rect = RectF()

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = accent }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1.2f) }
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1.8f) }
    private var sweepShader: SweepGradient? = null
    private val sweepMatrix = Matrix()
    private var phase = 0f

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 6000L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { phase = it.animatedValue as Float; invalidate() }
    }

    private var resizing = false
    private var startRawX = 0f; private var startRawY = 0f
    private var startScale = 1f; private var startSum = 1f

    private val scaleDetector = ScaleGestureDetector(context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                setPanelScale(panelScale * detector.scaleFactor)
                onScaleChanged(panelScale, false); return true
            }
            override fun onScaleEnd(detector: ScaleGestureDetector) { onScaleChanged(panelScale, true) }
        })

    init {
        setWillNotDraw(false)
        addView(rain); addView(content); addView(grip)
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, cornerPx * panelScale)
            }
        }
    }

    /** Kalau diisi, panel memakai ukuran ini persis (mode layar penuh), tanpa skala. */
    var fullW = 0
    var fullH = 0

    fun scaledWidth() = (baseWidthPx * panelScale).toInt()
    fun scaledHeight() = (content.measuredHeight * panelScale).toInt()

    fun setPanelScale(value: Float) {
        val s = value.coerceIn(MIN_SCALE, maxScale)
        if (s == panelScale) return
        panelScale = s; invalidateOutline(); requestLayout(); invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (fullW > 0) {
            fun exact(v: Int) = MeasureSpec.makeMeasureSpec(v, MeasureSpec.EXACTLY)
            // fullH < 0: isi seluruh tinggi jendela (sudah dikurangi keyboard oleh Android).
            val h = if (fullH < 0) MeasureSpec.getSize(heightMeasureSpec) else fullH
            content.measure(exact(fullW), exact(h))
            rain.measure(exact(fullW), exact(h))
            grip.measure(exact(gripSize), exact(gripSize))
            setMeasuredDimension(fullW, h)
            return
        }
        content.measure(MeasureSpec.makeMeasureSpec(baseWidthPx, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        val w = (baseWidthPx * panelScale).toInt()
        val h = (content.measuredHeight * panelScale).toInt()
        rain.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
        grip.measure(MeasureSpec.makeMeasureSpec(gripSize, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(gripSize, MeasureSpec.EXACTLY))
        setMeasuredDimension(w, h)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        // Tema Hacker: pasang monospace setelah layout, termasuk teks yang muncul belakangan.
        if (Ui.isHacker(accent)) { removeCallbacks(applyMono); post(applyMono) }
        val w = right - left; val h = bottom - top
        rain.layout(0, 0, w, h)
        content.layout(0, 0, content.measuredWidth, content.measuredHeight)
        content.pivotX = 0f; content.pivotY = 0f
        val s = if (fullW > 0) 1f else panelScale
        content.scaleX = s; content.scaleY = s
        grip.visibility = if (fullW > 0) android.view.View.GONE else android.view.View.VISIBLE
        grip.layout(w - gripSize, h - gripSize, w, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        sweepShader = SweepGradient(w / 2f, h / 2f,
            intArrayOf(withAlpha(accent, 0), withAlpha(accent, 0), withAlpha(accent2, 150), Color.WHITE, withAlpha(accent, 0)),
            floatArrayOf(0f, 0.6f, 0.9f, 0.985f, 1f))
        sweepPaint.shader = sweepShader
        borderPaint.shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(withAlpha(accent, 190), withAlpha(accent2, 60), withAlpha(accent, 130)),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = cornerPx * panelScale
        val breathe = 0.5f + 0.5f * sin(phase * 2.0 * PI).toFloat()
        val boost = if (dragging) 1.8f else 1f
        val inset = dp(0.8f); rect.set(inset, inset, w - inset, h - inset)
        // glow lembut di dalam tepi
        glowPaint.strokeWidth = dp(7f)
        glowPaint.alpha = (16 * (0.6f + breathe * 0.6f) * boost).toInt().coerceIn(0, 255)
        canvas.drawRoundRect(rect, r, r, glowPaint)
        glowPaint.strokeWidth = dp(2.5f)
        glowPaint.alpha = (34 * (0.6f + breathe * 0.6f) * boost).toInt().coerceIn(0, 255)
        canvas.drawRoundRect(rect, r, r, glowPaint)
        canvas.drawRoundRect(rect, r, r, borderPaint)
        sweepShader?.let {
            sweepMatrix.setRotate(phase * 360f, w / 2f, h / 2f); it.setLocalMatrix(sweepMatrix)
            canvas.drawRoundRect(rect, r, r, sweepPaint)
        }
        if (Ui.isHacker(accent)) drawHud(canvas, w, h)
    }

    private val hudPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)

    /** Efek tema Hacker: garis pindai tipis dan sudut bidik. Hanya beberapa garis per frame. */
    private fun drawHud(canvas: Canvas, w: Float, h: Float) {
        val pad = dp(6f)
        hudPaint.color = accent
        val y = pad + (h - 2 * pad) * ((phase * 2f) % 1f)
        hudPaint.strokeWidth = dp(1f)
        hudPaint.alpha = 55
        canvas.drawLine(pad, y, w - pad, y, hudPaint)
        hudPaint.strokeWidth = dp(2f)
        hudPaint.alpha = 230
        val len = dp(16f)
        val a = dp(3f)
        for ((x, sx) in listOf(a to 1f, w - a to -1f)) for ((cy, sy) in listOf(a to 1f, h - a to -1f)) {
            canvas.drawLine(x, cy, x + sx * len, cy, hudPaint)
            canvas.drawLine(x, cy, x, cy + sy * len, hudPaint)
        }
    }

    private val monoFonts = arrayOf(
        android.graphics.Typeface.MONOSPACE,
        android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
    )
    private val applyMono = Runnable { setMono(this) }

    private fun setMono(v: android.view.View) {
        if (v is android.widget.TextView) {
            val font = monoFonts[if (v.typeface?.isBold == true) 1 else 0]
            if (v.typeface != font) v.typeface = font
        }
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) setMono(v.getChildAt(i))
    }

    private fun updateAnimator() {
        if (isAttachedToWindow && visibility == VISIBLE) { if (!animator.isStarted) animator.start() }
        else animator.cancel()
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); updateAnimator() }
    override fun onDetachedFromWindow() { animator.cancel(); super.onDetachedFromWindow() }
    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (changedView === this) updateAnimator()
    }

    private fun inGrip(e: MotionEvent): Boolean {
        if (fullW > 0) return false // layar penuh: tidak ada resize, pojok milik tombol di bawahnya
        // Area sentuh dibuat hanya di ujung pojok supaya tidak menyerobot tombol di dekatnya.
        val inset = dp(10f)
        return e.x >= grip.left + inset && e.y >= grip.top + inset
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean { scaleDetector.onTouchEvent(ev); return super.dispatchTouchEvent(ev) }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (scaleDetector.isInProgress || ev.pointerCount > 1) return true
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && inGrip(ev)) {
            resizing = true; startRawX = ev.rawX; startRawY = ev.rawY
            startScale = panelScale; startSum = (scaledWidth() + scaledHeight()).toFloat().coerceAtLeast(1f)
            dragging = true; return true
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (resizing && ev.pointerCount == 1) {
                    val delta = (ev.rawX - startRawX) + (ev.rawY - startRawY)
                    setPanelScale(startScale * (1f + delta / startSum))
                    onScaleChanged(panelScale, false)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (resizing) { resizing = false; dragging = false; onScaleChanged(panelScale, true) }
            }
        }
        return true
    }

    private fun withAlpha(color: Int, alpha: Int) =
        Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
}
