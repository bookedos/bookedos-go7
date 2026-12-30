// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.inknotes

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.bookedos.inknotes.data.Library
import com.bookedos.inknotes.data.Page
import com.bookedos.inknotes.data.PageExport
import com.bookedos.inknotes.data.pictureCutShort
import com.bookedos.inknotes.data.thumbnailIsStale
import com.bookedos.inknotes.ink.StrokeBuilder
import com.bookedos.inknotes.ink.Tool
import com.bookedos.inknotes.ui.NoteActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Downloads, as files in a folder; [failAt] is the file that cannot be written. */
class DownloadsStandIn : ContentProvider() {
    companion object {
        val files = LinkedHashMap<Long, Pair<String, File>>(); var failAt = -1L; var n = 0L; lateinit var dir: File
        fun reset(d: File) { files.clear(); failAt = -1; n = 0; dir = d }
    }
    override fun onCreate() = true
    override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?) = null
    override fun getType(u: Uri) = "image/png"
    override fun insert(u: Uri, v: ContentValues?): Uri { val id = ++n; files[id] = v!!.getAsString("_display_name") to File(dir, "m$id"); return ContentUris.withAppendedId(u, id) }
    override fun delete(u: Uri, s: String?, a: Array<String>?): Int { files.remove(ContentUris.parseId(u))?.second?.delete(); return 1 }
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 1
    override fun openFile(u: Uri, mode: String): ParcelFileDescriptor {
        val id = ContentUris.parseId(u); if (id == failAt) { files[id]!!.second.createNewFile(); return ParcelFileDescriptor.open(files[id]!!.second, ParcelFileDescriptor.MODE_READ_ONLY) }   // writing to it fails, as on a full storage
        return ParcelFileDescriptor.open(files[id]!!.second, ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE)
    }
}

/** Share > All pages > PNG on the real screen (2026-12-28: only the first page came out), and the pages' preview pictures. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharePagesTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<Context>()
    private val names get() = DownloadsStandIn.files.values.map { it.first }

    private fun stroked(p: Page, x: Float) { val b = StrokeBuilder(); b.begin(Tool.PEN, 3f, 0L); for (i in 0..10) b.add(x, 300f + i * 10, 0.5f, i * 10L); p.add(b.build(p.newStrokeId())!!) }
    private fun note(pages: Int): NoteActivity {
        DownloadsStandIn.reset(File(ctx.cacheDir, "media").also { it.deleteRecursively(); it.mkdirs() })
        Robolectric.setupContentProvider(DownloadsStandIn::class.java, "media")
        val lib = Library(ctx); val nb = lib.create("Trip"); repeat(pages - 1) { lib.addPage(nb) }
        for (n in nb.pages) Page(nb.pageFile(n)).also { p -> p.load(); stroked(p, 100f * n); p.close() }
        return Robolectric.buildActivity(NoteActivity::class.java, Intent(ctx, NoteActivity::class.java).putExtra(NoteActivity.EXTRA_NOTEBOOK, nb.id)).setup().get()
    }
    private fun share(a: NoteActivity, send: Boolean, done: () -> Boolean) {
        for (n in listOf("shareFormat", "shareScope")) NoteActivity::class.java.getDeclaredField(n).also { it.isAccessible = true }.setInt(a, 1)
        NoteActivity::class.java.getDeclaredMethod("doShare", Boolean::class.java).also { it.isAccessible = true }.invoke(a, send)
        val end = System.currentTimeMillis() + 20_000
        while (!done()) { if (System.currentTimeMillis() > end) throw AssertionError("not done: $names, ${toast()}"); Thread.sleep(10); shadowOf(Looper.getMainLooper()).idle() }
    }
    private fun toast() = org.robolectric.shadows.ShadowToast.getTextOfLatestToast().orEmpty()

    @Test fun `every page is a picture of its own in Downloads`() {
        val a = note(3); share(a, false) { toast().startsWith("Saved") }
        assertEquals(listOf("Trip p1.png", "Trip p2.png", "Trip p3.png"), names)
        assertEquals("three different pages", 3, DownloadsStandIn.files.values.map { it.second.readBytes().contentHashCode() }.distinct().size)
        for ((_, f) in DownloadsStandIn.files.values) assertNotNull(BitmapFactory.decodeFile(f.path))
    }

    @Test fun `sharing hands over all of them at once`() {
        val a = note(3); var i: Intent? = null
        share(a, true) { i = i ?: shadowOf(a).nextStartedActivity; i != null }
        @Suppress("DEPRECATION") val inner = i!!.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND_MULTIPLE, inner.action); assertEquals("image/png", inner.type)
        @Suppress("DEPRECATION") assertEquals(3, inner.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)!!.size)
        assertTrue(inner.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }

    @Test fun `one that cannot be saved takes the others with it`() {
        val a = note(3); DownloadsStandIn.failAt = 2
        share(a, false) { toast().startsWith("Could not save") }
        assertEquals("Could not save Trip p2.png. No pages were saved.", toast()); assertTrue(names.isEmpty())
    }

    @Test fun `a notebook of one page is one picture with its own name`() {
        val a = note(1); share(a, false) { toast().startsWith("Saved") }
        assertEquals(listOf("Trip.png"), names)
    }

    @Test fun `a preview picture is written whole, and one cut short is made again`() {
        val d = File(ctx.cacheDir, "previews").also { it.deleteRecursively(); it.mkdirs() }
        val page = Page(File(d, "page-1.ink")).also { it.load(); stroked(it, 200f) }
        val file = File(d, "page-1.ink"); val t = File(d, "thumb2-1.png")
        t.writeText("the old picture"); assertTrue(t.setWritable(false))   // a new file renamed over it can take its place; writing into it cannot
        assertTrue(PageExport.writeThumbnail(PageExport.snapshot(page), t)); assertFalse(File(d, "thumb2-1.png.tmp").exists())
        assertNotNull(BitmapFactory.decodeFile(t.path)); assertFalse(pictureCutShort(t))
        page.close(); file.setLastModified(t.lastModified() - 5_000)
        assertFalse("whole and newer than its page", thumbnailIsStale(file, t))
        t.setWritable(true); t.writeBytes(t.readBytes().let { it.copyOf(it.size / 2) })
        assertTrue("cut short", thumbnailIsStale(file, t))
        // the shelf makes it again too
        val lib = Library(ctx); val nb = lib.create("Shelf"); val n = nb.pages.first()
        Page(nb.pageFile(n)).also { it.load(); stroked(it, 200f); it.close() }
        nb.thumbFile(n).writeBytes(t.readBytes()); assertTrue(pictureCutShort(nb.thumbFile(n)))
        Robolectric.buildActivity(com.bookedos.inknotes.ui.LibraryActivity::class.java).setup()
        val end = System.currentTimeMillis() + 10_000
        while (pictureCutShort(nb.thumbFile(n)) && System.currentTimeMillis() < end) Thread.sleep(10)
        assertFalse(pictureCutShort(nb.thumbFile(n)))
    }
}
