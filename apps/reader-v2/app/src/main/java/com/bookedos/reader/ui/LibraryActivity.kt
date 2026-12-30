// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.bookedos.reader.data.BookDetailsJob
import com.bookedos.reader.data.Db
import com.bookedos.reader.data.ReadingHistory
import com.bookedos.reader.data.Grants
import com.bookedos.reader.data.Importer
import com.bookedos.reader.data.Prefs
import com.bookedos.reader.data.ReadingTime
import com.bookedos.reader.plugin.ReaderPlugin
import com.bookedos.reader.plugin.libby.LibbyPlugin
import com.bookedos.reader.plugin.libby.LibbyStore
import com.bookedos.reader.plugin.libby.LibbyTab
import java.io.File

/** The only shelf in Reader V2. Preserve the launcher component across upgrades. */
class LibraryActivity : Activity() {
    internal lateinit var library: LibraryController
        private set

    private lateinit var db: Db
    private lateinit var prefs: Prefs
    private lateinit var importer: Importer
    private lateinit var statusLine: android.widget.TextView
    private lateinit var foot: LinearLayout
    private var builtDark = false
    /**
     * Libby, while it is switched on and linked: what its loans and holds do, and its quiet
     * refresh. Never drawn here.
     */
    private var libby: LibbyTab? = null
    private var libbyHost: LibbyHost? = null
    /** Libby's progress line ("Downloading, 40%"), while it has one. */
    private var libbyProgress: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        com.bookedos.reader.plugin.libby.LibbyDownloadActivity.watchers.add(downloadSeen)
        super.onCreate(savedInstanceState)
        builtDark = Prefs(this).darkMode
        Design.setDark(builtDark)
        db = Db.of(this)
        prefs = Prefs(this)
        importer = Importer(this, db)
        pendingExport = savedInstanceState?.getLong("exportBook", -1L) ?: -1L
        savedInstanceState
            ?.getLong("deleteBook", -1L)
            ?.takeIf { it >= 0 }
            ?.let { pendingDelete = Db.of(this).book(it) }
        val root =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Design.PAPER)
            }
        Eink.insetForStatusBar(root)
        foot =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
            }
        foot.addView(Design.hairline(this))
        statusLine =
            Design.text(this, "", 12.5f, 400, Design.INK).apply {
                setPadding(
                    Design.dp(context, 20f),
                    Design.dp(context, 8f),
                    Design.dp(context, 20f),
                    Design.dp(context, 12f),
                )
            }
        foot.addView(statusLine)
        library = LibraryController(this, db, prefs, savedInstanceState, ::actions, ::addBooks)
        root.addView(library.root, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(foot)
        setContentView(root)
        // an import running as this shelf is built (the last one was built again for Dark App)
        // shows its line here
        ShelfImports.attach(this)
        showImportLine()

        Thread {
                importer.sweep()
                // the covers from before they were cut to their pictures: once, then the shelf
                // redraws with them
                if (importer.trimOldCovers())
                    runOnUiThread {
                        if (!isDestroyed) {
                            refresh()
                        }
                    }
            }
            .start()
        // a file opened from elsewhere (a file manager, a download); not again when the screen is
        // rebuilt (a palette
        // change, a rotation), which would add it, or open it, a second time
        if (savedInstanceState == null && intent?.action == Intent.ACTION_VIEW)
            intent.data?.let { ShelfImports.addFiles(this, listOf(it), openWhenDone = true) }
        // Files dropped into files/inbox are imported on launch, one log line each: the lab
        // scripts' way in. Only the app
        // itself and root can write there (it is the app's private storage), so it needs no switch:
        // with nothing in
        // the folder this does nothing. It used to be tied to debuggable builds, which the device
        // no longer runs.
        ShelfImports.addInbox(this)
    }

    override fun onResume() {
        super.onResume()
        // Dark App switched in Settings (or Dark picked in the reading screen's Text panel) while
        // this screen waited
        // underneath: redrawing the body alone left the header, the search field and the foot in
        // the old palette, and
        // the titles in the new ink on the old paper (white on white). The screen is built again,
        // whole.
        if (prefs.darkMode != builtDark) {
            recreate()
            return
        }
        ShelfImports.attach(this) // the shelf in front: an import's result is said here
        libbyNow()
        refresh()
        BookDetailsJob.observers.add(catalogChanged)
        library.checkProgress()
        libby?.resumed()
        // the app has just been opened (not a return from one of its own screens): what is done
        // once each time
        if (AppOpens.take(OPENED)) opened()
    }

    /**
     * The app was opened (ui/AppOpens.kt), and this is the shelf's first time in front since
     * (2026-09-24: "auto refresh on opening the app"): the folders it checks are looked through for
     * new books, quietly. (Libby asks for itself as the shelf comes to the front, while its switch
     * is on: LibbyTab.resumed.)
     */
    private fun opened() = ShelfImports.checkFolders(this)

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong("exportBook", pendingExport)
        pendingDelete?.let { outState.putLong("deleteBook", it.id) }
        library.save(outState)
    }

    @Deprecated("Activity back handling")
    override fun onBackPressed() {
        if (!library.back()) super.onBackPressed()
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean =
        library.key(event) || super.dispatchKeyEvent(event)

    /**
     * A Libby download's progress or its end, from the reader running it unseen: the shelf drawn
     * again (its line).
     */
    private val downloadSeen: () -> Unit = { runOnUiThread { if (!isDestroyed) refresh() } }

    private val catalogChanged: () -> Unit = { library.catalogChanged() }

    override fun onPause() {
        BookDetailsJob.observers.remove(catalogChanged)
        super.onPause()
    }

    override fun onDestroy() {
        library.close()
        com.bookedos.reader.plugin.libby.LibbyDownloadActivity.watchers.remove(downloadSeen)
        libbyHost?.live = false
        libby?.close()
        ShelfImports.detach(this)
        super.onDestroy()
    }

    // ------------------------------------------------------------------ Libby

    /**
     * Libby on the shelf while it is switched on (Settings, "Show Libby on the shelf") and linked:
     * made when it becomes so, let go when it no longer is (switched off, unlinked). Made, and each
     * time the shelf is in front again, it brings its shelf up to date once it is five minutes old,
     * while "Refresh when the app opens" is on.
     */
    private fun libbyNow() {
        val want = LibbyPlugin.isEnabled(this) && LibbyStore(this).linked
        if (want && libby == null) {
            val h = LibbyHost()
            libbyHost = h
            libby = LibbyTab(h, onShelf = true)
        } else if (!want && libby != null) {
            libbyHost?.live = false
            libby?.close()
            libby = null
            libbyHost = null
            libbyProgress = null
            showLine()
        }
    }

    /**
     * What Libby may ask of the shelf. Its answers redraw the shelf in place (a loan returned, a
     * hold borrowed): a partial, asked for by the shelf. A job still finishing once the shelf has
     * gone draws nothing.
     */
    private inner class LibbyHost : ReaderPlugin.Host {
        var live = true
        override val activity: Activity
            get() = this@LibraryActivity

        override fun redraw() {
            if (live) {
                refresh()
            }
        }

        override fun openBook(id: Long) = ReaderActivity.open(this@LibraryActivity, id)

        override fun status(text: String?) {
            if (live) {
                libbyProgress = text
                showLine()
            }
        }
    }

    /**
     * The line at the foot: the import running, which owns it until it has finished; else Libby's
     * progress, or what Libby last said (a job under way, a failure); gone when there is nothing.
     */
    private fun showLine() {
        val text = ShelfImports.line ?: libbyProgress ?: libby?.line
        statusLine.text = text ?: ""
        foot.visibility = if (text == null) View.GONE else View.VISIBLE
        // Libby's words ("... tap this line"): a tap asks Libby again, as its screen's Refresh does
        val libbys = ShelfImports.line == null && libbyProgress == null && text != null
        foot.setOnClickListener(if (libbys) View.OnClickListener { libby?.refreshNow() } else null)
        foot.isClickable = libbys
    }

    // ------------------------------------------------------------------ shelf

    /**
     * The shelf read again and drawn: the books, Libby's loans and holds, the collections, the
     * order in force.
     */
    private fun refresh() {
        library.refresh(libby?.current())
        showLine()
    }

    private fun detail(item: ShelfItem): String =
        ShelfList.detail(item, if (item is ShelfItem.Book) reading(item.book) else "")

    /**
     * "EPUB · 24% completed · 6 h 35 min left", from the book's own learned pace
     * (data/ReadingTime.kt).
     */
    private fun reading(b: Db.Book): String {
        val (secPerBook, n) = prefs.pace(b.id)
        val left = ReadingTime.fractionLeft(b.page, b.pageCount, b.progress)
        return ReadingTime.shelfLine(
            b.format,
            ReadingTime.percent(b.page, b.pageCount, b.progress),
            ReadingTime.secondsLeft(secPerBook, n, left),
        )
    }

    /**
     * What a tap and a long press do: a book opens, and its menu comes on a long press; a Libby
     * loan reads (Libby's own reader here, or its file), and its details (Renew, Return) come on a
     * long press; a Libby hold's details (Borrow once it has come, Cancel hold) come either way.
     */
    private fun actions(v: View, item: ShelfItem) {
        v.isClickable = true
        v.contentDescription =
            listOfNotNull(item.title, item.author.ifBlank { null }, detail(item)).joinToString(", ")
        when (item) {
            is ShelfItem.Book -> {
                v.setOnClickListener { BookOpener.open(this, item) }
                v.setOnLongClickListener {
                    bookMenu(item)
                    true
                }
            }
            is ShelfItem.LibbyLoan -> {
                v.setOnClickListener {
                    libby?.let { t ->
                        if (t.readLabel(item.loan) != null) t.read(item.loan)
                        else t.loanDetails(item.loan)
                    }
                }
                v.setOnLongClickListener {
                    libby?.loanDetails(item.loan)
                    true
                }
            }
            is ShelfItem.LibbyHold -> {
                v.setOnClickListener { libby?.holdDetails(item.hold) }
                v.setOnLongClickListener {
                    libby?.holdDetails(item.hold)
                    true
                }
            }
        }
    }

    /**
     * [b] taken off the shelf. A folder checked on opening would bring it back, so it is left there
     * from now on, known by its address at once and by its bytes once they are read
     * ([Prefs.docRemoved]). Its kept copy is moved aside first and read there, off the screen (a
     * large file takes a moment), then deleted: kept copies are named by the book's number, which a
     * book added meanwhile may be given (review of the removal).
     */
    private fun remove(b: Db.Book) {
        val keepHistory = db.readableDatabase.rawQuery(
            """SELECT 1 FROM books b LEFT JOIN reading_history h ON b.id=h.book
                WHERE b.id=? AND (b.finished=1 OR h.stars IS NOT NULL)""",
            arrayOf(b.id.toString()),
        ).use { it.moveToFirst() }
        if (!keepHistory) return finishRemoval(b)
        Thread {
            val kept = runCatching { ReadingHistory.remember(db, b.id, File(b.path)) }
            runOnUiThread {
                if (db.book(b.id)?.path != b.path) return@runOnUiThread
                if (kept.isFailure) PanelClean.toast(this, "Could not retain history for reimport.")
                finishRemoval(b)
            }
        }.start()
    }

    private fun finishRemoval(b: Db.Book) {
        prefs.docRemoved(Importer.canonical(Uri.parse(b.uri)).toString(), b.size, null)
        val kept = File(b.path)
        val aside = File(kept.parentFile, Importer.REMOVED_PREFIX + b.id + "-" + System.nanoTime())
        val moved = kept.renameTo(aside)
        importer.delete(b)
        refresh()
        Grants.release(contentResolver, Uri.parse(b.uri))
        if (moved)
            Thread {
                    Importer.printOf(aside)?.let { prefs.removedPrint(b.size, it) }
                    aside.delete()
                }
                .start()
    }

    /**
     * Off the shelf, and the original file deleted with it (2026-09-27): a file of the device by
     * its path, a document through its provider by the grant kept on it or on its folder. A book
     * that came as a download from a catalog or a plugin has no file here beyond the app's copy.
     * When the grant no longer reaches the file (a book picked before the app kept grants), the
     * reader is told to delete it in Files.
     */
    private fun delete(b: Db.Book) {
        Thread {
                val matches = importer.matchesOriginal(b)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (matches && db.book(b.id)?.uri == b.uri) deleteOriginal(b)
                    else
                        PanelClean.toast(
                            this,
                            "Original changed or unavailable. Your book and notes were kept.",
                            long = true,
                        )
                }
            }
            .start()
    }

    private fun deleteOriginal(b: Db.Book) {
        val uri = Uri.parse(b.uri)
        val gone: Boolean? =
            when (uri.scheme) {
                "file" ->
                    uri.path?.let { p ->
                        val f = File(p)
                        if (f.exists()) f.delete() else null
                    }
                // For a verified document delete through that provider, never a guessed path.
                "content" -> Grants.delete(contentResolver, uri, b.size) { false }
                else -> null
            }
        if (gone != true && (gone == null || Grants.mediaUri(uri) == null)) {
            PanelClean.toast(
                this,
                "Could not delete the original. Your library copy and notes are unchanged.",
                long = true,
            )
            return
        }
        if (gone == false) {
            // a file of Android's media store (a download) that neither a grant nor All files
            // access reaches: Android's
            // own consent, a system dialog; the book leaves the shelf once the file is gone
            // (onActivityResult)
            val media = Grants.mediaUri(uri)
            if (media != null) {
                try {
                    pendingDelete = b
                    startIntentSenderForResult(
                        android.provider.MediaStore.createDeleteRequest(
                                contentResolver,
                                listOf(media),
                            )
                            .intentSender,
                        REQ_DELETE,
                        null,
                        0,
                        0,
                        0,
                    )
                    return
                } catch (_: Exception) {
                    pendingDelete = null
                }
            }
        }
        if (gone != true) {
            PanelClean.toast(
                this,
                "Deletion was not approved. The book stays in the library.",
                long = true,
            )
            return
        }
        remove(b)
    }

    /**
     * The book whose file Android is asking the reader about (Delete with no grant and no All files
     * access).
     */
    private var pendingDelete: Db.Book? = null

    // ------------------------------------------------------------------ a book's menu

    private fun confirmRemoval(b: Db.Book, original: Boolean) {
        val target = if (original) "Delete original file?" else "Remove from library?"
        val file = Uri.parse(b.uri).lastPathSegment?.substringAfterLast('/') ?: b.title
        val scope =
            if (original) "Permanently delete $file and remove the library copy."
            else "Only the library copy will be removed. Any original file stays where it is."
        Design.dialog(this)
            .setTitle(target)
            .setMessage(
                "${b.title}\n\n$scope\n\nThis also removes local bookmarks, highlights, notes, reviews and category edits. Read status and your rating are kept for the same file. You can clear removed book history in Settings."
            )
            .setNeutralButton("Export first") { _, _ -> exportBookData(b) }
            .setNegativeButton("Keep", null)
            .setPositiveButton(if (original) "Delete file" else "Remove") { _, _ ->
                if (original) delete(b) else remove(b)
            }
            .show()
    }

    private var pendingExport = -1L

    private fun exportBookData(b: Db.Book) {
        pendingExport = b.id
        try {
            startActivityForResult(
                Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("text/markdown")
                    .putExtra(Intent.EXTRA_TITLE, "book-${b.id}-notes.md"),
                REQ_EXPORT,
            )
        } catch (_: android.content.ActivityNotFoundException) {
            pendingExport = -1L
            PanelClean.toast(this, "No file picker available. Your book was kept.")
        }
    }

    internal fun bookMarkdown(b: Db.Book): String {
        val store = com.bookedos.reader.data.LibraryMetadata(db)
        return buildString {
            append(
                ReaderActivity.notesMarkdown(b.title, b.author, db.highlights(b.id)) {
                    ReaderActivity.savedPage(b, it)
                }
            )
            append("\n\n## Bookmarks\n")
            db.bookmarks(b.id).forEach {
                appendLine("- ${it.label} (page ${ReaderActivity.savedPage(b, it.page, it.pages)})")
            }
            appendLine("\n## Categories")
            appendLine(store.chosen(b.id)?.joinToString() ?: "Automatic")
            appendLine("\n## Reviews")
            store.reviews(b.id).forEach {
                val byline =
                    listOf(it.writer.ifBlank { "Your review" }, it.source, it.date)
                        .filter(String::isNotBlank)
                        .joinToString(" · ")
                appendLine("### $byline")
                if (it.stars > 0) appendLine("${it.stars} / 5")
                if (it.spoiler) appendLine("Contains spoilers")
                appendLine(it.body)
            }
        }
    }

    private fun writeExport(id: Long, target: Uri) {
        Thread {
                val saved =
                    runCatching {
                            val text = bookMarkdown(requireNotNull(db.book(id)))
                            requireNotNull(contentResolver.openOutputStream(target, "wt"))
                                .bufferedWriter()
                                .use { it.write(text) }
                        }
                        .isSuccess
                runOnUiThread {
                    if (!isFinishing && !isDestroyed)
                        PanelClean.toast(
                            this,
                            if (saved) "Notes saved. Your book was kept."
                            else "Could not save notes. Your book was kept.",
                        )
                }
            }
            .start()
    }

    private fun bookMenu(item: ShelfItem.Book) {
        val b = item.book
        // a book a Libby loan brought: its loan's details (Renew, Return), while Libby has it
        val loan =
            if (item.source == Source.LIBBY)
                db.pluginRef(b.id)?.let { ref ->
                    libby?.current()?.loans?.firstOrNull { "${it.cardId}/${it.info.id}" == ref }
                }
            else null
        val items =
            listOfNotNull(
                if (item.loanEnded) null else "Open",
                if (loan != null) "Libby loan…" else null,
                "Collections…",
                "Rename…",
                if (b.finished) "Mark as unread" else "Mark as read",
                "Remove from library",
                if (
                    item.source == Source.LOCAL &&
                        Uri.parse(b.uri).scheme in listOf("file", "content")
                )
                    "Delete original file…"
                else null,
            )
        Design.dialog(this)
            .setTitle(b.title)
            .setItems(items.toTypedArray()) { _, i ->
                when (items[i]) {
                    "Open" -> BookOpener.open(this, item)
                    "Libby loan…" -> loan?.let { libby?.loanDetails(it) }
                    "Collections…" -> assignCollections(b)
                    "Rename…" -> rename(b)
                    "Delete original file…" -> confirmRemoval(b, true)
                    "Remove from library" -> confirmRemoval(b, false)
                    else -> changeReadStatus(b, db) { refresh() }
                }
            }
            .show()
    }

    private fun rename(b: Db.Book) {
        val v =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(
                    Design.dp(context, 20f),
                    Design.dp(context, 8f),
                    Design.dp(context, 20f),
                    0,
                )
            }
        val t =
            SteadyEdit(this).apply {
                setText(b.title)
                hint = "Title"
                setTextColor(Design.DIALOG_INK)
            }
        val a =
            SteadyEdit(this).apply {
                setText(b.author)
                hint = "Author"
                setTextColor(Design.DIALOG_INK)
            }
        v.addView(t)
        v.addView(a)
        Modal.show(
            Design.dialog(this)
                .setTitle("Rename")
                .setView(v)
                .setPositiveButton("Save") { _, _ ->
                    db.rename(
                        b.id,
                        t.text.toString().trim().ifBlank { b.title },
                        a.text.toString().trim(),
                    )
                    BookDetailsJob.schedule(this)
                    refresh()
                }
                .setNegativeButton("Cancel", null),
            t,
        )
    }

    private fun assignCollections(b: Db.Book) {
        val cols = db.collections()
        if (cols.isEmpty()) {
            newCollection { assignCollections(b) }
            return
        }
        val inside = db.collectionsOf(b.id)
        val checked = BooleanArray(cols.size) { cols[it].id in inside }
        Design.dialog(this)
            .setTitle("Collections")
            .setMultiChoiceItems(cols.map { it.name }.toTypedArray(), checked) { _, i, on ->
                db.setInCollection(cols[i].id, b.id, on)
            }
            .setPositiveButton("Done") { _, _ -> refresh() }
            .setNeutralButton("New collection") { _, _ -> newCollection { assignCollections(b) } }
            .show()
    }

    private fun newCollection(then: (() -> Unit)? = null) {
        val input =
            SteadyEdit(this).apply {
                hint = "Collection name"
                setTextColor(Design.DIALOG_INK)
                setPadding(
                    Design.dp(context, 16f),
                    Design.dp(context, 16f),
                    Design.dp(context, 16f),
                    Design.dp(context, 16f),
                )
            }
        Design.dialog(this)
            .setTitle("New collection")
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val n = input.text.toString().trim()
                if (n.isNotEmpty()) {
                    db.addCollection(n)
                    refresh()
                    then?.invoke()
                }
            }
            .setNegativeButton("Cancel", null)
            .let { Modal.show(it, input) }
    }

    /**
     * Add books: its own screen, with Local, Libby and Web Catalog (2026-09-24). Local's files come
     * back here.
     */
    private fun addBooks() {
        startActivityForResult(Intent(this, AddBooksActivity::class.java), REQ_ADD)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_EXPORT) {
            val id = pendingExport
            pendingExport = -1L
            if (id >= 0 && resultCode == RESULT_OK) data?.data?.let { writeExport(id, it) }
            return
        }
        if (requestCode == REQ_DELETE) {
            val b = pendingDelete ?: return
            pendingDelete = null
            if (resultCode == RESULT_OK) remove(b)
            else
                PanelClean.toast(
                    this,
                    "${b.title} stays on the shelf: its file was not deleted.",
                    long = true,
                )
            return
        }
        if (requestCode != REQ_ADD || resultCode != RESULT_OK || data == null) return
        when (data.getStringExtra(AddBooksActivity.EXTRA_KIND)) {
            AddBooksActivity.FILES -> {
                val uris = ArrayList<Uri>()
                data.clipData?.let { c ->
                    for (i in 0 until c.itemCount) uris.add(c.getItemAt(i).uri)
                } ?: data.data?.let { uris.add(it) }
                ShelfImports.addFiles(this, uris, openWhenDone = false)
            }
            AddBooksActivity.FOLDER ->
                data.data?.let { tree ->
                    Grants.keep(contentResolver, tree)
                    // looked through again each time the app opens, or no longer, as its question's
                    // switch was left
                    if (data.getBooleanExtra(AddBooksActivity.EXTRA_CHECK, false))
                        prefs.checkFolder(
                            tree.toString(),
                            data.getStringExtra(AddBooksActivity.EXTRA_NAME) ?: "",
                        )
                    else prefs.uncheckFolder(tree.toString())
                    ShelfImports.addFolder(this, tree)
                }
        }
    }

    /** The running import's progress line, if one runs: it owns the line until it has finished. */
    internal fun showImportLine() = showLine()

    /**
     * An import has ended: its line goes, and the shelf is read again with the books it brought.
     */
    internal fun importEnded() {
        refresh()
    }

    companion object {
        /**
         * A loan's download as the shelf says it: 100 kept, 0..99 while a download runs now, else
         * -1 (nothing). One asked for and not running (no connection, or stopped) says nothing: it
         * carries on at the next opening with Wi-Fi, and "Downloading" with nothing running stayed
         * on the shelf for good (2026-10-31).
         */
        fun offlineState(kept: LibbyStore.Offline?, running: Int?): Int =
            when {
                kept == null || !kept.wanted -> -1
                kept.stored -> 100
                running != null -> running.coerceIn(0, 99)
                else -> -1
            }

        private const val REQ_ADD = 3
        private const val REQ_DELETE = 4
        private const val REQ_EXPORT = 5
        /** [AppOpens.take]'s key for what the shelf does once each time the app is opened. */
        private const val OPENED = "shelf"
    }
}

