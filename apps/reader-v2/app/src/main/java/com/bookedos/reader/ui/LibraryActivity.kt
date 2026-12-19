// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import com.bookedos.reader.data.Db
import com.bookedos.reader.data.Grants
import com.bookedos.reader.data.Importer
import com.bookedos.reader.data.Prefs
import com.bookedos.reader.data.ReadingTime
import com.bookedos.reader.epd.UpdateQuality
import com.bookedos.reader.plugin.ReaderPlugin
import com.bookedos.reader.plugin.libby.Covers
import com.bookedos.reader.plugin.libby.LibbyPlugin
import com.bookedos.reader.plugin.libby.LibbyStore
import com.bookedos.reader.plugin.libby.LibbyTab
import java.io.File

/**
 * The shelf: every book there is to read here, and the ones on hold, whatever brought them (2026-09-24: "There is
 * no more tabs. All it shows is books borrowed, downloaded, or on hold"). A file added from this reader, a book from a web
 * catalog, a Libby loan (downloaded, or read in Libby's reader) and a Libby hold are one list, each saying where it came
 * from; a filter narrows it to one source. A search field filters it as you type, with Add books beside it, which opens
 * the ways in (Local, Libby, Web Catalog). Three views: a list (a small cover to each row), a grid (large covers with
 * their details) and compact (text only). Collections are a row of chips; sort sits on the Library heading, next to the
 * count, and the source filter at its end.
 *
 * Everything slow (copying, opening for metadata, rendering a cover) runs on one worker thread and reports back per file;
 * the shelf refreshes once at the end. The imports belong to the app ([ShelfImports]), not to one shelf. Covers come from
 * [CoverCache], decoded once at the size they are shown at. Libby's loans and holds come from Libby's last shelf, kept
 * on this reader, and are brought up to date quietly once it is five minutes old; what they do (Read, Renew, Return,
 * Borrow, Cancel hold) is Libby's ([LibbyTab], which this never draws).
 *
 * The panel: a change that swaps what the shelf shows for something else (the view, the source, the order, a collection)
 * is cleaned once; a change within it (a search narrowing, a Libby answer, an import's books) is a partial, asked for by
 * the shelf (PanelClean.changed).
 */
class LibraryActivity : Activity() {

    private lateinit var db: Db
    private lateinit var prefs: Prefs
    private lateinit var importer: Importer
    private lateinit var body: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var searchField: EditText
    private lateinit var statusLine: android.widget.TextView
    /** The progress line and the rule over it, at the foot of the screen; gone while there is nothing to say. */
    private lateinit var foot: LinearLayout
    /** Where the view button sits in the header: its icon is the view in force. */
    private lateinit var viewSlot: FrameLayout
    private var collection: Long = -1
    private var query = ""
    /** The palette this screen was built in: Settings (or the reading screen's Text panel) can change it underneath. */
    private var builtDark = false
    /** Everything on the shelf, in the order in force, before the search: a keystroke filters these, no query. */
    private var shelfItems: List<ShelfItem> = emptyList()
    /** Libby's holds, in Libby's order: the section under the books. */
    private var shelfHolds: List<ShelfItem> = emptyList()
    private var shelfCols: List<Db.Collection> = emptyList()
    /** How many of each source there are, for the filter's menu. */
    private var counts: Map<Source, Int> = emptyMap()
    /** What the shelf shows: whether a search is in force, and which items in which order. The same key draws nothing. */
    private var drawnKey: Pair<Boolean, List<String>>? = null
    /** Times the body has been built, for the tests. */
    internal var renders = 0
        private set
    /** A menu of the shelf's while it is open (sort, view, source): closed with the screen, so its close callback always runs. */
    private var sortPop: android.widget.PopupWindow? = null

