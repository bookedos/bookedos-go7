// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.ui

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import com.bookedos.reader.data.Grants
import com.bookedos.reader.data.CheckedFolder
import com.bookedos.reader.data.Prefs
import com.bookedos.reader.epd.UpdateQuality
import com.bookedos.reader.plugin.libby.LibbyActivity
import com.bookedos.reader.plugin.libby.LibbyPlugin
import com.bookedos.reader.plugin.libby.LibbyStore

/**
 * Add books (2026-09-24: "When you click the add books button, a new screen shows up (with a back button). You
 * select local, libby or web catalog"): three ways in, one to a card, the cards in the middle of the screen (the same
 * evening: "split the button into center and one is file, the other is folder ... move those options all to the middle
 * of the screen").
 *
 *  - Local: a card split down its middle. File: the document picker, one book or several. Folder: the folder picker, every
 *    book in it and in the folders inside it; the folder picked is asked about first, with a switch for looking through
 *    it again each time the app opens ("If they select folder, there's an option they can select to auto refresh on
 *    opening the app"). The folders looked through are listed in the card, each with Stop. What is picked goes back to
 *    the shelf, which adds it, so the import's progress and its result show there.
 *  - Libby: Libby's own screen ([LibbyActivity]). With Libby on the shelf, a switch under it: its loans and holds asked
 *    for each time the app opens ("Same with Libby, have option to auto refresh on opening"), as in Settings.
 *  - Web Catalog: OPDS catalogs ([CatalogActivity]), Project Gutenberg and the like.
 */
class AddBooksActivity : Activity() {

