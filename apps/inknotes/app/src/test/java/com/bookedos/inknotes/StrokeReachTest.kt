// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.inknotes

import android.graphics.RectF
import com.bookedos.inknotes.data.thumbnailIsStale
import com.bookedos.inknotes.data.writeWhole
import com.bookedos.inknotes.ink.Stroke
import com.bookedos.inknotes.ink.Tool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/** Small rules from the sweep of 2026-10-01 that the screens lean on. */
@RunWith(RobolectricTestRunner::class)
class StrokeReachTest {

    private fun stroke(tool: Tool, width: Float, x0: Float, y0: Float) = Stroke.of(1L, tool, width,
        FloatArray(8 * Stroke.STRIDE) { i -> when (i % Stroke.STRIDE) { 0 -> x0 + (i / 4) * 9f; 1 -> y0 + (i / 4) * 4f; 2 -> 0.6f; else -> i * 8f } })

    /**
     * The eraser asks every stroke at every sample whether its inked area meets the eraser's square. It asks without
     * making a rectangle now, and the answer has to be the one the rectangles gave, for every brush and wherever the
     * square is: inside, far away, and touching each edge.
     */
    @Test fun `asking without a rectangle gives the answer the rectangles gave`() {
        var asked = 0
        for (tool in Tool.entries) for (w in floatArrayOf(2f, 8f)) {
            val s = stroke(tool, w, 200f, 300f)
            val b = s.inkedBounds()
            for (x in generateSequence(b.left - 30f) { it + 3.7f }.takeWhile { it < b.right + 30f })
                for (y in generateSequence(b.top - 30f) { it + 5.3f }.takeWhile { it < b.bottom + 30f }) {
                    val probe = RectF(x - 14f, y - 14f, x + 14f, y + 14f)
                    assertEquals("$tool nib $w at $x,$y", RectF.intersects(b, probe), s.inkedIntersects(probe)); asked++
                }
            // exactly on the edges: touching is not meeting, either way of asking
            for (probe in listOf(RectF(b.right, b.top, b.right + 10f, b.bottom), RectF(b.left - 10f, b.top, b.left, b.bottom),
                RectF(b.left, b.bottom, b.right, b.bottom + 10f), RectF(b.left, b.top - 10f, b.right, b.top)))
                assertEquals(RectF.intersects(b, probe), s.inkedIntersects(probe))
        }
        assertTrue("the grid was walked: $asked", asked > 5_000)
    }

    @Test fun `a page's picture is old when the page was written after it, and paper when there is no page`() {
        val dir = File.createTempFile("thumbs", "").also { it.delete(); it.mkdirs() }
        val page = File(dir, "page-1.ink"); val thumb = File(dir, "thumb2-1.png")
        assertFalse("no page file: nothing was written, paper is its picture", thumbnailIsStale(page, thumb))
        page.writeText("ink")
        assertTrue("a page and no picture", thumbnailIsStale(page, thumb))
        java.io.FileOutputStream(thumb).use { android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888).compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; thumb.setLastModified(page.lastModified() + 2_000)
        assertFalse("the picture was made after the page was last written", thumbnailIsStale(page, thumb))
        page.setLastModified(thumb.lastModified() + 2_000)
        assertTrue("the page was written after the picture", thumbnailIsStale(page, thumb))
    }

    @Test fun `a file written whole holds the new text and leaves nothing beside it`() {
        val dir = File.createTempFile("whole", "").also { it.delete(); it.mkdirs() }
        val f = File(dir, "meta.json")
        assertTrue(f.writeWhole("{\"name\":\"first\"}"))
        assertTrue(f.writeWhole("{\"name\":\"second\"}"))
        assertEquals("{\"name\":\"second\"}", f.readText())
        assertEquals("only the file itself", listOf("meta.json"), dir.list()!!.toList())
        // where it cannot be written, it says so and the old text stays
        val gone = File(File(dir, "no-such-folder"), "meta.json")
        assertFalse(gone.writeWhole("x"))
    }
}
