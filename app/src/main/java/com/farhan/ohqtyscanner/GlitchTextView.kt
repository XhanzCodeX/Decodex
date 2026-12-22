package com.farhan.ohqtyscanner

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.widget.TextView
import kotlin.random.Random

/**
 * Teks dengan glitch halus: jarang muncul (3–7 detik sekali) dan singkat (~220 ms),
 * jadi terasa "hidup" tanpa mengganggu keterbacaan maupun membebani CPU.
 */
class GlitchTextView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : TextView(context, attrs) {

    private val handler = Handler(Looper.getMainLooper())
    private val glitchChars = "!@#\$%^&*<>[]{}|/\\~"
    private val density = resources.displayMetrics.density
    private var original = ""
    private var frames = 0

    private val frame = object : Runnable {
        override fun run() {
            if (frames == 0) original = text.toString()
            if (frames >= 4 || original.isEmpty()) { restore(); schedule(); return }
            translationX = Random.nextInt(-3, 4) * density
            if (Random.nextBoolean()) {
                val c = original.toCharArray()
                c[Random.nextInt(c.size)] = glitchChars[Random.nextInt(glitchChars.length)]
                text = String(c)
            }
            frames++
            handler.postDelayed(this, 55L)
        }
    }

    private val starter = Runnable { frames = 0; frame.run() }

    private fun restore() {
        if (frames > 0 && original.isNotEmpty() && text.toString() != original) text = original
        translationX = 0f
        frames = 0
    }

    private fun schedule(firstDelay: Long = Random.nextLong(3500L, 7000L)) {
        handler.removeCallbacks(starter)
        handler.postDelayed(starter, firstDelay)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        schedule(1800L)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(starter)
        handler.removeCallbacks(frame)
        restore()
        super.onDetachedFromWindow()
    }
}
