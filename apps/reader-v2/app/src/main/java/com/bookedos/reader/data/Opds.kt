// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.data

import android.util.Base64
import android.util.Xml
import com.bookedos.reader.engine.Book
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * OPDS 1.x (Atom) catalogs: Calibre's content server, Project Gutenberg, and the like. Plain
 * HttpURLConnection and the platform XML pull parser; nothing else. Every call here blocks and
 * belongs on a worker thread.
 */
object Opds {

    class Link(val rel: String, val href: String, val type: String, val title: String)

    class Entry(val id: String, val title: String, val author: String, val summary: String, val links: List<Link>, val subjects: List<Subject> = emptyList(), val description: String = summary) {
        /** A feed to browse into (a folder), as opposed to a book. */
        val navigation: Link? = links.firstOrNull { it.type.contains("atom+xml") && !it.rel.contains("acquisition") && it.rel != "alternate" && !it.rel.contains("image") }
        /** The downloadable files, best first: EPUB, then the other formats the reader opens. */
        val files: List<Link> = links.filter { it.rel.startsWith("http://opds-spec.org/acquisition") && extFor(it.type) != null }
            .sortedBy { PREFER.indexOf(extFor(it.type)).let { i -> if (i < 0) 99 else i } }
        val isBook get() = files.isNotEmpty()
    }

    class Feed(val title: String, val entries: List<Entry>, val next: String?, val search: String?, val isNavigation: Boolean)

    private val PREFER = listOf("epub", "pdf", "mobi", "fb2", "cbz", "txt", "html")

    /** File extension for an acquisition MIME type, or null when the reader cannot open it. */
    fun extFor(type: String): String? {
        val t = type.substringBefore(';').trim().lowercase()
        return when {
            t == "application/epub+zip" -> "epub"
            t == "application/pdf" -> "pdf"
            t == "application/x-mobipocket-ebook" || t == "application/vnd.amazon.mobi8-ebook" -> if (t.endsWith("mobi8-ebook")) null else "mobi"
            t == "application/x-fictionbook+xml" || t == "text/fb2+xml" -> "fb2"
            t == "application/x-cbz" || t == "application/vnd.comicbook+zip" -> "cbz"
            t == "text/plain" -> "txt"
            t == "text/html" || t == "application/xhtml+xml" -> "html"
            else -> null
        }
    }

    class HttpError(val code: Int, msg: String) : Exception(msg)

    private fun open(url: String, user: String, pass: String): HttpURLConnection {
        var u = url; var hops = 0
        while (true) {
            val c = (URL(u).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000; readTimeout = 30_000; instanceFollowRedirects = false
                setRequestProperty("User-Agent", "BookedReader/0.2 (Android; e-ink)")
                setRequestProperty("Accept", "application/atom+xml;profile=opds-catalog, application/atom+xml, */*;q=0.5")
                if (user.isNotBlank()) setRequestProperty("Authorization", "Basic " + Base64.encodeToString("$user:$pass".toByteArray(), Base64.NO_WRAP))
            }
            val code = c.responseCode
            if (code in 300..399 && hops < 5) {
                val loc = c.getHeaderField("Location") ?: throw HttpError(code, "redirect without a location")
                c.disconnect(); u = resolve(u, loc); hops++; continue
            }
            if (code == 401) throw HttpError(401, "the catalog wants a username and password")
            if (code !in 200..299) throw HttpError(code, "HTTP $code from the catalog")
            return c
        }
    }

    fun fetch(url: String, user: String = "", pass: String = ""): Feed {
        val c = open(url, user, pass)
        try { return c.inputStream.use { parse(it, url) } } finally { c.disconnect() }
    }

    /** Downloads one acquisition link into [dest]. [progress] gets bytes so far and the total (-1 if unknown). */
    fun download(url: String, user: String, pass: String, dest: File, progress: (Long, Long) -> Unit) {
        val c = open(url, user, pass)
        try {
            val total = c.contentLengthLong
            c.inputStream.use { i -> FileOutputStream(dest).use { o ->
                val buf = ByteArray(64 * 1024); var n: Int; var done = 0L
                while (i.read(buf).also { n = it } > 0) { o.write(buf, 0, n); done += n; progress(done, total) }
            } }
        } finally { c.disconnect() }
    }

