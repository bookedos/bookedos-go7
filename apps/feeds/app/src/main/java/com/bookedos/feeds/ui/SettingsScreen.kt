// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.feeds.ui

import android.view.View
import com.bookedos.feeds.MainActivity
import com.bookedos.feeds.Settings
import com.bookedos.feeds.sync.RefreshJob
import com.bookedos.ui.HeaderView
import com.bookedos.ui.Rows
import com.bookedos.ui.Sheet
import com.bookedos.ui.Ui

/** Settings: short names, the value on the right, switches inline (no explainer lines). */
class SettingsScreen(host: MainActivity) : Screen(host) {
    private val body = Ui.vertical(host)
    override val view: View = Ui.vertical(host).apply {
        addView(HeaderView(host).apply { setTitle("Settings"); setNavigation { host.back() } })
        addView(Ui.hairline(host))
        addView(android.widget.ScrollView(host).apply { isVerticalScrollBarEnabled = false; addView(body) }, Ui.fill())
    }

    override fun onShow() = build()

    private fun section(t: String) = body.addView(Ui.text(host, t, Ui.SMALL_SP, 700).apply {
        setPadding(Ui.dp(host, Ui.MARGIN_DP), Ui.dp(host, 18f), Ui.dp(host, Ui.MARGIN_DP), Ui.dp(host, 4f))
    })

    private fun toggle(label: String, on: Boolean, key: String, after: () -> Unit = {}) {
        val t = Rows.Toggle(host, on, label)
        body.addView(Rows.row(host, label, right = t) { t.on = !t.on; Settings.put(host, key, t.on); after() })
    }

    private fun choice(label: String, value: String, options: List<Pair<String, () -> Unit>>) =
        body.addView(Rows.row(host, label, right = Ui.text(host, value, Ui.BODY_SP, 700)) {
            val s = Sheet(host, label) { host.sheets.close() }
            for ((name, act) in options) s.row((if (name == value) "✓  " else "") + name) { host.sheets.close(); act(); build() }
            host.sheets.open(s)
        })

    private fun build() {
        body.removeAllViews()
        section("Updating")
        val iv = Settings.interval(host)
        val ivName = mapOf(30 to "Every 30 minutes", 60 to "Every hour", 180 to "Every 3 hours", 360 to "Every 6 hours", 0 to "By hand")
        choice("Update", ivName[iv] ?: "Every 6 hours", ivName.map { (m, n) -> n to { Settings.put(host, "interval", m); RefreshJob.schedule(host) } })
        toggle("Only on Wi-Fi", Settings.wifiOnly(host), "wifi_only") { RefreshJob.schedule(host) }
        toggle("Download article text ahead", Settings.aheadTexts(host), "ahead")
        toggle("Pictures", Settings.pictures(host), "pictures")
        section("Edition")
        toggle("Daily edition", Settings.editionOn(host), "edition") { com.bookedos.feeds.sync.EditionAlarm.schedule(host) }
        val et = Settings.editionTime(host)
        fun hm(m: Int) = "%d:%02d %s".format(if (m / 60 % 12 == 0) 12 else m / 60 % 12, m % 60, if (m < 720) "AM" else "PM")
        choice("Time", hm(et), listOf(300, 360, 390, 420, 480, 1020, 1080).map { m -> hm(m) to { Settings.put(host, "edition_time", m); com.bookedos.feeds.sync.EditionAlarm.schedule(host) } })
        section("Lists")
        choice("Layout", if (Settings.layout(host) == "compact") "Compact" else "Expansive",
            listOf("Compact" to { Settings.put(host, "layout", "compact") }, "Expansive" to { Settings.put(host, "layout", "expansive") }))
        toggle("Unread only", Settings.unreadOnly(host), "unread_only")
        toggle("Oldest first", Settings.oldestFirst(host), "oldest_first")
        toggle("Mark read when the page turns", Settings.markOnTurn(host), "mark_on_turn")
        section("Reading")
        toggle("Volume keys turn pages", Settings.volumeTurns(host), "volume_turns")
        body.addView(Rows.row(host, "Muted words", Settings.muted(host).joinToString(", ").ifEmpty { "None" }) { mutedSheet() })
        section("Accounts")
        for (acc in com.bookedos.feeds.sync.Accounts.ALL) body.addView(Rows.row(host, acc.title,
            if (acc.isSignedIn(host)) "Signed in. Feeds sync with it." else acc.blurb) { serviceSheet(acc.title, acc.fields, acc.isSignedIn(host), { acc.save(host, it) }, { acc.signOut(host) }) })
        section("Send to")
        for (svc in com.bookedos.feeds.sync.ReadLater.ALL) body.addView(Rows.row(host, svc.title,
            if (svc in com.bookedos.feeds.sync.ReadLater.signedIn(host)) "Signed in" else "Not set up") { serviceSheet(svc.title, svc.fields, svc in com.bookedos.feeds.sync.ReadLater.signedIn(host), { svc.save(host, it) }, { svc.signOut(host) }) })
        section("Actions")
        for ((i, act) in com.bookedos.feeds.Actions.list(host).withIndex()) body.addView(Rows.row(host, act.name, act.template) { actionSheet(i) })
        body.addView(Rows.row(host, "Add an action", "Opens a web address or shares text made from the article") { actionSheet(-1) })
        section("Keyboard")
        for ((id, v) in com.bookedos.feeds.Keys.ACTIONS) body.addView(Rows.row(host, v.first, right = Ui.text(host, com.bookedos.feeds.Keys.codes(host, id).joinToString(", ") { com.bookedos.feeds.Keys.label(it) }, Ui.BODY_SP, 700)) { keySheet(id, v.first) })
        section("Subscriptions")
        body.addView(Rows.row(host, "Import an OPML file") { host.importOpml() })
        body.addView(Rows.row(host, "Export as OPML") { host.exportOpml() })
        section("About")
        body.addView(Rows.row(host, "Feeds ${host.packageManager.getPackageInfo(host.packageName, 0).versionName}",
            "An RSS reader for e-ink. Reads RSS, Atom and JSON Feed. Fonts under the SIL Open Font License; webpage text by a port of Mozilla Readability (Apache 2.0); jsoup (MIT)."))
    }

