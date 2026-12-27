package com.farhan.ohqtyscanner

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color

/** Logo DECODEX: bagian hijaunya mengikuti warna tema, huruf peraknya tetap. */
object Logo {
    private var cache: Pair<Int, Bitmap>? = null

    private var bubbleCache: Pair<Int, Bitmap>? = null

    /** Logo bubble: bagian merahnya diganti warna tema. */
    fun bubble(resources: Resources, accent: Int): Bitmap {
        bubbleCache?.let { if (it.first == accent) return it.second }
        val opts = BitmapFactory.Options().apply { inMutable = true }
        val bmp = BitmapFactory.decodeResource(resources, R.drawable.bubble_decodex, opts)
        val target = FloatArray(3).also { Color.colorToHSV(accent, it) }
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        val hsv = FloatArray(3)
        for (i in px.indices) {
            Color.colorToHSV(px[i], hsv)
            if ((hsv[0] < 12f || hsv[0] > 340f) && hsv[1] > 0.6f) {
                hsv[0] = target[0]
                hsv[1] *= target[1]
                px[i] = Color.HSVToColor(Color.alpha(px[i]), hsv)
            }
        }
        bmp.setPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        bubbleCache = accent to bmp
        return bmp
    }

    fun themed(resources: Resources, accent: Int): Bitmap {
        cache?.let { if (it.first == accent) return it.second }
        val opts = BitmapFactory.Options().apply { inMutable = true; inScaled = false }
        val bmp = BitmapFactory.decodeResource(resources, R.drawable.logo_decodex, opts)
        val target = FloatArray(3).also { Color.colorToHSV(accent, it) }
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        val hsv = FloatArray(3)
        for (i in px.indices) {
            Color.colorToHSV(px[i], hsv)
            if (hsv[0] in 70f..170f && hsv[1] > 0.35f) {
                hsv[0] = target[0]
                hsv[1] *= target[1]
                px[i] = Color.HSVToColor(Color.alpha(px[i]), hsv)
            }
        }
        bmp.setPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        cache = accent to bmp
        return bmp
    }
}