    /** The URL that searches a catalog for [q], from the feed's search link (a template, or an OpenSearch description). */
    fun searchUrl(searchLink: String, q: String, user: String, pass: String): String? {
        val term = URLEncoder.encode(q, "UTF-8")
        if (searchLink.contains("{searchTerms}")) return searchLink.replace("{searchTerms}", term)
        // an OpenSearch description document: take its Atom template
        val c = open(searchLink, user, pass)
        try {
            val p = Xml.newPullParser(); p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true); p.setInput(c.inputStream, null)
            var best: String? = null
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                if (p.eventType == XmlPullParser.START_TAG && p.name == "Url") {
                    val type = p.getAttributeValue(null, "type") ?: ""; val tmpl = p.getAttributeValue(null, "template") ?: ""
                    if (tmpl.isNotEmpty() && (type.contains("atom") || best == null)) best = resolve(searchLink, tmpl)
                }
            }
            return best?.replace("{searchTerms}", term)?.replace(Regex("\\{[^}]*\\?\\}"), "")
        } finally { c.disconnect() }
    }

    fun parse(input: InputStream, baseUrl: String): Feed {
        val p = Xml.newPullParser(); p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true); p.setInput(input, null)
        var feedTitle = ""; var next: String? = null; var search: String? = null
        val entries = ArrayList<Entry>()
        var subjects = ArrayList<Subject>()
        var inEntry = false
        var id = ""; var title = ""; var author = ""; var summary = ""; var links = ArrayList<Link>(); var inAuthor = false
        fun text(): String = try { p.nextText().trim() } catch (_: Exception) { "" }
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> when (p.name) {
                    "entry" -> { inEntry = true; subjects = ArrayList(); id = ""; title = ""; author = ""; summary = ""; links = ArrayList() }
                    "title" -> if (inEntry) title = text() else if (feedTitle.isEmpty()) feedTitle = text()
                    "id" -> if (inEntry) id = text()
                    "author" -> inAuthor = true
                    "name" -> if (inEntry && inAuthor) { val n = text(); author = if (author.isEmpty()) n else "$author, $n" }
                    "summary", "content" -> if (inEntry && summary.isEmpty()) summary = text().take(32000)
                    "category" -> if (inEntry) {
                        val term = p.getAttributeValue(null, "term").orEmpty()
                        subjects.add(Subject(p.getAttributeValue(null, "label") ?: term, p.getAttributeValue(null, "scheme").orEmpty(), term))
                    }
                    "link" -> {
                        val l = Link(p.getAttributeValue(null, "rel") ?: "", resolve(baseUrl, p.getAttributeValue(null, "href") ?: ""), p.getAttributeValue(null, "type") ?: "", p.getAttributeValue(null, "title") ?: "")
                        if (inEntry) links.add(l)
                        else when {
                            l.rel == "next" -> next = l.href
                            l.rel == "search" -> search = l.href
                        }
                    }
                }
                XmlPullParser.END_TAG -> when (p.name) {
                    "entry" -> { inEntry = false; entries.add(Entry(id, title, author, summary.take(400), links, subjects, summary)) }
                    "author" -> inAuthor = false
                }
            }
        }
        val nav = entries.isNotEmpty() && entries.all { !it.isBook }
        return Feed(feedTitle, entries, next, search, nav)
    }

    /**
     * The feed [cur] with its next page [more] after it, and the entries that page adds, in order. An entry already in
     * [cur] (the same id; with none, the same title and first link) is not repeated. The next page's own next link goes
     * on, except after a page that added nothing: a server whose next link leads back to pages already read would
     * otherwise offer More for ever.
     */
    fun append(cur: Feed, more: Feed): Pair<Feed, List<Entry>> {
        val seen = cur.entries.mapTo(HashSet()) { key(it) }
        val fresh = more.entries.filter { seen.add(key(it)) }
        return Feed(cur.title, cur.entries + fresh, if (fresh.isEmpty()) null else more.next, cur.search, cur.isNavigation) to fresh
    }

    private fun key(e: Entry): String = e.id.ifBlank { e.title + "\u0000" + (e.links.firstOrNull()?.href ?: "") }

    fun resolve(base: String, href: String): String = try { URL(URL(base), href).toString() } catch (_: Exception) { href }

    /** A file name for a downloaded entry: the title, safe for a file system, with the format's extension. */
    fun fileName(e: Entry, link: Link): String {
        val ext = extFor(link.type) ?: "epub"
        val stem = e.title.replace(Regex("[^\\p{L}\\p{N} ._-]+"), "").trim().take(80).ifBlank { "book" }
        return "$stem.$ext"
    }

    /** True when the reader's engine will open what this link serves. */
    fun openable(link: Link) = extFor(link.type)?.let { it in Book.EXTENSIONS } == true
}
