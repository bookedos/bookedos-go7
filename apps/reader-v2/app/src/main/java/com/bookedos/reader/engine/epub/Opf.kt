// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.engine.epub

import com.bookedos.reader.data.Metadata
import com.bookedos.reader.data.Subject
import com.bookedos.reader.engine.html.Element
import com.bookedos.reader.engine.html.Html

/**
 * The package document, from the Open Packaging Format 2.0.1 (sections 2.1 metadata, 2.3 manifest, 2.4 spine)
 * and EPUB Packages 3.x (manifest item properties `nav` and `cover-image`). Parsed with the engine's own tolerant
 * markup parser: it lower-cases names, so elements are matched by local name.
 */
internal class Opf(
    val path: String,
    val items: Map<String, Item>,
    val spine: List<Item>,
    val title: String,
    val author: String,
    val coverPath: String?,
    val navPath: String?,
    val ncxPath: String?,
    val metadata: Metadata = Metadata(),
) {
    val dir: String get() = ZipPaths.dir(path)

    /** [href] as the manifest writes it; [path] the zip entry it names. */
    class Item(val id: String, val href: String, val path: String, val mediaType: String, val properties: Set<String>)

    companion object {
        fun parse(text: String, path: String): Opf {
            val root = Html.parse(text)
            val pkg = root.first("package") ?: root

            val items = LinkedHashMap<String, Item>()
            pkg.first("manifest")?.all("item")?.forEach { e ->
                val id = e.attr("id")?.trim() ?: return@forEach
                val href = e.attr("href")?.trim() ?: return@forEach
                if (id.isEmpty() || href.isEmpty()) return@forEach
                val props = e.attr("properties")?.split(' ', '\t', '\n')?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()
                items[id] = Item(id, href, ZipPaths.resolve(path, href), e.attr("media-type")?.trim()?.lowercase() ?: "", props)
            }

            val spineElement = pkg.first("spine")
            val spine = ArrayList<Item>()
            spineElement?.all("itemref")?.forEach { ref ->
                val item = ref.attr("idref")?.trim()?.let { items[it] } ?: return@forEach
                if (spine.none { it === item }) spine.add(item)   // a chapter listed twice reads once
            }

            val metadata = pkg.first("metadata")
            val title = metadata?.first("title")?.text() ?: pkg.first("title")?.text() ?: ""
            val author = metadata?.first("creator")?.text() ?: ""

            val coverId = metadata?.all("meta")?.firstOrNull { it.attr("name")?.trim().equals("cover", ignoreCase = true) }?.attr("content")?.trim()
            val cover = coverId?.let { items[it] }?.takeIf { it.mediaType.startsWith("image/") || it.mediaType.isEmpty() }
                ?: items.values.firstOrNull { "cover-image" in it.properties }
                ?: items.values.firstOrNull { it.id.equals("cover", ignoreCase = true) && it.mediaType.startsWith("image/") }

            val nav = items.values.firstOrNull { "nav" in it.properties }
            val ncx = spineElement?.attr("toc")?.trim()?.let { items[it] }
                ?: items.values.firstOrNull { it.mediaType == "application/x-dtbncx+xml" }

            val meta = metadata?.all("meta")?.toList().orEmpty()
            fun calibre(key: String) = meta.firstOrNull { it.attr("name") == "calibre:$key" }?.attr("content")
            fun refinement(e: Element, key: String): String? {
                val id = e.attr("id") ?: return null
                return meta.firstOrNull { it.attr("refines") == "#$id" && it.attr("property") == key }?.text()
            }
            val series = meta.firstOrNull { it.attr("property") == "belongs-to-collection" &&
                refinement(it, "collection-type") in listOf(null, "series") }
            fun values(tag: String) = metadata?.all(tag)?.map { it.text().trim() }?.filter { it.isNotEmpty() }?.toList().orEmpty()
            val extra = Metadata(
                subjects = metadata?.all("subject")?.map {
                    Subject(it.text().trim(), refinement(it,"authority") ?: it.attr("opf:authority").orEmpty(),
                        refinement(it,"term") ?: it.attr("opf:term").orEmpty())
                }?.toList().orEmpty(),
                authors = values("creator"), identifiers = values("identifier"),
                series = series?.text() ?: calibre("series").orEmpty(),
                number = (series?.let { refinement(it, "group-position") } ?: calibre("series_index"))?.toDoubleOrNull(),
                language = values("language").firstOrNull().orEmpty(), date = values("date").firstOrNull().orEmpty(),
                publisher = values("publisher").firstOrNull().orEmpty(),
                synopsis = metadata?.all("description")?.firstNotNullOfOrNull { com.bookedos.reader.data.SynopsisMarkup.embedded(it).takeIf(String::isNotBlank) }.orEmpty()
            )
            return Opf(path, items, spine, title, author, cover?.path, nav?.path, ncx?.path, extra)
        }

        /** The package path named by META-INF/container.xml (OCF section 3.5.1), or null when it names none. */
        fun pathFromContainer(containerXml: String): String? {
            val root = Html.parse(containerXml)
            val files = root.all("rootfile")
            val chosen = files.firstOrNull { it.attr("media-type")?.trim().equals("application/oebps-package+xml", ignoreCase = true) && hasPath(it) }
                ?: files.firstOrNull { hasPath(it) } ?: return null
            return ZipPaths.normalize(ZipPaths.percentDecode(chosen.attr("full-path")!!.trim()))
        }

        private fun hasPath(e: Element) = !e.attr("full-path").isNullOrBlank()
    }
}