/**
 * The shelf's imports, kept for the app rather than by one shelf. Dark App switched while one ran
 * builds the shelf again, and the import went with the old one: the new shelf had no progress line,
 * was not drawn again when the books came in, and let a second import start alongside the first;
 * the imports waiting their turn were dropped without a word, though a toast had said they came
 * next. Every shelf alive is now a view of this: each shows the running import's line and is drawn
 * again when it ends, the one last in front says how it went (and opens a book opened from another
 * app), and the next import waiting starts, whichever shelf asked for it. Leaving the last shelf
 * with Back stops a folder's scan at its next file, as before, and the imports still waiting are
 * dropped with a toast that says which.
 *
 * Main thread only. An import's own thread reads its [Job.stopped] and posts back what it did.
 */
internal object ShelfImports {

    /**
     * One import: how many files or folders it adds (for the toast when it is dropped), and how it
     * runs. [quiet]: the folders' check as the app opens, which says nothing unless it adds a book,
     * and gives way to an import asked for.
     */
    private class Job(
        val files: Int,
        val folders: Int,
        val inbox: Boolean = false,
        val quiet: Boolean = false,
        val run: (Job) -> Unit,
    ) {
        /** The last shelf was left with Back: a folder's scan stops at its next file. */
        @Volatile var stopped = false
    }

