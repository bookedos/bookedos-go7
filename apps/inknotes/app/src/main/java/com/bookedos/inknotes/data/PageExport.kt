// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.inknotes.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import com.bookedos.inknotes.ink.Stroke
import com.bookedos.inknotes.ink.StrokeRenderer
import java.io.File
import java.io.FileOutputStream

/**
 * Drawing a page somewhere that is not the screen: a thumbnail, a PNG, a PDF.
 *
 * Strokes are vectors, so all three come off the same geometry at whatever size is asked for, and
 * a PDF page is not a picture of a screenshot. The one thing this shares with the live canvas is
 * [StrokeRenderer], so exported ink looks like the ink that was written rather than a second
 * implementation that drifts.
 */
object PageExport {

    /** A page's content, copied on the thread that owns the page, for rendering elsewhere. */
    class Snapshot(val width: Float, val height: Float, val template: Template,
                   val strokes: List<Stroke>, val texts: List<com.bookedos.inknotes.ink.TextBox>)
    fun snapshot(page: Page) = Snapshot(page.width, page.height, page.template, page.strokes.toList(), page.texts.toList())
    private val white = Paint().apply { color = Color.WHITE }
    private val rule = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(70, 0, 0, 0); style = Paint.Style.STROKE; strokeWidth = 1f
    }

    /** Draw [page] into [canvas], scaled so the page width fills [outWidth]. */
    fun draw(canvas: Canvas, page: Page, outWidth: Int, outHeight: Int, withTemplate: Boolean = true) =
        draw(canvas, snapshot(page), outWidth, outHeight, withTemplate)

    /** Renders a snapshot. A renderer per call: its Paint and Path are not shareable across threads. */
    fun draw(canvas: Canvas, page: Snapshot, outWidth: Int, outHeight: Int, withTemplate: Boolean = true) {
        val renderer = StrokeRenderer()
        canvas.drawRect(0f, 0f, outWidth.toFloat(), outHeight.toFloat(), white)
        val scale = outWidth / page.width
        val m = Matrix().apply { setScale(scale, scale) }
        if (withTemplate) drawTemplate(canvas, page, outWidth, outHeight, scale)
        for (s in page.strokes) renderer.draw(canvas, s, m, scale)
        for (t in page.texts) com.bookedos.inknotes.ink.TextRenderer.draw(canvas, t, m)
    }

    private fun drawTemplate(c: Canvas, page: Snapshot, w: Int, h: Int, scale: Float) {
        if (page.template == Template.BLANK) return
        val step = 64f * scale
        if (step < 4f) return
        var y = step
        while (y < h) { c.drawLine(0f, y, w.toFloat(), y, rule); y += step }
        if (page.template == Template.GRID) {
            var x = step
            while (x < w) { c.drawLine(x, 0f, x, h.toFloat(), rule); x += step }
        }
    }

    /** A small picture of the page, for the notebook list. */
    fun thumbnail(page: Snapshot, width: Int = 240): Bitmap {
        /* 2026-09-21: drawn straight at 240 px a stroke is a fifth of a pixel wide, a faint grey that the list
           then scales down again, and the thumbnails were unreadable on the panel ("impossible to see what they
           actually are"). Render three times larger, take the DARKEST source pixel for each output pixel
           (a box filter would average the ink away), then widen every dark pixel by one: ink reads as ink. */
        val height = (width * page.height / page.width).toInt().coerceAtLeast(1)
        val k = 3
        val big = Bitmap.createBitmap(width * k, height * k, Bitmap.Config.ARGB_8888)
        draw(Canvas(big), page, width * k, height * k)
        val src = IntArray(width * k * height * k); big.getPixels(src, 0, width * k, 0, 0, width * k, height * k); big.recycle()
        val lum = IntArray(width * height)
        for (y in 0 until height) for (x in 0 until width) {
            var m = 255
            for (dy in 0 until k) { val row = (y * k + dy) * width * k + x * k; for (dx in 0 until k) { val c = src[row + dx]; val l = ((c shr 16 and 255) * 299 + (c shr 8 and 255) * 587 + (c and 255) * 114) / 1000; if (l < m) m = l } }
            lum[y * width + x] = m
        }
        val out = IntArray(width * height)
        for (y in 0 until height) for (x in 0 until width) {
            var m = lum[y * width + x]
            if (m > 96) {   /* not ink: keep the paper and the ruling as they are; ink spreads by one pixel */
                for (dy in -1..1) for (dx in -1..1) { val yy = y + dy; val xx = x + dx; if (yy in 0 until height && xx in 0 until width) { val l = lum[yy * width + xx]; if (l <= 96 && l < m) m = l } }
            }
            out[y * width + x] = (0xFF shl 24) or (m shl 16) or (m shl 8) or m
        }
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.setPixels(out, 0, width, 0, 0, width, height)
        return bmp
    }

    fun writeThumbnail(page: Page, dest: File, width: Int = 240): Boolean = writeThumbnail(snapshot(page), dest, width)

    /**
     * Written beside [dest], put onto the storage and renamed into place, as [writeWhole] does for text: written in place, a
     * power cut part way left a broken picture newer than its page, which nothing drew again until the page was edited
     * (2026-12-28). One at a time: a note being left and the Pages screen can both be writing the same page's picture.
     */
    fun writeThumbnail(page: Snapshot, dest: File, width: Int = 240): Boolean = try {
        val bmp = thumbnail(page, width)
        val ok = synchronized(thumbnailWrites) { writePictureWhole(dest) { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        bmp.recycle()
        ok
    } catch (_: Exception) { false }

    private val thumbnailWrites = Any()

    /** [dest] as [write] fills it, whole or not at all: false, and the file as it was, when it could not be written. */
    internal fun writePictureWhole(dest: File, write: (java.io.OutputStream) -> Boolean): Boolean {
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        return try {
            val ok = FileOutputStream(tmp).use { val w = write(it); it.fd.sync(); w }
            if (ok && tmp.renameTo(dest)) true else { tmp.delete(); false }
        } catch (_: Exception) { tmp.delete(); false }
    }

    /**
     * Every page of a notebook as one PDF.
     *
     * Rendered at the page's own document size, so the result is a real vector-ish page rather
     * than an image of a 1264 pixel wide screen blown up.
     */
    fun exportNotebook(library: Library, notebook: Library.Notebook, dest: File): Int =
        exportPages(notebook, notebook.pages, dest, textLayer = false)

    /**
     * Some pages of a notebook as one PDF, optionally with the recognised text behind the ink.
     *
     * The text layer is drawn transparent at each line's own bounding box, so a reader can select
     * and search the handwriting without anything appearing on the page. It is drawn from the saved
     * index, so corrections are carried and the recognition model does not need to be present.
     */
    fun exportPages(
        notebook: Library.Notebook, pageNumbers: List<Int>, dest: File, textLayer: Boolean = false
    ): Int {
        val doc = PdfDocument()
        var written = 0
        try {
            for (n in pageNumbers) {
                val page = Page(notebook.pageFile(n), template = notebook.template)
                page.load()
                val w = page.width.toInt()
                val h = page.height.toInt()
                val info = PdfDocument.PageInfo.Builder(w, h, written + 1).create()
                val pdfPage = doc.startPage(info)
                if (textLayer) drawTextLayer(pdfPage.canvas, notebook, n, w.toFloat() / page.width)
                draw(pdfPage.canvas, page, w, h)
                doc.finishPage(pdfPage)
                page.close()
                written++
            }
            dest.parentFile?.mkdirs()
            FileOutputStream(dest).use { doc.writeTo(it) }
        } finally {
            doc.close()
        }
        return written
    }

    /**
     * The recognised lines, invisible, at the place on the page they were read from.
     *
     * Drawn in white BEFORE the page, not transparent after it. The first version used alpha zero
     * on top and pdftotext extracted nothing from the result: Android's PDF backend drops fully
     * transparent drawing. Drawing first means the page's own white fill, the template and the ink
     * all paint over the glyphs, so nothing shows, while the text stays in the content stream
     * where selection and search find it. Each line is scaled to sit inside its own bounds so a
     * selection lands roughly where the handwriting is.
     */
    private fun drawTextLayer(c: Canvas, notebook: Library.Notebook, pageNumber: Int, scale: Float) {
        val idx = PageIndex(notebook.indexFile(pageNumber)).load()
        if (idx.lines.isEmpty()) return
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        for (line in idx.lines) {
            if (line.text.isBlank()) continue
            val h = (line.bounds.height() * scale).coerceIn(6f, 200f)
            p.textSize = h * 0.8f
            val w = p.measureText(line.text)
            if (w > 0f) {
                val want = (line.bounds.width() * scale).coerceAtLeast(1f)
                p.textSize = (p.textSize * want / w).coerceIn(4f, 300f)
            }
            c.drawText(line.text, line.bounds.left * scale, line.bounds.bottom * scale, p)
        }
    }

    /**
     * One page as a PNG at panel resolution.
     *
     * The design offers this next to PDF and is explicit about the difference: a PNG is flattened,
     * so it is the right thing to paste into a message and the wrong thing to keep, because the
     * strokes stop being strokes. Rendered at the page's own document width so it matches what is
     * on the glass rather than being resampled from it.
     */
    fun exportPng(page: Page, dest: File, width: Int = 0): Boolean = try {
        val w = if (width > 0) width else page.width.toInt()
        val h = (w * page.height / page.width).toInt()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        draw(Canvas(bmp), page, w, h)
        dest.parentFile?.mkdirs()
        val ok = FileOutputStream(dest).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }   // false, not an exception, on a full storage
        bmp.recycle()
        ok
    } catch (_: Exception) { false }

    /**
     * The names [exportPng]'s files get, one for each of [pages] (their places in the notebook, from 0): a PNG holds one
     * page, so "All pages" is a picture of each (2026-12-28: only the first page was saved). One page alone keeps [base].
     */
    fun pngNames(base: String, pages: Int): List<String> = if (pages == 1) listOf("$base.png") else (1..pages).map { "$base p$it.png" }

    /**
     * The recognised text of a page, including any corrections.
     *
     * Read from the saved index rather than re-recognised, which is the whole point: a correction
     * made once is what gets exported, and exporting never needs the model to be present.
     */
    fun pageText(notebook: Library.Notebook, pageNumber: Int): String {
        val recognised = PageIndex(notebook.indexFile(pageNumber)).load().text
        // Typed boxes are read from the page itself, in page order, after the handwriting: they
        // are usually labels on it, and they need no recognition to be exact.
        val page = Page(notebook.pageFile(pageNumber), template = notebook.template)
        val typed = try { page.load(); page.texts.joinToString("\n") { it.text }.trim() }
                    catch (_: Exception) { "" } finally { page.close() }
        return listOf(recognised, typed).filter { it.isNotBlank() }.joinToString("\n\n")
    }

    /**
     * A whole notebook as plain text, one page per block.
     *
     * Pages that were never recognised come out empty rather than absent, so the numbering in the
     * file still lines up with the numbering in the app.
     */
    fun notebookText(notebook: Library.Notebook): String {
        val sb = StringBuilder()
        for ((i, n) in notebook.pages.withIndex()) {
            if (i > 0) sb.append("\n\n")
            sb.append("--- Page ").append(i + 1).append(" ---\n")
            sb.append(pageText(notebook, n))
        }
        return sb.toString().trimEnd() + "\n"
    }
}
