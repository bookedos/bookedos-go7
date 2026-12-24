// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import com.bookedos.reader.data.BookDetailsJob
import com.bookedos.reader.data.Db
import com.bookedos.reader.data.KoProgress
import com.bookedos.reader.data.Prefs
import com.bookedos.reader.data.Typography
import org.json.JSONObject
import java.io.File

/**
 * Global settings. Anything a book can override (typography) is set here as the default; the
 * per-book copy lives in the reader's Text sheet.
 */
class SettingsActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var body: LinearLayout
    /** The rows' scroll, for the partial a change in place asks for ([build]). */
    private lateinit var rows: ScrollView
    /** the screen, with room over it for the status line settings' sheet */
    private lateinit var frame: FrameLayout
    private var sheet: View? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.getStringArray("expanded")?.let { expanded.addAll(it) }
        Design.setDark(Prefs(this).darkMode)
        Design.inkOnly = true
        prefs = Prefs(this)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Design.PAPER) }
        root.addView(Design.header(this, "Settings") { finish() }); root.addView(Design.hairline(this))
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(InkScroll(this).also { rows = it }.apply { addView(body); layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f) })
        frame = FrameLayout(this).apply { setBackgroundColor(Design.PAPER); addView(root) }
        Eink.insetForStatusBar(frame)
        setContentView(frame)
        if (savedInstanceState == null && intent.getBooleanExtra("koProgress", false)) {
            expanded.add("Library")
            progressFolder(KoProgress(this))
        }
    }

    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); outState.putStringArray("expanded", expanded.toTypedArray()) }

    override fun onPause() { super.onPause(); Design.inkOnly = false }

    override fun onResume() {
        super.onResume()
        Design.inkOnly = true   // this screen: no greys in its text or toggles (2026-10-21)
        // back from Android's Do Not Disturb access screen, where "Quiet while reading" sent the person: switched on if
        // the access was given there, still off (and saying why) if not
        if (askedQuiet) { askedQuiet = false; if (Quiet.granted(this)) { prefs.quietWhileReading = true; Quiet.switchedOn(this) } }
        build(inPlace = false)             // coming to the front: the window's own paint shows it
    }

    /** "Quiet while reading" was tapped without Do Not Disturb access, and Android's access screen opened for it. */
    private var askedQuiet = false

    /**
     * The rows drawn again. [inPlace] (a switch flipped): the screen asks the panel for a partial of them itself, as the
     * app does everywhere (review R15): a switch's knob moving is the lone small frame the daemon's settle most often
     * misses. Not after a choice in a dialog or the status line's sheet: the whole-screen clean once that has gone covers
     * the rows, and a partial first drove them twice (review 2, S6).
     */
    /** The box the current section's rows go into (Design.sectionBox); each section label opens a new one. */
    private var box: LinearLayout? = null
    /** A section opened by name (the tests, and a screen that wants one shown): its rows built, the others as they are. */
    internal fun openSection(title: String) { if (!isOpen(title)) { expanded.add(title); build(inPlace = false) } }
    private fun isOpen(title: String) = expanded.any { it.equals(title, ignoreCase = true) }
    /** The sections open now (2026-10-20: all collapsed when the screen opens, each opened by a tap on its name); kept across the rows being built again and a recreate. */
    private val expanded = HashSet<String>()
    /**
     * A section: its name as a row to tap, a chevron at the right saying which way it goes, and its box of rows under it,
     * shown only while the section is open.
     */
    private fun section(title: String) {
        closeSection()
        val open = isOpen(title)
        val b = Design.sectionBox(this)
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            isClickable = true; contentDescription = "$title, ${if (open) "open" else "closed"}"
            addView(Design.sectionLabel(context, title).apply {
                text = title
                letterSpacing = 0f
                textSize = 18f
                typeface = Design.readingFace(context, "AtkinsonHyperlegible", false)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
            addView(ImageView(context).apply {
                setImageDrawable(Design.IconDrawable(Design.Icon.CHEVRON_DOWN, Design.dp(context, 20f), Design.INK))
                rotation = if (open) 180f else 0f
                layoutParams = LinearLayout.LayoutParams(Design.dp(context, 20f), Design.dp(context, 20f)).apply { rightMargin = Design.dp(context, 20f); topMargin = Design.dp(context, 20f) }
            })
            setOnClickListener {
                if (isOpen(title)) expanded.removeAll { it.equals(title, ignoreCase = true) } else expanded.add(title)
                build(inPlace = false); PanelClean.screenChanged(this@SettingsActivity)   // the rows moved: one clean of the screen
            }
        }
        body.addView(head)
        b.visibility = if (open) View.VISIBLE else View.GONE
        body.addView(b)
        box = b
    }
    /** A box ends without a rule under its last row: the outline is the edge. */
    private fun closeSection() {
        val b = box ?: return
        val last = if (b.childCount > 0) b.getChildAt(b.childCount - 1) else null
        if (last != null && last !is LinearLayout && last.layoutParams?.height == 1) b.removeView(last)
        box = null
    }

    private fun build(inPlace: Boolean = true) {
        // asked with the change, before its frame, as the daemon expects (it waits for the app's next frame)
        if (inPlace) PanelClean.changed(this, com.bookedos.reader.epd.UpdateQuality.TEXT, PanelClean.partialArea(this, rows))
        body.removeAllViews(); box = null
        val t = prefs.typography
        section("App")
        // Theme (2026-10-20): the row says the theme; a tap opens the three to pick from
        box!!.addView(Design.choiceRow(this, "Theme", "", Prefs.THEMES.firstOrNull { it.first == prefs.theme }?.second ?: "Light", false) {
            val cur = Prefs.THEMES.indexOfFirst { it.first == prefs.theme }
            Design.dialog(this).setTitle("Theme").setSingleChoiceItems(Prefs.THEMES.map { it.second }.toTypedArray(), cur) { d, i ->
                d.dismiss()
                val t = Prefs.THEMES[i].first
                if (t != prefs.theme) { prefs.theme = t; recreate() }
            }.show()
        })
        box!!.addView(Design.rowRule(this))

        section("Reading")
        // the rows say the size and the font plainly; the pickers show them (each size at its size, each font in its
        // face: Design.sizePicker, Design.fontPicker), as the owner asked on 2026-09-27
        val face = Design.readingFace(this, t.font, t.bold)
        val pxPerPt = resources.displayMetrics.densityDpi / 72f
        box!!.addView(Design.choiceRow(this, "Default text size", "", "${t.fontSize.toInt()} pt", false) {
            Design.sizePicker(this, "Default text size", Typography.SIZES, t.fontSize, face, pxPerPt) { i -> prefs.typography = t.copy(fontSize = Typography.SIZES[i]); build(inPlace = false) }
        })
        box!!.addView(Design.rowRule(this))
        val fontName = Typography.FONTS.firstOrNull { it.first == t.font }?.second ?: "Book's own"
        box!!.addView(Design.choiceRow(this, "Default font", "", fontName, false) {
            Design.fontPicker(this, "Default font", Typography.FONTS.map { it.second }, Typography.FONTS.map { Typography.hint(it.first) },
                Typography.FONTS.map { Design.readingFace(this, it.first, t.bold) }, Typography.FONTS.indexOfFirst { it.first == t.font }) { i -> prefs.typography = t.copy(font = Typography.FONTS[i].first); build(inPlace = false) }
        })
        box!!.addView(Design.rowRule(this))
        // on or off only; how the taps act is fixed (ReaderActivity.tapZone: thirds) and not explained here (2026-09-27)
        box!!.addView(Design.switchRow(this, "Tap to turn pages", prefs.tapTurnsPages, true) { prefs.tapTurnsPages = !prefs.tapTurnsPages; build() })
        box!!.addView(Design.rowRule(this))
        box!!.addView(Design.switchRow(this, "Volume buttons turn pages", prefs.volumeTurnsPages, true) { prefs.volumeTurnsPages = !prefs.volumeTurnsPages; build() })
        box!!.addView(Design.rowRule(this))
        box!!.addView(Design.choiceRow(this, "Status Line Options", "", "", false) { openStatusLine() })
        box!!.addView(Design.rowRule(this))
        box!!.addView(Design.switchRow(this, "Progress line at the bottom", prefs.showProgressLine, true) { prefs.showProgressLine = !prefs.showProgressLine; build() })
        box!!.addView(Design.rowRule(this))
        val keep = prefs.keepPageOnMinutes
        box!!.addView(Design.choiceRow(this, "Keep the page on", if (keep > 0) "After the last page turn or touch" else "", PageOn.label(keep), false) {
            Design.dialog(this).setTitle("Keep the page on").setSingleChoiceItems(PageOn.CHOICES.map { PageOn.label(it) }.toTypedArray(), PageOn.CHOICES.indexOf(keep)) { d, i -> prefs.keepPageOnMinutes = PageOn.CHOICES[i]; d.dismiss(); build(inPlace = false) }.show()
        })
        box!!.addView(Design.rowRule(this))
        val granted = Quiet.granted(this)
        box!!.addView(Design.switchRow(this, "Quiet while reading", prefs.quietWhileReading && granted, true,
            if (granted) "Notifications wait while a book is open. Alarms still ring." else "Needs Do Not Disturb access: tap to allow it. Alarms still ring.") { toggleQuiet(granted) })

        section("Screen")
        // Auto Clean Screen (2026-10-01): a switch, and with it on a slider under it, the page turns between
        // cleans, 1 to 10. His words for the row and nothing under them ("no dumb explainers"), and no dialog ("instead
        // of a popup just have a slider"). It was one row, "Flash-clean the page", Never or every 4, 8, 16 or 32 pages.
        // The clean itself is the page's own: a flash-clean on light pages, the quick grey clean on Dark App pages
        // (ReaderActivity.requestPageUpdate).
        val auto = prefs.cleanEvery > 0
        box!!.addView(Design.switchRow(this, "Auto Clean Screen", auto, true) {
            if (prefs.cleanEvery > 0) { prefs.cleanEveryLast = prefs.cleanEvery; prefs.cleanEvery = 0 } else prefs.cleanEvery = prefs.cleanEveryLast
            build()
        })
        // the slider sits in a row of its own, inset as the rows' words are (a box's children are rows: closeSection)
        if (auto) box!!.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(Design.dp(this@SettingsActivity, 20f), 0, Design.dp(this@SettingsActivity, 20f), Design.dp(this@SettingsActivity, 6f))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addView(Design.StepSlider(this@SettingsActivity, 10, prefs.cleanEvery) { n -> prefs.cleanEvery = n; prefs.cleanEveryLast = n; build() })
        })
        box!!.addView(Design.rowRule(this))

        section("Library")
        box!!.addView(Design.switchRow(this, "Online book details", prefs.onlineBookDetails, true,
            "Fill missing categories, covers and descriptions in the background and show reviews in About. Apple Books and Open Library receive the ISBN, then title and author if needed.") {
            prefs.onlineBookDetails = !prefs.onlineBookDetails
            BookDetailsJob.schedule(this)
            build()
        })
        box!!.addView(Design.rowRule(this))
        box!!.addView(Design.switchRow(this, "Lift dark covers", prefs.liftDarkCovers, true,
            "Bring out shadow detail on e-ink. Original files stay unchanged.") {
            prefs.liftDarkCovers = !prefs.liftDarkCovers
            build()
        })
        box!!.addView(Design.rowRule(this))
        box!!.addView(Design.choiceRow(this, "Open books with", "", prefs.readerChoice, false) {
            val choices = arrayOf("BookedReader", "KOReader", "Ask each time")
            Design.dialog(this).setTitle("Open books with").setSingleChoiceItems(choices,
                choices.indexOf(prefs.readerChoice)) { dialog, i ->
                prefs.readerChoice = choices[i]
                dialog.dismiss()
                build()
            }.setNegativeButton("Cancel", null).show()
        })
        box!!.addView(Design.rowRule(this))
        box!!.addView(Design.switchRow(this, "Status on covers", prefs.coverStatus, true, "Show reading status in Covers. New lasts up to seven days in Covers.") { prefs.coverStatus = !prefs.coverStatus; build() })
        box!!.addView(Design.rowRule(this))

        val ko = KoProgress(this)
        val state = when {
            !ko.connected -> "Connect"
            !ko.authorized -> "Reconnect"
            ko.lastSync == 0L -> "Waiting"
            else -> "Connected"
        }
        box!!.addView(Design.choiceRow(this, "KOReader progress",
            "Share saved percentages and Read status. Each reader keeps its own place.", state, false) {
            progressFolder(ko)
        })
        if (Db.of(this).readableDatabase.rawQuery("SELECT 1 FROM removed_history LIMIT 1", null).use { it.moveToFirst() }) {
            box!!.addView(Design.rowRule(this))
            box!!.addView(Design.choiceRow(this, "Removed book history", "Read marks and ratings kept for reimport.", "Clear", false) {
                Design.dialog(this).setTitle("Clear removed book history?")
                    .setMessage("This keeps the ratings and Read marks for books still in your library.")
                    .setNegativeButton("Cancel",null)
                    .setPositiveButton("Clear") { _, _ ->
                        Db.of(this).writableDatabase.delete("removed_history",null,null)
                        build()
                    }.show()
            })
        }

        // named as Add books names it (2026-09-24: Local, Libby, Web Catalog)
        section("Web Catalog")
        val cats = Db.of(this).catalogs()
        box!!.addView(Design.choiceRow(this, "Your catalogs", "", if (cats.isEmpty()) "None" else "${cats.size}", false) {
            startActivity(Intent(this, CatalogActivity::class.java))
        })
        box!!.addView(Design.rowRule(this))

        // a section per plugin, under its own name (2026-09-23): switched on here, its books then on the shelf
        for (plugin in com.bookedos.reader.plugin.Plugins.all) {
            section(plugin.name)
            plugin.settings(this, box!!) { build() }   // the plugin's rows go into its section's box like every other row
        }

        section("Dictionary")
        val n = com.bookedos.reader.dict.Dictionary.OFFERS.count { com.bookedos.reader.dict.Dictionary.installed(this, it.key) } + (if (prefs.dictionaryDir.isBlank()) 0 else 1)
        box!!.addView(Design.choiceRow(this, "Dictionaries", "", if (n == 0) "Online only" else "$n", false) { startActivity(Intent(this, DictionariesActivity::class.java)) })
        box!!.addView(Design.rowRule(this))

        section("Your data")
        box!!.addView(Design.choiceRow(this, "Export settings", "", "", false) { exportSettings() })
        box!!.addView(Design.rowRule(this))
        box!!.addView(Design.choiceRow(this, "Export all notes", "", "", false) { exportAllNotes() })
        box!!.addView(Design.rowRule(this))

        // the last section: the app's name, its version (was a row under App) and who made it, nothing more (2026-11-19)
        section("About")
        box!!.addView(aboutBlock())

        closeSection(); body.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(context, 30f)) })
    }

    /** About's three lines: the launcher's name for the app in the rows' title style, then its version and maker. */
    private fun aboutBlock(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(Design.dp(context, 20f), Design.dp(context, 16f), Design.dp(context, 20f), Design.dp(context, 16f))
        addView(Design.text(context, applicationInfo.loadLabel(packageManager).toString(), 16f))
        val version = packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        for (line in listOf("Version $version", "A BookedOS Development app, made in 2026"))
            addView(Design.text(context, line, 13.5f, 400, Design.TERTIARY).apply { setPadding(0, Design.dp(context, 6f), 0, 0) })
    }

    /**
     * The status line settings, the same sheet the readers open from More, over this screen. The reading screen behind
     * lays its page out for them when it is back in front, the Libby window with its next turn or minute; here the list
     * is built again (it has the progress line too) and the screen cleaned once the sheet has gone.
     */
    private fun openStatusLine() {
        // the sheet's clean covers the rows built again: no partial of them first (review 2, S6)
        val c = StatusConfigurator(this, prefs, onClose = { closeSheet() }) { changed -> if (!isDestroyed) { if (changed) build(inPlace = false); PanelClean.screenChanged(this) } }
        statusSheet = c; sheet = c.sheet; frame.addView(c.sheet)
    }

    /** the status line settings while they are open: Back goes from a place's page to their main page first */
    private var statusSheet: StatusConfigurator? = null

    private fun closeSheet() { sheet?.let { frame.removeView(it) }; sheet = null; statusSheet = null }

    // the manifest keeps the plain back path (enableOnBackInvokedCallback="false"): Back closes the sheet first
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (sheet != null) { if (statusSheet?.back() != true) closeSheet() } else @Suppress("DEPRECATION") super.onBackPressed() }

    private fun progressFolder(ko: KoProgress) {
        val last = when {
            ko.connected && !ko.authorized -> "Access lost. Choose the folder again.\n\n"
            ko.lastSync > 0 -> "Last checked " + java.text.DateFormat.getDateTimeInstance(
                java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(ko.lastSync)) + "\n\n"
            else -> ""
        }
        val dialog = Design.dialog(this).setTitle("KOReader progress")
            .setMessage(last + "In KOReader, go to Settings → Document → Book metadata location. Choose koreader/docsettings, then turn a page and return Home.\n\nHere, choose that same folder. Reader only reads saved progress for books you opened in KOReader. The hashdocsettings folder also works.")
            .setPositiveButton("Choose folder") { _, _ ->
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                    .putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                        android.provider.DocumentsContract.buildDocumentUri("com.android.externalstorage.documents","primary:koreader/docsettings")), 8)
            }.setNegativeButton("Cancel", null)
        if (ko.connected) dialog.setNeutralButton("Disconnect") { _, _ -> ko.disconnect(); build() }
        dialog.show()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 8 && resultCode == RESULT_OK) data?.data?.let { tree ->
            runCatching { KoProgress(this).connect(tree) }.onFailure {
                PanelClean.toast(this, "Choose KOReader’s docsettings or hashdocsettings folder.", long = true)
            }
            build()
        }
        if (requestCode == 7 && resultCode == RESULT_OK) data?.data?.let { tree ->
            try { contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            prefs.dictionaryDir = tree.toString()
            val ok = com.bookedos.reader.dict.Dictionary(this).available(tree.toString())
            PanelClean.toast(this, if (ok) "Dictionary found" else "No StarDict set found in that folder")
            build()
        }
    }

    /**
     * "Quiet while reading" (ui/Quiet.kt): off, and its rule taken away; or on, which first needs Do Not Disturb access,
     * asked for on Android's own screen (onResume switches it on if it was given there).
     */
    private fun toggleQuiet(granted: Boolean) {
        when {
            prefs.quietWhileReading && granted -> { prefs.quietWhileReading = false; Quiet.switchedOff(this) }
            granted -> { prefs.quietWhileReading = true; Quiet.switchedOn(this) }
            else -> try {
                // Android's screen, waited on: coming back from it is not the app being opened (ui/AppOpens.kt)
                startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)); AppOpens.expectReturn(); askedQuiet = true; return
            } catch (_: Exception) { PanelClean.toast(this, "Android's Do Not Disturb access screen did not open") }
        }
        build()
    }

    private fun share(f: File, mime: String, title: String) {
        val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", f)
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), title))
    }

    private fun exportSettings() {
        val o = JSONObject().put("typography", JSONObject(prefs.typography.toJson())).put("cleanEvery", prefs.cleanEvery)
            .put("volumeKeys", prefs.volumeKeysTurnPages).put("tapTurns", prefs.tapTurnsPages).put("progressLine", prefs.showProgressLine).put("statusLayout", JSONObject(prefs.statusLayout.toJson())).put("libraryView", prefs.libraryView).put("librarySort", prefs.librarySort)
            .put("readerChoice", prefs.readerChoice)
        val f = File(File(cacheDir, "export").also { it.mkdirs() }, "reader-settings.json"); f.writeText(o.toString(2))
        share(f, "application/json", "Export settings")
    }

    private fun exportAllNotes() {
        val text = allNotes(Db.of(this))
        if (text.isEmpty()) { PanelClean.toast(this, "No notes yet"); return }
        val f = File(File(cacheDir, "export").also { it.mkdirs() }, "reader-notes.md"); f.writeText(text)
        share(f, "text/markdown", "Export notes")
    }

    companion object {
        /**
         * Every book's notes as Markdown, a book at a time as the book's own "Export as text" writes them, with the page
         * numbers the status line and Go to page use (ReaderActivity.savedPage). It used to write each passage's screen,
         * from 1, so the two exports disagreed about the same highlight (Life of Pi at 12 pt: "p. 451" here, "p. 177"
         * there). Empty when no book has any.
         */
        internal fun allNotes(db: Db): String {
            val sb = StringBuilder()
            for (b in db.books()) {
                val hs = db.highlights(b.id); if (hs.isEmpty()) continue
                sb.append(ReaderActivity.notesMarkdown(b.title, b.author, hs) { ReaderActivity.savedPage(b, it) }).append("\n")
            }
            return sb.toString()
        }
    }
}