    /** Libby, while it is switched on and linked: what its loans and holds do, and its quiet refresh. Never drawn here. */
    private var libby: LibbyTab? = null
    private var libbyHost: LibbyHost? = null
    /** Libby's progress line ("Downloading, 40%"), while it has one. */
    private var libbyProgress: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        com.bookedos.reader.plugin.libby.LibbyDownloadActivity.watchers.add(downloadSeen)
        super.onCreate(savedInstanceState)
        builtDark = Prefs(this).darkMode
        Design.setDark(builtDark)
        db = Db.of(this); prefs = Prefs(this); importer = Importer(this, db)
        collection = savedInstanceState?.getLong(KEY_COLLECTION, -1L) ?: -1L
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Design.PAPER) }
        Eink.insetForStatusBar(root)

        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(Design.dp(context, 20f), Design.dp(context, 18f), Design.dp(context, 10f), 0) }
        head.addView(Design.wordmark(this, 25f).apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
        viewSlot = FrameLayout(this).apply { layoutParams = LinearLayout.LayoutParams(Design.dp(context, Design.TAP_DP), Design.dp(context, Design.TAP_DP)) }
        head.addView(viewSlot)
        head.addView(Design.IconButton(this, Design.Icon.SETTINGS, 22f, Design.TAP_DP, Design.TAP_DP, Design.lightWeight(22f)).apply { contentDescription = "Settings"; setOnClickListener { startActivity(Intent(this@LibraryActivity, SettingsActivity::class.java)) } })
        root.addView(head)
        viewButton()

        // the search field, about four fifths of the width, and Add books beside it (2026-09-24)
        val searchRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val search = Design.field(this, "Search your books", Design.Icon.SEARCH).apply { layoutParams = LinearLayout.LayoutParams(0, Design.dp(context, 48f), 1f) }
        searchField = Design.fieldEdit(search).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            // the shelf filters as you type; the search key only puts the keyboard away
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { searched(s?.toString()?.trim() ?: "") }
            })
            setOnEditorActionListener { v, _, event ->
                if (event != null && event.action != android.view.KeyEvent.ACTION_DOWN) return@setOnEditorActionListener true
                (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0)
                true
            }
        }
        searchRow.addView(search)
        searchRow.addView(Design.pillButton(this, "Add books", Design.Icon.ADD, true) { addBooks() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Design.dp(context, 48f)).apply { leftMargin = Design.dp(context, 10f) }
            setPadding(Design.dp(context, 14f), 0, Design.dp(context, 16f), 0)
            contentDescription = "Add books"
        })
        root.addView(searchRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(Design.dp(this@LibraryActivity, 20f), Design.dp(this@LibraryActivity, 14f), Design.dp(this@LibraryActivity, 20f), 0)
        })

        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll = InkScroll(this).apply { addView(body); layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f); isVerticalScrollBarEnabled = false }
        root.addView(scroll)

        // no bar at the foot any more (Add books is beside the search, the folder and the catalogs are in it): only the
        // progress line, when there is one
        foot = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        foot.addView(Design.hairline(this))
        statusLine = Design.text(this, "", 12.5f, 400, Design.INK).apply { setPadding(Design.dp(context, 20f), Design.dp(context, 8f), Design.dp(context, 20f), Design.dp(context, 12f)) }
        foot.addView(statusLine)
        root.addView(foot)
        setContentView(root)
        // an import running as this shelf is built (the last one was built again for Dark App) shows its line here
        ShelfImports.attach(this)
        showImportLine()

        Thread {
            importer.sweep()
            // the covers from before they were cut to their pictures: once, then the shelf redraws with them
            if (importer.trimOldCovers()) runOnUiThread { if (!isDestroyed) { refresh(); redrawn() } }
        }.start()
        // a file opened from elsewhere (a file manager, a download); not again when the screen is rebuilt (a palette
        // change, a rotation), which would add it, or open it, a second time
        if (savedInstanceState == null && intent?.action == Intent.ACTION_VIEW) intent.data?.let { ShelfImports.addFiles(this, listOf(it), openWhenDone = true) }
        // Files dropped into files/inbox are imported on launch, one log line each: the lab scripts' way in. Only the app
        // itself and root can write there (it is the app's private storage), so it needs no switch: with nothing in
        // the folder this does nothing. It used to be tied to debuggable builds, which the device no longer runs.
        ShelfImports.addInbox(this)
    }

    override fun onResume() {
        super.onResume()
        // Dark App switched in Settings (or Dark picked in the reading screen's Text panel) while this screen waited
        // underneath: redrawing the body alone left the header, the search field and the foot in the old palette, and
        // the titles in the new ink on the old paper (white on white). The screen is built again, whole.
        if (prefs.darkMode != builtDark) { recreate(); return }
        resumedAt = android.os.SystemClock.uptimeMillis()
        coversClean()
        ShelfImports.attach(this)                  // the shelf in front: an import's result is said here
        libbyNow()
        refresh()
        libby?.resumed()
        // the app has just been opened (not a return from one of its own screens): what is done once each time
        if (AppOpens.take(OPENED)) opened()
    }

    /**
     * The app was opened (ui/AppOpens.kt), and this is the shelf's first time in front since (2026-09-24: "auto
     * refresh on opening the app"): the folders it checks are looked through for new books, quietly. (Libby asks for
     * itself as the shelf comes to the front, while its switch is on: LibbyTab.resumed.)
     */
    private fun opened() = ShelfImports.checkFolders(this)

    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); outState.putLong(KEY_COLLECTION, collection) }

    /** A Libby download's progress or its end, from the reader running it unseen: the shelf drawn again (its line). */
    private val downloadSeen: () -> Unit = { runOnUiThread { if (!isDestroyed) refresh() } }
    override fun onDestroy() { com.bookedos.reader.plugin.libby.LibbyDownloadActivity.watchers.remove(downloadSeen); sortPop?.dismiss(); sortPop = null; libbyHost?.live = false; libby?.close(); ShelfImports.detach(this); super.onDestroy() }

    // ------------------------------------------------------------------ Libby

    /**
     * Libby on the shelf while it is switched on (Settings, "Show Libby on the shelf") and linked: made when it becomes so,
     * let go when it no longer is (switched off, unlinked). Made, and each time the shelf is in front again, it brings its
     * shelf up to date once it is five minutes old, while "Refresh when the app opens" is on.
     */
    private fun libbyNow() {
        val want = LibbyPlugin.isEnabled(this) && LibbyStore(this).linked
        if (want && libby == null) { val h = LibbyHost(); libbyHost = h; libby = LibbyTab(h, onShelf = true) }
        else if (!want && libby != null) { libbyHost?.live = false; libby?.close(); libby = null; libbyHost = null; libbyProgress = null; showLine() }
    }

    /**
     * What Libby may ask of the shelf. Its answers redraw the shelf in place (a loan returned, a hold borrowed): a partial,
     * asked for by the shelf. A job still finishing once the shelf has gone draws nothing.
     */
    private inner class LibbyHost : ReaderPlugin.Host {
        var live = true
        override val activity: Activity get() = this@LibraryActivity
        override fun redraw() { if (live) { refresh(); redrawn() } }
        override fun openBook(id: Long) = ReaderActivity.open(this@LibraryActivity, id)
        override fun status(text: String?) { if (live) { libbyProgress = text; showLine() } }
    }

    // ------------------------------------------------------------------ the panel

    /**
     * The part of the shelf that changes, on the screen: from the search row to the foot of the screen, the whole width,
     * cut to just under nine tenths of the panel's height, so the daemon paints it as a partial, never a flash
     * (EpdBridgeBackend.wouldFlash). Null before the shelf has been laid out.
     */
    private fun shelfArea(): android.graphics.Rect? {
        val box = searchField.parent?.parent as? View ?: return null
        if (!box.isLaidOut) return null
        val top = IntArray(2).also { box.getLocationOnScreen(it) }[1]
        val h = window.decorView.height
        return android.graphics.Rect(0, top, window.decorView.width, minOf(h, top + h * 9 / 10 - 1))
    }

    /**
     * The shelf has been drawn again in place (a Libby answer, a search that changed which books show, an import's
     * books): a partial of it, asked for by the shelf itself. The app owns its refresh; the daemon's settle misses a lone
     * frame after a still moment (PanelClean.changed).
     */
    private fun redrawn() {
        // dark pages, within a few seconds of the shelf coming back (Libby's check answering): the whole screen in one
        // update with its clean, as the return itself was; a partial there left the covers' greys behind
        if (com.bookedos.reader.epd.EpdBridgeBackend.darkPages && android.os.SystemClock.uptimeMillis() - resumedAt < RETURN_REDRAW_MS) PanelClean.repainted(this)
        else PanelClean.changed(this, UpdateQuality.TEXT, shelfArea()) { shelfArea() }
    }
    /**
     * Dark pages: once the shelf's own clean has ended on the dark table (opened or back from a book, about 2.2 s), a deep
     * clean of each row of covers on the screen, one row after another so the daemon does not join them into one box
     * with the titles in it (PanelClean.picturesClean). Rows are looked for again at each step: a shelf scrolled or left
     * meanwhile gets nothing more.
     */
    private fun coversClean() {
        main.removeCallbacks(coversStep)
        if (!com.bookedos.reader.epd.EpdBridgeBackend.darkPages) return
        coversRow = 0; coversSeen = null
        // back from a book the shelf's clean is one dark update 0.45 s after Back; opened, the daemon's full pass and the
        // dark update come first (about 2 s)
        main.postDelayed(coversStep, if (ScreenCleans.backFromReading) COVERS_AFTER_BOOK_MS else COVERS_CLEAN_MS)
    }
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    override fun onPause() { main.removeCallbacks(coversStep); super.onPause() }
    private var coversRow = 0
    private var coversSeen: List<android.graphics.Rect>? = null
    private val coversStep: Runnable = Runnable {
        if (isDestroyed || isFinishing) return@Runnable
        val rows = coverRows()
        if (coversSeen != null && rows != coversSeen) return@Runnable   // scrolled since the first row
        coversSeen = rows
        val r = rows.getOrNull(coversRow) ?: return@Runnable
        PanelClean.picturesClean(this, r)
        coversRow++
        if (coversRow < rows.size) main.postDelayed(coversStep, COVERS_ROW_MS)
    }

    /** The covers on the screen, one box per row (the covers of a row and the black between them), top to bottom. */
    private fun coverRows(): List<android.graphics.Rect> {
        val h = window.decorView.height; val w = window.decorView.width
        if (h <= 0) return emptyList()
        val boxes = mutableListOf<android.graphics.Rect>(); val loc = IntArray(2)
        fun walk(v: View) {
            if (!v.isShown) return
            if (v is BookShape) {
                v.getLocationOnScreen(loc)
                val r = android.graphics.Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
                if (r.intersect(0, 0, w, h) && r.width() > 0 && r.height() > 0) boxes += r
                return
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(window.decorView)
        val rows = mutableListOf<android.graphics.Rect>()
        for (b in boxes.sortedBy { it.top }) {
            val row = rows.lastOrNull()
            if (row != null && kotlin.math.abs(row.top - b.top) < Design.dp(this, 8f)) row.union(b) else rows += android.graphics.Rect(b)
        }
        return rows
    }

    /** When the shelf last came to the front (uptime). */
    private var resumedAt = 0L

    /**
     * Everything on the shelf has been swapped for something else (the view, the source, another collection): one clean
     * of the screen, then a partial of the shelf if the new frame came late. A partial drives only the pixels that
     * changed, and the covers' greys stayed under the rows that replaced them (2026-09-24, on ghosting).
     */
    private fun swapped() = PanelClean.changed(this, UpdateQuality.CLEAN) { shelfArea() }

    /** The progress line at the foot came, went or changed (an import's count, a download's percentage): a partial of the foot. */
    private fun lineChanged() {
        val h = window.decorView.height
        if (h <= 0) return
        PanelClean.changed(this, UpdateQuality.TEXT, android.graphics.Rect(0, h - Design.dp(this, LINE_BAND_DP), window.decorView.width, h))
    }

    /**
     * The line at the foot: the import running, which owns it until it has finished; else Libby's progress, or what Libby
     * last said (a job under way, a failure); gone when there is nothing.
     */
    private fun showLine() {
        val text = ShelfImports.line ?: libbyProgress ?: libby?.line
        val was = statusLine.text.toString() to foot.visibility
        statusLine.text = text ?: ""; foot.visibility = if (text == null) View.GONE else View.VISIBLE
        // Libby's words ("... tap this line"): a tap asks Libby again, as its screen's Refresh does
        val libbys = ShelfImports.line == null && libbyProgress == null && text != null
        foot.setOnClickListener(if (libbys) View.OnClickListener { libby?.refreshNow() } else null)
        foot.isClickable = libbys
        if (was != (statusLine.text.toString() to foot.visibility)) lineChanged()
    }

    // ------------------------------------------------------------------ shelf

    /** The shelf read again and drawn: the books, Libby's loans and holds, the collections, the order in force. */
    private fun refresh() {
        body.removeAllViews()
        shelfCols = collections()
        val books = if (collection >= 0) db.booksIn(collection) else db.books()
        val libbyEnds = db.pluginBooks(LibbyPlugin.id).associate { (b, ends) -> b.id to ends }
        val libbyShelf = if (collection < 0) libby?.current() else null
        val downloaded = if (libbyShelf == null) emptySet() else libbyEnds.keys.mapNotNullTo(HashSet()) { db.pluginRef(it) }
        val store = if (libbyShelf == null) null else LibbyStore(this)
        val all = ShelfList.items(books, libbyEnds, libbyShelf?.loans.orEmpty(), downloaded, { store?.openedAt(it) ?: 0L }, { store?.readPercent(it) ?: -1 }, { id -> offlineState(store?.offline(id), com.bookedos.reader.plugin.libby.LibbyDownloadActivity.progress[id]) })
        val holds = libbyShelf?.holds.orEmpty().map { ShelfItem.LibbyHold(it) }
        // the books, as the heading counts them (a hold is not one yet)
        counts = all.groupingBy { it.source }.eachCount()
        val source = Source.byKey(prefs.shelfSource)
        shelfItems = ShelfList.sorted(all.filter { source == null || it.source == source }, prefs.librarySort)
        shelfHolds = holds.filter { source == null || it.source == source }
        drawShelf()
        showLine()
    }

    /**
     * The search field has changed. The shelf still filters as you type, but it is built again only when a letter changes
     * which books show: typing "life of pi" rebuilt every row and every cover ten times for the one book that showed
     * throughout; now it is drawn when the first letter narrows the shelf, and not again.
     */
    private fun searched(q: String) {
        if (q == query) return
        query = q
        if ((query.isEmpty() to (matching(shelfItems) + matching(shelfHolds)).map { it.key }) == drawnKey) return
        body.removeAllViews(); drawShelf(); redrawn()
    }

    private fun matching(items: List<ShelfItem>) = ShelfList.matching(items, query)

    /** The body, from what the shelf last read ([refresh]) and the search in force. */
    private fun drawShelf() {
        renders++
        val cols = shelfCols
        val items = matching(shelfItems); val holds = matching(shelfHolds)
        drawnKey = query.isEmpty() to (items + holds).map { it.key }
        if (cols.isNotEmpty() || collection >= 0) body.addView(chipRow(cols))
        val source = Source.byKey(prefs.shelfSource)
        val collectionName = if (collection >= 0) cols.firstOrNull { it.id == collection }?.name ?: "Collection" else null
        if (items.isEmpty() && holds.isEmpty()) {
            body.addView(libraryHeading(collectionName ?: heading(source, 0)))
            body.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(Design.dp(context, 40f), Design.dp(context, 64f), Design.dp(context, 40f), 0)
                addView(Design.IconButton(context, Design.Icon.BOOK, 40f, 56f, 56f).apply { isClickable = false; isEnabled = false })
                val (what, how) = when {
                    query.isNotEmpty() -> "Nothing matches" to null
                    // the filter hides a collection's books as well: said as such, not as an empty collection
                    source != null -> "No books from ${source.label}" + (if (collection >= 0) " in this collection" else "") to "Tap the filter to show every source."
                    collection >= 0 -> "Nothing in this collection yet" to "Long-press a book to put it in a collection."
                    else -> "No books yet" to "Tap Add books to add your own files, borrow from Libby or get free books from a web catalog."
                }
                addView(Design.text(context, what, 17f, 500).apply { setPadding(0, Design.dp(context, 16f), 0, Design.dp(context, 6f)); gravity = Gravity.CENTER })
                if (how != null) addView(Design.text(context, how, 13.5f, 400, Design.INK).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.3f) })
            })
            return
        }
        // no Continue card (2026-10-20): the Last read sort puts the current book first
        body.addView(libraryHeading(collectionName ?: heading(source, items.size)))
        addItems(items)
        if (holds.isNotEmpty()) {
            body.addView(Design.sectionLabel(this, "On hold  ·  ${holds.size}"))
            addItems(holds)
        }
        body.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(1, Design.dp(context, 24f)) })
    }

    /** "Library  ·  12 books", or with a source chosen, "Libby  ·  3 books". */
    private fun heading(source: Source?, n: Int) = "${source?.label ?: "Library"}  ·  $n book${if (n == 1) "" else "s"}"

    /** [items] in the view in force: rows, covers two to a row, or lines of text. */
    private fun addItems(items: List<ShelfItem>) {
        when (prefs.libraryView) {
            "grid" -> {
                val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(Design.dp(context, 20f), Design.dp(context, 4f), Design.dp(context, 20f), Design.dp(context, 4f)) }
                items.chunked(GRID_COLUMNS).forEach { pair ->
                    val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = Design.dp(context, 22f) } }
                    for (i in 0 until GRID_COLUMNS) {
                        val it = pair.getOrNull(i)
                        val cell = if (it != null) gridCell(it) else View(this)
                        cell.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (i > 0) leftMargin = Design.dp(this@LibraryActivity, GRID_GAP_DP) }
                        row.addView(cell)
                    }
                    grid.addView(row)
                }
                body.addView(grid)
            }
            "compact" -> items.forEach { body.addView(compactRow(it)) }
            else -> items.forEach { body.addView(listRow(it)) }
        }
    }

    private fun collections() = db.collections()

    private fun chipRow(cols: List<Db.Collection>): View = android.widget.HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; setPadding(Design.dp(context, 20f), Design.dp(context, 14f), Design.dp(context, 20f), 0) }
        fun chip(label: String, on: Boolean, f: () -> Unit, long: (() -> Unit)? = null) = row.addView(Design.text(context, label, 14f, 500, if (on) Design.PAPER else Design.INK).apply {
            background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = Design.dpf(context, Design.SMALL_RADIUS_DP); setColor(if (on) Design.INK else Design.PAPER); setStroke(Design.dp(context, 2f), Design.INK) }
            setPadding(Design.dp(context, 16f), Design.dp(context, 8f), Design.dp(context, 16f), Design.dp(context, 8f))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = Design.dp(context, 8f) }
            isClickable = true; setOnClickListener { f() }; if (long != null) setOnLongClickListener { long(); true }
        })
        chip("All", collection < 0, { if (collection >= 0) { collection = -1; scrollTop(); refresh(); swapped() } })
        for (c in cols) chip("${c.name} (${c.count})", collection == c.id, { if (collection != c.id) { collection = c.id; scrollTop(); refresh(); swapped() } }, { collectionMenu(c) })
        chip("+ New", false, { newCollection() })
        addView(row)
    }

    private fun scrollTop() = scroll.scrollTo(0, 0)

    // ------------------------------------------------------------------ one item

    /**
     * An item's cover in the shape of a book, two wide by three tall, at [wDp] wide or the full width it is given (null,
     * the grid). A book's own cover, or Libby's for a loan or a hold; the title when there is none. A thin bar under it
     * says how far a book is read.
     */
    private fun itemCover(item: ShelfItem, wDp: Float?, chip: String? = null): View = when (item) {
        is ShelfItem.Book -> coverView(importer.coverFile(item.book.id), item.book.title, ReadingTime.percent(item.book.page, item.book.pageCount, item.book.progress), wDp, chip)
        // how far a loan has been read in Libby's reader here: the bar under its cover, as a book's (review, F3); kept for
        // offline reading: the mark at the cover's bottom left (2026-10-20: a check in a dark circle, not a word on the line)
        is ShelfItem.LibbyLoan -> coverView(Covers(this).file(item.loan.info.id), item.title, item.read.coerceIn(0, 100), wDp, chip, downloaded = item.offline >= 100)
        is ShelfItem.LibbyHold -> coverView(Covers(this).file(item.hold.info.id), item.title, 0, wDp, chip)
    }

    /**
     * A cover from [f] in a frame two wide by three tall, the proportion of a trade paperback, at [wDp] wide or the full
     * width it is given (null, the grid), with the reading bar ([read], a percent) under it. The grid's covers were a
     * fixed 150 dp tall in cells about 200 dp wide, wider than tall, so every cover was cropped top and bottom (the owner,
     * 2026-09-23).
     */
    private fun coverView(f: File, title: String, read: Int, wDp: Float?, chip: String? = null, downloaded: Boolean = false): View {
        // decoded once, at about the size shown (a grid cell's width when [wDp] is null), and kept for the next draw
        val bmp = CoverCache.get(f, wDp?.let { Design.dp(this, it) } ?: gridCoverPx())
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(wDp?.let { Design.dp(context, it) } ?: ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addView(BookShape(context).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                background = android.graphics.drawable.GradientDrawable().apply { setColor(Design.CHROME); setStroke(Design.dp(context, 1f), Design.OUTLINE); cornerRadius = Design.dpf(context, 3f) }
                // A cover about the shape of a book fills the frame; a wide one (a landscape PDF, a square cover) is shown
                // whole on the page colour rather than cropped at the sides. One that will not decode shows the title.
                if (bmp != null) addView(ImageView(context).apply {
                    setImageBitmap(bmp)
                    scaleType = if (bmp.width > bmp.height * 0.82f) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
                    setPadding(Design.dp(context, 1f), Design.dp(context, 1f), Design.dp(context, 1f), Design.dp(context, 1f))
                }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                else {
                    // no cover picture: the title, as many lines as the frame holds (the list's 44 dp one holds four)
                    val small = wDp != null && wDp <= 80f
                    val pad = Design.dp(context, if (small) 5f else 8f)
                    addView(Design.text(context, title, if (small) 10f else 15f, 500).apply { gravity = Gravity.CENTER; setPadding(pad, pad, pad, pad); maxLines = if (wDp != null && wDp < 60f) 4 else 6; ellipsize = android.text.TextUtils.TruncateAt.END }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                }
                // the grid's status chip, over the cover's bottom right corner
                if (chip != null) addView(statusChip(chip), FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                    val m = Design.dp(context, 6f); setMargins(m, m, m, m)
                })
                // kept for offline reading: the mark over the cover's bottom left corner
                if (downloaded) { val d = Design.dp(context, if (wDp != null && wDp <= 50f) 18f else 24f); addView(downloadedMark(d), FrameLayout.LayoutParams(d, d, Gravity.BOTTOM or Gravity.START).apply {
                    val m = Design.dp(context, if (wDp != null && wDp <= 50f) 3f else 6f); setMargins(m, m, m, m)
                }) }
            })
            // progress: a thin bar under the cover, how far the reader is, the same number as the line under the author
            // (not the "finished" mark, which would draw it full for a book being read again). In weights, so it is a
            // share of the cover's real width
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(context, 3f)).apply { topMargin = Design.dp(context, 4f) }
                if (read > 0) {
                    val done = (read / 100f).coerceIn(0.02f, 1f)
                    setBackgroundColor(Design.HAIRLINE)
                    addView(View(context).apply { setBackgroundColor(Design.INK) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, done))
                    if (done < 1f) addView(View(context), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f - done))
                }
            })
        }
    }

    /** A Libby loan kept for offline reading: a white check in a dark circle, [d] px across, with a thin white edge so it reads on a dark cover too. */
    private fun downloadedMark(d: Int): View = ImageView(this).apply {
        contentDescription = "Downloaded"
        background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(0xFF1A1A1A.toInt()); setStroke(Design.dp(context, 1.5f), 0xFFFFFFFF.toInt()) }
        val pad = d * 23 / 100; setPadding(pad, pad, pad, pad)
        setImageDrawable(Design.IconDrawable(Design.Icon.CHECK, d - 2 * pad, 0xFFFFFFFF.toInt()))
        scaleType = ImageView.ScaleType.FIT_CENTER
    }

    /**
     * Where a book stands, as a small label over its cover in the grid ("24% COMPLETED", "UNREAD"): ink on paper in a thin
     * ink outline, which reads over a dark cover and a light one alike, in either palette.
     */
    private fun statusChip(text: String): View = Design.text(this, text, 10.5f, 500, Design.INK).apply {
        letterSpacing = 0.04f; maxLines = 1
        setPadding(Design.dp(context, 7f), Design.dp(context, 3f), Design.dp(context, 7f), Design.dp(context, 3f))
        background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = Design.dpf(context, 6f); setColor(Design.PAPER); setStroke(Design.dp(context, 1.5f), Design.INK) }
    }

    /** A grid cell's width: the screen less the grid's padding and the gaps between its columns. */
    private fun gridCoverPx(): Int = ((resources.displayMetrics.widthPixels - Design.dp(this, 20f + 20f + GRID_GAP_DP * (GRID_COLUMNS - 1))) / GRID_COLUMNS).coerceAtLeast(1)

    /** The list view's row: its cover, title, author and its line ([detail]); [big] for Continue. */
    private fun listRow(item: ShelfItem, big: Boolean = false): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(Design.dp(context, 20f), Design.dp(context, 10f), Design.dp(context, 20f), Design.dp(context, 10f))
            actions(this, item)
            addView(itemCover(item, if (big) 64f else 44f).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = Design.dp(context, 14f) })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(Design.text(context, item.title, if (big) 17f else 15.5f, 500).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
                if (item.author.isNotEmpty()) addView(Design.text(context, item.author, 13f, 400, Design.INK).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, Design.dp(context, 3f), 0, 0) })
                addView(Design.text(context, detail(item), 12.5f, 400, Design.INK).apply { setPadding(0, Design.dp(context, 3f), 0, 0); setLineSpacing(0f, 1.2f) })
            })
            addView(ImageView(context).apply { setImageDrawable(Design.IconDrawable(Design.Icon.CHEVRON_RIGHT, Design.dp(context, 20f), Design.TERTIARY)); layoutParams = LinearLayout.LayoutParams(Design.dp(context, 20f), Design.dp(context, 20f)) })
        }
        addView(row); addView(Design.rowRule(context))
    }

    /** The grid view's cell: a large cover, then the title, the author and the item's line, all of it under the cover. */
    private fun gridCell(item: ShelfItem): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        actions(this, item)
        val chips = prefs.coverStatus
        addView(itemCover(item, null, if (chips) ShelfList.chip(item) else null))
        addView(Design.text(context, item.title, 15f, 500).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, Design.dp(context, 8f), 0, 0); setLineSpacing(0f, 1.1f) })
        if (item.author.isNotEmpty()) addView(Design.text(context, item.author, 13f, 400, Design.INK).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, Design.dp(context, 3f), 0, 0) })
        addView(Design.text(context, ShelfList.gridLines(item, chips), 12.5f, 400, Design.INK).apply { maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, Design.dp(context, 4f), 0, 0); setLineSpacing(0f, 1.2f) })
    }

    /**
     * The compact view's row, text only: the title, with how far it is read (or where a hold stands) at the right, and
     * under it the author, the source and a loan's end or the format. Two lines to a book, easy to read at a glance.
     */
    private fun compactRow(item: ShelfItem): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Design.dp(context, 20f), Design.dp(context, 10f), Design.dp(context, 20f), Design.dp(context, 10f))
            actions(this, item)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(Design.text(context, item.title, 15.5f, 500).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
                ShelfList.badge(item)?.let { addView(Design.text(context, it, 13f, 500, Design.INK).apply { maxLines = 1; setPadding(Design.dp(context, 12f), 0, 0, 0) }) }
            })
            addView(Design.text(context, ShelfList.compactLine(item), 12.5f, 400, Design.INK).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, Design.dp(context, 4f), 0, 0) })
        })
        addView(Design.rowRule(context))
    }

    /** An item's line, its source first: "Local  ·  EPUB  ·  24% completed  ·  6 h 35 min left", "Libby  ·  Due in 21 days". */
    private fun detail(item: ShelfItem): String = ShelfList.detail(item, if (item is ShelfItem.Book) reading(item.book) else "")

    /** "EPUB  ·  24% completed  ·  6 h 35 min left", from the book's own learned pace (data/ReadingTime.kt). */
    private fun reading(b: Db.Book): String {
        val (secPerBook, n) = prefs.pace(b.id)
        val left = ReadingTime.fractionLeft(b.page, b.pageCount, b.progress)
        return ReadingTime.shelfLine(b.format, ReadingTime.percent(b.page, b.pageCount, b.progress), ReadingTime.secondsLeft(secPerBook, n, left))
    }

    /**
     * What a tap and a long press do: a book opens, and its menu comes on a long press; a Libby loan reads (Libby's own
     * reader here, or its file), and its details (Renew, Return) come on a long press; a Libby hold's details (Borrow once
     * it has come, Cancel hold) come either way.
     */
    private fun actions(v: View, item: ShelfItem) {
        v.isClickable = true
        v.contentDescription = listOfNotNull(item.title, item.author.ifBlank { null }, detail(item)).joinToString(", ")
        when (item) {
            is ShelfItem.Book -> { v.setOnClickListener { ReaderActivity.open(this, item.book.id) }; v.setOnLongClickListener { bookMenu(item); true } }
            is ShelfItem.LibbyLoan -> {
                v.setOnClickListener { libby?.let { t -> if (t.readLabel(item.loan) != null) t.read(item.loan) else t.loanDetails(item.loan) } }
                v.setOnLongClickListener { libby?.loanDetails(item.loan); true }
            }
            is ShelfItem.LibbyHold -> { v.setOnClickListener { libby?.holdDetails(item.hold) }; v.setOnLongClickListener { libby?.holdDetails(item.hold); true } }
        }
    }

    // ------------------------------------------------------------------ the heading and its menus

    /** The Library heading with the count and the sort button right after it (2026-09-23), and the source filter at its end. */
    private fun libraryHeading(label: String): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        // the label's own padding put its text 24 dp down; the row puts it there with the buttons centred beside it
        setPadding(Design.dp(context, 20f), Design.dp(context, 12f), Design.dp(context, 20f), Design.dp(context, 4f))
        addView(Design.sectionLabel(context, label).apply {
            setPadding(0, 0, 0, 0); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            // a long collection name shortens before it pushes the buttons off the screen
            maxWidth = resources.displayMetrics.widthPixels - Design.dp(context, 20f + 20f + 4f + 40f + 46f + 12f)
        })
        addView(Design.IconButton(context, Design.Icon.SORT, 18f, 40f, 40f).apply {
            (layoutParams as LinearLayout.LayoutParams).leftMargin = Design.dp(context, 4f)
            contentDescription = "Sort"
            setOnClickListener { sortMenu(this) }
        })
        addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        addView(filterButton())
    }

    /**
     * The source filter (2026-09-24: "there will be a filter for end user to filter by source if needed"): the
     * same button as Libby's, filled while one source is chosen.
     */
    private fun filterButton(): View {
        val on = Source.byKey(prefs.shelfSource) != null
        return Design.IconButton(this, Design.Icon.FILTER, 20f, 46f, 38f).apply {
            setSelectedState(on)
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = Design.dpf(context, Design.SMALL_RADIUS_DP); setColor(if (on) Design.INK else Design.PAPER); setStroke(Design.dp(context, 1.5f), Design.INK)
            }
            contentDescription = if (on) "Source: ${Source.byKey(prefs.shelfSource)?.label}" else "Source: all"
            setOnClickListener { filterMenu(this) }
        }
    }

    /** The view button in the header, showing the view in force; a tap opens the three to choose from. */
    private fun viewButton() {
        viewSlot.removeAllViews()
        val v = prefs.libraryView
        viewSlot.addView(Design.IconButton(this, VIEW_ICONS[Prefs.VIEWS.indexOf(v).coerceAtLeast(0)], 22f, Design.TAP_DP, Design.TAP_DP, Design.lightWeight(22f)).apply {
            contentDescription = "View: ${VIEW_LABELS[Prefs.VIEWS.indexOf(v).coerceAtLeast(0)]}"
            setOnClickListener { viewMenu(this) }
        })
    }

    /** One choice in a menu of the shelf's: its words, an icon before them, a count after them, and whether it is in force. */
    private class Choice(val label: String, val on: Boolean, val icon: Design.Icon? = null, val count: Int? = null)

    /**
     * A small panel directly under [anchor], as BookedNotes' menus are, rather than a dialog in the middle of the screen
     * (2026-09-23). As wide as its longest choice; the one in force is bold with a check. No animation and no
     * shadow, both frames for nothing on this panel; a clean once it has gone, as after a dialog, which covers the shelf
     * drawn again under it.
     */
    private fun menu(anchor: View, choices: List<Choice>, onPick: (Int) -> Unit) {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // the rules between the choices stop inside the 2 dp border, not across it (as in Libby's filter panel)
            setPadding(Design.dp(context, 2f), Design.dp(context, 4f), Design.dp(context, 2f), Design.dp(context, 4f))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = Design.dpf(context, 12f); setColor(Design.PAPER); setStroke(Design.dp(context, 2f), Design.INK)
            }
        }
        val pop = android.widget.PopupWindow(panel, menuWidth(choices), ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            animationStyle = 0; elevation = 0f
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            setOnDismissListener { sortPop = null; PanelClean.popupGone(this@LibraryActivity) }
        }
        choices.forEachIndexed { i, c ->
            if (i > 0) panel.addView(Design.rowRule(this))
            panel.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(Design.dp(context, 14f), 0, Design.dp(context, 12f), 0)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(context, 48f))
                isClickable = true
                contentDescription = c.label + (if (c.on) ", chosen" else "")
                // the shelf is drawn again under the menu, and the menu's own clean as it goes covers both
                setOnClickListener { if (!c.on) onPick(i); pop.dismiss() }
                if (c.icon != null) addView(ImageView(context).apply {
                    setImageDrawable(Design.IconDrawable(c.icon, Design.dp(context, 20f), Design.INK, Design.lightWeight(20f)))
                    layoutParams = LinearLayout.LayoutParams(Design.dp(context, 20f), Design.dp(context, 20f)).apply { rightMargin = Design.dp(context, 12f) }
                })
                addView(Design.text(context, c.label, 15f, if (c.on) 600 else 400).apply {
                    maxLines = 1; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                if (c.count != null) addView(Design.text(context, c.count.toString(), 14f, 400, Design.INK).apply { setPadding(Design.dp(context, 10f), 0, 0, 0) })
                addView(ImageView(context).apply {
                    if (c.on) setImageDrawable(Design.IconDrawable(Design.Icon.CHECK, Design.dp(context, 19f), Design.INK))
                    layoutParams = LinearLayout.LayoutParams(Design.dp(context, 19f), Design.dp(context, 19f)).apply { leftMargin = Design.dp(context, 8f) }
                })
            })
        }
        pop.showAsDropDown(anchor, 0, Design.dp(this, 4f))
        sortPop = pop
        PanelClean.popupShown(pop)
    }

    /** Measured from the longest choice in the app's own face, bold as the chosen one is drawn, not guessed at. */
    private fun menuWidth(choices: List<Choice>): Int {
        val probe = Design.text(this, "", 15f, 600)
        val text = choices.maxOf { c -> Math.ceil(probe.paint.measureText(c.label).toDouble()).toInt() + (if (c.icon != null) Design.dp(this, 32f) else 0) + (if (c.count != null) Design.dp(this, 40f) else 0) }
        return text + Design.dp(this, 2f + 14f + 12f + 8f + 19f + 6f + 2f)   /* the border's inset, the padding either side, the check and its margin, and slack for a bigger system font */
    }

    /** The order menu, under the sort button. */
    private fun sortMenu(anchor: View) = menu(anchor, SORT_KEYS.mapIndexed { i, k -> Choice(SORT_LABELS[i], k == prefs.librarySort) }) { i ->
        prefs.librarySort = SORT_KEYS[i]; scrollTop(); refresh()
    }

    /** The views, under the header's view button: the list, the grid of large covers, and compact text. */
    private fun viewMenu(anchor: View) = menu(anchor, Prefs.VIEWS.mapIndexed { i, v -> Choice(VIEW_LABELS[i], v == prefs.libraryView, VIEW_ICONS[i]) }) { i ->
        prefs.libraryView = Prefs.VIEWS[i]; viewButton(); scrollTop(); refresh()
    }

    /** The sources, under the filter button, each with how many books it has here. */
    private fun filterMenu(anchor: View) {
        val chosen = Source.byKey(prefs.shelfSource)
        val all = counts.values.sum()
        menu(anchor, listOf(Choice("All sources", chosen == null, count = all)) + Source.values().map { Choice(it.label, it == chosen, count = counts[it] ?: 0) }) { i ->
            prefs.shelfSource = if (i == 0) "" else Source.values()[i - 1].key; scrollTop(); refresh()
        }
    }

    /**
     * [b] taken off the shelf. A folder checked on opening would bring it back, so it is left there from now on, known by
     * its address at once and by its bytes once they are read ([Prefs.docRemoved]). Its kept copy is moved aside first and
     * read there, off the screen (a large file takes a moment), then deleted: kept copies are named by the book's number,
     * which a book added meanwhile may be given (review of the removal).
     */
    private fun remove(b: Db.Book) {
        prefs.docRemoved(Importer.canonical(Uri.parse(b.uri)).toString(), b.size, null)
        val kept = File(b.path)
        val aside = File(kept.parentFile, Importer.REMOVED_PREFIX + b.id + "-" + System.nanoTime())
        val moved = kept.renameTo(aside)
        importer.delete(b); refresh()
        Grants.release(contentResolver, Uri.parse(b.uri))
        if (moved) Thread { Importer.printOf(aside)?.let { prefs.removedPrint(b.size, it) }; aside.delete() }.start()
    }

    /**
     * Off the shelf, and the original file deleted with it (2026-09-27): a file of the device by its path, a
     * document through its provider by the grant kept on it or on its folder. A book that came as a download from a
     * catalog or a plugin has no file here beyond the app's copy. When the grant no longer reaches the file (a book
     * picked before the app kept grants), the reader is told to delete it in Files.
     */
    private fun delete(b: Db.Book) {
        val uri = Uri.parse(b.uri)
        val gone: Boolean? = when (uri.scheme) {
            "file" -> uri.path?.let { p -> val f = File(p); if (f.exists()) f.delete() else null }
            "content" -> Grants.delete(contentResolver, uri, b.size)
            else -> null
        }
        if (gone == false && Grants.pathOf(contentResolver, uri)?.exists() == false) {
            // Android's own providers say where the file was and nothing is there now (deleted in Files already, or on a
            // card that is out): nothing to delete and nothing to ask; the reader is told so, not that access is missing
            remove(b)
            PanelClean.toast(this, "${b.title} is off the shelf. Its file was not found, so nothing was deleted.", long = true)
            return
        }
        if (gone == false) {
            // a file of Android's media store (a download) that neither a grant nor All files access reaches: Android's
            // own consent, a system dialog; the book leaves the shelf once the file is gone (onActivityResult)
            val media = Grants.mediaUri(uri)
            if (media != null) {
                try {
                    pendingDelete = b
                    startIntentSenderForResult(android.provider.MediaStore.createDeleteRequest(contentResolver, listOf(media)).intentSender, REQ_DELETE, null, 0, 0, 0)
                    return
                } catch (_: Exception) { pendingDelete = null }
            }
        }
        remove(b)
        if (gone == false) PanelClean.toast(this, "${b.title} is off the shelf. Its file could not be deleted: this app has no access to it any more. Delete it in Files.", long = true)
    }
    /** The book whose file Android is asking the reader about (Delete with no grant and no All files access). */
    private var pendingDelete: Db.Book? = null

    // ------------------------------------------------------------------ a book's menu

    private fun bookMenu(item: ShelfItem.Book) {
        val b = item.book
        // a book a Libby loan brought: its loan's details (Renew, Return), while Libby has it
        val loan = if (item.source == Source.LIBBY) db.pluginRef(b.id)?.let { ref -> libby?.current()?.loans?.firstOrNull { "${it.cardId}/${it.info.id}" == ref } } else null
        val items = listOfNotNull("Open", if (loan != null) "Libby loan…" else null, "Collections…", "Rename…", if (b.finished) "Mark as unfinished" else "Mark as finished", "Remove from library")
        Design.dialog(this).setTitle(b.title).setItems(items.toTypedArray()) { _, i ->
            when (items[i]) {
                "Open" -> ReaderActivity.open(this, b.id)
                "Libby loan…" -> loan?.let { libby?.loanDetails(it) }
                "Collections…" -> assignCollections(b)
                "Rename…" -> rename(b)
                "Remove from library" -> Design.dialog(this).setTitle("Remove ${b.title}?")
                    .setMessage("Remove takes the copy in this app off the shelf, with its bookmarks and notes; the original file is not touched. Delete removes it and deletes the original file as well.")
                    .setPositiveButton("Remove") { _, _ -> remove(b) }.setNeutralButton("Delete") { _, _ -> delete(b) }.setNegativeButton("Keep", null).show()
                // the mark alone: this copy of the book was read with the shelf, and the rest of it may be older than the
                // place the reading screen has saved since
                else -> { b.finished = !b.finished; db.saveFinished(b.id, b.finished); refresh() }
            }
        }.show()
    }

    private fun rename(b: Db.Book) {
        val v = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(Design.dp(context, 20f), Design.dp(context, 8f), Design.dp(context, 20f), 0) }
        val t = SteadyEdit(this).apply { setText(b.title); hint = "Title"; setTextColor(Design.DIALOG_INK) }; val a = SteadyEdit(this).apply { setText(b.author); hint = "Author"; setTextColor(Design.DIALOG_INK) }
        v.addView(t); v.addView(a)
        Modal.show(Design.dialog(this).setTitle("Rename").setView(v).setPositiveButton("Save") { _, _ -> db.rename(b.id, t.text.toString().trim().ifBlank { b.title }, a.text.toString().trim()); refresh() }.setNegativeButton("Cancel", null), t)
    }

    private fun assignCollections(b: Db.Book) {
        val cols = collections()
        if (cols.isEmpty()) { newCollection { assignCollections(b) }; return }
        val inside = db.collectionsOf(b.id)
        val checked = BooleanArray(cols.size) { cols[it].id in inside }
        Design.dialog(this).setTitle("Collections").setMultiChoiceItems(cols.map { it.name }.toTypedArray(), checked) { _, i, on -> db.setInCollection(cols[i].id, b.id, on) }
            .setPositiveButton("Done") { _, _ -> refresh() }.setNeutralButton("New collection") { _, _ -> newCollection { assignCollections(b) } }.show()
    }

    private fun newCollection(then: (() -> Unit)? = null) {
        val input = SteadyEdit(this).apply { hint = "Collection name"; setTextColor(Design.DIALOG_INK); setPadding(Design.dp(context, 16f), Design.dp(context, 16f), Design.dp(context, 16f), Design.dp(context, 16f)) }
        Design.dialog(this).setTitle("New collection").setView(input).setPositiveButton("Create") { _, _ ->
            val n = input.text.toString().trim(); if (n.isNotEmpty()) { db.addCollection(n); refresh(); then?.invoke() } }.setNegativeButton("Cancel", null).let { Modal.show(it, input) }
    }

    private fun collectionMenu(c: Db.Collection) {
        Design.dialog(this).setTitle(c.name).setItems(arrayOf("Rename", "Delete collection")) { _, i ->
            if (i == 0) { val input = SteadyEdit(this).apply { setText(c.name); setTextColor(Design.DIALOG_INK) }
                Modal.show(Design.dialog(this).setTitle("Rename").setView(input).setPositiveButton("Save") { _, _ -> db.renameCollection(c.id, input.text.toString().trim().ifBlank { c.name }); refresh() }.setNegativeButton("Cancel", null), input) }
            else Design.dialog(this).setTitle("Delete ${c.name}?").setMessage("The books stay in the library.").setPositiveButton("Delete") { _, _ -> db.deleteCollection(c.id); if (collection == c.id) collection = -1; refresh() }.setNegativeButton("Keep", null).show()
        }.show()
    }

    // ------------------------------------------------------------------ adding books

    /** Add books: its own screen, with Local, Libby and Web Catalog (2026-09-24). Local's files come back here. */
    private fun addBooks() { startActivityForResult(Intent(this, AddBooksActivity::class.java), REQ_ADD) }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_DELETE) {
            val b = pendingDelete ?: return; pendingDelete = null
            if (resultCode == RESULT_OK) remove(b) else PanelClean.toast(this, "${b.title} stays on the shelf: its file was not deleted.", long = true)
            return
        }
        if (requestCode != REQ_ADD || resultCode != RESULT_OK || data == null) return
        when (data.getStringExtra(AddBooksActivity.EXTRA_KIND)) {
            AddBooksActivity.FILES -> {
                val uris = ArrayList<Uri>()
                data.clipData?.let { c -> for (i in 0 until c.itemCount) uris.add(c.getItemAt(i).uri) } ?: data.data?.let { uris.add(it) }
                ShelfImports.addFiles(this, uris, openWhenDone = uris.size == 1)
            }
            AddBooksActivity.FOLDER -> data.data?.let { tree ->
                Grants.keep(contentResolver, tree)
                // looked through again each time the app opens, or no longer, as its question's switch was left
                if (data.getBooleanExtra(AddBooksActivity.EXTRA_CHECK, false)) prefs.checkFolder(tree.toString(), data.getStringExtra(AddBooksActivity.EXTRA_NAME) ?: "")
                else prefs.uncheckFolder(tree.toString())
                ShelfImports.addFolder(this, tree)
            }
        }
    }

    /** The running import's progress line, if one runs: it owns the line until it has finished. */
    internal fun showImportLine() = showLine()

    /** An import has ended: its line goes, and the shelf is read again with the books it brought. */
    internal fun importEnded() { refresh(); redrawn() }

    companion object {
        /** How long after the shelf comes back a redraw of it is painted whole, with its clean (Libby's check answers in about 0.7 s). */
        const val RETURN_REDRAW_MS = 4000L
        /** The covers' deep clean after the app opens, once its own clean has gone out (about 2.1 s after it comes to the front). */
        const val COVERS_CLEAN_MS = 2400L
        /** The same back from a book, once the shelf's one dark update has gone out (about 0.4 s). */
        const val COVERS_AFTER_BOOK_MS = 1000L
        /** One row of covers to the next: once the row before has gone out (0.3 s), so the two are not joined; the panel takes them in turn. */
        const val COVERS_ROW_MS = 700L
        /**
         * A loan's download as the shelf says it: 100 kept, 0..99 while a download runs now, else -1 (nothing). One asked
         * for and not running (no connection, or stopped) says nothing: it carries on at the next opening with Wi-Fi, and
         * "Downloading" with nothing running stayed on the shelf for good (2026-10-31).
         */
        fun offlineState(kept: LibbyStore.Offline?, running: Int?): Int = when {
            kept == null || !kept.wanted -> -1
            kept.stored -> 100
            running != null -> running.coerceIn(0, 99)
            else -> -1
        }

        private const val REQ_ADD = 3
        private const val REQ_DELETE = 4
        /** [AppOpens.take]'s key for what the shelf does once each time the app is opened. */
        private const val OPENED = "shelf"
        /** The band at the foot that a progress line coming or going changes: the line, the rule over it, and the edge of the shelf it moves. */
        private const val LINE_BAND_DP = 72f
        private const val KEY_COLLECTION = "collection"
        /**
         * The grid: three covers to a row, each far larger than a row's in the list, with its details under it (the owner,
         * 2026-09-24: "larger thumbnails of book art ... with details"). Two to a row showed a row and a half a screen.
         */
        private const val GRID_COLUMNS = 3
        private const val GRID_GAP_DP = 16f
        val SORT_KEYS = listOf("recent", "title", "author", "added")
        val SORT_LABELS = listOf("Last read", "Title", "Author", "Date added")
        val VIEW_LABELS = listOf("List", "Grid", "Compact")
        val VIEW_ICONS = listOf(Design.Icon.VIEW_LIST, Design.Icon.VIEW_GRID, Design.Icon.VIEW_COMPACT)
    }
}

