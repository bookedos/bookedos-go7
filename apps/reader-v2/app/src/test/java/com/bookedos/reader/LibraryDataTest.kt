// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.bookedos.reader.data.*
import com.bookedos.reader.plugin.libby.Hold
import com.bookedos.reader.plugin.libby.Loan
import com.bookedos.reader.plugin.libby.Shelf
import com.bookedos.reader.plugin.libby.TitleInfo
import com.bookedos.reader.ui.*
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LibraryDataTest {
    private val ctx
        get() = ApplicationProvider.getApplicationContext<Application>()

    private val db
        get() = Db.of(ctx)

    private val store
        get() = LibraryMetadata(db)

    @Before
    fun reset() {
        ctx.getSharedPreferences("reader", 0).edit().clear().commit()
        db.writableDatabase.execSQL("DELETE FROM books")
    }

    private fun add(i: Int = 0) =
        db.addBook("fixture:$i", "/missing/$i.epub", "Ocean $i", "Íris Bell", "epub", 100)

    private fun snapshot() = LibraryRepository(ctx, db).load(null)

    private fun epub(name: String) =
        File(ctx.filesDir, name).also { f ->
            ZipOutputStream(f.outputStream()).use { zip ->
                fun entry(path: String, body: String) {
                    zip.putNextEntry(ZipEntry(path))
                    zip.write(body.toByteArray())
                    zip.closeEntry()
                }
                entry(
                    "META-INF/container.xml",
                    """<container><rootfiles><rootfile full-path="OEBPS/book.opf"/></rootfiles></container>""",
                )
                entry(
                    "OEBPS/book.opf",
                    """<package xmlns:dc="http://purl.org/dc/elements/1.1/"><metadata>
                <dc:title>Tides</dc:title><dc:creator>Íris Bell</dc:creator><dc:creator>Pat Hall</dc:creator>
                <dc:subject>Birds</dc:subject><dc:subject>Ornithology</dc:subject>
                <dc:description>Secret coastline</dc:description><dc:language>fr</dc:language>
                <meta name="calibre:series" content="Harbour"/><meta name="calibre:series_index" content="2.5"/>
                <dc:identifier>9780000000002</dc:identifier></metadata>
                <manifest><item id="p" href="p.xhtml" media-type="application/xhtml+xml"/></manifest>
                <spine><itemref idref="p"/></spine></package>""",
                )
                entry("OEBPS/p.xhtml", "<html><body><p>HiddenNarrative</p></body></html>")
            }
        }

    @Test
    fun folderDefaultAppliesOnlyAfterApproval() {
        val doc =
            android.provider.DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents",
                "primary:Books/Travel/book.epub",
            )
        val id = db.addBook(doc.toString(), "/missing/book.epub", "One", "Author", "epub", 20)
        val prefs = Prefs(ctx)
        assertEquals(setOf(Categories.REVIEW), snapshot().single().categories)
        prefs.setFolderCategory("primary:Books/Travel", "Travel")
        assertEquals(setOf("Travel"), snapshot().single().categories)
        store.put(id, "EPUB", Metadata(listOf(Subject("history"))))
        assertEquals(setOf("History"), snapshot().single().categories)
        store.choose(id, setOf("Comics"))
        assertEquals(setOf("Comics"), snapshot().single().categories)
        prefs.setFolderCategory("primary:Books/Travel", null)
        assertNull(prefs.folderCategory("primary:Books/Travel"))
    }

    @Test
    fun realImportAndCorrectionsSurviveRescan() {
        val file = epub("tides.epub")
        val r = Importer(ctx, db).importFile(file) as Importer.Result.Added
        val e = snapshot().single()
        assertEquals("Secret coastline", store.synopsis(r.id))
        assertEquals(listOf("Íris Bell", "Pat Hall"), e.meta.authors)
        assertEquals(2.5, e.meta.number!!, 0.0)
        assertEquals(1, Scope().counts(listOf(e)).second["Science & Nature"])
        assertTrue(LibraryQuery("series:\"Harbour\" series_index:>=2").parse()(e))
        assertTrue(LibraryQuery("author:\"Iris Bell\" format:=EPUB").parse()(e))
        assertFalse(LibraryQuery("coastline or HiddenNarrative").parse()(e))
        store.choose(r.id, setOf("History"))
        store.index(r.id, file)
        assertEquals(setOf("History"), snapshot().single().categories)
        store.choose(r.id, emptySet())
        assertEquals(setOf(Categories.REVIEW), snapshot().single().categories)
        store.choose(r.id, null)
        assertTrue("Science & Nature / Wildlife" in snapshot().single().categories)
    }

    @Test
    fun upgradeAndResumeDoNotRewriteReadingData() {
        val file = epub("upgrade.epub")
        val db6 = Db(ctx)
        val ids =
            (1..3).map {
                db6.addBook("old:$it", file.path, "Old $it", "Reader", "epub", file.length())
            }
        val id = ids.first()
        db6.book(id)!!.apply {
            progress = 0.3f
            opened = 123
            db6.saveProgress(this)
        }
        db6.addBookmark(id, 2, 15, "bookmark")
        val w = db6.writableDatabase
        for (name in listOf("library_review", "library_choice", "library_term", "library_meta")) {
            w.execSQL("DROP TRIGGER remove_$name")
            w.execSQL("DROP TABLE $name")
        }
        w.version = 6
        db6.close()
        val upgraded = Db(ctx)
        assertEquals(7, upgraded.readableDatabase.version)
        val metadata = LibraryMetadata(upgraded)
        var n = 0
        metadata.backfill({ ++n < 3 }, {})
        assertEquals(1, metadata.snapshot().size)
        metadata.backfill({ true }, {})
        assertEquals(3, metadata.snapshot().size)
        metadata.backfill({ true }, { fail("No remaining batch") })
        assertEquals(123L, upgraded.book(id)!!.opened)
        assertEquals(0.3f, upgraded.book(id)!!.progress, 0.001f)
        assertEquals(1, upgraded.bookmarks(id).size)
        upgraded.close()
    }

    @Test
    fun additionsAndOpensShareATimelineOnBothShelves() {
        val old = add(0)
        val middle = add(1)
        val fresh = add(2)
        val w = db.writableDatabase
        fun stamp(id: Long, added: Long, opened: Long) =
            w.execSQL("UPDATE books SET added=?, opened=? WHERE id=?", arrayOf(added, opened, id))
        stamp(old, 1, 300)
        stamp(middle, 2, 200)
        stamp(fresh, 400, 0)
        fun checkBoth(vararg ids: Long) {
            val all = snapshot()
            val expected = ids.toList()
            assertEquals(
                expected,
                LibraryQuery.sorted(all, listOf("-recent")).map { it.item.localId },
            )
            assertEquals(
                expected,
                ShelfList.sorted(all.map { it.item }, "recent").map { it.localId },
            )
        }
        checkBoth(fresh, old, middle)
        assertEquals(old, LibraryQuery.sorted(snapshot(), listOf("-opened")).first().item.localId)
        db.recordOpen(middle)
        checkBoth(middle, fresh, old)
        assertEquals(fresh, LibraryQuery.sorted(snapshot(), listOf("-added")).first().item.localId)
        assertEquals(0f, db.book(middle)!!.progress, 0f)
        stamp(middle, 400, 0)
        checkBoth(fresh, middle, old)
        assertEquals("-recent", LibraryQuery.promote(listOf("title"), "recent").first())
    }

    @Test
    fun ribbonExpiresOnFirstOpenOrAfterOneWeek() {
        val id = add()
        val then = db.book(id)!!.added
        val entry = snapshot().single()
        assertEquals("New", entry.ribbon(then))
        assertEquals("New", entry.ribbon(then + 7 * 86_400_000L - 1))
        assertNull(entry.ribbon(then + 7 * 86_400_000L))
        db.recordOpen(id)
        assertEquals("Started", snapshot().single().ribbon(then))
        val record = db.book(id)!!
        record.finished = true
        record.progress = 0.37f
        db.saveProgress(record)
        assertEquals("37%", snapshot().single().ribbon(then))
        record.progress = 1f
        db.saveProgress(record)
        assertEquals("Read", snapshot().single().ribbon(then))
    }

    @Test
    fun fiveThousandBooksAndPageBoundaries() {
        val w = db.writableDatabase
        w.beginTransaction()
        try {
            repeat(5000) { add(it) }
            w.execSQL("UPDATE books SET added=42, opened=18")
            w.setTransactionSuccessful()
        } finally {
            w.endTransaction()
        }
        val all = snapshot()
        assertEquals(5000, all.size)
        val sorted = LibraryQuery.sorted(all, listOf("-recent"))
        assertEquals(5000, sorted.map { it.key }.distinct().size)
        for (cap in listOf(1, 4, 6, 7)) for (n in listOf(0, 1, cap, cap + 1, 500, 5000)) {
            val books = sorted.take(n)
            val pages = 0 until (n + cap - 1) / cap
            assertEquals(books, pages.flatMap { books.dropPage(it, cap) })
            assertEquals(
                books.reversed(),
                pages.reversed().flatMap { books.dropPage(it, cap).reversed() },
            )
        }
        assertEquals(5000, all.count(LibraryQuery("author:\"Iris Bell\"").parse()))
        assertTrue(add(5001) > 0)
    }

    @Test
    fun fetchedRatingsCanBeComparedWithoutIndexingReviewText() {
        val id = add()
        val b = db.book(id)!!
        store.catalogRating(id, b.title, b.author, 4.54)
        val row = snapshot().single()
        assertEquals("4.5 / 5", row.column("rating"))
        assertTrue(LibraryQuery("rating:>=4.5").parse()(row))
        assertTrue(row.meta.identifiers.isEmpty())
        store.review(id, Review("", "", "Saved note", 3, false, ""))
        assertEquals("3 / 5", snapshot().single().column("rating"))
        store.clearReview(id)
        db.rename(id, "Another book", b.author)
        assertEquals("—", snapshot().single().column("rating"))
        db.deleteBook(id)
        assertTrue(store.snapshot().isEmpty())
    }

    @Test
    fun reviewDataQueryAndCleanup() {
        val id = add()
        val col = db.addCollection("Club")
        db.setInCollection(col, id, true)
        store.put(id, "EPUB", Metadata(listOf(Subject("Mystery")), language = "fr"))
        store.review(id, Review("", "", "Quicksilver", 4, true, "2026"))
        store.review(id, Review("Club", "Ada", "A fine read.", 5, false, ""))
        assertEquals(2, store.reviews(id).size)
        assertTrue(store.reviews(id).first().spoiler)
        val e = snapshot().single()
        assertTrue(LibraryQuery("""tag:"=Mystery" and not status:finished""").parse()(e))
        assertTrue(LibraryQuery("(language:fr or language:en) rating:>=4").parse()(e))
        assertFalse(LibraryQuery("Quicksilver").parse()(e))
        assertTrue(Scope(collection = col).matches(e))
        assertTrue(runCatching { LibraryQuery("text:read").parse() }.isFailure)
        db.deleteBook(id)
        assertTrue(store.reviews(id).isEmpty())
        assertTrue(store.snapshot().isEmpty())
    }

    @Test
    fun independentPreferencesAndReadOnlyGrant() {
        val prefs = Prefs(ctx)
        assertFalse(prefs.onlineBookDetails)
        assertEquals("BookedReader", prefs.readerChoice)
        prefs.libraryView = "compact"
        prefs.readerChoice = "KOReader"
        assertEquals("compact", prefs.libraryView)
        assertEquals("KOReader", prefs.readerChoice)
        val r = Importer(ctx, db).importFile(epub("test.epub")) as Importer.Result.Added
        val file = ReadingProvider.eligible(ctx, r.id)!!
        val uri = ReadingProvider.address(ctx, r.id, file)
        val p =
            Robolectric.setupContentProvider(
                ReadingProvider::class.java,
                ctx.packageName + ".reading",
            )
        assertEquals("application/epub+zip", p.getType(uri))
        assertTrue(runCatching { p.openFile(uri, "w") }.isFailure)
        assertTrue(runCatching { p.openFile(Uri.withAppendedPath(uri, "else"), "r") }.isFailure)
        p.openFile(uri, "r").use { assertTrue(it.statSize > 0) }
        db.setPluginBook(r.id, "libby", "test/test", 123)
        assertNull(ReadingProvider.eligible(ctx, r.id))
        assertTrue(runCatching { p.openFile(uri, "r") }.isFailure)
    }

    @Test
    fun askAndUnavailableNeverAutomaticallyOpenOrChangeSettings() {
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val prefs = Prefs(ctx)
        val id = add()
        val item = ShelfItem.Book(db.book(id)!!, Source.LOCAL)
        for (choice in listOf("Ask each time", "KOReader")) {
            prefs.readerChoice = choice
            BookOpener.open(activity, item)
            ShadowAlertDialog.getLatestAlertDialog().getButton(-2).performClick()
            assertNull(shadowOf(activity).nextStartedActivity)
            assertEquals(choice, prefs.readerChoice)
            assertEquals(0L, db.book(id)!!.opened)
        }
        prefs.readerChoice = "BookedReader"
        BookOpener.open(activity, item)
        assertEquals(
            ReaderActivity::class.java.name,
            shadowOf(activity).nextStartedActivity.component!!.className,
        )
    }

    @Test
    fun mixedCardsAndProviderSubjects() {
        val info =
            TitleInfo(
                "same",
                "Local",
                "Reader",
                "",
                "ebook",
                emptyList(),
                subjects = listOf("Physics"),
            )
        val id = add()
        db.setPluginBook(id, "libby", "one/same", 123)
        val data =
            Shelf(
                emptyList(),
                listOf(Loan(info, "one", 123), Loan(info, "two", 123)),
                listOf(Hold(info, "three", false, 2, 4, 1, 8, false, false)),
            )
        val rows = LibraryRepository(ctx, db).load(data)
        assertEquals(setOf("b$id", "ltwo/same", "hthree/same"), rows.map { it.key }.toSet())
        assertTrue(rows.all { "Science & Nature" in it.categories })
        assertEquals("Unknown", rows.first { it.key == "ltwo/same" }.status)
        assertFalse(Scope(status = "Unread").matches(rows.last()))
        assertEquals("On hold", rows.last().status)
        val xml =
            """<feed><entry><title>Fens</title><category term="Birds"/><category term="HIS000000" scheme="BISAC" label="History"/>
            <summary>Wetlands</summary></entry></feed>"""
        val item = Opds.parse(xml.byteInputStream(), "https://example.test").entries.single()
        assertEquals("Wetlands", item.description)
        assertEquals(
            setOf("Science & Nature / Wildlife", "History"),
            Categories.assign(item.subjects),
        )
    }

    @Test
    fun multiSortIsNumericAndStable() {
        listOf(10.0, 2.0, 2.5, null).forEachIndexed { i, n ->
            store.put(add(i), "EPUB", Metadata(number = n))
        }
        assertEquals(
            listOf(2.0, 2.5, 10.0, null),
            LibraryQuery.sorted(snapshot(), listOf("series_index")).map { it.meta.number },
        )
        val initial = listOf("series", "title", "format")
        assertEquals(listOf("-rating", "series", "title"), LibraryQuery.promote(initial, "rating"))
        assertEquals(listOf("-series", "title", "format"), LibraryQuery.promote(initial, "series"))
    }

    @Test
    fun batchUndoRestoresOverridesAndExistingMembership() {
        val ids = (1..4).map { add(it) }.toSet()
        val (auto, empty, manual, changed) = ids.toList()
        val group = db.addCollection("Readers")
        db.setInCollection(group, auto, true)
        store.choose(empty, emptySet())
        store.choose(manual, setOf("Travel", "History"))
        val batch = LibraryBatch(db)
        val undo = batch.categorize(ids, "Fiction")
        assertTrue(ids.all { store.chosen(it) == setOf("Fiction") })
        store.choose(changed, setOf("Technology"))
        undo()
        assertNull(store.chosen(auto))
        assertEquals(emptySet<String>(), store.chosen(empty))
        assertEquals(setOf("Travel", "History"), store.chosen(manual))
        assertEquals(setOf("Technology"), store.chosen(changed))
        val remove = batch.collect(ids, group)
        assertEquals(4, db.booksIn(group).size)
        remove()
        assertEquals(auto, db.booksIn(group).single().id)
        assertTrue(runCatching { batch.categorize(ids + Long.MAX_VALUE, "History") }.isFailure)
        assertNull(store.chosen(auto))
    }

    @Test
    fun displayAndSortUseNumericProgressAndSeries() {
        listOf(10.0, 2.5, null, 1.0).forEachIndexed { i, n ->
            val id = add(i)
            store.put(id, "EPUB", Metadata(series = "Tide", number = n, authors = listOf("Other")))
            db.book(id)!!.apply {
                pageCount = 101
                page = listOf(8, 30, 0, 99)[i]
                opened = 1
                db.saveProgress(this)
            }
        }
        val rows = snapshot()
        assertEquals(
            listOf("Tide #1", "Tide #2.5", "Tide #10", "Tide · #?"),
            LibraryQuery.sorted(rows, listOf("series")).map { it.column("series") },
        )
        assertEquals(
            listOf("99%", "30%", "8%", "Reading"),
            LibraryQuery.sorted(rows, listOf("-progress")).map { it.progress },
        )
        assertEquals("-added", LibraryQuery.promote(listOf("title"), "added").first())
        val scope = Scope(author = "Other", series = "Tide")
        assertEquals(scope, Scope.from(scope.json()))
        assertEquals(4, rows.count(scope::matches))
    }

    @Test
    fun externalOpenAndPersonalReviewAreIndependent() {
        val id = add()
        Prefs(ctx).externalOpen(id, db.recordOpen(id))
        val row = snapshot().single()
        assertEquals("Opened", row.ribbon(System.currentTimeMillis()))
        assertEquals("Opened", row.progress)
        store.review(id, Review("Club", "Jane", "Note", 4, false, ""))
        store.review(id, Review("Club", "Jane", "Replacement", 5, false, ""))
        store.review(id, Review("", "", "Mine", 2, false, ""))
        store.clearReview(id)
        assertEquals("Replacement", store.reviews(id).single().body)
    }

    @Test
    fun translatedAndQualifiedTopics() {
        for ((term, expected) in
            listOf(
                "Paris (France) -- Fiction" to "Fiction",
                "Dogs -- Juvenile fiction" to "Children & YA",
                "Québec -- History -- 19th century" to "History",
                "Ciencia ficción" to "Fiction / Science fiction",
                "Roman policier" to "Fiction / Mystery",
                "Ornithology -- Field guides" to "Science & Nature / Wildlife",
            )) assertEquals(setOf(expected), Categories.assign(listOf(Subject(term))))
    }

    private fun library() =
        Robolectric.buildActivity(LibraryActivity::class.java)
            .setup()
            .windowFocusChanged(true)
            .get()

    private fun invoke(a: LibraryActivity, name: String, b: Db.Book) =
        a.javaClass
            .getDeclaredMethod(name, Db.Book::class.java)
            .apply { isAccessible = true }
            .invoke(a, b)

    @Test
    fun removalExportUsesReaderPageNumbers() {
        val src = epub("export.epub")
        val id = (Importer(ctx, db).importFile(src) as Importer.Result.Added).id
        db.book(id)!!
            .apply {
                pageCount = 501
                page = 50
            }
            .let(db::saveProgress)
        db.saveTextChars(id, 160000)
        db.addHighlight(id, 100, 40, "Passage", "[]", "a note", pages = 501)
        db.addBookmark(id, 100, 40, "key", 501)
        store.review(id, Review("Club", "Ada", "Text", 4, true, "2026"))
        val b = db.book(id)!!
        val expected = ReaderActivity.savedPage(b, db.highlights(id).single())
        val a = library()
        val text = a.bookMarkdown(b)
        assertTrue(text, text.contains("Contains spoilers"))
        assertTrue(text, text.contains("(p. $expected)") && text.contains("page $expected)"))
    }

    @Test
    fun keepOriginalAndClearAnnotationsOnRemoval() {
        val src = epub("remove.epub")
        val id = (Importer(ctx, db).importFile(src) as Importer.Result.Added).id
        db.addBookmark(id, 1, 5, "A")
        store.review(id, Review("Club", "Ada", "Text", 4, true, "2026"))
        val b = db.book(id)!!
        val a = library()
        invoke(a, "remove", b)
        assertTrue(src.exists())
        assertFalse(File(b.path).exists())
        assertNull(db.book(id))
        assertTrue(db.bookmarks(id).isEmpty())
        assertTrue(store.reviews(id).isEmpty())
    }

    @Test
    fun pdfExternalOnlyShouldNotOfferInternalResume() {
        val id = db.addBook("content://fake/pdf", "pdf", "Book", "A", "pdf", 123)
        db.book(id)!!
            .apply {
                pageCount = 456
                page = 0
                token = -1
            }
            .let(db::saveProgress)
        Prefs(ctx).externalOpen(id, db.recordOpen(id))
        val e = snapshot().single()
        assertEquals("Opened", e.progress)
        val a = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        assertEquals("Read in BookedReader", BookOpener.label(a, e.item as ShelfItem.Book))
    }

    @Test
    fun expiredPluginBookDoesNotLaunchReading() {
        val id = (Importer(ctx, db).importFile(epub("loan.epub")) as Importer.Result.Added).id
        db.setPluginBook(id, "libby", "test/card", 1L)
        val item = snapshot().single().item as ShelfItem.Book
        assertEquals(Source.LIBBY, item.source)
        val a = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        Prefs(ctx).readerChoice = "KOReader"
        BookOpener.open(a, item)
        assertNull(shadowOf(a).nextStartedActivity)
    }

    @Test
    fun sameTitleOnTwoCardsIsNotOneReadingPosition() {
        val info = TitleInfo("42", "One", "A", "", "ebook", emptyList())
        val shelf =
            Shelf(emptyList(), listOf(Loan(info, "one", 123), Loan(info, "two", 124)), emptyList())
        val loaded = LibraryRepository(ctx, db).load(shelf)
        assertEquals(2, loaded.size)
        assertNotEquals(loaded[0].key, loaded[1].key)
    }

    @Test
    fun originalMustMatchEvenAtTheSameLength() {
        val importer = Importer(ctx, db)
        for (src in
            listOf(
                epub("replace.epub"),
                File(ctx.filesDir, "sample.txt").apply { writeText("The tide comes in.") },
            )) {
            val id = (importer.importFile(src) as Importer.Result.Added).id
            val book = db.book(id)!!
            db.addBookmark(id, 1, 5, "A")
            assertTrue(importer.matchesOriginal(book))
            src.writeBytes(ByteArray(src.length().toInt()) { 65 })
            assertFalse(importer.matchesOriginal(book))
            src.delete()
            assertFalse(importer.matchesOriginal(book))
            assertTrue(File(book.path).exists())
            assertEquals(1, db.bookmarks(id).size)
        }
    }

    @Test
    fun categorySortReflectsVisibleValues() {
        store.choose(add(1), setOf("Fiction / Romance"))
        store.choose(add(2), setOf("Fiction / Fantasy"))
        val rows = snapshot()
        val sorted = LibraryQuery.sorted(rows, listOf("category", "title"))
        assertEquals(
            listOf("Fiction / Fantasy", "Fiction / Romance"),
            sorted.map { it.column("category") },
        )
        assertTrue(rows.all { LibraryQuery("category:=Fiction").parse()(it) })
    }
}
