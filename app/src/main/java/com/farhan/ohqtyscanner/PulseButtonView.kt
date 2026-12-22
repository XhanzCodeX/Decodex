package com.farhan.ohqtyscanner

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.animation.AccelerateDecelerateInterpolator
import androidx.appcompat.widget.AppCompatButton

class PulseButtonView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : AppCompatButton(context, attrs) {

    private val green = Color.rgb(57, 255, 136)
    private val greenDark = Color.rgb(15, 43, 28)
    private val greenMid = Color.rgb(30, 130, 75)
    private val density = resources.displayMetrics.density

    // Border pulse animator
    private val borderAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1800L
        repeatCount = ValueAnimator.INFINITE
        repeatMode = ValueAnimator.REVERSE
        interpolator = AccelerateDecelerateInterpolator()
        addUpdateListener { invalidate() }
    }
    private var borderPhase = 0f

    // Ripple on tap
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = green
        style = Paint.Style.FILL
    }
    private var rippleX = 0f
    private var rippleY = 0f
    private var rippleRadius = 0f
    private var rippleAlpha = 0
    private val rippleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 350L
        addUpdateListener { v ->
            val f = v.animatedValue as Float
            rippleRadius = width * f * 0.8f
            rippleAlpha = ((1f - f) * 70).toInt()
            invalidate()
        }
    }

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null)
        borderAnimator.start()
    }

    override fun onDraw(canvas: Canvas) {
        // Animated border glow
        val phase = borderAnimator.animatedValue as? Float ?: 0f
        val strokeAlpha = (80 + phase * 130).toInt()
        val bg = GradientDrawable().apply {
            setColor(greenDark)
            cornerRadius = 12f * density
            setStroke((1.5f * density).toInt(), Color.argb(strokeAlpha, 57, 255, 136))
        }
        bg.setBounds(0, 0, width, height)
        bg.draw(canvas)

        // Ripple
        if (rippleAlpha > 0) {
            ripplePaint.alpha = rippleAlpha
            canvas.drawCircle(rippleX, rippleY, rippleRadius, ripplePaint)
        }

        super.onDraw(canvas)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_DOWN) {
            rippleX = event.x
            rippleY = event.y
            rippleRadius = 0f
            rippleAlpha = 70
            if (rippleAnimator.isRunning) rippleAnimator.cancel()
            rippleAnimator.start()

            // Scale press feedback
            animate().scaleX(0.96f).scaleY(0.96f).setDuration(80).start()
        } else if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) {
            animate().scaleX(1f).scaleY(1f).setDuration(120).start()
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        borderAnimator.cancel()
        rippleAnimator.cancel()
        super.onDetachedFromWindow()
    }
}
