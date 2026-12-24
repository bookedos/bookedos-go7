// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.ui

import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.*
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.core.widget.doAfterTextChanged
import com.bookedos.reader.data.*
import com.bookedos.reader.plugin.libby.Covers
import com.bookedos.reader.plugin.libby.Shelf
import java.util.concurrent.Executors
import java.util.concurrent.Future
import org.json.JSONObject

/** Main-thread view state. Only the current snapshot, search and visible page may publish. */
internal class LibraryController(
    a: LibraryActivity,
    private val db: Db,
    private val prefs: Prefs,
    saved: Bundle?,
    private val bind: (View, ShelfItem) -> Unit,
    private val addBooks: () -> Unit,
) : LibraryViews(a) {
    private val catalog = BookLookup(a.cacheDir)
    private val online = Executors.newSingleThreadExecutor()
    private var pendingLookup: Future<*>? = null
    private var ratingsChanged = false

    private val repo = LibraryRepository(a.applicationContext, db)
    private val metadata = LibraryMetadata(db)
    private val importer = Importer(a.applicationContext, db)
    private val jobs = Executors.newSingleThreadExecutor()
    private val indexing = Executors.newSingleThreadExecutor()
    private val art = Executors.newSingleThreadExecutor()
    private var loading: Future<*>? = null
    private var searching: Future<*>? = null
    private var drawing: Future<*>? = null
    private var revision = 0
    private var filterRevision = 0
    @Volatile private var frame = 0
    @Volatile private var closed = false
    private var started = false
    private var shelf: Shelf? = null
    private var books = emptyList<LibraryEntry>()
    private var searched = emptyList<LibraryEntry>()
    private var collections = emptyList<Db.Collection>()
    internal var results = emptyList<LibraryEntry>()
        private set

    private val state = runCatching { JSONObject(prefs.libraryState) }.getOrDefault(JSONObject())
    private var scope = Scope.from(state)
    private var draft = saved?.getString("filters")?.let { Scope.from(JSONObject(it)) }
    private var selection = saved?.getLongArray("selection")?.toMutableSet()
    private var imports = saved?.getLongArray("imports")?.toSet()
    private val columns = listOf("format", "category", "series", "my_rating", "rating", "added")
    private var comparison =
        state.optString("column", if (state.optBoolean("categoryColumn")) "category" else "format")
    private var editing = false
    private var invalid: String? = null
    private val action =
        button("Add books") { if (selection == null) addBooks() else editSelection() }
    private val fieldsButton = button("Fields") { showFields() }
    private val matchesLine = row()
    private val matchCount = label("", 16)
    private var restoreAnchor = saved?.getString("restoreAnchor")
    // Upgrade the previous factory order only. Keep other saved sort chains intact.
    private val oldDefault = state.optString("sort") == "-opened,-added"
    private var order =
        if (oldDefault) listOf("-recent") else state.optString("sort", "-recent").split(",")
    private var latestTime = state.optLong("latestTime", 0L)
    private var latestId = state.optLong("latestId", 0L)
    private var table = state.optBoolean("table")
    private var anchor = if (oldDefault) "" else state.optString("anchor")
    private var page = 0
    private var capacity = 1
    private var bookCount = 0
    private var positions = emptyMap<String, Int>()
    private var originalQuery: String? = if (imports != null) state.optString("query") else null
    private var validSearch = saved?.getString("importSearch") ?: state.optString("query")
    private val history = saved?.getStringArrayList("about") ?: arrayListOf()
    private var focusKey = saved?.getString("focus")
    private var detailScroll: InkScroll? = null
    private val heading = row()
    private val controls = row()
    private val footer = row()
    private val field = EditText(a)
    private val message = label("", 15)
    private val viewport = LibraryPage(a, ::turn)
    val pageArea: View
        get() = detailScroll ?: viewport

    private val resized = Runnable { if (history.isEmpty()) render() }
    private val library = column()
    val root =
        FrameLayout(a).apply {
            setBackgroundColor(paper)
            addView(library)
        }
    private val details = LibraryDetails(a, metadata, ::mutate)
    private val menus = LibraryMenus(a)
    private val names =
        mapOf(
            "recent" to "Recent",
            "opened" to "Last opened",
            "added" to "Date added",
            "series_index" to "Series number",
            "my_rating" to "My rating",
            "rating" to "Catalog rating",
            "date" to "Publication date",
        )
    private val lastPage
        get() = ((results.size - 1) / capacity).coerceAtLeast(0)

    private fun sortName(field: String) = names[field] ?: field.replaceFirstChar { it.uppercase() }

    private fun arrow(field: String) = if (field.startsWith("-")) " ↓" else " ↑"

    init {
        // The Activity reserves the status bar. Android 15+ also draws beneath navigation.
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars =
                insets.getInsets(
                    WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout()
                )
            val ime = insets.getInsets(WindowInsets.Type.ime()).bottom
            val typed = ime > 0 && field.hasFocus() && history.isEmpty()
            if (typed != editing) {
                editing = typed
                if (!editing && ime == 0) field.clearFocus()
                updateSearch()
            }
            view.setPadding(
                bars.left,
                0,
                bars.right,
                maxOf(if (typed) ime else 0, if (bars.bottom > 0) bars.bottom + dp(8) else 0),
            )
            insets
        }
        val search = row()
        field.apply {
            typeface = sans
            textSize = 17f
            setTextColor(ink)
            setHintTextColor(muted)
            background = null
            setSingleLine()
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            setText(validSearch)
            setOnEditorActionListener { _, _, _ ->
                hideKeyboard()
                true
            }
        }
        val clear = icon(Design.Icon.CLOSE, "Clear search") { field.setText("") }
        fun updateClear() {
            clear.visibility = if (field.text.isNullOrEmpty()) View.GONE else View.VISIBLE
        }
        updateClear()
        field.doAfterTextChanged {
            updateClear()
            try {
                val q = it.toString().trim()
                LibraryQuery(q).parse()
                validSearch = q
                invalid = null
                message.visibility = View.GONE
                filter(true)
            } catch (e: IllegalArgumentException) {
                invalid = e.message.orEmpty() + " · Showing previous results"
                showMessage(invalid!!)
            }
        }
        search.addView(
            icon(Design.Icon.SEARCH, "Search books") {
                field.requestFocus()
                a.getSystemService(InputMethodManager::class.java)
                    ?.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
            }
        )
        search.addView(field, weight())
        search.addView(clear)
        search.addView(fieldsButton)
        action.background = frame()
        search.addView(action)
        matchesLine.addView(matchCount, weight())
        matchesLine.addView(button("Show results") { hideKeyboard() })
        matchesLine.visibility = View.GONE
        message.visibility = View.GONE
        library.addView(heading)
        library.addView(search, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
        library.addView(message)
        library.addView(matchesLine)
        library.addView(controls)
        library.addView(rule())
        library.addView(viewport, fill())
        library.addView(rule())
        library.addView(footer, -1, dp(50))
        library.isFocusableInTouchMode = true
        library.requestFocus()
        root.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or, _ ->
            if (r - l != or - ol) {
                margins()
                header()
                toolbar()
            }
        }
        viewport.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            // Changing the child list inside a layout pass can strand table rows at
            // zero size when the keyboard hides. Render against the final viewport.
            if (r - l != or - ol || b - t != ob - ot) {
                viewport.removeCallbacks(resized)
                viewport.post(resized)
            }
        }
        margins()
        header()
        toolbar()
        viewport.addView(label("Loading library…", 18, serif))
    }

    private fun margins() {
        field.hint = if (narrow) "Search" else "Title, author or subject"
        fieldsButton.setPadding(dp(8), 0, dp(if (narrow) 9 else 17), 0)
        val inset = dp(if (narrow) 6 else 12)
        action.setPadding(inset, 0, inset, 0)
        val side = dp(if (narrow) 10 else 20)
        library.setPadding(side, 0, side, 0)
    }

    private fun header() {
        heading.removeAllViews()
        heading.addView(label("Library", if (narrow) 21 else 27, serif).limit(), weight())
        heading.addView(
            button(if (selection == null) "Select" else "Cancel") {
                    selection = if (selection == null) mutableSetOf() else null
                    header()
                    render()
                }
                .apply {
                    contentDescription =
                        if (selection == null) "Select books" else "Cancel selection"
                    if (narrow) {
                        textSize = 14f
                        setPadding(0, 0, 0, 0)
                    } else setPadding(dp(8), 0, dp(15), 0)
                }
        )
        for ((title, isTable) in listOf("Covers" to false, "Table" to true)) {
            heading.addView(
                column().apply {
                    addView(
                        button(title) {
                                if (table != isTable) {
                                    table = isTable
                                    header()
                                    toolbar()
                                    render()
                                }
                            }
                            .apply {
                                setPadding(dp(4), 0, dp(4), 0)
                                isSelected = isTable == table
                            }
                    )
                    addView(
                        View(a).apply { setBackgroundColor(if (isTable == table) ink else paper) },
                        -1,
                        dp(2),
                    )
                },
                dp(
                    if (narrow) (60 * scale).toInt().coerceAtMost(86)
                    else (78 * scale).toInt().coerceAtMost(102)
                ),
                -2,
            )
        }
        heading.addView(
            icon(Design.Icon.SETTINGS, "Settings") {
                a.startActivity(Intent(a, SettingsActivity::class.java))
            }
        )
    }

    private fun showFields() {
        hideKeyboard()
        menus.search { term ->
            field.setText((field.text.toString().trim() + " " + term).trim())
            field.setSelection(field.length())
        }
    }

    private fun updateSearch() {
        heading.visibility = if (editing) View.GONE else View.VISIBLE
        matchesLine.visibility = if (editing) View.VISIBLE else View.GONE
        controls.visibility = if (editing) View.GONE else View.VISIBLE
        footer.visibility = if (editing) View.GONE else View.VISIBLE
        action.visibility = if (editing) View.GONE else View.VISIBLE
        matchCount.text =
            when (results.size) {
                0 -> "No matching books"
                1 -> "1 match"
                else -> "${results.size} matches"
            }
    }

    private fun filters(initial: Scope = scope) {
        hideKeyboard()
        menus.filters(initial, searched, collections, { draft = it }) {
            scope = it
            filter(true)
        }
    }

    private fun toolbar() {
        controls.removeAllViews()
        if (imports != null) {
            controls.addView(button("Added this time   ×") { leaveImports() }, weight())
            return
        }
        val labels = scope.labels(collections)
        val tag = labels.joinToString(" · ")
        controls.addView(
            button(tag.ifEmpty { "Categories" }) { filters() }
                .limit()
                .apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    contentDescription = if (tag.isBlank()) "Categories" else "Filters, $tag"
                },
            weight(),
        )
        if (scope.status.isNotBlank() || scope.category.isNotBlank())
            controls.addView(
                button("×") {
                        scope = scope.copy(status = "", category = "")
                        filter(true)
                    }
                    .apply {
                        contentDescription = "Clear categories"
                        textSize = 26f
                    }
            )
        if (table)
            controls.addView(
                button("Columns") {
                    val options = columns.map { if (it == "added") "Date added" else sortName(it) }
                    Design.dialog(a)
                        .setTitle("Compare by")
                        .setSingleChoiceItems(
                            options.toTypedArray(),
                            columns.indexOf(comparison),
                        ) { d, i ->
                            comparison = columns[i]
                            d.dismiss()
                            render()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            )
        val title = order.first().removePrefix("-")
        controls.addView(
            button(
                    (if (narrow && sortName(title).length > 8) "Sort" else sortName(title)) +
                        arrow(order.first())
                ) {
                    menus.sortMenu(order, ::sortName, ::sort)
                }
                .apply {
                    if (!narrow) setPadding(dp(13), 0, dp(5), 0)
                    contentDescription =
                        "Sort by " +
                            order.joinToString(", then ") {
                                sortName(it.removePrefix("-")) +
                                    if (it.startsWith("-")) " descending" else " ascending"
                            }
                }
        )
    }

    private fun sort(key: String) {
        order = if (key.isBlank()) listOf("-recent") else LibraryQuery.promote(order, key)
        filter(true)
        val offered = if (key == "series_index") "series" else key
        if (table && offered in columns && comparison != offered) {
            Design.dialog(a)
                .setTitle("Show ${sortName(offered)} in the table?")
                .setMessage(
                    "Replace the ${sortName(comparison)} column. Your sort order stays the same."
                )
                .setPositiveButton("Show column") { _, _ ->
                    comparison = offered
                    render()
                }
                .setNegativeButton("Keep column", null)
                .show()
        }
    }

    private fun showMessage(s: String) {
        message.text = s
        message.visibility = View.VISIBLE
    }

    private fun hideKeyboard() {
        a.getSystemService(InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(field.windowToken, 0)
        field.clearFocus()
    }

    private val ko = KoProgress(a)
    private val retrySave = Runnable { syncProgress(false) }

    // Do not rebuild an open About view, which would discard the current scroll position.
    fun catalogChanged() {
        if (history.isEmpty()) refresh(shelf) else ratingsChanged = true
    }

    fun checkProgress() {
        if (!ko.connected) return
        syncProgress(true)
        root.removeCallbacks(retrySave)
        root.postDelayed(retrySave, 1600L)
    }

    private fun syncProgress(backfill: Boolean) {
        if (closed) return
        indexing.submit {
            if (ko.sync(db, backfill) { !closed }) a.runOnUiThread { refresh(shelf) }
        }
    }

    fun refresh(current: Shelf?) {
        if (closed) return
        shelf = current
        val id = ++revision
        loading?.cancel(false)
        loading =
            jobs.submit {
                try {
                    val rows = repo.load(current)
                    val groups = db.collections()
                    a.runOnUiThread {
                        if (!closed && id == revision) {
                            books = rows
                            collections = groups
                            filter(false)
                            if (!started) {
                                started = true
                                indexing.submit {
                                    try {
                                        metadata.backfill({ !closed }) {
                                            a.runOnUiThread { refresh(shelf) }
                                        }
                                        if (!closed) BookDetailsJob.schedule(a.applicationContext)
                                    } catch (_: Exception) {
                                        errorMessage(
                                            "Indexing paused. Reopen the library to retry."
                                        )
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                    errorMessage("Could not load the library. Reopen to retry.")
                }
            }
    }

    private fun errorMessage(s: String) =
        a.runOnUiThread { if (!closed) PanelClean.toast(a, s, long = true) }

    private fun filter(reset: Boolean) {
        val id = ++filterRevision
        val source = books
        val added = imports
        val spec = if (added == null) scope else Scope()
        val sort = order
        val match = LibraryQuery(validSearch).parse()
        searching?.cancel(false)
        searching =
            jobs.submit {
                val candidates =
                    source.filter { (added == null || it.item.localId in added) && match(it) }
                val sorted = LibraryQuery.sorted(candidates.filter(spec::matches), sort)
                val byKey = sorted.indices.associateBy { sorted[it].key }
                val count = sorted.count { it.item !is ShelfItem.LibbyHold }
                a.runOnUiThread {
                    if (closed || id != filterRevision) return@runOnUiThread
                    // Only jump for a newer matching book. Rotation, metadata edits and About
                    // should leave the reader on the same page.
                    val head = sorted.firstOrNull()?.item
                    val follow =
                        added == null &&
                            sort.firstOrNull() == "-recent" &&
                            head?.newerThan(latestTime, latestId) == true
                    if (added == null) {
                        latestTime = head?.recent ?: 0L
                        latestId = head?.localId ?: 0L
                    }
                    if (reset || follow) {
                        anchor = ""
                        page = 0
                        focusKey = null
                    } else if (anchor.isNotEmpty() && anchor !in byKey) {
                        val keys = byKey.keys
                        anchor =
                            results
                                .drop(page * capacity)
                                .firstOrNull { it.key in keys }
                                ?.key
                                .orEmpty()
                    }
                    searched = candidates
                    results = sorted
                    positions = byKey
                    bookCount = count
                    updateSearch()
                    if (draft != null && !restoredDraft) {
                        restoredDraft = true
                        filters(draft!!)
                    }
                    toolbar()
                    render()
                }
            }
    }

    private var restoredDraft = draft == null

    private fun persist() {
        prefs.libraryState =
            scope
                .json()
                .put("table", table)
                .put("column", comparison)
                .put("sort", order.joinToString(","))
                .put("anchor", restoreAnchor ?: anchor)
                .put("latestTime", latestTime)
                .put("latestId", latestId)
                .put("query", originalQuery ?: validSearch)
                .toString()
    }

    fun save(out: Bundle) {
        persist()
        draft?.let { out.putString("filters", it.json().toString()) }
        selection?.let { out.putLongArray("selection", it.toLongArray()) }
        imports?.let {
            out.putLongArray("imports", it.toLongArray())
            out.putString("restoreAnchor", restoreAnchor)
            out.putString("importSearch", validSearch)
        }
        out.putStringArrayList("about", history)
        out.putString("focus", focusKey)
    }

    fun close() {
        root.removeCallbacks(retrySave)
        viewport.removeCallbacks(resized)
        closed = true
        loading?.cancel(false)
        searching?.cancel(false)
        drawing?.cancel(false)
        pendingLookup?.cancel(true)
        online.shutdownNow()
        jobs.shutdown()
        indexing.shutdown()
        art.shutdown()
    }

    private fun mutate(change: () -> Unit) = saveChange("Could not save this change.", change)

    private fun saveChange(failure: String, change: () -> Unit) {
        jobs.submit {
            try {
                change()
                a.runOnUiThread { refresh(shelf) }
            } catch (_: Exception) {
                errorMessage(failure)
            }
        }
    }

    fun showAdded(ids: List<Long>) {
        if (imports == null) {
            restoreAnchor = anchor
            originalQuery = validSearch
        }
        imports = ids.toSet()
        history.clear()
        field.setText("")
        filter(true)
    }

    private fun leaveImports() {
        imports = null
        anchor = restoreAnchor.orEmpty()
        restoreAnchor = null
        val query = originalQuery.orEmpty()
        originalQuery = null
        field.setText(query)
        filter(false)
    }

    private fun editSelection() {
        val ids = selection?.toSet().orEmpty()
        if (ids.isEmpty()) return
        val batch = LibraryBatch(db)
        fun commit(change: () -> () -> Unit) {
            selection = null
            header()
            render()
            mutate {
                val undo = change()
                a.runOnUiThread {
                    if (!closed && !a.isFinishing)
                        Design.dialog(a)
                            .setTitle("Updated ${ids.size} books")
                            .setPositiveButton("Done", null)
                            .setNegativeButton("Undo") { _, _ -> mutate(undo) }
                            .show()
                }
            }
        }
        val hidden = ids.size - results.count { it.item.localId in ids }
        val actions = listOf("Add to collection", "Replace categories", "Select all matching books")
        Design.dialog(a)
            .setTitle(
                "${ids.size} selected" + if (hidden > 0) " · $hidden outside these results" else ""
            )
            .setItems(actions.toTypedArray()) { _, i ->
                when (i) {
                    0 -> {
                        val groups = collections
                        Design.pickDialog(
                            a,
                            "Add to collection",
                            groups.map { it.name } + "New collection…",
                        ) { j ->
                            if (j < groups.size) commit { batch.collect(ids, groups[j].id) }
                            else {
                                val input =
                                    EditText(a).apply {
                                        hint = "Collection name"
                                        setSingleLine()
                                        setTextColor(Design.DIALOG_INK)
                                    }
                                Design.dialog(a)
                                    .setTitle("New collection")
                                    .setView(input)
                                    .setPositiveButton("Add") { _, _ ->
                                        val name = input.text.toString().trim()
                                        if (name.isNotBlank())
                                            commit {
                                                val group = db.addCollection(name)
                                                if (group < 0)
                                                    batch.collect(
                                                        ids,
                                                        db.collections()
                                                            .first { it.name == name }
                                                            .id,
                                                    )
                                                else {
                                                    val revert = batch.collect(ids, group)
                                                    val undo: () -> Unit = {
                                                        revert()
                                                        if (db.booksIn(group).isEmpty())
                                                            db.deleteCollection(group)
                                                    }
                                                    undo
                                                }
                                            }
                                    }
                                    .setNegativeButton("Cancel", null)
                                    .show()
                            }
                        }
                    }
                    1 ->
                        Design.pickDialog(
                            a,
                            "Replace categories for ${ids.size} books",
                            Categories.names,
                        ) { j ->
                            val category = Categories.names[j]
                            Design.dialog(a)
                                .setTitle(category)
                                .setMessage(
                                    "Replace all categories for ${ids.size} selected books? You can undo this change."
                                )
                                .setPositiveButton("Replace") { _, _ ->
                                    commit { batch.categorize(ids, category) }
                                }
                                .setNegativeButton("Cancel", null)
                                .show()
                        }
                    else -> {
                        selection?.addAll(results.map { it.item.localId }.filter { it > 0 })
                        render()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun bindEntry(v: View, e: LibraryEntry) {
        val selected = selection
        if (selected == null) {
            bind(v, e.item)
            return
        }
        val id = e.item.localId
        v.isSelected = id in selected
        v.contentDescription =
            e.item.title +
                when {
                    id == 0L -> ", unavailable for editing"
                    v.isSelected -> ", selected"
                    else -> ", select"
                }
        if (v.isSelected)
            v.foreground =
                android.graphics.drawable.GradientDrawable().apply { setStroke(dp(3), ink) }
        if (id > 0)
            v.setOnClickListener {
                if (!selected.add(id)) selected.remove(id)
                render()
            }
    }

    private fun render() {
        if (closed || !started) return
        val token = ++frame
        pendingLookup?.cancel(true)
        drawing?.cancel(false)
        val detail = history.lastOrNull()?.let { key -> books.firstOrNull { it.key == key } }
        if (detail != null) {
            showAbout(detail, token)
            return
        }
        history.clear()
        detailScroll = null
        if (root.childCount > 1) root.removeViewAt(1)
        library.visibility = View.VISIBLE
        if (viewport.width <= 0 || viewport.height <= 0) return
        val n = selection?.size ?: 0
        action.text = if (selection == null) "Add books" else "Edit ($n)"
        action.isEnabled = selection == null || n > 0
        action.contentDescription = if (selection == null) "Add books" else "Edit $n selected books"
        val rowsOnly = table || editing
        val landscape =
            a.resources.configuration.orientation ==
                android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val cols =
            when {
                rowsOnly -> 1
                narrow || scale > 1.15f -> 2
                landscape -> 4
                else -> 3
            }
        val headingHeight = if (table && !editing) dp(48) else 0
        val minRow =
            if (rowsOnly) dp(((if (narrow) 85 else 64) * scale).toInt())
            else dp((208 * scale).toInt())
        val maxRows = if (rowsOnly) (if (landscape) 4 else 7) else (if (landscape) 1 else 2)
        val rows = ((viewport.height - headingHeight) / minRow).coerceIn(1, maxRows)
        capacity = rows * cols
        val pos = positions[anchor] ?: -1
        page = (if (pos < 0) page else pos / capacity).coerceIn(0, lastPage)
        val visible = results.dropPage(page, capacity)
        if (pos < 0) anchor = visible.firstOrNull()?.key.orEmpty()
        persist()
        fun display(covers: List<Bitmap?>) {
            viewport.removeAllViews()
            if (editing && (visible.isEmpty() || viewport.height < dp((56 * scale).toInt()))) {
                // Count and Show results stay immediately below the search input.
            } else if (visible.isEmpty()) {
                val empty = books.isEmpty()
                viewport.addView(
                    column().apply {
                        gravity = Gravity.CENTER
                        addView(
                            label(if (empty) "No books yet" else "No matching books", 24, serif)
                        )
                        addView(
                            label(
                                    if (empty) "Choose a file, folder or catalog."
                                    else
                                        (scope.labels(collections) + validSearch)
                                            .filter(String::isNotBlank)
                                            .joinToString(" · ")
                                )
                                .limit(2)
                        )
                        addView(
                            button(if (empty) "Add books" else "Clear search and filters") {
                                    if (empty) addBooks()
                                    else {
                                        if (imports == null) scope = Scope()
                                        field.setText("")
                                    }
                                }
                                .apply {
                                    if (empty) {
                                        setBackgroundColor(ink)
                                        setTextColor(paper)
                                    }
                                }
                        )
                    },
                    fill(),
                )
            } else if (rowsOnly) {
                if (!editing) viewport.addView(tableLine(null), -1, headingHeight)
                for (e in visible) {
                    viewport.addView(rule())
                    viewport.addView(
                        tableLine(e),
                        -1,
                        ((viewport.height - headingHeight) / rows - 1).coerceAtLeast(1),
                    )
                }
            } else {
                val showStatus = prefs.coverStatus
                val now = System.currentTimeMillis()
                visible.chunked(cols).forEachIndexed { r, entries ->
                    viewport.addView(
                        row().apply {
                            for (i in 0 until cols) {
                                val e = entries.getOrNull(i)
                                val tile =
                                    if (e == null) View(a)
                                    else
                                        column().apply {
                                            setPadding(dp(5), dp(9), dp(5), dp(5))
                                            bindEntry(this, e)
                                            tag = e.key
                                            isFocusable = true
                                            val ribbon = if (showStatus) e.ribbon(now) else null
                                            if (ribbon != null)
                                                contentDescription = "$contentDescription, $ribbon"
                                            addView(jacket(e, covers[r * cols + i], ribbon), fill())
                                            addView(caption(e) { openAbout(e) }, -1, -2)
                                        }
                                addView(tile, LinearLayout.LayoutParams(0, -1, 1f))
                            }
                        },
                        -1,
                        viewport.height / rows,
                    )
                }
            }
            pager()
            if (!field.hasFocus())
                focusKey?.let { key -> viewport.findViewWithTag<View>(key)?.requestFocus() }
        }
        if (rowsOnly || visible.isEmpty()) display(emptyList())
        else {
            val width = viewport.width / cols
            drawing =
                art.submit {
                    val bitmaps = visible.map { if (closed) null else bitmap(it, width) }
                    a.runOnUiThread { if (!closed && token == frame) display(bitmaps) }
                }
        }
    }

    private fun tableLine(e: LibraryEntry?): View =
        row().apply {
            val column = comparison
            fun cell(key: String, value: String, w: Float) {
                val v =
                    if (e == null)
                        button(
                                (when (key) {
                                    "added" -> "Added"
                                    "rating" -> "Catalog"
                                    else -> sortName(key)
                                }) +
                                    if (order.first().removePrefix("-") == key) arrow(order.first())
                                    else ""
                            ) {
                                sort(key)
                            }
                            .limit()
                    else label(value, if (key == "title") 19 else 16).limit(2)
                v.setPadding(
                    if (key == "title" && selection != null) dp(7) else 0,
                    0,
                    dp(if (key == "title") 13 else 8),
                    0,
                )
                v.gravity =
                    (if (key == "status" || key == "my_rating") Gravity.END else Gravity.START) or
                        Gravity.CENTER_VERTICAL
                if (key == "my_rating" && e != null && e.data.rating > 0) {
                    v.text = e.data.rating.toString()
                    v.contentDescription = "My rating, ${e.data.rating} of 5 stars"
                    val star =
                        a.getDrawable(com.bookedos.reader.R.drawable.personal_rating)!!.mutate()
                    star.setTint(ink)
                    star.setBounds(0, 0, dp(16), dp(16))
                    v.compoundDrawablePadding = dp(3)
                    v.setCompoundDrawablesRelative(null, null, star, null)
                }
                // Keep a complete status word at large font sizes even in split-screen.
                if (key == "status" && (narrow || editing)) {
                    val width =
                        listOf("Finished", "Reading", "Unknown", "Status ↓")
                            .maxOf { v.paint.measureText(it) }
                            .toInt() + dp(11)
                    addView(v, width, -2)
                } else addView(v, weight(w))
            }
            if (e != null) {
                bindEntry(this, e)
                tag = e.key
                isFocusable = true
            }
            val extra = e?.column(column).orEmpty()
            if ((narrow || editing) && e != null) {
                addView(
                    column().apply {
                        setPadding(if (selection != null) dp(7) else 0, 0, dp(10), 0)
                        addView(label(e.item.title, 19).limit(2))
                        addView(
                            label(
                                    listOf(e.item.author, extra)
                                        .filter { it.isNotEmpty() && it != "—" }
                                        .joinToString(" · "),
                                    15,
                                )
                                .limit()
                        )
                    },
                    weight(3f),
                )
            } else {
                cell("title", e?.item?.title.orEmpty(), if (narrow) 3f else 2.25f)
                if (!narrow) {
                    cell("author", e?.item?.author.orEmpty(), 1.42f)
                    cell(column, extra, if (column == "my_rating") 1.48f else 1.18f)
                }
            }
            cell("status", e?.rereadPercent?.let { "Read\n$it%" } ?: e?.progress.orEmpty(), 1f)
            if (e != null) addView(about(e) { openAbout(e) }, dp((48 * scale).toInt()), dp(48))
            else
                addView(
                    label("About", 15).apply { gravity = Gravity.CENTER },
                    dp((48 * scale).toInt()),
                    -2,
                )
        }

    private fun pager() {
        footer.removeAllViews()
        if (results.isEmpty()) return
        fun side(text: String, dir: Int, available: Boolean) {
            footer.addView(
                button(text) { turn(dir) }
                    .apply {
                        isEnabled = available
                        contentDescription = if (dir < 0) "Previous page" else "Next page"
                        if (!available) setTextColor(Design.SECONDARY)
                    },
                weight(),
            )
        }
        side(if (narrow) "‹" else "‹  Previous", -1, page > 0)
        val count = bookCount
        val holds = results.size - count
        val summary =
            if (narrow) " · $count" + if (holds > 0) " + $holds holds" else ""
            else
                "   ·   $count ${if(count==1) "book" else "books"}" +
                    if (holds == 0) "" else " + $holds on hold"
        footer.addView(
            button("${page+1} / ${lastPage+1}$summary") {
                    val primary = order.first().removePrefix("-")
                    val letters = linkedMapOf<String, Int>()
                    if (primary in listOf("title", "author"))
                        results.forEachIndexed { index, book ->
                            book.sortField(primary)?.firstOrNull()?.let {
                                letters.putIfAbsent(it.uppercase(), index / capacity + 1)
                            }
                        }
                    menus.jump(lastPage + 1, letters) { go(it - 1) }
                }
                .apply {
                    contentDescription =
                        "Page ${page+1} of ${lastPage+1}. $count books, $holds on hold. Jump to page"
                }
        )
        side(if (narrow) "›" else "Next  ›", 1, page < lastPage)
    }

    private fun go(index: Int) {
        if (index !in 0..lastPage) return
        anchor = results.getOrNull(index * capacity)?.key.orEmpty()
        focusKey = null
        page = index
        render()
    }

    private fun turn(dir: Int) {
        go(page + dir)
    }

    fun key(event: KeyEvent): Boolean {
        if (editing || !a.hasWindowFocus()) return false
        val dir =
            when (event.keyCode) {
                KeyEvent.KEYCODE_PAGE_UP -> -1
                KeyEvent.KEYCODE_PAGE_DOWN -> 1
                else -> return false
            }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
            detailScroll?.pageBy(dir) ?: turn(dir)
        return true
    }

    private fun bitmap(e: LibraryEntry, width: Int): Bitmap? {
        val file =
            when (val item = e.item) {
                is ShelfItem.Book -> importer.displayCover(item.book.id)
                is ShelfItem.LibbyLoan -> Covers(a).file(item.loan.info.id)
                is ShelfItem.LibbyHold -> Covers(a).file(item.hold.info.id)
            }
        return try {
            CoverCache.get(file, width)?.let {
                if (prefs.liftDarkCovers) CoverTone.forInk(it) else it
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun openAbout(e: LibraryEntry) {
        hideKeyboard()
        if (history.isEmpty()) {
            focusKey = e.key
            anchor = e.key
        }
        history += e.key
        render()
    }

    private fun showAbout(e: LibraryEntry, token: Int) {
        val index = positions[e.key] ?: -1
        val related =
            books
                .asSequence()
                .filter {
                    it.key != e.key &&
                        (e.item.author.isNotBlank() && it.item.author == e.item.author ||
                            e.meta.series.isNotBlank() && it.meta.series == e.meta.series)
                }
                .sortedWith(
                    compareBy<LibraryEntry> {
                            if (e.meta.series.isBlank() || it.meta.series != e.meta.series) 2
                            else if ((it.meta.number ?: -1.0) > (e.meta.number ?: -1.0)) 0 else 1
                        }
                        .thenBy { it.meta.number ?: Double.MAX_VALUE }
                        .thenBy { it.item.title }
                )
                .take(6)
                .toList()
        drawing =
            art.submit {
                val id = (e.item as? ShelfItem.Book)?.book?.id
                val description = id?.let(metadata::description)
                val text = description?.first.orEmpty().ifBlank { e.meta.synopsis }
                val reviews = id?.let(metadata::reviews).orEmpty()
                val key =
                    if (prefs.onlineBookDetails)
                        LookupKey.from(e.meta.identifiers, e.item.title, e.item.author)
                    else null
                val cached = key?.let(catalog::cached)
                fun indexRating(result: BookInfo): Boolean {
                    if (id == null || closed || frame != token) return false
                    val score = result.stars.takeIf { it in 1.0..5.0 && result.ratings > 0 }
                    if ((score == null && result.unavailable) || e.data.catalogRating == score)
                        return false
                    return runCatching {
                            metadata.catalogRating(id, e.item.title, e.item.author, score)
                        }
                        .isSuccess
                }
                val updated = cached?.let { indexRating(it.info) } == true
                val bmp = bitmap(e, dp(150))
                a.runOnUiThread {
                    if (closed || token != frame) return@runOnUiThread
                    ratingsChanged = ratingsChanged || updated
                    val screen =
                        details.screen(
                            e,
                            bmp,
                            text,
                            description?.second.orEmpty(),
                            reviews,
                            cached?.info,
                            key != null && cached == null,
                            index,
                            results.size,
                            related,
                            { back() },
                            { dir ->
                                history[history.lastIndex] = results[index + dir].key
                                render()
                            },
                            ::openAbout,
                            bind,
                            { score, report ->
                                jobs.submit {
                                    val success =
                                        runCatching {
                                                ReadingHistory.rate(db, requireNotNull(id), score)
                                            }
                                            .isSuccess
                                    a.runOnUiThread {
                                        if (!closed) {
                                            if (success) {
                                                e.data.rating = score ?: 0
                                                ratingsChanged = true
                                                if (history.isEmpty()) refresh(shelf)
                                                else anchor = e.key
                                            }
                                            if (token == frame) report(success)
                                        }
                                    }
                                }
                            },
                        )
                    detailScroll = screen.scroll
                    if (root.childCount > 1) root.removeViewAt(1)
                    library.visibility = View.INVISIBLE
                    root.addView(screen.view)
                    if (key != null && cached?.fresh != true) {
                        pendingLookup =
                            online.submit {
                                try {
                                    // Ignore a book passed over while paging through About.
                                    Thread.sleep(350)
                                    val result =
                                        catalog.fetch(key, text.isBlank()) {
                                            !closed &&
                                                token == frame &&
                                                prefs.onlineBookDetails &&
                                                !Thread.currentThread().isInterrupted
                                        }
                                    val changed = indexRating(result)
                                    a.runOnUiThread {
                                        if (!closed && token == frame && prefs.onlineBookDetails) {
                                            ratingsChanged = ratingsChanged || changed
                                            screen.update(result)
                                        }
                                    }
                                } catch (_: InterruptedException) {
                                    /* moved on */
                                }
                            }
                    }
                }
            }
    }

    fun back(): Boolean {
        if (history.isEmpty()) {
            if (selection != null) {
                selection = null
                header()
                render()
                return true
            }
            if (imports != null) {
                leaveImports()
                return true
            }
            return false
        }
        history.removeAt(history.lastIndex)
        render()
        if (history.isEmpty() && ratingsChanged) {
            ratingsChanged = false
            refresh(shelf)
        }
        return true
    }
}

internal fun <T> List<T>.dropPage(page: Int, capacity: Int): List<T> {
    val start = (page * capacity).coerceIn(0, size)
    return subList(start, minOf(start + capacity, size))
}
