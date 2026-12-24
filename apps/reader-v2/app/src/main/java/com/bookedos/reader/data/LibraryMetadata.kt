// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.data

import android.database.sqlite.SQLiteDatabase
import com.bookedos.reader.engine.epub.Opf
import com.bookedos.reader.engine.epub.ZipEntries
import com.bookedos.reader.plugin.libby.TitleInfo
import java.io.File
import java.text.Normalizer
import java.util.zip.ZipFile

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

data class Subject(val term: String, val scheme: String = "", val code: String = "")

internal data class Metadata(
    val subjects: List<Subject> = emptyList(),
    val authors: List<String> = emptyList(),
    val identifiers: List<String> = emptyList(),
    val series: String = "",
    val number: Double? = null,
    val language: String = "",
    val date: String = "",
    val publisher: String = "",
    val synopsis: String = "",
) {
    fun supplement(other: Metadata) =
        Metadata(
            (subjects + other.subjects).distinct(),
            (authors + other.authors).distinct(),
            (identifiers + other.identifiers).distinct(),
            series.ifBlank { other.series },
            number ?: other.number?.takeIf { series.isBlank() || series == other.series },
            language.ifBlank { other.language },
            date.ifBlank { other.date },
            publisher.ifBlank { other.publisher },
            synopsis.ifBlank { other.synopsis },
        )

    companion object {
        fun from(info: TitleInfo) =
            Metadata(
                info.subjects.map { Subject(it) },
                listOf(info.author),
                listOf(info.isbn).filter(String::isNotBlank),
                info.series,
                info.seriesOrder.toDoubleOrNull(),
                info.languages.firstOrNull().orEmpty(),
                info.year,
                info.publisher,
                info.description,
            )
    }
}

internal fun normalized(s: String) =
    Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(marks, "").trim()

private val marks = Regex("\\p{Mn}+")

/** Exact subject aliases only. Never infer genre from title, synopsis or book text. */
internal object Categories {
    const val VERSION = 3
    private val terms =
        linkedMapOf(
            "Fiction" to
                "fiction & literature|fiction|adventure stories|western stories|literature|novels|roman|romans|literary fiction|historical fiction|historical mystery|classics|novela|ficcion|contes|short stories",
            "Fiction / Mystery" to
                "mysteries & thrillers|mystery|mysteries|detective fiction|crime fiction|thrillers|policier|thriller|mystery and detective stories|detective and mystery stories|roman policier|misterio",
            "Fiction / Fantasy" to
                "fantasy|fantasy fiction|fantastique|epic fantasy|fantasia|fantasy literature",
            "Fiction / Science fiction" to
                "science fiction|sci-fi|science-fiction|dystopian fiction|ciencia ficcion|science fiction stories|science-fiction francaise",
            "Fiction / Romance" to
                "romance|romance fiction|love stories|roman sentimental|novela romantica",
            "Biography & Memoir" to
                "biographies & memoirs|biography|memoir|memoirs|autobiography|biographie|biografia|biography & autobiography",
            "History" to
                "history|histoire|historia|geschichte|world history|ancient history|military history",
            "Science & Nature" to
                "science|nature|physics|chemistry|biology|astronomy|mathematics|natural history|environment|ecology",
            "Science & Nature / Wildlife" to "wildlife|birds|ornithology|animals|zoology|oiseaux",
            "Technology" to
                "computers & internet|technology|computers|computer science|programming|programmation|engineering|software|informatique",
            "Arts & Culture" to
                "art|arts|architecture|design|photography|music|poetry|poesie|poesia|drama",
            "Business" to "business & personal finance|business|finance|economics|management|business & economics",
            "Society" to
                "society|social science|sociology|politics|philosophy|religion|political science|education",
            "Travel" to "travel & adventure|travel|voyages|voyage|guidebooks",
            "Health" to "health, mind & body|health|medicine|fitness|nutrition|psychology|health & fitness",
            "Children & YA" to
                "kids|young adult|juvenile fiction|juvenile nonfiction|juvenile literature|children's stories|children|children's literature|young adult fiction|jeunesse",
            "Comics" to "comics|manga|graphic novels|comics & graphic novels|bande dessinee",
            "Reference" to "reference|dictionaries|encyclopedias|language study",
        )
    val names = terms.keys.toList()
    private val aliases = buildMap {
        terms.forEach { (name, words) ->
            put(normalized(name), name)
            words.split('|').forEach { put(it, name) }
        }
    }
    private val codes =
        mapOf(
            "FIC" to "Fiction",
            "BIO" to "Biography & Memoir",
            "HIS" to "History",
            "SCI" to "Science & Nature",
            "NAT" to "Science & Nature",
            "COM" to "Technology",
            "TRV" to "Travel",
            "BUS" to "Business",
            "ART" to "Arts & Culture",
            "JUV" to "Children & YA",
        )