    private var builtDark = false
    private lateinit var prefs: Prefs
    private lateinit var scroll: ScrollView
    private lateinit var body: LinearLayout
    /** The folder picked, while its question is up (or waits to be asked again after the screen was built again). */
    private var picked: Intent? = null
    /** How its switch was left, kept with it (the reader turned with the question up; review, U2). */
    private var pickedCheck: Boolean? = null
    private var question: Dialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        builtDark = prefs.darkMode
        Design.setDark(builtDark)
        @Suppress("DEPRECATION")
        picked = savedInstanceState?.getParcelable(KEY_PICKED)
        pickedCheck = savedInstanceState?.takeIf { it.containsKey(KEY_CHECK) }?.getBoolean(KEY_CHECK)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Design.PAPER) }
        Eink.insetForStatusBar(root)
        root.addView(Design.header(this, "Add books") { finish() })
        // the cards in the middle of what is left under the header; taller than that (a large font), they scroll
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, Design.dp(context, 8f), 0, Design.dp(context, 32f))
        }
        scroll = InkScroll(this).apply {
            isFillViewport = true; isVerticalScrollBarEnabled = false
            addView(body, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(scroll)
        setContentView(root)
        // built in onResume, which follows at once, and again each time the screen is in front (Libby linked meanwhile)
    }

    override fun onResume() {
        super.onResume()
        // Dark App switched while this screen waited under another: built again in the new palette
        if (prefs.darkMode != builtDark) { recreate(); return }
        build()
        // a folder's question that was up as the screen was built again (the reader turned): asked again
        picked?.let { if (question == null) askFolder(it) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        picked?.let { outState.putParcelable(KEY_PICKED, it) }
        pickedCheck?.let { outState.putBoolean(KEY_CHECK, it) }
    }

    override fun onDestroy() { question?.setOnDismissListener(null); question?.dismiss(); question = null; super.onDestroy() }

    private fun build() {
        body.removeAllViews()
        body.addView(Design.text(this, "Where are the books coming from?", 15f, 400, Design.SECONDARY).apply {
            setPadding(Design.dp(context, 20f), Design.dp(context, 8f), Design.dp(context, 20f), Design.dp(context, 4f))
        })
        body.addView(localCard())
        body.addView(libbyCard())
        body.addView(card().apply {
            addView(head(Design.Icon.GLOBE, "Web Catalog", "Free books from Project Gutenberg and other online catalogs.") { startActivity(Intent(this@AddBooksActivity, CatalogActivity::class.java)) })
        })
    }

    // ------------------------------------------------------------------ the cards

    /** Local: what it brings, then File and Folder side by side, and the folders looked through as the app opens. */
    private fun localCard(): View = card().apply {
        addView(head(Design.Icon.BOOKS, "Local", "Books on this reader or its microSD card: EPUB, PDF, MOBI, comics and more.", null))
        addView(rule(Design.INK))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(half(Design.Icon.FILE, "File") { pickFiles() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            addView(View(context).apply { setBackgroundColor(Design.INK) }, LinearLayout.LayoutParams(Design.dp(context, 1.5f), ViewGroup.LayoutParams.MATCH_PARENT))
            addView(half(Design.Icon.FOLDER, "Folder") { pickFolder() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(context, SPLIT_DP)))
        val folders = prefs.checkedFolders
        if (folders.isNotEmpty()) {
            addView(rule(Design.INK))
            addView(Design.text(context, "CHECKED EACH TIME THE APP OPENS", 11.5f, 500, Design.SECONDARY).apply {
                letterSpacing = 0.08f
                setPadding(Design.dp(context, 18f), Design.dp(context, 14f), Design.dp(context, 18f), Design.dp(context, 2f))
            })
            folders.forEach { addView(folderRow(it)) }
            addView(View(context), LinearLayout.LayoutParams(1, Design.dp(context, 6f)))
        }
    }

    /** Libby: its screen, and (Libby on the shelf) whether it is asked for the loans and holds as the app opens. */
    private fun libbyCard(): View = card().apply {
        addView(head(Design.Icon.CARD, "Libby", "Borrow ebooks from your library with your library card, or place holds.") {
            startActivity(Intent(this@AddBooksActivity, LibbyActivity::class.java))
        })
        val store = LibbyStore(context)
        if (LibbyPlugin.isEnabled(context) && store.linked) {
            addView(rule(Design.ROW_RULE))
            addView(Design.switchRow(context, LibbyPlugin.REFRESH_LABEL, store.refreshOnOpen, true, LibbyPlugin.REFRESH_HINT) {
                // asked with the change, before its frame: nothing moves, the switch alone is drawn again
                PanelClean.changed(this@AddBooksActivity, UpdateQuality.TEXT, PanelClean.partialArea(this@AddBooksActivity, scroll))
                store.refreshOnOpen = !store.refreshOnOpen
                build()
            }.apply { setPadding(Design.dp(context, 18f), 0, Design.dp(context, 14f), 0); contentDescription = LibbyPlugin.REFRESH_LABEL })
        }
    }

    /** A card: the rounded box every way in sits in. */
    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(Design.dp(context, 20f), Design.dp(context, 12f), Design.dp(context, 20f), 0)
        }
        background = GradientDrawable().apply { cornerRadius = Design.dpf(context, Design.BOX_RADIUS_DP); setColor(Design.PAPER); setStroke(Design.dp(context, 1.5f), Design.INK) }
    }

    /**
     * A card's heading: its icon, its name and a line on what it brings. [onTap]: it opens that way in, and says so with a
     * chevron; null for Local, whose File and Folder are under it.
     */
    private fun head(icon: Design.Icon, name: String, line: String, onTap: (() -> Unit)?): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(Design.dp(context, 18f), Design.dp(context, 20f), Design.dp(context, 14f), Design.dp(context, 20f))
        if (onTap != null) { isClickable = true; contentDescription = "$name. $line"; setOnClickListener { onTap() } }
        addView(ImageView(context).apply {
            setImageDrawable(Design.IconDrawable(icon, Design.dp(context, 28f), Design.INK, Design.lightWeight(28f)))
            layoutParams = LinearLayout.LayoutParams(Design.dp(context, 28f), Design.dp(context, 28f)).apply { rightMargin = Design.dp(context, 16f) }
        })
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(Design.text(context, name, 18f, 500))
            addView(Design.text(context, line, 13.5f, 400, Design.SECONDARY).apply { setPadding(0, Design.dp(context, 5f), 0, 0); setLineSpacing(0f, 1.3f) })
        })
        if (onTap != null) addView(ImageView(context).apply {
            setImageDrawable(Design.IconDrawable(Design.Icon.CHEVRON_RIGHT, Design.dp(context, 20f), Design.TERTIARY))
            layoutParams = LinearLayout.LayoutParams(Design.dp(context, 20f), Design.dp(context, 20f)).apply { leftMargin = Design.dp(context, 8f) }
        })
    }

    /** One half of Local's split: its icon and name on a line, and what it takes under them. */
    private fun half(icon: Design.Icon, name: String, onTap: () -> Unit): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
        isClickable = true; contentDescription = name; setOnClickListener { onTap() }
        addView(ImageView(context).apply {
            setImageDrawable(Design.IconDrawable(icon, Design.dp(context, 24f), Design.INK, Design.lightWeight(24f)))
            layoutParams = LinearLayout.LayoutParams(Design.dp(context, 24f), Design.dp(context, 24f)).apply { rightMargin = Design.dp(context, 10f) }
        })
        addView(Design.text(context, name, 17f, 500))
    }

    /** A folder looked through as the app opens: its name, and Stop, which lets it be (its books stay on the shelf). */
    private fun folderRow(f: CheckedFolder): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(Design.dp(context, 18f), 0, Design.dp(context, 12f), 0)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(context, 52f))
        addView(ImageView(context).apply {
            setImageDrawable(Design.IconDrawable(Design.Icon.FOLDER, Design.dp(context, 20f), Design.INK, Design.lightWeight(20f)))
            layoutParams = LinearLayout.LayoutParams(Design.dp(context, 20f), Design.dp(context, 20f)).apply { rightMargin = Design.dp(context, 12f) }
        })
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(Design.text(context, f.name.ifBlank { "A folder" }, 15f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE })
            // a folder this reader may no longer read (its settings restored from a backup, which keeps no grants): said,
            // rather than looked through for nothing each time (review, D6)
            if (!granted(f)) addView(Design.text(context, "Not reachable now: pick it again with Folder", 12.5f, 400, Design.SECONDARY).apply { setPadding(0, Design.dp(context, 3f), 0, 0) })
        })
        addView(Design.text(context, "Stop", 13.5f, 500).apply {
            gravity = Gravity.CENTER; setPadding(Design.dp(context, 16f), 0, Design.dp(context, 16f), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Design.dp(context, 38f))
            background = GradientDrawable().apply { cornerRadius = Design.dpf(context, Design.SMALL_RADIUS_DP); setColor(Design.PAPER); setStroke(Design.dp(context, 1.5f), Design.INK) }
            isClickable = true; contentDescription = "Stop checking ${f.name}"
            setOnClickListener {
                // the list shortens and the cards move to the middle again: a clean, asked with the change
                PanelClean.changed(this@AddBooksActivity, UpdateQuality.CLEAN)
                prefs.uncheckFolder(f.uri)
                build()
            }
        })
    }

    /** This reader may read [f] (its grant was kept when it was picked). */
    private fun granted(f: CheckedFolder) = contentResolver.persistedUriPermissions.any { it.isReadPermission && it.uri.toString() == f.uri }

    private fun rule(color: Int): View = View(this).apply {
        setBackgroundColor(color)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, if (color == Design.INK) Design.dp(context, 1.5f) else 1)
    }

    // ------------------------------------------------------------------ picking

    private fun pickFiles() = pick(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true).putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/pdf", "application/epub+zip", "application/x-mobipocket-ebook", "application/vnd.amazon.ebook", "application/octet-stream", "text/plain", "text/html", "application/x-cbz", "application/vnd.comicbook+zip", "application/x-fictionbook+xml", "image/*", "*/*")), REQ_FILES)

    private fun pickFolder() = pick(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_TREE)

    /** Android's picker, whose answer comes back here; coming back from it is not the app being opened (ui/AppOpens.kt). */
    private fun pick(i: Intent, req: Int) {
        try { startActivityForResult(i, req); AppOpens.expectReturn() }
        catch (_: android.content.ActivityNotFoundException) { PanelClean.toast(this, "No file picker on this reader") }
    }

    /**
     * Files picked go straight back to the shelf, which adds them: the picker's own answer, passed on whole, so the shelf
     * is granted them as this screen was. A folder is asked about first ([askFolder]). Nothing picked: this screen stays,
     * to choose again.
     */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        when (requestCode) {
            REQ_FILES -> {
                // the grant on each file is kept, with write where the provider gives it, so the shelf's Delete can
                // delete the file itself later (2026-09-27); taken here, while the picker's grant is this screen's
                val uris = ArrayList<Uri>()
                data.clipData?.let { c -> for (i in 0 until c.itemCount) uris.add(c.getItemAt(i).uri) } ?: data.data?.let { uris.add(it) }
                for (u in uris) Grants.keep(contentResolver, u)
                setResult(RESULT_OK, Intent(data).putExtra(EXTRA_KIND, FILES)); finish()
            }
            REQ_TREE -> if (data.data != null) { picked = data; askFolder(data) }
        }
    }

    /**
     * The folder picked, before anything is added: its books go on the shelf, and a switch says whether it is looked
     * through again each time the app opens (on already if it is). Add books takes it to the shelf with the switch's
     * answer; Cancel leaves this screen as it was.
     */
    private fun askFolder(data: Intent) {
        val tree = data.data ?: return
        val name = folderName(tree)
        var check = pickedCheck ?: prefs.checkedFolders.any { it.uri == tree.toString() }
        val slot = FrameLayout(this)
        fun draw() {
            slot.removeAllViews()
            slot.addView(Design.switchRow(this, "Check it for new books when the app opens", check, true, "Books put in it later are added by themselves") {
                PanelClean.dialogChanged(this, slot)
                check = !check; pickedCheck = check; draw()
            }.apply { setPadding(0, 0, 0, 0); contentDescription = "Check it for new books when the app opens" })
        }
        draw()
        question = Modal.ask(this, "Add the books in “$name”?", "Every book in this folder, and in the folders inside it, goes on your shelf.",
            "Cancel", "Add books", onYes = {
                setResult(RESULT_OK, Intent(data).putExtra(EXTRA_KIND, FOLDER).putExtra(EXTRA_CHECK, check).putExtra(EXTRA_NAME, name))
                finish()
            }, onGone = { question = null; picked = null; pickedCheck = null }, extra = slot)
    }

    /** What the folder is called, as its app names it; else the last part of its path. */
    private fun folderName(tree: Uri): String {
        val id = try { DocumentsContract.getTreeDocumentId(tree) } catch (_: Exception) { "" }
        val shown = try {
            contentResolver.query(DocumentsContract.buildDocumentUriUsingTree(tree, id), arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (_: Exception) { null }
        return shown?.takeIf { it.isNotBlank() } ?: id.substringAfterLast('/').substringAfterLast(':').ifBlank { "this folder" }
    }

    companion object {
        private const val REQ_FILES = 1; private const val REQ_TREE = 2
        private const val KEY_PICKED = "picked"; private const val KEY_CHECK = "pickedCheck"
        /** Local's split: the height of File and Folder, an icon and a word each (2026-09-24: no explainers). */
        private const val SPLIT_DP = 68f
        /** On the result: what was picked, [FILES] (in the clip data, or the data) or a [FOLDER] (the data). */
        const val EXTRA_KIND = "kind"
        const val FILES = "files"; const val FOLDER = "folder"
        /** On a [FOLDER] result: looked through again each time the app opens, and its name to list it by. */
        const val EXTRA_CHECK = "check"
        const val EXTRA_NAME = "name"
    }
}
