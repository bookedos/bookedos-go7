// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.feeds.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.bookedos.feeds.core.ParsedFeed

data class Folder(val id: Long, val name: String, val position: Int)

data class Feed(
    val id: Long, val kind: String, val url: String, val title: String, val siteUrl: String, val iconUrl: String,
    val folderId: Long?, val display: String, val layout: String, val muted: String, val lastOk: Long, val error: String,
    val fails: Int, val summaryOnly: Boolean, val unread: Int,
)

/** A row of an article list: what the list shows, nothing more. */
data class ArticleRow(
    val id: Long, val feedId: Long, val feedTitle: String, val title: String, val author: String, val published: Long?,
    val summary: String, val imageUrl: String, val read: Boolean, val starred: Boolean, val url: String,
)

/** Everything the article screen needs. */
data class Article(
    val id: Long, val feedId: Long, val feedTitle: String, val feedDisplay: String, val url: String, val externalUrl: String,
    val title: String, val author: String, val published: Long?, val summary: String, val content: String, val imageUrl: String,
    val read: Boolean, val starred: Boolean, val webHtml: String?, val webUsable: Boolean,
)

/** Which articles a list shows. */
sealed class Scope {
    object All : Scope()
    object Today : Scope()
    object Starred : Scope()
    object Saved : Scope()
    object Recent : Scope()
    data class InFolder(val id: Long) : Scope()
    data class InFeed(val id: Long) : Scope()
    data class Search(val query: String) : Scope()
    data class InEdition(val id: Long) : Scope()
}

/**
 * Every read and write the screens and the refresh make. Ingest and marking are transactions; times are epoch ms and
 * passed in, so tests control the clock.
 */
class Store(val db: SQLiteDatabase) {

    // ------------------------------------------------------------------ folders and feeds

    fun folders(): List<Folder> = db.rawQuery("SELECT id, name, position FROM folders ORDER BY position, name COLLATE NOCASE", null)
        .all { Folder(it.long("id"), it.str("name"), it.int("position")) }

    fun folderId(name: String): Long {
        db.rawQuery("SELECT id FROM folders WHERE account_id = ? AND name = ?", arrayOf(Db.LOCAL.toString(), name)).use { if (it.moveToFirst()) return it.getLong(0) }
        return db.insert("folders", null, ContentValues().apply { put("account_id", Db.LOCAL); put("name", name); put("position", folders().size) })
    }

    fun renameFolder(id: Long, name: String) { db.update("folders", ContentValues().apply { put("name", name) }, "id = ?", arrayOf(id.toString())) }
    fun deleteFolder(id: Long) { db.delete("folders", "id = ?", arrayOf(id.toString())) }

    fun feeds(): List<Feed> = db.rawQuery("""SELECT f.*, (SELECT COUNT(*) FROM articles a WHERE a.feed_id = f.id AND a.read = 0 AND a.muted = 0) AS unread
        FROM feeds f WHERE f.kind = 'feed' ORDER BY (CASE WHEN f.custom_title != '' THEN f.custom_title ELSE f.title END) COLLATE NOCASE""", null).all(::feedOf)

    fun feed(id: Long): Feed? = db.rawQuery("""SELECT f.*, (SELECT COUNT(*) FROM articles a WHERE a.feed_id = f.id AND a.read = 0 AND a.muted = 0) AS unread
        FROM feeds f WHERE f.id = ?""", arrayOf(id.toString())).all(::feedOf).firstOrNull()

    private fun feedOf(c: android.database.Cursor) = Feed(c.long("id"), c.str("kind"), c.str("url"),
        c.str("custom_title").ifEmpty { c.str("title") }.ifEmpty { c.str("url") }, c.str("site_url"), c.str("icon_url"),
        c.longOrNull("folder_id"), c.str("display"), c.str("layout"), c.str("muted"), c.long("last_ok"), c.str("error"),
        c.int("fails"), c.int("summary_only") != 0, c.int("unread"))

