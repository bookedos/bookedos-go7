// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import android.graphics.RectF
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.bookedos.reader.data.Db
import com.bookedos.reader.data.Pages
import com.bookedos.reader.data.Prefs
import com.bookedos.reader.data.StatusItem
import com.bookedos.reader.data.StatusLayout
import com.bookedos.reader.data.StatusZone
import com.bookedos.reader.data.Typography
import com.bookedos.reader.engine.Book
import com.bookedos.reader.epd.UpdateQuality
import com.bookedos.reader.ui.Design
import com.bookedos.reader.ui.PageView
import com.bookedos.reader.ui.PanelClean
import com.bookedos.reader.ui.ReaderActivity
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import java.util.concurrent.CountDownLatch

/**
 * The reading screen on a stand-in engine (FakeBook): where it keeps the reader's place, what it asks of the engine,
 * and what it asks of the panel. Each test is one of the audit's findings of 2026-09-23, as a reader would meet it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReadingTest {

    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val cleans = mutableListOf<UpdateQuality>()

    @Before fun setUp() {
        PanelClean.reset(); PanelClean.sink = { _, _, q -> cleans.add(q) }
        Prefs(ctx).statusLayout = StatusLayout.default()
        Prefs(ctx).cleanEvery = 0   // no periodic clean in the counts below unless a test asks for one
    }

    @After fun tearDown() { Reading.reset(); PanelClean.sink = null; PanelClean.reset() }

    private fun all(v: View, out: MutableList<View> = mutableListOf()): List<View> { out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out }
    private fun views(a: ReaderActivity) = all(a.window.decorView)
    private fun pageView(a: ReaderActivity) = views(a).filterIsInstance<PageView>().single()
    private fun sheet(a: ReaderActivity) = views(a).filterIsInstance<Design.Sheet>().single()
    /** Clicks the control that carries the words [text] (the words, or the row or cell around them). */
    private fun click(root: View, text: String) {
        var v: View = all(root).first { it is TextView && it.text.toString() == text }
        while (!v.hasOnClickListeners()) v = v.parent as View
        v.performClick()
    }
    /** One of the menu's actions (Text, Contents, ...), or a row of a sheet, by its words. */
    private fun menu(a: ReaderActivity, action: String) = click(a.window.decorView, action)
    /** a sheet's X, or Back for a sheet without one (the text panel since 2026-09-26) */
    private fun closeSheet(a: ReaderActivity) { val x = all(sheet(a)).firstOrNull { it is Design.IconButton }; if (x != null) x.performClick() else a.onBackPressed() }
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun key(a: ReaderActivity, code: Int) = a.onKeyDown(code, KeyEvent(KeyEvent.ACTION_DOWN, code))

    /**
     * A tap at the page's view pixel ([x], [y]), as the finger gives it: to the window, so whatever lies over the page there
     * (a sheet, the menu) takes it first, as on the glass. It went to the page itself, under any sheet.
     */
    private fun tap(a: ReaderActivity, x: Float, y: Float) {
        val at = IntArray(2).also { pageView(a).getLocationInWindow(it) }
        val w = a.window.decorView; val t = SystemClock.uptimeMillis()
        w.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x + at[0], y + at[1], 0))
        w.dispatchTouchEvent(MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, x + at[0], y + at[1], 0))
    }
    /** Runs the main thread until [cond] holds, the engine working meanwhile on its own thread (held at a gate, say). */
    private fun until(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!cond()) { if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what"); idle(); Thread.sleep(5) }
    }

    // ------------------------------------------------------------------ the names index, only when asked for (2026-12-28)

    private fun saysReading(a: ReaderActivity) = views(a).any { it is TextView && it.text.toString() == "Reading the book…" }

    @Test fun anOpenAndAFontChangeReadNoBookForTheNamesIndex() {
        val fake = FakeBook(); val a = Reading.open(ctx, Reading.addBook(ctx), fake)
        assertEquals(0, a.indexBuilds)
        menu(a, "Text"); click(sheet(a), "Sans"); Reading.settle(a); closeSheet(a); Reading.settle(a)
        assertEquals("a new font builds none either", 0, a.indexBuilds)
        val read = fake.texts.values.sumOf { it.get() }
        menu(a, "Text"); click(sheet(a), "Serif"); Reading.settle(a); closeSheet(a); Reading.settle(a)
        assertTrue("the whole book is not read again for a font", fake.texts.values.sumOf { it.get() } - read < fake.pageCount)
    }

    @Test fun peopleAndPlacesOpensByItselfOnceTheBookIsReadAndIsKept() {
        val a = Reading.open(ctx, Reading.addBook(ctx), FakeBook())
        menu(a, "More"); click(sheet(a), "People and places")
        assertTrue(saysReading(a))
        Reading.settle(a)
        assertFalse("the list took the note's place", saysReading(a)); sheet(a)
        assertEquals(1, a.indexBuilds)
        closeSheet(a); menu(a, "More"); click(sheet(a), "People and places")
        assertFalse("kept: no wait the second time", saysReading(a))
        assertEquals(1, a.indexBuilds)
        closeSheet(a); menu(a, "Text"); click(sheet(a), "Sans"); Reading.settle(a); closeSheet(a)
        menu(a, "More"); click(sheet(a), "People and places"); Reading.settle(a)
        assertEquals("another layout's pages: built again when asked for", 2, a.indexBuilds)
        assertFalse(saysReading(a))
    }

    /** Asks as the dialog's Ask button does. */
    private fun ask(a: ReaderActivity, q: String) = ReaderActivity::class.java.getDeclaredMethod("answer", String::class.java).also { it.isAccessible = true }.invoke(a, q)
    /** Lays the book out again, in a larger type or ([font] null) as it is. */
    private fun relayout(a: ReaderActivity, font: Float?) {
        val typo = ReaderActivity::class.java.getDeclaredField("typo").also { it.isAccessible = true }
        if (font != null) typo.set(a, (typo.get(a) as Typography).copy(fontSize = font))
        ReaderActivity::class.java.declaredMethods.first { it.name == "relayout" && it.parameterCount == 3 }.also { it.isAccessible = true }.invoke(a, false, true, true)
    }

    @Test fun aQuestionWaitsForTheBookAndIsAnsweredByItself() {
        val a = Reading.open(ctx, Reading.addBook(ctx), FakeBook())
        ask(a, "a0005"); assertTrue(saysReading(a)); Reading.settle(a)
        assertFalse(saysReading(a)); sheet(a); assertEquals(1, a.indexBuilds)
    }

    @Test fun aLayoutThatLandsDuringTheWaitDoesNotLoseIt() {
        for (font in listOf(20f, null)) for (open in listOf<(ReaderActivity) -> Unit>({ ask(it, "a0005") }, { menu(it, "More"); click(sheet(it), "People and places") })) {
            val fake = FakeBook(); val a = Reading.open(ctx, Reading.addBook(ctx), fake)
            val held = CountDownLatch(1); fake.textGate = held
            open(a); assertTrue(saysReading(a)); idle()
            relayout(a, font); idle(); assertTrue(saysReading(a))
            fake.textGate = null; held.countDown(); Reading.settle(a)
            assertFalse("answered after the layout (type $font)", saysReading(a)); sheet(a)
        }
    }

    @Test fun leavingPeopleAndPlacesWhileTheBookIsReadOpensNothingLater() {
        for (leave in listOf<(ReaderActivity) -> Unit>({ closeSheet(it) }, { it.onBackPressed() }, { sheet(it).performClick() })) {
            val a = Reading.open(ctx, Reading.addBook(ctx), FakeBook())
            menu(a, "More"); click(sheet(a), "People and places"); assertTrue(saysReading(a))
            leave(a); Reading.settle(a)
            assertTrue("no sheet comes up by itself", views(a).none { it is Design.Sheet })
        }
    }

    // ------------------------------------------------------------------ reading-0

    /**
     * The reader starts with the screen off (the 09-21 install): no window size, so no layout. A pause then used to
     * save page 0 of 0 over the reader's place and mark the book finished, and the page stayed blank for good.
     */
    @Test fun aReaderNeverLaidOutSavesNothingAndLaysOutWhenItHasASize() {
        val id = Reading.addBook(ctx, page = 20, pages = 28, anchor = FakeBook.run(2180, 2187))
        val ctl = Reading.controller(ctx, id, FakeBook())
        val a = ctl.create().start().resume().get()
        Reading.settle(a)
        assertEquals("no size yet: nothing laid out", 0 to 0, a.place)
        ctl.pause(); Reading.settle(a)
        val saved = Db(ctx).book(id)!!
        assertEquals("the place is untouched", listOf(20, 28), listOf(saved.page, saved.pageCount))
        assertFalse("not marked finished", saved.finished)
        assertEquals(FakeBook.run(2180, 2187), saved.anchor)
        // the window comes: the page lays out by itself, at the saved place
        ctl.resume().visible(); Reading.settle(a)
        assertEquals(20 to 28, a.place)
    }

    // ------------------------------------------------------------------ reading-1

    /**
     * Two Text panel taps, the second before the first relayout's page has landed. The second used to take its place
     * from screen 20 of the first relayout's layout (other words) and open the book several screens early.
     */
    @Test fun twoQuickTextChangesKeepThePlace() {
        val id = Reading.addBook(ctx, page = 20, pages = 28, anchor = FakeBook.run(2180, 2187))
        val fake = FakeBook()
        val a = Reading.open(ctx, id, fake)
        assertEquals(20 to 28, a.place)
        menu(a, "Text")
        click(sheet(a), "Sans")
        a.engineIdle()   // the first relayout has run on the engine; its page has not landed
        click(sheet(a), "Bold")
        Reading.settle(a)
        val (page, count) = a.place
        assertEquals("the sans, bold layout", (3000 + 82) / 83, count)
        assertEquals("the page that holds the words the reader was at", 2180 / 83, page)
        assertTrue(fake.text(page).contains(FakeBook.word(2180)))
    }

    /** A pause while a relayout's page is on its way saves the place that relayout found, not screen 20 of its text. */
    @Test fun aPauseDuringARelayoutSavesTheNewPlace() {
        val id = Reading.addBook(ctx, page = 20, pages = 28, anchor = FakeBook.run(2180, 2187))
        val ctl = Reading.controller(ctx, id, FakeBook())
        val a = ctl.setup().windowFocusChanged(true).get(); Reading.settle(a)
        menu(a, "Text")
        click(sheet(a), "Sans")
        a.engineIdle()
        ctl.pause(); a.engineIdle()
        val saved = Db(ctx).book(id)!!
        assertEquals("the sans layout's screen with those words, of its count", listOf(2180 / 98, (3000 + 97) / 98), listOf(saved.page, saved.pageCount))
        assertEquals(FakeBook.run(2180, 2187), saved.anchor)
    }

    // ------------------------------------------------------------------ reading-2

    /** Contents, Bookmarks, Notes and the search bar give the page the status line gives, and Go to page takes it back. */
    @Test fun everyListCountsPagesAsTheStatusLineDoes() {
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        Db(ctx).saveTextChars(id, 18000)   // 11 pages of 1,600 characters
        val fake = FakeBook().apply { contents = listOf("The chapter" to 2180) }
        val db = Db(ctx)
        val hl = db.addHighlight(id, 20, 20L, FakeBook.run(2185, 2187), "[[0,0,1,1]]", "", "", 28)
        db.addBookmark(id, 20, 20L, FakeBook.run(2180, 2187), 28)
        val a = Reading.open(ctx, id, fake)
        val shown = Pages.at(20, 28, 11)
        assertEquals(8, shown)
        menu(a, "Contents"); Reading.settle(a)
        assertTrue("the chapter's page, as the status line counts", all(sheet(a)).any { it is TextView && it.text.toString() == "$shown" })
        closeSheet(a)
        menu(a, "More")
        assertTrue("More's Jump to bookmark row", all(sheet(a)).any { it is TextView && it.text.toString() == "p. $shown" })
        closeSheet(a)
        menu(a, "Notes")
        assertTrue(all(sheet(a)).any { it is TextView && it.text.toString() == "p. $shown" })
        closeSheet(a)
        assertEquals("the exported notes too", "# A Book\nSomeone\n\n> ${FakeBook.run(2185, 2187)}\n(p. $shown)\n\n",
            ReaderActivity.notesMarkdown("A Book", "Someone", db.highlights(id).filter { it.id == hl }) { shown })
        assertEquals("Go to page takes that number back to the chapter's screens", 8, Pages.at(Pages.screenFor(shown, 11, 28), 28, 11))
    }

    /**
     * R3-1: Settings > Export all notes gives each passage the page the status line, the Notes list and the book's own
     * export give it, from the book's record: a page of the counted text, carried over from the layout it was made in; a
     * PDF's own page. It wrote the screen, from 1 (Life of Pi at 12 pt: "p. 451" there, "p. 177" in the book).
     */
    @Test fun exportAllNotesCountsPagesAsTheBookDoes() {
        val db = Db(ctx)
        val id = Reading.addBook(ctx, page = 20, pages = 28)
        db.saveTextChars(id, 18000)   // 11 pages of 1,600 characters
        db.addHighlight(id, 20, 20L, FakeBook.run(2185, 2187), "[[0,0,1,1]]", "a note", "", 28)
        db.addHighlight(id, 10, 10L, FakeBook.run(1000, 1002), "[[0,0,1,1]]", "", "", 30)   // placed in a 30-screen layout
        val pdf = Reading.addBook(ctx, ext = "pdf", page = 4, pages = 10)
        db.addHighlight(pdf, 4, 4L, "a passage", "[[0,0,1,1]]", "", "", 10)
        val text = com.bookedos.reader.ui.SettingsActivity.allNotes(db)
        val book = db.book(id)!!; val hs = db.highlights(id)
        assertEquals("the page the reading screen shows", Pages.at(20, 28, 11), com.bookedos.reader.ui.ReaderActivity.savedPage(book, hs.first { it.page == 20 }))
        assertEquals("carried over from its own layout", Pages.at(Pages.rescale(10, 30, 28), 28, 11), com.bookedos.reader.ui.ReaderActivity.savedPage(book, hs.first { it.page == 10 }))
        assertTrue(text, text.contains("> ${FakeBook.run(2185, 2187)}\na note\n(p. ${Pages.at(20, 28, 11)})\n"))
        assertTrue(text, text.contains("> ${FakeBook.run(1000, 1002)}\n(p. ${Pages.at(9, 28, 11)})\n"))
        assertTrue("a PDF keeps its own page: $text", text.contains("> a passage\n(p. 5)\n"))
        assertFalse("never the screen, from 1", text.contains("(p. 21)"))
        assertTrue("the book's part is the book's own export, word for word",
            text.contains(ReaderActivity.notesMarkdown("A Book", "Someone", hs) { com.bookedos.reader.ui.ReaderActivity.savedPage(book, it) } + "\n"))
    }

    // ------------------------------------------------------------------ reading-3

    /**
     * Bookmarks made in another layout are looked for once in this one; one that is not found (a picture page's "Page
     * N", or words the new layout splits) shows at its guess and is never searched again. It used to be searched on
     * every page turn, up to 161 screens each time.
     */
    @Test fun aBookmarkNotFoundIsNotSearchedOnEveryTurn() {
        val twelve = Typography(fontSize = 12f).toJson()
        val id = Reading.addBook(ctx, page = 5, pages = 28, anchor = FakeBook.run(545, 552), typography = twelve)
        val db = Db(ctx)
        db.addBookmark(id, 2, 2L, "Page 3", 28)
        db.addBookmark(id, 10, 10L, "words no page has", 28)
        db.addBookmark(id, 20, 20L, FakeBook.run(2180, 2187), 28)
        val fake = FakeBook()
        val a = Reading.open(ctx, id, fake)
        val count = a.place.second
        assertEquals(30, count)
        assertTrue("a picture page's label is never searched for", fake.located.none { it.startsWith("Page") })
        assertEquals("words not found: looked for once", 1, fake.located.count { it == "words no page has" })
        assertEquals("the misses keep the place they were made at, the one found is kept where it was found",
            listOf(listOf(2, 28), listOf(10, 28), listOf(2180 / 100, 30)), db.bookmarks(id).map { listOf(it.page, it.pages) })
        val searched = fake.searches.get()
        repeat(4) { key(a, KeyEvent.KEYCODE_PAGE_DOWN); Reading.settle(a) }
        assertEquals("page turns search for nothing", searched, fake.searches.get())
        // each shows its ribbon: the misses at their guesses
        val page = pageView(a)
        for (screen in listOf(Pages.rescale(2, 28, 30), Pages.rescale(10, 28, 30), 2180 / 100)) {
            a.goTo(screen); Reading.settle(a); assertTrue("ribbon on $screen", page.bookmarked)
            a.goTo(screen + 1); Reading.settle(a); assertFalse("none on ${screen + 1}", page.bookmarked)
        }
    }

    /**
     * A picture page's bookmark ("Page N": words no page has) shows at its guess in another layout and keeps the place
     * it was made at. The guess was written back, and it rounds down: after three Sans / Serif round trips the bookmark
     * sat three screens early, where the ribbon and Jump to bookmark then went.
     */
    @Test fun aBookmarkNotFoundKeepsItsPlaceAcrossLayouts() {
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        val db = Db(ctx)
        db.addBookmark(id, 10, 10L, "Page 11", 28)
        val a = Reading.open(ctx, id, FakeBook())
        val page = pageView(a)
        menu(a, "Text")
        click(sheet(a), "Sans"); Reading.settle(a)
        val sans = a.place.second
        assertEquals(31, sans)
        val guess = Pages.rescale(10, 28, sans)
        a.goTo(guess); Reading.settle(a)
        assertTrue("the ribbon at its guess in the sans layout", page.bookmarked)
        a.goTo(guess - 1); Reading.settle(a)
        assertFalse(page.bookmarked)
        click(sheet(a), "Serif"); Reading.settle(a)
        repeat(2) { click(sheet(a), "Sans"); Reading.settle(a); click(sheet(a), "Serif"); Reading.settle(a) }
        closeSheet(a); Reading.settle(a)
        assertEquals(28, a.place.second)
        assertEquals("kept where it was made", listOf(10, 28), db.bookmarks(id).single().let { listOf(it.page, it.pages) })
        a.goTo(10); Reading.settle(a)
        assertTrue("the ribbon on screen 10 again", page.bookmarked)
        a.goTo(3); Reading.settle(a)
        menu(a, "More"); click(sheet(a), "Jump to bookmark"); Reading.settle(a)
        assertEquals("and Jump to bookmark goes there", 10, a.place.first)
    }

    /** The bookmark button on a page whose ribbon is a guess takes that bookmark off; it used to add a second one. */
    @Test fun aBookmarkShownAtItsGuessComesOffWithOneTap() {
        val twelve = Typography(fontSize = 12f).toJson()
        val id = Reading.addBook(ctx, page = 3, pages = 28, typography = twelve)
        val db = Db(ctx)
        db.addBookmark(id, 10, 10L, "Page 11", 28)
        val a = Reading.open(ctx, id, FakeBook())
        val page = pageView(a)
        a.goTo(Pages.rescale(10, 28, a.place.second)); Reading.settle(a)
        assertTrue(page.bookmarked)
        views(a).single { it.javaClass == ImageView::class.java && it.hasOnClickListeners() }.performClick(); Reading.settle(a)
        assertTrue("taken off", db.bookmarks(id).isEmpty())
        assertFalse(page.bookmarked)
    }

    // ------------------------------------------------------------------ reading-4

    /** Back while "Searching…" stops the search where it is; it used to run to the end of the book and then jump there. */
    @Test fun backStopsASearch() {
        val id = Reading.addBook(ctx, page = 2, pages = 28, anchor = FakeBook.run(218, 225))
        val fake = FakeBook()
        val a = Reading.open(ctx, id, fake)
        assertEquals(2, a.place.first)
        menu(a, "Search")
        val d = ShadowDialog.getLatestDialog() as AlertDialog
        all(d.window!!.decorView).filterIsInstance<EditText>().single().setText(FakeBook.word(2950))
        val hold = CountDownLatch(1); fake.searchGate = hold
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle()
        a.onBackPressed()   // the search bar goes, and the search with it
        hold.countDown(); fake.searchGate = null
        Reading.settle(a); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1)); Reading.settle(a)
        assertEquals("no jump after the bar has gone", 2, a.place.first)
        assertTrue("stopped within a screen, not searched to the end: ${fake.searches.get()}", fake.searches.get() <= 2)
    }

    // ------------------------------------------------------------------ reading-5

    /**
     * A highlight made at 11 pt that the 12 pt layout breaks across two pages is drawn on both, its first words at the
     * foot of one page and the rest at the head of the next. It used to be drawn nowhere.
     */
    @Test fun aHighlightAcrossAPageBreakIsDrawnOnBothPages() {
        val twelve = Typography(fontSize = 12f).toJson()
        val id = Reading.addBook(ctx, page = 0, pages = 28, typography = twelve)
        val db = Db(ctx)
        val passage = FakeBook.run(95, 102)
        db.addHighlight(id, 0, 0L, passage, JSONArray().put(JSONArray().put(270).put(200).put(565).put(235)).toString(), "", FakeBook.run(88, 109), 28)
        val fake = FakeBook()
        val a = Reading.open(ctx, id, fake)
        assertEquals(0 to 30, a.place)
        val page = pageView(a)
        val dpi = a.resources.displayMetrics.densityDpi / 72f; val top = PageView.bands(StatusLayout.default()).top
        assertEquals("page 0: its first five words, the last on the page", 1, page.highlights.size)
        val head = page.highlights[0]
        assertEquals(fake.boxOf(95).left * dpi, head.left, 0.5f); assertEquals(fake.boxOf(99).right * dpi, head.right, 0.5f)
        assertEquals(fake.boxOf(95).top * dpi + top, head.top, 0.5f)
        val placed = db.highlights(id).single()
        assertEquals("kept as placed in this layout", listOf(0, 30), listOf(placed.page, placed.pages))
        key(a, KeyEvent.KEYCODE_PAGE_DOWN); Reading.settle(a)
        assertEquals(1, a.place.first)
        assertEquals("page 1: the rest, at its head", 1, page.highlights.size)
        val tail = page.highlights[0]
        assertEquals(fake.boxOf(100).left * dpi, tail.left, 0.5f); assertEquals(fake.boxOf(102).right * dpi, tail.right, 0.5f)
        assertEquals(fake.boxOf(100).top * dpi + top, tail.top, 0.5f)
    }

    /**
     * A highlight that opens with common words ("In the end, ...") is found by the words around it when the nearest copy
     * of its opening is another one. The page it is on used to draw nothing for the whole layout.
     */
    @Test fun aHighlightWithACommonOpeningIsFoundByTheWordsAroundIt() {
        val (a, db, id) = phrases("In the end, it was over")
        assertEquals(10, a.place.first)
        assertEquals("the highlight on the page it is on", 1, pageView(a).highlights.size)
        assertEquals("kept as found", listOf(10, 20), db.highlights(id).single().let { listOf(it.page, it.pages) })
    }

    /**
     * A highlight that is itself a common phrase is drawn where it was made, not at the copy nearest its guess. It used
     * to be drawn two pages off, and that page was written back as its place.
     */
    @Test fun aHighlightThatIsACommonPhraseIsDrawnWhereItWasMade() {
        val (a, db, id) = phrases("In the end")
        assertEquals(1, pageView(a).highlights.size)
        assertEquals(listOf(10, 20), db.highlights(id).single().let { listOf(it.page, it.pages) })
        a.goTo(12); Reading.settle(a)
        assertTrue("not at the other copy", pageView(a).highlights.isEmpty())
    }

    /**
     * A highlight whose words around it no longer read as they did (the book was edited, or the engine now reads them
     * otherwise) is drawn where they point, but that place is not written back as a certainty: it keeps the place it
     * was made at.
     */
    @Test fun aHighlightFoundWithoutItsWordsIsDrawnButKeepsItsPlace() {
        val (a, db, id) = phrases("In the end, it was over", context = "the lamp was lit. In the end, it was over and gone")
        assertEquals(1, pageView(a).highlights.size)
        assertEquals(listOf(17, 28), db.highlights(id).single().let { listOf(it.page, it.pages) })
    }

    /**
     * A 20-page book with a highlight of [passage] on page 10, made in a layout of 28 pages where it was page 17: the
     * guess here is page 12, which has another "in the end". [context] is the words it was read with.
     */
    private fun phrases(passage: String, context: String? = null): Triple<ReaderActivity, Db, Long> {
        val filler = { i: Int -> (0 until 40).joinToString(" ") { j -> "p${i}w$j" } }
        val pages = (0 until 20).map { i ->
            when (i) {
                10 -> filler(i) + " the lamp was lit. In the end, it was over and done. " + filler(100 + i)
                12 -> filler(i) + " and in the end nobody came. " + filler(100 + i)
                else -> filler(i)
            }
        }
        val id = Reading.addBook(ctx, page = 10, pages = 20)
        val db = Db(ctx)
        db.addHighlight(id, 17, 17L, passage, "[[0,0,1,1]]", "", context ?: around(pages[10], passage), 28)
        assertEquals(12, Pages.rescale(17, 28, 20))
        ReaderActivity.openBook = { _, _ -> PhraseBook(pages) }
        val a = Robolectric.buildActivity(ReaderActivity::class.java, Intent(ctx, ReaderActivity::class.java).putExtra(ReaderActivity.EXTRA_BOOK, id)).setup().windowFocusChanged(true).get()   // in front, focused, as on the device
        Reading.settle(a)
        return Triple(a, db, id)
    }

    /** The words a highlight is kept with, as the reading screen takes them: its passage with 40 characters either side. */
    private fun around(page: String, passage: String): String {
        val t = page.replace(Regex("\\s+"), " ").trim(); val at = t.indexOf(passage, ignoreCase = true)
        return t.substring((at - Book.Anchors.AROUND).coerceAtLeast(0), (at + passage.length + Book.Anchors.AROUND).coerceAtMost(t.length))
    }

    /** One that now starts a page (its words before it on the page before) is found on that page, not looked for there. */
    @Test fun aHighlightThatNowStartsAPageIsFound() {
        val twelve = Typography(fontSize = 12f).toJson()
        val id = Reading.addBook(ctx, page = 1, pages = 28, anchor = FakeBook.run(100, 107), typography = twelve)
        val db = Db(ctx)
        // at 11 pt it sat mid-page; at 12 pt it starts page 1, and the words before it end page 0
        db.addHighlight(id, 0, 0L, FakeBook.run(100, 103), "[[20,200,215,215]]", "", FakeBook.run(93, 110), 28)
        val a = Reading.open(ctx, id, FakeBook())
        assertEquals(1, a.place.first)
        assertEquals(1, pageView(a).highlights.size)
    }

    // ------------------------------------------------------------------ taps and sheets, 2026-09-26 evening

    /** Thirds, always: the left third back, the right third forward, the middle third the options (2026-09-26). */
    @Test fun aTapTurnsInTheOuterThirdsAndShowsTheOptionsInTheMiddle() {
        assertTrue("on by default", Prefs(ctx).tapTurnsPages)
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        val a = Reading.open(ctx, id, FakeBook(), PanelRecorder())
        val w = pageView(a).width.toFloat(); val y = pageView(a).height / 2f
        assertTrue(w > 0)
        tap(a, w * 0.8f, y); Reading.settle(a); assertEquals("the right third turns forward", 4, a.place.first)
        tap(a, w * 0.2f, y); Reading.settle(a); assertEquals("the left third turns back", 3, a.place.first)
        fun optionsShown() = views(a).any { it is TextView && it.isShown && it.text.toString().contains(" / ") }
        assertFalse(optionsShown())
        tap(a, w * 0.5f, y); Reading.settle(a)
        assertEquals("the middle turns nothing", 3, a.place.first)
        assertTrue("the middle shows the options bar", optionsShown())
        tap(a, w * 0.5f, y); Reading.settle(a)
        assertFalse("and a tap takes it away again", optionsShown())
    }

    /**
     * "Tap to turn pages" off (2026-09-27: on or off only, how it acts is fixed): the side thirds do nothing, not
     * a turn and not the options (2026-10-16: a hand at the page's edge brought the bar up by accident); the middle third
     * shows the options; the side buttons still turn.
     */
    @Test fun withTapToTurnPagesOffOnlyTheMiddleShowsTheOptions() {
        Prefs(ctx).tapTurnsPages = false
        try {
            val id = Reading.addBook(ctx, page = 3, pages = 28)
            val a = Reading.open(ctx, id, FakeBook(), PanelRecorder())
            val w = pageView(a).width.toFloat(); val y = pageView(a).height / 2f
            fun optionsShown() = views(a).any { it is TextView && it.isShown && it.text.toString().contains(" / ") }
            tap(a, w * 0.8f, y); Reading.settle(a)
            assertEquals("the right third turns nothing", 3, a.place.first)
            assertFalse("and shows nothing", optionsShown())
            tap(a, w * 0.2f, y); Reading.settle(a)
            assertEquals("the left third turns nothing", 3, a.place.first)
            assertFalse("and shows nothing", optionsShown())
            tap(a, w * 0.5f, y); Reading.settle(a)
            assertTrue("the middle shows the options", optionsShown())
            tap(a, w * 0.5f, y); Reading.settle(a); assertFalse(optionsShown())
            key(a, KeyEvent.KEYCODE_PAGE_DOWN); Reading.settle(a)
            assertEquals("the side button still turns", 4, a.place.first)
        } finally { Prefs(ctx).tapTurnsPages = true }
    }

    /**
     * The options bar is asked for on dark pages, coming as going, each with a clean: left to the daemon's detectors it
     * reached the panel 0.7 to 2 s after the tap, and without the clean its remains stayed (2026-10-01: "seems
     * like they all need cleans"). Light pages keep the daemon's partial (no request: it would flash).
     */
    @Test fun onDarkPagesTheOptionsBarIsAskedForWhenItComesAndWhenItGoes() {
        for (dark in listOf(true, false)) {
            Prefs(ctx).darkMode = dark
            try {
                val id = Reading.addBook(ctx, page = 3, pages = 28)
                val panel = PanelRecorder()
                val a = Reading.open(ctx, id, FakeBook(), panel)
                Reading.settle(a)
                val w = pageView(a).width.toFloat(); val y = pageView(a).height / 2f
                fun optionsShown() = views(a).any { it is TextView && it.isShown && it.text.toString().contains(" / ") }
                val n0 = panel.requests.size
                tap(a, w * 0.5f, y); Reading.settle(a)
                assertTrue("the bar is up (dark=$dark)", optionsShown())
                shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
                val shown = panel.requests.drop(n0)
                if (dark) { assertTrue("its coming is asked for as a page update: $shown", shown.contains(UpdateQuality.TEXT)); assertTrue("and with a clean, three frames on: $shown", shown.contains(UpdateQuality.CLEAN)) }
                else assertTrue("light pages ask nothing for it: $shown", shown.isEmpty())
                val n1 = panel.requests.size
                tap(a, w * 0.5f, y); Reading.settle(a)
                assertFalse("the bar is gone (dark=$dark)", optionsShown())
                if (dark) assertTrue("its going is asked for too: ${panel.requests.drop(n1)}", panel.requests.drop(n1).contains(UpdateQuality.TEXT))
                // ...and with a clean, three frames on (the daemon sends the two as one update); its coming had none
                shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
                if (dark) assertTrue("its going is asked for with a clean: ${panel.requests.drop(n1)}", panel.requests.drop(n1).contains(UpdateQuality.CLEAN))
                else assertFalse("light pages ask no clean for it: ${panel.requests.drop(n1)}", panel.requests.drop(n1).contains(UpdateQuality.CLEAN))
                a.finish()
            } finally { Prefs(ctx).darkMode = false }
        }
    }

    /**
     * On dark pages a sheet's box gets the dark clean once its frame is up, and again when it goes (comings were tried
     * without on 2026-10-01: "seems like they all need cleans").
     */
    @Test fun onDarkPagesAnOpenedSheetGetsTheDarkCleanOfItsBox() {
        Prefs(ctx).darkMode = true
        org.robolectric.shadows.ShadowChoreographer.setFrameDelay(java.time.Duration.ofMillis(16))
        try {
            val id = Reading.addBook(ctx, page = 3, pages = 28)
            val panel = PanelRecorder()
            val a = Reading.open(ctx, id, FakeBook(), panel)
            shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
            val n0 = panel.requests.size
            menu(a, "More")
            assertEquals("nothing but the menu's own repaints before the sheet's frame", 0, panel.requests.drop(n0).count { it == UpdateQuality.CLEAN })
            shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
            assertEquals("one dark clean of the sheet, three frames on", 1, panel.requests.drop(n0).count { it == UpdateQuality.CLEAN })
            closeSheet(a); Reading.settle(a)
            shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
            // The owner, 2026-09-28: the Contents sheet "leaves residue of the screen when clicking X": the box's dark clean once more, three frames on
            assertEquals("and one dark clean of the box the sheet left, three frames on", 2, panel.requests.drop(n0).count { it == UpdateQuality.CLEAN })
            Prefs(ctx).darkMode = false; com.bookedos.reader.ui.Design.setDark(false)
            val b = Reading.open(ctx, id, FakeBook(), panel)
            shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
            val n1 = panel.requests.size
            menu(b, "More")
            shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
            assertEquals("in the light a sheet asks nothing of its own", 0, panel.requests.drop(n1).count { it == UpdateQuality.CLEAN })
        } finally {
            Prefs(ctx).darkMode = false; com.bookedos.reader.ui.Design.setDark(false)
            org.robolectric.shadows.ShadowChoreographer.reset()
        }
    }

    // ------------------------------------------------------------------ reading-6

    /**
     * Dark pages (rolled back 2026-09-25, replaced 2026-09-26): a turn is left to the daemon's settle exactly as in the
     * light (no per-turn repaint any more); the periodic clean among them is the white flash since 2026-10-09 (it was the
     * daemon's dark clean, which did not clear the plain turns' leftovers), asked three frames on (askWhenShown); Clean
     * the screen, asked for by name, asks the dark clean, not a flash.
     */
    @Test fun onDarkPagesATurnIsLeftToTheSettleAndCleanTheScreenAsksTheDarkClean() {
        Prefs(ctx).darkMode = true; Prefs(ctx).cleanEvery = 2
        // the panel's 60 Hz, so "three frames on" takes time the test can see pass
        org.robolectric.shadows.ShadowChoreographer.setFrameDelay(java.time.Duration.ofMillis(16))
        try {
            val id = Reading.addBook(ctx, page = 3, pages = 28)
            val fake = FakeBook(); val panel = PanelRecorder()
            val a = Reading.open(ctx, id, fake, panel)
            shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
            val n0 = panel.requests.size
            key(a, KeyEvent.KEYCODE_PAGE_DOWN); Reading.settle(a)
            shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
            assertEquals("an ordinary turn: left to the settle, as in the light", listOf(UpdateQuality.TEXT), panel.requests.drop(n0))
            key(a, KeyEvent.KEYCODE_PAGE_DOWN); Reading.settle(a)
            shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
            // 2026-10-09: the periodic clean on dark pages is the white flash, asked three frames on (the settle paints the
            // turn); it was the turn's own update and the dark clean with it (the quick grey clean)
            assertEquals("the second turn is the periodic clean: the white flash",
                listOf(UpdateQuality.TEXT, UpdateQuality.FLASH), panel.requests.drop(n0))
            assertEquals(5, a.place.first)
            val n1 = panel.requests.size
            menu(a, "More"); click(sheet(a), "Clean the screen"); Reading.settle(a)
            shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
            // opening More closes the page menu and hides the chrome, each its own TEXT at once (the light path,
            // unconditionally); Clean the screen closes the sheet (another TEXT) then asks the dark clean, three frames on
            assertEquals("Clean the screen: the page update and the dark clean with it, not a flash", listOf(UpdateQuality.TEXT, UpdateQuality.TEXT, UpdateQuality.TEXT, UpdateQuality.TEXT, UpdateQuality.CLEAN), panel.requests.drop(n1))
        } finally {
            Prefs(ctx).darkMode = false; Prefs(ctx).cleanEvery = 0; com.bookedos.reader.ui.Design.setDark(false)
            org.robolectric.shadows.ShadowChoreographer.reset()
        }
    }

    /**
     * Dark pages, Go to page: the jump's own page update takes the light's path (a TEXT, posted at once), and the
     * card's one clean, once its window and keyboard have gone, is the dark clean now (2026-09-26), not a flash.
     */
    @Test fun onDarkPagesGoToPageIsTheCardsCleanNotAFlash() {
        Prefs(ctx).darkMode = true
        try {
            val id = Reading.addBook(ctx, page = 3, pages = 28)
            Db(ctx).saveTextChars(id, 18000)
            val panel = PanelRecorder()
            val a = Reading.open(ctx, id, FakeBook(), panel)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
            cleans.clear()
            menu(a, "More")
            click(sheet(a), "Go to page…")
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
            val d = ShadowDialog.getLatestDialog() as AlertDialog
            all(d.window!!.decorView).filterIsInstance<EditText>().single().setText("10")
            d.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            Reading.settle(a); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(PanelClean.AFTER_DIALOG_MS + 200)); Reading.settle(a)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
            assertEquals(Pages.screenFor(10, 11, 28), a.place.first)
            assertEquals("the card's one clean, the dark clean now, not a flash", listOf(UpdateQuality.CLEAN), cleans)
        } finally {
            Prefs(ctx).darkMode = false; com.bookedos.reader.ui.Design.setDark(false)
        }
    }

    /**
     * Dark pages: a late hit under a sheet opened while the search ran hands the Find card's clean to the sheet, and its
     * close pays it as the dark clean now (2026-09-26), not a flash.
     */
    @Test fun onDarkPagesAFindCardsCleanHandedToASheetIsNowACleanNotAFlash() {
        Prefs(ctx).darkMode = true
        org.robolectric.shadows.ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        try {
            val id = Reading.addBook(ctx, page = 2, pages = 28, anchor = FakeBook.run(218, 225))
            val panel = PanelRecorder(); val fake = FakeBook()
            val a = Reading.open(ctx, id, fake, panel)
            cleans.clear()
            menu(a, "Search")
            val d = ShadowDialog.getLatestDialog() as AlertDialog
            all(d.window!!.decorView).filterIsInstance<EditText>().single().setText(FakeBook.word(2950))
            val slow = CountDownLatch(1); fake.searchGate = slow
            d.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(PanelClean.AFTER_DIALOG_MS + 200))
            key(a, KeyEvent.KEYCODE_MENU); menu(a, "More")
            slow.countDown(); fake.searchGate = null
            Reading.settle(a); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1)); Reading.settle(a)
            assertEquals(2950 / 109, a.place.first)
            assertTrue("nothing flashed over the sheet: $cleans", cleans.isEmpty())
            val n0 = panel.requests.size
            closeSheet(a); Reading.settle(a); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
            // the sheet's own close asks a TEXT at once (the light path), then the card's clean: the page update at once
            // and the dark clean with it, three frames on (2026-10-01: a dark CLEAN is both; the daemon sends them as one)
            assertEquals("the card's clean as the sheet closes: the page update and the dark clean with it, and nothing else", listOf(UpdateQuality.TEXT, UpdateQuality.TEXT, UpdateQuality.CLEAN), panel.requests.drop(n0))
            assertTrue(cleans.isEmpty())
        } finally {
            Prefs(ctx).darkMode = false; com.bookedos.reader.ui.Design.setDark(false)
            org.robolectric.shadows.ShadowChoreographer.reset()
        }
    }

    /** A tap on the choice already in force does nothing: it used to lay the book out again and flash the same page. */
    @Test fun aChoiceAlreadyChosenChangesNothing() {
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        val fake = FakeBook(); val panel = PanelRecorder()
        val a = Reading.open(ctx, id, fake, panel)
        val layouts = fake.layouts.get(); val renders = fake.renders.values.sumOf { it.get() }; val before = panel.cleans()
        menu(a, "Text")
        click(sheet(a), "Light"); click(sheet(a), "Book's own"); click(sheet(a), "Regular")
        click(sheet(a), "Themes"); click(sheet(a), "Standard")
        Reading.settle(a); closeSheet(a); Reading.settle(a)
        assertFalse("still light (the choice in force)", Prefs(ctx).darkMode)
        assertEquals("not laid out again", layouts, fake.layouts.get())
        assertEquals("nothing rendered", renders, fake.renders.values.sumOf { it.get() })
        assertEquals("nothing cleaned", before, panel.cleans())
    }

    /**
     * A relayout that changes nothing (the chapter now on the status line, the bands the same) keeps the page and its
     * cache: no render, one clean for the line.
     */
    @Test fun aRelayoutThatMovesNothingRendersNothing() {
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        val fake = FakeBook(); val panel = PanelRecorder()
        val ctl = Reading.controller(ctx, id, fake, panel)
        val a = ctl.setup().windowFocusChanged(true).get(); Reading.settle(a)
        val renders = fake.renders.values.sumOf { it.get() }; val before = panel.cleans()
        ctl.pause()
        Prefs(ctx).statusLayout = StatusLayout.default().move(StatusItem.CHAPTER, StatusZone.TOP_RIGHT)
        ctl.resume(); Reading.settle(a)
        assertEquals(PageView.bands(StatusLayout.default()), PageView.bands(Prefs(ctx).statusLayout))
        assertEquals("nothing rendered again", renders, fake.renders.values.sumOf { it.get() })
        assertEquals("one clean for the new line", before + 1, panel.cleans())
        assertEquals(3, a.place.first)
    }

    /** The default line with its top items [top] px and its bottom items [bottom] px. */
    private fun sized(top: Int, bottom: Int): StatusLayout {
        val l = StatusLayout.default()
        for (z in StatusZone.entries) for (item in l.items(z)) l.setSize(item, if (z.top) top else bottom)
        return l
    }

    /**
     * Other bands of the same height (the top items a step larger, the bottom ones smaller) move the page and render
     * nothing: its underlines and the selection move with it. They stayed where they were, off the words, until the
     * next turn. (From a line with small top items: since the lines are pinned to their edges, 2026-10-01, no other
     * sizes share the default line's height.)
     */
    @Test fun bandsOfTheSameHeightMoveTheOverlaysWithThePage() {
        val id = Reading.addBook(ctx, page = 5, pages = 28, anchor = FakeBook.run(545, 552))
        Db(ctx).addHighlight(id, 5, 5L, FakeBook.run(560, 562), "[[20,40,165,55]]", "", "", 28)
        val fake = FakeBook()
        val start = sized(StatusLayout.SIZES.first(), StatusLayout.DEFAULT_SIZE)
        Prefs(ctx).statusLayout = start
        val ctl = Reading.controller(ctx, id, fake)
        val a = ctl.setup().windowFocusChanged(true).get(); Reading.settle(a)
        val page = pageView(a)
        val dpi = a.resources.displayMetrics.densityDpi / 72f
        // a word selected by long press
        val w = fake.boxOf(570); val t = SystemClock.uptimeMillis(); val y = w.centerY() * dpi + PageView.bands(start).top
        page.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, w.centerX() * dpi, y, 0))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500)); Reading.settle(a)
        page.dispatchTouchEvent(MotionEvent.obtain(t, t + 600, MotionEvent.ACTION_UP, w.centerX() * dpi, y, 0)); Reading.settle(a)
        assertEquals(1, page.selection.size)
        val was = PageView.bands(start)
        val line = StatusLayout.SIZES.flatMap { top -> StatusLayout.SIZES.map { sized(top, it) } }
            .first { PageView.bands(it).let { b -> b.top + b.bottom == was.top + was.bottom && b.top != was.top } }
        val now = PageView.bands(line)
        val renders = fake.renders.values.sumOf { it.get() }
        ctl.pause(); Prefs(ctx).statusLayout = line; ctl.resume(); Reading.settle(a)
        assertEquals("the page as it was", renders, fake.renders.values.sumOf { it.get() })
        assertEquals(now.top.toFloat(), page.contentTop, 0f)
        assertEquals("the underline under its words", fake.boxOf(560).top * dpi + now.top, page.highlights.single().top, 0.5f)
        assertEquals("the selection over its word", w.top * dpi + now.top, page.selection.single().top, 0.5f)
    }

    /** A highlight made just before a relayout that moves nothing is drawn: its page's overlays, on their way, were dropped. */
    @Test fun aHighlightMadeJustBeforeAQuietRelayoutIsDrawn() {
        val id = Reading.addBook(ctx, page = 5, pages = 28, anchor = FakeBook.run(545, 552))
        Db(ctx).addHighlight(id, 5, 5L, FakeBook.run(560, 562), "[[20,40,165,55]]", "", "", 28)
        val fake = FakeBook()
        val ctl = Reading.controller(ctx, id, fake)
        val a = ctl.setup().windowFocusChanged(true).get(); Reading.settle(a)
        val page = pageView(a)
        assertEquals(1, page.highlights.size)
        val dpi = a.resources.displayMetrics.densityDpi / 72f; val top = PageView.bands(StatusLayout.default()).top
        val w = fake.boxOf(570); val t = SystemClock.uptimeMillis()
        page.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, w.centerX() * dpi, w.centerY() * dpi + top, 0))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500)); Reading.settle(a)
        page.dispatchTouchEvent(MotionEvent.obtain(t, t + 600, MotionEvent.ACTION_UP, w.centerX() * dpi, w.centerY() * dpi + top, 0))
        click(a.window.decorView, "Highlight")
        a.engineIdle(); idle()   // saved; the page's overlays are asked for again, and not back yet
        // the chapter now on the status line: the book is laid out again, and nothing moves
        ctl.pause(); Prefs(ctx).statusLayout = StatusLayout.default().move(StatusItem.CHAPTER, StatusZone.TOP_RIGHT); ctl.resume()
        Reading.settle(a)
        assertEquals(5, a.place.first)
        assertEquals("both highlights", 2, page.highlights.size)
    }

    // ------------------------------------------------------------------ reading-7 and reading-10

    /** A tap turn is answered on the spot: the page's links came with its render, so no trip to the engine comes first. */
    @Test fun aTapTurnsAtOnceAndALinkStillWins() {
        val id = Reading.addBook(ctx, page = 5, pages = 28, anchor = FakeBook.run(545, 552))
        val fake = FakeBook().apply { linkMap = mapOf(5 * 109 to 2500, 6 * 109 to 1200) }
        val a = Reading.open(ctx, id, fake)
        val page = pageView(a)
        tap(a, page.width * 0.9f, page.height * 0.5f)
        assertEquals("turned before the engine was asked anything", 6, a.place.first)
        Reading.settle(a)
        val dpi = a.resources.displayMetrics.densityDpi / 72f; val top = PageView.bands(StatusLayout.default()).top
        val link = fake.boxOf(6 * 109)
        tap(a, link.centerX() * dpi, link.centerY() * dpi + top)
        assertEquals("a link under the finger wins over the turn (it sits in the left third)", 1200 / 109, a.place.first)
    }

    /** A turn never shows the last page's underlines on the new one; a page that has its own shows them with it. */
    @Test fun aTurnShowsOnlyItsOwnHighlights() {
        val id = Reading.addBook(ctx, page = 5, pages = 28, anchor = FakeBook.run(545, 552))
        Db(ctx).addHighlight(id, 5, 5L, FakeBook.run(560, 562), "[[20,40,165,55]]", "", "", 28)
        val fake = FakeBook()
        val a = Reading.open(ctx, id, fake)
        val page = pageView(a)
        assertEquals(1, page.highlights.size)
        key(a, KeyEvent.KEYCODE_PAGE_DOWN)
        assertEquals(6, a.place.first)
        assertTrue("page 6 has none, from the first frame", page.highlights.isEmpty())
        Reading.settle(a)
        key(a, KeyEvent.KEYCODE_PAGE_UP)
        assertEquals(5, a.place.first)
        assertEquals("page 5's own, with it in the same frame", 1, page.highlights.size)
        // a second highlight here, made by long press and Highlight: the pages cached before it know nothing of it
        val dpi = a.resources.displayMetrics.densityDpi / 72f; val top = PageView.bands(StatusLayout.default()).top
        val w = fake.boxOf(570); val t = SystemClock.uptimeMillis()
        page.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, w.centerX() * dpi, w.centerY() * dpi + top, 0))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500)); Reading.settle(a)
        page.dispatchTouchEvent(MotionEvent.obtain(t, t + 600, MotionEvent.ACTION_UP, w.centerX() * dpi, w.centerY() * dpi + top, 0))
        click(a.window.decorView, "Highlight"); Reading.settle(a)
        assertEquals(2, page.highlights.size)
        key(a, KeyEvent.KEYCODE_PAGE_UP)
        assertEquals(4, a.place.first)
        assertTrue("page 4 was cached before that highlight: none shown until the engine answers, never page 5's", page.highlights.isEmpty())
        Reading.settle(a)
        assertTrue(page.highlights.isEmpty())
    }

    // ------------------------------------------------------------------ reading-8

    /**
     * A PDF's prefetched page is used, not thrown away and rendered again: one render a page. And it is drawn with its
     * own viewport: a highlight on a page whose ink box differs from the last one's lands where that page puts it.
     */
    @Test fun aFixedPagesPrefetchIsUsedWithItsOwnViewport() {
        val id = Reading.addBook(ctx, ext = "pdf", page = 0, pages = 10)
        Db(ctx).savePdfView(id, com.bookedos.reader.data.PdfView(crop = true).toJson())
        Db(ctx).addHighlight(id, 1, 1L, "", "[[150,150,300,170]]", "", "", 10)
        val fake = FakeBook(isReflowable = false)
        val a = Reading.open(ctx, id, fake)
        repeat(3) { key(a, KeyEvent.KEYCODE_PAGE_DOWN); Reading.settle(a); key(a, KeyEvent.KEYCODE_PAGE_UP); Reading.settle(a) }
        key(a, KeyEvent.KEYCODE_PAGE_DOWN); Reading.settle(a)
        assertEquals(1, a.place.first)
        assertEquals("each page rendered once, back and forth", listOf(1, 1, 1), listOf(fake.rendered(0), fake.rendered(1), fake.rendered(2)))
        // where page 1's own crop puts the highlight
        val area = a.bookArea; val box = android.graphics.RectF(fake.inkOf(1)).apply { inset(-4f, -4f) }
        val s = minOf(area.width() / box.width(), area.height() / box.height())
        val ox = (area.width() - box.width() * s) / 2f; val oy = (area.height() - box.height() * s) / 2f
        val want = android.graphics.RectF((150 - box.left) * s + ox, (150 - box.top) * s + oy + area.top, (300 - box.left) * s + ox, (170 - box.top) * s + oy + area.top)
        val got = pageView(a).highlights.single()
        assertEquals(want.left, got.left, 0.5f); assertEquals(want.top, got.top, 0.5f); assertEquals(want.right, got.right, 0.5f)
    }

    // ------------------------------------------------------------------ reading-11

    /** Pages turned past before their render began are not rendered at all, and the page shown is never recycled. */
    @Test fun quickTurnsRenderOnlyThePageLandedOn() {
        val id = Reading.addBook(ctx, page = 5, pages = 28, anchor = FakeBook.run(545, 552))
        val fake = FakeBook()
        val a = Reading.open(ctx, id, fake)
        val hold = CountDownLatch(1); fake.gate = hold
        repeat(4) { key(a, KeyEvent.KEYCODE_PAGE_DOWN) }   // 6 (cached), then 7, 8, 9 while the engine is busy with 7
        assertEquals(9, a.place.first)
        hold.countDown(); fake.gate = null
        Reading.settle(a)
        assertEquals(9, a.place.first)
        assertEquals("page 8 was passed before its turn came", 0, fake.rendered(8))
        assertEquals("7 once (its prefetch), 9 once", listOf(1, 1), listOf(fake.rendered(7), fake.rendered(9)))
        assertFalse(pageView(a).bitmap!!.isRecycled)
    }

    /** A PDF render stopped halfway (the reader moved on) is partial: it is not kept, and the page is rendered whole later. */
    @Test fun anAbortedRenderIsNotKept() {
        val id = Reading.addBook(ctx, ext = "pdf", page = 0, pages = 10)
        val fake = FakeBook(isReflowable = false)
        val a = Reading.open(ctx, id, fake)
        val hold = CountDownLatch(1); fake.gate = hold
        a.goTo(5)
        // wait until the engine is inside page 5's render, then move on, which aborts it
        val t0 = System.currentTimeMillis(); while (fake.rendered(5) == 0 && System.currentTimeMillis() - t0 < 5000) Thread.sleep(5)
        a.goTo(7)
        hold.countDown(); fake.gate = null
        Reading.settle(a)
        assertEquals(7, a.place.first)
        a.goTo(5); Reading.settle(a)
        assertEquals("rendered again, whole", 2, fake.rendered(5))
    }

    // ------------------------------------------------------------------ eink-0

    /**
     * The top bar while the menu is open (2026-09-28): the back arrow, a house, "Return to home", and at the right
     * the bookmark, outlined while the page has none; a tap places one and fills it, another takes it off. The menu's
     * row has no Bookmarks action any more and there is no Bookmarks sheet; More still jumps to the bookmark.
     */
    @Test fun theTopBarHasBackHomeAndTheBookmark() {
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        val a = Reading.open(ctx, id, FakeBook())
        val p = pageView(a)
        tap(a, p.width / 2f, p.height / 2f); idle()
        val bar = all(a.window.decorView).first { it.contentDescription == "Return to home" } as ViewGroup
        val kids = (0 until bar.childCount).map { bar.getChildAt(it) }
        assertEquals(Design.Icon.BACK, (kids[0] as Design.IconButton).icon)
        assertEquals(Design.Icon.HOME, (kids[1] as Design.IconButton).icon)
        assertEquals("Return to home", (kids[2] as TextView).text.toString())
        val pin = kids.last()
        assertEquals("Bookmark this page", pin.contentDescription.toString())
        assertTrue(pin.isShown && bar.isShown)
        assertTrue("no Bookmarks action in the menu", all(a.window.decorView).none { it is TextView && it.text.toString() == "Bookmarks" })
        pin.performClick(); Reading.settle(a)
        assertEquals("placed", listOf(3), Db(ctx).bookmarks(id).map { it.page })
        assertTrue(p.bookmarked)
        pin.performClick(); Reading.settle(a)
        assertTrue("taken off", Db(ctx).bookmarks(id).isEmpty())
        assertFalse(p.bookmarked)
        (kids[1] as View).performClick()
        assertTrue("the house leaves the book", a.isFinishing)
    }

    /** The whole "Return to home" bar is one target: a tap in its gap leaves the book, never falls through to the page. */
    @Test fun theWholeReturnToHomeBarLeavesTheBook() {
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        val a = Reading.open(ctx, id, FakeBook())
        val bar = all(a.window.decorView).first { it.contentDescription == "Return to home" }
        assertTrue(bar.isClickable && (bar.parent as View).isClickable)
        bar.performClick()
        assertTrue(a.isFinishing)
    }

    /** Go to page: one clean, the dialog's once its window and keyboard have gone; none of the jump's own before it. */
    @Test fun goToPageCleansOnce() {
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        Db(ctx).saveTextChars(id, 18000)
        val panel = PanelRecorder()
        val a = Reading.open(ctx, id, FakeBook(), panel)
        val before = panel.cleans(); cleans.clear()
        menu(a, "More")
        click(sheet(a), "Go to page…")
        val d = ShadowDialog.getLatestDialog() as AlertDialog
        all(d.window!!.decorView).filterIsInstance<EditText>().single().setText("10")
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        Reading.settle(a); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(PanelClean.AFTER_DIALOG_MS + 100)); Reading.settle(a)
        assertEquals(Pages.screenFor(10, 11, 28), a.place.first)
        assertEquals("no clean of the jump's own", before, panel.cleans())
        assertEquals("the dialog's one", listOf(UpdateQuality.CLEAN), cleans)
    }

    /**
     * R2-1, I-3: a search hit found after the dialog's clean was due (a word 25 screens on, the search held on the engine
     * past AFTER_DIALOG_MS) gets the one clean, with its page. The clean used to go out over the page being left, and the
     * hit's page came as a plain settle with none.
     */
    @Test fun aLateSearchHitCleansOnceWithItsPage() {
        val id = Reading.addBook(ctx, page = 2, pages = 28, anchor = FakeBook.run(218, 225))
        val panel = PanelRecorder(); val fake = FakeBook()
        val a = Reading.open(ctx, id, fake, panel)
        val on = mutableListOf<Int>()
        PanelClean.sink = { _, _, q -> cleans.add(q); on.add(a.place.first) }
        val before = panel.cleans(); cleans.clear()
        menu(a, "Search")
        val d = ShadowDialog.getLatestDialog() as AlertDialog
        all(d.window!!.decorView).filterIsInstance<EditText>().single().setText(FakeBook.word(2950))
        val slow = CountDownLatch(1); fake.searchGate = slow
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(PanelClean.AFTER_DIALOG_MS + 200))
        assertEquals("still searching: the page has not moved", 2, a.place.first)
        assertTrue("and nothing flashed over the page being left: $cleans", cleans.isEmpty())
        slow.countDown(); fake.searchGate = null
        Reading.settle(a); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1)); Reading.settle(a)
        assertEquals("the hit's page", 2950 / 109, a.place.first)
        assertEquals("one clean, the dialog's, with that page", listOf(UpdateQuality.CLEAN), cleans)
        assertEquals(listOf(2950 / 109), on)
        assertEquals("none of the reader's own", before, panel.cleans())
    }

    /**
     * A side-button turn while a Find still searches (a far word, seconds away in a long book): the page turned to lands
     * first and takes the dialog's held clean with it; the hit, found later, brings a clean of its own. The turn used to use
     * the clean up, and the hit's page landed with none, as a whole-page TEXT that is never posted.
     */
    @Test fun aTurnDuringAHeldSearchCleansWithItsPageAndTheHitWithItsOwn() {
        val id = Reading.addBook(ctx, page = 2, pages = 28, anchor = FakeBook.run(218, 225))
        val panel = PanelRecorder(); val fake = FakeBook()
        val a = Reading.open(ctx, id, fake, panel)
        val dialogOn = mutableListOf<Int>(); val ownOn = mutableListOf<Int>()
        PanelClean.sink = { _, _, q -> cleans.add(q); dialogOn.add(a.place.first) }
        panel.seen = { q -> if (q == UpdateQuality.CLEAN) ownOn.add(a.place.first) }
        cleans.clear()
        menu(a, "Search")
        val d = ShadowDialog.getLatestDialog() as AlertDialog
        all(d.window!!.decorView).filterIsInstance<EditText>().single().setText(FakeBook.word(2950))
        val slow = CountDownLatch(1); fake.searchGate = slow
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(PanelClean.AFTER_DIALOG_MS + 200))
        assertTrue(cleans.isEmpty())
        key(a, KeyEvent.KEYCODE_PAGE_DOWN); idle()   // the next page was prefetched: it lands at once, the search still held
        assertEquals("the turn lands while the search runs", 3, a.place.first)
        assertEquals("the dialog's clean, with the page turned to", listOf(3), dialogOn)
        assertTrue("none of the reader's own for it: $ownOn", ownOn.isEmpty())
        slow.countDown(); fake.searchGate = null
        Reading.settle(a); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1)); Reading.settle(a)
        assertEquals("the hit's page", 2950 / 109, a.place.first)
        assertEquals("its own clean, with it", listOf(2950 / 109), ownOn)
        assertEquals("and no second dialog clean", listOf(UpdateQuality.CLEAN), cleans)
    }

    /** A late hit that lands under a sheet opened while the search ran: its one clean waits for the sheet's close. */
    @Test fun aLateHitUnderASheetIsCleanedAsTheSheetCloses() {
        val id = Reading.addBook(ctx, page = 2, pages = 28, anchor = FakeBook.run(218, 225))
        val panel = PanelRecorder(); val fake = FakeBook()
        val a = Reading.open(ctx, id, fake, panel)
        val before = panel.cleans(); cleans.clear()
        menu(a, "Search")
        val d = ShadowDialog.getLatestDialog() as AlertDialog
        all(d.window!!.decorView).filterIsInstance<EditText>().single().setText(FakeBook.word(2950))
        val slow = CountDownLatch(1); fake.searchGate = slow
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(PanelClean.AFTER_DIALOG_MS + 200))
        key(a, KeyEvent.KEYCODE_MENU); menu(a, "More")
        slow.countDown(); fake.searchGate = null
        Reading.settle(a); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1)); Reading.settle(a)
        assertEquals(2950 / 109, a.place.first)
        assertTrue("nothing flashed over the sheet: $cleans", cleans.isEmpty())
        assertEquals(before, panel.cleans())
        closeSheet(a); Reading.settle(a)
        assertEquals("one clean, as the sheet closes", before + 1, panel.cleans())
        assertTrue(cleans.isEmpty())
    }

    /** R2-1: Go to page whose page renders slower than the dialog's clean: one clean, with the page; and a cached one. */
    @Test fun aSlowGoToPageCleansOnceWithItsPage() {
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        Db(ctx).saveTextChars(id, 18000)
        val panel = PanelRecorder(); val fake = FakeBook()
        val a = Reading.open(ctx, id, fake, panel)
        val on = mutableListOf<Int>()
        PanelClean.sink = { _, _, q -> cleans.add(q); on.add(a.place.first) }
        val before = panel.cleans(); cleans.clear()
        fun goTo(n: Int) {
            menu(a, "More"); click(sheet(a), "Go to page…")
            val d = ShadowDialog.getLatestDialog() as AlertDialog
            all(d.window!!.decorView).filterIsInstance<EditText>().single().setText("$n")
            d.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle()
        }
        // the page after this one is cached (prefetched): shown inside the tap, the dialog's clean at its usual time
        goTo(Pages.at(4, 28, 11)); Reading.settle(a); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(PanelClean.AFTER_DIALOG_MS + 100)); Reading.settle(a)
        assertEquals(listOf(UpdateQuality.CLEAN), cleans); assertEquals(listOf(a.place.first), on)
        cleans.clear(); on.clear()
        // a page the engine takes its time over
        val slow = CountDownLatch(1); fake.gate = slow
        goTo(10)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(PanelClean.AFTER_DIALOG_MS + 200))
        assertTrue("nothing over the page being left: $cleans", cleans.isEmpty())
        slow.countDown(); fake.gate = null
        Reading.settle(a); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1)); Reading.settle(a)
        assertEquals(Pages.screenFor(10, 11, 28), a.place.first)
        assertEquals("one clean, with the page it went to", listOf(UpdateQuality.CLEAN), cleans)
        assertEquals(listOf(Pages.screenFor(10, 11, 28)), on)
        assertEquals("none of the reader's own", before, panel.cleans())
    }

    /** A search that finds nothing, or is stopped, still has the dialog's one clean. */
    @Test fun aSearchThatFindsNothingStillCleansOnce() {
        val id = Reading.addBook(ctx, page = 2, pages = 28)
        val panel = PanelRecorder(); val fake = FakeBook()
        val a = Reading.open(ctx, id, fake, panel)
        cleans.clear()
        fun find(word: String) {
            menu(a, "Search")
            val d = ShadowDialog.getLatestDialog() as AlertDialog
            all(d.window!!.decorView).filterIsInstance<EditText>().single().setText(word)
            d.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); idle()
        }
        find("zzzzz")
        Reading.settle(a); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1)); Reading.settle(a)
        assertEquals(2, a.place.first)
        assertEquals("not found: the dialog's clean", listOf(UpdateQuality.CLEAN), cleans)
        a.onBackPressed(); cleans.clear()
        val slow = CountDownLatch(1); fake.searchGate = slow
        find(FakeBook.word(2950))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(PanelClean.AFTER_DIALOG_MS + 200))
        assertTrue(cleans.isEmpty())
        a.onBackPressed()   // the search stops: the clean held for its page goes now
        assertEquals(listOf(UpdateQuality.CLEAN), cleans)
        slow.countDown(); fake.searchGate = null
        Reading.settle(a); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1)); Reading.settle(a)
        assertEquals("no jump after the bar has gone, and no second clean", 2, a.place.first)
        assertEquals(1, cleans.size)
    }

    /** A jump from a list in a sheet is not a dialog: it keeps its clean. */
    @Test fun aJumpFromContentsCleansWithThePage() {
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        val panel = PanelRecorder()
        val a = Reading.open(ctx, id, FakeBook().apply { contents = listOf("The chapter" to 2180) }, panel)
        val before = panel.cleans()
        menu(a, "Contents"); Reading.settle(a)
        click(sheet(a), "The chapter"); Reading.settle(a)
        assertEquals(20, a.place.first)
        assertEquals(before + 1, panel.cleans())
    }

    // ------------------------------------------------------------------ eink-1

    /** The Text panel: a burst of changes, the page behind each time, no clean while it is up and one when it closes. */
    @Test fun theTextPanelCleansOnceWhenItCloses() {
        val id = Reading.addBook(ctx, page = 20, pages = 28, anchor = FakeBook.run(2180, 2187))
        val panel = PanelRecorder(); val fake = FakeBook()
        val a = Reading.open(ctx, id, fake, panel)
        val before = panel.cleans()
        menu(a, "Text")
        for (choice in listOf("Sans", "Bold", "Serif")) { click(sheet(a), choice); Reading.settle(a) }
        assertEquals("no clean with the sheet up", before, panel.cleans())
        assertTrue(fake.text(a.place.first).contains(FakeBook.word(2180)))
        closeSheet(a); Reading.settle(a)
        assertEquals("one, as it closes", before + 1, panel.cleans())
        // closed before the last change's page has landed: that page brings the one clean
        menu(a, "Text")
        click(sheet(a), "Regular"); closeSheet(a)
        assertEquals(before + 1, panel.cleans())
        Reading.settle(a)
        assertEquals(before + 2, panel.cleans())
    }

    /** A periodic clean that falls due under a sheet waits for the sheet to close. */
    @Test fun aCleanDueUnderASheetWaitsForIt() {
        Prefs(ctx).cleanEvery = 2
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        val panel = PanelRecorder()
        val a = Reading.open(ctx, id, FakeBook(), panel)
        val before = panel.cleans()
        menu(a, "More")
        repeat(3) { key(a, KeyEvent.KEYCODE_PAGE_DOWN); Reading.settle(a) }
        assertEquals("not over the sheet", before, panel.cleans())
        a.onBackPressed(); Reading.settle(a)
        assertEquals(before + 1, panel.cleans())
    }

    /** PDF View: each change renders the page behind the sheet, and the one clean comes when it closes. */
    @Test fun pdfViewCleansOnceWhenItCloses() {
        val id = Reading.addBook(ctx, ext = "pdf", page = 2, pages = 10)
        val panel = PanelRecorder(); val fake = FakeBook(isReflowable = false)
        val a = Reading.open(ctx, id, fake, panel)
        val before = panel.cleans(); val renders = fake.rendered(2)
        menu(a, "View")
        click(sheet(a), "Width"); Reading.settle(a)
        click(sheet(a), "Zoom in"); Reading.settle(a)
        click(sheet(a), "Zoom out"); Reading.settle(a)
        click(sheet(a), "Zoom out"); Reading.settle(a)   // at its end: nothing to do
        assertEquals("rendered for each change that changed something", renders + 3, fake.rendered(2))
        assertEquals(before, panel.cleans())
        closeSheet(a); Reading.settle(a)
        assertEquals(before + 1, panel.cleans())
    }


    // ------------------------------------------------------------------ sweep of 2026-09-28: frames and places

    /**
     * R9: a jump from a sheet (a Contents row, a note, More's Jump to bookmark) keeps the sheet up until the page it asked
     * for has landed, and the sheet goes in that page's frame, with its clean. The sheet was taken off first: the page being
     * left showed in a frame of its own, and the new page and its clean came a render later, while the panel still drove
     * that frame.
     */
    @Test fun aJumpFromASheetTakesTheSheetOffWithTheNewPage() {
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        Db(ctx).addHighlight(id, 12, 12L, FakeBook.run(1320, 1322), "[[0,0,1,1]]", "", "", 28)
        Db(ctx).addBookmark(id, 16, 16L, FakeBook.run(1744, 1751), 28)
        val panel = PanelRecorder(); val fake = FakeBook().apply { contents = listOf("The chapter" to 2180) }
        val a = Reading.open(ctx, id, fake, panel)
        val page = pageView(a)
        // the glass as the landing's clean is asked for: whether a sheet is still up, and the page drawn
        var atClean: Pair<Boolean, Bitmap?>? = null
        panel.seen = { q -> if (q == UpdateQuality.CLEAN) atClean = views(a).any { it is Design.Sheet } to page.bitmap }
        fun jump(open: String, row: String, to: Int) {
            menu(a, open); Reading.settle(a)
            val left = page.bitmap
            val hold = CountDownLatch(1); fake.gate = hold
            click(sheet(a), row)
            // a note and a bookmark are found by their words on the engine first; the page's render is held at the gate
            until("$row: its page rendering") { fake.rendered(to) > 0 }
            assertTrue("$row: the sheet stays up while its page renders", views(a).any { it is Design.Sheet })
            assertSame("$row: over the page being left", left, page.bitmap)
            atClean = null
            hold.countDown(); fake.gate = null
            Reading.settle(a)
            assertEquals(to, a.place.first)
            assertEquals("$row: the sheet gone in the new page's frame, as its clean is asked", false, atClean?.first)
            assertNotSame(left, atClean?.second)
            assertTrue(views(a).none { it is Design.Sheet })
        }
        jump("Contents", "The chapter", 20)
        jump("Notes", FakeBook.run(1320, 1322), 12)
        jump("More", "Jump to bookmark", 16)
    }

    /**
     * R7: on dark pages every way a sheet or a popup leaves gives the box it covered the dark clean, once the page's frame
     * is up: the highlight popup's whole box (its close cleaned only its "Add note" label), and the closes that asked for
     * nothing (Delete highlight, Mark as finished).
     */
    @Test fun onDarkPagesEveryCloseCleansTheBoxItCovered() {
        Prefs(ctx).darkMode = true
        org.robolectric.shadows.ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        try {
            val id = Reading.addBook(ctx, page = 5, pages = 28, anchor = FakeBook.run(545, 552))
            val db = Db(ctx)
            db.addHighlight(id, 5, 5L, FakeBook.run(560, 562), "[[0,0,1,1]]", "", "", 28)
            db.addHighlight(id, 5, 5L, FakeBook.run(600, 602), "[[0,0,1,1]]", "", "", 28)
            val panel = PanelRecorder()
            val a = Reading.open(ctx, id, FakeBook(), panel)
            fun frames() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
            frames()
            val page = pageView(a)
            fun popup(): View {
                val u = page.highlights.first(); tap(a, u.centerX(), u.centerY()); frames()
                return all(a.window.decorView).first { it is TextView && it.text.toString() == "Add note" }.parent as View
            }
            fun cleanedSince(n: Int) = panel.boxes.drop(n).filter { it.second == UpdateQuality.CLEAN }.map { it.first }
            var p = popup(); var box = PanelClean.screenBox(p); var n = panel.boxes.size
            all(p).first { it is Design.IconButton }.performClick(); frames()
            assertEquals("the popup's X: its whole box", listOf(box), cleanedSince(n))
            p = popup(); box = PanelClean.screenBox(p); n = panel.boxes.size
            click(p, "Delete highlight"); Reading.settle(a); frames()
            assertEquals("Delete highlight: the popup's box", listOf(box), cleanedSince(n))
            menu(a, "More"); frames()
            box = PanelClean.screenBox(sheet(a).getChildAt(0)); n = panel.boxes.size
            click(sheet(a), "Mark as finished"); frames()
            assertEquals("Mark as finished: More's panel", listOf(box), cleanedSince(n))
        } finally {
            Prefs(ctx).darkMode = false; Design.setDark(false)
            org.robolectric.shadows.ShadowChoreographer.reset()
        }
    }

    /**
     * R10: Delete highlight takes the popup and the underline off together, in one frame. The underline stayed until the
     * engine had answered, a frame after the popup's.
     */
    @Test fun deletingAHighlightTakesItsUnderlineOffWithThePopup() {
        val id = Reading.addBook(ctx, page = 5, pages = 28, anchor = FakeBook.run(545, 552))
        Db(ctx).addHighlight(id, 5, 5L, FakeBook.run(560, 562), "[[0,0,1,1]]", "", "", 28)
        val a = Reading.open(ctx, id, FakeBook())
        val page = pageView(a)
        val u = page.highlights.single(); tap(a, u.centerX(), u.centerY()); idle()
        click(a.window.decorView, "Delete highlight")
        assertTrue("the popup gone", views(a).none { it is TextView && it.text.toString() == "Delete highlight" })
        assertTrue("and the underline with it, before the engine has answered", page.highlights.isEmpty())
        Reading.settle(a)
        assertTrue(page.highlights.isEmpty())
        assertTrue(Db(ctx).highlights(id).isEmpty())
    }

    /**
     * R2: a tap on the page around a sheet closes it, as its X or Back would. The Text panel has no X, and with the menu's
     * bar hidden under it Back alone closed it, though a tap on the page was to (2026-09-26). A tap on the panel that no
     * control takes leaves it up, and neither tap turns a page.
     */
    @Config(qualifiers = "w595dp-h790dp-340dpi")
    @Test fun aTapAroundASheetClosesIt() {
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        val a = Reading.open(ctx, id, FakeBook(), PanelRecorder())
        val page = pageView(a)
        menu(a, "Text"); idle()
        val panel = sheet(a).getChildAt(0)
        assertTrue("room above the panel: ${panel.top}", panel.top > 100)
        val title = all(panel).first { it is TextView && it.text.toString() == "Text" }
        val at = IntArray(2).also { title.getLocationInWindow(it) }; val pageAt = IntArray(2).also { page.getLocationInWindow(it) }
        tap(a, (at[0] - pageAt[0] + title.width / 2).toFloat(), (at[1] - pageAt[1] + title.height / 2).toFloat()); idle()
        assertTrue("a tap on the panel keeps it", views(a).any { it is Design.Sheet })
        tap(a, page.width * 0.8f, panel.top / 2f); idle()
        assertTrue("a tap on the page above it closes it", views(a).none { it is Design.Sheet })
        assertEquals("and turns nothing", 3, a.place.first)
    }

    /**
     * R4: two quick taps on the pin leave the page as it was, no bookmark and the pin empty, as two slow ones do. The first
     * tap's bookmark was written later, on the engine, so a second tap before that found none to take off and added
     * another (one to a book is the rule). And a tap while a relayout's page is on its way keeps the words of the page on
     * the glass, not those the new layout has at that screen number.
     */
    @Test fun quickTapsOnThePinAgreeWithTheBookmarkKept() {
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        val fake = FakeBook()
        val a = Reading.open(ctx, id, fake)
        val page = pageView(a)
        val pin = views(a).single { it.javaClass == ImageView::class.java && it.hasOnClickListeners() }
        // the engine busy (the next page rendering, held at the gate) while the pin is tapped twice
        val hold = CountDownLatch(1); fake.gate = hold
        key(a, KeyEvent.KEYCODE_PAGE_DOWN)   // 4 from the cache; 5 goes to the engine
        until("the next page rendering") { fake.rendered(5) > 0 }
        pin.performClick(); pin.performClick()
        hold.countDown(); fake.gate = null
        Reading.settle(a)
        assertTrue("no bookmark: ${Db(ctx).bookmarks(id).map { it.page }}", Db(ctx).bookmarks(id).isEmpty())
        assertFalse(page.bookmarked)
        pin.performClick(); Reading.settle(a)
        assertEquals("one tap: placed on the page on the glass, by its words", listOf(4 to FakeBook.run(436, 443)), Db(ctx).bookmarks(id).map { it.page to it.label })
        assertTrue(page.bookmarked)
        pin.performClick(); Reading.settle(a)
        assertTrue(Db(ctx).bookmarks(id).isEmpty())

        val id2 = Reading.addBook(ctx, page = 20, pages = 28, anchor = FakeBook.run(2180, 2187))
        val b = Reading.open(ctx, id2, FakeBook())
        menu(b, "Text")
        click(sheet(b), "Sans")
        b.engineIdle()   // the sans layout made; its page not landed: screen 20 of the serif layout is on the glass
        views(b).single { it.javaClass == ImageView::class.java && it.hasOnClickListeners() }.performClick()
        Reading.settle(b)
        val kept = Db(ctx).bookmarks(id2).single()
        assertEquals("the words of the page on the glass", FakeBook.run(2180, 2187), kept.label)
        assertEquals("at the screen the sans layout has them on", listOf(2180 / 98, 31), listOf(kept.page, kept.pages))
        assertEquals(2180 / 98 to 31, b.place)
        assertTrue(pageView(b).bookmarked)
    }

    /**
     * R6: Mark as unfinished made on the last screen stands. Each save while there marked the book finished again: the
     * next came 700 ms after any page landed, and one as the book was left. Arriving at the last screen still marks it
     * finished.
     */
    @Test fun markAsUnfinishedOnTheLastScreenStands() {
        val id = Reading.addBook(ctx, page = 26, pages = 28)
        val ctl = Reading.controller(ctx, id, FakeBook())
        val a = ctl.setup().windowFocusChanged(true).get(); Reading.settle(a)
        fun saved() { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1)); a.engineIdle() }
        key(a, KeyEvent.KEYCODE_PAGE_DOWN); Reading.settle(a); saved()
        assertEquals(27, a.place.first)
        assertTrue("arriving at the last screen marks the book finished", Db(ctx).book(id)!!.finished)
        menu(a, "More"); click(sheet(a), "Mark as unfinished"); Reading.settle(a)
        assertFalse(Db(ctx).book(id)!!.finished)
        ctl.pause(); a.engineIdle()
        assertFalse("still unfinished once the place is saved on leaving", Db(ctx).book(id)!!.finished)
        ctl.resume(); Reading.settle(a)
        key(a, KeyEvent.KEYCODE_PAGE_UP); Reading.settle(a); saved()
        assertFalse(Db(ctx).book(id)!!.finished)
        key(a, KeyEvent.KEYCODE_PAGE_DOWN); Reading.settle(a); saved()
        assertTrue("arriving there again marks it finished again", Db(ctx).book(id)!!.finished)
    }

    /**
     * R8: the book's text count draws nothing by itself. Its first estimate drew the status line on the blank page before
     * the first page had landed, a frame of its own, and at its end the count drew the line again with nothing turned.
     * The first page draws the estimate's numbers with it; the counted ones come with the next page, as the clock's do.
     */
    @Test fun theTextCountDrawsNothingByItself() {
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        val fake = FakeBook()
        val hold = CountDownLatch(1); fake.gate = hold
        val a = Reading.controller(ctx, id, fake).setup().windowFocusChanged(true).get()
        val page = pageView(a)
        until("the first page rendering") { fake.rendered(3) > 0 }
        idle()
        assertNull("no page yet", page.bitmap)
        assertTrue("and no line drawn on the blank page: ${page.statusTexts}", page.statusTexts.isEmpty())
        // the rest of the count held while the first page lands
        val counting = CountDownLatch(1); fake.textGate = counting
        hold.countDown(); fake.gate = null
        until("the first page") { page.bitmap != null }
        val first = page.statusTexts
        assertTrue(first.isNotEmpty())
        counting.countDown(); fake.textGate = null
        Reading.settle(a)
        assertTrue("counted", Db(ctx).book(id)!!.textChars > 0)
        assertSame("the count's end drew nothing", first, page.statusTexts)
        key(a, KeyEvent.KEYCODE_PAGE_DOWN); Reading.settle(a)
        assertNotSame("the next page draws the counted numbers", first, page.statusTexts)
    }

    /**
     * R11: a bookmark kept in another layout has its ribbon on the page it is on in the frame that page lands in. It was
     * looked for in the new layout after the page had been asked for, and the ribbon came a frame after the page.
     */
    @Test fun aBookmarkFromAnotherLayoutIsOnItsPageAsItLands() {
        val twelve = Typography(fontSize = 12f).toJson()
        val id = Reading.addBook(ctx, page = 20, pages = 28, anchor = FakeBook.run(2180, 2187), typography = twelve)
        // kept at 11 pt on screen 19; at 12 pt its words are on screen 21, the reader's
        val label = FakeBook.run(2150, 2157)
        Db(ctx).addBookmark(id, 19, 19L, label, 28)
        val panel = PanelRecorder(); val fake = FakeBook()
        // the bookmark's search held, as a search of a long book takes a while: what lands meanwhile, lands without it
        val search = CountDownLatch(1); fake.locateGate = Book.Anchors.anchorOf(label).ifBlank { label } to search
        val ctl = Reading.controller(ctx, id, fake, panel)
        val a = ctl.get()
        val atLanding = mutableListOf<Boolean>()
        panel.seen = { q -> if (q == UpdateQuality.CLEAN) atLanding.add(pageView(a).bookmarked) }
        ctl.setup().windowFocusChanged(true)
        until("the bookmark looked for") { fake.located.contains(fake.locateGate!!.first) }
        repeat(5) { idle(); Thread.sleep(10) }
        search.countDown(); fake.locateGate = null
        Reading.settle(a)
        assertEquals(2180 / 100 to 30, a.place)
        assertTrue(pageView(a).bookmarked)
        assertEquals("the ribbon in the frame the page lands in", listOf(true), atLanding)
    }

    /**
     * R3: other bands for the status line move the page when the page laid out for them lands, with the line drawn for
     * them, in one frame. The page on the glass moved as the relayout was asked, and showed shifted under the old line
     * until the new page came.
     */
    @Test fun otherBandsMoveThePageWhenItsNewLayoutLands() {
        val id = Reading.addBook(ctx, page = 5, pages = 28, anchor = FakeBook.run(545, 552))
        val fake = FakeBook()
        val ctl = Reading.controller(ctx, id, fake)
        val a = ctl.setup().windowFocusChanged(true).get(); Reading.settle(a)
        val page = pageView(a)
        val was = PageView.bands(StatusLayout.default())
        val line = sized(StatusLayout.SIZES.last(), StatusLayout.SIZES.first())
        val now = PageView.bands(line)
        assertTrue("other bands, of another height: $was $now", now.top != was.top && now.top + now.bottom != was.top + was.bottom)
        assertEquals(was.top.toFloat(), page.contentTop, 0f)
        val left = page.bitmap; val renders = fake.renders.values.sumOf { it.get() }
        val hold = CountDownLatch(1); fake.gate = hold
        ctl.pause(); Prefs(ctx).statusLayout = line; ctl.resume()
        until("the new layout's page rendering") { fake.renders.values.sumOf { it.get() } > renders }
        assertSame(left, page.bitmap)
        assertEquals("the page on the glass stays where it was", was.top.toFloat(), page.contentTop, 0f)
        assertEquals("under its own line", StatusLayout.default(), page.statusLayout)
        hold.countDown(); fake.gate = null
        Reading.settle(a)
        assertNotSame(left, page.bitmap)
        assertEquals("the new page where its bands put it", now.top.toFloat(), page.contentTop, 0f)
        assertEquals("under the new line", line, page.statusLayout)
    }

    /**
     * R5: a layout of as many screens as the one a highlight or a bookmark was kept in is not taken for it. Only the count
     * was compared: at 10.8 pt the book has 28 screens as at 11 pt, but screen 20 starts 40 words on, so the highlight kept
     * on screen 20 was looked for there and drawn nowhere, and the ribbon stayed on screen 20 while its words start screen
     * 19. Where the screen starts now (the engine's token) tells the layouts apart.
     */
    @Test fun aLayoutOfTheSameCountIsNotTakenForTheOneKept() {
        val small = Typography(fontSize = 10.8f).toJson()
        val id = Reading.addBook(ctx, page = 19, pages = 28, anchor = FakeBook.run(2109, 2116), typography = small)
        val db = Db(ctx)
        // kept at 11 pt, 109 words a screen: screen 20 starts at word 2180
        db.addHighlight(id, 20, 2180L, FakeBook.run(2185, 2187), "[[0,0,1,1]]", "", FakeBook.run(2178, 2195), 28)
        db.addBookmark(id, 20, 2180L, FakeBook.run(2180, 2187), 28)
        val fake = FakeBook(tokensByWord = true)
        val a = Reading.open(ctx, id, fake)
        assertEquals("the same count, 111 words a screen", 19 to 28, a.place)
        assertEquals(111, fake.perPage)
        assertEquals("the highlight on the screen its words are on now", 1, pageView(a).highlights.size)
        assertTrue("and the ribbon", pageView(a).bookmarked)
        a.goTo(20); Reading.settle(a)
        assertTrue(pageView(a).highlights.isEmpty())
        assertFalse(pageView(a).bookmarked)
        assertEquals("both kept where they are now", listOf(19, 28, 19, 28),
            listOf(db.highlights(id).single().page, db.highlights(id).single().pages, db.bookmarks(id).single().page, db.bookmarks(id).single().pages))
    }

    /**
     * R12: a page turned just before the reader is turned round (the screen starts again) is where the new screen opens.
     * The old screen's save as it went waited behind its engine's other work, and the new screen read the book's place
     * before that save was written: it opened a page back.
     */
    @Test fun aPageTurnedJustBeforeARotationIsWhereTheNewScreenOpens() {
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        val fake = FakeBook()
        val ctl = Reading.controller(ctx, id, fake)
        val a = ctl.setup().windowFocusChanged(true).get(); Reading.settle(a)
        // the engine busy with the next page's render, held, as the reader turns a page and then the device
        val hold = CountDownLatch(1); fake.gate = hold
        key(a, KeyEvent.KEYCODE_PAGE_DOWN)   // 4 from the cache; 5 goes to the engine
        until("the next page rendering") { fake.rendered(5) > 0 }
        ReaderActivity.openBook = { _, _ -> FakeBook() }   // the new screen's own
        ctl.configurationChange(android.content.res.Configuration(a.resources.configuration).apply { orientation = android.content.res.Configuration.ORIENTATION_LANDSCAPE })
        val b = ctl.get()
        assertTrue("a new screen", b !== a)
        hold.countDown(); fake.gate = null
        ctl.visible().windowFocusChanged(true)
        Reading.settle(b)
        assertEquals("opened at the page turned to", 4, b.place.first)
        assertEquals(4, Db(ctx).book(id)!!.page)
    }

}

