// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader

import android.app.Application
import android.app.job.JobScheduler
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.core.app.ApplicationProvider
import com.bookedos.reader.data.*
import com.bookedos.reader.ui.LibraryQuery
import com.bookedos.reader.ui.LibraryRepository
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BookEnrichmentTest {
    private val ctx
        get() = ApplicationProvider.getApplicationContext<Application>()

    private val db
        get() = Db.of(ctx)

    private val prefs
        get() = Prefs(ctx)

    private val store
        get() = LibraryMetadata(db)

    private val importer
        get() = Importer(ctx, db)

    private val urls = mutableListOf<String>()
    private val isbn = "9780441172719"
    private val apple =
        """{"results":[{"kind":"ebook","trackId":42,"trackName":"Dune","artistName":"Frank Herbert","description":"<b>Desert.</b>","genres":["Books","Sci-Fi & Fantasy","Science Fiction"],"artworkUrl100":"https://is1-ssl.mzstatic.com/image/thumb/test/100x100bb.jpg","releaseDate":"1965-08-01T00:00:00Z","userRatingCount":200,"averageUserRating":4.2}]}"""
    private val feed =
        """{"feed":{"entry":[{"author":{"name":{"label":"Jo"}},"im:rating":{"label":"4"},"content":{"label":"Loved it."}}]}}"""
    private val image
        get() =
            ByteArrayOutputStream()
                .also {
                    Bitmap.createBitmap(240, 320, Bitmap.Config.ARGB_8888)
                        .compress(Bitmap.CompressFormat.PNG, 90, it)
                }
                .toByteArray()

    private var time = 1000000000L

    @Before
    fun reset() {
        ctx.getSharedPreferences("reader", 0).edit().clear().commit()
        db.writableDatabase.execSQL("DELETE FROM books")
        File(ctx.cacheDir, "book-lookup-v1").deleteRecursively()
        prefs.onlineBookDetails = true
    }

    private fun add(uri: String = "fixture:1", author: String = "Frank Herbert") =
        db.addBook(uri, "/missing/book.epub", "Dune", author, "epub", 20)

    private fun worker(
        download: (String) -> ByteArray = { image },
        read: (String) -> String = { if ("rss" in it) feed else apple },
    ) =
        BookEnrichment(
            ctx,
            db,
            BookLookup(
                ctx.cacheDir,
                {
                    urls += it
                    JSONObject(read(it))
                },
                { time },
            ),
            {
                urls += it
                download(it)
            },
            { time },
        )

    private fun BookEnrichment.run() = runBatch(10, { true }, {}, {})

    @Test
    fun realImportQueuesNetworkJobAndFillsTextPageWithoutChangingFileOrReadingState() {
        val epub = File(ctx.filesDir, "fixture.epub")
        ZipOutputStream(epub.outputStream()).use { zip ->
            fun entry(path: String, body: String) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(body.toByteArray())
                zip.closeEntry()
            }
            entry(
                "META-INF/container.xml",
                """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""",
            )
            entry(
                "book.opf",
                """<package><metadata><dc:title>Dune</dc:title><dc:creator>Frank Herbert</dc:creator><dc:identifier>$isbn</dc:identifier></metadata><manifest><item id="p" href="p.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="p"/></spine></package>""",
            )
            entry("p.xhtml", "<html><body><p>Private text.</p></body></html>")
        }
        val id = (importer.importFile(epub) as Importer.Result.Added).id
        val scheduler = ctx.getSystemService(JobScheduler::class.java)!!
        assertNotNull(scheduler.getPendingJob(BookDetailsJob.ID)?.requiredNetwork)
        val original = importer.coverFile(id).readBytes()
        val opened = db.recordOpen(id)
        ReadingHistory.rate(db, id, 5)
        val task = worker()
        assertFalse(task.run())
        assertEquals(3, urls.size)
        assertTrue(urls.first().contains("isbn=$isbn"))
        assertFalse(urls.any { "Private" in it || "Frank" in it || "Dune" in it })
        assertTrue(urls.last().endsWith("400x400bb.jpg"))
        assertEquals("<b>Desert.</b>" to "Apple Books", store.description(id))
        assertEquals(240, BitmapFactory.decodeFile(importer.displayCover(id).path).width)
        assertArrayEquals(original, importer.coverFile(id).readBytes())
        assertArrayEquals(epub.readBytes(), File(db.book(id)!!.path).readBytes())
        val entry = LibraryRepository(ctx, db).load(null).single()
        assertTrue(LibraryQuery("category:\"Science fiction\"").parse()(entry))
        assertEquals("1965-08-01", entry.meta.date)
        assertEquals(5, entry.data.rating)
        assertEquals(4.2, entry.data.catalogRating!!, 0.01)
        assertEquals(opened, entry.item.opened)
        val key = LookupKey.from(listOf(isbn), "Dune", "Frank Herbert")!!
        assertEquals("Loved it.", BookLookup(ctx.cacheDir).cached(key)!!.info.reviews.single().body)
        urls.clear()
        File(ctx.cacheDir, "book-lookup-v1").deleteRecursively()
        assertFalse(task.run())
        assertTrue(urls.isEmpty())
        db.rename(id, "Other", "Author")
        assertEquals("", store.synopsis(id))
        assertEquals(importer.coverFile(id), importer.displayCover(id))
    }

    @Test
    fun preservesManualChoicesLocalCoverAndDescriptionAndSkipsCompleteBooks() {
        val id = add()
        val original = image
        importer.coverFile(id).writeBytes(original)
        store.put(id, "EPUB", Metadata(listOf(Subject("History")), synopsis = "Local"))
        val task = worker()
        assertFalse(task.run())
        assertTrue(urls.isEmpty())
        store.choose(id, emptySet())
        store.put(id, "EPUB", Metadata(date = "1982"))
        assertFalse(task.run())
        assertEquals(2, urls.size)
        assertEquals(emptySet<String>(), store.chosen(id))
        assertEquals("1982", store.snapshot()[id]!!.metadata.date)
        assertFalse(importer.onlineCover(id).exists())
        assertArrayEquals(original, importer.displayCover(id).readBytes())
    }

    @Test
    fun optOutCancelsQueuedWorkAndRefusesUnidentifiedAndBorrowedItems() {
        add(author = "")
        add("libby:loan")
        val task = worker()
        assertFalse(task.run())
        add("fixture:2")
        BookDetailsJob.schedule(ctx)
        prefs.onlineBookDetails = false
        BookDetailsJob.schedule(ctx)
        assertNull(
            ctx.getSystemService(JobScheduler::class.java)!!.getPendingJob(BookDetailsJob.ID)
        )
        assertFalse(task.run())
        assertTrue(urls.isEmpty())
    }

    @Test
    fun cancellationAndRenamesDuringLookupCannotAttachStaleRecords() {
        val id = add()
        val task =
            worker(
                download = {
                    prefs.onlineBookDetails = false
                    image
                }
            )
        assertFalse(task.run())
        assertEquals("", store.synopsis(id))
        assertFalse(importer.onlineCover(id).exists())
        prefs.onlineBookDetails = true
        assertFalse(
            worker(
                    download = {
                        db.rename(id, "Other", "Author")
                        image
                    }
                )
                .run()
        )
        assertEquals("", store.synopsis(id))
        assertFalse(importer.onlineCover(id).exists())
    }

    @Test
    fun missingAppleFieldsUseOpenLibraryWithoutLosingReviewsOrMixingSources() {
        val id = add()
        val task = worker { url ->
            when {
                "rss" in url -> feed
                "itunes" in url ->
                    apple.replace("Science Fiction", "Misc").replace("artworkUrl100", "bad")
                "search.json" in url ->
                    """{"docs":[{"key":"/works/OL123W","title":"Dune","author_name":["Herbert, Frank"],"cover_i":51}]}"""
                else -> """{"description":"Other edition","subjects":["Science fiction"]}"""
            }
        }
        assertFalse(task.run())
        assertTrue(urls.last().contains("covers.openlibrary.org/b/id/51-M.jpg"))
        assertEquals("<b>Desert.</b>" to "Apple Books", store.description(id))
        assertEquals(
            setOf("Fiction / Science fiction"),
            Categories.assign(store.snapshot()[id]!!.metadata.subjects),
        )
    }

    @Test
    fun outagesRetryButMissesAreCheckpointedAcrossLaunches() {
        add()
        assertTrue(worker { throw IOException("offline") }.run())
        val miss = worker { if ("itunes" in it) """{"results":[]}""" else """{"docs":[]}""" }
        assertFalse(miss.run())
        urls.clear()
        time += 86400000L
        assertFalse(miss.run())
        assertTrue(urls.isEmpty())
        time += 31L * 86400000L
        assertFalse(miss.run())
        assertEquals(2, urls.size)
    }

    @Test
    fun malformedCoversDoNotSuppressMetadataOrPermitThirdPartyRequests() {
        assertEquals(
            "",
            CatalogCover.apple("https://is1-ssl.mzstatic.com.example.org/100x100bb.jpg"),
        )
        assertEquals(
            "",
            CatalogCover.apple("https://evil.example@is1-ssl.mzstatic.com/100x100bb.jpg"),
        )
        assertEquals("", CatalogCover.apple("http://is1-ssl.mzstatic.com/100x100bb.jpg"))
        val id = add(author = "")
        store.put(id, "EPUB", Metadata(identifiers = listOf(isbn), synopsis = "Embedded"))
        assertFalse(worker(download = { byteArrayOf(1, 2, 3) }).run())
        assertEquals("Frank Herbert", db.book(id)!!.author)
        assertEquals("Embedded", store.synopsis(id))
        assertFalse(importer.onlineCover(id).exists())
        assertEquals(
            setOf("Fiction / Science fiction"),
            Categories.assign(store.snapshot()[id]!!.metadata.subjects),
        )
    }

    @Test
    fun isbnOnlyFilenameRestoresTitleAuthorAndCachedReviewsWithoutSendingPath() {
        val id = db.addBook("fixture:private", "/private/file.pdf", isbn, "", "pdf", 20)
        assertFalse(worker().run())
        assertTrue(urls.first().contains("isbn=$isbn"))
        assertFalse(urls.any { "private" in it || "Dune" in it || "Frank" in it })
        assertEquals("Dune", db.book(id)!!.title)
        assertEquals("Frank Herbert", db.book(id)!!.author)
        val key = LookupKey.from(emptyList(), "Dune", "Frank Herbert")!!
        assertEquals("Loved it.", BookLookup(ctx.cacheDir).cached(key)!!.info.reviews.single().body)
    }

    @Test
    fun newestFirstBatchesResumeAndReuseLookups() {
        val first = add("fixture:first")
        val second = add("fixture:second")
        val third = add("fixture:third")
        val task = worker()
        assertTrue(task.runBatch(1, { true }, { fail() }, {}))
        assertEquals("", store.synopsis(first))
        assertEquals("", store.synopsis(second))
        assertEquals("<b>Desert.</b>", store.synopsis(third))
        var pauses = 0
        assertFalse(task.runBatch(3, { true }, { pauses++ }, {}))
        assertEquals(1, pauses)
        assertEquals("<b>Desert.</b>", store.synopsis(first))
        assertEquals(1, urls.count { "search?" in it })
        assertEquals(1, urls.count { "rss" in it })
    }

    @Test
    fun allowsOnlyExpectedArchiveImageRedirects() {
        fun allowed(raw: String) = CatalogCover.archiveRedirect(java.net.URI(raw))
        assertTrue(allowed("https://archive.org/download/m_covers_0014/test.jpg"))
        assertTrue(allowed("https://ia801601.us.archive.org/view_archive.php?file=test.jpg"))
        assertFalse(allowed("https://archive.org.example.com/download/test.jpg"))
        assertFalse(allowed("https://archive.org:81/download/test.jpg"))
        assertFalse(allowed("http://archive.org/download/test.jpg"))
        assertFalse(allowed("https://ia801601.us.archive.org/elsewhere"))
    }
}