    /** Adds a feed (or returns the one with that address). */
    fun addFeed(url: String, title: String, siteUrl: String = "", folderId: Long? = null, now: Long): Long {
        db.rawQuery("SELECT id FROM feeds WHERE account_id = ? AND url = ?", arrayOf(Db.LOCAL.toString(), url)).use { if (it.moveToFirst()) return it.getLong(0) }
        return db.insert("feeds", null, ContentValues().apply {
            put("account_id", Db.LOCAL); put("url", url); put("title", title); put("site_url", siteUrl)
            if (folderId != null) put("folder_id", folderId); put("added", now)
        })
    }

    fun setFeed(id: Long, values: ContentValues) { db.update("feeds", values, "id = ?", arrayOf(id.toString())) }
    fun unsubscribe(id: Long) { db.delete("feeds", "id = ? AND kind = 'feed'", arrayOf(id.toString())) }
    /** Whether there is anything to refresh: a feed (the Saved list is not one) or a sync account. */
    fun hasSources(): Boolean = db.rawQuery("SELECT EXISTS(SELECT 1 FROM feeds WHERE kind = 'feed') OR EXISTS(SELECT 1 FROM accounts WHERE id != ?)",
        arrayOf(Db.LOCAL.toString())).use { it.moveToFirst() && it.getInt(0) != 0 }
    fun savedFeedId(): Long = db.rawQuery("SELECT id FROM feeds WHERE kind = 'saved' LIMIT 1", null).use { it.moveToFirst(); it.getLong(0) }

    // ------------------------------------------------------------------ counts

    data class Counts(val unread: Int, val today: Int, val starred: Int, val saved: Int, val byFolder: Map<Long, Int>)

    fun counts(now: Long): Counts {
        fun one(sql: String, vararg a: String) = db.rawQuery(sql, a).use { it.moveToFirst(); it.getInt(0) }
        val byFolder = HashMap<Long, Int>()
        db.rawQuery("""SELECT f.folder_id, COUNT(*) FROM articles a JOIN feeds f ON f.id = a.feed_id
            WHERE a.read = 0 AND a.muted = 0 AND f.folder_id IS NOT NULL GROUP BY f.folder_id""", null).use { while (it.moveToNext()) byFolder[it.getLong(0)] = it.getInt(1) }
        return Counts(
            one("SELECT COUNT(*) FROM articles a JOIN feeds f ON f.id = a.feed_id WHERE a.read = 0 AND a.muted = 0 AND f.kind = 'feed'"),
            one("SELECT COUNT(*) FROM articles a JOIN feeds f ON f.id = a.feed_id WHERE a.read = 0 AND a.muted = 0 AND f.kind = 'feed' AND COALESCE(a.published, a.ingested) >= CAST(? AS INTEGER)", startOfDay(now).toString()),
            one("SELECT COUNT(*) FROM articles WHERE starred = 1"),
            one("SELECT COUNT(*) FROM articles a JOIN feeds f ON f.id = a.feed_id WHERE f.kind = 'saved' AND a.read = 0"),
            byFolder)
    }

    // ------------------------------------------------------------------ lists

    /** The ids in a list, in its order: the screen pages over these and loads rows a page at a time. */
    fun ids(scope: Scope, unreadOnly: Boolean, oldestFirst: Boolean, now: Long): List<Long> {
        val (where, args) = whereOf(scope, unreadOnly, now)
        val order = when (scope) {
            is Scope.Recent -> "a.read_at DESC"
            is Scope.InEdition -> "e.position"
            else -> "COALESCE(a.published, a.ingested) ${if (oldestFirst) "ASC" else "DESC"}, a.id"
        }
        val join = if (scope is Scope.InEdition) "JOIN edition_items e ON e.article_id = a.id AND e.edition_id = ${scope.id}" else ""
        return db.rawQuery("SELECT a.id FROM articles a JOIN feeds f ON f.id = a.feed_id $join WHERE $where ORDER BY $order", args).all { it.getLong(0) }
    }