    fun assign(subjects: List<Subject>): Set<String> {
        val found = linkedSetOf<String>()
        for (s in subjects) {
            val code = s.code.ifBlank { s.term }.uppercase()
            val coded =
                if (s.scheme.contains("bisac", true) && code.matches(Regex("[A-Z]{3}[0-9]{6}")))
                    codes[code.take(3)]
                else null
            // Library subject headings qualify a topic after a double dash.
            val term = normalized(s.term)
            val parts = term.split(" -- ")
            val qualifier =
                parts.drop(1).firstNotNullOfOrNull {
                    when (it) {
                        "juvenile fiction",
                        "juvenile literature" -> "Children & YA"
                        "fiction" -> "Fiction"
                        "poetry",
                        "drama" -> "Arts & Culture"
                        "biography" -> "Biography & Memoir"
                        "description and travel" -> "Travel"
                        else -> null
                    }
                }
            val alias =
                aliases[term]
                    ?: qualifier
                    ?: if ("history" in parts.drop(1)) "History" else aliases[parts.first()]
            if (coded != null && alias != null && coded != alias.substringBefore(" / "))
                return emptySet()
            (coded ?: alias)?.let { found.add(it) }
        }
        // A specific branch already includes its parent when browsing.
        if (found.any { it.startsWith("Fiction / ") }) found.remove("Fiction")
        return found
    }

    fun expand(names: Set<String>): Set<String> =
        names + names.map { it.substringBefore(" / ") }
}

internal data class Review(
    val source: String,
    val writer: String,
    val body: String,
    val stars: Int,
    val spoiler: Boolean,
    val date: String,
)

internal data class LibraryData(
    val metadata: Metadata = Metadata(),
    val categories: Set<String>? = null,
    var rating: Int = 0,
    val history: ReadingHistory = ReadingHistory(),
    val catalogRating: Double? = null,
    val collections: Set<Long> = emptySet(),
)

/** Versioned evidence is replaceable. Manual decisions and reviews have independent lifetimes. */
internal class LibraryMetadata(private val db: Db) {
    companion object {
        fun create(w: SQLiteDatabase) {
            w.execSQL(
                """CREATE TABLE library_meta(book INTEGER, source TEXT, series TEXT, position REAL,
                language TEXT, published TEXT, publisher TEXT, synopsis TEXT, stamp TEXT, PRIMARY KEY(book,source))"""
            )
            w.execSQL(
                """CREATE TABLE library_term(book INTEGER, source TEXT, kind TEXT, ordinal INTEGER,
                value TEXT, scheme TEXT, code TEXT, PRIMARY KEY(book,source,kind,ordinal))"""
            )
            w.execSQL("CREATE INDEX library_lookup ON library_term(kind,value,book)")
            // A blank row represents an explicit empty choice, distinct from automatic.
            w.execSQL(
                "CREATE TABLE library_choice(book INTEGER, category TEXT, PRIMARY KEY(book,category))"
            )
            w.execSQL("CREATE INDEX library_category ON library_choice(category,book)")
            w.execSQL(
                """CREATE TABLE library_review(book INTEGER, source TEXT, writer TEXT, body TEXT,
                stars INTEGER, spoiler INTEGER, written TEXT, PRIMARY KEY(book,source,writer))"""
            )
            for (t in listOf("library_meta", "library_term", "library_choice", "library_review")) {
                w.execSQL(
                    "CREATE TRIGGER remove_$t AFTER DELETE ON books BEGIN DELETE FROM $t WHERE book=OLD.id; END"
                )
            }
        }
    }

    private fun write(id: Long, block: (SQLiteDatabase) -> Unit) {
        val w = db.writableDatabase
        w.beginTransactionNonExclusive()
        try {
            if (db.book(id) != null) block(w)
            w.setTransactionSuccessful()
        } finally {
            w.endTransaction()
        }
    }

    fun choose(id: Long, names: Set<String>?) =
        write(id) { w ->
            w.delete("library_choice", "book=?", arrayOf(id.toString()))
            names
                ?.ifEmpty { setOf("") }
                ?.forEach { w.execSQL("INSERT INTO library_choice VALUES(?,?)", arrayOf<Any?>(id, it)) }
        }

