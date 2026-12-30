// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/** How a fixed-layout (PDF, image) book is viewed. Per book, JSON in books.pdf_view. */
data class PdfView(
    /** "fit-width", "fit-page", or "zoom" with [zoom] */
    var mode: String = "fit-page",
    var zoom: Float = 1f,
    /** crop margins by this fraction of the auto-detected content box; 0 = off */
    var crop: Boolean = false,
) {
    fun toJson(): String = JSONObject().put("mode", mode).put("zoom", zoom).put("crop", crop).toString()
    companion object {
        fun fromJson(s: String): PdfView = try {
            if (s.isBlank()) PdfView() else JSONObject(s).let { PdfView(it.optString("mode", "fit-page"), it.optDouble("zoom", 1.0).toFloat(), it.optBoolean("crop", false)) }
        } catch (_: Exception) { PdfView() }
    }
}

/** A folder looked through for new books each time the app opens ([Prefs.checkedFolders]): its tree URI and its name. */
data class CheckedFolder(val uri: String, val name: String)

class Prefs(context: Context) {
    private val app: Context = context.applicationContext
    private val p: SharedPreferences = app.getSharedPreferences("reader", Context.MODE_PRIVATE)

    // A handoff records recency only. An internal open supersedes this timestamp.
    fun externalOpen(id: Long, timestamp: Long) = p.edit().putLong("externalOpen:$id", timestamp).apply()
    fun openedExternally(book: Db.Book) = book.opened > 0 && p.getLong("externalOpen:${book.id}", 0) == book.opened

    // Keep existing Trial users' choices during an in-place update. New installs stay opt-in.
    private val upgradingTrial
        get() = app.packageName == "com.bookedos.reader.librarytrial" && p.contains("experimentalState")

    // IDs increase monotonically. Keep the ribbon cutoff separate from dates and reading state.
    internal var initialImportThrough: Long
        get() = p.getLong("initialImportThrough", -1L)
        set(value) = p.edit().putLong("initialImportThrough", value).apply()

    /** Older Trial installs predate batch tracking. Treat their existing shelf as the starting set. */
    internal fun initialShelf(books: List<Db.Book>): Long {
        val saved = initialImportThrough
        if (saved >= 0 || !upgradingTrial) return saved
        val last = books.maxOfOrNull { it.id } ?: 0L
        initialImportThrough = last
        return last
    }

    var onlineBookDetails: Boolean
        get() = p.getBoolean("onlineBookDetails", upgradingTrial)
        set(value) = p.edit().putBoolean("onlineBookDetails", value).apply()

    var liftDarkCovers: Boolean
        get() = p.getBoolean("liftDarkCovers", true)
        set(value) = p.edit().putBoolean("liftDarkCovers", value).apply()

    var readerChoice: String
        get() = p.getString("readerChoice", null) ?: "BookedReader"
        set(value) = p.edit().putString("readerChoice", value).apply()

    internal fun folderCategory(folder: String): String? =
        p.getString("libraryFolder:$folder", null)?.takeIf { it in Categories.names }

    internal fun setFolderCategory(folder: String, category: String?) {
        require(category == null || category in Categories.names)
        p.edit().putString("libraryFolder:$folder", category).apply()
    }

    internal var libraryState: String
        get() = p.getString("libraryStateV2", null)
            ?: (if (upgradingTrial) p.getString("experimentalState", null) else null)
            ?: "{}"
        set(value) = p.edit().putString("libraryStateV2", value).apply()

    var typography: Typography
        get() = Typography.fromJson(p.getString("typography", "") ?: "") ?: Typography()
        set(v) = p.edit().putString("typography", v.toJson()).apply()

    /**
     * How the shelf shows its books (2026-09-24): "list" (rows, a small cover, the default), "grid" (large covers
     * with their details) or "compact" (text only). The shelf's tabs, and "libraryTab" with them, are gone.
     */
    var libraryView: String
        get() = p.getString("libraryView", "list")?.takeIf { it in VIEWS } ?: "list"
        set(v) = p.edit().putString("libraryView", v).apply()