/**
 * The shelf's imports, kept for the app rather than by one shelf. Dark App switched while one ran builds the shelf again,
 * and the import went with the old one: the new shelf had no progress line, was not drawn again when the books came in,
 * and let a second import start alongside the first; the imports waiting their turn were dropped without a word, though
 * a toast had said they came next. Every shelf alive is now a view of this: each shows the running import's line and is
 * drawn again when it ends, the one last in front says how it went (and opens a book opened from another app), and the
 * next import waiting starts, whichever shelf asked for it. Leaving the last shelf with Back stops a folder's scan at its
 * next file, as before, and the imports still waiting are dropped with a toast that says which.
 *
 * Main thread only. An import's own thread reads its [Job.stopped] and posts back what it did.
 */
internal object ShelfImports {

    /**
     * One import: how many files or folders it adds (for the toast when it is dropped), and how it runs. [quiet]: the
     * folders' check as the app opens, which says nothing unless it adds a book, and gives way to an import asked for.
     */
    private class Job(val files: Int, val folders: Int, val inbox: Boolean = false, val quiet: Boolean = false, val run: (Job) -> Unit) {
        /** The last shelf was left with Back: a folder's scan stops at its next file. */
        @Volatile var stopped = false
    }

    /** The Application this belongs to: a new one (each Robolectric test has its own) starts afresh. */
    private var app: android.app.Application? = null
    private var current: Job? = null
    /** Imports picked while one runs, in order: each starts when the one before has ended. */
    private val waiting = ArrayDeque<Job>()
    /** The shelves alive now, the one last in front at the end. */
    private val shelves = ArrayList<LibraryActivity>()
    /** The shelf last in front, kept until the import ends: a toast (it needs no window) when no shelf is left. */
    private var lastShelf: LibraryActivity? = null

