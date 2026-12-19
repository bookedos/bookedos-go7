// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.ui

import com.bookedos.reader.data.Db
import com.bookedos.reader.data.ReadingTime
import com.bookedos.reader.plugin.libby.Hold
import com.bookedos.reader.plugin.libby.LibbyText
import com.bookedos.reader.plugin.libby.Loan

/**
 * Where a book on the shelf came from (2026-09-24: "The books shown show their source (Local, Libby, Web Catalog)
 * in the explainer ... there will be a filter for end user to filter by source"). [key] is kept in Prefs.shelfSource.
 */
enum class Source(val key: String, val label: String) {
    LOCAL("local", "Local"), LIBBY("libby", "Libby"), WEB("web", "Web Catalog");
    companion object { fun byKey(k: String): Source? = values().firstOrNull { it.key == k } }
}

/**
 * One thing on the shelf, which shows every book there is to read here, and the ones on hold (2026-09-24: "There
 * is no more tabs. All it shows is books borrowed, downloaded, or on hold"): a book in the library ([Book], a file added
 * here, one from a web catalog, or a Libby loan downloaded), a Libby loan read in Libby's reader ([LibbyLoan]), or a Libby
 * hold ([LibbyHold]).
 */
sealed class ShelfItem {
    abstract val source: Source
    abstract val title: String
    abstract val author: String
    /** When it was last opened on this reader (0: never). */
    abstract val opened: Long
    /** When it came to this reader (0: not known, a Libby loan read in Libby's reader). */
    abstract val added: Long
    /** One timeline of imports and successful opens. Local IDs break ties in batch imports. */
    val recent: Long get() = maxOf(added, opened)
    val localId: Long get() = (this as? Book)?.book?.id ?: 0L
    fun newerThan(time: Long, id: Long) = recent > time || (recent == time && localId > id)
    /** Stable across redraws, for telling whether a search changed what shows. */
    abstract val key: String
    /** Being read: opened here, and not marked finished. */
    open val current: Boolean get() = opened > 0

    /** A book in the library. [ends]: a Libby loan's end (0: none; 1: it has ended), from plugin_books. */
    class Book(val book: Db.Book, override val source: Source, val ends: Long = 0L) : ShelfItem() {
        override val title get() = book.title
        override val author get() = book.author
        override val opened get() = book.opened
        override val added get() = book.added
        override val key get() = "b${book.id}"
        override val current get() = book.opened > 0 && !book.finished
        val loanEnded get() = ends in 1L..System.currentTimeMillis()
    }

    /**
     * A Libby loan not downloaded here: it reads in Libby's reader, in this app. [opened]: from LibbyStore.openedAt; [read]:
     * how far, in percent, as Libby's place was when last read here (LibbyStore.readPercent; -1 not known).
     */
    /** [offline]: -1 not kept for offline reading, 0..99 downloading (that far, 0 not known yet), 100 downloaded (2026-10-16). */
    class LibbyLoan(val loan: Loan, override val opened: Long = 0L, val read: Int = -1, val offline: Int = -1) : ShelfItem() {
        override val source get() = Source.LIBBY
        override val title get() = loan.info.title
        override val author get() = loan.info.author
        override val added get() = 0L
        override val key get() = "l${loan.cardId}/${loan.info.id}"
    }

    /** A Libby hold. */
    class LibbyHold(val hold: Hold) : ShelfItem() {
        override val source get() = Source.LIBBY
        override val title get() = hold.info.title
        override val author get() = hold.info.author
        override val opened get() = 0L
        override val added get() = 0L
        override val key get() = "h${hold.cardId}/${hold.info.id}"
        override val current get() = false
    }
}

object ShelfList {

    /**
     * Where [b] came from: Libby, when a Libby loan brought it ([libbyBooks], the plugin_books table, or its "libby:"
     * address); a web catalog, when it was downloaded from an http(s) address (an OPDS catalog's link is kept as its
     * address); else Local (the document picker, a folder, a file opened from another app).
     */
    fun sourceOf(b: Db.Book, libbyBooks: Set<Long>): Source = when {
        b.id in libbyBooks || b.uri.startsWith("libby:") -> Source.LIBBY
        b.uri.startsWith("http://", ignoreCase = true) || b.uri.startsWith("https://", ignoreCase = true) -> Source.WEB
        else -> Source.LOCAL
    }

