// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.ui

import android.text.Html
import com.bookedos.reader.data.SynopsisMarkup

/** Native spans only. No WebView, link handling, custom colors or image loading. */
internal object SynopsisText {
    private val markup = Regex("""</?[a-zA-Z][^>]*>|&(?:#\d+|#x[0-9a-fA-F]+|[a-zA-Z]+);""")

    fun format(raw: String): CharSequence {
        if (!markup.containsMatchIn(raw)) return raw.trim()
        val safe = SynopsisMarkup.safe(raw)
        val html = if ('<' !in safe) safe.replace("\n", "<br>") else safe
        val styled = Html.fromHtml(html, Html.FROM_HTML_MODE_COMPACT)
        return styled.trim()
    }
}
