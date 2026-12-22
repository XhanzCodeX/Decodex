package com.farhan.ohqtyscanner

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.widget.TextView

class TypewriterTextView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : TextView(context, attrs) {

    private val handler = Handler(Looper.getMainLooper())
    private var fullText = ""
    private var charIndex = 0
    private val typingSpeed = 28L // ms per char

    private val typeRunnable = object : Runnable {
        override fun run() {
            if (charIndex <= fullText.length) {
                text = fullText.substring(0, charIndex)
                charIndex++
                handler.postDelayed(this, typingSpeed)
            }
        }
    }

    fun typeText(msg: String) {
        handler.removeCallbacks(typeRunnable)
        fullText = msg
        charIndex = 0
        handler.post(typeRunnable)
    }

    // Instant set without animation
    fun setTextInstant(msg: String) {
        handler.removeCallbacks(typeRunnable)
        fullText = msg
        charIndex = msg.length
        text = msg
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(typeRunnable)
        super.onDetachedFromWindow()
    }
}