    /**
     * The Application this belongs to: a new one (each Robolectric test has its own) starts afresh.
     */
    private var app: android.app.Application? = null
    private var current: Job? = null
    /** Imports picked while one runs, in order: each starts when the one before has ended. */
    private val waiting = ArrayDeque<Job>()
    /** The shelves alive now, the one last in front at the end. */
    private val shelves = ArrayList<LibraryActivity>()
    /**
     * The shelf last in front, kept until the import ends: a toast (it needs no window) when no
     * shelf is left.
     */
    private var lastShelf: LibraryActivity? = null

    /** An import is running. */
    val running: Boolean
        get() = current != null

    /**
     * How a folder's check brings one new document in: the importer's own, which reads it with the
     * engine. The tests put a stand-in here, the real engine needing a device's files and fonts.
     */
    internal var importOne: (Importer, Uri) -> Importer.Result = { i, u -> i.importUri(u) }
    /** Its progress line, while it runs. */
    var line: String? = null
        private set

    /**
     * [s] is built, or in front again: it shows the import running, and is the one told how it
     * went.
     */
    fun attach(s: LibraryActivity) {
        own(s)
        shelves.remove(s)
        shelves.add(s)
        lastShelf = s
    }

    /**
     * [s] is gone. Built again (Dark App), nothing stops: its successor attaches. Left with Back,
     * and no other shelf alive (one opened from a file manager lives in that app's task): a
     * folder's scan stops, and what waits is dropped.
     */
    fun detach(s: LibraryActivity) {
        shelves.remove(s)
        if (current == null && lastShelf === s)
            lastShelf = null // nothing to say, so nothing to keep it for
        if (!s.isFinishing || shelves.isNotEmpty() || s.application !== app) return
        current?.stopped = true
        if (waiting.isEmpty()) return
        val files = waiting.sumOf { it.files }
        val folders = waiting.sumOf { it.folders }
        waiting.clear()
        val what =
            listOfNotNull(
                    if (files > 0) "$files file${if (files == 1) "" else "s"}" else null,
                    if (folders > 0) "$folders folder${if (folders == 1) "" else "s"}" else null,
                )
                .joinToString(" and ")
        PanelClean.toast(
            s,
            "$what waiting ${if (files + folders == 1) "its turn was" else "their turn were"} not added.",
            long = true,
        )
    }