    fun chosen(id: Long): Set<String>? =
        db.readableDatabase
            .rawQuery("SELECT category FROM library_choice WHERE book=?", arrayOf(id.toString()))
            .use { c ->
                if (c.count == 0) null
                else
                    buildSet {
                        while (c.moveToNext()) c.getString(0).takeIf(String::isNotBlank)?.let {
                            add(it)
                        }
                    }
            }

    /** Only the numeric summary is indexed. Review text stays in the disposable cache. */
    fun catalogRating(id: Long, title: String, author: String, score: Double?) =
        write(id) { w ->
            w.delete("library_term", "book=? AND kind='rating'", arrayOf(id.toString()))
            if (score != null && score in 1.0..5.0)
                w.execSQL(
                    "INSERT INTO library_term VALUES(?, 'Catalog', 'rating', 0, ?, ?, ?)",
                    arrayOf<Any?>(id, score.toString(), title, author),
                )
        }

    fun clearReview(id: Long) =
        write(id) {
            it.delete(
                "library_review",
                "book=? AND source='' AND writer=''",
                arrayOf(id.toString()),
            )
        }

    fun review(id: Long, review: Review) =
        write(id) { w ->
            with(review) {
                require(stars in 0..5 && body.length <= 32000)
                w.execSQL(
                    "INSERT OR REPLACE INTO library_review VALUES(?,?,?,?,?,?,?)",
                    arrayOf<Any?>(id, source, writer, body, stars, if (spoiler) 1 else 0, date),
                )
            }
        }

    fun reviews(id: Long) =
        db.readableDatabase
            .rawQuery(
                "SELECT source,writer,body,stars,spoiler,written FROM library_review WHERE book=? ORDER BY source,writer",
                arrayOf(id.toString()),
            )
            .use { c ->
                buildList {
                    while (c.moveToNext()) add(
                        Review(
                            c.getString(0),
                            c.getString(1),
                            c.getString(2),
                            c.getInt(3),
                            c.getInt(4) == 1,
                            c.getString(5),
                        )
                    )
                }
            }

    fun synopsis(id: Long) = description(id).first

    fun description(id: Long) =
        db.readableDatabase
            .rawQuery(
                "SELECT synopsis,source,stamp FROM library_meta WHERE book=? AND synopsis<>'' ORDER BY source LIMIT 1",
                arrayOf(id.toString()),
            )
            .use {
                if (!it.moveToFirst()) "" to ""
                else it.getString(0) to if (it.getString(1) == "Online")
                    it.getString(2).substringAfter(':', "") else ""
            }

    fun put(id: Long, source: String, m: Metadata, stamp: String = "") =
        write(id) { w ->
            w.execSQL(
                "INSERT OR REPLACE INTO library_meta VALUES(?,?,?,?,?,?,?,?,?)",
                arrayOf<Any?>(
                    id,
                    source,
                    m.series,
                    m.number,
                    m.language,
                    m.date,
                    m.publisher,
                    m.synopsis.take(32000),
                    stamp,
                ),
            )
            w.delete("library_term", "book=? AND source=?", arrayOf(id.toString(), source))
            fun terms(kind: String, list: List<Subject>) =
                list.forEachIndexed { index, s ->
                    w.execSQL(
                        "INSERT INTO library_term VALUES(?,?,?,?,?,?,?)",
                        arrayOf<Any?>(id, source, kind, index, s.term, s.scheme, s.code),
                    )
                }
            terms("subject", m.subjects)
            terms("author", m.authors.map { Subject(it) })
            terms("id", m.identifiers.map { Subject(it) })
        }

    private fun stamp(file: File) = "${Categories.VERSION}:${file.length()}:${file.lastModified()}"

