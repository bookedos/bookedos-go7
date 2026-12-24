// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.data

import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import org.json.JSONArray
import org.json.JSONObject

/** One book per lookup. Never send a shelf, URI, notes or book text. */
internal data class LookupKey(val isbn: String?, val title: String, val author: String) {
    val canSearch
        get() = title.isNotBlank() && author.isNotBlank()

    companion object {
        fun from(ids: List<String>, title: String, author: String): LookupKey? {
            val isbn = ids.mapNotNull(::isbn13).firstOrNull()
            // An ISBN can itself be the filename-derived title. Never send a raw filename.
            if (isbn == null && author.isBlank())
                return isbn13(title)?.let { LookupKey(it, "", "") }
            val key = LookupKey(isbn, title.trim().take(240), author.trim().take(160))
            return key.takeIf { isbn != null || it.canSearch }
        }

        private fun isbn13(raw: String): String? {
            val s =
                raw.trim()
                    .uppercase()
                    .removePrefix("URN:")
                    .removePrefix("ISBN:")
                    .replace(Regex("""[\s-]"""), "")
            val base =
                when {
                    s.matches(Regex("""97[89]\d{10}""")) -> s.take(12)
                    s.matches(Regex("""\d{9}[\dX]""")) -> {
                        if (
                            s.indices.sumOf { i ->
                                (10 - i) * (if (s[i] == 'X') 10 else s[i] - '0')
                            } % 11 != 0
                        )
                            return null
                        "978" + s.take(9)
                    }
                    else -> return null
                }
            val sum = base.indices.sumOf { (base[it] - '0') * (1 + 2 * (it % 2)) }
            val full = base + (10 - sum % 10) % 10
            return full.takeIf { s.length == 10 || s == full }
        }
    }
}

internal data class BookInfo(
    val synopsis: String = "",
    val source: String = "",
    val link: String = "",
    val stars: Double = 0.0,
    val ratings: Int = 0,
    val reviews: List<Review> = emptyList(),
    val unavailable: Boolean = false,
    val ratingSource: String = source,
    val subjects: List<String> = emptyList(),
    val artwork: String = "",
    val author: String = "",
    val published: String = "",
    val title: String = "",
    val enriched: Boolean = false,
)

/** Bound traffic during rapid About paging, including across activity recreation. */
private object CatalogHttp {
    private val times = HashMap<String, ArrayDeque<Long>>()

    @Synchronized
    private fun permit(host: String) {
        val recent = times.getOrPut(host) { ArrayDeque() }
        val now = SystemClock.elapsedRealtime()
        while (recent.isNotEmpty() && now - recent.first() >= 60_000) recent.removeFirst()
        if (host == "openlibrary.org" && recent.isNotEmpty()) {
            val delay = recent.last() + 1050 - now
            if (delay > 0) Thread.sleep(delay)
        }
        if (host == "itunes.apple.com" && recent.size >= 18) throw IOException("Catalog busy")
        recent.addLast(SystemClock.elapsedRealtime())
    }

    fun read(address: String): JSONObject {
        val url = URL(address)
        permit(url.host)
        val conn = url.openConnection() as HttpsURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 3500
            conn.readTimeout = 5000
            conn.setRequestProperty("User-Agent", "BookedReader/1.0 (Android; book details)")
            conn.setRequestProperty("Accept", "application/json")
            if (conn.responseCode != 200) throw IOException("Catalog unavailable")
            val data =
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { input ->
                    val buf = CharArray(4096)
                    buildString {
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            if (length + n > 768000) throw IOException("Catalog response too large")
                            append(buf, 0, n)
                        }
                    }
                }
            return JSONObject(data)
        } finally {
            conn.disconnect()
        }
    }
}

