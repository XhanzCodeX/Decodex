package com.farhan.ohqtyscanner

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.HorizontalScrollView
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Design system bersama: palet 4 tema, helper drawable, animasi tekan, ikon vektor.
 * Dipakai oleh MainActivity, bubble, dan menu floating supaya tampilannya konsisten.
 */
object Ui {

    class Palette(
        val accent: Int,
        val accent2: Int,
        val bg: Int,
        val bgDeep: Int,
        val surface: Int,
        val surfaceHi: Int,
        val text: Int,
        val onAccent: Int
    )

    fun alpha(c: Int, a: Int): Int =
        Color.argb(a.coerceIn(0, 255), Color.red(c), Color.green(c), Color.blue(c))

    fun mix(a: Int, b: Int, t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        fun ch(x: Int, y: Int) = (x + (y - x) * k).toInt()
        return Color.argb(
            ch(Color.alpha(a), Color.alpha(b)), ch(Color.red(a), Color.red(b)),
            ch(Color.green(a), Color.green(b)), ch(Color.blue(a), Color.blue(b))
        )
    }

    /** Urutan = nilai "menu_style" di pengaturan. */
    val themeNames = listOf("Emerald", "Sapphire", "Graphite", "Crimson", "Navy Korporat", "Graphite Emas", "Slate Teal", "Hacker Terminal", "Hacker Merah", "Hacker Biru", "Minimalis Putih", "Pastel Soft", "Bento Material")

    /** Aksen khusus tema Hacker; dipakai FloatingPanel untuk memasang font monospace. */
    val HACKER_ACCENT = Color.rgb(57, 255, 20)

    private val HACKER_RED = Color.rgb(255, 45, 70)
    private val HACKER_BLUE = Color.rgb(0, 200, 255)

    /** Tema hacker dikenali dari warna aksennya (dipakai untuk font dan efek). */
    fun isHacker(accent: Int) = accent == HACKER_ACCENT || accent == HACKER_RED || accent == HACKER_BLUE