    /** An import is running. */
    val running: Boolean get() = current != null

    /**
     * How a folder's check brings one new document in: the importer's own, which reads it with the engine. The tests put a
     * stand-in here, the real engine needing a device's files and fonts.
     */
    internal var importOne: (Importer, Uri) -> Importer.Result = { i, u -> i.importUri(u) }
    /** Its progress line, while it runs. */
    var line: String? = null
        private set

    /** [s] is built, or in front again: it shows the import running, and is the one told how it went. */
    fun attach(s: LibraryActivity) {
        own(s)
        shelves.remove(s); shelves.add(s); lastShelf = s
    }

    /**
     * [s] is gone. Built again (Dark App), nothing stops: its successor attaches. Left with Back, and no other shelf alive
     * (one opened from a file manager lives in that app's task): a folder's scan stops, and what waits is dropped.
     */
    fun detach(s: LibraryActivity) {
        shelves.remove(s)
        if (current == null && lastShelf === s) lastShelf = null     // nothing to say, so nothing to keep it for
        if (!s.isFinishing || shelves.isNotEmpty() || s.application !== app) return
        current?.stopped = true
        if (waiting.isEmpty()) return
        val files = waiting.sumOf { it.files }; val folders = waiting.sumOf { it.folders }
        waiting.clear()
        val what = listOfNotNull(
            if (files > 0) "$files file${if (files == 1) "" else "s"}" else null,
            if (folders > 0) "$folders folder${if (folders == 1) "" else "s"}" else null,
        ).joinToString(" and ")
        PanelClean.toast(s, "$what waiting ${if (files + folders == 1) "its turn was" else "their turn were"} not added.", long = true)
    }

