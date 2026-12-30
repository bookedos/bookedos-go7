// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.inknotes.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import com.bookedos.inknotes.data.Library
import com.bookedos.inknotes.data.Page
import com.bookedos.inknotes.data.PageExport
import com.bookedos.inknotes.data.PageIndex
import com.bookedos.inknotes.data.Template
import com.bookedos.inknotes.data.label
import com.bookedos.inknotes.epd.DeviceBackend
import com.bookedos.inknotes.epd.EpdBridgeBackend
import com.bookedos.inknotes.epd.Metrics
import com.bookedos.inknotes.epd.PlainBackend
import com.bookedos.inknotes.epd.UpdateQuality
import com.bookedos.inknotes.ink.Tool
import com.bookedos.inknotes.ink.label
import com.bookedos.inknotes.recognize.ModelState
import com.bookedos.inknotes.recognize.Recognizer
import com.bookedos.inknotes.recognize.asText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The writing screen.
 *
 * Everything expensive happens off the path between the pen and the panel: saving is an append
 * that already happened by the time the stroke is drawn, recognition runs on a background thread
 * and only when asked, and nothing here rebuilds the page on a pen event.
 */
class NoteActivity : Activity(), ConvertSheet.Host {

    private lateinit var library: Library
    override lateinit var notebook: Library.Notebook
    private lateinit var canvas: NoteCanvasView
    private lateinit var backend: DeviceBackend
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override var pageIndex = 0
    private var page: Page? = null
    private var recognizer: Recognizer? = null

    // v2 chrome: a 56 dp header over a 54 dp rail, and nothing else above the paper.
    private lateinit var titleLabel: android.widget.TextView
    private lateinit var pausedPill: LinearLayout
    private lateinit var drawRail: LinearLayout
    private lateinit var selectRail: LinearLayout
    private lateinit var selectCount: android.widget.TextView
    private lateinit var btnPen: Design.IconButton
    private lateinit var btnEraser: Design.IconButton
    private lateinit var btnSelect: Design.IconButton
    private lateinit var btnText: Design.IconButton
    private lateinit var btnMarker: Design.IconButton
    private lateinit var btnBrush: Design.IconButton
    private lateinit var btnZoom: Design.IconButton
    private lateinit var nibRule: View
    /** Which brush the pen button means. Remembered across notes. */
    private val brush: Tool get() = Tool.entries.getOrElse(prefs.brush) { Tool.PEN }.let { if (it in com.bookedos.inknotes.ink.BRUSHES) it else Tool.PEN }
    private lateinit var btnUndo: Design.IconButton
    private lateinit var btnRedo: Design.IconButton
    private val nibButtons = ArrayList<Design.NibButton>()
    private lateinit var sheetHost: android.widget.FrameLayout
    private val convertSheet by lazy { ConvertSheet(this, this) }
    private val prefs by lazy { com.bookedos.inknotes.data.Prefs(this) }
    private var openSheet: View? = null
    private var shareScope = 0
    private var shareFormat = 0
    private var shareTextLayer = true

    /** The app's real nib sizes. The dot beside each is the design's, so the rail keeps its rhythm. */
    private val widths = floatArrayOf(2f, 3f, 5f, 8f)
    private val nibDots = floatArrayOf(4f, 7f, 10f, 14f)
    private var widthIndex = 1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        library = Library(this)
        val id = intent.getStringExtra(EXTRA_NOTEBOOK)
        val nb = id?.let { library.byId(it) }
        if (nb == null) { finish(); return }
        notebook = nb
        pageIndex = savedInstanceState?.getInt(STATE_PAGE)
            ?: notebook.pages.indexOf(intent.getIntExtra(EXTRA_PAGE, -1)).takeIf { it >= 0 }
            ?: 0

        // The fast path if the daemon is there, ordinary Android drawing if it is not. Nothing
        // above this line is allowed to assume which one it got.
        backend = EpdBridgeBackend(this).let { if (it.fastPathAvailable) it else PlainBackend() }

        setContentView(buildUi())
        openPage(notebook.pages.getOrElse(pageIndex) { 1 })
        library.touch(notebook)

        // arriving from the Pages screen's "Convert all"
        if (intent.getBooleanExtra(EXTRA_CONVERT_ALL, false)) {
            canvas.postDelayed({ convertSheet.open(ConvertSheet.Scope.ALL) }, 600)
        }