    fun palette(style: Int): Palette = when (style) {
        10 -> Palette(
            Color.rgb(37, 99, 235), Color.rgb(59, 130, 246), Color.rgb(248, 249, 251), Color.rgb(236, 238, 243), Color.rgb(255, 255, 255), Color.rgb(240, 242, 247), Color.rgb(24, 28, 36), Color.rgb(255, 255, 255)
        )
        11 -> Palette(
            Color.rgb(124, 104, 214), Color.rgb(214, 110, 158), Color.rgb(240, 236, 249), Color.rgb(229, 224, 242), Color.rgb(249, 247, 254), Color.rgb(255, 255, 255), Color.rgb(58, 48, 88), Color.rgb(255, 255, 255)
        )
        12 -> Palette(
            Color.rgb(208, 188, 255), Color.rgb(239, 184, 200), Color.rgb(20, 18, 24), Color.rgb(15, 13, 19), Color.rgb(33, 31, 38), Color.rgb(47, 44, 56), Color.rgb(232, 226, 235), Color.rgb(56, 30, 114)
        )
        8 -> Palette(
            HACKER_RED, Color.rgb(190, 20, 45), Color.rgb(12, 3, 5), Color.rgb(0, 0, 0), Color.rgb(24, 8, 11), Color.rgb(36, 12, 16), Color.rgb(255, 215, 220), Color.rgb(24, 0, 4)
        )
        9 -> Palette(
            HACKER_BLUE, Color.rgb(0, 120, 220), Color.rgb(2, 7, 14), Color.rgb(0, 0, 0), Color.rgb(6, 17, 30), Color.rgb(10, 27, 46), Color.rgb(205, 238, 255), Color.rgb(0, 14, 26)
        )
        7 -> Palette(
            HACKER_ACCENT, Color.rgb(0, 200, 70), Color.rgb(3, 10, 4), Color.rgb(0, 0, 0), Color.rgb(8, 20, 10), Color.rgb(12, 30, 15), Color.rgb(200, 255, 200), Color.rgb(0, 20, 0)
        )
        1 -> Palette(
            Color.rgb(60, 185, 255), Color.rgb(90, 140, 255), Color.rgb(17, 19, 24), Color.rgb(13, 15, 19), Color.rgb(27, 30, 37), Color.rgb(36, 40, 49), Color.rgb(237, 239, 243), Color.rgb(9, 14, 20)
        )
        2 -> Palette(
            Color.rgb(220, 226, 238), Color.rgb(176, 186, 208), Color.rgb(17, 19, 24), Color.rgb(13, 15, 19), Color.rgb(27, 30, 37), Color.rgb(36, 40, 49), Color.rgb(237, 239, 243), Color.rgb(9, 14, 20)
        )
        3 -> Palette(
            Color.rgb(255, 82, 108), Color.rgb(255, 130, 80), Color.rgb(17, 19, 24), Color.rgb(13, 15, 19), Color.rgb(27, 30, 37), Color.rgb(36, 40, 49), Color.rgb(237, 239, 243), Color.rgb(9, 14, 20)
        )
        4 -> Palette(
            Color.rgb(70, 205, 255), Color.rgb(80, 145, 255), Color.rgb(14, 23, 40), Color.rgb(10, 17, 31), Color.rgb(23, 35, 57), Color.rgb(32, 48, 76), Color.rgb(237, 239, 243), Color.rgb(9, 14, 20)
        )
        5 -> Palette(
            Color.rgb(255, 200, 70), Color.rgb(255, 160, 55), Color.rgb(17, 19, 24), Color.rgb(13, 15, 19), Color.rgb(27, 30, 37), Color.rgb(36, 40, 49), Color.rgb(237, 239, 243), Color.rgb(9, 14, 20)
        )
        6 -> Palette(
            Color.rgb(45, 225, 210), Color.rgb(75, 180, 245), Color.rgb(17, 19, 24), Color.rgb(13, 15, 19), Color.rgb(27, 30, 37), Color.rgb(36, 40, 49), Color.rgb(237, 239, 243), Color.rgb(9, 14, 20)
        )
        else -> Palette(
            Color.rgb(0, 230, 130), Color.rgb(0, 200, 175), Color.rgb(17, 19, 24), Color.rgb(13, 15, 19), Color.rgb(27, 30, 37), Color.rgb(36, 40, 49), Color.rgb(237, 239, 243), Color.rgb(9, 14, 20)
        )
    }

    fun rect(color: Int, radius: Float, strokeColor: Int = 0, strokeW: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius
            if (strokeW > 0) setStroke(strokeW, strokeColor)
        }

    fun grad(
        colors: IntArray, orientation: GradientDrawable.Orientation, radius: Float,
        strokeColor: Int = 0, strokeW: Int = 0
    ): GradientDrawable = GradientDrawable(orientation, colors).apply {
        cornerRadius = radius
        if (strokeW > 0) setStroke(strokeW, strokeColor)
    }

    fun ripple(color: Int, content: Drawable, radius: Float): Drawable =
        RippleDrawable(ColorStateList.valueOf(color), content, rect(Color.WHITE, radius))
}

/** Efek tekan: mengecil cepat, kembali dengan sedikit membal. Tidak menelan klik. */
@SuppressLint("ClickableViewAccessibility")
fun View.pressable(down: Float = 0.96f) {
    setOnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN ->
                v.animate().scaleX(down).scaleY(down).setDuration(90)
                    .setInterpolator(DecelerateInterpolator()).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                v.animate().scaleX(1f).scaleY(1f).setDuration(260)
                    .setInterpolator(OvershootInterpolator(2.2f)).start()
        }
        false
    }
}

/** Saklar global getar; di-set dari pengaturan HAPTIC PATTERN. */
object HapticGate { @Volatile var enabled = true }

