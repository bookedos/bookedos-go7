// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.inknotes.data

/**
 * Says whether a page's picture for the notebook list needs writing again.
 *
 * Added 2026-09-26. The picture was redrawn and written as a PNG every time the first page was
 * left, even when nothing on it had changed: a screen going off and on, or a look at another app,
 * each paid a copy of every stroke, a render and a file write. A page's revision goes up with every
 * change, the paper included, so the same page at the same revision draws the same picture. The
 * page is compared by identity: a page opened again is a new object and is always written once.
 */
/**
 * A page's picture is missing, or older than the page's own file: something was written on the page after the picture
 * was made (sweep of 2026-10-01), or it is cut short: a power cut before 2026-12-28 could leave half a picture, newer than
 * its page. False for a page with no file: nothing was ever written on it, and paper is its picture.
 */
fun thumbnailIsStale(pageFile: java.io.File, thumbFile: java.io.File): Boolean =
    pageFile.exists() && (!thumbFile.exists() || thumbFile.lastModified() < pageFile.lastModified() || pictureCutShort(thumbFile))

/** The picture is there but not all of it: every whole PNG ends with the same twelve bytes, its IEND chunk. */
fun pictureCutShort(f: java.io.File): Boolean = f.exists() && !endsAsPng(f)
private fun endsAsPng(f: java.io.File): Boolean = try {
    java.io.RandomAccessFile(f, "r").use { r ->
        val end = ByteArray(PNG_END.size)
        if (r.length() < end.size) false else { r.seek(r.length() - end.size); r.readFully(end); end.contentEquals(PNG_END) }
    }
} catch (_: java.io.IOException) { false }
private val PNG_END = intArrayOf(0, 0, 0, 0, 0x49, 0x45, 0x4E, 0x44, 0xAE, 0x42, 0x60, 0x82).map { it.toByte() }.toByteArray()

class ThumbnailGate {

    private var page: Any? = null
    private var revision = 0

    @Synchronized fun shouldWrite(page: Any, revision: Int, fileExists: Boolean): Boolean =
        !fileExists || page !== this.page || revision != this.revision

    /** Record a picture that was actually written. Called from the thread that wrote it. */
    @Synchronized fun written(page: Any, revision: Int) { this.page = page; this.revision = revision }
}