    /**
     * The grid's status chip on each cover ("24% COMPLETED", "UNREAD"), on by default; switched off in Settings (the owner,
     * 2026-09-24: "This can be disabled in the settings if the end users desires to turn off"), the grid says it in words.
     */
    var coverStatus: Boolean
        get() = p.getBoolean("coverStatus", true)
        set(v) = p.edit().putBoolean("coverStatus", v).apply()

    /**
     * The folders looked through for new books each time the app opens, in the order they were added (2026-09-24:
     * "If they select folder, there's an option they can select to auto refresh on opening the app"): each by its tree
     * URI, whose read grant was kept when it was picked, and the name it had then.
     */
    var checkedFolders: List<CheckedFolder>
        get() = try {
            val a = org.json.JSONArray(p.getString("checkedFolders", "[]") ?: "[]")
            (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { o -> o.optString("uri").takeIf { it.isNotBlank() }?.let { CheckedFolder(it, o.optString("name")) } } }
        } catch (_: org.json.JSONException) { emptyList() }
        set(v) = p.edit().putString("checkedFolders", org.json.JSONArray().apply {
            v.distinctBy { it.uri }.forEach { put(org.json.JSONObject().put("uri", it.uri).put("name", it.name)) }
        }.toString()).apply()

    /** [uri] is looked through each time the app opens, under [name]; a folder already there keeps its place and takes the name. */
    fun checkFolder(uri: String, name: String) {
        val now = checkedFolders
        checkedFolders = if (now.any { it.uri == uri }) now.map { if (it.uri == uri) CheckedFolder(uri, name) else it } else now + CheckedFolder(uri, name)
    }

    /** [uri] is no longer looked through. Its books stay on the shelf. */
    fun uncheckFolder(uri: String) { checkedFolders = checkedFolders.filter { it.uri != uri } }

    /**
     * Books taken off the shelf, so that a folder's check on opening leaves them where they are (a book removed would be
     * back the next time the app opened): each by its address (data/Importer.canonical) and size, "address|size" (a
     * different file saved later under the same name is not left out), and by its bytes, "size:print" in [removedPrints]
     * (the same file reached in the folder under another address, picked first through Downloads, say). Picking one again
     * (the file, or a folder it is in) brings it back, and its address is dropped from here ([docsBack]).
     */
    val removedDocs: Set<String> get() = strings("removedDocs")
    val removedPrints: Set<String> get() = strings("removedPrints")
    fun docRemoved(address: String, size: Long, print: String?) {
        val e = p.edit()
        if (address.startsWith("content:")) e.putStringSet("removedDocs", removedDocs + "$address|$size")
        if (print != null) e.putStringSet("removedPrints", removedPrints + "$size:$print")
        e.apply()
    }
    /** The print of a book taken off the shelf, read after its address was kept ([docRemoved]). */
    fun removedPrint(size: Long, print: String) = docRemoved("", size, print)
    fun isRemoved(address: String, size: Long) = "$address|$size" in removedDocs
    /** A book of exactly [size] bytes was taken off the shelf: a document of that size is worth reading for its print. */
    fun removedSize(size: Long) = size >= 0 && removedPrints.any { it.startsWith("$size:") }
    fun isRemovedPrint(size: Long, print: String) = "$size:$print" in removedPrints

    /**
     * [addresses] picked again by hand (the files, or a folder they are in): no longer left out of a check, whether they
     * were taken off the shelf or could not be added before ([failedDocs]).
     */
    fun docsBack(addresses: Collection<String>) {
        if (addresses.isEmpty()) return
        val heads = addresses.toSet()
        fun keep(set: Set<String>) = set.filterTo(HashSet()) { it.substringBefore('|') !in heads }
        val removed = removedDocs; val failed = failedDocs
        val r = keep(removed); val f = keep(failed)
        if (r.size != removed.size || f.size != failed.size) p.edit().putStringSet("removedDocs", r).putStringSet("failedDocs", f).apply()
    }