    /**
     * Documents from the picker, or one opened from another app; [openWhenDone]: that book is
     * opened once it is in.
     */
    fun addFiles(s: LibraryActivity, uris: List<Uri>, openWhenDone: Boolean) {
        if (uris.isEmpty()) return
        val ctx = s.applicationContext
        // picked again after being taken off the shelf: a folder's check may bring it in again too
        Prefs(ctx).docsBack(uris.map { Importer.canonical(it).toString() })
        queue(
            s,
            if (uris.size == 1) "This file comes next." else "These ${uris.size} files come next.",
            Job(uris.size, 0) { job ->
                val importer = Importer(ctx, Db.of(ctx))
                show(job, "Adding ${uris.size} file${if (uris.size == 1) "" else "s"}…")
                Thread {
                        val addedIds = ArrayList<Long>()
                        var duplicates = 0
                        var lastId = -1L
                        val problems = ArrayList<String>()
                        for ((i, u) in uris.withIndex()) {
                            show(job, "Adding ${i + 1} of ${uris.size}…")
                            when (val r = importer.importUri(u)) {
                                is Importer.Result.Added -> {
                                    addedIds.add(r.id)
                                    lastId = r.id
                                }
                                is Importer.Result.Exists -> {
                                    duplicates++
                                    lastId = r.id
                                }
                                is Importer.Result.Skipped -> problems.add("${r.name}: ${r.why}")
                                is Importer.Result.Failed -> problems.add("${r.name}: ${r.why}")
                            }
                        }
                        ended(
                            job,
                            addedIds.size,
                            problems,
                            if (openWhenDone && problems.isEmpty()) lastId else -1L,
                            addedIds,
                            duplicates,
                            if (uris.size == 1) lastId else -1L,
                        )
                    }
                    .start()
            },
        )
    }