    private fun whereOf(scope: Scope, unreadOnly: Boolean, now: Long): Pair<String, Array<String>> {
        val w = ArrayList<String>(); val a = ArrayList<String>()
        w += "a.muted = 0"
        when (scope) {
            Scope.All -> w += "f.kind = 'feed'"
            Scope.Today -> { w += "f.kind = 'feed'"; w += "COALESCE(a.published, a.ingested) >= CAST(? AS INTEGER)"; a += startOfDay(now).toString() }
            Scope.Starred -> w += "a.starred = 1"
            Scope.Saved -> w += "f.kind = 'saved'"
            Scope.Recent -> { w += "a.read = 1"; w += "a.read_at IS NOT NULL"; w += "a.read_at >= CAST(? AS INTEGER)"; a += (now - 7 * DAY).toString() }
            is Scope.InFolder -> { w += "f.folder_id = ?"; a += scope.id.toString() }
            is Scope.InFeed -> { w += "a.feed_id = ?"; a += scope.id.toString() }
            is Scope.Search -> { w += "a.id IN (SELECT docid FROM search WHERE search MATCH ?)"; a += ftsQuery(scope.query) }
            is Scope.InEdition -> {}
        }
        if (unreadOnly && scope !is Scope.Recent && scope !is Scope.Starred && scope !is Scope.Search) w += "a.read = 0"
        return w.joinToString(" AND ") to a.toTypedArray()
    }

    /** How many of [ids] came today (published, or fetched when undated). */
    fun startOfDayCount(ids: List<Long>, now: Long): Int = if (ids.isEmpty()) 0 else db.rawQuery(
        "SELECT COUNT(*) FROM articles WHERE id IN (${ids.joinToString(",")}) AND COALESCE(published, ingested) >= CAST(? AS INTEGER)",
        arrayOf(startOfDay(now).toString())).use { it.moveToFirst(); it.getInt(0) }

    fun rows(ids: List<Long>): List<ArticleRow> {
        if (ids.isEmpty()) return emptyList()
        val byId = db.rawQuery("""SELECT a.id, a.feed_id, a.title, a.author, a.published, a.summary, a.image_url, a.read, a.starred, a.url,
            CASE WHEN f.custom_title != '' THEN f.custom_title ELSE f.title END AS feed_title
            FROM articles a JOIN feeds f ON f.id = a.feed_id WHERE a.id IN (${ids.joinToString(",")})""", null).all {
            ArticleRow(it.long("id"), it.long("feed_id"), it.str("feed_title"), it.str("title"), it.str("author"), it.longOrNull("published"),
                it.str("summary"), it.str("image_url"), it.int("read") != 0, it.int("starred") != 0, it.str("url"))
        }.associateBy { it.id }
        return ids.mapNotNull { byId[it] }
    }

    fun article(id: Long): Article? = db.rawQuery("""SELECT a.*, f.display, CASE WHEN f.custom_title != '' THEN f.custom_title ELSE f.title END AS feed_title,
        t.html AS web_html, t.usable AS web_usable FROM articles a JOIN feeds f ON f.id = a.feed_id LEFT JOIN texts t ON t.article_id = a.id WHERE a.id = ?""",
        arrayOf(id.toString())).all {
        Article(it.long("id"), it.long("feed_id"), it.str("feed_title"), it.str("display"), it.str("url"), it.str("external_url"), it.str("title"),
            it.str("author"), it.longOrNull("published"), it.str("summary"), it.str("content"), it.str("image_url"), it.int("read") != 0,
            it.int("starred") != 0, it.getColumnIndexOrThrow("web_html").let { i -> if (it.isNull(i)) null else it.getString(i) },
            it.getColumnIndexOrThrow("web_usable").let { i -> !it.isNull(i) && it.getInt(i) != 0 })
    }.firstOrNull()

    // ------------------------------------------------------------------ marking