    /** Documents from the picker, or one opened from another app; [openWhenDone]: that book is opened once it is in. */
    fun addFiles(s: LibraryActivity, uris: List<Uri>, openWhenDone: Boolean) {
        if (uris.isEmpty()) return
        val ctx = s.applicationContext
        // picked again after being taken off the shelf: a folder's check may bring it in again too
        Prefs(ctx).docsBack(uris.map { Importer.canonical(it).toString() })
        queue(s, if (uris.size == 1) "This file comes next." else "These ${uris.size} files come next.", Job(uris.size, 0) { job ->
            val importer = Importer(ctx, Db.of(ctx))
            show(job, "Adding ${uris.size} file${if (uris.size == 1) "" else "s"}…")
            Thread {
                var added = 0; var lastId = -1L; val problems = ArrayList<String>()
                for ((i, u) in uris.withIndex()) {
                    show(job, "Adding ${i + 1} of ${uris.size}…")
                    when (val r = importer.importUri(u)) {
                        is Importer.Result.Added -> { added++; lastId = r.id }
                        is Importer.Result.Exists -> lastId = r.id
                        is Importer.Result.Skipped -> problems.add("${r.name}: ${r.why}")
                        is Importer.Result.Failed -> problems.add("${r.name}: ${r.why}")
                    }
                }
                ended(job, added, problems, if (openWhenDone && problems.isEmpty()) lastId else -1L)
            }.start()
        })
    }

