// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.ui

import android.content.Context
import com.bookedos.reader.data.*
import com.bookedos.reader.plugin.libby.*
import java.time.Instant
import java.time.ZoneId

/** Only Android's external storage provider defines its document IDs as volume and path. */
internal fun parentFolder(book: Db.Book): String? {
    val uri = android.net.Uri.parse(book.uri)
    if (uri.scheme != "content" || uri.authority != "com.android.externalstorage.documents")
        return null
    val id =
        runCatching { android.provider.DocumentsContract.getDocumentId(uri) }.getOrNull()
            ?: return null
    return id.substringBeforeLast('/', "").takeIf {
        it.contains(':') && it.substringAfter(':').isNotBlank()
    }
}

internal class LibraryEntry(
    val item: ShelfItem,
    val data: LibraryData,
    val info: TitleInfo? = null,
    val folderRule: String? = null,
    val external: Boolean = false,
) {
    val key = item.key
    val meta = if (info == null) data.metadata else data.metadata.supplement(Metadata.from(info))
    val format = (item as? ShelfItem.Book)?.book?.format?.uppercase() ?: "Libby"
    val selected =
        data.categories
            ?: if (meta.subjects.isEmpty() && folderRule != null) setOf(folderRule)
            else Categories.assign(meta.subjects)
    val categories = Categories.expand(selected)
    private val book: Db.Book? = (item as? ShelfItem.Book)?.book
    val internalPercent: Int? =
        book?.let { ReadingTime.percent(it.page, it.pageCount, it.progress) }
    val koPercent: Int? =
        data.history.koFraction?.let {
            if (it == 1.0) 100 else (it * 100 + 1e-7).toInt().coerceIn(0, 99)
        }
    val fromKo = data.history.koActive && koPercent != null
    private val percent: Int? = if (fromKo) koPercent else internalPercent
    val chip = ShelfList.chip(item).orEmpty()
    val status =
        when {
            item is ShelfItem.LibbyHold -> "On hold"
            item is ShelfItem.LibbyLoan && item.read < 0 && item.opened == 0L -> "Unknown"
            data.history.reset -> "Unread"
            chip == "FINISHED" -> "Finished"
            fromKo -> "Reading"
            chip == "UNREAD" -> "Unread"
            else -> "Reading"
        }
    val rereadPercent =
        percent?.takeIf { status == "Finished" && data.history.rereading && it < 100 }
    val reread = rereadPercent != null
    val progress =
        when {
            reread -> "Read · $rereadPercent%"
            status == "Finished" -> "Read"
            status == "Unread" -> "Unread"
            fromKo -> "$koPercent%"
            chip.endsWith("% COMPLETED") -> chip.substringBefore(" ")
            external && status == "Reading" -> "Opened"
            else -> status
        }
    val authors = (listOf(item.author) + meta.authors).filter(String::isNotBlank).distinct()
    val seriesLabel
        get() =
            meta.series +
                when {
                    meta.series.isBlank() -> ""
                    meta.number == null -> " · #?"
                    else -> " #" + meta.number.toString().removeSuffix(".0")
                }

    private val rating =
        data.catalogRating?.let { java.lang.String.format(java.util.Locale.ROOT, "%.1f", it) }

    fun column(key: String) =
        when (key) {
            "series" -> seriesLabel
            "category" -> selected.firstOrNull() ?: Categories.REVIEW
            "my_rating" -> data.rating.takeIf { it in 1..5 }?.let { "$it / 5" }.orEmpty()
            "rating" -> rating?.let { "$it / 5" }.orEmpty()
            "added" -> fields["added"]?.firstOrNull().orEmpty()
            else -> format
        }.ifBlank { "—" }

    /** New is a temporary cover hint, not a fourth reading state. */
    fun ribbon(now: Long): String? =
        when {
            status == "Finished" -> "Read"
            progress.endsWith("%") -> progress
            status == "Reading" -> if (external) "Opened" else "Started"
            status == "Unread" && item.added > 0 && now - item.added in 0L until 7L * 86_400_000L ->
                "New"
            else -> null
        }

    val fields =
        buildMap<String, List<String>> {
            fun field(name: String, vararg values: String) {
                put(name, values.filter(String::isNotBlank).map(::normalized))
            }
            field("title", item.title)
            field("author", item.author, *meta.authors.toTypedArray())
            field("format", format)
            field("status", status, if (status == "Finished") "Read" else "")
            field("source", item.source.label)
            field("series", meta.series)
            field("series_index", meta.number?.toString().orEmpty())
            field("language", meta.language)
            field("publisher", meta.publisher)
            field("date", meta.date)
            field("rating", rating.orEmpty())
            field("my_rating", data.rating.takeIf { it in 1..5 }?.toString().orEmpty())
            field("identifier", *meta.identifiers.toTypedArray())
            field("category", *categories.sorted().toTypedArray())
            field("tag", *meta.subjects.map { it.term }.toTypedArray())
            field(
                "added",
                if (item.added > 0)
                    Instant.ofEpochMilli(item.added)
                        .atZone(ZoneId.systemDefault())
                        .toLocalDate()
                        .toString()
                else "",
            )
        }
    val terms = fields.values.flatten()

    fun sortField(name: String) =
        when (name) {
            "progress" ->
                when (status) {
                    "Unread" -> "0"
                    "Finished" -> if (reread) percent.toString() else "100"
                    else -> progress.takeIf { it.endsWith("%") }?.dropLast(1)
                }
            "category" -> selected.firstOrNull()?.let(::normalized)
            "opened" -> item.opened.takeIf { it > 0 }?.toString()
            "added" -> item.added.takeIf { it > 0 }?.toString()
            else -> fields[name]?.firstOrNull()
        }
}