    fun setRead(ids: Collection<Long>, read: Boolean, now: Long) = db.tx {
        for (chunk in ids.chunked(500)) execSQL("""UPDATE articles SET read = ?, read_at = ?, state_at = ?, state_dirty = 1
            WHERE id IN (${chunk.joinToString(",")}) AND read != ?""", arrayOf<Any?>(if (read) 1 else 0, if (read) now else null, now, if (read) 1 else 0))
    }

    fun setStarred(id: Long, starred: Boolean, now: Long) {
        db.execSQL("UPDATE articles SET starred = ?, state_at = ?, state_dirty = 1 WHERE id = ?", arrayOf<Any?>(if (starred) 1 else 0, now, id))
    }

    /** Marks read everything in [scope] published before [olderThan] (Unread's "mark old articles read"; Long.MAX = all). */
    fun markOlderRead(scope: Scope, olderThan: Long, now: Long): Int {
        val ids = ids(scope, unreadOnly = true, oldestFirst = false, now = now).let { all ->
            if (olderThan == Long.MAX_VALUE) all
            else db.rawQuery("SELECT id FROM articles WHERE id IN (${all.joinToString(",").ifEmpty { "0" }}) AND COALESCE(published, ingested) < CAST(? AS INTEGER)",
                arrayOf(olderThan.toString())).all { it.getLong(0) }
        }
        setRead(ids, true, now)
        return ids.size
    }

    // ------------------------------------------------------------------ ingest

    /**
     * One fetch of one feed, in one transaction: new articles inserted (with their search row), changed ones updated
     * (their read and star state untouched), the feed's title, links and fetch state set. Returns how many were new.
     * [seq] numbers the ingest so an Edition can take "everything ingested before" a boundary.
     */
    fun ingest(feedId: Long, parsed: ParsedFeed, etag: String, lastModified: String, now: Long,
               toSummary: (String) -> String, toText: (String) -> String, isMuted: (String) -> Boolean): Int = db.tx {
        var fresh = 0
        var seq = nextSeq()
        for (item in parsed.items) {
            val summary = toSummary(item.summaryHtml.ifEmpty { item.contentHtml })
            val existing = rawQuery("SELECT id, title, content FROM articles WHERE feed_id = ? AND guid = ?", arrayOf(feedId.toString(), item.id))
                .use { if (it.moveToFirst()) Triple(it.getLong(0), it.getString(1), it.getString(2)) else null }
            val cv = ContentValues().apply {
                put("url", item.url); put("external_url", item.externalUrl); put("title", item.title); put("author", item.author)
                put("published", item.published); put("updated", item.updated); put("summary", summary)
                put("content", item.contentHtml.ifEmpty { item.summaryHtml }); put("image_url", item.imageUrl)
            }
            if (existing == null) {
                cv.put("feed_id", feedId); cv.put("guid", item.id); cv.put("ingested", now); cv.put("seq", seq++)
                cv.put("muted", if (isMuted(item.title + "\n" + summary)) 1 else 0)
                val id = insertOrThrow("articles", null, cv)
                insertWithOnConflict("search", null, ContentValues().apply { put("docid", id); put("title", item.title); put("author", item.author); put("body", toText(item.contentHtml.ifEmpty { item.summaryHtml })) }, SQLiteDatabase.CONFLICT_REPLACE)
                fresh++
            } else if (existing.second != item.title || existing.third != (item.contentHtml.ifEmpty { item.summaryHtml })) {
                update("articles", cv, "id = ?", arrayOf(existing.first.toString()))
                update("search", ContentValues().apply { put("title", item.title); put("author", item.author); put("body", toText(item.contentHtml.ifEmpty { item.summaryHtml })) },
                    "docid = ?", arrayOf(existing.first.toString()))
            }
        }
        setSeq(seq)
        val summaryOnly = parsed.items.isNotEmpty() && parsed.items.count { looksSummaryOnly(it.contentHtml.ifEmpty { it.summaryHtml }) } * 2 > parsed.items.size
        update("feeds", ContentValues().apply {
            if (parsed.title.isNotEmpty()) put("title", parsed.title)
            if (parsed.siteUrl.isNotEmpty()) put("site_url", parsed.siteUrl)
            if (parsed.iconUrl.isNotEmpty()) put("icon_url", parsed.iconUrl)
            put("etag", etag); put("last_modified", lastModified); put("last_fetch", now); put("last_ok", now); put("error", ""); put("fails", 0)
            put("summary_only", if (summaryOnly) 1 else 0)
        }, "id = ?", arrayOf(feedId.toString()))
        fresh
    }