fun View.haptic() {
    if (!HapticGate.enabled) return
    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
}

/**
 * Animator berulang yang otomatis mulai saat view terpasang dan berhenti saat lepas
 * (tidak bocor walau menu dibangun ulang).
 */
fun View.loopAnimator(
    durationMs: Long, reverse: Boolean = true, onFrame: (Float) -> Unit
): ValueAnimator {
    val a = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = durationMs
        repeatCount = ValueAnimator.INFINITE
        repeatMode = if (reverse) ValueAnimator.REVERSE else ValueAnimator.RESTART
        interpolator = if (reverse) AccelerateDecelerateInterpolator() else LinearInterpolator()
        addUpdateListener { onFrame(it.animatedValue as Float) }
    }
    addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) { if (!a.isStarted) a.start() }
        override fun onViewDetachedFromWindow(v: View) { a.cancel() }
    })
    if (isAttachedToWindow && !a.isStarted) a.start()
    return a
}

/** Titik status berdenyut (cincin memancar). Hemat: satu paint, tanpa alokasi per frame. */
class PulseDot(context: Context, color: Int) : View(context) {
    private val d = resources.displayMetrics.density
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.3f * d }
    private var t = 0f

    var dotColor: Int = color
        set(value) { field = value; dot.color = value; ring.color = value; invalidate() }

    init {
        dot.color = color; ring.color = color
        loopAnimator(1900L, reverse = false) { t = it; invalidate() }
    }

    override fun onDraw(canvas: Canvas) {
        val half = min(width, height) / 2f
        val cx = width / 2f; val cy = height / 2f
        val r = half * 0.42f
        ring.alpha = ((1f - t) * 150).toInt()
        canvas.drawCircle(cx, cy, r + (half - r) * t, ring)
        canvas.drawCircle(cx, cy, r, dot)
    }
}

/**
 * HorizontalScrollView yang selalu "snap" penuh ke satu halaman (lebar = lebar view ini).
 * Dipakai supaya menu bisa punya lebih dari satu halaman yang digeser pakai jari,
 * tanpa pernah berhenti di tengah dua halaman.
 */
class SnapHorizontalScroll(context: Context) : HorizontalScrollView(context) {
    /** Jumlah halaman di dalam (tiap halaman harus selebar view ini). */
    var pageCount: Int = 1
    /** Dipanggil setiap kali sebuah halaman selesai "menempel" (settle). */
    var onPageSettled: ((Int) -> Unit)? = null

    var currentPage: Int = 0
        private set

    init {
        isHorizontalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
    }

    private fun snapTo(page: Int, animate: Boolean) {
        val last = (pageCount - 1).coerceAtLeast(0)
        val p = page.coerceIn(0, last)
        val changed = p != currentPage
        currentPage = p
        val target = p * width
        if (animate) smoothScrollTo(target, 0) else scrollTo(target, 0)
        if (changed || !animate) onPageSettled?.invoke(p)
    }

    /** Pindah ke halaman tertentu secara terprogram (mis. tap titik indikator). */
    fun goToPage(page: Int) = snapTo(page, true)

    /** Paksa balik ke halaman pertama tanpa animasi (dipanggil tiap menu dibuka lagi,
     *  supaya menu selalu mulai dari halaman utama dan tidak "mengingat" posisi geser terakhir). */
    fun resetToFirstPage() {
        currentPage = 0
        scrollTo(0, 0)
        onPageSettled?.invoke(0)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val handled = super.onTouchEvent(ev)
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            val w = width.coerceAtLeast(1)
            val page = ((scrollX + w / 2) / w)
            snapTo(page, true)
        }
        return handled
    }

    // Jangan biarkan fling melempar jauh melewati 1 halaman — snap di ACTION_UP sudah cukup.
    override fun fling(velocityX: Int) { /* no-op, intentional */ }
}

