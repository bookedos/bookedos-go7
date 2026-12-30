// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.File

/**
 * Book covers decoded for the screen, kept for the next time a shelf is drawn. Shared: the shelf uses it, and a plugin's
 * tab (Libby's rows) can use it the same way.
 *
 * The owner, 2026-09-23: "When you are in the Libby tab, then click back into the books tab it seems to hang." The shelf
 * decoded every cover file whole, on the main thread, each time it was drawn; a book shows more than once (Continue and
 * its row, the From Libby row), and a tab switch drew the shelf twice, so Life of Pi alone was decoded four to six times
 * per switch. Here a cover is decoded once, sampled down to about the size it is shown at (inSampleSize, a power of two,
 * never below the size asked for), and kept, keyed by its file and that file's time and length: a cover written again
 * (the one-time trim, Libby's own art over the rendered page) is read again, an unchanged one never is.
 *
 * Still synchronous, on purpose: the panel paints the shelf once, covers and all, rather than a page of empty frames and
 * then each cover as it lands (a repaint each on e-ink).
 */
object CoverCache {

    /** A decoded cover: the file's [stamp] when read, its full size, and the [sample] it was read at. */
    private class Entry(val stamp: String, val w: Int, val h: Int, val sample: Int, val bitmap: Bitmap)

    /** A quarter of the heap, within reason: the shelf's views hold these bitmaps anyway while it is shown. */
    private val budget: Int = (Runtime.getRuntime().maxMemory() / 4).coerceIn(16L shl 20, 96L shl 20).toInt()

    private val cache = object : LruCache<String, Entry>(budget) {
        override fun sizeOf(key: String, value: Entry) = value.bitmap.allocationByteCount.coerceAtLeast(1)
    }

    /** Covers read from disk since the process started (or [clear]); for the tests. */
    @Volatile var decodes = 0
        private set

    /**
     * [file]'s picture, at least [widthPx] wide and half as much again tall where the file has that much (a cover fills a
     * book-shaped frame, two wide by three tall), or null when there is no file or it will not decode. One entry per file:
     * a bigger one already here serves a smaller frame, and a frame bigger than the one kept reads the file again.
     */
    @Synchronized fun get(file: File, widthPx: Int): Bitmap? {
        val length = file.length()
        if (length <= 0L) return null       // no file (length is 0 for a missing one)
        val key = file.path
        val stamp = "${file.lastModified()}:$length"
        cache.get(key)?.let { e ->
            // a kept bitmap at least as detailed as this frame wants serves it
            if (e.stamp == stamp && e.sample <= sampleFor(e.w, e.h, widthPx)) return e.bitmap
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sample = sampleFor(bounds.outWidth, bounds.outHeight, widthPx)
        decodes++
        val bmp = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        cache.put(key, Entry(stamp, bounds.outWidth, bounds.outHeight, sample, bmp))
        return bmp
    }

    /** Drop everything kept (the tests; memory is otherwise left to the LRU). */
    @Synchronized fun clear() { cache.evictAll(); decodes = 0 }

    /**
     * The largest power of two that leaves a [w] x [h] picture at least [widthPx] wide and 1.5 x [widthPx] tall: the
     * frame is two by three, and a cover about that shape is cropped to fill it, so its height counts as much as its width.
     */
    fun sampleFor(w: Int, h: Int, widthPx: Int): Int {
        if (widthPx <= 0) return 1
        val needH = widthPx * 3 / 2
        var s = 1
        while (w / (s * 2) >= widthPx && h / (s * 2) >= needH) s *= 2
        return s
    }
}