    /**
     * The shelf's books ([books], the library, and [loans], Libby's loans), without the Libby loans already downloaded
     * ([downloaded]: their "card/title" references), which show as the books they are. Holds are kept apart.
     */
    fun items(books: List<Db.Book>, libbyEnds: Map<Long, Long>, loans: List<Loan>, downloaded: Set<String>, opened: (String) -> Long, read: (String) -> Int = { -1 }, offline: (String) -> Int = { -1 }): List<ShelfItem> =
        books.map { ShelfItem.Book(it, sourceOf(it, libbyEnds.keys), libbyEnds[it.id] ?: 0L) } +
            loans.filter { "${it.cardId}/${it.info.id}" !in downloaded }.map { ShelfItem.LibbyLoan(it, opened(it.info.id), read(it.info.id), offline(it.info.id)) }

    /** [items] in the shelf's order ([sort]: "recent", "opened", "title", "author", "added"), as Prefs.librarySort names it. */
    fun sorted(items: List<ShelfItem>, sort: String): List<ShelfItem> = when (sort) {
        "title" -> items.sortedBy { it.title.lowercase() }
        "author" -> items.sortedWith(compareBy<ShelfItem> { it.author.lowercase() }.thenBy { it.title.lowercase() })
        "added" -> items.sortedByDescending { it.added }
        "opened" -> items.sortedWith(compareByDescending<ShelfItem> { it.opened }.thenByDescending { it.added })
        else -> items.sortedWith(compareByDescending<ShelfItem> { it.recent }.thenByDescending { it.localId }.thenBy { it.key })
    }

    /** What a search of the shelf leaves: the title or the author has [q] in it. */
    fun matching(items: List<ShelfItem>, q: String): List<ShelfItem> =
        if (q.isEmpty()) items else items.filter { it.title.contains(q, true) || it.author.contains(q, true) }

    /**
     * A Libby book's loan, said on its line: "Due in 21 days", "Loan ended" ([ends] 1, or past), nothing when there is
     * no loan to say (0).
     */
    fun loanLine(ends: Long, now: Long = System.currentTimeMillis()): String? = when {
        ends <= 0L -> null
        ends == 1L || ends <= now -> "Loan ended"
        else -> LibbyText.due(ends, now).ifBlank { null }
    }

    /**
     * An item's line under its title and author, its source first (2026-09-24): "Local  ·  EPUB  ·  24% completed
     * ·  6 h 35 min left", "Libby  ·  Due in 21 days  ·  EPUB  ·  24% completed", "Libby  ·  3rd in line  ·  about 3 weeks".
     * [reading] is a book's own line (format, how far, time left), from the shelf.
     */
    fun detail(item: ShelfItem, reading: String = "", now: Long = System.currentTimeMillis()): String = when (item) {
        is ShelfItem.Book -> listOfNotNull(item.source.label, if (item.source == Source.LIBBY) loanLine(item.ends, now) else null, reading.ifBlank { null }).joinToString("  ·  ")
        is ShelfItem.LibbyLoan -> listOfNotNull(item.source.label, loanLine(item.loan.expires, now), LibbyText.readsAs(item.loan.info), offlineLine(item), readLine(item)).joinToString("  ·  ")
        is ShelfItem.LibbyHold -> item.source.label + "  ·  " + LibbyText.holdLine(item.hold)
    }

    /**
     * Whether a Libby loan is kept for reading without a connection (2026-10-16: "it needs some sort of indication
     * it's downloaded when in the library"): "Downloaded", or how far Libby's reader has got ("Downloading 40%"; just
     * "Downloading" before it has said).
     */
    fun offlineLine(item: ShelfItem.LibbyLoan): String? = when {
        item.offline >= 100 -> null   // said by the mark on its cover (downloadedMark), not the line (2026-10-20)
        item.offline > 0 -> "Downloading ${item.offline}%"
        item.offline == 0 -> "Downloading"
        else -> null
    }

    /** How far a Libby loan has been read here, in words, when it is known and begun ("24% completed"). */
    private fun readLine(item: ShelfItem.LibbyLoan): String? = if (item.read > 0) "${item.read.coerceAtMost(100)}% completed" else null

