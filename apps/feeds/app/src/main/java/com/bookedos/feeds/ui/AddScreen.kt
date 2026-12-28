// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.feeds.ui

import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import com.bookedos.feeds.MainActivity
import com.bookedos.feeds.core.FoundFeed
import com.bookedos.feeds.core.discover.Discovery
import com.bookedos.feeds.core.feed.FeedParser
import com.bookedos.feeds.sync.Background
import com.bookedos.feeds.sync.Net
import com.bookedos.feeds.sync.RefreshState
import com.bookedos.ui.HeaderView
import com.bookedos.ui.PagedListView
import com.bookedos.ui.Rows
import com.bookedos.ui.Sheet
import com.bookedos.ui.Ui
import java.util.concurrent.Executors

/**
 * Add a feed: one field for a site's address, a feed's address or a known kind of page (a YouTube channel or playlist,
 * a Mastodon profile, a Substack, a Medium author, a GitHub project). Find tries, in order: the address as a feed, the
 * known shapes, the page's own feed links, then the usual feed paths. Each find is a row; a tap asks for a folder and
 * subscribes. OPML import and export are here too.
 */
class AddScreen(host: MainActivity, private val start: String = "") : Screen(host) {
    private val field: EditText = Fields.field(host, "Site or feed address", uri = true) { find() }
    private val status = Ui.text(host, "", Ui.SMALL_SP).apply { setPadding(Ui.dp(host, Ui.MARGIN_DP), Ui.dp(host, 10f), Ui.dp(host, Ui.MARGIN_DP), Ui.dp(host, 4f)) }
    private val results = PagedListView<FoundFeed>(host, 72f) { f, _ ->
        Rows.row(host, f.title.ifEmpty { f.url }, f.url) { chooseFolder(f) }
    }.apply { compactBar(); hideSinglePage = true }
    private var busy = false

    override val view: View = Ui.vertical(host).apply {
        addView(HeaderView(host).apply {
            setTitle("Add"); setNavigation { host.back() }
            addText("Find", chosen = true) { find() }
        })
        addView(Ui.vertical(host).apply {
            setPadding(Ui.dp(host, Ui.MARGIN_DP), Ui.dp(host, 12f), Ui.dp(host, Ui.MARGIN_DP), 0)
            addView(field, Ui.matchWrap())
        })
        addView(status)
        addView(results, Ui.fill())
        addView(Ui.hairline(host))
        addView(Rows.row(host, "Import an OPML file", "Subscriptions from another reader, with their folders") { host.importOpml() })
        addView(Rows.row(host, "Export as OPML", "All your feeds and folders, for another reader") { host.exportOpml() })
    }

    private var started = false
    override fun onShow() {
        if (start.isNotEmpty() && !started) { started = true; field.setText(start); find() }
        else if (field.text.isEmpty()) field.requestFocus()
    }

    private fun find() {
        if (busy) return
        var q = field.text.toString().trim()
        if (q.isEmpty()) return
        if (!q.contains("://")) q = "https://$q"
        host.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(field.windowToken, 0)
        busy = true; status.text = "Looking for feeds…"; results.setItems(emptyList())
        BG.execute {
            val found = try { discover(q) } catch (e: Exception) { emptyList() }
            host.runOnUiThread {
                busy = false
                status.text = if (found.isEmpty()) "No feed found at that address." else if (found.size == 1) "One feed found." else "${found.size} feeds found."
                results.setItems(found)
            }
        }
    }

    /** The feeds an address leads to, best first. Runs off the main thread. */
    private fun discover(url: String): List<FoundFeed> {
        fun asFeed(u: String): FoundFeed? = try {
            val a = Net.get(u, "", "")
            val f = FeedParser.parse(a.bytes, a.url, a.contentType)
            FoundFeed(a.url, f.title, f.format)
        } catch (_: Exception) { null }
        Discovery.special(url)?.let { s -> asFeed(s)?.let { return listOf(it) } }
        val page = try { Net.get(url, "", "") } catch (_: Exception) { return emptyList() }
        try { val f = FeedParser.parse(page.bytes, page.url, page.contentType); return listOf(FoundFeed(page.url, f.title, f.format)) } catch (_: Exception) {}
        val html = String(page.bytes, Charsets.UTF_8)
        Discovery.youtubeFromHtml(html)?.let { y -> asFeed(y)?.let { return listOf(it) } }
        val links = Discovery.fromHtml(html, page.url)
        val ok = links.mapNotNull { l -> asFeed(l.url)?.let { it.copy(title = it.title.ifEmpty { l.title }) } }.distinctBy { it.url }
        if (ok.isNotEmpty()) return ok
        for (g in Discovery.guesses(page.url)) asFeed(g)?.let { return listOf(it) }
        return emptyList()
    }

    private fun chooseFolder(f: FoundFeed) {
        val s = Sheet(host, "Add “${f.title.ifEmpty { f.url }}” to") { host.sheets.close() }
        fun add(folder: Long?) {
            host.sheets.close()
            host.store.addFeed(f.url, f.title, folderId = folder, now = System.currentTimeMillis())
            Background.follow(host)
            RefreshState.now(host, all = false)
            status.text = "Added. Its articles arrive with the next update, which has started."
        }
        s.row("No folder") { add(null) }
        for (fo in host.store.folders()) s.row(fo.name) { add(fo.id) }
        s.row("New folder…") { host.sheets.close(); newFolder { add(it) } }
        host.sheets.open(s)
    }

    private fun newFolder(then: (Long) -> Unit) {
        val name = Fields.field(host, "Folder name") {}
        val s = Sheet(host, "New folder") { host.sheets.close() }
        s.body.addView(Ui.vertical(host).apply { setPadding(Ui.dp(host, Ui.MARGIN_DP), 0, Ui.dp(host, Ui.MARGIN_DP), Ui.dp(host, 12f)); addView(name, Ui.matchWrap()) })
        s.footer("Create") { val n = name.text.toString().trim(); if (n.isNotEmpty()) { host.sheets.close(); then(host.store.folderId(n)) } }
        host.sheets.open(s)
        name.requestFocus()
    }

    companion object { private val BG = Executors.newSingleThreadExecutor() }
}