    /** Sign-in fields for an account or a read-later service: typed here, kept in the app's private storage. */
    private fun serviceSheet(title: String, fields: List<Pair<String, String>>, signedIn: Boolean, save: (Map<String, String>) -> Unit, signOut: () -> Unit) {
        val s = Sheet(host, title) { host.sheets.close() }
        val boxes = fields.map { (key, label) ->
            key to Fields.field(host, label, uri = key == "server") {}.also { f ->
                if (key.contains("password") || key.contains("secret") || key == "token") {
                    // a password field turns monospace: the hint keeps the app's italic, the typed dots their own face
                    val face = f.typeface
                    f.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                    f.typeface = face
                }
                s.body.addView(Ui.vertical(host).apply { setPadding(Ui.dp(host, Ui.MARGIN_DP), 0, Ui.dp(host, Ui.MARGIN_DP), Ui.dp(host, 10f)); addView(f, Ui.matchWrap()) })
            }
        }
        if (signedIn) s.row("Sign out") { signOut(); host.sheets.close(); build() }
        s.footer("Save") { save(boxes.associate { it.first to it.second.text.toString() }); host.sheets.close(); build() }
        host.sheets.open(s)
    }

    private fun actionSheet(index: Int) {
        val all = com.bookedos.feeds.Actions.list(host).toMutableList()
        val cur = all.getOrNull(index)
        val s = Sheet(host, if (cur == null) "New action" else cur.name) { host.sheets.close() }
        val name = Fields.field(host, "Name") {}.apply { setText(cur?.name ?: "") }
        val tpl = Fields.field(host, "https://example.com/save?u={url}", uri = true) {}.apply { setText(cur?.template ?: "") }
        val open = Rows.Toggle(host, cur?.open ?: true, "Open as a web address")
        for (v in listOf(name, tpl)) s.body.addView(Ui.vertical(host).apply { setPadding(Ui.dp(host, Ui.MARGIN_DP), 0, Ui.dp(host, Ui.MARGIN_DP), Ui.dp(host, 10f)); addView(v, Ui.matchWrap()) })
        s.body.addView(Ui.text(host, "Fields: " + com.bookedos.feeds.Actions.FIELDS.joinToString("  "), Ui.SMALL_SP).apply { setPadding(Ui.dp(host, Ui.MARGIN_DP), 0, Ui.dp(host, Ui.MARGIN_DP), Ui.dp(host, 6f)) })
        s.body.addView(Rows.row(host, "Open as a web address", right = open) { open.on = !open.on })
        if (cur != null) s.row("Delete") { all.removeAt(index); com.bookedos.feeds.Actions.save(host, all); host.sheets.close(); build() }
        s.footer("Save") {
            val a = com.bookedos.feeds.Actions.Action(name.text.toString().trim(), tpl.text.toString().trim(), open.on)
            if (a.name.isNotEmpty() && a.template.isNotEmpty()) { if (cur == null) all += a else all[index] = a; com.bookedos.feeds.Actions.save(host, all) }
            host.sheets.close(); build()
        }
        host.sheets.open(s)
    }

    /** Press the new key: the sheet's catcher takes the next key and keeps it for [id]. */
    private fun keySheet(id: String, label: String) {
        val s = Sheet(host, label) { host.sheets.close() }
        val catcher = Ui.text(host, "Press the key to use for $label", Ui.BODY_SP).apply {
            setPadding(Ui.dp(host, Ui.MARGIN_DP), Ui.dp(host, 12f), Ui.dp(host, Ui.MARGIN_DP), Ui.dp(host, 20f))
            isFocusable = true; isFocusableInTouchMode = true
            setOnKeyListener { _, code, ev ->
                if (ev.action == android.view.KeyEvent.ACTION_DOWN && code != android.view.KeyEvent.KEYCODE_BACK) {
                    com.bookedos.feeds.Keys.set(host, id, code); host.sheets.close(); build(); true
                } else false
            }
        }
        s.body.addView(catcher)
        host.sheets.open(s)
        catcher.requestFocus()
    }

    private fun mutedSheet() {
        val f = Fields.field(host, "Words, separated by commas") {}
        f.setText(Settings.muted(host).joinToString(", "))
        val s = Sheet(host, "Muted words") { host.sheets.close() }
        s.body.addView(Ui.vertical(host).apply { setPadding(Ui.dp(host, Ui.MARGIN_DP), 0, Ui.dp(host, Ui.MARGIN_DP), Ui.dp(host, 12f)); addView(f, Ui.matchWrap()) })
        s.footer("Save") { Settings.put(host, "muted", f.text.toString()); host.store.applyMuted(Settings.muted(host)); host.sheets.close(); build() }
        host.sheets.open(s)
    }
}