/** Titik kecil untuk indikator halaman (aktif/tidak), bisa ditekan untuk pindah halaman. */
fun pageDot(context: Context, active: Boolean, accent: Int, dim: Int, sizeDp: Int, onTap: () -> Unit): View =
    View(context).apply {
        val d = resources.displayMetrics.density
        background = Ui.rect(if (active) accent else dim, (sizeDp * d / 2f))
        isClickable = true; isFocusable = true
        setOnClickListener { onTap() }
    }

/** Ikon vektor digambar dengan Path (grid 24) — tajam di semua ukuran, tanpa glyph font. */
class IconView @JvmOverloads constructor(
    context: Context,
    icon: IconView.Icon = IconView.Icon.HEX,
    tint: Int = Color.WHITE,
    var sw: Float = 2f
) : View(context) {

    enum class Icon {
        BOLT, CALC, RESET, SLIDERS, SPARKLE, CLOSE, CHEVRON, HEX, CHECK,
        GRIP, LAYERS, ACCESS, CAPTURE, RESIZE, STOP, EYE_OFF
    }

    var icon: Icon = icon
        private set
    var tint: Int = tint
        private set

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePath = Path()
    private val fillPath = Path()
    private var built: Icon? = null

    fun set(icon: Icon, tint: Int) {
        this.icon = icon; this.tint = tint; invalidate()
    }

    private fun build(i: Icon) {
        strokePath.reset(); fillPath.reset()
        val s = strokePath; val f = fillPath
        when (i) {
            Icon.BOLT -> {
                f.moveTo(13.5f, 2.5f); f.lineTo(4.5f, 13.5f); f.lineTo(11f, 13.5f)
                f.lineTo(10f, 21.5f); f.lineTo(19.5f, 10f); f.lineTo(13f, 10f); f.close()
                s.addPath(f)
            }
            Icon.CALC -> {
                s.addRoundRect(RectF(5f, 3f, 19f, 21f), 2.5f, 2.5f, Path.Direction.CW)
                s.moveTo(8.5f, 7.5f); s.lineTo(15.5f, 7.5f)
                for (cx in floatArrayOf(9f, 12f, 15f)) for (cy in floatArrayOf(12.5f, 16.5f)) f.addCircle(cx, cy, 1.1f, Path.Direction.CW)
            }
            Icon.RESET -> {
                s.addArc(RectF(4f, 4f, 20f, 20f), -60f, 300f)
                s.moveTo(3.5f, 4.7f); s.lineTo(8f, 5.07f); s.lineTo(6.1f, 9.15f)
            }
            Icon.SLIDERS -> {
                s.moveTo(4f, 6f); s.lineTo(6.4f, 6f); s.moveTo(11.6f, 6f); s.lineTo(20f, 6f)
                s.addCircle(9f, 6f, 2.6f, Path.Direction.CW)
                s.moveTo(4f, 12f); s.lineTo(12.4f, 12f); s.moveTo(17.6f, 12f); s.lineTo(20f, 12f)
                s.addCircle(15f, 12f, 2.6f, Path.Direction.CW)
                s.moveTo(4f, 18f); s.lineTo(5.4f, 18f); s.moveTo(10.6f, 18f); s.lineTo(20f, 18f)
                s.addCircle(8f, 18f, 2.6f, Path.Direction.CW)
            }
            Icon.SPARKLE -> {
                f.moveTo(12f, 2.5f); f.quadTo(12.8f, 11.2f, 21.5f, 12f)
                f.quadTo(12.8f, 12.8f, 12f, 21.5f); f.quadTo(11.2f, 12.8f, 2.5f, 12f)
                f.quadTo(11.2f, 11.2f, 12f, 2.5f); f.close()
                s.addPath(f)
            }
            Icon.CLOSE -> {
                s.moveTo(6f, 6f); s.lineTo(18f, 18f); s.moveTo(18f, 6f); s.lineTo(6f, 18f)
            }
            Icon.CHEVRON -> {
                s.moveTo(9f, 5.5f); s.lineTo(15.5f, 12f); s.lineTo(9f, 18.5f)
            }
            Icon.HEX -> {
                for (k in 0 until 6) {
                    val a = Math.toRadians(-90.0 + 60.0 * k)
                    val x = 12f + 9.5f * cos(a).toFloat(); val y = 12f + 9.5f * sin(a).toFloat()
                    if (k == 0) s.moveTo(x, y) else s.lineTo(x, y)
                }
                s.close()
                f.addCircle(12f, 12f, 2.4f, Path.Direction.CW)
            }
            Icon.CHECK -> {
                s.moveTo(5f, 12.5f); s.lineTo(10f, 17.5f); s.lineTo(19f, 7.5f)
            }
            Icon.GRIP -> {
                for (cx in floatArrayOf(9f, 15f)) for (cy in floatArrayOf(6f, 12f, 18f)) f.addCircle(cx, cy, 1.6f, Path.Direction.CW)
            }
            Icon.LAYERS -> {
                s.moveTo(12f, 3f); s.lineTo(21f, 8f); s.lineTo(12f, 13f); s.lineTo(3f, 8f); s.close()
                s.moveTo(3f, 12.5f); s.lineTo(12f, 17.5f); s.lineTo(21f, 12.5f)
                s.moveTo(3f, 17f); s.lineTo(12f, 22f); s.lineTo(21f, 17f)
            }
            Icon.ACCESS -> {
                s.addCircle(12f, 4.8f, 2f, Path.Direction.CW)
                s.moveTo(5f, 9f); s.lineTo(19f, 9f)
                s.moveTo(12f, 9f); s.lineTo(12f, 14f)
                s.moveTo(12f, 14f); s.lineTo(8f, 21f)
                s.moveTo(12f, 14f); s.lineTo(16f, 21f)
            }
            Icon.CAPTURE -> {
                s.moveTo(3f, 8f); s.lineTo(3f, 3f); s.lineTo(8f, 3f)
                s.moveTo(16f, 3f); s.lineTo(21f, 3f); s.lineTo(21f, 8f)
                s.moveTo(21f, 16f); s.lineTo(21f, 21f); s.lineTo(16f, 21f)
                s.moveTo(8f, 21f); s.lineTo(3f, 21f); s.lineTo(3f, 16f)
                s.addCircle(12f, 12f, 3f, Path.Direction.CW)
            }
            Icon.RESIZE -> {
                s.moveTo(21f, 9f); s.lineTo(9f, 21f); s.moveTo(21f, 15f); s.lineTo(15f, 21f)
            }
            Icon.STOP -> {
                f.addRoundRect(RectF(6f, 6f, 18f, 18f), 2.5f, 2.5f, Path.Direction.CW)
            }
            Icon.EYE_OFF -> {
                s.moveTo(2.5f, 12f); s.quadTo(12f, 2.5f, 21.5f, 12f)
                s.quadTo(12f, 21.5f, 2.5f, 12f); s.close()
                s.addCircle(12f, 12f, 3f, Path.Direction.CW)
                s.moveTo(4f, 4f); s.lineTo(20f, 20f)
            }
        }
        built = i
    }

    override fun onDraw(canvas: Canvas) {
        if (built != icon) build(icon)
        val availW = width - paddingLeft - paddingRight
        val availH = height - paddingTop - paddingBottom
        val size = min(availW, availH)
        if (size <= 0) return
        canvas.save()
        canvas.translate(paddingLeft + (availW - size) / 2f, paddingTop + (availH - size) / 2f)
        canvas.scale(size / 24f, size / 24f)
        stroke.color = tint; stroke.strokeWidth = sw
        fill.color = tint
        if (!fillPath.isEmpty) canvas.drawPath(fillPath, fill)
        if (!strokePath.isEmpty) canvas.drawPath(strokePath, stroke)
        canvas.restore()
    }
}