    /** Every document under a folder the user picked, and its folders. */
    fun addFolder(s: LibraryActivity, tree: Uri) {
        val ctx = s.applicationContext
        queue(s, "This folder comes next.", Job(0, 1) { job ->
            val importer = Importer(ctx, Db.of(ctx))
            show(job, "Scanning folder…")
            Thread {
                var added = 0; var seen = 0; val problems = ArrayList<String>(); val met = ArrayList<String>()
                val prefs = Prefs(ctx)
                importer.scanTree(tree, { doc, r ->
                    seen++; met.add(doc.address)
                    when (r) {
                        is Importer.Result.Added -> added++
                        is Importer.Result.Skipped -> {}
                        is Importer.Result.Failed -> problems.add("${r.name}: ${r.why}")
                        // a copy of a shelf book under this address: its checks pass over it, as their own finds (review, D2)
                        is Importer.Result.Exists -> if (!importer.has(doc.uri)) prefs.copyKnown(doc.key)
                    }
                    show(job, "Scanning… $seen found, $added added")
                }, { job.stopped })
                // the folder asked for whole: a book in it taken off the shelf before is back, and its checks may add it again
                prefs.docsBack(met)
                ended(job, added, problems)
            }.start()
        })
    }

    /**
     * The folders checked each time the app opens ([Prefs.checkedFolders], 2026-09-24: "auto refresh on opening the
     * app"), looked through for books not on the shelf yet. Quietly: a book already on the shelf is passed over without
     * reading it ([Importer.has]), and so is one taken off the shelf ([Prefs.removedDocs]) or found before to be a copy of
     * one on it ([Prefs.knownCopies]); a folder that cannot be read now (its card out) is passed over too. No progress line
     * until a new book is being added, and a word only when one was ("Added 2 new books from your folders"); a file that
     * could not be added is logged, not said each time the app opens. Not while an import runs or waits, which covers the
     * shelf anyway; an import asked for meanwhile does not wait behind it: the check stops at its next file.
     */
    fun checkFolders(s: LibraryActivity) {
        own(s)
        val prefs = Prefs(s)
        // only the folders this reader may read: a grant is not restored with a backup of the settings (review, D6)
        val granted = s.contentResolver.persistedUriPermissions.filter { it.isReadPermission }.mapTo(HashSet()) { it.uri.toString() }
        val folders = prefs.checkedFolders.filter { it.uri in granted }
        if (folders.isEmpty()) return
        // an import running as the app opens (a file opened from a file manager): the check follows it (review, L3)
        if (current != null || waiting.isNotEmpty()) { checkOwed = true; return }
        val ctx = s.applicationContext
        val job = Job(0, folders.size, quiet = true) { job ->
            val importer = Importer(ctx, Db.of(ctx))
            Thread {
                // a document still being added when the app last died (the engine crashed on it): failed, not opened again
                prefs.tryingDoc?.let { prefs.docFailed(it); prefs.tryingDoc = null }
                var added = 0
                for (f in folders) {
                    if (job.stopped) break
                    importer.walkTree(Uri.parse(f.uri), { doc -> if (addNew(job, importer, prefs, doc)) added++ }, { job.stopped })
                }
                ended(job, added, emptyList())
            }.start()
        }
        current = job; job.run(job)
    }