    /** Every document under a folder the user picked, and its folders. */
    fun addFolder(s: LibraryActivity, tree: Uri) {
        val ctx = s.applicationContext
        queue(
            s,
            "This folder comes next.",
            Job(0, 1) { job ->
                val importer = Importer(ctx, Db.of(ctx))
                show(job, "Scanning folder…")
                Thread {
                        val ids = ArrayList<Long>()
                        var duplicates = 0
                        var skipped = 0
                        var seen = 0
                        val problems = ArrayList<String>()
                        val met = ArrayList<String>()
                        val prefs = Prefs(ctx)
                        importer.scanTree(
                            tree,
                            { doc, r ->
                                seen++
                                met.add(doc.address)
                                when (r) {
                                    is Importer.Result.Added -> ids.add(r.id)
                                    is Importer.Result.Skipped -> skipped++
                                    is Importer.Result.Failed -> problems.add("${r.name}: ${r.why}")
                                    // a copy of a shelf book under this address: its checks pass
                                    // over it, as their own finds (review, D2)
                                    is Importer.Result.Exists -> {
                                        duplicates++
                                        if (!importer.has(doc.uri)) prefs.copyKnown(doc.key)
                                    }
                                }
                                show(job, "Scanning… $seen found, ${ids.size} added")
                            },
                            { job.stopped },
                        )
                        // the folder asked for whole: a book in it taken off the shelf before is
                        // back, and its checks may add it again
                        prefs.docsBack(met)
                        ended(
                            job,
                            ids.size,
                            problems,
                            addedIds = ids,
                            duplicates = duplicates,
                            skipped = skipped,
                        )
                    }
                    .start()
            },
        )
    }