/** A reflowable book of the given page texts, the same at every size: for passages whose words recur. */
private class PhraseBook(private val pages: List<String>) : Book {
    override val path = "phrases"; override val format = "epub"; override val isReflowable = true
    override val title = "A Book"; override val author = "Someone"
    override var pixelsPerPoint = 2f
    private var key: String? = null
    override val pageCount get() = pages.size
    override fun layout(widthPx: Int, heightPx: Int, t: Typography): Boolean { val k = "$widthPx $heightPx ${t.fontSize}"; if (k == key) return false; key = k; return true }
    override fun tokenFor(page: Int) = page.toLong()
    override fun pageFor(token: Long) = token.toInt()
    override fun pageSize(page: Int) = RectF(0f, 0f, 300f, 400f)
    override fun render(page: Int, scale: Float, clip: RectF?, abort: Book.Abort?): Bitmap = Bitmap.createBitmap(600, 800, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
    override fun contentBox(page: Int): RectF? = null
    override fun words(page: Int) = emptyList<Book.Word>()
    override fun select(page: Int, a: PointF, b: PointF): Book.Selection? = null
    override fun text(page: Int) = pages[page]
    /** a box a character wide for each character of a hit, on one line */
    override fun search(page: Int, needle: String): List<RectF> {
        val s = pages[page].lowercase(); val n = needle.trim().lowercase(); if (n.isEmpty()) return emptyList()
        val out = ArrayList<RectF>(); var at = s.indexOf(n)
        while (at >= 0) { out.add(RectF(at.toFloat(), 10f, (at + n.length).toFloat(), 20f)); at = s.indexOf(n, at + 1) }
        return out
    }
    override fun toc() = emptyList<Book.TocEntry>()
    override fun links(page: Int) = emptyList<Book.LinkHit>()
    override fun close() {}
}
