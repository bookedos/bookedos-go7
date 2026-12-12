// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.epdsettings

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Button-driven adjustments. While this page is in front the bridge turns the side buttons into
 * its keys: tap = up / down (VOLUME_UP / VOLUME_DOWN), hold = ENTER, both held = ESC.
 * List: up/down move the highlight, ENTER opens the row (or Done / Cancel). In a row: up/down change the
 * value, applied at once so you see it; ENTER keeps it, ESC restores that row. ESC on the list restores
 * everything and closes. Touch works too. The scope is the app that was in front (state file "fg").
 */
class QuickAdjustActivity : Activity() {
    private lateinit var list: LinearLayout
    private lateinit var status: TextView
    private var original = Config()
    private var config = Config()
    private var pkg = "*"
    private var label = "Device"
    /** The app whose stock refresh the Refresh row changes: the app opened over, the home screen's own from home (R3.2);
     *  null at device scope, where the row changes the device's "Other apps" mode. */
    private var stockPkg: String? = null
    /** What the stock slot said when this screen opened / when the row was opened (null: the app has no rule), and whether
     *  this screen changed it: Cancel puts it back only then, so a change made elsewhere is never undone from here. */
    private var stockOriginal: StockMode? = null
    private var stockTouched = false
    private var rowStock: StockMode? = null
    private val stockOn get() = !ConfigStore.inForce(this)   // read fresh: the profile can change while this screen is open (R9.1)
    /** The Refresh row's kind while it is open: stock or experimental, fixed when it opened, so its steps and its Escape
     *  undo the same kind of edit whatever happens to the profile meanwhile (R9.5). */
    private var rowIsStock = false
    private fun stockSlot(): StockMode? = stockPkg?.let { config.stockApps[it] } ?: if (stockPkg == null) config.stockOther else null
    private fun stockShown(): String = when { stockPkg == null -> "Other apps: ${config.stockOther.title}"; stockPkg in STOCK_MANAGED -> "App"
        stockPkg == homePackage(this) -> "Home screen: ${stockModeOf(this, config, stockPkg!!).title}"   // over the home screen the rule is the launcher's own, not the device's (R27.2)
        else -> stockModeOf(this, config, stockPkg!!).title }
    private var row = 0
    private var editing = false
    private var rowOriginal: Config? = null
    /* the names Settings uses since the 2026-11-14 redesign: Darker ink, Brightness, Refresh (the four styles), Style */
    private val rows = listOf("Darker ink", "Brightness", "Warmth", "Refresh", "Style", "Done", "Cancel")

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    /** The page's two inks: black on white, or white on black in Dark theme ([Ink]). */
    private val ink get() = Ink.fg(this)
    private val paper get() = Ink.bg(this)
    private fun value(i: Int): String = when (i) {
        0 -> when (config.scope(pkg).enh) { "text" -> "Text"; "all" -> "Everything"; else -> "Off" }
        1 -> bar(config.lightOf(pkg).first)
        2 -> bar(config.lightOf(pkg).second)
        3 -> if (if (editing && row == 3) rowIsStock else stockOn) stockShown() else RefreshStyle.title(config, pkg)   // an open row shows the kind it edits (R10.3)
        4 -> config.presetOf[pkg]?.let { if (it == "Night") "Inverted reading" else it } ?: "Custom"
        else -> ""
    }
    /** a text bar instead of a number: 8 cells, filled by level */
    private fun bar(v: Int): String { val n = (v * 8 + 16) / 32; return "\u25A0".repeat(n) + "\u25A1".repeat(8 - n) }
    private fun step(i: Int, up: Boolean) {
        val s = config.scope(pkg)
        val prev = config
        // the refresh rows' saves are checked under the lock against the profile they were decided for (R11.7)
        val expect: Boolean? = when (i) { 3 -> true; 4 -> !stockOn; else -> null }
        config = when (i) {
            0 -> { val order = listOf("off", "text", "all"); val n = (order.indexOf(s.enh) + if (up) 1 else -1).coerceIn(0, 2); config.withScopeEnh(pkg, enh = order[n]) }
            1 -> config.withShownLight(pkg, c = (config.lightOf(pkg).first + if (up) 2 else -2).coerceIn(0, 32))
            2 -> config.withShownLight(pkg, w = (config.lightOf(pkg).second + if (up) 2 else -2).coerceIn(0, 32))
            3 -> if (rowIsStock) { stockStep(up); return } else { val keys = (if (pkg == "*") RefreshStyle.device else RefreshStyle.app).map { it.key }; val n = (keys.indexOf(RefreshStyle.current(config, pkg)).coerceAtLeast(0) + if (up) 1 else -1).coerceIn(0, keys.size - 1); RefreshStyle.apply(config, pkg, keys[n]) }
            4 -> { val ps = Profile.presets; val n = (ps.indexOfFirst { it.name == config.presetOf[pkg] } + if (up) 1 else -1).coerceIn(0, ps.size - 1); config.copy(refreshExperimental = expect!!).applyStyle(pkg, ps[n]) }
            else -> config
        }
        val ok = if (expect == null) ConfigStore.save(this, config) else ConfigStore.save(this, config, expect)   // live: the bridge applies it within a second
        if (ok) wholeUndone = false   // a new edit: the next Cancel takes everything back again
        if (!ok && expect == null) config = prev   // a write that failed: the row shows and steps from what is saved (R25.2)
        if (!ok && expect != null) {   // the profile changed: nothing written; the row closes and shows what is on file (R12.6)
            // the session keeps its own copy (the undo base stays true to what this screen wrote); the file is for display only (R13.3)
            config = prev; rebase()
            editing = false; rowOriginal = null
        }
        render()
    }
    /** The stock Refresh row: the next of the modes this app may have, written line by line (ConfigStore.editStock). */
    private fun stockStep(up: Boolean) {
        val p = stockPkg
        if (p != null && p in STOCK_MANAGED) return   // the app schedules its own refresh: no stock mode applies
        val offered = StockMode.offered(p != null && isSystemPackage(this, p))
        // the next mode from the file's current value, read under the lock, not this screen's copy (R18.2)
        val next = { c: Config -> val cur = if (p == null) c.stockOther else stockModeOf(this, c, p); offered[(offered.indexOf(cur).coerceAtLeast(0) + if (up) 1 else -1).coerceIn(0, offered.size - 1)] }
        if (!setStock(p, null, next = next)) editing = false   // stock is no longer in force: the row closes, showing what is on file (R12.6)
        render()
    }
    /** The stock slot set, line by line; the screen's own Config only takes the new value (no reload, so its merge base and
     *  [original] stay those of the file it opened on). */
    private fun slotOf(c: Config): StockMode? = if (stockPkg == null) c.stockOther else c.stockApps[stockPkg]
    /** [onlyIf]: written only if the file's slot passes it (the undo, which must not overwrite a rule set elsewhere since). */
    /** [onlyIf] set: an undo, of this screen's own write, so not refused by a profile change meanwhile (R12.4); a forward
     *  edit is checked against stock still being in force. Returns false if refused (the profile changed). */
    private fun setStock(p: String?, m: StockMode?, onlyIf: ((Config) -> Boolean)? = null, next: ((Config) -> StockMode)? = null): Boolean {
        if (p == null && m == null && next == null) return true
        var before: StockMode? = null   // the file's slot under the lock, not this screen's copy (R11.5)
        val r = ConfigStore.editStock(this, if (onlyIf != null) null else false) { c -> before = slotOf(c); if (onlyIf != null && !onlyIf(c)) c
            else { val mm = next?.invoke(c) ?: m
                if (p == null) c.copy(stockOther = mm!!) else c.copy(stockApps = if (mm == null) c.stockApps - p else c.stockApps + (p to mm)) } }
        // a forward step refused, or not applied (the rule cap, a failed write): the whole screen starts again from the file
        // (R15.4, R16.9); a failed undo keeps every undo state as it is, so it can be tried again (R21.2)
        if (onlyIf != null && (r == null || !r.applied)) return false
        val after = if (r == null || !r.applied) run { rebase(); config } else r.file
        config = config.copy(stockApps = after.stockApps, stockOther = after.stockOther, stockSystem = after.stockSystem)   // what the file now says (R9.10, R12.6)
        if (r == null) return false
        // touched only by a write that changed the file's slot: a rule the table refused, a failed write or a no-op is not this screen's (R10.5)
        if (slotOf(after) != before) {
            if (onlyIf == null) { stockTouched = true; if (editing && row == 3) rowWrote = true }
            stockLast = slotOf(after)   // an undo that landed is this screen's value too, so a later Cancel still owns it (R13.1)
        }
        return r.applied   // a rule past the cap or a failed write closes the row like a refusal (R13.6)
    }
    /** The open stock row wrote the file (its Escape undoes only then, R12.5). */
    private var rowWrote = false
    /** After a refusal (the profile changed under this screen): the screen starts again from the file as it now is, so every
     *  row shows and steps from what is in force, and the merge base is that file. Cancel's target is rebased the same way:
     *  the file with only this screen's own changes taken back (merge3 of the old base, the opening values and the file), so
     *  Cancel still undoes this screen's edits alone and never another writer's (R15.4 to R15.6). */
    private fun rebase() {
        val f = ConfigStore.load(this)
        // a record another writer changed since this screen's last write keeps their value; otherwise the opening value (R16.5)
        original = Config.parse(Config.merge3(config.readBack.text, f.readBack.text, original.serialize()))
        adoptStock(f)
        config = f; editing = false; rowOriginal = null; rowWrote = false
    }
    /** The stock slot's own undo target follows the file: a value another writer set since this screen's last write (or with
     *  no write by this screen) becomes the new opening, so Cancel never takes back their rule (R16.6, R17.4). */
    private fun adoptStock(f: Config) {
        val slot = slotOf(f)
        if (!stockTouched || slot != stockLast) {
            rowWrote = false   // another writer's value: the open row's Escape no longer owns the slot (R18.1)
            stockOriginal = slot; stockTouched = false; stockLast = slot }
    }
    /** The slot as this screen last wrote it: Cancel puts the opening value back only while the file still says that. */
    private var stockLast: StockMode? = null
    private fun stockCancel(): Boolean = if (stockTouched) { val last = stockLast; setStock(stockPkg, stockOriginal, onlyIf = { c -> slotOf(c) == last }) } else true
    /** The base of this screen's next save, given to a Config it wrote earlier (Cancel's opening values, a row's start), whose
     *  own ReadBack keeps what it read (dropped records included, R10.2). */
    /** Cancel: the whole undo, then the stock undo; the screen closes only when both are written (R20.2, R21.2). After the
     *  whole undo is written the screen shows it, so a stock write that fails leaves rows that match the file and step
     *  from it; a retry repeats both (R22.2). */
    /** The whole undo of a Cancel is written: a retry after a failed stock undo repeats only the stock undo (R24.1). */
    private var wholeUndone = false
    private fun cancelAll() {
        editing = false; rowOriginal = null
        if (wholeUndone) { if (stockCancel()) finish() else render(); return }
        val c = original
        c.readBack.text = config.readBack.text; c.readBack.dark = config.readBack.dark; c.readBack.invert = config.readBack.invert
        val written = ConfigStore.undoWritten(this, c) ?: run { render(); return }
        // the screen shows what the undo wrote (a value another writer set since this screen's last write is kept there, R23.2),
        // and that text is its base (parse sets the read-back), so only a later step of this screen counts as its edit
        // what it wrote is also the new Cancel target: everything this screen did is taken back, so a later edit's Cancel
        // returns here, never to values the merge kept another writer's over (R25.1)
        config = Config.parse(written); original = Config.parse(written); wholeUndone = true
        if (stockCancel()) finish() else render()
    }
    private fun saveAsThisScreen(c: Config): Boolean { c.readBack.text = config.readBack.text; c.readBack.dark = config.readBack.dark; c.readBack.invert = config.readBack.invert; return ConfigStore.undo(this, c) }   // only this screen's own changes go back (R17.3); false: nothing written
    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out); out.putString("pkg", pkg); out.putString("stockPkg", stockPkg ?: "*")
        out.putString("stockOriginal", stockOriginal?.key ?: ""); out.putBoolean("stockTouched", stockTouched)
        out.putString("original", original.serialize()); out.putString("current", config.serialize()); out.putString("base", config.readBack.text)
        // the open row too, so Escape after a rotation still undoes just that row (R10.4)
        out.putInt("row", row); out.putBoolean("editing", editing); out.putBoolean("rowIsStock", rowIsStock); out.putBoolean("rowWrote", rowWrote); out.putBoolean("wholeUndone", wholeUndone)
        out.putString("rowStock", rowStock?.key ?: ""); rowOriginal?.let { out.putString("rowOriginal", it.serialize()) }; out.putString("stockLast", stockLast?.key ?: "")
    }
    private fun render() {
        list.removeAllViews()
        rows.forEachIndexed { i, name ->
            val sel = i == row
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), dp(14), dp(16), dp(14))
                background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setStroke(dp(if (sel) 4 else 2), ink); setColor(if (sel && editing) ink else paper) }
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) }
                setOnClickListener { row = i; if (i >= 5) activate() else if (!editing) activate() else { editing = false; rowOriginal = null; render() } }
            }
            val fg = if (sel && editing) paper else ink
            r.addView(TextView(this).apply { text = name; textSize = 20f; setTextColor(fg); typeface = if (sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT; layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f) })
            r.addView(TextView(this).apply { text = value(i); textSize = 20f; setTextColor(fg); typeface = Typeface.DEFAULT_BOLD })
            list.addView(r)
        }
        status.text = if (editing) "Tap: change · Hold: keep · Both: put back" else "Tap: move · Hold: open"
    }
    private fun activate() {
        when (row) {
            5 -> { finish() }
            // any open row is closed first (its value is already saved, and Cancel takes it back with the rest), so a failed
            // write leaves the screen on Cancel, not editing, and Escape or Cancel tries the whole cancel again (R21.3)
            6 -> cancelAll()
            else -> if (!editing) { editing = true; rowOriginal = config; rowStock = stockSlot(); rowIsStock = stockOn; rowWrote = false; render() } else { editing = false; rowOriginal = null; render() }
        }
    }
    private fun cancelRow() {
        if (editing) {
            // the stock row puts its opening value back only over this screen's own value, never over one set elsewhere (R11.6)
            if (row == 3 && rowIsStock) { if (rowWrote) { val last = stockLast; if (!setStock(stockPkg, rowStock, onlyIf = { c -> slotOf(c) == last })) { render(); return } }   // a failed write: the row stays open to try again (R21.2)
                else ConfigStore.load(this).let { f -> config = config.copy(stockApps = f.stockApps, stockOther = f.stockOther, stockSystem = f.stockSystem) } }   // the file's value either way (R18.2)
            else rowOriginal?.let { val f = ConfigStore.load(this); val back = it.copy(stockApps = f.stockApps, stockOther = f.stockOther, stockSystem = f.stockSystem)   // the stock records as the file has them now (R16.7, R17.5)
                if (!saveAsThisScreen(back)) { render(); return }   // a failed write: the row stays open showing what is saved, to try again (R20.2)
                config = back }   // (no rebase: noHistory finishes this screen when it is left, so no other screen edits under it, R19.3)
            editing = false; rowOriginal = null; render()
        }
        else cancelAll()
    }
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> { if (editing) step(row, true) else { row = (row - 1).coerceAtLeast(0); render() }; return true }
            KeyEvent.KEYCODE_VOLUME_DOWN -> { if (editing) step(row, false) else { row = (row + 1).coerceAtMost(rows.size - 1); render() }; return true }
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER -> { activate(); return true }
            KeyEvent.KEYCODE_ESCAPE -> { cancelRow(); return true }
            KeyEvent.KEYCODE_BACK -> { cancelRow(); return true }
        }
        return super.onKeyDown(keyCode, event)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overridePendingTransition(0, 0)
        // recreated: the screen's own Config comes back from the bundle with its own merge base, so an edit made elsewhere
        // meanwhile stays the other writer's (never absorbed into this screen, never undone by its Cancel, R9.3)
        config = savedInstanceState?.getString("current")?.let { cur -> Config.parse(cur).also { c -> savedInstanceState.getString("base")?.let { c.readBack.text = it } } } ?: ConfigStore.load(this)
        // the stock records are the file's, never the bundle's: they are written line by line and never by this screen's whole save (R15.6)
        if (savedInstanceState != null) ConfigStore.load(this).let { f -> config = config.copy(stockApps = f.stockApps, stockOther = f.stockOther, stockSystem = f.stockSystem) }
        // (the undo targets are adopted from the file once they are restored, below, R17.4)
        // Cancel's target: the file as this screen opened on it. Across recreation the file already holds this session's edits,
        // so the opening values come back from the bundle, merged against the file as it is now (R7.13)
        original = savedInstanceState?.getString("original")?.let { Config.parse(it) } ?: config   // its own ReadBack; saved with this screen's base (saveAsThisScreen)
        if (savedInstanceState != null) {
            row = savedInstanceState.getInt("row"); editing = savedInstanceState.getBoolean("editing"); rowIsStock = savedInstanceState.getBoolean("rowIsStock"); rowWrote = savedInstanceState.getBoolean("rowWrote"); wholeUndone = savedInstanceState.getBoolean("wholeUndone")
            rowStock = StockMode.fromKey(savedInstanceState.getString("rowStock").orEmpty()); rowOriginal = savedInstanceState.getString("rowOriginal")?.let { Config.parse(it) }
            stockLast = StockMode.fromKey(savedInstanceState.getString("stockLast").orEmpty())
        }
        val st = try { Store.file(this, "state").readLines().associate { it.substringBefore('=') to it.substringAfter('=', "") } } catch (_: Exception) { emptyMap() }
        // the app it opened over: the opener's extra (the bridge and the Quick Panel pass it), kept across recreation; else the
        // bridge's front app; the home screen and our own pages are the device
        val home = homePackage(this)
        val over = savedInstanceState?.getString("pkg")?.takeIf { it != "*" } ?: intent.getStringExtra("pkg")?.takeIf { it.isNotBlank() && it != packageName && it != "*" }
            ?: (if (intent.getStringExtra("pkg") == "*") null else st["fg"]?.takeIf { it.isNotBlank() && it != packageName })   // "*": opened at device scope
        pkg = over?.takeIf { it != home } ?: "*"
        stockPkg = if (savedInstanceState != null) savedInstanceState.getString("stockPkg")?.takeIf { it != "*" } else over
        stockOriginal = if (savedInstanceState != null) StockMode.fromKey(savedInstanceState.getString("stockOriginal").orEmpty()) else stockSlot()
        stockTouched = savedInstanceState?.getBoolean("stockTouched") ?: false
        if (savedInstanceState != null) adoptStock(config)   // after all the undo state is back: the file's rule is the undo target unless it is this screen's (R17.4, R18.1)
        label = if (pkg == "*") "Device" else try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() } catch (_: Exception) { pkg }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(paper); setPadding(dp(24), dp(28), dp(24), dp(20)) }
        root.addView(TextView(this).apply { text = "Quick adjustments"; textSize = 26f; setTextColor(ink); typeface = Typeface.DEFAULT_BOLD })
        root.addView(TextView(this).apply { text = label; textSize = 16f; setTextColor(ink); setPadding(0, dp(4), 0, dp(16)) })
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(list)
        status = TextView(this).apply { textSize = 15f; setTextColor(ink); setPadding(0, dp(10), 0, 0) }
        root.addView(status)
        setContentView(root)
        render()
    }
}