    /**
     * The folders checked each time the app opens ([Prefs.checkedFolders], 2026-09-24: "auto
     * refresh on opening the app"), looked through for books not on the shelf yet. Quietly: a book
     * already on the shelf is passed over without reading it ([Importer.has]), and so is one taken
     * off the shelf ([Prefs.removedDocs]) or found before to be a copy of one on it
     * ([Prefs.knownCopies]); a folder that cannot be read now (its card out) is passed over too. No
     * progress line until a new book is being added, and a word only when one was ("Added 2 new
     * books from your folders"); a file that could not be added is logged, not said each time the
     * app opens. Not while an import runs or waits, which covers the shelf anyway; an import asked
     * for meanwhile does not wait behind it: the check stops at its next file.
     */
    fun checkFolders(s: LibraryActivity) {
        own(s)
        val prefs = Prefs(s)
        // only the folders this reader may read: a grant is not restored with a backup of the
        // settings (review, D6)
        val granted =
            s.contentResolver.persistedUriPermissions
                .filter { it.isReadPermission }
                .mapTo(HashSet()) { it.uri.toString() }
        val folders = prefs.checkedFolders.filter { it.uri in granted }
        if (folders.isEmpty()) return
        // an import running as the app opens (a file opened from a file manager): the check follows
        // it (review, L3)
        if (current != null || waiting.isNotEmpty()) {
            checkOwed = true
            return
        }
        val ctx = s.applicationContext
        val job =
            Job(0, folders.size, quiet = true) { job ->
                val importer = Importer(ctx, Db.of(ctx))
                Thread {
                        // a document still being added when the app last died (the engine crashed
                        // on it): failed, not opened again
                        prefs.tryingDoc?.let {
                            prefs.docFailed(it)
                            prefs.tryingDoc = null
                        }
                        var added = 0
                        for (f in folders) {
                            if (job.stopped) break
                            importer.walkTree(
                                Uri.parse(f.uri),
                                { doc -> if (addNew(job, importer, prefs, doc)) added++ },
                                { job.stopped },
                            )
                        }
                        ended(job, added, emptyList())
                    }
                    .start()
            }
        current = job
        job.run(job)
    }