internal class LibraryRepository(private val ctx: Context, private val db: Db) {
    fun load(shelf: Shelf?): List<LibraryEntry> {
        val ends = hashMapOf<Long, Long>()
        val refs = hashMapOf<Long, String>()
        val books = db.libraryBooks(ends, refs)
        val byRef = shelf?.loans.orEmpty().associateBy { "${it.cardId}/${it.info.id}" }
        val store = if (shelf == null) null else LibbyStore(ctx)
        val all =
            ShelfList.items(
                books,
                ends,
                shelf?.loans.orEmpty(),
                refs.values.toSet(),
                { store?.openedAt(it) ?: 0L },
                { store?.readPercent(it) ?: -1 },
                {
                    LibraryActivity.offlineState(
                        store?.offline(it),
                        LibbyDownloadActivity.progress[it],
                    )
                },
            )
        val details = LibraryMetadata(db).snapshot()
        val prefs = Prefs(ctx)
        return (all + shelf?.holds.orEmpty().map { ShelfItem.LibbyHold(it) }).map { item ->
            when (item) {
                is ShelfItem.Book ->
                    LibraryEntry(
                        item,
                        details[item.book.id] ?: LibraryData(),
                        byRef[refs[item.book.id]]?.info,
                        if (item.source == Source.LOCAL)
                            parentFolder(item.book)?.let(prefs::folderCategory)
                        else null,
                        prefs.openedExternally(item.book),
                    )
                is ShelfItem.LibbyLoan -> LibraryEntry(item, LibraryData(), item.loan.info)
                is ShelfItem.LibbyHold -> LibraryEntry(item, LibraryData(), item.hold.info)
            }
        }
    }
}

internal typealias Predicate = (LibraryEntry) -> Boolean

/**
 * Parse into predicates once per edit. Quoted strings remain a single token even after a field
 * name.
 */
internal class LibraryQuery(input: String) {
    private val tokens = mutableListOf<String>()
    private var index = 0
    private val peek
        get() = tokens.getOrNull(index)

    init {
        require(input.length <= 512) { "Use a shorter search" }
        var quoted = false
        val word = StringBuilder()
        fun flush() {
            if (word.isNotEmpty()) {
                tokens += word.toString()
                word.clear()
            }
        }
        for (c in input) when {
            c == '"' -> {
                quoted = !quoted
                word.append(c)
            }
            quoted -> word.append(c)
            c.isWhitespace() -> flush()
            c == '(' || c == ')' -> {
                flush()
                tokens += c.toString()
            }
            else -> word.append(c)
        }
        require(!quoted) { "Close the quotation mark" }
        flush()
        require(tokens.size <= 100) { "Use fewer search terms" }
    }

    fun parse(): Predicate {
        if (tokens.isEmpty()) return { true }
        val result = or()
        require(peek == null) { "Unexpected closing parenthesis" }
        return result
    }

    private fun take(value: String): Boolean {
        if (!peek.equals(value, true)) return false
        index++
        return true
    }

    private fun or(): Predicate {
        val parts = mutableListOf(and())
        while (take("or")) parts += and()
        return { e -> parts.any { it(e) } }
    }

    private fun and(): Predicate {
        val parts = mutableListOf(atom())
        while (peek != null && peek != ")" && !peek.equals("or", true)) {
            take("and")
            parts += atom()
        }
        return { e -> parts.all { it(e) } }
    }

    private fun atom(): Predicate {
        if (take("not")) {
            val p = atom()
            return { !p(it) }
        }
        if (take("(")) {
            val p = or()
            require(take(")")) { "Close the parenthesis" }
            return p
        }
        val token = peek ?: throw IllegalArgumentException("Add a search term")
        require(token.lowercase() !in listOf("and", "or", ")")) { "Add a search term" }
        index++
        val key = if (token.startsWith('"')) "" else token.substringBefore(':', "").lowercase()
        require(key.isEmpty() || key in fields) { "Unknown field · $key" }
        val literal = if (key.isEmpty()) token else token.substringAfter(':')
        val text = normalized(literal.replace("\"", ""))
        val op = listOf("<=", ">=", "=", "<", ">").firstOrNull { text.startsWith(it) }.orEmpty()
        val value = text.removePrefix(op)
        require(value.isNotEmpty()) { "Add a value" }
        val numeric = key == "series_index" || key == "rating" || key == "my_rating"
        if (numeric) require(value.toDoubleOrNull()?.isFinite() == true) { "Enter a number" }
        return { e ->
            val candidates = if (key.isEmpty()) e.terms else e.fields[key].orEmpty()
            candidates.any { s ->
                if (op.isEmpty() && !numeric) s.contains(value)
                else {
                    val comparison =
                        if (numeric) s.toDouble().compareTo(value.toDouble())
                        else s.compareTo(value)
                    when (op) {
                        ">" -> comparison > 0
                        "<" -> comparison < 0
                        ">=" -> comparison >= 0
                        "<=" -> comparison <= 0
                        else -> comparison == 0
                    }
                }
            }
        }
    }