    /**
     * Documents in a checked folder found, by their bytes, to be a book already on the shelf under another address (the
     * same file picked earlier through Downloads, say), by [com.bookedos.reader.data.Importer.Found.key]: a check passes
     * over them rather than copying them in again each time the app opens, only to find the copy the same.
     */
    val knownCopies: Set<String> get() = strings("knownCopies")
    fun copyKnown(key: String) { p.edit().putStringSet("knownCopies", knownCopies + key).apply() }

    /**
     * Documents in a checked folder that could not be added (a file the engine cannot open, a Kindle format it cannot
     * read), by their keys: not copied in and tried again each time the app opens. The same file changed (another size
     * or date) is tried again, and so is one picked by hand ([docsBack]).
     */
    val failedDocs: Set<String> get() = strings("failedDocs")
    fun docFailed(key: String) { p.edit().putStringSet("failedDocs", failedDocs + key).apply() }

    /**
     * The document a folder's check is adding now, written before it is opened and cleared after: one still named here
     * when the next check starts was being added as the app died (an engine crash), and is taken as failed rather than
     * opened again, which would crash the app at every opening.
     */
    var tryingDoc: String?
        get() = p.getString("tryingDoc", null)
        @android.annotation.SuppressLint("ApplySharedPref")
        set(v) { p.edit().apply { if (v == null) remove("tryingDoc") else putString("tryingDoc", v) }.commit() }

    private fun strings(key: String): Set<String> = p.getStringSet(key, emptySet())?.toSet() ?: emptySet()

    /** The shelf's source filter: "" for every source, else a source's key ("local", "libby", "web"; ui/ShelfItems.kt). */
    var shelfSource: String
        get() = p.getString("shelfSource", "") ?: ""
        set(v) = p.edit().putString("shelfSource", v).apply()

    /** Library sort key: "recent", "opened", "title", "author", "added". */
    var librarySort: String
        get() = p.getString("librarySort", "recent") ?: "recent"
        set(v) = p.edit().putString("librarySort", v).apply()

    /** A flash-clean of the panel every N page turns (0 = never). Ghost clearing on an e-ink panel. */
    var cleanEvery: Int
        // 0 = never; the choices are 1 to 10 page turns (2026-10-01; they were 4, 8, 16 and 32, and a stored 16
        // or 32 reads as 10, the longest now offered)
        get() = p.getInt("cleanEvery", 8).let { if (it > 10) 10 else if (it < 0) 0 else it }
        set(v) = p.edit().putInt("cleanEvery", v).apply()

    /** The count automatic cleaning goes back to when its switch is turned on again (Settings, Screen). */
    var cleanEveryLast: Int
        get() = p.getInt("cleanEveryLast", 0).let { last -> if (last in 1..10) last else cleanEvery.let { if (it in 1..10) it else 8 } }
        set(v) = p.edit().putInt("cleanEveryLast", v.coerceIn(1, 10)).apply()

    /** Volume keys turn pages. */
    var volumeKeysTurnPages: Boolean
        get() = p.getBoolean("volumeKeys", true)
        set(v) = p.edit().putBoolean("volumeKeys", v).apply()

    /**
     * A tap on the page turns it: the left third back, the right third forward, the middle third shows the options.
     * On or off only; how the taps act is fixed (2026-09-27: "just on or off and the options are not
     * adjustable, just have what we set as the default in how it acts"). Off, any tap shows the options, and the
     * pages turn by the side buttons and swipes.
     */
    var tapTurnsPages: Boolean
        get() = p.getBoolean("tapTurns", true)
        set(v) = p.edit().putBoolean("tapTurns", v).apply()

    /**
     * The volume buttons (the Go 7's side buttons) turn pages (2026-10-09: "change how it says side buttons to turn
     * the pages to volume button to turn the pages and there's the toggle whether it's on or off"). Off, they are the
     * volume buttons in this app too: the display service reads this key from this file (reader_btn_pref) and stops
     * sending them as page keys, and the reading screens leave the volume keys to the system.
     */
    var volumeTurnsPages: Boolean
        get() = p.getBoolean("volumeTurnsPages", true)
        set(v) = p.edit().putBoolean("volumeTurnsPages", v).apply()