    /**
     * One document of a checked folder, on the check's thread: added if it is new, true then. What
     * is known is asked at the moment, not once as the check starts: a book taken off the shelf
     * while it runs stays off (review, D3).
     */
    private fun addNew(job: Job, importer: Importer, prefs: Prefs, doc: Importer.Found): Boolean {
        val key = doc.key
        if (
            prefs.isRemoved(doc.address, doc.size) ||
                key in prefs.knownCopies ||
                key in prefs.failedDocs ||
                importer.has(doc.uri)
        )
            return false
        // a removed book's very size: read for its print, and left where it is if it is that book
        // under another address
        if (prefs.removedSize(doc.size))
            importer.print(doc.uri)?.let {
                if (prefs.isRemovedPrint(doc.size, it)) {
                    prefs.docRemoved(doc.address, doc.size, null)
                    return false
                }
            }
        show(job, "Adding new books from your folders…")
        prefs.tryingDoc = key
        val r = importOne(importer, doc.uri)
        prefs.tryingDoc = null
        return when (r) {
            is Importer.Result.Added -> true
            // the same bytes as a book on the shelf, under another address: not read again next
            // time
            is Importer.Result.Exists -> {
                prefs.copyKnown(key)
                false
            }
            // not tried again each time the app opens, until the file changes or is picked by hand
            // (review, D1)
            is Importer.Result.Skipped -> {
                android.util.Log.i("Reader", "folder check: ${r.name}: ${r.why}")
                prefs.docFailed(key)
                false
            }
            is Importer.Result.Failed -> {
                android.util.Log.w("Reader", "folder check: ${r.name}: ${r.why}")
                prefs.docFailed(key)
                false
            }
        }
    }

    /**
     * The app was opened while an import ran: the folders' check runs once it, and any waiting,
     * have ended.
     */
    private var checkOwed = false

    /**
     * Files dropped into files/inbox (as root, or adb run-as on a debuggable build), one log line
     * each. Not a second time while it is at it or waiting: every shelf built asks.
     */
    fun addInbox(s: LibraryActivity) {
        own(s)
        val inbox = java.io.File(s.filesDir, "inbox")
        val files = inbox.listFiles()?.sortedBy { it.name } ?: return
        if (files.isEmpty() || current?.inbox == true || waiting.any { it.inbox }) return
        val ctx = s.applicationContext
        queue(
            s,
            "The inbox comes next.",
            Job(files.size, 0, inbox = true) { job ->
                val importer = Importer(ctx, Db.of(ctx))
                show(job, "Adding ${files.size} from inbox…")
                Thread {
                        var added = 0
                        val problems = ArrayList<String>()
                        for (f in files) {
                            android.util.Log.i(
                                "Reader",
                                "inbox import start ${f.name} ${f.length()} B",
                            )
                            val t0 = android.os.SystemClock.elapsedRealtime()
                            val r = importer.importFile(f)
                            android.util.Log.i(
                                "Reader",
                                "inbox import ${f.name}: ${r.javaClass.simpleName} in ${android.os.SystemClock.elapsedRealtime() - t0} ms",
                            )
                            when (r) {
                                is Importer.Result.Added -> added++
                                is Importer.Result.Exists -> {}
                                is Importer.Result.Skipped -> problems.add("${r.name}: ${r.why}")
                                is Importer.Result.Failed -> problems.add("${r.name}: ${r.why}")
                            }
                            f.delete()
                        }
                        ended(job, added, problems)
                    }
                    .start()
            },
        )
    }

    /**
     * [job] now, or after the imports before it, which [s] says (they used to be dropped without a
     * word). Behind the folders' quiet check it waits without a word, and the check stops at its
     * next file.
     */
    private fun queue(s: LibraryActivity, next: String, job: Job) {
        own(s)
        val now = current
        if (now != null && now.quiet) {
            now.stopped = true
            waiting.addLast(job)
            return
        }
        if (now != null) {
            waiting.addLast(job)
            PanelClean.toast(s, "Still adding the last books. $next")
            return
        }
        current = job
        job.run(job)
    }

    /** [job]'s progress line on every shelf, from any thread. */
    private fun show(job: Job, text: String) = onMain {
        if (current !== job) return@onMain
        line = text
        for (s in shelves) s.showImportLine()
    }

