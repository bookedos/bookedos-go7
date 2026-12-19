// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.ui

import android.graphics.Bitmap
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.pow
import kotlin.math.roundToInt

/** Lift shadows only on predominantly dark artwork. Keep original pixels in the shared cache. */
internal object CoverTone {
    private val copies = WeakHashMap<Bitmap, WeakReference<Bitmap>>()
    private val levels = IntArray(256) { (255.0 * (it / 255.0).pow(0.73)).roundToInt() }

    private fun luma(rgb: Int) =
        ((rgb shr 16 and 255) * 30 + (rgb shr 8 and 255) * 59 + (rgb and 255) * 11) / 100

    @Synchronized
    fun forInk(bmp: Bitmap): Bitmap {
        copies[bmp]?.get()?.let {
            return it
        }
        val width = bmp.width
        val height = bmp.height
        var dark = 0
        var samples = 0
        for (y in 0 until height step maxOf(1, height / 36)) for (x in
            0 until width step maxOf(1, width / 28)) {
            val color = bmp.getPixel(x, y)
            if (color ushr 24 < 128) continue
            samples++
            if (luma(color) < 85) dark++
        }
        if (dark * 2 <= samples) return bmp
        val pixels = IntArray(width * height)
        bmp.getPixels(pixels, 0, width, 0, 0, width, height)
        for (i in pixels.indices) {
            val color = pixels[i]
            val gray = luma(color)
            val lift = levels[gray] - gray
            fun channel(shift: Int) = minOf(255, (color ushr shift and 255) + lift)
            pixels[i] =
                (color and -0x1000000) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
        }
        val result = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        copies[bmp] = WeakReference(result)
        return result
    }
}