        // arriving from a search result: show where the match is
        val hl = intent.getFloatArrayExtra(EXTRA_HIGHLIGHT)
        if (hl != null && hl.size == 4) {
            canvas.post { canvas.highlight(android.graphics.RectF(hl[0], hl[1], hl[2], hl[3])) }
        }
    }

    // ------------------------------------------------------------------ layout

    private fun buildUi(): ViewGroup {
        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Design.PAPER)   /* under the status bar too: white there on dark notes was a strip over the header */
        }

        // ---------------------------------------------------------------- header, 56 dp
        // Back, the notebook's name, what the ink is doing, share, more. The status is the only
        // thing here that is not a control, and it is the one thing worth a glance mid-stroke.
        val header = Design.bar(this, Design.HEADER_DP, Design.CHROME, 2f, 6f)
        header.addView(Design.IconButton(this, Design.Icon.BACK, 22f, Design.TAP_DP, Design.TAP_DP)
            .apply { setOnClickListener { finish() } })

        titleLabel = Design.text(this, notebook.name, 17f, 500)
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, Design.dp(this@NoteActivity, Design.TAP_DP), 1f)
            addView(titleLabel.apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            addView(android.widget.ImageView(this@NoteActivity).apply {
                setImageDrawable(Design.IconDrawable(Design.Icon.CHEVRON_DOWN,
                    Design.dp(this@NoteActivity, 17f), Design.INK))
                layoutParams = LinearLayout.LayoutParams(
                    Design.dp(this@NoteActivity, 17f), Design.dp(this@NoteActivity, 17f)
                ).apply { leftMargin = Design.dp(this@NoteActivity, 5f) }
            })
            // the title with its chevron opens the Pages screen, as the design has it
            setOnClickListener { notebook.pages.getOrNull(pageIndex)?.let { PagesActivity.open(this@NoteActivity, notebook.id, it) } }
        }
        header.addView(titleRow)

        // no "Auto saved" label: notes always save, and the words only took room (2026-10-17)
        pausedPill = Design.pausedPill(this).apply { visibility = android.view.View.GONE }
        header.addView(pausedPill)

        header.addView(Design.IconButton(this, Design.Icon.SHARE, 21f, Design.TAP_DP, Design.TAP_DP)
            .apply { setOnClickListener { openShareSheet() } })
        header.addView(Design.IconButton(this, Design.Icon.MORE, 22f, Design.TAP_DP, Design.TAP_DP)
            .apply { setOnClickListener { showMore() } })

        // ---------------------------------------------------------------- draw rail, 54 dp
        drawRail = Design.bar(this, Design.RAIL_DP, Design.CHROME, 8f, 8f)
        // the rail's buttons say what they are to a screen reader (and to a UI dump), as the nib and brush buttons do
        btnPen = Design.IconButton(this, Design.Icon.PEN).apply {
            contentDescription = "Pen"
            setOnClickListener { setMode(NoteCanvasView.Mode.WRITE, brush) }
        }
        // the brush drop-down: a chevron beside the nibs, opening a sheet that draws each brush
        btnBrush = Design.IconButton(this, Design.Icon.CHEVRON_DOWN, 16f, 30f, Design.TOOL_H_DP).apply {
            contentDescription = "Brushes"
            setOnClickListener { openBrushSheet() }
        }
        val btnMarker = Design.IconButton(this, Design.Icon.MARKER).apply {
            contentDescription = "Highlighter"
            setOnClickListener { setMode(NoteCanvasView.Mode.WRITE, Tool.HIGHLIGHTER) }
        }
        this.btnMarker = btnMarker
        btnEraser = Design.IconButton(this, Design.Icon.ERASER).apply {
            contentDescription = "Eraser"
            setOnClickListener { setMode(NoteCanvasView.Mode.ERASE) }
        }
        btnSelect = Design.IconButton(this, Design.Icon.LASSO).apply {
            contentDescription = "Lasso"
            setOnClickListener { setMode(NoteCanvasView.Mode.LASSO) }
        }
        val btnText = Design.IconButton(this, Design.Icon.TEXT).apply {
            contentDescription = "Text"
            setOnClickListener { setMode(NoteCanvasView.Mode.TEXT) }
        }
        this.btnText = btnText
        nibButtons.clear()
        for (i in widths.indices) nibButtons.add(Design.NibButton(this, i, nibDots[i]).apply { setOnClickListener { setWidth(i) } })
        // the zoom toggle: fingers only move the page while this is lit
        btnZoom = Design.IconButton(this, Design.Icon.ZOOM).apply {
            contentDescription = "Zoom"
            setSelectedState(prefs.pinchZoom)
            setOnClickListener {
                prefs.pinchZoom = !prefs.pinchZoom
                setSelectedState(prefs.pinchZoom)
                canvas.pinchEnabled = prefs.pinchZoom
            }
        }
        btnUndo = Design.IconButton(this, Design.Icon.UNDO).apply {
            setOnClickListener { canvas.undo(); refreshButtons() }
        }
        btnRedo = Design.IconButton(this, Design.Icon.REDO).apply {
            setOnClickListener { canvas.redo(); refreshButtons() }
        }
        val tools = listOf<View>(btnPen, btnMarker, btnEraser, btnSelect, btnText)
        nibRule = Design.vrule(this)
        // the brush drop-down sits with the nibs: they are the same question, what the pen lays down
        val order: List<View> = tools + listOf(nibRule) + nibButtons + listOf(btnBrush, Design.spacer(this), btnZoom, btnUndo, btnRedo)   /* the left-hand mirror option was removed (2026-09-21) */
        for (v in order) drawRail.addView(v)

        // ---------------------------------------------------------------- select rail, 54 dp
        // The same strip, inverted in place rather than a bar that appears underneath. Inverting
        // costs one update and cannot push the paper down, which a fourth row would.
        selectRail = Design.bar(this, Design.RAIL_DP, Design.INK, 14f, 6f)
            .apply { visibility = android.view.View.GONE }
        selectCount = Design.text(this, "", 13f, 500, Design.PAPER)
        selectRail.addView(selectCount)
        selectRail.addView(Design.spacer(this))
        selectRail.addView(convertPill())
        for ((icon, act) in listOf(
            Design.Icon.COPY to { copySelection() },
            Design.Icon.MOVE to { toast("Drag the selection to move it.") },
            Design.Icon.MOVE_DOWN to { toast("Send behind is not built yet.") },
            Design.Icon.DELETE to { canvas.deleteSelection() }
        )) {
            selectRail.addView(Design.IconButton(this, icon).apply {
                setOnDark(); setOnClickListener { act() }
            })
        }

        canvas = NoteCanvasView(this).apply {
            backend = this@NoteActivity.backend
            penWidth = widths[widthIndex]
            tool = Tool.PEN
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
            onPageChanged = { refreshButtons() }
            onTextTap = { id, x, y -> openTextEditor(id, x, y) }
            onSelectionChanged = { n ->
                showSelectRail(n)
                if (n > 0) selectionCount = n
            }
        }

        Eink.insetForStatusBar(rootLayout)
        rootLayout.addView(header)
        rootLayout.addView(Design.hairline(this))
        rootLayout.addView(drawRail)
        rootLayout.addView(selectRail)
        textRail = buildTextRail()
        rootLayout.addView(textRail)
        rootLayout.addView(Design.hairline(this))
        rootLayout.addView(canvas)
        widthIndex = prefs.defaultWidthIndex
        com.bookedos.inknotes.ink.StrokeRenderer.pressureEnabled = prefs.pressure
        canvas.fingerDraws = prefs.drawWithFinger
        canvas.pinchEnabled = prefs.pinchZoom
        setMode(NoteCanvasView.Mode.WRITE, brush)
        setWidth(widthIndex)
        sheetHost = android.widget.FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            addView(rootLayout)
        }
        return sheetHost
    }

    private fun refreshButtons() {
        val p = page
        btnUndo.setAvailable(p?.canUndo == true)
        btnRedo.setAvailable(p?.canRedo == true)
        // setText always invalidates and relayouts, even for the same string: a header frame per pen-up
        if (::titleLabel.isInitialized && titleLabel.text.toString() != notebook.name) titleLabel.text = notebook.name
    }

    /**
     * "Saved" or "Ink paused".
     *
     * Paused is not cosmetic. Every sheet covers the writing rectangle, and when one opens the app
     * withdraws its pad_rect so the daemon stops painting raw pen straight to the panel. Without
     * that the daemon would keep inking underneath a sheet the user is reading.
     */
    private fun setInkPaused(paused: Boolean, cleanOnResume: Boolean = true) {
        if (!::pausedPill.isInitialized) return
        pausedPill.visibility = if (paused) View.VISIBLE else View.GONE
        canvas.setFastPathEnabled(!paused, cleanOnResume)
    }

    /**
     * Put a sheet up, and stop the ink while it is there.
     *
     * The order matters. The daemon paints straight from the digitizer and has no idea a view was
     * added on top, so the claim has to be withdrawn before the sheet is visible, not after.
     */
    fun showSheet(sheet: View) {
        if (editor != null) commitEditor()
        closeSheet()
        setInkPaused(true)
        openSheet = sheet
        sheetHost.addView(sheet)
    }

    /** A card (a dialog, not a sheet) is up or gone: the daemon inks from the digitizer and has to be told. */
    override fun modalUp(up: Boolean) {
        if (up && editor != null) commitEditor()
        // Going down, the one clean is the late one: the card's window has to be off the screen
        // before the flash, or the flash paints the card and its removal is left to a partial.
        setInkPaused(up, cleanOnResume = false)
        if (!up) { val at = System.currentTimeMillis(); canvas.postDelayed({ if (canvas.lastDownAt < at) canvas.requestFullUpdate(UpdateQuality.CLEAN) }, 300) }
    }

    fun closeSheet() {
        val had = openSheet != null
        openSheet?.let {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(it.windowToken, 0)
            sheetHost.removeView(it)
        }
        openSheet = null
        // a sheet that was up gets the whole-screen clean below; the ink's own re-claim clean (the page only) would take
        // the 800 ms slot first and the whole-screen one would be dropped (traced 2026-10-17: 0,286 down only)
        setInkPaused(false, cleanOnResume = !had)
        /* 2026-09-21 (the brush drop-down left the page grainy with residue): every sheet (brush, convert,
           share) closes with one whole-screen clean pass, 300 ms on, once the frame without it has landed. The
           re-claim's own clean shares the 800 ms dedupe, so it is still one flash. */
        /* 2026-10-17 (the brush options stay ghosted after they close): the clean covers the whole screen, rail and
           header included. The page-only clean began under the rail (traced: 0,286 down), and the brush sheet hangs from
           the rail, so the band above it got only the settle's partial and kept the sheet's outline. */
        if (had) { val at = System.currentTimeMillis(); canvas.postDelayed({ if (canvas.lastDownAt < at) canvas.requestScreenClean() }, 300) }   /* unless the pen is already down again */
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        library.byId(notebook.id)?.let { notebook = it }
        val n = intent.getIntExtra(EXTRA_PAGE, -1)
        val i = notebook.pages.indexOf(n)
        if (i >= 0 && i != pageIndex) { pageIndex = i; openPage(n) }
        if (intent.getBooleanExtra(EXTRA_CONVERT_ALL, false)) canvas.postDelayed({ convertSheet.open(ConvertSheet.Scope.ALL) }, 600)
    }

    override fun onBackPressed() {
        when {
            editor != null -> commitEditor()
            openSheet != null -> closeSheet()
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    // ------------------------------------------------------------------ share

    /**
     * Scope, then format, then destination, in that order, because format is the decision with
     * consequences: a PDF keeps the strokes as strokes, a PNG stops being editable the moment it
     * is written, and plain text is only as good as the recognition behind it.
     *
     * No file sizes are shown. The design has them, but until the file exists the number would be
     * a guess, and a guessed size next to a real filename is the kind of small lie that costs
     * trust when it turns out to be wrong.
     */
    private fun openShareSheet() {
        val hasSelection = selectionCount > 0
        val scopes = ArrayList<String>().apply {
            add("This page")
            add("All ${notebook.pages.size} page" + if (notebook.pages.size == 1) "" else "s")
            if (hasSelection) add("Selection")
        }
        if (shareScope >= scopes.size) shareScope = 0

        val sheet = Design.Sheet(this, "Share") { closeSheet() }
        val c = sheet.content
        c.addView(Design.segmented(this, scopes, shareScope) { i -> shareScope = i; reopenShare() })
        c.addView(Design.sectionLabel(this, "Format"))

        val formats = listOf(
            Triple("PDF", "Strokes stay vector and searchable", 0),
            Triple("PNG", if (shareScope == 1 && notebook.pages.size > 1) "One picture per page, at panel resolution" else "Flattened at panel resolution", 1),
            Triple("Plain text", "Recognised handwriting only", 2)
        )
        for ((name, hint, i) in formats) {
            c.addView(Design.rowRule(this))
            c.addView(Design.choiceRow(this, name, hint, "", shareFormat == i) {
                shareFormat = i; reopenShare()
            })
        }
        c.addView(Design.rowRule(this))
        // Only PDF can carry a text layer. PNG has nowhere to put it and plain text is nothing else.
        c.addView(Design.switchRow(this, "Include converted text layer",
            shareTextLayer && shareFormat == 0, shareFormat == 0) {
            shareTextLayer = !shareTextLayer; reopenShare()
        })
        c.addView(Design.rowRule(this))

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(Design.dp(this@NoteActivity, 20f), Design.dp(this@NoteActivity, 18f),
                Design.dp(this@NoteActivity, 20f), Design.dp(this@NoteActivity, 12f))
        }
        buttons.addView(Design.pillButton(this, "Save to device", Design.Icon.SAVE, false) {
            doShare(send = false)
        })
        buttons.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(Design.dp(this@NoteActivity, 10f), 1)
        })
        buttons.addView(Design.pillButton(this, "Share", Design.Icon.SHARE, true) {
            doShare(send = true)
        })
        c.addView(buttons)
        c.addView(Design.sheetNote(this, if (shareFormat == 2)
            "Text is taken from the saved recognition, including any corrections you made."
        else
            "Nothing is uploaded. Sending hands the file to the app you pick, and that app decides what happens next."))
        showSheet(sheet)
    }

    /**
     * Make the file and either leave it in Downloads or hand it to another app.
     *
     * Both paths write to Downloads first. There is no FileProvider in this app and adding one just
     * to share a file that people also want kept is the wrong trade: a MediaStore URI is already
     * shareable, and "Save to device" is then exactly what "Share" does minus the chooser.
     */
    private fun doShare(send: Boolean) {
        val format = shareFormat
        val scope = shareScope
        val pages: List<Int> = when (scope) {
            1 -> notebook.pages
            else -> listOfNotNull(notebook.pages.getOrNull(pageIndex))
        }
        val base = notebook.name.replace(Regex("[^A-Za-z0-9 _-]"), "").ifBlank { "Notebook" } +
            if (scope == 1 || notebook.pages.size == 1) "" else " p${pageIndex + 1}"
        val selected = if (scope == 2) canvas.selectedStrokes() else emptyList()
        closeSheet()
        toast("Making the file")
        if (format == 1 && pages.size > 1) { sharePictures(pages, base, send); return }
        this.scope.launch {
            val (name, mime) = when (format) {
                0 -> "$base.pdf" to "application/pdf"
                1 -> "$base.png" to "image/png"
                else -> "$base.txt" to "text/plain"
            }
            val tmp = java.io.File(cacheDir, name)
            val ok = withContext(Dispatchers.IO) {
                try {
                    when (format) {
                        0 -> PageExport.exportPages(notebook, pages, tmp, shareTextLayer) > 0
                        1 -> {
                            val pg = Page(notebook.pageFile(pages[0]), template = notebook.template)
                            pg.load()
                            val r = PageExport.exportPng(pg, tmp)
                            pg.close(); r
                        }
                        else -> {
                            val text = if (scope == 2 && selected.isNotEmpty()) selectionText(selected)
                                       else if (scope == 1) PageExport.notebookText(notebook)
                                       else PageExport.pageText(notebook, pages[0])
                            tmp.writeText(if (text.isBlank()) "(no recognised text)\n" else text)
                            true
                        }
                    }
                } catch (e: Exception) { false }
            }
            if (!ok) { toast("Could not make $name."); return@launch }
            val uri = withContext(Dispatchers.IO) { saveToDownloads(tmp, name, mime) }
            tmp.delete()
            if (uri == null) { toast("Could not save $name to Downloads."); return@launch }
            if (send) {
                val i = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = mime
                    putExtra(android.content.Intent.EXTRA_STREAM, uri)
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                try { startActivity(android.content.Intent.createChooser(i, "Share $name")) }
                catch (_: Exception) { toast("Saved $name to Downloads. No app offered to take it.") }
            } else toast("Saved $name to Downloads.")
        }
    }

    /**
     * "All pages" as pictures: one PNG for each page, made and saved one at a time, then handed over together. All of
     * them or none: when one cannot be made or saved, those already in Downloads from this go are taken out again.
     */
    private fun sharePictures(pages: List<Int>, base: String, send: Boolean) {
        val names = PageExport.pngNames(base, pages.size)
        this.scope.launch {
            val saved = ArrayList<android.net.Uri>()
            val failed = withContext(Dispatchers.IO) {
                pages.indices.firstOrNull { i ->
                    val tmp = java.io.File(cacheDir, names[i])
                    val uri = try {
                        val pg = Page(notebook.pageFile(pages[i]), template = notebook.template)
                        val made = try { pg.load(); PageExport.exportPng(pg, tmp) } finally { pg.close() }
                        if (made) saveToDownloads(tmp, names[i], "image/png") else null
                    } catch (_: Exception) { null } finally { tmp.delete() }
                    if (uri != null) saved += uri
                    uri == null
                }?.also { for (u in saved) try { contentResolver.delete(u, null, null) } catch (_: Exception) {} }
            }
            if (failed != null) { toast("Could not save ${names[failed]}. No pages were saved."); return@launch }
            if (send) {
                val i = android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE).apply {
                    type = "image/png"
                    putParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM, saved)
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                try { startActivity(android.content.Intent.createChooser(i, "Share ${saved.size} pages")) }
                catch (_: Exception) { toast("Saved ${saved.size} pages to Downloads. No app offered to take them.") }
            } else toast("Saved ${saved.size} pages to Downloads.")
        }
    }

    /** The selection as text: the same recognition the copy action uses. */
    private suspend fun selectionText(strokes: List<com.bookedos.inknotes.ink.Stroke>): String {
        val r = recognizer()
        val st = withContext(Dispatchers.IO) { r.refreshState() }
        if (st !is ModelState.Ready) return ""
        val p = page ?: return ""
        return withContext(Dispatchers.Default) { r.recognize(strokes, p.width, p.height) }.asText()
    }

    /** [src] in Downloads as [name], or null with nothing left there (the storage is full, say). */
    private fun saveToDownloads(src: java.io.File, name: String, mime: String): android.net.Uri? {
        val resolver = contentResolver
        var uri: android.net.Uri? = null
        return try {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                put(android.provider.MediaStore.Downloads.MIME_TYPE, mime)
                put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
            }
            uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                (resolver.openOutputStream(uri) ?: throw java.io.IOException("no stream")).use { out -> src.inputStream().use { it.copyTo(out) } }
                values.clear(); values.put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            uri
        } catch (_: Exception) {
            uri?.let { try { resolver.delete(it, null, null) } catch (_: Exception) {} }
            null
        }
    }

    // ------------------------------------------------------------------ ConvertSheet.Host

    override val currentPage: Page? get() = page
    override fun selectedStrokes(): List<com.bookedos.inknotes.ink.Stroke> = canvas.selectedStrokes()
    override fun recognizer(): Recognizer {
        val want = prefs.language
        recognizer?.let { if (it.languageTag == want) return it else { it.close(); recognizer = null } }
        return Recognizer(this, want).also { recognizer = it }
    }
    override fun pageChanged() {
        canvas.redrawPage()
        // No update asked for here. This is called from the convert card while it is still up,
        // and a whole-page request then was upgraded to a full flash of the page with the card on
        // it: one wasted flash, and not the one that clears anything. The card's own clean, once
        // it has gone (modalUp), repaints the changed page.
        setMode(NoteCanvasView.Mode.WRITE)
        refreshButtons()
    }
    override val languageName: String get() = when (recognizer().languageTag) {
        "en-US" -> "English (US)"; "en-GB" -> "English (UK)"; else -> recognizer().languageTag
    }
    override fun openLanguagePicker() { toast("The language picker lands with the Settings screen.") }
    // ------------------------------------------------------------------ typed text

    /**
     * Text is edited on the page, not in a sheet.
     *
     * The editor is an EditText laid over the canvas at exactly the box's place, in the box's
     * type at the page's zoom, so what is typed is what the page will show. The canvas stops
     * drawing that one box while the editor has it, or the words would be on the glass twice.
     * The draw rail turns into a type rail (family, size, weight, delete, done) for as long as
     * the editor is up, the way it turns into the select rail for a lasso.
     *
     * The keyboard is the one thing that can cover the box. The window is told not to resize or
     * pan (that would move the rails off the top of the screen), and instead the page itself is
     * scrolled up by the overlap and scrolled back when the editor closes.
     */
    private var editor: EditText? = null
    private var editingBox: com.bookedos.inknotes.ink.TextBox? = null
    private var editDocX = 0f; private var editDocY = 0f; private var editWidth = 0f
    private var editSize = com.bookedos.inknotes.ink.TextBox.DEFAULT_SIZE; private var editFont = 0; private var editBold = false
    private var handles: EditorHandles? = null
    private var scrollBeforeEdit = 0f
    private lateinit var textRail: LinearLayout
    private val fontChips = ArrayList<android.widget.TextView>()
    private val sizeChips = ArrayList<android.widget.TextView>()
    private lateinit var boldChip: android.widget.TextView

    private fun openTextEditor(id: Long?, docX: Float, docY: Float) {
        if (editor != null) commitEditor()
        val existing = id?.let { page?.text(it) }
        editingBox = existing
        editDocX = existing?.x ?: docX
        editDocY = existing?.y ?: docY
        editWidth = existing?.width ?: canvas.textWidthFrom(docX)
        if (existing != null) {
            editSize = existing.size; editFont = existing.font; editBold = existing.bold
        } else {
            editSize = prefs.textSize; editFont = prefs.textFont; editBold = prefs.textBold
        }
        scrollBeforeEdit = canvas.scrollY

        val pad = EDITOR_PAD_PX
        val e = EditText(this).apply {
            setText(existing?.text ?: "")
            setSelection(text.length)
            hint = if (existing == null) "Type here" else ""
            // The editor sits OVER the page, not in it: it is not inverted with the page, so it takes the palette's ink
            // (white on a dark note), and the words it commits are drawn as page ink (TextRenderer.PAGE_INK)
            setTextColor(Design.INK); setHintTextColor(Design.TERTIARY)
            // the theme's caret is its black accent: unseen on a dark note
            textCursorDrawable = android.graphics.drawable.GradientDrawable().apply {
                setColor(Design.INK); setSize(Design.dp(this@NoteActivity, 2f), 0)
            }
            setPadding(pad, pad, pad, pad)
            setLineSpacing(0f, com.bookedos.inknotes.ink.TextBox.LINE_SPACING)
            includeFontPadding = false
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN or
                android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                setColor(android.graphics.Color.TRANSPARENT)
                setStroke(Design.dp(this@NoteActivity, 1f), Design.INK, Design.dpf(this@NoteActivity, 6f), Design.dpf(this@NoteActivity, 4f))
            }
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> post { adjustForKeyboard(); handles?.invalidate() } }
        }
        editor = e
        sheetHost.addView(e)
        handles = EditorHandles(this).also { sheetHost.addView(it, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)) }
        applyEditorStyle()
        placeEditor()
        canvas.editingId = existing?.id
        showTextRail(true)
        e.requestFocus()
        e.post {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .showSoftInput(e, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
        for (ms in longArrayOf(300L, 700L, 1400L)) e.postDelayed({ adjustForKeyboard() }, ms)
    }

    /** The editor's type follows the rail, at the page's zoom, so it is the box it will become. */
    private fun applyEditorStyle() {
        val e = editor ?: return
        val size = editSize * canvas.viewScale
        e.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, size)
        e.typeface = com.bookedos.inknotes.ink.TextBox.typefaceFor(editFont, editBold)
        refreshTextRail()
    }

    /**
     * Put the editor over the box's place on the page, in the host's coordinates. It is as wide
     * as its words and no wider: the wrap width only says where a long line breaks.
     */
    private fun placeEditor() {
        val e = editor ?: return
        val pad = EDITOR_PAD_PX
        val at = canvas.docToView(editDocX, editDocY)
        e.maxWidth = (editWidth * canvas.viewScale).toInt() + 2 * pad
        e.layoutParams = android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = canvas.left + at[0].toInt() - pad
            topMargin = canvas.top + at[1].toInt() - pad
        }
        handles?.invalidate()
    }

    /**
     * A corner of the editor dragged: the box grows or shrinks about the opposite corner, words,
     * type and wrap width together, so its shape is kept. The size becomes whatever the drag made
     * it; the S M L XL chips light up only when it lands on one of theirs.
     */
    private fun scaleEditor(scale: Float, anchorLeft: Boolean, anchorTop: Boolean) {
        val e = editor ?: return
        val sc = scale.coerceIn(0.25f, 8f)
        val wDoc = (e.width - 2 * EDITOR_PAD_PX) / canvas.viewScale
        val hDoc = (e.height - 2 * EDITOR_PAD_PX) / canvas.viewScale
        if (!anchorLeft) editDocX += wDoc - wDoc * sc
        if (!anchorTop) editDocY += hDoc - hDoc * sc
        editSize = (editSize * sc).coerceIn(8f, 400f)
        editWidth = (editWidth * sc).coerceAtLeast(com.bookedos.inknotes.ink.TextBox.MIN_WIDTH / 4f)
        applyEditorStyle(); placeEditor()
    }

    /**
     * Four handles at the editor's corners, drawn over everything and taking only the touches
     * that land on them. Everything else falls through to the editor and the page.
     */
    private inner class EditorHandles(ctx: Context) : View(ctx) {
        private val fill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = Design.INK }
        private val hole = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = Design.PAPER }
        private val half = Design.dpf(ctx, 5.5f)
        private val reach = Design.dpf(ctx, 20f)
        private var grip = -1                 // 0 tl, 1 tr, 2 bl, 3 br
        private var ax = 0f; private var ay = 0f; private var d0 = 1f
        private var live = 1f

        private fun corners(): List<FloatArray> {
            val e = editor ?: return emptyList()
            val l = e.left.toFloat(); val t = e.top.toFloat(); val r = e.right.toFloat(); val b = e.bottom.toFloat()
            return listOf(floatArrayOf(l, t), floatArrayOf(r, t), floatArrayOf(l, b), floatArrayOf(r, b))
        }

        override fun onDraw(c: android.graphics.Canvas) {
            for (p in corners()) {
                c.drawRect(p[0] - half, p[1] - half, p[0] + half, p[1] + half, fill)
                c.drawRect(p[0] - half / 2.5f, p[1] - half / 2.5f, p[0] + half / 2.5f, p[1] + half / 2.5f, hole)
            }
        }

        override fun onTouchEvent(ev: android.view.MotionEvent): Boolean {
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    val cs = corners()
                    grip = cs.indexOfFirst { kotlin.math.abs(ev.x - it[0]) <= reach && kotlin.math.abs(ev.y - it[1]) <= reach }
                    if (grip < 0) return false
                    val a = cs[3 - grip]; ax = a[0]; ay = a[1]
                    d0 = kotlin.math.hypot(ev.x - ax, ev.y - ay).coerceAtLeast(1f)
                    live = 1f
                    return true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (grip < 0) return false
                    // scale the editor live so the handle follows the finger; bake it in at the lift
                    val sc = (kotlin.math.hypot(ev.x - ax, ev.y - ay) / d0).coerceIn(0.25f, 8f)
                    val step = sc / live
                    if (kotlin.math.abs(step - 1f) > 0.02f) {
                        scaleEditor(step, anchorLeft = grip == 1 || grip == 3, anchorTop = grip == 2 || grip == 3)
                        live = sc
                    }
                    return true
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    if (grip < 0) return false
                    grip = -1
                    prefs.textSize = editSize
                    return true
                }
            }
            return grip >= 0
        }
    }

    /**
     * If the keyboard covers the editor, scroll the page up by the overlap. Called after the
     * keyboard has had time to appear and again whenever the editor grows.
     */
    private fun adjustForKeyboard() {
        val e = editor ?: return
        val ime = sheetHost.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.ime())?.bottom ?: 0
        if (ime <= 0) return
        val visibleBottom = sheetHost.height - ime
        val lp = e.layoutParams as? android.widget.FrameLayout.LayoutParams ?: return
        val editorBottom = lp.topMargin + e.height
        val margin = Design.dp(this, 16f)
        val overlap = editorBottom - (visibleBottom - margin)
        if (overlap <= 0) return
        canvas.scrollY = canvas.scrollY + overlap
        placeEditor()
    }

    /** Words and type onto the page, editor away, page scrolled back. Blank words leave no box. */
    private fun commitEditor() {
        val e = editor ?: return
        val words = e.text.toString().trimEnd()
        val existing = editingBox
        closeEditor()
        canvas.commitText(existing?.id, editDocX, editDocY, editWidth, words, editSize, editFont, editBold)
        prefs.textSize = editSize; prefs.textFont = editFont; prefs.textBold = editBold
    }

    private fun deleteFromEditor() {
        val existing = editingBox
        closeEditor()
        if (existing != null) canvas.commitText(existing.id, existing.x, existing.y, existing.width, "")
    }

    private fun closeEditor() {
        val e = editor ?: return
        (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(e.windowToken, 0)
        sheetHost.removeView(e)
        handles?.let { sheetHost.removeView(it) }; handles = null
        editor = null
        canvas.editingId = null
        canvas.scrollY = scrollBeforeEdit
        showTextRail(false)
    }

    /** Family, size, weight, delete, done. Replaces the draw rail in place while a box is being edited. */
    private fun buildTextRail(): LinearLayout {
        val rail = Design.bar(this, Design.RAIL_DP, Design.CHROME, 8f, 8f).apply { visibility = View.GONE }
        fontChips.clear(); sizeChips.clear()
        for (i in com.bookedos.inknotes.ink.TextBox.FONTS.indices) {
            fontChips.add(railChip("Aa", 15f, com.bookedos.inknotes.ink.TextBox.typefaceFor(i, false), 40f) {
                editFont = i; applyEditorStyle()
            }.also { rail.addView(it) })
        }
        rail.addView(Design.vrule(this))
        for (i in com.bookedos.inknotes.ink.TextBox.SIZES.indices) {
            sizeChips.add(railChip(com.bookedos.inknotes.ink.TextBox.SIZE_LABELS[i], 12.5f + i * 1.5f,
                android.graphics.Typeface.SANS_SERIF, 36f) { editSize = com.bookedos.inknotes.ink.TextBox.SIZES[i]; applyEditorStyle() }
                .also { rail.addView(it) })
        }
        rail.addView(Design.vrule(this))
        boldChip = railChip("B", 15f, android.graphics.Typeface.DEFAULT_BOLD, 36f) { editBold = !editBold; applyEditorStyle() }
        rail.addView(boldChip)
        rail.addView(Design.spacer(this))
        rail.addView(Design.IconButton(this, Design.Icon.DELETE).apply { setOnClickListener { deleteFromEditor() } })
        rail.addView(Design.IconButton(this, Design.Icon.CHECK).apply { setOnClickListener { commitEditor() } })
        return rail
    }

    private fun railChip(label: String, sp: Float, face: android.graphics.Typeface, wDp: Float, onClick: () -> Unit) =
        android.widget.TextView(this).apply {
            text = label; setTextColor(Design.INK)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, sp)
            typeface = face; includeFontPadding = false
            gravity = android.view.Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(Design.dp(this@NoteActivity, wDp), Design.dp(this@NoteActivity, Design.TOOL_H_DP))
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun refreshTextRail() {
        fun chip(v: android.widget.TextView, on: Boolean) {
            v.background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = Design.dpf(this@NoteActivity, Design.TOOL_RADIUS_DP)
                setColor(android.graphics.Color.TRANSPARENT)
                if (on) setStroke(Design.dp(this@NoteActivity, 2f), Design.INK)   /* outline, not the grey chip (see NibButton) */
            }
        }
        fontChips.forEachIndexed { i, v -> chip(v, i == editFont) }
        sizeChips.forEachIndexed { i, v -> chip(v, kotlin.math.abs(com.bookedos.inknotes.ink.TextBox.SIZES[i] - editSize) < 0.5f) }
        chip(boldChip, editBold)
    }

    private fun showTextRail(on: Boolean) {
        textRail.visibility = if (on) View.VISIBLE else View.GONE
        drawRail.visibility = if (on) View.GONE else View.VISIBLE
    }

    /** Rebuilt rather than mutated: a sheet is eight rows, and rebuilding cannot go out of sync. */
    private fun reopenShare() {
        openSheet?.let { sheetHost.removeView(it) }
        openSheet = null
        openShareSheet()
    }

    /** The rail inverts in place rather than a bar appearing below it, so the paper never moves. */
    private fun showSelectRail(n: Int) {
        val on = n > 0
        selectRail.visibility = if (on) View.VISIBLE else View.GONE
        drawRail.visibility = if (on) View.GONE else View.VISIBLE
        val what = if (canvas.selection.textCount > 0) "item" else "line"
        if (on) selectCount.text = if (n == 1) "1 $what selected" else "$n ${what}s selected"
    }

    /** Convert is the one named action in the select rail; everything else is an icon. */
    private fun convertPill(): View {
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(Design.dp(this@NoteActivity, 14f), 0, Design.dp(this@NoteActivity, 14f), 0)
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = Design.dpf(this@NoteActivity, 19f)
                setColor(Design.PAPER)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Design.dp(this@NoteActivity, 38f)
            ).apply { rightMargin = Design.dp(this@NoteActivity, 4f) }
            setOnClickListener { convertSheet.open(ConvertSheet.Scope.SELECTION) }
        }
        pill.addView(android.widget.ImageView(this).apply {
            setImageDrawable(Design.IconDrawable(Design.Icon.TEXT, Design.dp(this@NoteActivity, 18f), Design.INK))
            layoutParams = LinearLayout.LayoutParams(
                Design.dp(this@NoteActivity, 18f), Design.dp(this@NoteActivity, 18f)
            ).apply { rightMargin = Design.dp(this@NoteActivity, 7f) }
        })
        pill.addView(Design.text(this, "Convert", 12.5f, 500, Design.INK))
        return pill
    }

    private var selectionCount = 0

    private fun setMode(m: NoteCanvasView.Mode, tool: Tool = canvas.tool) {
        if (editor != null) commitEditor()
        canvas.tool = tool
        canvas.mode = m
        btnPen.setSelectedState(m == NoteCanvasView.Mode.WRITE && tool != Tool.HIGHLIGHTER)
        btnBrush.setAvailable(m == NoteCanvasView.Mode.WRITE && tool != Tool.HIGHLIGHTER)
        btnMarker.setSelectedState(m == NoteCanvasView.Mode.WRITE && tool == Tool.HIGHLIGHTER)
        btnEraser.setSelectedState(m == NoteCanvasView.Mode.ERASE)
        btnSelect.setSelectedState(m == NoteCanvasView.Mode.LASSO)
        btnText.setSelectedState(m == NoteCanvasView.Mode.TEXT)
        if (m != NoteCanvasView.Mode.LASSO) showSelectRail(0)
        // nib sizes mean nothing to the eraser, the lasso or a text box: only writing shows them
        val nibs = if (m == NoteCanvasView.Mode.WRITE) View.VISIBLE else View.INVISIBLE
        nibButtons.forEach { it.visibility = nibs; it.brush = if (tool == Tool.HIGHLIGHTER) null else tool }
        nibRule.visibility = nibs
        btnBrush.visibility = if (m == NoteCanvasView.Mode.WRITE && tool != Tool.HIGHLIGHTER) View.VISIBLE else View.INVISIBLE
    }

    /**
     * The brush drop-down. Each row draws its brush with the current nib, through the same
     * renderer the page uses, so what is shown is what will be written. Picking one makes the
     * pen button mean it from then on.
     */
    private fun openBrushSheet() {
        // a drop-down hanging from the rail: a grid of strokes, two to a row, no words and no
        // close button. Picking a brush closes it; so does a tap anywhere outside the panel.
        val brushes = com.bookedos.inknotes.ink.BRUSHES
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Design.PAPER)
            setPadding(Design.dp(this@NoteActivity, 14f), Design.dp(this@NoteActivity, 10f), Design.dp(this@NoteActivity, 14f), Design.dp(this@NoteActivity, 8f))
            isClickable = true
        }
        brushes.chunked(2).forEach { pair ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(this@NoteActivity, 46f)).apply { bottomMargin = Design.dp(this@NoteActivity, 6f) }
            }
            for ((k, t) in pair.withIndex()) {
                val on = t == brush
                row.addView(BrushSample(this, t, widths[widthIndex]).apply {
                    contentDescription = t.label()
                    background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = Design.dp(this@NoteActivity, 10f).toFloat()
                        setColor(android.graphics.Color.TRANSPARENT)
                        setStroke(Design.dp(this@NoteActivity, if (on) 2f else 1f), if (on) Design.INK else Design.HAIRLINE)   /* the chosen brush: a black outline only, no grey fill */
                    }
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { if (k > 0) leftMargin = Design.dp(this@NoteActivity, 6f) }
                    isClickable = true
                    setOnClickListener { prefs.brush = t.ordinal; closeSheet(); setMode(NoteCanvasView.Mode.WRITE, t) }
                })
            }
            panel.addView(row)
        }
        panel.addView(View(this).apply {
            setBackgroundColor(Design.SHEET_EDGE)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(this@NoteActivity, 1f)).apply { topMargin = Design.dp(this@NoteActivity, 4f) }
        })
        val host = android.widget.FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            isClickable = true
            setOnClickListener { closeSheet() }
            // hang it from the bottom of the rail, whatever the status bar and header add up to
            val loc = IntArray(2); drawRail.getLocationInWindow(loc)
            val hostLoc = IntArray(2); sheetHost.getLocationInWindow(hostLoc)
            addView(panel, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = loc[1] - hostLoc[1] + drawRail.height
            })
        }
        showSheet(host)
    }

    /** One sample stroke, drawn with the real renderer: a loop whose pressure rises and falls. */
    private class BrushSample(ctx: Context, private val tool: Tool, private val width: Float) : View(ctx) {
        private val renderer = com.bookedos.inknotes.ink.StrokeRenderer()
        private var stroke: com.bookedos.inknotes.ink.Stroke? = null
        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
            val n = 48
            val pts = FloatArray(n * com.bookedos.inknotes.ink.Stroke.STRIDE)
            for (i in 0 until n) {
                val f = i / (n - 1f)
                val x = 14f + f * (w - 28f)
                val y = h / 2f + kotlin.math.sin(f * 6.28f * 1.5f) * (h * 0.26f)
                // the sample sweeps the pen's REAL pressure band, light to firm and back
                val lo = com.bookedos.inknotes.ink.StrokeRenderer.PRESSURE_LOW; val hi = com.bookedos.inknotes.ink.StrokeRenderer.PRESSURE_HIGH
                val pressure = lo + (hi - lo) * kotlin.math.sin(f * 3.14159f)
                pts[i * 4] = x; pts[i * 4 + 1] = y; pts[i * 4 + 2] = pressure; pts[i * 4 + 3] = i * 8f
            }
            // the sample is drawn at the page's 1:1 scale, and the panel is ~2.1 px per dp, so a
            // 3 px nib reads as it does on the page
            stroke = com.bookedos.inknotes.ink.Stroke.of(1L, tool, width * 2.1f, pts)
        }
        override fun onDraw(c: android.graphics.Canvas) { stroke?.let { val sc = if (Design.dark) c.saveLayer(null, Design.inkInvert) else -1; renderer.draw(c, it, null, 1f); if (sc >= 0) c.restoreToCount(sc) } }
    }

    private fun setWidth(i: Int) {
        widthIndex = i
        canvas.penWidth = widths[i]
        nibButtons.forEachIndexed { k, b -> b.setSelectedState(k == i) }
    }

    private fun copySelection() {
        val strokes = canvas.selectedStrokes()
        if (strokes.isEmpty()) return
        val r = recognizer()
        scope.launch {
            val st = withContext(Dispatchers.IO) { r.refreshState() }
            if (st !is ModelState.Ready) { toast((st as? ModelState.Unavailable)?.reason ?: "Handwriting recognition is not ready yet."); return@launch }
            val p = page ?: return@launch
            val text = withContext(Dispatchers.Default) { r.recognize(strokes, p.width, p.height) }.asText()
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("note", text))
            toast(if (text.isBlank()) "Nothing readable in the selection." else "Copied as text.")
        }
    }

    // ------------------------------------------------------------------ pages

    private var shownOnce = false
    private fun openPage(pageNumber: Int) {
        if (editor != null) commitEditor()
        // the page being left for another: its picture for the Pages screen, taken while it is still [leaving]
        page?.let { writeThumbnail(leaving = leavingIndex) }
        page?.close()
        val p = Page(
            file = notebook.pageFile(pageNumber),
            template = notebook.template,
        )
        p.load()
        page = p
        revisionWhenOpened = p.revision
        leavingIndex = pageIndex
        canvas.page = p
        // setText always invalidates and relayouts, even for the same string: a header frame per pen-up
        if (::titleLabel.isInitialized && titleLabel.text.toString() != notebook.name) titleLabel.text = notebook.name
        refreshButtons()
        // a page turn changes everything on screen and nothing lifted a pen to say so; the first page of
        // a visit also flashes the header and rails, which still carry the screen this one replaced
        if (!shownOnce) {
            shownOnce = true; canvas.post { canvas.requestScreenClean() }
            /* 2026-09-21 ("have the note do a screen refresh on load as well"): a second whole-screen clean
               once everything has landed (the claim, the header, the rails, a late inset pass), past the 800 ms
               dedupe, so a note never opens onto residue whatever the daemon was busy with when the first was asked */
            val at = System.currentTimeMillis()
            canvas.postDelayed({ if (canvas.lastDownAt < at) canvas.requestFullUpdate(UpdateQuality.CLEAN) }, 1500)   /* not once writing has started: a whole-screen pass then would wipe the wet line */
        }
        else canvas.post { canvas.requestFullUpdate(UpdateQuality.CLEAN) }
        // The daemon answers a moment after the first request, so the status is stale the instant
        // it is first drawn. Ask again once the answer has had time to arrive.
        canvas.postDelayed({ refreshButtons() }, 1200)
    }

    private fun turnPage(delta: Int) {
        val next = pageIndex + delta
        if (next < 0 || next >= notebook.pages.size) return
        pageIndex = next
        openPage(notebook.pages[pageIndex])
    }

    private fun addPage() {
        val n = library.addPage(notebook)
        pageIndex = notebook.pages.indexOf(n)
        openPage(n)
    }

    private fun showMore() {
        // Page navigation used to be a third bar. The design gives the editor two, so these live
        // here until the Pages screen lands and takes them properly.
        val items = arrayOf(
            "Page ${pageIndex + 1} of ${notebook.pages.size}",
            "Previous page",
            "Next page",
            "Add page",
            "Convert this page to text",
            "Clean the screen",
            "Paper: ${notebook.template.label()}",
            "Export this notebook as PDF",
        )
        AlertDialog.Builder(this)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {}
                    1 -> turnPage(-1)
                    2 -> turnPage(+1)
                    3 -> addPage()
                    4 -> convertSheet.open(ConvertSheet.Scope.PAGE)
                    5 -> canvas.requestFullUpdate(UpdateQuality.CLEAN)
                    6 -> chooseTemplate()
                    7 -> { shareScope = 1; shareFormat = 0; openShareSheet() }
                }
            }
            .show()
    }

    private fun chooseTemplate() {
        /* the same paper card as the library (2026-09-21); the clean pass on close covers the card's outline */
        var chosen = notebook.template
        val c = Design.Card(this, "Paper") { canvas.postDelayed({ canvas.requestFullUpdate(UpdateQuality.CLEAN) }, 150) }
        c.label("Paper")
        val host = android.widget.FrameLayout(this)
        fun picker(): android.view.View = Design.paperPicker(this, chosen) { chosen = it; host.removeAllViews(); host.addView(picker()) }.apply { setPadding(0, Design.dp(context, 6f), 0, Design.dp(context, 4f)) }
        host.addView(picker()); c.content(host)
        c.buttons(Triple("Cancel", false) { false }, Triple("Save", true) {
            if (chosen != notebook.template) {
                notebook.template = chosen
                library.write(notebook)
                page?.template = chosen
                canvas.redrawPage()
            }
            false   // the whole page changed and no pen lifted to say so: the card's clean pass repaints it
        }).show()
    }

    /**
     * A toast, and a clean of the band it sat in once it has gone (2026-09-23: "after
     * converting to text there is ghosting").
     *
     * The system draws a toast in its own window and fades it out a frame at a time. The daemon
     * paints those frames in the fast two-tone waveform, and its settle pass afterwards drove
     * nothing ("0 frames: nothing to drive"): the driver's copy already matched, so the two-tone
     * residue of the pill, its shadow and its words stayed on the glass. Nothing asked for that
     * band again, so every toast in a note left its ghost. Android says when the toast is hidden;
     * the fade's last frames still land a few hundred ms after that (measured on the panel), so the
     * flash waits 800 ms more.
     */
    override fun toast(s: String) {
        val t = Toast.makeText(this, s, Toast.LENGTH_SHORT)
        t.addCallback(object : Toast.Callback() {
            override fun onToastHidden() {
                canvas.postDelayed({ if (!isFinishing) canvas.requestCleanOfBottom(Design.dp(this@NoteActivity, TOAST_BAND_DP)) }, 800)
            }
        })
        t.show()
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState); outState.putInt(STATE_PAGE, pageIndex)
    }

    override fun onResume() {
        super.onResume()
        canvas.fingerDraws = prefs.drawWithFinger
        // Returning from another app does not reliably change window visibility, and a surface
        // that is not re-claimed leaves the fast path quietly off for the rest of the session.
        canvas.post { canvas.republishSurface() }
    }

    /**
     * Read the page in the background so it can be searched later.
     *
     * Deliberately on the way OUT of a page rather than on a timer while writing: there is no
     * version of "recognise every few seconds" that cannot end up competing with the pen, and the
     * pen has to win. Nothing happens at all unless the model is already on the device.
     */
    private fun indexPageInBackground() {
        if (!prefs.indexForSearch) return
        val p = page ?: return
        if (p.strokeCount == 0) return
        val pageNumber = notebook.pages.getOrNull(pageIndex) ?: return
        val file = notebook.indexFile(pageNumber)
        if (!PageIndex(file).load().needsRebuild(p.revision, p.strokeCount)) return
        // Everything the job needs is copied here, on the thread that owns the page, so the job
        // holds nothing of this screen: not the page, not the activity (2026-09-26).
        val strokes = p.strokes.toList()
        val w = p.width; val h = p.height
        val revision = p.revision; val count = p.strokeCount
        val language = prefs.language
        val app = applicationContext
        // Outlives the screen on purpose, and waits behind any earlier read of the same page, so
        // leaving twice in a row reads the page once (see SerialJobs).
        indexJobs.enqueue(file.path) {
            // loaded after the wait: the job before this one may already have caught the page up
            val idx = PageIndex(file).load()
            if (!idx.needsRebuild(revision, count)) return@enqueue
            // Its own copy of the model, on the application context, let go as soon as the page is
            // read. The screen's copy used to do this and stayed loaded in the parked process until
            // Android destroyed the activity; it held the activity, too (2026-09-26).
            val r = Recognizer(app, language)
            try {
                if (r.refreshState() !is ModelState.Ready) return@enqueue
                // only lines that are new or changed since the last pass go to the model
                val lines = r.recognize(strokes, w, h, idx.known(language, w, h))
                if (lines.isEmpty()) return@enqueue
                val byId = strokes.associateBy { it.id }
                idx.merge(lines, { ids ->
                    val rect = android.graphics.RectF()
                    ids.mapNotNull { byId[it] }.forEach { st ->
                        if (rect.isEmpty) rect.set(st.inkedBounds()) else rect.union(st.inkedBounds())
                    }
                    rect
                }, revision, count, language, w, h)
            } finally { r.close() }
        }
    }

    override fun onPause() {
        super.onPause()
        if (isFinishing) closedAt = android.os.SystemClock.uptimeMillis()   // the library coming back up under it cleans the glass once
        if (editor != null) commitEditor()
        indexPageInBackground()
        writeThumbnail()
        // the page's last strokes onto the storage itself: after this a power cut or a forced restart cannot take them
        page?.sync()
        Metrics.dump(this)
        // Give the writing surface up the moment this screen stops being the one on screen. A rect
        // that outlives its view inks finger scrolls in whatever app comes next.
        backend.releaseWritingSurface()
        canvas.forgetClaim()
        page?.maybeCompact()
    }

    /**
     * A picture of the page being left: the first page's is the note's picture on the shelf, every page's is its
     * picture on the Pages screen. Only the first page used to get one here, so a later page kept the picture the
     * Pages screen first made for it whatever was written on it afterwards (2026-10-01, found in the sweep). A later
     * page is pictured only when this visit changed it or its picture is older than its ink. Written in the background;
     * the Pages screen looks again a moment after it opens (PagesActivity.fillMissingThumbnails).
     */
    private fun writeThumbnail(leaving: Int = pageIndex) {
        val p = page ?: return
        val n = notebook.pages.getOrNull(leaving) ?: return
        val dest = notebook.thumbFile(n)
        if (leaving != 0 && p.revision == revisionWhenOpened &&
            !com.bookedos.inknotes.data.thumbnailIsStale(notebook.pageFile(n), dest)) return
        // Nothing changed since this page's picture was last written: every leave used to copy
        // every stroke, render and write a PNG anyway (2026-09-26).
        if (!thumbGate.shouldWrite(p, p.revision, dest.exists())) return
        // copied here, on the thread that owns the page: writing on return while the render ran
        // threw ConcurrentModificationException inside the coroutine and took the process down
        val snap = PageExport.snapshot(p)
        val revision = p.revision
        scope.launch(Dispatchers.IO) { if (PageExport.writeThumbnail(snap, dest)) thumbGate.written(p, revision) }
    }
    private val thumbGate = com.bookedos.inknotes.data.ThumbnailGate()
    /** The open page's revision as it was loaded, and its place in the notebook: [openPage] is called with [pageIndex] already moved on. */
    private var revisionWhenOpened = 0
    private var leavingIndex = 0

    override fun onStop() {
        super.onStop()
        // The model is let go once this screen is out of sight, not held until Android destroys the
        // activity (2026-09-26). The next Convert loads it again; a convert still running keeps it
        // until its last line is read (Recognizer.close).
        recognizer?.close(); recognizer = null
    }

    override fun onDestroy() {
        super.onDestroy()
        // an instance torn down before the page landed (a relaunch during install) has no backend yet
        if (::backend.isInitialized) backend.releaseWritingSurface()
        page?.close()
        recognizer?.close()
        scope.cancel()
    }

    companion object {
        /** Room between the words and the editor's dashed edge: enough for the line, no more. */
        private const val EDITOR_PAD_PX = 4
        const val EXTRA_NOTEBOOK = "notebook"
        const val EXTRA_PAGE = "page_number"
        const val EXTRA_HIGHLIGHT = "highlight"
        const val EXTRA_CONVERT_ALL = "convert_all"
        /** The bottom of the page a system toast can occupy, pill, shadow and margin: measured at 1486..1580 of 1680. */
        private const val TOAST_BAND_DP = 160f
        private const val STATE_PAGE = "page"

        /** Search-index reads, one at a time per page, for the whole process (see SerialJobs). */
        private val indexJobs = com.bookedos.inknotes.data.SerialJobs(CoroutineScope(SupervisorJob() + Dispatchers.Default))

        /** When a note last closed, in uptime ms (0: none since the last check). */
        @Volatile private var closedAt = 0L

        /**
         * True once, right after a note has closed: the screen resuming now is the library, over the note's ghost.
         * Keyed on the note finishing rather than on who opened it, so every way out (the back gesture, the arrow)
         * counts, and a note left for another app and closed much later does not.
         */
        fun closedJustNow(withinMs: Long = 1500): Boolean {
            val at = closedAt; closedAt = 0L
            return at > 0L && android.os.SystemClock.uptimeMillis() - at < withinMs
        }

        fun open(ctx: Context, id: String) =
            ctx.startActivity(Intent(ctx, NoteActivity::class.java).putExtra(EXTRA_NOTEBOOK, id))

        /** Open a notebook at a particular page with a region marked, for a search result. */
        fun openAt(ctx: Context, id: String, pageNumber: Int, area: android.graphics.RectF) =
            ctx.startActivity(
                Intent(ctx, NoteActivity::class.java)
                    .putExtra(EXTRA_NOTEBOOK, id)
                    .putExtra(EXTRA_PAGE, pageNumber)
                    .putExtra(EXTRA_HIGHLIGHT, floatArrayOf(area.left, area.top, area.right, area.bottom))
            )
    }
}
