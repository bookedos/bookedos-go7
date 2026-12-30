// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.data

import android.content.Context
import androidx.core.database.sqlite.transaction
import java.io.File

/** Rebuild the queue from durable per-book checkpoints. Never hold a cursor over a request. */
internal class BookEnrichment(
    context: Context,
    private val db: Db = Db.of(context),
    private val catalog: BookLookup = BookLookup(context.cacheDir),
    private val download: (String) -> ByteArray = CatalogCover::download,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val store = LibraryMetadata(db)
    private val importer = Importer(context, db)
    private val prefs = Prefs(context)

    private data class Candidate(val id: Long, val flags: String, val hasDescription: Boolean)

    private fun candidates() =
        db.readableDatabase
            .rawQuery(
                """SELECT b.id,e.stamp,EXISTS(SELECT 1 FROM library_meta m
               WHERE m.book=b.id AND trim(m.synopsis)<>'')
           FROM books b
           LEFT JOIN library_meta e ON e.book=b.id AND e.source='EPUB'
           LEFT JOIN library_meta o ON o.book=b.id AND o.source='Online'
           WHERE b.uri NOT LIKE 'libby:%'
             AND NOT EXISTS (SELECT 1 FROM plugin_books p WHERE p.book=b.id)
             AND (o.stamp IS NULL OR CAST(o.stamp AS INTEGER)<=?)

           ORDER BY b.added DESC,b.id DESC""",
                arrayOf(now().toString()),
            )
            .use { c ->
                buildList {
                    while (c.moveToNext()) add(
                        Candidate(c.getLong(0), c.getString(1).orEmpty(), c.getInt(2) != 0)
                    )
                }
            }

    /**
     * True when Android should run another batch. The caller supplies pacing between online
     * requests.
     */
    fun runBatch(
        limit: Int,
        active: () -> Boolean,
        pause: () -> Unit,
        changed: () -> Unit,
    ): Boolean {
        fun enabled() = active() && prefs.onlineBookDetails
        if (!enabled()) return false
        val queue = candidates()
        if (queue.isEmpty()) return false
        val snapshot = store.snapshot()
        val books = db.libraryBooks(hashMapOf(), hashMapOf()).associateBy { it.id }
        var count = 0
        for (candidate in queue) {
            if (!enabled()) return false
            val id = candidate.id
            val book = books[id] ?: continue
            val data = snapshot[id] ?: LibraryData()
            val meta = data.metadata
            val title = if (":untitled" in candidate.flags) "" else book.title
            val key =
                LookupKey.from(meta.identifiers, title, book.author)
                    ?: LookupKey.from(emptyList(), book.title, "")
                    ?: continue
            val subjects =
                data.categories == null &&
                    Categories.assign(meta.subjects).isEmpty() &&
                    (meta.subjects.isNotEmpty() ||
                        parentFolder(book)?.let(prefs::folderCategory) == null)
            val cover =
                !importer.onlineCover(id).isFile &&
                    (":page" in candidate.flags || importer.coverFile(id).length() == 0L)
            val synopsis = !candidate.hasDescription
            if (
                !subjects &&
                    !cover &&
                    !synopsis &&
                    book.author.isNotBlank() &&
                    key.title.isNotBlank()
            )
                continue
            if (count == limit) return true
            if (count++ > 0) pause()
            if (!enabled()) return false
            fun current() =
                db.book(id)?.let {
                    it.title == book.title && it.author == book.author && it.path == book.path
                } == true
            if (!current()) continue
            val cached =
                catalog.cached(key)?.takeIf {
                    it.fresh &&
                        (it.info.enriched ||
                            ((!cover || it.info.artwork.isNotBlank()) &&
                                (!subjects || it.info.subjects.isNotEmpty())))
                }
            val info = cached?.info ?: catalog.fetch(key, synopsis, subjects, cover, ::enabled)
            if (!enabled()) return false
            // Retry an outage with Android's backoff. Do not turn a timeout into a negative hit.
            if (info.unavailable && info.source.isEmpty()) return true
            val resolvedTitle =
                if (key.title.isBlank()) info.title.ifBlank { book.title } else book.title
            val author = book.author.ifBlank { info.author }
            val dest = importer.onlineCover(id)
            var temp: File? = null
            val wantImage = cover && info.artwork.isNotEmpty()
            try {
                if (wantImage) {
                    try {
                        val bytes = download(info.artwork)
                        if (!enabled()) return false
                        temp = CatalogCover.prepare(bytes, dest)
                    } catch (e: InterruptedException) {
                        throw e
                    } catch (_: Exception) {
                        // A missing or malformed image must not discard the text.
                    }
                }
                val updated =
                    db.writableDatabase.transaction(exclusive = false) {
                        if (!enabled() || !current()) return@transaction false
                        val art = temp?.renameTo(dest) == true
                        val partial = info.unavailable || (wantImage && !art)
                        val retryAt = now() + (if (partial) 1L else 30L) * 86400000L
                        val (oldText, oldCredit) = store.description(id)
                        val credit = oldCredit.ifBlank { info.source }
                        val tags =
                            if (subjects && store.chosen(id) == null)
                                info.subjects
                                    .map { Subject(it, "Catalog") }
                                    .filter { Categories.assign(listOf(it)).isNotEmpty() }
                                    .take(12)
                            else emptyList()
                        val extra =
                            Metadata(
                                subjects =
                                    (meta.subjects.filter { it.scheme == "Catalog" } + tags)
                                        .distinct(),
                                date = meta.date.ifBlank { info.published },
                                synopsis =
                                    if (oldCredit.isNotBlank()) oldText
                                    else if (oldText.isBlank()) info.synopsis else "",
                            )
                        store.put(id, "Online", extra, "$retryAt:$credit")
                        if (author != book.author || resolvedTitle != book.title) {
                            execSQL(
                                "UPDATE books SET title=?,author=? WHERE id=?",
                                arrayOf<Any>(resolvedTitle, author, id),
                            )
                            if (resolvedTitle != book.title)
                                execSQL(
                                    "UPDATE library_meta SET stamp=replace(stamp,':untitled','') WHERE book=? AND source='EPUB'",
                                    arrayOf(id),
                                )
                        }
                        if (info.ratings > 0 && info.stars in 1.0..5.0)
                            store.catalogRating(id, resolvedTitle, author, info.stars)
                        art || info.source.isNotBlank()
                    }
                if (updated) {
                    if (author != book.author || resolvedTitle != book.title) {
                        LookupKey.from(meta.identifiers, resolvedTitle, author)?.let {
                            runCatching { catalog.save(it, info) }
                        }
                    }
                    changed()
                }
            } finally {
                temp?.delete()
            }
        }
        return false
    }
}