internal class BookLookup(
    cache: File,
    private val read: (String) -> JSONObject = CatalogHttp::read,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val directory = File(cache, "book-lookup-v1")

    private fun file(key: LookupKey): File {
        val bytes =
            MessageDigest.getInstance("SHA-256")
                .digest(
                    listOf(key.isbn.orEmpty(), key.title, key.author)
                        .joinToString("\u0000")
                        .toByteArray()
                )
        return File(directory, bytes.joinToString("") { "%02x".format(it) })
    }

    data class Cached(val info: BookInfo, val fresh: Boolean)

    fun cached(key: LookupKey): Cached? =
        runCatching {
                val f = file(key)
                if (!f.isFile || f.length() > 512000) return null
                val obj = JSONObject(f.readText())
                val reviews =
                    obj.getJSONArray("reviews").objects().map { r ->
                        Review(
                            "Apple Books",
                            r.getString("by"),
                            r.getString("body"),
                            r.getInt("stars"),
                            false,
                            r.getString("date"),
                        )
                    }
                val info =
                    BookInfo(
                        obj.getString("synopsis"),
                        obj.getString("source"),
                        obj.getString("link"),
                        obj.getDouble("stars"),
                        obj.getInt("ratings"),
                        reviews,
                        ratingSource = obj.getString("ratingSource"),
                        subjects = obj.strings("subjects"),
                        artwork = obj.optString("artwork"),
                        author = obj.optString("author"),
                        published = obj.optString("published"),
                        title = obj.optString("title"),
                        enriched = obj.optBoolean("enriched"),
                    )
                Cached(
                    info,
                    !obj.optBoolean("partial") &&
                        now() - obj.getLong("at") in
                            0 until (if (reviews.isEmpty()) 12L else 168L) * 3600000L,
                )
            }
            .getOrNull()

    fun save(key: LookupKey, info: BookInfo) {
        val obj =
            JSONObject()
                .put("at", now())
                .put("partial", info.unavailable)
                .put("ratingSource", info.ratingSource)
                .put("subjects", JSONArray(info.subjects))
                .put("artwork", info.artwork)
                .put("author", info.author)
                .put("published", info.published)
                .put("title", info.title)
                .put("enriched", info.enriched)
                .put("source", info.source)
                .put("link", info.link)
                .put("synopsis", info.synopsis)
                .put("stars", info.stars)
                .put("ratings", info.ratings)
                .put(
                    "reviews",
                    JSONArray().apply {
                        info.reviews.forEach {
                            put(
                                JSONObject()
                                    .put("by", it.writer)
                                    .put("stars", it.stars)
                                    .put("date", it.date)
                                    .put("body", it.body)
                            )
                        }
                    },
                )
        directory.mkdirs()
        val tmp = File.createTempFile("details", ".tmp", directory)
        try {
            tmp.writeText(obj.toString())
            tmp.renameTo(file(key))
        } finally {
            tmp.delete()
        }
    }

    private fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONObject.strings(field: String): List<String> {
        val array = optJSONArray(field) ?: return emptyList()
        return (0 until minOf(array.length(), 64))
            .mapNotNull {
                (array.opt(it) as? String)?.trim()?.takeIf { value -> value.length in 1..160 }
            }
            .distinct()
    }

    private fun enc(text: String) = URLEncoder.encode(text, "UTF-8")

    private fun words(text: String) =
        normalized(text).replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim()

    // Arbitrary subtitles can identify a different volume of a series.
    private fun sameTitle(a: String, b: String): Boolean {
        fun main(t: String) = words(t).removeSuffix(" a novel").removeSuffix(" a memoir")
        return main(a).isNotBlank() && main(a) == main(b)
    }

    private fun sameAuthor(a: String, b: String): Boolean {
        fun parts(text: String) = words(text).split(" ").filter { it.length > 1 }.toSet()
        val first = parts(a)
        val second = parts(b)
        return words(a).isNotBlank() && words(a) == words(b) ||
            (minOf(first.size, second.size) >= 2 &&
                (first.containsAll(second) || second.containsAll(first)))
    }

    private fun apple(key: LookupKey, read: (String) -> JSONObject): BookInfo? {
        val base = "https://itunes.apple.com"
        fun find(url: String, byISBN: Boolean) =
            read(url).getJSONArray("results").objects().firstOrNull {
                it.optString("kind") == "ebook" &&
                    it.optLong("trackId") > 0 &&
                    (key.title.isBlank() || sameTitle(it.optString("trackName"), key.title)) &&
                    (byISBN || sameAuthor(it.optString("artistName"), key.author))
            }
        val item =
            key.isbn?.let { find("$base/lookup?isbn=$it&entity=ebook&country=us", true) }
                ?: if (key.canSearch)
                    find(
                        "$base/search?term=" +
                            enc(key.title + " " + key.author) +
                            "&entity=ebook&country=us&limit=8",
                        false,
                    )
                else null
        if (item == null) return null
        val id = item.getLong("trackId")
        val info =
            BookInfo(
                item.optString("description", "").take(32000),
                "Apple Books",
                "https://books.apple.com/us/book/id$id",
                item.optDouble("averageUserRating", 0.0),
                item.optInt("userRatingCount"),
                subjects = item.strings("genres").filterNot { it == "Books" },
                artwork = CatalogCover.apple(item.optString("artworkUrl100")),
                title = item.optString("trackName").trim().take(240),
                author = item.optString("artistName").trim().take(160),
                published = item.optString("releaseDate").take(10),
            )
        if (item.has("userRatingCount") && info.ratings == 0) return info
        return try {
            val feed =
                read("$base/us/rss/customerreviews/id=$id/sortBy=mostRecent/json")
                    .getJSONObject("feed")
            val reviews =
                feed
                    .optJSONArray("entry")
                    ?.objects()
                    .orEmpty()
                    .mapNotNull { entry ->
                        fun label(name: String) =
                            entry.optJSONObject(name)?.optString("label").orEmpty().trim()
                        val by =
                            entry
                                .optJSONObject("author")
                                ?.optJSONObject("name")
                                ?.optString("label")
                                .orEmpty()
                                .trim()
                        val body = label("content")
                        val score = label("im:rating").toIntOrNull() ?: return@mapNotNull null
                        if (by.isBlank() || body.isBlank() || score !in 1..5) return@mapNotNull null
                        Review(
                            "Apple Books",
                            by.take(100),
                            body.take(8000),
                            score,
                            false,
                            label("updated").take(10),
                        )
                    }
                    .distinctBy { it.writer to it.body }
                    .take(5)
            info.copy(reviews = reviews)
        } catch (_: IOException) {
            info.copy(unavailable = true)
        } catch (_: org.json.JSONException) {
            info.copy(unavailable = true)
        }
    }

    private fun openLibrary(key: LookupKey, read: (String) -> JSONObject): BookInfo? {
        val base = "https://openlibrary.org"
        fun find(q: String, byISBN: Boolean) =
            read(
                    "$base/search.json?$q&fields=key,title,author_name,ratings_average,ratings_count,cover_i,subject,first_publish_year&limit=5"
                )
                .getJSONArray("docs")
                .objects()
                .firstOrNull { row ->
                    val authors = row.optJSONArray("author_name") ?: JSONArray()
                    row.optString("key").matches(Regex("/works/OL[0-9]+W")) &&
                        (key.title.isBlank() || sameTitle(row.optString("title"), key.title)) &&
                        (byISBN ||
                            (0 until authors.length()).any {
                                sameAuthor(authors.optString(it), key.author)
                            })
                }
        val item =
            key.isbn?.let { find("isbn=$it", true) }
                ?: if (key.canSearch)
                    find("title=" + enc(key.title) + "&author=" + enc(key.author), false)
                else null
        if (item == null) return null
        val url = base + item.getString("key")
        val work =
            try {
                read("$url.json")
            } catch (e: InterruptedException) {
                throw e
            } catch (_: Exception) {
                null // The search hit can still supply subjects and a cover.
            }
        val desc = work?.opt("description")
        val text =
            when (desc) {
                is JSONObject -> desc.optString("value")
                is String -> desc
                else -> ""
            }
        return BookInfo(
            text.take(32000),
            "Open Library",
            url,
            item.optDouble("ratings_average", 0.0),
            item.optInt("ratings_count"),
            unavailable = work == null,
            subjects =
                (work?.strings("subjects").orEmpty() + item.strings("subject")).distinct().take(64),
            artwork =
                (item.optLong("cover_i").takeIf { it > 0 }
                        ?: work?.optJSONArray("covers")?.optLong(0)?.takeIf { it > 0 })
                    ?.let { "https://covers.openlibrary.org/b/id/$it-M.jpg?default=false" }
                    .orEmpty(),
            title = item.optString("title").trim().take(240),
            author = item.strings("author_name").firstOrNull().orEmpty(),
            published =
                item.optInt("first_publish_year").takeIf { it in 1..9999 }?.toString().orEmpty(),
        )
    }

    fun fetch(
        key: LookupKey,
        needsSynopsis: Boolean,
        needsSubjects: Boolean = false,
        needsCover: Boolean = false,
        active: () -> Boolean,
    ): BookInfo {
        var failed = false
        fun attempt(action: () -> BookInfo?): BookInfo? {
            if (!active()) throw InterruptedException()
            return try {
                action()
            } catch (e: InterruptedException) {
                throw e
            } catch (_: Exception) {
                failed = true
                null
            }
        }
        fun request(url: String): JSONObject {
            if (!active()) throw InterruptedException()
            return read(url)
        }
        val apple = attempt { apple(key, ::request) }
        val missingSubjects =
            needsSubjects &&
                Categories.assign(apple?.subjects.orEmpty().map { Subject(it) }).isEmpty()
        val other =
            if (
                apple == null ||
                    (needsSynopsis && apple.synopsis.isBlank()) ||
                    missingSubjects ||
                    (needsCover && apple.artwork.isEmpty())
            )
                attempt { openLibrary(key, ::request) }
            else null
        val primary = apple ?: other ?: BookInfo()
        val description =
            if (primary.synopsis.isBlank() && other?.synopsis?.isNotBlank() == true) other
            else primary
        val info =
            primary.copy(
                synopsis = description.synopsis,
                source = description.source,
                link = description.link,
                subjects = (primary.subjects + other?.subjects.orEmpty()).distinct().take(64),
                artwork = primary.artwork.ifBlank { other?.artwork.orEmpty() },
                author = primary.author.ifBlank { other?.author.orEmpty() },
                published = primary.published.ifBlank { other?.published.orEmpty() },
                unavailable = primary.unavailable || other?.unavailable == true,
                enriched = needsSubjects || needsCover,
            )
        if (!active()) throw InterruptedException()
        if (failed || info.unavailable) {
            val old = cached(key)?.info
            if (old != null && info.source.isEmpty()) return old.copy(unavailable = true)
            // A failed review feed must not discard a newly found cover or synopsis.
            val partial =
                info.copy(
                    unavailable = true,
                    reviews = info.reviews.ifEmpty { old?.reviews.orEmpty() },
                    synopsis = info.synopsis.ifBlank { old?.synopsis.orEmpty() },
                )
            if (partial.source.isNotEmpty()) runCatching { save(key, partial) }
            return partial
        }
        runCatching { save(key, info) }
        return info
    }
}