    /**
     * One document of a checked folder, on the check's thread: added if it is new, true then. What is known is asked at
     * the moment, not once as the check starts: a book taken off the shelf while it runs stays off (review, D3).
     */
    private fun addNew(job: Job, importer: Importer, prefs: Prefs, doc: Importer.Found): Boolean {
        val key = doc.key
        if (prefs.isRemoved(doc.address, doc.size) || key in prefs.knownCopies || key in prefs.failedDocs || importer.has(doc.uri)) return false
        // a removed book's very size: read for its print, and left where it is if it is that book under another address
        if (prefs.removedSize(doc.size)) importer.print(doc.uri)?.let { if (prefs.isRemovedPrint(doc.size, it)) { prefs.docRemoved(doc.address, doc.size, null); return false } }
        show(job, "Adding new books from your folders…")
        prefs.tryingDoc = key
        val r = importOne(importer, doc.uri)
        prefs.tryingDoc = null
        return when (r) {
            is Importer.Result.Added -> true
            // the same bytes as a book on the shelf, under another address: not read again next time
            is Importer.Result.Exists -> { prefs.copyKnown(key); false }
            // not tried again each time the app opens, until the file changes or is picked by hand (review, D1)
            is Importer.Result.Skipped -> { android.util.Log.i("Reader", "folder check: ${r.name}: ${r.why}"); prefs.docFailed(key); false }
            is Importer.Result.Failed -> { android.util.Log.w("Reader", "folder check: ${r.name}: ${r.why}"); prefs.docFailed(key); false }
        }
    }