    /**
     * An item's details under its cover in the grid, where a cell is a third of the screen wide: short lines rather than
     * the list's one long one, which broke at a separator. The source with the format beside it ("Local  ·  EPUB",
     * 2026-09-24: "move the file type to be inline with Local"), then a Libby loan's end. Where the book stands is the
     * chip on its cover ([chip]); with the chips switched off ([chips] false), it is said here instead.
     */
    fun gridLines(item: ShelfItem, chips: Boolean = true, now: Long = System.currentTimeMillis()): String = when (item) {
        is ShelfItem.Book -> listOfNotNull(
            listOfNotNull(item.source.label, item.book.format.uppercase().ifBlank { null }).joinToString("  ·  "),
            listOfNotNull(
                if (item.source == Source.LIBBY) loanLine(item.ends, now) else null,
                if (chips) null else "${ReadingTime.percent(item.book.page, item.book.pageCount, item.book.progress)}% completed",
            ).joinToString("  ·  ").ifBlank { null },
        ).joinToString("\n")
        is ShelfItem.LibbyLoan -> listOfNotNull(
            item.source.label + (loanLine(item.loan.expires, now)?.let { "  ·  $it" } ?: ""),
            listOfNotNull(LibbyText.readsAs(item.loan.info), offlineLine(item), if (chips) null else readLine(item)).joinToString("  ·  ").ifBlank { null },
        ).joinToString("\n")
        is ShelfItem.LibbyHold -> if (chips) item.source.label else item.source.label + "\n" + LibbyText.holdLine(item.hold)
    }

    /**
     * The grid's chip on a cover (2026-09-24: "a little status chip in the bottom right as an overlay on the book
     * thumbnail ... 24% COMPLETED, UNREAD, etc."): how far a book is read (the finished mark does not stand over a book
     * being read again), "STARTED" for one opened at its start, else "UNREAD"; a hold's place, or that it has come. A
     * Libby loan: how far, as Libby's own place was when last read here (Libby's shelf sends no progress, so a loan read
     * only on a phone shows it once opened here, where Libby's reader goes to that place), else "UNREAD" as for a book
     * (2026-09-24: the chip was "not appearing on libby books"; none had been read here since the place was kept).
     * A loan this app can never open (an audiobook, an ebook sent to Kindle) says what it is instead, "AUDIOBOOK" or "IN
     * LIBBY": "UNREAD" would stand over it for the whole loan, however far it was read in Libby (review, F1).
     */
    fun chip(item: ShelfItem): String? = when (item) {
        is ShelfItem.Book -> {
            val read = ReadingTime.percent(item.book.page, item.book.pageCount, item.book.progress)
            when {
                read >= 100 -> "FINISHED"
                read > 0 -> "$read% COMPLETED"
                item.book.finished -> "FINISHED"
                item.book.opened > 0 -> "STARTED"
                else -> "UNREAD"
            }
        }
        is ShelfItem.LibbyLoan -> when {
            item.read >= 100 -> "FINISHED"
            item.read > 0 -> "${item.read}% COMPLETED"
            item.opened > 0 || item.read == 0 -> "STARTED"
            !item.loan.info.readable && item.loan.info.downloadFormat == null -> if (item.loan.info.kind == "audiobook") "AUDIOBOOK" else "IN LIBBY"
            else -> "UNREAD"
        }
        is ShelfItem.LibbyHold -> when {
            item.hold.isAvailable -> "READY TO BORROW"
            item.hold.suspended -> "PAUSED"
            else -> LibbyText.place(item.hold.position)?.uppercase() ?: "ON HOLD"
        }
    }

    /**
     * The compact view's word on the right of the title: how far a book is read ("24%", "Finished"), or where a hold
     * stands ("Ready", "3rd in line"). Null when there is nothing short to say (a Libby loan's end is on its line).
     */
    fun badge(item: ShelfItem): String? = when (item) {
        is ShelfItem.Book -> {
            // where the reader is first: a book marked finished and being read again says how far (the list's rule)
            val read = ReadingTime.percent(item.book.page, item.book.pageCount, item.book.progress)
            when { read > 0 -> "$read%"; item.book.finished -> "Finished"; else -> null }
        }
        is ShelfItem.LibbyLoan -> if (item.read >= 100) "Finished" else if (item.read > 0) "${item.read}%" else null
        is ShelfItem.LibbyHold -> when {
            item.hold.isAvailable -> "Ready"
            item.hold.suspended -> "Paused"
            else -> LibbyText.place(item.hold.position)?.replaceFirstChar { it.uppercase() } ?: "On hold"
        }
    }

    /**
     * The second line in the compact view: the author and the source, then a Libby loan's end (Libby's books show
     * when they expire), or a book's format.
     */
    fun compactLine(item: ShelfItem, now: Long = System.currentTimeMillis()): String = listOfNotNull(
        item.author.ifBlank { null }, item.source.label,
        when (item) {
            is ShelfItem.Book -> if (item.source == Source.LIBBY) loanLine(item.ends, now) ?: item.book.format.uppercase().ifBlank { null } else item.book.format.uppercase().ifBlank { null }
            is ShelfItem.LibbyLoan -> loanLine(item.loan.expires, now)
            is ShelfItem.LibbyHold -> null
        },
    ).joinToString("  ·  ")
}