    /** Directory (a document tree URI) holding StarDict dictionaries, or empty. */
    var dictionaryDir: String
        get() = p.getString("dictionaryDir", "") ?: ""
        set(v) = p.edit().putString("dictionaryDir", v).apply()

    var showProgressLine: Boolean
        get() = p.getBoolean("progressLine", true)
        set(v) = p.edit().putBoolean("progressLine", v).apply()

    /**
     * Dark App: the whole app, pages included, in white ink on true black. A dark page is cleaned as a light one is, by
     * the every-N flash-clean ([cleanEvery]); it no longer flashes on every turn (2026-09-22).
     */
    var darkMode: Boolean
        get() = when (theme) { THEME_SYSTEM -> systemNight(); THEME_DARK -> true; else -> false }
        set(v) { theme = if (v) THEME_DARK else THEME_LIGHT }

    /**
     * Theme (Settings, 2026-10-20: "Light, Dark, and System Default"): [THEME_LIGHT], [THEME_DARK], or
     * [THEME_SYSTEM], the system's own Dark theme as it stands (Battery Saver's included), followed as it changes. Choosing
     * Light or Dark on the Text sheet ([darkMode]) names a palette and leaves System default. Before this setting the
     * app had Dark App on or off: that value is the theme when none is saved.
     */
    var theme: String
        get() = p.getString("theme", null) ?: if (p.getBoolean("darkMode", false)) THEME_DARK else THEME_LIGHT
        set(v) = p.edit().putString("theme", v).putBoolean("darkMode", v == THEME_DARK).apply()
    private fun systemNight(): Boolean =
        (app.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES

    /**
     * The clock and the battery on the status line: drawn on the minute (false, as before), or only with the next page
     * or when the menu opens (true), so a page at rest is left alone (Status line settings, "Updates").
     */
    var clockWithTurns: Boolean
        get() = p.getBoolean("clockWithTurns", false)
        set(v) = p.edit().putBoolean("clockWithTurns", v).apply()

    /** "Keep the page on": minutes the reading screens keep the screen on after the last touch; 0 is the system's timeout. */
    var keepPageOnMinutes: Int
        get() = p.getInt("keepPageOn", 0)
        set(v) = p.edit().putInt("keepPageOn", v).apply()

    /** "Quiet while reading": Do Not Disturb while a book is open and in front (ui/Quiet.kt). Needs the person's grant. */
    var quietWhileReading: Boolean
        get() = p.getBoolean("quietWhileReading", false)
        set(v) = p.edit().putBoolean("quietWhileReading", v).apply()

    /**
     * The status line (data/StatusLayout.kt), as one JSON string. The first read on a device that has none builds it
     * from the old settings below and stores it, so everything stays where it was; nothing writes the old keys any more.
     */
    var statusLayout: StatusLayout
        get() {
            val json = p.getString("statusLayout", null)
            // Read several times a page turn and once a minute by the clock (sweep of 2026-09-26): the stored JSON is parsed
            // once while it stays the same, and each read gets its own copy, since a StatusLayout is changed in place
            // (move, remove, setTone) by the status line settings.
            layoutSeen?.let { (seenJson, seen) -> if (seenJson == json) return seen.copy() }
            val parsed = StatusLayout.parse(json)
                ?: return StatusLayout.migrate(showClock, showTitle, showChapter, bottomSlots).also { statusLayout = it }
            statusLayoutParses.incrementAndGet()
            if (json != null) layoutSeen = json to parsed.copy()
            return parsed
        }
        set(v) = p.edit().putString("statusLayout", v.toJson()).apply()

    // The old status line settings (until 2026-09-23), read only to build the first statusLayout: clock, title and
    // chapter at the top; the bottom line as every item in the user's order, the first three that were on taking left,
    // centre and right.
    private val showClock: Boolean get() = p.getBoolean("showClock", true)
    private val showTitle: Boolean get() = p.getBoolean("showTitle", true)
    private val showChapter: Boolean get() = p.getBoolean("showChapter", false)
    private val bottomOrder: List<String>
        get() = (p.getString("bottomOrder", null) ?: "page,percent,chapter,book,clock,title").split(',').filter { it in OLD_BOTTOM }.let { it + OLD_BOTTOM.filter { k -> k !in it } }
    private val bottomOn: Set<String>
        get() = (p.getString("bottomOn", null) ?: "page,percent").split(',').filter { it in OLD_BOTTOM }.toSet()
    /** the old bottom items placed, in slot order: left, centre, right */
    private val bottomSlots: List<String> get() { val on = bottomOn; return bottomOrder.filter { it in on }.take(3) }

    companion object {
        /** The stored status line JSON last parsed, and what it parsed to (kept unchanged: readers get copies). */
        @Volatile private var layoutSeen: Pair<String, StatusLayout>? = null
        /** How many times a stored status line has been parsed, for the tests. */
        internal val statusLayoutParses = AtomicInteger()
        const val THEME_LIGHT = "light"; const val THEME_DARK = "dark"; const val THEME_SYSTEM = "system"
        /** The themes as Settings lists them: the saved value and its name. */
        val THEMES = listOf(THEME_LIGHT to "Light", THEME_DARK to "Dark", THEME_SYSTEM to "System default")
        private val OLD_BOTTOM = listOf("page", "percent", "chapter", "book", "clock", "title")
        /** Per-turn values not yet written (one map for the process: every Prefs sees the same pending values, see flush). */
        private val pending = HashMap<String, Any>()
        /** The shelf's views, in the order its View menu lists them. */
        val VIEWS = listOf("list", "grid", "compact")
    }

    /**
     * The furthest page reached in a book, as page, page count of that layout, and the page's text anchor. The furthest
     * page and the pace move with nearly every turn; each used to be written to the preferences file at once (two
     * rewrites of the whole file per turn, 2026-10-19). They are kept here and written by [flush], which the reading
     * screens call as they pause; readers of the values see the pending ones first.
     */
    fun furthest(bookId: Long): Triple<Int, Int, String> = synchronized(pending) {
        Triple(pending["far.$bookId"] as? Int ?: p.getInt("far.$bookId", -1), pending["farn.$bookId"] as? Int ?: p.getInt("farn.$bookId", 0), pending["fara.$bookId"] as? String ?: p.getString("fara.$bookId", "") ?: "")
    }
    fun setFurthest(bookId: Long, page: Int, pages: Int, anchor: String) = synchronized(pending) { pending["far.$bookId"] = page; pending["farn.$bookId"] = pages; pending["fara.$bookId"] = anchor }

    /** Reading pace per book: seconds for the whole book at the current pace (layout-independent), and how many turns fed it. */
    fun pace(bookId: Long): Pair<Float, Int> = synchronized(pending) {
        (pending["pace.$bookId"] as? Float ?: p.getFloat("pace.$bookId", 0f)) to (pending["pacen.$bookId"] as? Int ?: p.getInt("pacen.$bookId", 0))
    }
    fun setPace(bookId: Long, secondsPerBook: Float, samples: Int) = synchronized(pending) { pending["pace.$bookId"] = secondsPerBook; pending["pacen.$bookId"] = samples }

    /** Writes the values the turns left here ([setFurthest], [setPace]) in one go: nothing to do when there are none. */
    fun flush() = synchronized(pending) {
        if (pending.isEmpty()) return@synchronized
        val e = p.edit()
        for ((k, v) in pending) when (v) { is Int -> e.putInt(k, v); is Float -> e.putFloat(k, v); is String -> e.putString(k, v) }
        pending.clear(); e.apply()
    }

    var lastBook: Long
        get() = p.getLong("lastBook", -1)
        set(v) = p.edit().putLong("lastBook", v).apply()
}