    companion object {
        val fields =
            listOf(
                "title",
                "author",
                "format",
                "status",
                "source",
                "series",
                "series_index",
                "language",
                "publisher",
                "date",
                "rating",
                "my_rating",
                "identifier",
                "category",
                "tag",
                "added",
            )

        fun promote(order: List<String>, field: String): List<String> {
            val current = order.firstOrNull()
            val next =
                if (current?.removePrefix("-") == field) {
                    if (current.startsWith("-")) field else "-$field"
                } else if (
                    field in
                        listOf(
                            "recent",
                            "opened",
                            "added",
                            "progress",
                            "rating",
                            "my_rating",
                            "date",
                        )
                )
                    "-$field"
                else field
            return (listOf(next) + order.filter { it.removePrefix("-") != field }).take(3)
        }

        fun sorted(items: List<LibraryEntry>, order: List<String>): List<LibraryEntry> {
            val specs = order.map { it.removePrefix("-") to it.startsWith("-") }
            return items.sortedWith { a, b ->
                var result =
                    (a.item is ShelfItem.LibbyHold).compareTo(b.item is ShelfItem.LibbyHold)
                for ((key, desc) in specs) {
                    if (result != 0) break
                    // Compare timestamps directly on the default sort. Undated loans come last.
                    if (key == "recent") {
                        val x = a.item.recent
                        val y = b.item.recent
                        result =
                            when {
                                x == 0L || y == 0L -> (x == 0L).compareTo(y == 0L)
                                desc -> y.compareTo(x)
                                else -> x.compareTo(y)
                            }
                        continue
                    }
                    val av = a.sortField(key)
                    val bv = b.sortField(key)
                    if (av == null || bv == null) {
                        result = (av == null).compareTo(bv == null)
                        continue
                    }
                    result =
                        when (key) {
                            "added",
                            "opened",
                            "rating",
                            "my_rating",
                            "progress",
                            "series_index" -> av.toDouble().compareTo(bv.toDouble())
                            else -> av.compareTo(bv)
                        } * if (desc) -1 else 1
                    if (key == "series" && result == 0 && specs.none { it.first == "series_index" })
                        result =
                            compareValues(
                                a.meta.number ?: Double.MAX_VALUE,
                                b.meta.number ?: Double.MAX_VALUE,
                            )
                }
                if (result == 0 && specs.firstOrNull()?.first == "my_rating") {
                    result = b.item.recent.compareTo(a.item.recent)
                }
                if (result == 0 && specs.firstOrNull()?.first == "recent") {
                    result = b.item.localId.compareTo(a.item.localId)
                }
                if (result == 0) a.key.compareTo(b.key) else result
            }
        }
    }
}

internal data class Scope(
    val status: String = "",
    val category: String = "",
    val source: String = "",
    val collection: Long = -1,
    val author: String = "",
    val series: String = "",
) {
    fun matches(e: LibraryEntry) =
        (status.isEmpty() || status == e.status) &&
            (category.isEmpty() || category in e.categories) &&
            (source.isEmpty() || source == e.item.source.key) &&
            (collection < 0 || collection in e.data.collections) &&
            (author.isBlank() || author in e.authors) &&
            (series.isBlank() || series == e.meta.series)

    fun labels(groups: List<Db.Collection>) =
        listOf(
                if (status == "Finished") "Read" else status,
                category,
                author,
                series,
                Source.byKey(source)?.label.orEmpty(),
                if (collection < 0) ""
                else groups.find { it.id == collection }?.name ?: "Missing collection",
            )
            .filter(String::isNotBlank)

    fun json() =
        org.json
            .JSONObject()
            .put("status", status)
            .put("category", category)
            .put("source", source)
            .put("collection", collection)
            .put("author", author)
            .put("series", series)

    companion object {
        fun from(o: org.json.JSONObject) =
            Scope(
                o.optString("status"),
                o.optString("category"),
                o.optString("source"),
                o.optLong("collection", -1),
                o.optString("author"),
                o.optString("series"),
            )
    }

    fun counts(items: List<LibraryEntry>): Pair<Map<String, Int>, Map<String, Int>> {
        val statuses = mutableMapOf<String, Int>()
        val categories = mutableMapOf<String, Int>()
        val byStatus = copy(status = "")
        val byCategory = copy(category = "")
        for (item in items) {
            if (byStatus.matches(item)) statuses[item.status] = (statuses[item.status] ?: 0) + 1
            if (byCategory.matches(item))
                item.categories.forEach { categories[it] = (categories[it] ?: 0) + 1 }
        }
        return statuses to categories
    }
}
