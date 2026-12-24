// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader

import android.app.Application
import android.graphics.*
import android.os.Looper
import android.view.*
import android.widget.*
import androidx.test.core.app.ApplicationProvider
import com.bookedos.reader.data.*
import com.bookedos.reader.ui.*
import java.time.Duration
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w595dp-h790dp-340dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LibraryScreenTest {
    private val ctx
        get() = ApplicationProvider.getApplicationContext<Application>()

    private val db
        get() = Db.of(ctx)

    private lateinit var activity: LibraryActivity
    private val root
        get() = activity.library.root

    private fun views(v: View = root): List<View> = buildList {
        add(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) addAll(views(v.getChildAt(i)))
    }

    private fun text(s: String, v: View = root) =
        views(v).filterIsInstance<TextView>().firstOrNull { it.text.toString() == s }

    private fun waitUntil(test: () -> Boolean) {
        repeat(400) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(12))
            if (test()) return
            Thread.sleep(8)
        }
        fail("Timed out. " + views().filterIsInstance<TextView>().map { it.text })
    }

    private fun book(i: Int, title: String) {
        val id =
            db.addBook(
                "content://fixtures/$i",
                "/not-a-book/$i.epub",
                title,
                if (i % 2 == 0) "Iris Bell" else "Jonas March",
                "epub",
                1,
            )
        if (i == 1 || i == 4) {
            db.book(id)!!.apply {
                pageCount = 101
                page = if (i == 1) 37 else 100
                opened = System.currentTimeMillis()
                db.saveProgress(this)
            }
        }
        if (i == 2) db.writableDatabase.execSQL("UPDATE books SET added=1 WHERE id=?", arrayOf(id))
        val store = LibraryMetadata(db)
        store.put(
            id,
            "EPUB",
            Metadata(
                listOf(Subject(if (i == 0 || i == 2) "Nature" else "Historical fiction")),
                synopsis =
                    "An observer on an island records a season of change along the coastline.",
                date = "2024",
                language = "en",
                publisher = "Tide Press",
            ),
        )
        if (i == 0)
            store.review(
                id,
                Review("Book club", "T. Henry", "A quiet record of the sea.", 4, false, "2026"),
            )
        if (i % 5 != 3) {
            val file = Importer(ctx, db).coverFile(id)
            val bm = Bitmap.createBitmap(300, 450, Bitmap.Config.ARGB_8888)
            bm.eraseColor(if (i % 2 == 0) Color.DKGRAY else Color.LTGRAY)
            val canvas = Canvas(bm)
            val p =
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = if (i % 2 == 0) Color.WHITE else Color.BLACK
                    typeface = Typeface.SERIF
                    textSize = 34f
                    textAlign = Paint.Align.CENTER
                }
            title.split(" ").take(5).forEachIndexed { j, w ->
                canvas.drawText(w, 150f, 55f + j * 40, p)
            }
            p.style = Paint.Style.STROKE
            p.strokeWidth = 3f
            canvas.drawRect(12f, 12f, 288f, 438f, p)
            repeat(8) { canvas.drawCircle(150f, 365f, 28f + it * (i % 4 + 4), p) }
            file.outputStream().use { bm.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun start(dark: Boolean = false) {
        Prefs(ctx).apply {
            libraryState = """{"sort":"title"}"""
            darkMode = dark
        }
        db.writableDatabase.execSQL("DELETE FROM books")
        val titles =
            listOf(
                "A Small Observatory",
                "Birds of the North Atlantic",
                "Cloud Atlas of a Quiet Island",
                "Days at the Lighthouse",
                "Early Summer",
                "Frost",
                "Green Tea",
                "Home",
                "In Water",
                "Journey",
                "Kites",
                "Light",
            )
        titles.forEachIndexed(::book)
        activity =
            Robolectric.buildActivity(LibraryActivity::class.java)
                .setup()
                .windowFocusChanged(true)
                .get()
        waitUntil { views().any { it.contentDescription == "About A Small Observatory" } }
    }

    @Before
    fun setup() {
        PanelClean.reset()
        PanelClean.sink = { _, _, _ -> }
        ctx.getSharedPreferences("reader", 0).edit().clear().commit()
    }

    @After
    fun stop() {
        if (::activity.isInitialized) activity.library.close()
        Design.setDark(false)
        PanelClean.sink = null
    }

    private fun shot(s: String) {
        val v = root
        if (s != "about") {
            assertEquals(1, text("Covers")!!.lineCount)
            for (control in
                listOf(
                    text("Library")!!,
                    text("Table")!!,
                    text("Covers")!!,
                    views().first { it.contentDescription == "Settings" },
                )) {
                val box = Rect()
                assertTrue("Visible control $control", control.getGlobalVisibleRect(box))
                assertEquals(control.width, box.width())
                assertTrue(box.width() > 0)
            }
        }
        val width = v.width
        val height = v.height
        assertTrue(width > 0 && height > 0)
        Shots.save(v, "v2-$s", width, height, Design.PAPER)
    }

    private fun info() = views().first { it.contentDescription == "About A Small Observatory" }

    @Test
    fun v2LeavesNavigationAndSettingsToTheSystem() {
        PanelClean.sink = { _, _, q ->
            assertFalse("Unexpected second panel request: $q", PanelClean.needsDirectUpdate(q))
        }
        start()
        fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        settle()
        info().performClick()
        waitUntil { text("Reviews") != null }
        assertTrue(activity.library.back())
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_DOWN))
        waitUntil { text("A Small Observatory") == null }
        settle()
        text("Table")!!.performClick()
        waitUntil { text("Format") != null }
        settle()
        val settings =
            Robolectric.buildActivity(SettingsActivity::class.java)
                .setup()
                .windowFocusChanged(true)
                .get()
        PanelClean.screenChanged(settings)
        settle()
        PanelClean.popupGone(settings)
        settle()
        PanelClean.keyboardGone(settings)
        settle()
    }

    @Test
    fun aboutTracksTheFingerWithoutPagingOnReleaseAndKeepsPageKeys() {
        start()
        db.writableDatabase.execSQL(
            "UPDATE library_meta SET synopsis=?",
            arrayOf("An observer records a season of change along the coastline. ".repeat(100)),
        )
        info().performClick()
        waitUntil { text("Reviews") != null && activity.library.pageArea.height > 0 }
        val scroll = activity.library.pageArea as ScrollView
        waitUntil { scroll.canScrollVertically(1) }
        val step = scroll.height / 16
        val down = android.os.SystemClock.uptimeMillis()
        fun touch(action: Int, index: Int) {
            val event = MotionEvent.obtain(
                down, down + index * 12L, action, scroll.width * 0.45f,
                scroll.height * 0.82f - index * step, 0,
            )
            try {
                scroll.dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
        }
        touch(MotionEvent.ACTION_DOWN, 0)
        touch(MotionEvent.ACTION_MOVE, 1)
        touch(MotionEvent.ACTION_MOVE, 2)
        val first = scroll.scrollY
        assertTrue("Content must move before release", first > 0)
        touch(MotionEvent.ACTION_MOVE, 3)
        touch(MotionEvent.ACTION_MOVE, 4)
        val held = scroll.scrollY
        assertTrue(held > first)
        touch(MotionEvent.ACTION_UP, 5)
        assertEquals("Lifting must not snap to the next page", held, scroll.scrollY)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        val from = scroll.scrollY
        assertTrue("A short swipe must keep context", from < scroll.height * 0.6f)
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_DOWN))
        assertEquals(from + scroll.height - scroll.height / 10, scroll.scrollY)
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_UP))
        assertEquals(from, scroll.scrollY)
        assertTrue(activity.library.back())
    }

    @Test
    fun readingAndAboutAreSeparateAndTableStaysTextOnly() {
        start()
        waitUntil { info().height > 0 }
        shot("covers")
        assertNotNull(text("New"))
        assertNotNull(text("37%"))
        assertNotNull(text("Read"))
        assertEquals(6, views().count { it.contentDescription?.startsWith("About ") == true })
        val book = db.bookByUri("content://fixtures/0")!!
        info().performClick()
        waitUntil { text("Reviews") != null }
        shot("about")
        for (action in listOf("Import review", "Write a review", "Edit review")) {
            assertNull(text(action))
        }
        assertNotNull(text("A quiet record of the sea."))
        assertNull(shadowOf(activity).nextStartedActivity)
        assertEquals(book.opened, db.book(book.id)!!.opened)
        assertTrue(activity.library.back())
        text("Table")!!.performClick()
        waitUntil { text("Format") != null }
        shot("table")
        val decodes = CoverCache.decodes
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_DOWN))
        waitUntil { text("A Small Observatory") == null }
        assertEquals(decodes, CoverCache.decodes)
        text("‹  Previous")!!.performClick()
        waitUntil { text("A Small Observatory") != null }
        val row = root.findViewWithTag<View>("b${book.id}")
        row.performClick()
        assertEquals(
            ReaderActivity::class.java.name,
            shadowOf(activity).nextStartedActivity?.component?.className,
        )
    }

    @Test
    fun tappingTheRightRibbonReadsAndTheStatusSettingCanHideIt() {
        start()
        waitUntil { text("37%")?.width ?: 0 > 0 }
        val badge = text("37%")!!
        val jacket = badge.parent as View
        assertTrue(badge.right > jacket.width / 2)
        val box = Rect()
        assertTrue(badge.getGlobalVisibleRect(box))
        val now = android.os.SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event =
                MotionEvent.obtain(now, now, action, box.exactCenterX(), box.exactCenterY(), 0)
            activity.dispatchTouchEvent(event)
            event.recycle()
        }
        waitUntil { shadowOf(activity).peekNextStartedActivity() != null }
        assertEquals(
            ReaderActivity::class.java.name,
            shadowOf(activity).nextStartedActivity.component?.className,
        )
        assertNull(shadowOf(activity).nextStartedActivity)
        Prefs(ctx).coverStatus = false
        activity.library.refresh(null)
        waitUntil { text("37%") == null }
        assertNull(text("New"))
        assertNull(text("Read"))
        assertNotNull(text("Birds of the North Atlantic"))
    }

    @Test
    fun recentFollowsActivityFromPageTwoButKeepsPlaceAfterAbout() {
        val prefs = Prefs(ctx)
        prefs.libraryState = """{"sort":"-opened,-added","anchor":"b1"}"""
        db.writableDatabase.execSQL("DELETE FROM books")
        repeat(13) { book(it, "Volume $it") }
        db.writableDatabase.execSQL("UPDATE books SET added=id, opened=0")
        activity =
            Robolectric.buildActivity(LibraryActivity::class.java)
                .setup()
                .windowFocusChanged(true)
                .get()
        val trial = activity.library
        waitUntil { text("Volume 12") != null }
        assertNotNull(text("Recent ↓"))
        text("Next  ›")!!.performClick()
        waitUntil { text("Volume 6") != null }
        views().first { it.contentDescription == "About Volume 6" }.performClick()
        waitUntil { text("Reviews") != null }
        assertTrue(trial.back())
        waitUntil { text("Volume 6") != null }
        assertNull(text("Volume 12"))
        book(13, "Latest import")
        trial.refresh(null)
        waitUntil { text("Latest import") != null }
        assertEquals("Latest import", trial.results.first().item.title)
        text("Next  ›")!!.performClick()
        waitUntil { text("Latest import") == null }
        val earlier = db.bookByUri("content://fixtures/0")!!
        db.recordOpen(earlier.id)
        trial.refresh(null)
        waitUntil {
            text("Latest import") != null && trial.results.first().item.title == "Volume 0"
        }
        text("Table")!!.performClick()
        waitUntil { text("Title") != null }
        assertEquals("Volume 0", trial.results.first().item.title)
        text("Title")!!.performClick()
        waitUntil { trial.results.first().item.title == "Latest import" }
        db.recordOpen(earlier.id)
        trial.refresh(null)
        waitUntil { text("Title ↑") != null }
        assertEquals("Latest import", trial.results.first().item.title)
    }

    @Test
    fun tableRowsStayVisibleWhenTheKeyboardCloses() {
        start()
        text("Table")!!.performClick()
        waitUntil { text("Format") != null }
        val field = views().filterIsInstance<EditText>().single()
        field.requestFocus()
        fun keyboard(px: Int) {
            val insets =
                WindowInsets.Builder()
                    .setInsets(WindowInsets.Type.ime(), android.graphics.Insets.of(0, 0, 0, px))
                    .build()
            root.dispatchApplyWindowInsets(insets)
        }
        keyboard(720)
        field.setText("author:Iris")
        waitUntil { text("6 matches") != null }
        text("Show results")!!.performClick()
        keyboard(0)
        waitUntil {
            text("Format") != null &&
                text("A Small Observatory")?.getGlobalVisibleRect(Rect()) == true &&
                activity.library.results.size == 6
        }
        assertTrue(views().any { it.contentDescription == "Next page" && it.height > 0 })
    }

    @Test
    fun unclassifiedBookHasNoReviewWarningOrSetupPrompt() {
        Prefs(ctx).readerChoice = "KOReader"
        start()
        val id = db.bookByUri("content://fixtures/0")!!.id
        LibraryMetadata(db).put(id, "EPUB", Metadata(synopsis = "A sample synopsis."))
        activity.library.refresh(null)
        waitUntil { activity.library.results.firstOrNull()?.selected?.isEmpty() == true }
        text("Categories")!!.performClick()
        val filters = ShadowAlertDialog.getLatestAlertDialog()
        assertNull(text("Needs review", filters.window!!.decorView))
        filters.dismiss()
        info().performClick()
        waitUntil { text("A sample synopsis.") != null }
        assertFalse(views().filterIsInstance<TextView>().any {
            "Local" in it.text.lines() || "Needs review" in it.text || "Connect KOReader" in it.text
        })
        text("Add category")!!.performClick()
        val editor = ShadowAlertDialog.getLatestAlertDialog()
        assertNull(text("Automatic · Needs review", editor.window!!.decorView))
        text("History", editor.window!!.decorView)!!.performClick()
        editor.getButton(-1).performClick()
        waitUntil { text("Edit category") != null && text("History") != null }
    }

    @Test
    fun categoriesApplyOnceAndClearKeepsTheQuery() {
        start()
        val input = views().filterIsInstance<EditText>().single()
        input.setText("format:=EPUB")
        waitUntil { text("Categories") != null }
        text("Categories")!!.performClick()
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        fun select(name: String) {
            val view = text(name, dialog.window!!.decorView)!!
            (view.parent as View).performClick()
        }
        select("Unread")
        select("Science & Nature")
        assertEquals(12, activity.library.results.size)
        assertEquals("Show 2 books", dialog.getButton(-1).text.toString())
        dialog.getButton(-1).performClick()
        waitUntil { activity.library.results.size == 2 }
        views().first { it.contentDescription == "Clear categories" }.performClick()
        waitUntil { activity.library.results.size == 12 }
        assertEquals("format:=EPUB", input.text.toString())
        input.setText("coastline")
        waitUntil { text("No matching books") != null }
        input.setText("author:\"Iris Bell\"")
        waitUntil { activity.library.results.size == 6 }
        input.setText("unknown:query")
        assertEquals(6, activity.library.results.size)
    }

    @Test
    @Config(qualifiers = "w790dp-h595dp-land-340dpi")
    fun landscape() {
        start(true)
        shot("landscape")
        assertEquals(4, views().count { it.contentDescription?.startsWith("About ") == true })
        text("Table")!!.performClick()
        waitUntil { text("Format") != null }
        shot("landscape-table")
    }

    @Test
    @Config(qualifiers = "w595dp-h790dp-340dpi", fontScale = 1.35f)
    fun biggerTypeAndDarkPalette() {
        start(true)
        shot("large")
        assertTrue(views().count { it.contentDescription?.startsWith("About ") == true } in 2..4)
        text("Table")!!.performClick()
        waitUntil { text("Status") != null }
        shot("large-table")
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xhdpi")
    fun narrow() {
        start()
        shot("narrow")
        val book = db.bookByUri("content://fixtures/0")!!
        root.findViewWithTag<View>("b${book.id}").performClick()
        assertEquals(
            ReaderActivity::class.java.name,
            shadowOf(activity).nextStartedActivity?.component?.className,
        )
        text("Table")!!.performClick()
        waitUntil { text("Status") != null }
        shot("narrow-table")
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xhdpi", fontScale = 1.3f)
    fun largeStatusFitsOnNarrowScreens() {
        start()
        text("Table")!!.performClick()
        waitUntil { (text("Unread")?.width ?: 0) > 0 }
        assertEquals(1, text("Unread")!!.lineCount)
        assertEquals(0, text("Unread")!!.layout.getEllipsisCount(0))
        assertTrue(views().filterIsInstance<EditText>().any { it.hint == "Search" })
    }

    @Test
    fun selectAcrossPagesAndFilterWithoutLosingSelection() {
        start()
        text("Select")!!.performClick()
        waitUntil { text("Edit (0)") != null }
        fun toggle(i: Int) {
            val id = db.bookByUri("content://fixtures/$i")!!.id
            root.findViewWithTag<View>("b$id").performClick()
        }
        toggle(0)
        waitUntil { text("Edit (1)") != null }
        text("Next  ›")!!.performClick()
        waitUntil { text("Green Tea") != null }
        toggle(6)
        waitUntil { text("Edit (2)") != null }
        val field = views().filterIsInstance<EditText>().single()
        field.setText("Frost")
        waitUntil { activity.library.results.size == 1 }
        assertNotNull(text("Edit (2)"))
        assertNull(shadowOf(activity).nextStartedActivity)
        assertTrue(activity.library.back())
        waitUntil { text("Select") != null }
        assertEquals("Frost", field.text.toString())
    }

    @Test
    fun importReceiptScopeRestoresSearchOnBack() {
        start()
        val field = views().filterIsInstance<EditText>().single()
        field.setText("Frost")
        waitUntil { activity.library.results.size == 1 }
        val id = db.bookByUri("content://fixtures/0")!!.id
        activity.library.showAdded(listOf(id))
        waitUntil { text("A Small Observatory") != null && text("Added this time   ×") != null }
        assertTrue(activity.library.back())
        waitUntil { activity.library.results.singleOrNull()?.item?.title == "Frost" }
        assertEquals("Frost", field.text.toString())
    }

    @Test
    @Config(qualifiers = "w595dp-h790dp-340dpi", fontScale = 1.35f)
    fun aboutLargeTypeControls() {
        start(true)
        waitUntil { info().height > 0 }
        info().performClick()
        waitUntil { (text("Reviews")?.height ?: 0) > 0 }
        val min = (48 * activity.resources.displayMetrics.density).toInt()
        val small =
            views()
                .filter {
                    it.isShown &&
                        it.isClickable &&
                        it.isEnabled &&
                        (it.height < min || it.width < min)
                }
                .map {
                    "${(it as? android.widget.TextView)?.text ?: it.contentDescription} (${it.width}x${it.height})"
                }
        assertTrue(small.toString(), small.isEmpty())
    }

    @Test
    fun oneTapRatingAndClearKeepAboutOpen() {
        start()
        info().performClick()
        waitUntil { text("My rating") != null }
        val id = db.bookByUri("content://fixtures/0")!!.id
        fun choose(n: Int) {
            views().single { it.contentDescription == "$n of 5 stars" }.performClick()
            waitUntil { LibraryMetadata(db).snapshot()[id]?.rating == n }
            shadowOf(Looper.getMainLooper()).idle()
        }
        choose(4)
        choose(1)
        choose(5)
        text("Clear")!!.performClick()
        waitUntil { LibraryMetadata(db).snapshot()[id]?.rating == 0 }
        assertNotNull(text("Reviews"))
        assertEquals(0L, db.book(id)!!.opened)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun ratingRowReflowsAfterSplitScreenResize() {
        start()
        info().performClick()
        waitUntil { text("My rating") != null }
        val title = text("My rating")!!
        val row = title.parent as ViewGroup
        val clear = text("Clear", row)!!
        val stars = views(row).filterIsInstance<android.widget.RadioButton>()
        assertEquals(5, stars.size)
        val density = activity.resources.displayMetrics.density
        for (width in listOf(550, 310, 560)) {
            val actual = (width * density).toInt()
            row.measure(
                View.MeasureSpec.makeMeasureSpec(actual, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            row.layout(0, 0, actual, row.measuredHeight)
            val group = stars.first().parent as ViewGroup
            assertTrue(group.left >= 0 && group.right <= actual)
            assertTrue(clear.left >= title.right)
            if (width == 310) assertTrue(group.top >= clear.bottom)
            else assertTrue(group.right <= clear.left)
        }
    }
}