    /** A fetch that changed nothing (304) or failed: the feed's state only. Failures back off: 15 min doubling to 24 h. */
    fun fetched(feedId: Long, now: Long, error: String?) {
        if (error == null) { db.execSQL("UPDATE feeds SET last_fetch = ?, last_ok = ?, error = '', fails = 0, next_fetch = 0 WHERE id = ?", arrayOf<Any>(now, now, feedId)); return }
        val fails = (db.rawQuery("SELECT fails FROM feeds WHERE id = ?", arrayOf(feedId.toString())).use { if (it.moveToFirst()) it.getInt(0) else return }) + 1
        val wait = minOf(24 * HOUR, 15 * MINUTE * (1L shl minOf(fails - 1, 7)))
        db.execSQL("UPDATE feeds SET last_fetch = ?, error = ?, fails = ?, next_fetch = ? WHERE id = ?", arrayOf<Any>(now, error, fails, now + wait, feedId))
    }

    /** Feeds a refresh should fetch now (backed-off ones wait for their time unless [all]). */
    fun due(now: Long, all: Boolean): List<Feed> {
        val local = db.rawQuery("SELECT id FROM feeds WHERE account_id = ?", arrayOf(Db.LOCAL.toString())).all { it.getLong(0) }.toHashSet()
        return feeds().filter { it.id in local && (all || it.fails == 0 || nextFetch(it.id) <= now) }   // a service's feeds come with its sync
    }
    private fun nextFetch(id: Long) = db.rawQuery("SELECT next_fetch FROM feeds WHERE id = ?", arrayOf(id.toString())).use { if (it.moveToFirst()) it.getLong(0) else Long.MAX_VALUE }
    /** The feed's ETag and Last-Modified; empty when the feed is gone (unsubscribed during a refresh). */
    fun conditional(id: Long): Pair<String, String> = db.rawQuery("SELECT etag, last_modified FROM feeds WHERE id = ?", arrayOf(id.toString()))
        .use { if (it.moveToFirst()) it.getString(0) to it.getString(1) else "" to "" }
    fun exists(feedId: Long): Boolean = db.rawQuery("SELECT 1 FROM feeds WHERE id = ?", arrayOf(feedId.toString())).use { it.moveToFirst() }

    /** Save to Feeds: a page kept as an article of the Saved list (once per address). Returns its id. */
    fun save(url: String, title: String, now: Long): Long = db.tx {
        val feed = savedFeedId()
        rawQuery("SELECT id FROM articles WHERE feed_id = ? AND guid = ?", arrayOf(feed.toString(), url)).use { if (it.moveToFirst()) return@tx it.getLong(0) }
        val seq = (rawQuery("SELECT value FROM meta WHERE key = 'seq'", null).use { if (it.moveToFirst()) it.getString(0).toLong() else 0L }) + 1
        insertWithOnConflict("meta", null, ContentValues().apply { put("key", "seq"); put("value", seq.toString()) }, SQLiteDatabase.CONFLICT_REPLACE)
        val id = insertOrThrow("articles", null, ContentValues().apply {
            put("feed_id", feed); put("guid", url); put("url", url); put("title", title); put("published", now); put("ingested", now); put("seq", seq)
        })
        insertWithOnConflict("search", null, ContentValues().apply { put("docid", id); put("title", title); put("author", ""); put("body", "") }, SQLiteDatabase.CONFLICT_REPLACE)
        id
    }

