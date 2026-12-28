// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.feeds.ui

import android.content.ContentValues
import android.view.View
import com.bookedos.feeds.MainActivity
import com.bookedos.feeds.sync.Background
import com.bookedos.ui.HeaderView
import com.bookedos.ui.Rows
import com.bookedos.ui.Sheet
import com.bookedos.ui.Ui

/** One feed's settings: its name, folder, article text, muted words, its state, and Unsubscribe. */
class FeedScreen(host: MainActivity, private val feedId: Long) : Screen(host) {
    private val body = Ui.vertical(host)
    override val view: View = Ui.vertical(host).apply {
        addView(HeaderView(host).apply { setTitle("Feed"); setNavigation { host.back() } })
        addView(Ui.hairline(host))
        addView(android.widget.ScrollView(host).apply { isVerticalScrollBarEnabled = false; addView(body) }, Ui.fill())
    }

    override fun onShow() = build()

    private fun set(cv: ContentValues.() -> Unit) { host.store.setFeed(feedId, ContentValues().apply(cv)); build() }

    private fun build() {
        body.removeAllViews()
        val f = host.store.feed(feedId) ?: return host.pop()
        body.addView(Rows.row(host, "Name", f.title) { textSheet("Name", f.title) { set { put("custom_title", it) } } })
        val folders = host.store.folders()
        body.addView(Rows.row(host, "Folder", folders.firstOrNull { it.id == f.folderId }?.name ?: "None") {
            val s = Sheet(host, "Folder") { host.sheets.close() }
            s.row("None") { host.sheets.close(); set { putNull("folder_id") } }
            for (fo in folders) s.row(fo.name) { host.sheets.close(); set { put("folder_id", fo.id) } }
            s.row("New folder…") { host.sheets.close(); textSheet("New folder", "") { n -> if (n.isNotEmpty()) set { put("folder_id", host.store.folderId(n)) } } }
            host.sheets.open(s)
        })
        val modes = listOf("auto" to "Automatic", "feed" to "Feed text", "web" to "Webpage text", "both" to "Both")
        body.addView(Rows.row(host, "Article text", modes.firstOrNull { it.first == f.display }?.second ?: "Automatic") {
            val s = Sheet(host, "Article text") { host.sheets.close() }
            for ((k, n) in modes) s.row((if (k == f.display) "✓  " else "") + n, if (k == "auto") "Webpage text when the feed sends only a summary" else "") { host.sheets.close(); set { put("display", k) } }
            host.sheets.open(s)
        })
        body.addView(Rows.row(host, "Muted words", f.muted.ifEmpty { "None" }) { textSheet("Muted words", f.muted) { set { put("muted", it) }; host.store.applyMuted(com.bookedos.feeds.Settings.muted(host)) } })
        val state = when {
            f.error.isNotEmpty() -> "Not updating: ${f.error}"
            f.lastOk > 0 -> "Updated ${Format.ago(f.lastOk, System.currentTimeMillis()).lowercase()}"
            else -> "Not updated yet"
        }
        body.addView(Rows.row(host, "Address", f.url) { Share.copy(host, f.url); host.toast("Address copied.") })
        body.addView(Rows.row(host, "State", state))
        if (f.siteUrl.isNotEmpty()) body.addView(Rows.row(host, "Sign in to this site", "For full text behind a subscription") { host.push(SignInScreen(host, f.siteUrl)) })
        body.addView(Rows.row(host, "Unsubscribe") {
            host.sheets.confirm("Unsubscribe", "${f.title} and its articles leave Feeds. Starred ones go too.", "Unsubscribe") {
                host.store.unsubscribe(feedId); Background.follow(host); host.pop(); host.pop()
            }
        })
    }

    private fun textSheet(title: String, value: String, save: (String) -> Unit) {
        val field = Fields.field(host, title) {}.apply { setText(value) }
        val s = Sheet(host, title) { host.sheets.close() }
        s.body.addView(Ui.vertical(host).apply { setPadding(Ui.dp(host, Ui.MARGIN_DP), 0, Ui.dp(host, Ui.MARGIN_DP), Ui.dp(host, 12f)); addView(field, Ui.matchWrap()) })
        s.footer("Save") { host.sheets.close(); save(field.text.toString().trim()) }
        host.sheets.open(s)
        field.requestFocus()
    }
}
