// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import com.bookedos.reader.data.Db
import com.bookedos.reader.data.Importer
import com.bookedos.reader.data.Opds
import com.bookedos.reader.data.Prefs
import java.io.File

/**
 * Web Catalog (Add books, 2026-09-24): OPDS catalogs, the list of servers the user added, a search of all of them
 * at once, and browsing one. A book's row carries a tag with its catalog's name ("Project Gutenberg"), so results from
 * several read at a glance. Everything network runs on a worker thread; the screen shows one status line while it
 * waits. Downloads land in the library through the same importer as the picker.
 *
 * The panel: a page swapped for another (a catalog opened, a folder, the search's results, back to the list) is cleaned
 * once, as the shelf's swaps are; the status line and a page More adds below are partials, asked for by the screen.
 */
class CatalogActivity : Activity() {

    private lateinit var db: Db
    private lateinit var importer: Importer
    private lateinit var root: LinearLayout
    private lateinit var head: LinearLayout
    private lateinit var body: LinearLayout
    private lateinit var status: android.widget.TextView
    private lateinit var scroll: ScrollView

    private var catalog: Db.Catalog? = null
    /** The words the catalogs were all searched for, while their results show (null: the list of catalogs). */
    private var searched: String? = null
    /** Those results, kept while a catalog is opened from one of them: Back from it shows them again, asking nothing. */
    private var results: Results? = null
    private class Results(val q: String, val found: List<Pair<Db.Catalog, Opds.Entry>>, val missed: List<String>)
    /** Browsing history inside a catalog: feed URLs, last = current. */
    private val trail = ArrayList<Pair<String, String>>()   // url, title
    private var feed: Opds.Feed? = null
    private var loading = false
    private var gen = 0
    /** A next page is on its way: a second tap on More waits for it (it used to append the same page twice). */
    private var moreLoading = false
    /** The More button under the rows, taken away when its page lands and the new rows go in above a new one. */
    private var moreButton: View? = null
    /**
     * Links being downloaded: a second tap on Get while the first is still coming does not fetch it again. Handed on to
     * the screen built again for Dark App, as the download goes on.
     */
    private var downloading = HashSet<String>()
    /** The palette this screen was built in (see LibraryActivity.onResume). */
    private var builtDark = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        builtDark = Prefs(this).darkMode
        Design.setDark(builtDark)
        db = Db.of(this); importer = Importer(this, db)
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Design.PAPER) }
        Eink.insetForStatusBar(root)
        head = LinearLayout(this); root.addView(head); root.addView(Design.hairline(this))
        status = Design.text(this, "", 13f, 400, Design.SECONDARY).apply { setPadding(Design.dp(context, 20f), Design.dp(context, 10f), Design.dp(context, 20f), Design.dp(context, 10f)); visibility = View.GONE }
        root.addView(status)
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll = InkScroll(this).apply { addView(body); layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f); isVerticalScrollBarEnabled = false }
        root.addView(scroll)
        setContentView(root)
        val kept = lastNonConfigurationInstance as? Kept
        kept?.let { downloading = it.downloading }
        if (!reopen(kept, savedInstanceState)) showCatalogs()
    }

    /** Dark App changed while this screen waited under the reading screen's Settings: built again in the new palette. */
    override fun onResume() { super.onResume(); if (Prefs(this).darkMode != builtDark) recreate() }

    /**
     * What the screen showed, kept while it is built again for Dark App: the catalog, the way in, and the feed as it was,
     * the pages More brought included, where the list was scrolled to, and the downloads still coming. The screen used to
     * open again on the list of catalogs, and the user browsed back and paged through again.
     */
    private class Kept(val catalog: Db.Catalog?, val trail: List<Pair<String, String>>, val feed: Opds.Feed?, val scrollY: Int, val downloading: HashSet<String>)

    // the feed only once it has landed: while a page loads, the one kept is the page being left
    override fun onRetainNonConfigurationInstance(): Any = Kept(catalog, ArrayList(trail), feed.takeIf { !loading }, scroll.scrollY, downloading)

    /** The system may build the screen again from this alone (the process was let go): the catalog and the way in. */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val c = catalog ?: return
        outState.putLong(KEY_CATALOG, c.id)
        outState.putStringArrayList(KEY_URLS, ArrayList(trail.map { it.first }))
        outState.putStringArrayList(KEY_TITLES, ArrayList(trail.map { it.second }))
    }

    /**
     * The catalog open when the screen was built again, where it was: the feed kept ([kept]) shown as it was, at the
     * place it was scrolled to, or its page loaded again (the process was let go; a page was still loading). False when
     * no catalog was open, or it has since been removed.
     */
    private fun reopen(kept: Kept?, saved: Bundle?): Boolean {
        val c: Db.Catalog
        if (kept != null) {
            c = kept.catalog ?: return false
            trail.addAll(kept.trail)
        } else {
            val state = saved ?: return false
            val id = state.getLong(KEY_CATALOG, -1L)
            c = db.catalogs().firstOrNull { it.id == id } ?: return false
            val urls = state.getStringArrayList(KEY_URLS).orEmpty(); val titles = state.getStringArrayList(KEY_TITLES).orEmpty()
            urls.forEachIndexed { i, u -> trail.add(u to titles.getOrElse(i) { c.name }) }
        }
        catalog = c
        val f = kept?.feed
        when {
            f != null && trail.isNotEmpty() -> { feed = f; showFeed(f); scrollOnceLaidOut(kept?.scrollY ?: 0) }
            trail.isNotEmpty() -> load(trail.last().first, push = false)
            else -> open(c)
        }
        return true
    }

    /** The list at [y] from its first frame: set as it is laid out, before it is drawn, so the panel shows it once. */
    private fun scrollOnceLaidOut(y: Int) {
        if (y <= 0) return
        scroll.viewTreeObserver.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() { scroll.viewTreeObserver.removeOnGlobalLayoutListener(this); scroll.scrollTo(0, y) }
        })
    }

    /** A page still loading has nowhere to go. A download still finishing goes on: its book is added, and a toast says so. */
    override fun onDestroy() { gen++; super.onDestroy() }

    /** Gone, or going: a result that arrives now must not touch the window (a dialog on it crashes the app). */
    private fun gone() = isFinishing || isDestroyed

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            trail.size > 1 -> { trail.removeAt(trail.size - 1); load(trail.last().first, push = false) }
            // a catalog opened from the search's results: back to them, as they were
            catalog != null && results != null -> { catalog = null; trail.clear(); feed = null; gen++; loading = false; results?.let { showResults(it) } }
            catalog != null -> { catalog = null; trail.clear(); feed = null; showCatalogs(); swapped() }
            // from the search's results back to the list of catalogs, where the search field is
            searched != null -> { searched = null; results = null; showCatalogs(); swapped() }
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    /** The page was swapped for another: one clean once it is drawn, as the shelf's swaps are (2026-09-24, on ghosting). */
    private fun swapped() { scroll.scrollTo(0, 0); PanelClean.changed(this, com.bookedos.reader.epd.UpdateQuality.CLEAN) }

    /** The status line, or a page More added below: a partial of the page under the header, asked for by the screen. */
    private fun changedPart() = PanelClean.changed(this, com.bookedos.reader.epd.UpdateQuality.TEXT, pageArea()) { pageArea() }

    /** Under the header to the foot, cut to just under nine tenths of the panel's height (a partial that tall is not sent). */
    private fun pageArea(): android.graphics.Rect? {
        if (!head.isLaidOut) return null
        val top = IntArray(2).also { head.getLocationOnScreen(it) }[1] + head.height
        val h = window.decorView.height
        return android.graphics.Rect(0, top, window.decorView.width, minOf(h, top + h * 9 / 10 - 1))
    }

    private fun setHeader(title: String, vararg actions: View) {
        head.removeAllViews()
        val h = Design.header(this, title) { onBackPressed() }
        actions.forEach { h.addView(it) }
        head.addView(h)
    }

    // ------------------------------------------------------------------ the list of catalogs

    private fun showCatalogs() {
        // a catalog still loading from before Back must not write its error, or a "Back to catalogs" button, here
        gen++; loading = false; moreLoading = false; moreButton = null
        val cats = db.catalogs()
        setHeader("Web Catalog", Design.IconButton(this, Design.Icon.ADD, 22f, Design.TAP_DP, Design.TAP_DP).apply { contentDescription = "Add a catalog"; setOnClickListener { editCatalog(null) } })
        status.visibility = View.GONE
        body.removeAllViews()
        if (cats.isEmpty()) {
            body.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(Design.dp(context, 40f), Design.dp(context, 70f), Design.dp(context, 40f), 0)
                addView(Design.IconButton(context, Design.Icon.GLOBE, 40f, 56f, 56f).apply { isClickable = false; isEnabled = false })
                addView(Design.text(context, "No catalogs yet", 17f, 500).apply { setPadding(0, Design.dp(context, 16f), 0, Design.dp(context, 6f)); gravity = Gravity.CENTER })
                addView(Design.text(context, "Calibre, Project Gutenberg or any OPDS address.", 13.5f, 400, Design.SECONDARY).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.3f) })
                addView(Design.pillButton(context, "Add Project Gutenberg", null, false) { db.addCatalog("Project Gutenberg", "https://www.gutenberg.org/ebooks.opds/", "", ""); showCatalogs() }
                    .apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(context, 50f)).apply { topMargin = Design.dp(context, 28f) } })
                addView(Design.pillButton(context, "Add a catalog", null, true) { editCatalog(null) }
                    .apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(context, 50f)).apply { topMargin = Design.dp(context, 10f) } })
            })
            return
        }
        body.addView(searchField(cats, ""))
        body.addView(Design.sectionLabel(this, "Your catalogs"))
        for (c in cats) {
            body.addView(Design.choiceRow(this, c.name, c.url.removePrefix("https://").removePrefix("http://").take(60), "", false) { open(c) }
                .apply { setOnLongClickListener { catalogMenu(c); true } })
            body.addView(Design.rowRule(this))
        }
    }

    private fun catalogMenu(c: Db.Catalog) {
        Design.dialog(this).setTitle(c.name).setItems(arrayOf("Edit", "Remove")) { _, i ->
            if (i == 0) editCatalog(c) else { db.deleteCatalog(c.id); searchLinks.remove(c.id); showCatalogs() }
        }.show()
    }

    private fun editCatalog(c: Db.Catalog?) {
        fun field(hint: String, value: String, password: Boolean = false, url: Boolean = false) = SteadyEdit(this).apply {
            this.hint = hint; setText(value); setTextColor(Design.DIALOG_INK); setHintTextColor(Design.SECONDARY)
            inputType = when { password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; url -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI; else -> InputType.TYPE_CLASS_TEXT }
            maxLines = 1; isSingleLine = true
        }
        val name = field("Name", c?.name ?: ""); val url = field("Address (http://192.168.1.10:8080/opds)", c?.url ?: "", url = true)
        val user = field("Username (if the server asks)", c?.user ?: ""); val pass = field("Password", c?.pass ?: "", password = true)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(Design.dp(context, 20f), Design.dp(context, 8f), Design.dp(context, 20f), 0); addView(name); addView(url); addView(user); addView(pass) }
        Design.dialog(this).setTitle(if (c == null) "Add a catalog" else "Edit catalog").setView(box)
            .setPositiveButton(if (c == null) "Add" else "Save") { _, _ ->
                var u = url.text.toString().trim(); if (u.isNotEmpty() && !u.contains("://")) u = "http://$u"
                val n = name.text.toString().trim().ifBlank { u.removePrefix("https://").removePrefix("http://").substringBefore('/') }
                if (u.isBlank()) { toast("An address is needed"); return@setPositiveButton }
                // an address changed: its search is read again from it
                if (c == null) db.addCatalog(n, u, user.text.toString().trim(), pass.text.toString()) else { db.updateCatalog(c.id, n, u, user.text.toString().trim(), pass.text.toString()); searchLinks.remove(c.id) }
                showCatalogs()
            }.setNegativeButton("Cancel", null).show()
    }

    // ------------------------------------------------------------------ browsing

    private fun open(c: Db.Catalog) { catalog = c; trail.clear(); load(c.url, push = true, title = c.name) }

    private fun load(url: String, push: Boolean, title: String = "") {
        val c = catalog ?: return
        val g = ++gen
        loading = true; feed = null
        setHeader(if (push && title.isNotEmpty()) title else trail.lastOrNull()?.second ?: c.name)
        status.text = "Loading…"; status.visibility = View.VISIBLE
        body.removeAllViews()
        changedPart()
        Thread {
            val r = try { Result.success(Opds.fetch(url, c.user, c.pass)) } catch (e: Exception) { Result.failure(e) }
            runOnUiThread {
                if (g != gen || gone()) return@runOnUiThread
                loading = false
                r.onSuccess { f ->
                    if (push) trail.add(url to (title.ifBlank { f.title.ifBlank { c.name } }))
                    else if (trail.isNotEmpty()) trail[trail.size - 1] = url to trail.last().second
                    // a page of its own: cleaned once it is drawn
                    feed = f; showFeed(f); swapped()
                }.onFailure { e ->
                    status.text = when (e) {
                        is Opds.HttpError -> if (e.code == 401) "This catalog wants a username and password. Long-press it in the list to add them." else "The catalog answered with HTTP ${e.code}."
                        is java.net.UnknownHostException -> "That address could not be found. Is the device on the right Wi-Fi?"
                        is java.net.ConnectException, is java.net.SocketTimeoutException -> "No answer from the server. Is it running, and is the port right?"
                        else -> "Could not read the catalog: ${e.message ?: e.javaClass.simpleName}"
                    }
                    if (trail.isEmpty()) body.addView(Design.pillButton(this, if (results != null) "Back to the results" else "Back to catalogs", null, false) { onBackPressed() }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(context, 50f)).apply { setMargins(Design.dp(context, 20f), Design.dp(context, 20f), Design.dp(context, 20f), 0) } })
                }
            }
        }.start()
    }

    private fun showFeed(f: Opds.Feed) {
        val c = catalog ?: return
        status.visibility = View.GONE
        moreLoading = false; moreButton = null
        val actions = ArrayList<View>()
        if (f.search != null) actions.add(Design.IconButton(this, Design.Icon.SEARCH, 22f, Design.TAP_DP, Design.TAP_DP).apply { setOnClickListener { promptSearch(f.search) } })
        setHeader(trail.lastOrNull()?.second ?: c.name, *actions.toTypedArray())
        body.removeAllViews()
        if (f.entries.isEmpty()) { body.addView(Design.sheetNote(this, "Nothing here.")); return }
        addRows(f.entries)
        addMore(f.next)
    }

    private fun addRows(entries: List<Opds.Entry>) {
        for (e in entries) {
            when {
                e.isBook -> body.addView(bookRow(e, catalog ?: return))
                e.navigation != null -> body.addView(Design.choiceRow(this, e.title, e.summary.take(90), "", false) { load(e.navigation.href, push = true, title = e.title) })
                else -> body.addView(Design.choiceRow(this, e.title, e.summary.take(90), "", false, checkable = false, chevron = false) {})
            }
            body.addView(Design.rowRule(this))
        }
    }

    private fun addMore(next: String?) {
        if (next == null) return
        moreButton = Design.pillButton(this, "More", null, false) { loadMore(next) }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(context, 50f)).apply { setMargins(Design.dp(context, 20f), Design.dp(context, 16f), Design.dp(context, 20f), Design.dp(context, 24f)) } }
        body.addView(moreButton)
    }

    /**
     * The next page of a paginated feed, appended below what is already on screen: only its own rows go in (the rows
     * above are left as they are, not built again), under a new More, and an entry already shown is not shown twice.
     * One page at a time: More gives no pressed look on this panel and a page takes a second or two, so a second tap
     * came easily, and it appended the same page again.
     */
    private fun loadMore(url: String) {
        val c = catalog ?: return
        if (moreLoading) return
        moreLoading = true
        val g = gen
        status.text = "Loading more…"; status.visibility = View.VISIBLE; changedPart()
        Thread {
            val r = try { Result.success(Opds.fetch(url, c.user, c.pass)) } catch (e: Exception) { Result.failure(e) }
            runOnUiThread {
                if (g != gen || gone()) return@runOnUiThread
                moreLoading = false
                status.visibility = View.GONE
                r.onSuccess { more ->
                    val cur = feed ?: return@onSuccess
                    val (merged, fresh) = Opds.append(cur, more)
                    feed = merged
                    moreButton?.let { body.removeView(it) }; moreButton = null
                    addRows(fresh)
                    addMore(merged.next)
                    changedPart()
                }.onFailure { toast("Could not load more: ${it.message}") }
            }
        }.start()
    }

    /**
     * A book in a catalog: its title, author and formats, and a tag with the catalog's name (2026-09-24: "results
     * with a tag by its source name given (for example, Project Gutenberg)"); the download button, and its summary on a tap.
     */
    private fun bookRow(e: Opds.Entry, c: Db.Catalog): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(Design.dp(context, 20f), Design.dp(context, 12f), Design.dp(context, 20f), Design.dp(context, 12f))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(Design.text(context, e.title, 15.5f, 500).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
            if (e.author.isNotEmpty()) addView(Design.text(context, e.author, 13f, 400, Design.SECONDARY).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, Design.dp(context, 3f), 0, 0) })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, Design.dp(context, 6f), 0, 0)
                addView(tag(c.name))
                addView(Design.text(context, e.files.mapNotNull { Opds.extFor(it.type) }.distinct().joinToString("  ·  ") { it.uppercase() }, 12f, 400, Design.TERTIARY).apply { setPadding(Design.dp(context, 10f), 0, 0, 0) })
            })
        })
        addView(Design.roundOutlineButton(context, Design.Icon.DOWNLOAD, true) { download(e, c) }.apply { (layoutParams as LinearLayout.LayoutParams).leftMargin = Design.dp(context, 12f); contentDescription = "Get ${e.title}" })
        isClickable = true; setOnClickListener { if (e.summary.isNotBlank()) Design.dialog(context).setTitle(e.title).setMessage(e.summary).setPositiveButton("Get") { _, _ -> download(e, c) }.setNegativeButton("Close", null).show() else download(e, c) }
    }

    /** A catalog's name as a tag: small, in ink, in a thin outline. */
    private fun tag(name: String): View = Design.text(this, name, 11.5f, 500).apply {
        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; maxWidth = Design.dp(context, 220f)
        setPadding(Design.dp(context, 8f), Design.dp(context, 3f), Design.dp(context, 8f), Design.dp(context, 3f))
        background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = Design.dpf(context, 6f); setColor(Design.PAPER); setStroke(Design.dp(context, 1f), Design.INK) }
    }

    // ------------------------------------------------------------------ searching every catalog

    /** Every catalog's search, from the list of catalogs: one field, the search key asks them all in turn. */
    private fun searchField(cats: List<Db.Catalog>, words: String): View {
        val f = Design.field(this, if (cats.size == 1) "Search ${cats.single().name}" else "Search your catalogs", Design.Icon.SEARCH)
        Design.fieldEdit(f).apply {
            setText(words)
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { v, _, event ->
                if (event != null && event.action != android.view.KeyEvent.ACTION_DOWN) return@setOnEditorActionListener true
                (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0)
                val q = v.text.toString().trim()
                if (q.isEmpty()) { if (searched != null) { searched = null; results = null; showCatalogs(); swapped() } } else searchAll(q)
                true
            }
        }
        f.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(this, 48f)).apply {
            setMargins(Design.dp(this@CatalogActivity, 20f), Design.dp(this@CatalogActivity, 14f), Design.dp(this@CatalogActivity, 20f), 0)
        }
        return f
    }

    /**
     * [q] in every catalog that has a search (its root feed names it), one after another, then what was found, each with
     * its catalog's tag, on one page: one repaint for the lot. A book to download, or, as Project Gutenberg answers (seen
     * 2026-09-24: its results are each book's own page, after "Authors" and "Subjects"), a page to open in its catalog.
     * A catalog that could not be asked is said above them.
     */
    private fun searchAll(q: String) {
        val cats = db.catalogs()
        if (cats.isEmpty()) return
        // [searched] only once its results show: a search dropped on the way (a catalog opened, one edited) left it set,
        // and Back then took one press more (review, S8)
        val g = ++gen
        status.text = "Searching…"; status.visibility = View.VISIBLE; changedPart()
        Thread {
            val found = ArrayList<Pair<Db.Catalog, Opds.Entry>>(); val missed = ArrayList<String>()
            for (c in cats) {
                if (g != gen) return@Thread
                runOnUiThread { if (g == gen && !gone()) { status.text = "Searching ${c.name}…"; changedPart() } }
                try {
                    val link = searchLinks[c.id] ?: Opds.fetch(c.url, c.user, c.pass).search?.also { searchLinks[c.id] = it }
                    val url = link?.let { Opds.searchUrl(it, q, c.user, c.pass) }
                    if (url == null) missed += "${c.name} has no search to ask."
                    else found += Opds.fetch(url, c.user, c.pass).entries.filter { it.isBook || it.navigation != null }.map { c to it }
                } catch (e: Exception) {
                    missed += "${c.name} could not be searched (" + (if (e is Opds.HttpError) "HTTP ${e.code}" else "no connection") + ")."
                }
            }
            runOnUiThread {
                if (g != gen || gone() || catalog != null) return@runOnUiThread
                showResults(Results(q, found, missed).also { results = it })
            }
        }.start()
    }

    /** The search's page: the field with its words, what was found, each tagged with its catalog; Back returns to the list. */
    private fun showResults(r: Results) {
        searched = r.q
        setHeader("Web Catalog", Design.IconButton(this, Design.Icon.ADD, 22f, Design.TAP_DP, Design.TAP_DP).apply { contentDescription = "Add a catalog"; setOnClickListener { editCatalog(null) } })
        status.visibility = View.GONE
        body.removeAllViews()
        body.addView(searchField(db.catalogs(), r.q))
        body.addView(Design.sectionLabel(this, "Results for “${r.q}”  ·  ${r.found.size}"))
        if (r.missed.isNotEmpty()) body.addView(Design.sheetNote(this, r.missed.joinToString(" ")))
        if (r.found.isEmpty()) body.addView(Design.sheetNote(this, "Nothing found for “${r.q}”."))
        for ((c, e) in r.found) { body.addView(if (e.isBook) bookRow(e, c) else pageRow(e, c)); body.addView(Design.rowRule(this)) }
        swapped()
    }

    /** A page in a catalog's results (a book's own page, "Authors"): its title, its line, its catalog's tag; a tap opens it there. */
    private fun pageRow(e: Opds.Entry, c: Db.Catalog): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(Design.dp(context, 20f), Design.dp(context, 12f), Design.dp(context, 20f), Design.dp(context, 12f))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(Design.text(context, e.title, 15.5f, 500).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
            val line = e.author.ifBlank { e.summary }.trim()
            if (line.isNotEmpty()) addView(Design.text(context, line, 13f, 400, Design.SECONDARY).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, Design.dp(context, 3f), 0, 0) })
            addView(LinearLayout(context).apply { setPadding(0, Design.dp(context, 6f), 0, 0); addView(tag(c.name)) })
        })
        addView(ImageView(context).apply { setImageDrawable(Design.IconDrawable(Design.Icon.CHEVRON_RIGHT, Design.dp(context, 20f), Design.TERTIARY)); layoutParams = LinearLayout.LayoutParams(Design.dp(context, 20f), Design.dp(context, 20f)).apply { leftMargin = Design.dp(context, 12f) } })
        isClickable = true; contentDescription = "${e.title}, in ${c.name}"
        setOnClickListener { val nav = e.navigation ?: return@setOnClickListener; catalog = c; trail.clear(); load(nav.href, push = true, title = e.title) }
    }

    private fun download(e: Opds.Entry, c: Db.Catalog) {
        val link = e.files.firstOrNull { Opds.openable(it) } ?: run { toast("No format this reader opens"); return }
        // A book this link brought in before is said at once: it used to be downloaded again in full first.
        db.bookByUri(link.href)?.let { already(it.id); return }
        if (!downloading.add(link.href)) { toast("Still downloading ${e.title}"); return }
        val name = Opds.fileName(e, link)
        status.text = "Downloading ${e.title}…"; status.visibility = View.VISIBLE
        Thread {
            val tmp = File(cacheDir, "opds-${System.nanoTime()}-$name")
            val result = try {
                // the status line at most once a second: each change is a panel update
                var shownAt = 0L
                Opds.download(link.href, c.user, c.pass, tmp) { done, total ->
                    val now = android.os.SystemClock.uptimeMillis()
                    if (now - shownAt >= PROGRESS_MS) { shownAt = now; runOnUiThread { if (!gone() && downloading.contains(link.href)) { status.text = "Downloading ${e.title}… ${done / 1024} KB" + (if (total > 0) " of ${total / 1024} KB" else ""); changedPart() } } }
                }
                // moved into the library, not copied: the bytes are written once
                importer.importFile(tmp, displayName = name, sourceUri = link.href, move = true).also { r ->
                    if (r is Importer.Result.Added) try {
                        com.bookedos.reader.data.LibraryMetadata(db).put(r.id, "OPDS",
                            com.bookedos.reader.data.Metadata(subjects=e.subjects, synopsis=e.description))
                    } catch (_: Exception) { android.util.Log.w("Reader", "Catalog metadata unavailable") }
                }
            } catch (ex: Exception) { Importer.Result.Failed(name, ex.message ?: ex.javaClass.simpleName) } finally { tmp.delete() }
            runOnUiThread {
                downloading.remove(link.href)
                // closed while it came: the book is in the library all the same, and a toast (no window needed) says so
                if (gone()) {
                    when (result) {
                        is Importer.Result.Added -> toast("Added ${result.title} to your library")
                        is Importer.Result.Exists -> toast("${e.title} is already in your library")
                        is Importer.Result.Skipped -> toast("${result.name}: ${result.why}")
                        is Importer.Result.Failed -> toast("${result.name}: ${result.why}")
                    }
                    return@runOnUiThread
                }
                if (!loading && !moreLoading && downloading.isEmpty()) { status.visibility = View.GONE; changedPart() }
                when (result) {
                    is Importer.Result.Added -> Design.dialog(this).setTitle("Added to your library").setMessage(result.title).setPositiveButton("Open") { _, _ -> BookOpener.open(this, result.id) }.setNegativeButton("Keep browsing", null).show()
                    is Importer.Result.Exists -> already(result.id)
                    is Importer.Result.Skipped -> toast("${result.name}: ${result.why}")
                    is Importer.Result.Failed -> toast("${result.name}: ${result.why}")
                }
            }
        }.start()
    }

    private fun already(id: Long) {
        Design.dialog(this).setTitle("Already in your library").setPositiveButton("Open") { _, _ -> BookOpener.open(this, id) }.setNegativeButton("Close", null).show()
    }

    private fun promptSearch(searchLink: String) {
        val c = catalog ?: return
        val input = SteadyEdit(this).apply { hint = "Title or author"; setTextColor(Design.DIALOG_INK); inputType = InputType.TYPE_CLASS_TEXT; setPadding(Design.dp(context, 16f), Design.dp(context, 16f), Design.dp(context, 16f), Design.dp(context, 16f)) }
        Modal.show(Design.dialog(this).setTitle("Search this catalog").setView(input).setPositiveButton("Search") { _, _ ->
            val q = input.text.toString().trim(); if (q.isEmpty()) return@setPositiveButton
            status.text = "Searching…"; status.visibility = View.VISIBLE
            Thread {
                val url = try { Opds.searchUrl(searchLink, q, c.user, c.pass) } catch (_: Exception) { null }
                runOnUiThread {
                    // left the catalog (or the screen) while the search link was read: nothing to search in now
                    if (gone() || catalog !== c) return@runOnUiThread
                    if (url == null) { status.visibility = View.GONE; toast("This catalog's search could not be used") } else load(url, push = true, title = "\"$q\"")
                }
            }.start()
        }.setNegativeButton("Cancel", null), input)
    }

    private fun toast(s: String) = PanelClean.toast(this, s)

    private companion object {
        /** The download's progress line changes at most this often. */
        const val PROGRESS_MS = 1000L
        /** Each catalog's search link, by its id, once its root feed has been read: kept for the app's run. */
        val searchLinks = java.util.concurrent.ConcurrentHashMap<Long, String>()
        const val KEY_CATALOG = "catalog"; const val KEY_URLS = "trail_urls"; const val KEY_TITLES = "trail_titles"
    }
}
