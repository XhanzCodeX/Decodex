package com.farhan.ohqtyscanner

import android.content.Context
import android.graphics.*
import android.view.MotionEvent
import android.view.View

/** Foto + kotak pilihan: geser kotaknya, tarik salah satu sudut untuk mengubah ukuran. */
class CropView(context: Context, private val bitmap: Bitmap, private val maxHeightPx: Int) : View(context) {
    /** Jarak awal kotak dari tepi foto (bagian dari lebar/tinggi). */
    var insetX = 0.2f
    var accent = Color.rgb(0, 232, 122)
    var insetY = 0.35f
    /** Kotak awal dalam koordinat foto; null = pakai insetX/insetY. */
    var initial: Rect? = null
    private val image = RectF()
    private val box = RectF()
    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var corner = 0 // bit 1 = kiri, 2 = atas, 4 = kanan, 8 = bawah, 0 = geser
    private var lastX = 0f
    private var lastY = 0f

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val w = MeasureSpec.getSize(widthSpec)
        val h = minOf(w * bitmap.height / bitmap.width, maxHeightPx)
        setMeasuredDimension(w, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val scale = minOf(w.toFloat() / bitmap.width, h.toFloat() / bitmap.height)
        val iw = bitmap.width * scale
        val ih = bitmap.height * scale
        image.set((w - iw) / 2, (h - ih) / 2, (w + iw) / 2, (h + ih) / 2)
        box.set(image)
        val start = initial
        if (start == null) box.inset(iw * insetX, ih * insetY)
        else box.set(
            image.left + start.left * scale, image.top + start.top * scale,
            image.left + start.right * scale, image.top + start.bottom * scale
        )
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawBitmap(bitmap, null, image, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2 * d
        paint.color = accent
        canvas.drawRect(box, paint)
        paint.style = Paint.Style.FILL
        for (x in listOf(box.left, box.right)) for (y in listOf(box.top, box.bottom)) {
            canvas.drawCircle(x, y, 7 * d, paint)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val touch = 28 * d
        val min = 32 * d
        when (e.action) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val h = if (kotlin.math.abs(e.x - box.left) < touch) 1
                    else if (kotlin.math.abs(e.x - box.right) < touch) 4 else 0
                val v = if (kotlin.math.abs(e.y - box.top) < touch) 2
                    else if (kotlin.math.abs(e.y - box.bottom) < touch) 8 else 0
                corner = if (h != 0 && v != 0) h or v else 0
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - lastX
                val dy = e.y - lastY
                if (corner == 0) {
                    box.offset(
                        dx.coerceIn(image.left - box.left, maxOf(image.left - box.left, image.right - box.right)),
                        dy.coerceIn(image.top - box.top, maxOf(image.top - box.top, image.bottom - box.bottom))
                    )
                } else {
                    if (corner and 1 != 0) box.left = maxOf(image.left, minOf(box.left + dx, box.right - min))
                    if (corner and 4 != 0) box.right = minOf(image.right, maxOf(box.right + dx, box.left + min))
                    if (corner and 2 != 0) box.top = maxOf(image.top, minOf(box.top + dy, box.bottom - min))
                    if (corner and 8 != 0) box.bottom = minOf(image.bottom, maxOf(box.bottom + dy, box.top + min))
                }
                invalidate()
            }
        }
        lastX = e.x
        lastY = e.y
        return true
    }

    /** Posisi kotak dalam koordinat foto. */
    fun selection(): Rect {
        if (image.width() <= 0f) return Rect(0, 0, bitmap.width, bitmap.height)
        val k = bitmap.width / image.width()
        return Rect(((box.left - image.left) * k).toInt(), ((box.top - image.top) * k).toInt(),
            ((box.right - image.left) * k).toInt(), ((box.bottom - image.top) * k).toInt())
    }

    /** Bagian foto asli di dalam kotak. */
    fun cropped(): Bitmap {
        if (image.width() <= 0f) return bitmap
        val scale = bitmap.width / image.width()
        val x = ((box.left - image.left) * scale).toInt().coerceIn(0, bitmap.width - 1)
        val y = ((box.top - image.top) * scale).toInt().coerceIn(0, bitmap.height - 1)
        val w = (box.width() * scale).toInt().coerceIn(1, bitmap.width - x)
        val h = (box.height() * scale).toInt().coerceIn(1, bitmap.height - y)
        return Bitmap.createBitmap(bitmap, x, y, w, h)
    }
}