    /**
     * [job] has ended, from its thread: every shelf is drawn again with the books it brought, the
     * one last in front says how it went (a dialog) and opens [openId] if one was asked for, and
     * the next import waiting starts. A shelf closed while it ran (Back during "Adding 1 file…")
     * draws nothing and opens nothing; what could not be added is said in a toast, which needs no
     * window (a dialog on it crashed the app).
     */
    private fun ended(
        job: Job,
        added: Int,
        problems: List<String>,
        openId: Long = -1L,
        addedIds: List<Long>? = null,
        duplicates: Int = 0,
        single: Long = -1L,
        skipped: Int = 0,
    ) = onMain {
        if (current !== job) return@onMain
        val hadLine = line != null
        current = null
        line = null
        val alive = shelves.filter { !it.isFinishing && !it.isDestroyed }
        val front = alive.lastOrNull()
        if (!job.quiet) {
            alive.forEach { it.importEnded() }
            if (front != null && openId < 0 && addedIds != null) {
                val summary =
                    "Added $added   ·   Already here $duplicates   ·   Failed ${problems.size}" +
                        if (skipped > 0) "   ·   Skipped $skipped" else ""
                val dialog =
                    Design.dialog(front)
                        .setTitle("Import complete")
                        .setMessage((listOf(summary) + problems.take(6)).joinToString("\n\n"))
                        .setNegativeButton("Done", null)
                val id = single.takeIf { it > 0 } ?: addedIds.singleOrNull()
                if (id != null)
                    dialog.setPositiveButton("Open") { _, _ -> BookOpener.open(front, id) }
                if (added > 0)
                    dialog.setNeutralButton("Show added") { _, _ ->
                        front.library.showAdded(addedIds)
                    }
                dialog.show()
            } else (front ?: lastShelf)?.let { report(it, added, problems) }
        } else if (added > 0) {
            // the folders' check: said on the shelf in front, if it is (a book being read is not
            // interrupted)
            alive.forEach { it.importEnded() }
            alive
                .lastOrNull { com.bookedos.reader.epd.InFront.resumed(it) }
                ?.let {
                    PanelClean.toast(
                        it,
                        "Added $added new book${if (added == 1) "" else "s"} from your folders",
                    )
                }
        } else if (hadLine)
            alive.forEach {
                it.showImportLine()
            } // its line goes; nothing else on the shelf changed
        if (front != null && openId >= 0) BookOpener.open(front, openId)
        waiting.removeFirstOrNull()?.let {
            current = it
            it.run(it)
        }
        if (current == null && checkOwed) {
            checkOwed = false
            front?.let { checkFolders(it) }
        }
        if (current == null && shelves.isEmpty()) lastShelf = null
    }

    /**
     * A book another screen added and can no longer say so itself (a Libby download that finished
     * after the Libby screen was left with Back): every shelf alive draws it, the one in front says
     * [text]; with none in front, a plain toast. From any thread.
     */
    fun landed(ctx: android.content.Context, text: String) = onMain {
        val alive = shelves.filter { !it.isFinishing && !it.isDestroyed }
        alive.forEach { it.importEnded() }
        val front = alive.lastOrNull { com.bookedos.reader.epd.InFront.resumed(it) }
        if (front != null) PanelClean.toast(front, text)
        else
            android.widget.Toast.makeText(
                    ctx.applicationContext,
                    text,
                    android.widget.Toast.LENGTH_LONG,
                )
                .show()
    }

    private fun report(a: Activity, added: Int, problems: List<String>) {
        if (problems.isEmpty()) {
            PanelClean.toast(a, if (added == 0) "Nothing new to add" else "Added $added")
            return
        }
        // no window to show a dialog on once the screen is closing: the counts, in a toast
        if (a.isFinishing || a.isDestroyed) {
            val n = "${problems.size} file${if (problems.size == 1) "" else "s"}"
            PanelClean.toast(
                a,
                if (added > 0) "Added $added. $n could not be added." else "Could not add $n.",
                long = true,
            )
            return
        }
        Design.dialog(a)
            .setTitle(
                if (added > 0) "Added $added. ${problems.size} could not be added"
                else "Could not add"
            )
            .setMessage(problems.take(12).joinToString("\n\n"))
            .setPositiveButton("OK", null)
            .show()
    }

    /**
     * Everything here is for [s]'s Application; another one (a new test's) starts with nothing
     * running.
     */
    private fun own(s: Activity) {
        val a = s.application
        if (a === app) return
        current?.stopped = true
        app = a
        current = null
        waiting.clear()
        shelves.clear()
        lastShelf = null
        line = null
        checkOwed = false
    }

    private fun onMain(r: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) r()
        else android.os.Handler(android.os.Looper.getMainLooper()).post(r)
    }
}

/** A frame two wide by three tall: whatever width it is given, its height is half as much again. */
class BookShape(ctx: android.content.Context) : FrameLayout(ctx) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        super.onMeasure(
            widthMeasureSpec,
            MeasureSpec.makeMeasureSpec(w * 3 / 2, MeasureSpec.EXACTLY),
        )
    }
}

internal fun Activity.changeReadStatus(b: Db.Book, db: Db, changed: () -> Unit) {
    fun save(read: Boolean) {
        db.saveFinished(b.id, read)
        b.finished = read
        changed()
    }
    if (!b.finished) save(true)
    else Design.dialog(this).setTitle("Mark as unread?")
        .setMessage("Remove the Read mark from this book? Both readers will keep their saved places.")
        .setNegativeButton("Cancel", null)
        .setPositiveButton("Mark as unread") { _, _ -> save(false) }.show()
}
