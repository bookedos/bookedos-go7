// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.data

import android.content.ContentValues
import androidx.core.database.sqlite.transaction
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

/**
 * Everything the reader remembers, in one SQLite file. Plain android.database, no ORM: the schema is
 * five small tables and the queries are simple enough to read.
 *
 *   books        one row per imported document (the content URI, a stable copy path, metadata, progress)
 *   bookmarks    a location in a book with a short label
 *   highlights   a text span in a book with an optional note (the "annotation")
 *   collections  a named group of books
 *   collection_books  membership
 *   plugin_books which plugin a book came from (its reference there, and when its loan ends), see plugin/
 *
 * A "location" is what the engine hands back: for reflowable books the engine's position token (survives a
 * relayout at a new font size), for fixed pages the page index. Both are kept as text.
 */
/** v6 (2026-09-23): books a plugin brought in. A table of its own, not columns on books, whose rows are read by position. */
private const val PLUGIN_BOOKS = "CREATE TABLE IF NOT EXISTS plugin_books (book INTEGER PRIMARY KEY, plugin TEXT NOT NULL, ref TEXT NOT NULL, ends INTEGER NOT NULL DEFAULT 0)"
private const val CATALOGS = "CREATE TABLE IF NOT EXISTS catalogs (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, url TEXT NOT NULL, user TEXT NOT NULL DEFAULT '', pass TEXT NOT NULL DEFAULT '')"

