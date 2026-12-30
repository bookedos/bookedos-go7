// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.inknotes

import com.bookedos.inknotes.data.PageExport
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** A page's picture is whole or as it was, and "All pages" as PNG names one file for each page (2026-12-28). */
class PictureFilesTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `a picture cut short leaves the one before it and no half file`() {
        val f = File(tmp.root, "thumb2-1.png").apply { writeText("the old picture") }
        assertFalse(PageExport.writePictureWhole(f) { it.write("half".toByteArray()); throw IOException("No space left on device") })
        assertEquals("the old picture", f.readText())
        assertFalse("the encoder says it failed", PageExport.writePictureWhole(f) { it.write(1); false })
        assertEquals("the old picture", f.readText())
        assertArrayEquals(arrayOf("thumb2-1.png"), tmp.root.list())
        assertTrue(PageExport.writePictureWhole(f) { it.write("the new picture".toByteArray()); true })
        assertEquals("the new picture", f.readText())
        assertArrayEquals(arrayOf("thumb2-1.png"), tmp.root.list())
    }

    @Test fun `all pages are a picture each and one page keeps its name`() {
        assertEquals(listOf("Trip p1.png", "Trip p2.png", "Trip p3.png"), PageExport.pngNames("Trip", 3))
        assertEquals(listOf("Trip.png"), PageExport.pngNames("Trip", 1))
    }
}