    fun setTitle(id: Long, title: String, author: String) {
        db.execSQL("UPDATE articles SET title = CASE WHEN title = '' OR title = url THEN ? ELSE title END, author = CASE WHEN author = '' THEN ? ELSE author END WHERE id = ?", arrayOf<Any>(title, author, id))
    }

    // ------------------------------------------------------------------ webpage text

    fun putText(articleId: Long, html: String, usable: Boolean, leadImage: String, now: Long) {
        db.insertWithOnConflict("texts", null, ContentValues().apply {
            put("article_id", articleId); put("html", html); put("usable", if (usable) 1 else 0); put("lead_image", leadImage)
            put("fetched", now); put("bytes", html.length * 2)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** After signing in to [host]: its articles' webpage text that came back unusable (a paywall or sign-in page) goes, so
     *  it is fetched again with the site's cookies. */
    fun forgetUnusableTexts(host: String) {
        val h = host.lowercase().removePrefix("www.")
        val ids = db.rawQuery("SELECT t.article_id, a.url, a.external_url FROM texts t JOIN articles a ON a.id = t.article_id WHERE t.usable = 0", null)
            .all { Triple(it.getLong(0), it.getString(1), it.getString(2)) }
            .filter { (_, u, e) -> listOf(u, e).any { x -> try { java.net.URI(x).host?.lowercase()?.removePrefix("www.")?.let { it == h || it.endsWith(".$h") } == true } catch (_: Exception) { false } } }
            .map { it.first }
        if (ids.isNotEmpty()) db.execSQL("DELETE FROM texts WHERE article_id IN (${ids.joinToString(",")})")
    }

    /** Articles whose webpage text a refresh should fetch ahead: unread, in summary-only feeds or feeds set to webpage text. */
    fun textsWanted(limit: Int): List<Pair<Long, String>> = db.rawQuery("""SELECT a.id, CASE WHEN a.external_url != '' THEN a.external_url ELSE a.url END FROM articles a JOIN feeds f ON f.id = a.feed_id
        LEFT JOIN texts t ON t.article_id = a.id WHERE t.article_id IS NULL AND a.read = 0 AND a.muted = 0 AND a.url != ''
        AND (f.display IN ('web', 'both') OR (f.display = 'auto' AND f.summary_only = 1) OR f.kind = 'saved')
        ORDER BY COALESCE(a.published, a.ingested) DESC LIMIT $limit""", null).all { it.getLong(0) to it.getString(1) }

    /** Muted words changed: unread articles are hidden or shown again by the words now in force (read ones stay as they are). */
    fun applyMuted(global: List<String>) = db.tx {
        val feeds = rawQuery("SELECT id, muted FROM feeds", null).all { it.getLong(0) to it.getString(1) }
        for ((fid, own) in feeds) {
            val words = (global + own.split(',')).map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            rawQuery("SELECT id, title || ' ' || summary FROM articles WHERE feed_id = ? AND read = 0", arrayOf(fid.toString())).all { it.getLong(0) to it.getString(1).lowercase() }
                .forEach { (aid, text) -> execSQL("UPDATE articles SET muted = ? WHERE id = ?", arrayOf<Any>(if (words.any { it in text }) 1 else 0, aid)) }
        }
    }

    /** Unread articles' list pictures not downloaded yet, newest first. */
    fun picturesWanted(limit: Int): List<Pair<Long, String>> = db.rawQuery("""SELECT a.id, a.image_url FROM articles a
        WHERE a.read = 0 AND a.muted = 0 AND a.image_url != '' AND a.image_url NOT IN (SELECT url FROM images)
        ORDER BY COALESCE(a.published, a.ingested) DESC LIMIT $limit""", null).all { it.getLong(0) to it.getString(1) }

    /** Keeps the store from growing (finding 5): webpage text and picture links of articles read more than [days] days ago
     *  go (starred and saved kept). Articles themselves stay: a feed that still lists an old item would bring it back as new. */
    fun prune(now: Long, days: Int = 30) = db.tx {
        val cut = now - days * DAY
        execSQL("""DELETE FROM texts WHERE article_id IN (SELECT a.id FROM articles a JOIN feeds f ON f.id = a.feed_id
            WHERE a.read = 1 AND a.starred = 0 AND f.kind = 'feed' AND COALESCE(a.read_at, 0) < ?)""", arrayOf<Any>(cut))
        execSQL("""DELETE FROM image_refs WHERE article_id IN (SELECT a.id FROM articles a JOIN feeds f ON f.id = a.feed_id
            WHERE a.read = 1 AND a.starred = 0 AND f.kind = 'feed' AND COALESCE(a.read_at, 0) < ?)""", arrayOf<Any>(cut))
    }

    // ------------------------------------------------------------------ the refresh lock and counters

    /** Takes the refresh for [owner] unless another took it less than 10 minutes ago. */
    fun takeRefresh(owner: String, now: Long): Boolean = db.tx {
        val cur = rawQuery("SELECT value FROM meta WHERE key = 'refresh'", null).use { if (it.moveToFirst()) it.getString(0) else null }
        val at = cur?.substringAfter(' ')?.toLongOrNull() ?: 0L
        if (cur != null && now - at < 10 * MINUTE) false
        else { insertWithOnConflict("meta", null, ContentValues().apply { put("key", "refresh"); put("value", "$owner $now") }, SQLiteDatabase.CONFLICT_REPLACE); true }
    }

    /** The refresh still running: its time renewed so the lock does not lapse under a long run. */
    fun renewRefresh(owner: String, now: Long) {
        db.execSQL("UPDATE meta SET value = ? WHERE key = 'refresh' AND value LIKE ?", arrayOf<Any>("$owner $now", "$owner %"))
    }

    fun releaseRefresh(owner: String) = db.tx {
        val cur = rawQuery("SELECT value FROM meta WHERE key = 'refresh'", null).use { if (it.moveToFirst()) it.getString(0) else null }
        if (cur?.substringBefore(' ') == owner) delete("meta", "key = 'refresh'", null)
    }

    fun meta(key: String): String? = db.rawQuery("SELECT value FROM meta WHERE key = ?", arrayOf(key)).use { if (it.moveToFirst()) it.getString(0) else null }
    fun setMeta(key: String, value: String) { db.insertWithOnConflict("meta", null, ContentValues().apply { put("key", key); put("value", value) }, SQLiteDatabase.CONFLICT_REPLACE) }
    private fun SQLiteDatabase.nextSeq(): Long = (rawQuery("SELECT value FROM meta WHERE key = 'seq'", null).use { if (it.moveToFirst()) it.getString(0).toLong() else 0L }) + 1
    private fun SQLiteDatabase.setSeq(s: Long) { insertWithOnConflict("meta", null, ContentValues().apply { put("key", "seq"); put("value", (s - 1).toString()) }, SQLiteDatabase.CONFLICT_REPLACE) }

    companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        const val DAY = 24 * HOUR

        fun startOfDay(now: Long): Long = java.util.Calendar.getInstance().apply {
            timeInMillis = now; set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0); set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis

        /** An FTS4 query from what a person typed: each word a prefix term, quotes and operators dropped. */
        fun ftsQuery(q: String): String = q.split(Regex("\\s+")).map { it.filter { c -> c.isLetterOrDigit() } }.filter { it.isNotEmpty() }
            .joinToString(" ") { "$it*" }.ifEmpty { "\"\"" }

        /** Feed text that is only a teaser: short, or ending in an ellipsis or a "Read more" link. */
        fun looksSummaryOnly(html: String): Boolean {
            val text = html.replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
            if (text.length < 400) return true
            val tail = text.takeLast(40).lowercase()
            return tail.endsWith("…") || tail.endsWith("...") || tail.endsWith("[…]") || "read more" in tail || "continue reading" in tail
        }
    }
}