class Db(context: Context) : SQLiteOpenHelper(context.applicationContext, "reader.db", null, 8) {
    private val app = context.applicationContext

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE books (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            uri TEXT UNIQUE NOT NULL,
            path TEXT NOT NULL,
            title TEXT NOT NULL,
            author TEXT NOT NULL DEFAULT '',
            format TEXT NOT NULL,
            size INTEGER NOT NULL DEFAULT 0,
            added INTEGER NOT NULL,
            opened INTEGER NOT NULL DEFAULT 0,
            page INTEGER NOT NULL DEFAULT 0,
            page_count INTEGER NOT NULL DEFAULT 0,
            token INTEGER NOT NULL DEFAULT -1,
            progress REAL NOT NULL DEFAULT 0,
            finished INTEGER NOT NULL DEFAULT 0,
            typography TEXT NOT NULL DEFAULT '',
            pdf_view TEXT NOT NULL DEFAULT '',
            anchor TEXT NOT NULL DEFAULT '',
            text_chars INTEGER NOT NULL DEFAULT 0)""")
        db.execSQL("""CREATE TABLE bookmarks (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            book INTEGER NOT NULL,
            page INTEGER NOT NULL,
            token INTEGER NOT NULL DEFAULT -1,
            label TEXT NOT NULL,
            created INTEGER NOT NULL,
            pages INTEGER NOT NULL DEFAULT 0)""")
        db.execSQL("""CREATE TABLE highlights (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            book INTEGER NOT NULL,
            page INTEGER NOT NULL,
            token INTEGER NOT NULL DEFAULT -1,
            text TEXT NOT NULL,
            quads TEXT NOT NULL,
            note TEXT NOT NULL DEFAULT '',
            created INTEGER NOT NULL,
            anchor TEXT NOT NULL DEFAULT '',
            pages INTEGER NOT NULL DEFAULT 0)""")
        db.execSQL("CREATE TABLE collections (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT UNIQUE NOT NULL)")
        db.execSQL("CREATE TABLE collection_books (collection INTEGER NOT NULL, book INTEGER NOT NULL, PRIMARY KEY (collection, book))")
        db.execSQL(CATALOGS)
        db.execSQL(PLUGIN_BOOKS)
        LibraryMetadata.create(db)
        ReadingHistory.create(db)
        db.execSQL("CREATE INDEX bm_book ON bookmarks(book)")
        db.execSQL("CREATE INDEX hl_book ON highlights(book, page)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.execSQL("ALTER TABLE highlights ADD COLUMN anchor TEXT NOT NULL DEFAULT ''")
        if (oldVersion < 4) db.execSQL(CATALOGS)
        if (oldVersion < 5) db.execSQL("ALTER TABLE books ADD COLUMN text_chars INTEGER NOT NULL DEFAULT 0")   /* visible text, counted once; see data/Pages.kt */
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE books ADD COLUMN anchor TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE bookmarks ADD COLUMN pages INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE highlights ADD COLUMN pages INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 6) db.execSQL(PLUGIN_BOOKS)
        if (oldVersion < 7 && newVersion >= 7) LibraryMetadata.create(db)
        if (oldVersion < 8 && newVersion >= 8) ReadingHistory.upgrade(db)
    }

    // ------------------------------------------------------------------ catalogs (OPDS)

    class Catalog(val id: Long, val name: String, val url: String, val user: String, val pass: String)

    fun catalogs(): List<Catalog> = readableDatabase.query("catalogs", arrayOf("id", "name", "url", "user", "pass"), null, null, null, null, "name COLLATE NOCASE").use { c ->
        ArrayList<Catalog>().also { while (c.moveToNext()) it.add(Catalog(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4))) }
    }
    fun addCatalog(name: String, url: String, user: String, pass: String): Long =
        writableDatabase.insert("catalogs", null, ContentValues().apply { put("name", name); put("url", url); put("user", user); put("pass", pass) })
    fun updateCatalog(id: Long, name: String, url: String, user: String, pass: String) {
        writableDatabase.update("catalogs", ContentValues().apply { put("name", name); put("url", url); put("user", user); put("pass", pass) }, "id=?", arrayOf(id.toString()))
    }
    fun deleteCatalog(id: Long) { writableDatabase.delete("catalogs", "id=?", arrayOf(id.toString())) }

    // ------------------------------------------------------------------ books

    class Book(
        val id: Long, val uri: String, val path: String, var title: String, var author: String,
        val format: String, val size: Long, val added: Long, var opened: Long,
        var page: Int, var pageCount: Int, var token: Long, var progress: Float, var finished: Boolean,
        var typography: String, var pdfView: String, var anchor: String = "", var textChars: Int = 0,
    )

    private fun Cursor.book() = Book(
        getLong(0), getString(1), getString(2), getString(3), getString(4), getString(5), getLong(6), getLong(7),
        getLong(8), getInt(9), getInt(10), getLong(11), getFloat(12), getInt(13) != 0, getString(14), getString(15), getString(16), getInt(17),
    )
    private val bookCols = arrayOf("id", "uri", "path", "title", "author", "format", "size", "added", "opened",
        "page", "page_count", "token", "progress", "finished", "typography", "pdf_view", "anchor", "text_chars")

    /** Retain column positions while omitting reader-only state from the shelf. */
    internal fun libraryBooks(ends: MutableMap<Long, Long>, refs: MutableMap<Long, String>) =
        readableDatabase.rawQuery("""SELECT b.id,b.uri,b.path,b.title,b.author,b.format,b.size,b.added,b.opened,
            b.page,b.page_count,b.token,b.progress,b.finished,'','','',b.text_chars,p.ends,p.ref
            FROM books b LEFT JOIN plugin_books p ON b.id=p.book AND p.plugin='libby'""", null).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val book = c.book()
                    add(book)
                    if (!c.isNull(18)) {
                        ends[book.id] = c.getLong(18)
                        refs[book.id] = c.getString(19)
                    }
                }
            }
        }

    fun books(order: String = "opened DESC, added DESC", where: String? = null, args: Array<String>? = null): List<Book> =
        readableDatabase.query("books", bookCols, where, args, null, null, order).use { c ->
            ArrayList<Book>(c.count).also { while (c.moveToNext()) it.add(c.book()) }
        }

    fun book(id: Long): Book? = readableDatabase.query("books", bookCols, "id=?", arrayOf(id.toString()), null, null, null)
        .use { if (it.moveToFirst()) it.book() else null }

    fun bookByUri(uri: String): Book? = readableDatabase.query("books", bookCols, "uri=?", arrayOf(uri), null, null, null)
        .use { if (it.moveToFirst()) it.book() else null }

    fun search(q: String): List<Book> = books(where = "title LIKE ? OR author LIKE ?", args = arrayOf("%$q%", "%$q%"))

    fun addBook(uri: String, path: String, title: String, author: String, format: String, size: Long): Long =
        writableDatabase.insertWithOnConflict("books", null, ContentValues().apply {
            put("uri", uri); put("path", path); put("title", title); put("author", author)
            put("format", format); put("size", size); put("added", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_IGNORE)

    fun saveTextChars(id: Long, n: Int) {
        writableDatabase.update("books", ContentValues().apply { put("text_chars", n) }, "id=?", arrayOf(id.toString()))
    }

    /** Record an open without changing the saved location, completion flag or annotations. */
    fun recordOpen(id: Long): Long {
        val now = System.currentTimeMillis()
        writableDatabase.update("books", ContentValues().apply { put("opened", now) }, "id=?", arrayOf(id.toString()))
        return now
    }

    fun saveProgress(b: Book, arrived: Boolean = b.pageCount > 1 && b.page == b.pageCount - 1 || b.progress == 1f) {
        writableDatabase.transaction {
            val old = book(b.id) ?: return@transaction
            if (old.opened > b.opened) return@transaction
            val moved = old.progress != b.progress || old.page != b.page
            update("books", ContentValues().apply {
                put("opened", b.opened); put("page", b.page); put("page_count", b.pageCount)
                put("token", b.token); put("anchor", b.anchor); put("progress", b.progress)
            }, "id=?", arrayOf(b.id.toString()))
            ReadingHistory.internal(this, b.id, arrived, moved)
        }
    }

    fun saveFinished(id: Long, finished: Boolean) {
        writableDatabase.transaction { ReadingHistory.decide(this, id, finished) }
    }

    fun saveTypography(id: Long, json: String) {
        writableDatabase.update("books", ContentValues().apply { put("typography", json) }, "id=?", arrayOf(id.toString()))
    }

    fun savePdfView(id: Long, json: String) {
        writableDatabase.update("books", ContentValues().apply { put("pdf_view", json) }, "id=?", arrayOf(id.toString()))
    }

    fun rename(id: Long, title: String, author: String) {
        writableDatabase.transaction(exclusive = false) {
            val old = book(id) ?: return@transaction
            if (old.title == title && old.author == author) return@transaction
            val args = arrayOf(id.toString())
            update("books", ContentValues().apply { put("title", title); put("author", author) }, "id=?", args)
            delete("library_meta", "book=? AND source='Online'", args)
            delete("library_term", "book=? AND source IN ('Online','Catalog')", args)
            execSQL("UPDATE library_meta SET stamp=replace(stamp,':untitled','') WHERE book=? AND source='EPUB'", args)
            Importer(app, this@Db).onlineCover(id).delete()
        }
    }

    fun deleteBook(id: Long) {
        bookmarkWrite {
            val w = writableDatabase; val a = arrayOf(id.toString())
            w.delete("bookmarks", "book=?", a); w.delete("highlights", "book=?", a); w.delete("collection_books", "book=?", a)
            w.delete("plugin_books", "book=?", a)
            w.delete("books", "id=?", a)
        }
    }

    // ------------------------------------------------------------------ plugin books

    /** [book] came from [plugin], known there as [ref] (Libby: card/title), its loan ending at [ends] (0: none). */
    fun setPluginBook(book: Long, plugin: String, ref: String, ends: Long) {
        writableDatabase.insertWithOnConflict("plugin_books", null, ContentValues().apply {
            put("book", book); put("plugin", plugin); put("ref", ref); put("ends", ends)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** The books [plugin] brought in, most recently opened first (then most recently added), with when each loan ends. */
    fun pluginBooks(plugin: String): List<Pair<Book, Long>> {
        val ends = HashMap<Long, Long>()
        readableDatabase.query("plugin_books", arrayOf("book", "ends"), "plugin=?", arrayOf(plugin), null, null, null).use { c ->
            while (c.moveToNext()) ends[c.getLong(0)] = c.getLong(1)
        }
        if (ends.isEmpty()) return emptyList()
        return books("opened DESC, added DESC", "id IN (${ends.keys.joinToString(",")})", null).map { it to (ends[it.id] ?: 0L) }
    }

    /** Loan end in epoch milliseconds, zero if undated, null for a local book. */
    fun pluginEnd(book: Long): Long? =
        readableDatabase.query("plugin_books", arrayOf("ends"), "book=?", arrayOf(book.toString()), null, null, null)
            .use { if (it.moveToFirst()) it.getLong(0) else null }

    fun pluginRef(book: Long): String? =
        readableDatabase.query("plugin_books", arrayOf("ref"), "book=?", arrayOf(book.toString()), null, null, null)
            .use { if (it.moveToFirst()) it.getString(0) else null }

    /** The book [plugin] brought in as [ref], if it is still in the library. */
    fun pluginBook(plugin: String, ref: String): Long? =
        readableDatabase.query("plugin_books", arrayOf("book"), "plugin=? AND ref=?", arrayOf(plugin, ref), null, null, null)
            .use { if (it.moveToFirst()) it.getLong(0) else null }

    // ------------------------------------------------------------------ bookmarks

    class Bookmark(val id: Long, val book: Long, val page: Int, val token: Long, val label: String, val created: Long, val pages: Int = 0)

    fun bookmarks(book: Long): List<Bookmark> =
        readableDatabase.query("bookmarks", arrayOf("id", "book", "page", "token", "label", "created", "pages"), "book=?",
            arrayOf(book.toString()), null, null, "page ASC, created ASC").use { c ->
            ArrayList<Bookmark>().also { while (c.moveToNext()) it.add(Bookmark(c.getLong(0), c.getLong(1), c.getInt(2), c.getLong(3), c.getString(4), c.getLong(5), c.getInt(6))) }
        }

    fun addBookmark(book: Long, page: Int, token: Long, label: String, pages: Int = 0): Long = bookmarkWrite {
        writableDatabase.insert("bookmarks", null, ContentValues().apply {
            put("book", book); put("page", page); put("token", token); put("label", label); put("created", System.currentTimeMillis()); put("pages", pages)
        })
    }

    /**
     * Bookmark [id] is on screen [page] of a layout of [pages] screens; with [token], where that screen starts (which tells
     * a layout from another of the same count), and with [label], the words it is kept by.
     */
    fun placeBookmark(id: Long, page: Int, pages: Int, token: Long? = null, label: String? = null) {
        bookmarkWrite {
            writableDatabase.update("bookmarks", ContentValues().apply {
                put("page", page); put("pages", pages); token?.let { put("token", it) }; label?.let { put("label", it) }
            }, "id=?", arrayOf(id.toString()))
        }
    }
    fun deleteBookmark(id: Long) { bookmarkWrite { writableDatabase.delete("bookmarks", "id=?", arrayOf(id.toString())) } }

    /**
     * Every write to the bookmarks table goes through here (follow-up, 2026-09-26): [bookmarkWrites] is counted once the
     * write is done, and that count is all that tells [bookmarksOf] its list is out of date. A write that went around it
     * would leave the ribbon showing the old bookmarks until some other bookmark write came along.
     */
    private inline fun <T> bookmarkWrite(write: () -> T): T = write().also { bookmarkWrites.incrementAndGet() }

    /** The last list [bookmarksOf] read: its book, the process's bookmark write count when it was read, and the list. */
    @Volatile private var bookmarksSeen: Triple<Long, Long, List<Bookmark>>? = null

    /**
     * [bookmarks] of [book] for the reading screen's ribbon, asked on the main thread for every page shown (sweep of
     * 2026-09-26: a query per turn for a list that changes only when a bookmark does). Read again after any bookmark write
     * by any Db in the process ([bookmarkWrites] is counted after the write, so a list read before it is never kept past
     * it). The list cannot be changed by the caller.
     */
    fun bookmarksOf(book: Long): List<Bookmark> {
        val at = bookmarkWrites.get()
        bookmarksSeen?.let { (b, seenAt, list) -> if (b == book && seenAt == at) return list }
        val list: List<Bookmark> = Collections.unmodifiableList(bookmarks(book))
        bookmarksSeen = Triple(book, at, list)
        return list
    }

    // ------------------------------------------------------------------ highlights and notes

    /** [anchor]: the text with some of what surrounds it, so a short highlight ("of") finds its own occurrence after a relayout. */
    class Highlight(val id: Long, val book: Long, val page: Int, val token: Long, val text: String, val quads: String, var note: String, val created: Long, val anchor: String = "", val pages: Int = 0)

    fun highlights(book: Long, page: Int = -1): List<Highlight> =
        readableDatabase.query("highlights", arrayOf("id", "book", "page", "token", "text", "quads", "note", "created", "anchor", "pages"),
            if (page < 0) "book=?" else "book=? AND page=?",
            if (page < 0) arrayOf(book.toString()) else arrayOf(book.toString(), page.toString()), null, null, "page ASC, created ASC").use { c ->
            ArrayList<Highlight>().also { while (c.moveToNext()) it.add(Highlight(c.getLong(0), c.getLong(1), c.getInt(2), c.getLong(3), c.getString(4), c.getString(5), c.getString(6), c.getLong(7), c.getString(8), c.getInt(9))) }
        }

    fun addHighlight(book: Long, page: Int, token: Long, text: String, quads: String, note: String = "", anchor: String = "", pages: Int = 0): Long =
        writableDatabase.insert("highlights", null, ContentValues().apply {
            put("anchor", anchor); put("pages", pages)
            put("book", book); put("page", page); put("token", token); put("text", text); put("quads", quads); put("note", note)
            put("created", System.currentTimeMillis())
        })

    /**
     * After a relayout a reflowable highlight lives on another page with other quads; the store follows, with [token]
     * (where that page starts in this layout) when given.
     */
    fun placeHighlight(id: Long, page: Int, quads: String, pages: Int, token: Long? = null) {
        writableDatabase.update("highlights", ContentValues().apply { put("page", page); put("quads", quads); put("pages", pages); token?.let { put("token", it) } }, "id=?", arrayOf(id.toString()))
    }

    fun setNote(id: Long, note: String) { writableDatabase.update("highlights", ContentValues().apply { put("note", note) }, "id=?", arrayOf(id.toString())) }
    fun deleteHighlight(id: Long) { writableDatabase.delete("highlights", "id=?", arrayOf(id.toString())) }

    // ------------------------------------------------------------------ collections

    class Collection(val id: Long, val name: String, val count: Int)

    fun collections(): List<Collection> = readableDatabase.rawQuery(
        "SELECT c.id, c.name, (SELECT COUNT(*) FROM collection_books cb WHERE cb.collection=c.id) FROM collections c ORDER BY c.name COLLATE NOCASE", null
    ).use { c -> ArrayList<Collection>().also { while (c.moveToNext()) it.add(Collection(c.getLong(0), c.getString(1), c.getInt(2))) } }

    fun addCollection(name: String): Long =
        writableDatabase.insertWithOnConflict("collections", null, ContentValues().apply { put("name", name) }, SQLiteDatabase.CONFLICT_IGNORE)

    fun renameCollection(id: Long, name: String) { writableDatabase.update("collections", ContentValues().apply { put("name", name) }, "id=?", arrayOf(id.toString())) }

    fun deleteCollection(id: Long) {
        writableDatabase.delete("collection_books", "collection=?", arrayOf(id.toString()))
        writableDatabase.delete("collections", "id=?", arrayOf(id.toString()))
    }

    fun booksIn(collection: Long): List<Book> = readableDatabase.rawQuery(
        "SELECT b.${bookCols.joinToString(", b.")} FROM books b JOIN collection_books cb ON cb.book=b.id WHERE cb.collection=? ORDER BY b.opened DESC, b.added DESC",
        arrayOf(collection.toString())
    ).use { c -> ArrayList<Book>().also { while (c.moveToNext()) it.add(c.book()) } }

    fun collectionsOf(book: Long): Set<Long> = readableDatabase.query("collection_books", arrayOf("collection"), "book=?",
        arrayOf(book.toString()), null, null, null).use { c -> HashSet<Long>().also { while (c.moveToNext()) it.add(c.getLong(0)) } }

    fun setInCollection(collection: Long, book: Long, inside: Boolean) {
        if (inside) writableDatabase.insertWithOnConflict("collection_books", null,
            ContentValues().apply { put("collection", collection); put("book", book) }, SQLiteDatabase.CONFLICT_IGNORE)
        else writableDatabase.delete("collection_books", "collection=? AND book=?", arrayOf(collection.toString(), book.toString()))
    }

    companion object {
        /**
         * Bookmark writes by any Db of this process, counted once each write is done (bookmarksOf). Every write to the
         * bookmarks table must count here, so every one goes through [bookmarkWrite].
         */
        private val bookmarkWrites = AtomicLong()

        @Volatile private var shared: Db? = null
        @Volatile private var sharedFor: Context? = null

        /**
         * The process's one Db, for every screen and import (sweep of 2026-09-26). Each screen used to open its own and none
         * closed it: one more connection to reader.db per screen, and "A SQLiteConnection object ... was leaked" in the
         * log when the garbage collector found them. SQLiteOpenHelper is safe to share across threads. Made again for a
         * new Application, which each Robolectric test has (as ScreenCleans.install does); the one before is left to the
         * garbage collector rather than closed, since a worker of the previous test may still be finishing with it.
         */
        fun of(context: Context): Db {
            val app = context.applicationContext
            shared?.let { if (sharedFor === app) return it }
            synchronized(this) {
                shared?.let { if (sharedFor === app) return it }
                return Db(app).also { shared = it; sharedFor = app }
            }
        }
    }
}
