// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.data

import com.bookedos.reader.engine.html.Element
import com.bookedos.reader.engine.html.Html
import com.bookedos.reader.engine.html.Text

/** Keep block boundaries in both escaped and nested dc:description. Discard every attribute. */
internal object SynopsisMarkup {
    private val inline = setOf("strong", "b", "em", "i", "u", "sup", "sub", "small")
    private val block =
        setOf("p", "div", "blockquote", "ul", "ol", "li", "h1", "h2", "h3", "h4", "h5", "h6")
    private val hidden =
        setOf(
            "head",
            "title",
            "style",
            "script",
            "iframe",
            "img",
            "video",
            "audio",
            "svg",
            "object",
            "template",
            "noscript",
        )

    fun embedded(e: Element): String {
        if (e.children.all { it is Text })
            return e.children
                .filterIsInstance<Text>()
                .joinToString("") { it.text }
                .trim()
                .take(32000)
        return safe(e)
    }

    fun safe(text: String) = safe(Html.parse(text.take(32000)))

    private fun safe(root: Element) =
        buildString {
                fun visit(e: Element, depth: Int, number: Int = 0) {
                    if (depth > 48 || length >= 32000 || e.local in hidden) return
                    val tag = if (e.local == "li" && number > 0) "div" else e.local
                    if (tag == "br") {
                        append("<br>")
                        return
                    }
                    val keep = tag in inline || tag in block
                    if (keep) append("<$tag>")
                    if (number > 0) append("$number.&#8194;")
                    else if (tag == "li") append("&#8194;")
                    var next = 0
                    for (child in e.children) {
                        if (length >= 32000) break
                        when (child) {
                            is Text ->
                                append(
                                    child.text
                                        .take(32000)
                                        .replace("&", "&amp;")
                                        .replace("<", "&lt;")
                                        .replace(">", "&gt;")
                                )
                            is Element ->
                                visit(
                                    child,
                                    depth + 1,
                                    if (tag == "ol" && child.local == "li") ++next else 0,
                                )
                        }
                    }
                    if (keep) append("</$tag>")
                }
                visit(root, 0)
            }
            .trim()
            .take(32000)
}