    /** The app was opened while an import ran: the folders' check runs once it, and any waiting, have ended. */
    private var checkOwed = false

    /**
     * Files dropped into files/inbox (as root, or adb run-as on a debuggable build), one log line each. Not a second time
     * while it is at it or waiting: every shelf built asks.
     */
    fun addInbox(s: LibraryActivity) {
        own(s)
        val inbox = java.io.File(s.filesDir, "inbox"); val files = inbox.listFiles()?.sortedBy { it.name } ?: return
        if (files.isEmpty() || current?.inbox == true || waiting.any { it.inbox }) return
        val ctx = s.applicationContext
        queue(s, "The inbox comes next.", Job(files.size, 0, inbox = true) { job ->
            val importer = Importer(ctx, Db.of(ctx))
            show(job, "Adding ${files.size} from inbox…")
            Thread {
                var added = 0; val problems = ArrayList<String>()
                for (f in files) {
                    android.util.Log.i("Reader", "inbox import start ${f.name} ${f.length()} B")
                    val t0 = android.os.SystemClock.elapsedRealtime()
                    val r = importer.importFile(f)
                    android.util.Log.i("Reader", "inbox import ${f.name}: ${r.javaClass.simpleName} in ${android.os.SystemClock.elapsedRealtime() - t0} ms")
                    when (r) {
                        is Importer.Result.Added -> added++
                        is Importer.Result.Exists -> {}
                        is Importer.Result.Skipped -> problems.add("${r.name}: ${r.why}")
                        is Importer.Result.Failed -> problems.add("${r.name}: ${r.why}")
                    }
                    f.delete()
                }
                ended(job, added, problems)
            }.start()
        })
    }

    /**
     * [job] now, or after the imports before it, which [s] says (they used to be dropped without a word). Behind the
     * folders' quiet check it waits without a word, and the check stops at its next file.
     */
    private fun queue(s: LibraryActivity, next: String, job: Job) {
        own(s)
        val now = current
        if (now != null && now.quiet) { now.stopped = true; waiting.addLast(job); return }
        if (now != null) { waiting.addLast(job); PanelClean.toast(s, "Still adding the last books. $next"); return }
        current = job; job.run(job)
    }

    /** [job]'s progress line on every shelf, from any thread. */
    private fun show(job: Job, text: String) = onMain {
        if (current !== job) return@onMain
        line = text
        for (s in shelves) s.showImportLine()
    }

    /**
     * [job] has ended, from its thread: every shelf is drawn again with the books it brought, the one last in front says
     * how it went (a dialog) and opens [openId] if one was asked for, and the next import waiting starts. A shelf closed
     * while it ran (Back during "Adding 1 file…") draws nothing and opens nothing; what could not be added is said in a
     * toast, which needs no window (a dialog on it crashed the app).
     */
    private fun ended(job: Job, added: Int, problems: List<String>, openId: Long = -1L) = onMain {
        if (current !== job) return@onMain
        val hadLine = line != null
        current = null; line = null
        val alive = shelves.filter { !it.isFinishing && !it.isDestroyed }
        val front = alive.lastOrNull()
        if (!job.quiet) {
            alive.forEach { it.importEnded() }
            (front ?: lastShelf)?.let { report(it, added, problems) }
        } else if (added > 0) {
            // the folders' check: said on the shelf in front, if it is (a book being read is not interrupted)
            alive.forEach { it.importEnded() }
            alive.lastOrNull { com.bookedos.reader.epd.InFront.resumed(it) }?.let { PanelClean.toast(it, "Added $added new book${if (added == 1) "" else "s"} from your folders") }
        } else if (hadLine) alive.forEach { it.showImportLine() }   // its line goes; nothing else on the shelf changed
        if (front != null && openId >= 0) ReaderActivity.open(front, openId)
        waiting.removeFirstOrNull()?.let { current = it; it.run(it) }
        if (current == null && checkOwed) { checkOwed = false; front?.let { checkFolders(it) } }
        if (current == null && shelves.isEmpty()) lastShelf = null
    }

    /**
     * A book another screen added and can no longer say so itself (a Libby download that finished after the Libby screen
     * was left with Back): every shelf alive draws it, the one in front says [text]; with none in front, a plain toast.
     * From any thread.
     */
    fun landed(ctx: android.content.Context, text: String) = onMain {
        val alive = shelves.filter { !it.isFinishing && !it.isDestroyed }
        alive.forEach { it.importEnded() }
        val front = alive.lastOrNull { com.bookedos.reader.epd.InFront.resumed(it) }
        if (front != null) PanelClean.toast(front, text)
        else android.widget.Toast.makeText(ctx.applicationContext, text, android.widget.Toast.LENGTH_LONG).show()
    }

    private fun report(a: Activity, added: Int, problems: List<String>) {
        if (problems.isEmpty()) { PanelClean.toast(a, if (added == 0) "Nothing new to add" else "Added $added"); return }
        // no window to show a dialog on once the screen is closing: the counts, in a toast
        if (a.isFinishing || a.isDestroyed) {
            val n = "${problems.size} file${if (problems.size == 1) "" else "s"}"
            PanelClean.toast(a, if (added > 0) "Added $added. $n could not be added." else "Could not add $n.", long = true)
            return
        }
        Design.dialog(a).setTitle(if (added > 0) "Added $added. ${problems.size} could not be added" else "Could not add").setMessage(problems.take(12).joinToString("\n\n")).setPositiveButton("OK", null).show()
    }

    /** Everything here is for [s]'s Application; another one (a new test's) starts with nothing running. */
    private fun own(s: Activity) {
        val a = s.application
        if (a === app) return
        current?.stopped = true
        app = a; current = null; waiting.clear(); shelves.clear(); lastShelf = null; line = null; checkOwed = false
    }

    private fun onMain(r: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) r() else android.os.Handler(android.os.Looper.getMainLooper()).post(r)
    }
}

/** A frame two wide by three tall: whatever width it is given, its height is half as much again. */
class BookShape(ctx: android.content.Context) : FrameLayout(ctx) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(w * 3 / 2, MeasureSpec.EXACTLY))
    }
}