    fun index(id: Long, file: File): Boolean {
        if (!file.extension.equals("epub", true) || !file.isFile) return false
        var flags = ""
        val m =
            try {
                ZipFile(file).use { zip ->
                    val entries = ZipEntries(zip)
                    val path =
                        Opf.pathFromContainer(entries.text("META-INF/container.xml") ?: return false)
                            ?: return false
                    val opf = Opf.parse(entries.text(path) ?: return false, path)
                    if (opf.title.isBlank()) flags += ":untitled"
                    if (opf.coverPath?.let(entries::has) != true) {
                        // EPUB 2 sometimes embeds an undeclared cover in the first spine page.
                        val first = opf.spine.firstOrNull()
                        val image = first?.mediaType?.startsWith("image/") == true ||
                            first?.let { entries.entry(it.path) }?.let { entry ->
                                zip.getInputStream(entry).use {
                                    val buf = ByteArray(16384)
                                    val n = it.read(buf).coerceAtLeast(0)
                                    Regex("""<(?:[a-z]+:)?(?:img|image|svg)\b""", RegexOption.IGNORE_CASE)
                                        .containsMatchIn(String(buf, 0, n))
                                }
                            } == true
                        if (!image) flags += ":page"
                    }
                    opf.metadata
                }
            } catch (_: Exception) {
                Metadata()
            }
        put(id, "EPUB", m, stamp(file) + flags)
        return true
    }

    /** Each committed stamp is a checkpoint. Do not hold a cursor across package I/O. */
    fun backfill(active: () -> Boolean, changed: () -> Unit) {
        var after = 0L
        var pending = 0
        while (active()) {
            val batch =
                db.readableDatabase
                    .rawQuery(
                        """SELECT b.id,b.path,m.stamp FROM books b
                LEFT JOIN library_meta m ON m.book=b.id AND m.source='EPUB'
                WHERE b.id>? AND b.format='epub' ORDER BY b.id LIMIT 32""",
                        arrayOf(after.toString()),
                    )
                    .use { c ->
                        buildList {
                            while (c.moveToNext()) add(
                                Triple(c.getLong(0), File(c.getString(1)), c.getString(2))
                            )
                        }
                    }
            if (batch.isEmpty()) break
            for ((id, file, old) in batch) {
                if (!active()) return
                after = id
                val current = stamp(file)
                if (old == current || old?.startsWith("$current:") == true) continue
                if (!index(id, file)) continue
                if (++pending == 64) {
                    changed()
                    pending = 0
                }
            }
        }
        if (pending > 0 && active()) changed()
    }

    /** Fixed query count independent of library size. Leave long fields on disk. */
    fun snapshot(): Map<Long, LibraryData> {
        val out = mutableMapOf<Long, LibraryData>()
        fun rows(sql: String, row: (LibraryData, android.database.Cursor) -> LibraryData) {
            db.readableDatabase.rawQuery(sql, null).use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    out[id] = row(out[id] ?: LibraryData(), c)
                }
            }
        }
        rows(
            "SELECT book,series,position,language,published,publisher FROM library_meta ORDER BY source"
        ) { d, c ->
            d.copy(
                metadata =
                    d.metadata.supplement(
                        Metadata(
                            series = c.getString(1),
                            number = if (c.isNull(2)) null else c.getDouble(2),
                            language = c.getString(3),
                            date = c.getString(4),
                            publisher = c.getString(5),
                        )
                    )
            )
        }
        rows(
            """SELECT t.book,t.value FROM library_term t JOIN books b ON b.id=t.book
          WHERE t.kind='rating' AND t.scheme=b.title AND t.code=b.author"""
        ) { d, c ->
            d.copy(catalogRating = c.getDouble(1))
        }
        rows(
            "SELECT book,kind,value,scheme,code FROM library_term WHERE kind<>'rating' ORDER BY book,source,ordinal"
        ) { d, c ->
            val m = d.metadata
            val v = c.getString(2)
            d.copy(
                metadata =
                    when (c.getString(1)) {
                        "subject" ->
                            m.copy(
                                subjects = m.subjects + Subject(v, c.getString(3), c.getString(4))
                            )
                        "author" -> m.copy(authors = m.authors + v)
                        else -> m.copy(identifiers = m.identifiers + v)
                    }
            )
        }
        rows("SELECT book,category FROM library_choice") { d, c ->
            d.copy(categories = (d.categories.orEmpty() + c.getString(1)) - "")
        }
        rows("""SELECT book,stars,ko_fraction,ko_time,internal_time,rereading,reset
                FROM reading_history WHERE stars IS NOT NULL OR ko_time>0 OR rereading=1 OR reset=1""") { d, c ->
            d.copy(
                rating = c.getInt(1),
                history = ReadingHistory(
                    if (c.isNull(2)) null else c.getDouble(2),
                    c.getLong(3) > 0 && c.getLong(3) >= c.getLong(4),
                    c.getInt(5) == 1, c.getInt(6) == 1, c.getLong(3)
                )
            )
        }
        rows("SELECT book,collection FROM collection_books") { d, c ->
            d.copy(collections = d.collections + c.getLong(1))
        }
        return out
    }
}
