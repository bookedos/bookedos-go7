// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ComponentCallbacks2
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.util.TypedValue
import android.net.Uri
import android.os.Bundle
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.bookedos.reader.data.Chapters
import com.bookedos.reader.data.Db
import com.bookedos.reader.data.BookIndex
import com.bookedos.reader.data.Pages
import com.bookedos.reader.data.PdfView
import com.bookedos.reader.data.Prefs
import com.bookedos.reader.data.ReadingTime
import com.bookedos.reader.data.StatusFacts
import com.bookedos.reader.data.StatusItem
import com.bookedos.reader.data.StatusLayout
import com.bookedos.reader.data.Typography
import com.bookedos.reader.dict.Dictionary
import com.bookedos.reader.engine.Book
import com.bookedos.reader.epd.DeviceBackend
import com.bookedos.reader.epd.EpdBridgeBackend
import com.bookedos.reader.epd.PlainBackend
import com.bookedos.reader.epd.UpdateQuality
import org.json.JSONArray
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The reading screen: one page filling the glass, nothing else until asked.
 *
 * Tap the right side for the next page, the left for the previous, the middle for the menu. The
 * volume and page keys turn pages. Long-press a word to select it and drag to extend; the bar
 * that appears offers highlight, note, dictionary, copy and search.
 *
 * The engine lives on its own thread. The UI posts work and receives bitmaps; it never blocks on
 * the engine. Three pages are kept as bitmaps (previous, current, next) and the next one is rendered
 * as soon as the current is on screen, which is what makes a page turn feel immediate. A page comes
 * with what a turn needs at once: its links (a tap is answered without a trip to the engine), its
 * highlights and search hits, and for a fixed page the viewport it was rendered for.
 *
 * Panel policy is separate from rendering: a page that lands is painted by the daemon's own settled
 * repaint of the new frame (a partial in the app's quality waveform, as for any app), and every N
 * turns the daemon is asked for a flash-clean so ghosting does not build up. Asking for a GC16
 * partial of the whole page as well is what made every tap turn flash (EpdBridgeBackend.wouldFlash).
 * Each clean has one owner: a jump cleans with its page, a dialog's answer leaves it to the dialog's
 * clean (PanelClean), held until the page it asked for has landed, and changes made under a sheet (the
 * Text panel, PDF View) are cleaned once, when the sheet closes, never while it is up. Without the
 * daemon the standard Android path applies and the app asks for nothing.
 */
class ReaderActivity : Activity(), ScreenCleans.CleansItself {

    private lateinit var db: Db
    private lateinit var prefs: Prefs
    private lateinit var backend: DeviceBackend
    private lateinit var record: Db.Book
    private lateinit var page: PageView
    private lateinit var root: FrameLayout
    private lateinit var chrome: LinearLayout
    private lateinit var selectionBar: LinearLayout
    private lateinit var searchBar: LinearLayout
    private var sheet: View? = null

    private val engineThread = HandlerThread("engine").apply { start() }
    private val engine = Handler(engineThread.looper)
    private val main = Handler(Looper.getMainLooper())
    private var book: Book? = null
    /** engine thread: the book it opened, closed when the screen goes (even one that opened after the screen went) */
    private var opened: Book? = null

    private var typo = Typography()
    private var pdfView = PdfView()
    private var pageIndex = 0
    private var pageCount = 0
    private var turnsSinceClean = 0
    /** where each chapter starts in the current layout, for the status line; rebuilt by relayout */
    private var chapters = Chapters.NONE
    /** bumps on relayout (and on close); stale renders are dropped. Read on the engine thread too, to skip stale jobs. */
    @Volatile private var generation = 0
    private val cache = LinkedHashMap<Int, Rendered>(4, 0.75f, true)
    /** the page on the glass; never recycled while it is there, cache or no cache */
    private var shown: Rendered? = null
    private var inflight: Book.Abort? = null

    // fixed-layout viewport of the page on screen (from its Rendered): scale in px per point, the pan in px
    private var scale = 1f; private var offX = 0f; private var offY = 0f
    private var cropBox: RectF? = null

    // selection state, page points
    private var selA: PointF? = null; private var selB: PointF? = null
    private var selText = ""; private var selQuads: List<RectF> = emptyList()

    // search
    private var searchNeedle = ""

    private var openedAt = 0L
    private var turnAt = 0L; private var turnFromCache = false

    /**
     * A page as rendered, with what it takes to use it at once: its [links] in page points, its [overlays] (null when
     * they were not ready), the engine [layout] it belongs to, the [top] of the page between the status bands it was laid
     * out for (where it is drawn), and for a fixed page the viewport it was rendered for (scale, crop box, where it sits in
     * the view, the pan it had). The prefetched neighbour of a PDF used to be thrown away on every turn because none of
     * this was kept with it.
     */
    private class Rendered(
        val index: Int, val layout: Int, val bitmap: Bitmap, val links: List<Book.LinkHit>, val overlays: Overlays?, var top: Int,
        val scale: Float = 1f, val box: RectF? = null, val ox: Float = 0f, val oy: Float = 0f, val panX: Float = 0f, val panY: Float = 0f,
        /** the bitmap is inverted for a dark page (renderPage): PageView draws it as it is then */
        val inverted: Boolean = false,
    )

    /** A page's highlights and search hits in page points, as of highlight [version] and search [needle]. */
    private class Overlays(val version: Int, val needle: String, val highlights: List<Pair<RectF, Db.Highlight>>, val hits: List<RectF>)

    /** A place in the book: the words it starts with, and the screen it is in a layout of [count] screens. */
    private class Place(val anchor: String, val page: Int, val count: Int)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        builtDark = Prefs(this).darkMode
        Design.setDark(builtDark)
        openedAt = SystemClock.elapsedRealtime()
        db = Db.of(this); prefs = Prefs(this)
        backend = panelFor?.invoke(this) ?: EpdBridgeBackend(this).let { if (it.fastPathAvailable) it else { it.close(); PlainBackend() } }
        val id = intent.getLongExtra(EXTRA_BOOK, -1)
        val rec = db.book(id)
        if (rec == null || !File(rec.path).exists()) { PanelClean.toast(this, "That book is no longer on the device."); finish(); return }
        record = rec
        prefs.lastBook = rec.id
        typo = Typography.fromJson(rec.typography) ?: prefs.typography
        pdfView = PdfView.fromJson(rec.pdfView)

        // the page is the whole panel: no status or navigation bar while reading (swipe from an edge brings them back briefly)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars()); systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        root = FrameLayout(this)
        page = PageView(this).apply { layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT) }
        page.progress = if (prefs.showProgressLine) 0f else -1f
        bands = PageView.bands(prefs.statusLayout); page.contentTop = bands.top.toFloat(); shownTop = bands.top
        root.addView(page)
        chrome = buildChrome().apply { visibility = View.GONE }
        topBar = buildTopBar(); root.addView(topBar)
        root.addView(chrome)
        selectionBar = buildSelectionBar().apply { visibility = View.GONE }
        root.addView(selectionBar)
        searchBar = buildSearchBar().apply { visibility = View.GONE }
        root.addView(searchBar)
        setContentView(root)
        Eink.insetForStatusBar(root, keepRoom = false)
        page.setOnTouchListener { _, e -> onPageTouch(e) }

        // open on the engine thread, under the book's own stylesheet (the engine reads it at open); layout waits for the view's size
        val t = typo.copy(); val dpi = resources.displayMetrics.densityDpi
        engine.post {
            val b = try { openBook(File(rec.path), t) } catch (e: Exception) {
                main.post { PanelClean.toast(this, "Could not open: ${e.message ?: e.javaClass.simpleName}", long = true); finish() }; return@post
            }
            b.pixelsPerPoint = dpi / 72f
            opened = b
            placeSaved()
            main.post { if (!isDestroyed) { previewFirst(b); book = b; relayout(restore = true) } }
        }
    }

    // ------------------------------------------------------------------ layout and paging

    /** Engine thread: layouts the engine has made that changed the pages (a count), and the place the last relayout found. */
    private var engineLayout = 0
    private var enginePlace = Place("", 0, 0)
    /**
     * Engine thread: the words a run of relayouts that keep the reader's page returns to (the Text panel's changes, a
     * status line change), taken from the page on screen at the first of them and kept until the reader moves (turn,
     * goTo). Taken afresh at each change, the place crept back a little every time: each relayout lands on the page
     * where those words start, and that page begins earlier than they do (sweep, 2026-09-28).
     */
    private var burstPlace: Place? = null
    /** The engine layout the page on screen (pageIndex of pageCount) belongs to. */
    private var shownLayout = 0
    /** a relayout has been asked for and its page has not landed yet */
    private var relayoutPending = false

    /**
     * Lay the book out for the current viewport and typography. [restore] returns to the saved position (a fresh
     * open); [keepCurrent] returns to the page on screen now, by its text anchor, taken from the layout that page
     * belongs to just before the new one replaces it (the saved token lags the screen by the save delay, so it is not
     * used for this). [clean] asks for a clean with the new page; the Text panel passes false, since its changes are
     * cleaned once, when it closes.
     */
    private fun relayout(restore: Boolean, keepCurrent: Boolean = false, clean: Boolean = true) {
        // the bands first, before the book is needed: the layout and the render read them, so they always say what the
        // book is laid out (or about to be laid out) for. A page on the glass stays where its own bands put it, under its
        // own line, until the page laid out for these lands (present), and the page/view maps go by it: moved now, it
        // showed shifted under the old line until then (a frame of its own). With none there, nothing is moved.
        val layout = prefs.statusLayout
        bands = PageView.bands(layout)
        val area = bookArea; val w = area.width(); val h = area.height()
        if (shown == null) { shownTop = area.top; page.contentTop = area.top.toFloat() }
        val b = book ?: return
        // No size yet (the window was never laid out: the screen off at start, 09-21): wait for one. This used to
        // return for good, leaving the page blank and every pause saving page 0 over the real place.
        if (w <= 0 || h <= 0) { relayoutWhenSized(restore, keepCurrent, clean); return }
        val gen = newPages()
        relayoutPending = true
        val current = pageIndex; val oldCount = pageCount; val seen = shownLayout
        val t = typo.copy()
        // Only when something on the status line shows it. 21c walked the outline only with "Time left in chapter" on;
        // walking it on every open delays the first page by that walk, and loadOutline on the single-file HTML formats
        // (MOBI, FB2, TXT, HTML) has not been tried on the device.
        // Turning either item on goes through the status sheet, which lays the book out again and builds them.
        val wantChapters = wantsChapters(layout)
        chaptersWanted = wantChapters
        engine.post {
            // A newer relayout is queued behind this one and does all of this for the latest settings: a burst of taps
            // in the Text panel costs the layout already running and one more, not one each.
            if (gen != generation) return@post
            // What to come back to, in text. When the page on screen is not from the layout the engine has now (an
            // earlier relayout ran but its page never landed, a tap later), its number means nothing here: the place
            // that relayout found stands in. Reading page 100 of the new layout as "page 100" moved the book by pages.
            val behind = seen != engineLayout
            val from = when {
                behind -> enginePlace
                keepCurrent && oldCount > 0 -> burstPlace?.let { Place(it.anchor, current, oldCount) }
                    ?: Place(b.pageAnchor(current), current, oldCount).also { if (it.anchor.isNotBlank()) burstPlace = it }
                restore || oldCount <= 0 -> Place(record.anchor, record.page, record.pageCount)
                else -> Place("", current, oldCount)
            }
            val changed = b.layout(w, h, t)
            if (changed) { engineLayout++; anchorPages.clear(); bookmarksPlaced.clear(); bookmarksMissed.clear() }
            val count = b.pageCount
            val guess = Pages.rescale(from.page, from.count, count)
            val idx = (if (b.isReflowable && from.anchor.isNotBlank() && (changed || count != from.count)) b.locate(from.anchor, guess).let { if (it >= 0) it else guess }
                else guess).coerceIn(0, (count - 1).coerceAtLeast(0))
            enginePlace = Place(from.anchor.ifBlank { if (b.isReflowable && count > 0) b.pageAnchor(idx) else "" }, idx, count)
            val layoutId = engineLayout
            val token = try { b.tokenFor(idx) } catch (_: Exception) { -2L }
            // the chapter starts in this layout, once, here: a page turn only looks them up (Chapters)
            val c0 = SystemClock.elapsedRealtime()
            val ch = if (!wantChapters) Chapters.NONE else try { Chapters.of(b.toc().map { it.title to it.page }) } catch (_: Exception) { Chapters.NONE }
            Log.d(TAG, "relayout ${t.fontSize} pt${if (behind) " (after one that did not land)" else ""}: anchor='${from.anchor.take(30)}' guess=$guess -> page $idx of $count, contents ${if (!wantChapters) "not needed" else if (ch.isEmpty) "none" else "resolved"} in ${SystemClock.elapsedRealtime() - c0} ms")
            main.post {
                if (gen != generation) return@post
                relayoutPending = false
                // Nothing moved: the same layout, the same page, already on the glass. The cache is kept and nothing is
                // rendered or cleaned for it (a layout that did nothing used to recycle every page and flash the same one).
                val quiet = !changed && b.isReflowable && !restore && layoutId == shownLayout && idx == pageIndex && count == pageCount && shown?.index == idx && wanted < 0
                shownLayout = layoutId
                pageCount = count; pageIndex = idx; chapters = ch
                if (quiet) {
                    // the page on the glass and the neighbours kept are the same for these bands: drawn where they put them
                    shownTop = area.top; page.contentTop = area.top.toFloat(); shown?.top = area.top; for (c in cache.values) c.top = area.top
                    updateStatus()
                    overlaysFollowPage()
                    prefetching.clear()   // a prefetch posted before this relayout is dropped by its generation
                    if (clean || cleanOnLanding) cleanPage()
                    prefetch(1)
                    // the same pages: an index already built still holds; one being built was dropped with the old generation
                    if (indexWanted) startIndex()
                    return@post
                }
                if (b.isReflowable) ensureTextCount(b, count)
                bookIndex = null                     // the old layout's page numbers
                if (indexWanted) startIndex()        // someone is waiting for it: built again for these pages
                clearCache()
                // bookmarks from another layout are looked for before the page is rendered, so it lands with its ribbon:
                // looked for after, the ribbon came a frame after the page
                placeBookmarks()
                // the preview of this very page is on the glass with its clean: this one lands quietly (the daemon's settle
                // paints whatever differs, the status line's numbers, a highlight's underline)
                val quietOverPreview = previewToken >= 0 && previewToken == token
                Log.i(TAG, "preview: the full layout's page ${if (quietOverPreview) "is the preview's: lands with no update of its own" else if (previewToken >= 0) "differs from the preview's" else "lands as usual"}")
                previewToken = -1L
                landingOverPreview = quietOverPreview
                show(idx, clean = clean && !quietOverPreview)
                // a turn pressed meanwhile, made now that there are pages to turn
                if (turnsWaiting != 0) { val d = turnsWaiting; turnsWaiting = 0; main.post { if (!isDestroyed) turn(d) } }
            }
        }
    }

    /** The saved place's token the preview showed, until the full layout's page lands (-1: none). */
    @Volatile private var previewToken = -1L
    /** The status line the preview went out with. */
    private var previewStatus: Map<StatusItem, String>? = null
    /** Turns pressed while the preview was up, before the book's layout landed (+ forward, - back). */
    private var turnsWaiting = 0
    /** The next page presented is the full layout's page over its own preview: no update of its own. */
    private var landingOverPreview = false
    /** The preview's bitmap on the glass, recycled when the first real page replaces it. */
    private var previewBitmap: Bitmap? = null

    /**
     * Main thread, at a fresh open of a reflowable book: the page it was left on, drawn from a layout of its chapter
     * alone (ReflowBook.preview), on the glass with the open's clean before the whole book is laid out (the owner,
     * 2026-11-14: "when opening an epub it takes a few seconds to render the text"; the whole layout is 0.9 s of the
     * open). The page and the touch wait for that layout as before (book stays unset for touch until it lands, relayout
     * runs right behind on the engine thread). The status line is the one saved when the book was left on this page,
     * with the clock and battery as they are now. Nothing is shown when the page size, the type or the place differ.
     */
    private fun previewFirst(b: Book) {
        if (b !is com.bookedos.reader.engine.layout.ReflowBook || record.pageCount <= 0 || record.token < 0 || shown != null) {
            if (b is com.bookedos.reader.engine.layout.ReflowBook) Log.i(TAG, "preview: none (saved pages ${record.pageCount}, token ${record.token}, page shown ${shown != null})")
            return
        }
        val area = bookArea; val w = area.width(); val h = area.height()
        if (w <= 0 || h <= 0) {
            // the first open after the app starts: no size yet. Asked again with the first layout, ahead of the relayout's
            // own wait for it (listeners run in the order added), so the preview is still the engine's first job
            page.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                override fun onLayoutChange(v: View, l: Int, tp: Int, r: Int, bt: Int, ol: Int, ot: Int, or: Int, ob: Int) {
                    if (bookArea.width() <= 0 || bookArea.height() <= 0) return
                    page.removeOnLayoutChangeListener(this)
                    if (!isDestroyed && shown == null) previewFirst(b)
                }
            })
            return
        }
        val t = typo.copy(); val token = record.token; val dark = prefs.darkMode; val t0 = SystemClock.elapsedRealtime()
        engine.post {
            val pv = try { b.preview(w, h, t, token) } catch (e: Exception) { Log.w(TAG, "preview failed: $e"); null }
                ?: run { Log.i(TAG, "preview: none, no page of its chapter starts at the saved place (another size or type)"); return@post }
            val keep = if (dark) pv.pictures.map { r -> Rect(r.left.toInt(), r.top.toInt(), (r.right + 0.5f).toInt(), (r.bottom + 0.5f).toInt()) } else emptyList()
            val bmp = inverted(pv.bitmap, dark, keep)
            main.post {
                // the real page came first after all, or the screen went: nothing to show
                if (isDestroyed || shown != null || bookArea != area) { Log.i(TAG, "preview: dropped (page shown ${shown != null}, area $area now $bookArea)"); bmp.recycle(); return@post }
                previewToken = token; previewBitmap = bmp
                shownTop = area.top; page.contentTop = area.top.toFloat()
                page.bitmapInverted = dark; page.bitmap = bmp; page.dark = dark
                savedStatus(token)?.let { page.setStatus(prefs.statusLayout, it) }
                previewStatus = page.statusTexts
                requestPageUpdate(owedClean())
                Log.i(TAG, "preview: the page on screen ${SystemClock.elapsedRealtime() - openedAt} ms after open (its chapter laid out and drawn in ${SystemClock.elapsedRealtime() - t0} ms)")
            }
        }
    }

    /** The status line as last drawn for this book at the page with [token], with the clock and battery of now; or null. */
    private fun savedStatus(token: Long): Map<StatusItem, String>? {
        val s = getSharedPreferences(STATUS_PREFS, MODE_PRIVATE).getString("b${record.id}", null) ?: return null
        val lines = s.split('\n')
        if (lines.firstOrNull() != "$token|${prefs.statusLayout.hashCode()}") return null
        val out = HashMap<StatusItem, String>()
        for (l in lines.drop(1)) { val i = l.indexOf('\t'); if (i <= 0) continue; val k = try { StatusItem.valueOf(l.substring(0, i)) } catch (_: Exception) { continue }; out[k] = l.substring(i + 1) }
        if (StatusItem.CLOCK in out) out[StatusItem.CLOCK] = StatusLayout.clockText()
        if (StatusItem.BATTERY in out) out[StatusItem.BATTERY] = PageView.battery(this)
        return out
    }

    /** The status line drawn now, under the place being saved ([savedStatus]); from the save, on the engine thread. */
    private fun saveStatus(token: Long) {
        val texts = page.statusTexts
        if (texts.isEmpty()) return
        val sb = StringBuilder("$token|${prefs.statusLayout.hashCode()}")
        for ((k, v) in texts) if ('\n' !in v) sb.append('\n').append(k.name).append('\t').append(v)
        getSharedPreferences(STATUS_PREFS, MODE_PRIVATE).edit().putString("b${record.id}", sb.toString()).apply()
    }

    /** A relayout waiting for the page to have a size; the one-shot listener that brings it. */
    private var sizeWait: View.OnLayoutChangeListener? = null
    private fun relayoutWhenSized(restore: Boolean, keepCurrent: Boolean, clean: Boolean) {
        sizeWait?.let { page.removeOnLayoutChangeListener(it) }
        val l = object : View.OnLayoutChangeListener {
            override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or: Int, ob: Int) {
                if (bookArea.width() <= 0 || bookArea.height() <= 0) return
                page.removeOnLayoutChangeListener(this); sizeWait = null
                // after this layout pass rather than inside it
                main.post { if (!isDestroyed) relayout(restore, keepCurrent, clean) }
            }
        }
        sizeWait = l; page.addOnLayoutChangeListener(l)
    }

    /**
     * The pages are about to change (a relayout, another PDF view): every job posted for the old ones is dropped by its
     * generation, and a search in progress, which counts the old screens, stops (Next starts it again). The new generation.
     */
    private fun newPages(): Int {
        if (searching) { stopSearch(); searchLabel.text = "\"$searchNeedle\"" }
        return ++generation
    }

    /** Every cached page goes (a new layout or viewport), except the one on the glass until its successor lands. */
    private fun clearCache() {
        for (r in cache.values) drop(r)
        cache.clear(); prefetching.clear()
    }

    /** Recycles [r]'s bitmap unless it is the one on the glass. */
    private fun drop(r: Rendered) { if (r !== shown) pictures.release(r.bitmap) }

    /** The page the screen waits for (-1: none) and how to present it when it lands. Read by the engine to skip the rest. */
    @Volatile private var wanted = -1
    private var wantedClean = false; private var wantedDirection = 1
    /**
     * The neighbours being prefetched: a turn onto one waits for it instead of rendering it a second time. Two at most,
     * one each side, since onStart draws both again after [dropNeighbours] (follow-up, 2026-09-26).
     */
    private val prefetching = HashSet<Int>(4)
    /** the way the last page shown was turned (1 on, -1 back): the neighbour prefetched first after [dropNeighbours] */
    private var lastDirection = 1

    /** Put page [idx] on the glass, rendering it if it is not cached, then prefetch its neighbour. */
    private fun show(idx: Int, clean: Boolean = false, direction: Int = 1) {
        val b = book ?: return
        if (pageCount <= 0) return
        pageIndex = idx.coerceIn(0, pageCount - 1)
        lastDirection = direction
        val cached = cache[pageIndex]
        if (cached != null) { wanted = -1; turnFromCache = true; present(cached, clean); prefetch(direction); return }
        turnFromCache = false
        wanted = pageIndex; wantedClean = clean; wantedDirection = direction
        // the neighbour is already on its way: it is presented when it lands (landed), not rendered twice
        if (pageIndex in prefetching) return
        inflight?.abort()
        val abort = Book.Abort(); inflight = abort
        val target = pageIndex; val gen = generation; val area = bookArea; val view = pdfView.copy(); val panX = offX; val panY = offY
        val ver = overlayVersion; val needle = searchNeedle; val dark = prefs.darkMode
        val t0 = SystemClock.elapsedRealtime()
        engine.post {
            // Turned past before its turn came (quick presses, or a busy engine): not rendered at all. the engine's HTML
            // renderer does not stop for an abort, so each page skipped in an EPUB used to be rendered in full first.
            if (gen != generation || target != wanted) return@post
            val r = try { renderPage(b, target, abort, area, view, panX, panY, ver, needle, dark) } catch (e: Exception) { Log.w(TAG, "render $target failed: $e"); null }
            main.post {
                // an aborted render is partial (a PDF's interpreter stops quietly): never cached, never shown
                if (gen != generation || r == null || abort.aborted) {
                    r?.bitmap?.recycle()
                    // failed: the page on the glass stays, and a dialog's clean held for the new one goes over it, and a
                    // sheet that asked for it goes as its X would take it
                    if (r == null && gen == generation && target == wanted) { wanted = -1; releaseDialogClean(); jumpCameToNothing() }
                    return@post
                }
                if (target == wanted) Log.i(TAG, "page $target rendered in ${SystemClock.elapsedRealtime() - t0} ms")
                landed(r)
            }
        }
    }

    /** A render or a prefetch has come back: cached, and on the glass if it is the page the screen waits for. */
    private fun landed(r: Rendered) {
        putCache(r.index, r)
        if (r.index == wanted) { wanted = -1; present(r, wantedClean); prefetch(wantedDirection) }
    }

    private fun putCache(idx: Int, r: Rendered) {
        cache.remove(idx)?.let { if (it !== r) drop(it) }
        cache[idx] = r
        // the oldest goes, never the page on the glass: recycled under the view, its next redraw was a white page
        while (cache.size > 3) { val k = cache.entries.firstOrNull { it.value !== shown }?.key ?: break; cache.remove(k)?.let { drop(it) } }
    }

    private fun prefetch(direction: Int) {
        val b = book ?: return
        val next = pageIndex + direction
        if (next < 0 || next >= pageCount || cache.containsKey(next) || next in prefetching) return
        val gen = generation; val area = bookArea; val view = pdfView.copy(); val ver = overlayVersion; val needle = searchNeedle; val dark = prefs.darkMode
        prefetching.add(next)
        engine.post {
            // at rest: a turn resets a fixed page's pan, so the neighbour is rendered the way a turn will show it
            val r = if (gen != generation) null else try { renderPage(b, next, null, area, view, 0f, 0f, ver, needle, dark) } catch (_: Exception) { null }
            main.post {
                if (gen != generation) { r?.bitmap?.recycle(); return@post }
                prefetching.remove(next)
                when {
                    r == null -> if (next == wanted) show(next, wantedClean, wantedDirection)   // it failed: render it on demand after all
                    cache.containsKey(next) -> r.bitmap.recycle()
                    else -> landed(r)
                }
            }
        }
    }

    /**
     * Engine thread. A reflowed page is exactly the view; a fixed page is fitted or zoomed as [view] says in [area],
     * panned by [panX], [panY]. Its links and (when ready without a search) its overlays come with it. Everything it
     * reads of the screen is handed over from the main thread when the job is posted.
     */
    private fun renderPage(b: Book, idx: Int, abort: Book.Abort?, area: Rect, view: PdfView, panX: Float, panY: Float, ver: Int, needle: String, dark: Boolean): Rendered {
        val links = try { b.links(idx) } catch (_: Exception) { emptyList() }
        val overlays = try { overlaysOn(b, idx, ver, needle, quick = true) } catch (_: Exception) { null }
        if (b.isReflowable) {
            val keep = if (dark) (try { b.pictures(idx) } catch (_: Exception) { emptyList() }).map { r ->
                val k = b.pixelsPerPoint
                android.graphics.Rect((r.left * k).toInt(), (r.top * k).toInt(), (r.right * k + 0.5f).toInt(), (r.bottom * k + 0.5f).toInt())
            } else emptyList()
            return Rendered(idx, engineLayout, inverted(b.render(idx, b.pixelsPerPoint, null, abort), dark, keep), links, overlays, area.top, inverted = dark)
        }
        val vw = area.width(); val vh = area.height()
        val full = b.pageSize(idx)
        val box = if (view.crop) (b.contentBox(idx)?.also { it.inset(-4f, -4f) } ?: full) else full
        val fit = when (view.mode) { "fit-width" -> vw / box.width(); else -> min(vw / box.width(), vh / box.height()) }
        val s = if (view.mode == "zoom") fit * view.zoom else fit
        // the visible window, in page points, centred when the page is smaller than the view
        val pw = box.width() * s; val ph = box.height() * s
        val ox = if (pw <= vw) (vw - pw) / 2f else -panX.coerceIn(0f, pw - vw)
        val oy = if (ph <= vh) (vh - ph) / 2f else -panY.coerceIn(0f, ph - vh)
        val clip = RectF(box.left - ox / s, box.top - oy / s, box.left + (vw - ox) / s, box.top + (vh - oy) / s)
        clip.intersect(box.left - 1f, box.top - 1f, box.right + 1f, box.bottom + 1f)
        Log.d(TAG, "fixed page $idx mode=${view.mode} crop=${view.crop} s=$s box=$box view=${vw}x$vh page=${pw.toInt()}x${ph.toInt()} pan=($panX,$panY) o=($ox,$oy) clip=$clip")
        val part = b.render(idx, s, clip, abort)
        val out = Bitmap.createBitmap(vw, vh, Bitmap.Config.ARGB_8888)
        out.eraseColor(0xFFFFFFFF.toInt())
        android.graphics.Canvas(out).drawBitmap(part, max(ox, 0f), max(oy, 0f), null)
        part.recycle()
        return Rendered(idx, engineLayout, inverted(out, dark), links, overlays, area.top, s, box, ox, oy, panX, panY, inverted = dark)
    }

    /**
     * Engine thread. A dark page's bitmap inverted here, once per render, instead of at every draw through the view's
     * colour filter and, for the picture a panel request carries, in software on the main thread (40 to 60 ms of the
     * turn's frame, measured 2026-10-16). Each channel becomes 255 minus itself, exactly what the filter computed, so
     * the page looks as it did. A bitmap that cannot be written is copied first.
     */
    private var invertBuf: IntArray? = null
    private fun inverted(bm: Bitmap, dark: Boolean, keep: List<android.graphics.Rect> = emptyList()): Bitmap {
        if (!dark) return bm
        val m = if (bm.isMutable) bm else (bm.copy(Bitmap.Config.ARGB_8888, true) ?: return bm).also { bm.recycle() }
        val w = m.width; val h = m.height
        val px = invertBuf?.takeIf { it.size >= w * h } ?: IntArray(w * h).also { invertBuf = it }
        m.getPixels(px, 0, w, 0, 0, w, h)
        for (i in 0 until w * h) px[i] = px[i] xor 0x00FFFFFF
        // the book's pictures keep their own tones (2026-11-04): inverted back where they are drawn
        for (r in keep) {
            val l = r.left.coerceIn(0, w); val rt = r.right.coerceIn(0, w); val t = r.top.coerceIn(0, h); val bt = r.bottom.coerceIn(0, h)
            for (y in t until bt) { var i = y * w + l; val e = y * w + rt; while (i < e) { px[i] = px[i] xor 0x00FFFFFF; i++ } }
        }
        m.setPixels(px, 0, w, 0, 0, w, h)
        return m
    }
    private var viewOx = 0f; private var viewOy = 0f
    /** where the page on the glass is drawn: the top of the page between the status bands it was laid out for */
    private var shownTop = 0

    /** Page points to view pixels for the page on screen. */
    private fun toView(r: RectF): RectF {
        val b = book ?: return r
        val dy = shownTop
        return if (b.isReflowable) RectF(r.left * b.pixelsPerPoint, r.top * b.pixelsPerPoint + dy, r.right * b.pixelsPerPoint, r.bottom * b.pixelsPerPoint + dy)
        else { val box = cropBox ?: RectF(); RectF((r.left - box.left) * scale + viewOx, (r.top - box.top) * scale + viewOy + dy, (r.right - box.left) * scale + viewOx, (r.bottom - box.top) * scale + viewOy + dy) }
    }
    private fun toPage(x: Float, y: Float): PointF {
        val b = book ?: return PointF(x, y)
        val yy = y - shownTop
        return if (b.isReflowable) PointF(x / b.pixelsPerPoint, yy / b.pixelsPerPoint)
        else { val box = cropBox ?: RectF(); PointF((x - viewOx) / scale + box.left, (yy - viewOy) / scale + box.top) }
    }

    /** A sheet was closed before the page it changed had landed: that page brings the clean. */
    private var cleanOnLanding = false
    /** Something changed under a sheet (the Text panel, PDF View, a clean that fell due): one clean when it is closed. */
    private var sheetDirty = false

    private fun present(r: Rendered, clean: Boolean) {
        // the sheet whose row asked for a page goes in the frame of the page that lands (jumpFromSheet), before anything
        // below asks whether a sheet is up: the page's clean goes with it, not to a close still to come
        sheetLeaving?.let { s -> sheetLeaving = null; if (sheet === s) { sheet = null; root.removeView(s) } }
        val old = shown
        val samePage = old != null && old.index == r.index && old.layout == r.layout
        shown = r
        // the viewport this page was rendered for: overlays, taps and the selection map through it; and the bands it was
        // laid out for, which move the page (and the line, updateStatus) only now, with it
        scale = r.scale; cropBox = r.box; viewOx = r.ox; viewOy = r.oy; offX = r.panX; offY = r.panY
        shownTop = r.top; page.contentTop = r.top.toFloat()
        page.bitmapInverted = r.inverted
        page.bitmap = r.bitmap
        previewBitmap?.let { if (it !== r.bitmap) it.recycle() }; previewBitmap = null
        if (old != null && old !== r && cache.values.none { it === old }) pictures.release(old.bitmap)
        page.bookmarked = bookmarkOn(db.bookmarksOf(record.id), pageIndex) != null
        page.dark = prefs.darkMode
        noteFurthest()
        updateStatus()
        page.progress = progressAt()
        page.pageLabel = ""
        page.selection = emptyList(); selA = null; selB = null; selectionBar.visibility = View.GONE
        // The page's underlines, search boxes and highlight tap targets go on the glass with it, in the same frame: from
        // its render when that brought them, else none until the engine answers. Never the last page's: they were drawn
        // under other words until then, and a tap on one opened (and could delete) a highlight on another page.
        val o = r.overlays?.takeIf { fresh(it) }
        val keep = overlaysShown
        when {
            o != null -> showOverlays(o)
            samePage && keep != null -> showOverlays(keep)
            else -> clearOverlays()
        }
        if (o == null) loadOverlays()
        // panel: this app owns its page refresh (2026-09-22). Every turn, from a tap, a swipe or a side button,
        // gets the daemon's quality update of the page (no flash: button turns looked right that way, measured as one
        // GC16 partial per turn), and "Flash-clean the page" (every N turns, this app's setting) is the only periodic
        // flash, light or dark. The daemon's own every-10 clean stands aside for this app, and it now holds this request
        // through a side-button page hold instead of dropping it. Dark pages no longer flash on every turn: that was the
        // "refreshes every time" on tap turns (dark mode forced CLEAN each turn; button turns dropped it).
        turnsSinceClean++
        val every = prefs.cleanEvery
        val periodic = every > 0 && turnsSinceClean >= every
        var wantClean = clean || (cleanOnLanding && sheet == null) || periodic
        // the page a dialog's answer asked for: the dialog's clean, held for it (PanelClean.hold), is this page's one
        // clean, the periodic one included, so the count starts again
        if (dialogJump && sheet == null) { if (wantClean) cleanOnLanding = false; wantClean = false; turnsSinceClean = 0 }
        // under a sheet a clean would flash the sheet as well: it is owed to the sheet's close instead (dismissSheet)
        if (wantClean && sheet != null) sheetDirty = true
        // the periodic clean on dark pages is the white flash (2026-10-09: the grey clean did not clear the leftovers
        // of the plain turns before it, "the flashes arent actually cleaning"); every other clean keeps the palette's own
        val q = if (wantClean && sheet == null) (if (periodic && prefs.darkMode) UpdateQuality.FLASH else owedClean()) else UpdateQuality.TEXT
        if (q != UpdateQuality.TEXT) cleanOnLanding = false
        // TEXT over the whole page is not posted (EpdBridgeBackend.wouldFlash): the daemon flashed it, which was the
        // flash on every tap turn. The settled repaint of the new frame paints the page, as for a side-button turn.
        // the full layout's page over its own preview: the same pixels are on the glass already, cleaned; asking again was a
        // second whole-page update of the same page (the status line's own changes go as they always do)
        // Its status line saying something the preview's did not (no line saved for that page, the minute moved on): the
        // page's usual update, the dark table's whole-page one. Not the two strips as partials: the daemon joined them into
        // one box the size of the screen and sent it as a light-table full pass (white text ghosts on a dark page)
        val overPreview = landingOverPreview && page.statusTexts == previewStatus
        if (landingOverPreview) previewStatus = null
        landingOverPreview = false
        val posted = if (overPreview) false else requestPageUpdate(q)
        releaseDialogClean()
        saveProgressSoon()
        if (openedAt > 0) { Log.i(TAG, "first page on screen ${SystemClock.elapsedRealtime() - openedAt} ms after open"); openedAt = 0 }
        if (turnAt > 0) { Log.i(TAG, "turn to ${pageIndex + 1}/$pageCount ${if (turnFromCache) "from cache" else "rendered"} in ${SystemClock.elapsedRealtime() - turnAt} ms, ${q.name}${if (posted) " requested" else " left to the settle"}"); turnAt = 0 }
    }

    /** One whole-screen clean now; with a sheet over the page, when the sheet is closed (a clean would flash it). */
    private fun cleanPage() {
        if (sheet != null) { sheetDirty = true; return }
        cleanOnLanding = false
        requestPageUpdate(owedClean())
    }

    /** the highlights drawn on this page, in view coordinates, with their records */
    private var highlightRects: List<Pair<RectF, Db.Highlight>> = emptyList()
    /** what the page shows now, in page points (so a re-render of the same page can place it again at once) */
    private var overlaysShown: Overlays? = null
    /** bumps whenever a highlight is added, deleted or given a note: overlays from before are stale */
    private var overlayVersion = 0

    private fun fresh(o: Overlays) = o.version == overlayVersion && o.needle == searchNeedle

    private fun showOverlays(o: Overlays) {
        overlaysShown = o
        highlightRects = o.highlights.map { toView(it.first) to it.second }
        val hl = highlightRects.map { it.first }
        if (hl != page.highlights) page.highlights = hl
        val hits = o.hits.map { toView(it) }
        if (hits != page.searchHits) page.searchHits = hits
    }

    /**
     * A relayout that moved nothing kept the page on the glass, but other bands of the same height draw it higher or
     * lower (contentTop): the underlines, search boxes, highlight tap targets and the selection, in view pixels, are
     * placed again from page points. They stayed where they were, off the words, until the next turn. The page's
     * overlays asked for before the relayout were dropped with its generation: asked for again.
     */
    private fun overlaysFollowPage() {
        val o = overlaysShown
        if (o != null) showOverlays(o)
        if (o == null || !fresh(o)) loadOverlays()
        if (selA != null) { page.selection = selQuads.map { toView(it) }; positionSelectionBar() }
    }

    private fun clearOverlays() {
        overlaysShown = null; highlightRects = emptyList()
        if (page.highlights.isNotEmpty()) page.highlights = emptyList()
        if (page.searchHits.isNotEmpty()) page.searchHits = emptyList()
    }

    /** Tapping a highlighted passage: a small popup to edit its note or delete it. */
    private fun highlightPopup(h: Db.Highlight, at: RectF) {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Design.dp(context, 48f), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = (if (at.top > Design.dp(context, 88f)) at.top - Design.dp(context, 66f) else at.bottom + Design.dp(context, 18f)).toInt() }
            background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = Design.dpf(context, 12f); setColor(Design.PAPER); setStroke(Design.dp(context, 1.5f), Design.INK) }
            setPadding(Design.dp(context, 4f), 0, Design.dp(context, 4f), 0)
            fun item(label: String, f: () -> Unit) = addView(Design.text(context, label, 14.5f, 500).apply { gravity = Gravity.CENTER; setPadding(Design.dp(context, 16f), 0, Design.dp(context, 16f), 0); layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT); isClickable = true; setOnClickListener { f() } })
            fun rule() = addView(View(context).apply { setBackgroundColor(Design.OUTLINE); layoutParams = LinearLayout.LayoutParams(Design.dp(context, 1f), Design.dp(context, 24f)) })
            item(if (h.note.isBlank()) "Add note" else "Edit note") { closeSheet(); editHighlight(h) }; rule()
            // the popup goes as its X takes it (on dark pages its box's clean), and the underline in the same frame
            if (h.note.isBlank()) item("Delete highlight") { dismissSheet(); db.deleteHighlight(h.id); dropHighlight(h.id); highlightsChanged() }
            else item("Delete note") { dismissSheet(); db.deleteHighlight(h.id); dropHighlight(h.id); highlightsChanged() }   /* a noted passage: the note and its underline go together */
            addView(Design.IconButton(this@ReaderActivity, Design.Icon.CLOSE, 18f, 40f, 48f).apply { setOnClickListener { dismissSheet() } })
        }
        openSheet(bar); requestPageUpdate(UpdateQuality.TEXT)
    }

    /** A highlight was added, deleted or given a note: every page's overlays are stale, this page's are fetched again. */
    private fun highlightsChanged() { overlayVersion++; loadOverlays() }

    /**
     * Highlight [id] is gone: its underlines leave the page now, in the frame its popup leaves in. They stayed until the
     * engine had answered (highlightsChanged), a frame of their own; the answer then finds nothing to change.
     */
    private fun dropHighlight(id: Long) {
        val o = overlaysShown ?: return
        showOverlays(Overlays(o.version, o.needle, o.highlights.filter { it.second.id != id }, o.hits))
    }

    /** Where a highlight starts in a layout: the page (-2: not found), and whether the words around it agreed. */
    private class Start(val page: Int, val sure: Boolean)
    /** Engine thread only: highlight id -> where it starts in this layout; cleared on every relayout. */
    private val anchorPages = HashMap<Long, Start>()
    /** Engine thread only: bookmarks already looked for in this layout, found or not; cleared on every relayout. */
    private val bookmarksPlaced = HashSet<Long>()
    /** Engine thread only: of those, the ones this layout could not find by their words. */
    private val bookmarksMissed = HashSet<Long>()
    /**
     * Bookmarks from another layout that the engine layout [Pair.first] could not find by their words: each shows at its
     * guess there (in proportion) and keeps the place it was made at. Writing the guess back moved a picture page's
     * bookmark a screen or so earlier with every layout change (Pages.rescale rounds down), for good.
     */
    private var bookmarksAtGuess: Pair<Int, Set<Long>> = -1 to emptySet()

    /** This page's highlights and search hits, from the engine: for a page whose render did not bring them fresh. */
    private fun loadOverlays() {
        val b = book ?: return
        val idx = pageIndex; val gen = generation; val ver = overlayVersion; val needle = searchNeedle
        engine.post {
            val o = try { overlaysOn(b, idx, ver, needle, quick = false) } catch (e: Exception) { Log.w(TAG, "overlays for $idx failed: $e"); null } ?: return@post
            main.post { if (gen == generation && idx == pageIndex && shown?.index == idx && fresh(o)) showOverlays(o) }
        }
    }

    /**
     * Engine thread. The highlights and search hits on page [idx] of the layout the engine has now, in page points, or
     * null when [quick] and a highlight has not been found in this layout yet: finding one searches up to 161 screens,
     * which must not hold up a page on its way to the glass (a render or a prefetch); loadOverlays does it afterwards.
     *
     * Reflowable: a highlight is anchored to its text, not to a page number and coordinates, so it survives a font or
     * margin change. The page it starts on is found once per layout (anchorPages, startOf). A passage the new layout
     * breaks across two pages is drawn in two parts, the end of one page and the start of the next; it used to be drawn
     * nowhere, and could not be tapped, until the layout came back to the one it was made in.
     */
    private fun overlaysOn(b: Book, idx: Int, version: Int, needle: String, quick: Boolean): Overlays? {
        val hits = if (needle.isEmpty()) emptyList() else try { b.search(idx, needle) } catch (_: Exception) { emptyList() }
        if (!b.isReflowable) return Overlays(version, needle, db.highlights(record.id, idx).flatMap { h -> parseQuads(h.quads).map { it to h } }, hits)
        val count = b.pageCount
        val all = db.highlights(record.id)
        if (quick && all.any { it.id !in anchorPages && !keptHere(b, it.page, it.pages, it.token) }) return null
        val out = ArrayList<Pair<RectF, Db.Highlight>>()
        for (h in all) {
            val start = anchorPages.getOrPut(h.id) { startOf(b, h, count) }
            if (start.page == idx) {
                val whole = findText(b, idx, h.text)
                val quads: List<RectF> = if (whole.isNotEmpty()) pick(b, idx, h, whole)
                    // the passage runs on to the next page: its first words end this one
                    else splitAt(b, idx, h.text)?.let { (head, _) -> findText(b, idx, head).lastOrNull() }?.let { listOf(it) } ?: continue
                // a place the words around it did not confirm is drawn but not kept: the next layout starts from where it was made
                val token = try { b.tokenFor(idx) } catch (_: Exception) { -1L }
                if (start.sure && (h.page != idx || h.pages != count || h.token != token || quads != parseQuads(h.quads))) db.placeHighlight(h.id, idx, quadsJson(quads), count, token)
                quads.forEach { out.add(it to h) }
            } else if (start.page == idx - 1) {
                // the passage started on the page before: its last words start this one
                splitAt(b, start.page, h.text)?.let { (_, tail) -> findText(b, idx, tail).firstOrNull() }?.let { out.add(it to h) }
            }
        }
        return Overlays(version, needle, out, hits)
    }

    /** Engine thread. Of several hits for [h]'s text on [idx], the one it is: by the words around it, else by where it was. */
    private fun pick(b: Book, idx: Int, h: Db.Highlight, hits: List<RectF>): List<RectF> {
        if (hits.size == 1) return hits
        val stored = parseQuads(h.quads)
        val top = stored.minOfOrNull { it.top } ?: 0f
        if (h.anchor.isBlank()) return listOf(hits.minByOrNull { abs(it.top - top) }!!)
        val ctx = findText(b, idx, h.anchor).ifEmpty { findText(b, idx, Book.Anchors.anchorOf(h.anchor)) }
        if (ctx.isEmpty()) return listOf(hits.minByOrNull { abs(it.top - top) }!!)
        val box = RectF(ctx[0]); ctx.forEach { box.union(it) }; box.inset(-2f, -2f)
        return hits.filter { box.contains(it.centerX(), it.centerY()) }.take(1).ifEmpty { listOf(hits.minByOrNull { abs(it.top - box.top) }!!) }
    }

    /**
     * Engine thread. Where highlight [h] starts in this layout. It is looked for by its own words when it has three or
     * more in a row, then by the words around it (a word or two alone would find the nearest copy of them), and each hit
     * is checked against the words it was read with (Anchors.startWithin): the copy of the passage that sits among them
     * is the one, on whichever page it starts. By its own words alone, the nearest copy of a common opening ("In the
     * end, ...") lost the highlight for the whole layout, and a highlight that is itself a common phrase was drawn at
     * another copy and that page written back. When no copy sits among its words (they no longer read the same), the
     * first page near a hit that holds the passage stands in, unsure: drawn, not written back.
     */
    private fun startOf(b: Book, h: Db.Highlight, count: Int): Start {
        if (keptHere(b, h.page, h.pages, h.token)) return Start(h.page, true)
        val guess = Pages.rescale(h.page, h.pages, count)
        val texts = HashMap<Int, String>()
        fun text(c: Int) = texts.getOrPut(c) { try { b.text(c) } catch (_: Exception) { "" } }
        // the whole passage is on [c], or it starts at the foot of [c] and runs on to the next page
        fun holds(c: Int) = c in 0 until count && (findText(b, c, h.text).isNotEmpty() || (c + 1 < count && Book.Anchors.splitAcross(text(c), text(c + 1), h.text) != null))
        // the page it starts on among the words it was read with, on the pages either side of [at]; -1: not there
        fun among(at: Int): Int {
            if (h.anchor.isBlank()) return -1
            val lo = (at - 1).coerceAtLeast(0); val hi = (at + 1).coerceAtMost(count - 1)
            val k = Book.Anchors.startWithin((lo..hi).map { text(it) }, h.anchor, h.text)
            return if (k >= 0) lo + k else -1
        }
        val own = Book.Anchors.ownAnchor(h.text)
        val around = Book.Anchors.anchorOf(h.anchor.ifBlank { h.text }).ifBlank { h.text }
        val byOwn = own?.let { b.locate(it, guess) } ?: -1
        if (byOwn >= 0) among(byOwn).let { if (it >= 0) return Start(it, true) }
        val byAround = if (around == own) -1 else b.locate(around, guess)
        if (byAround >= 0 && byAround != byOwn) among(byAround).let { if (it >= 0) return Start(it, true) }
        // Not among its words anywhere near. A passage by the words around it is likelier the one than the nearest copy
        // of its own words: a page on from them when they come before it (it can start the next page), else a page back.
        // With no words kept around it, this is as sure as it gets.
        val ctx = norm(h.anchor); val first = ctx.indexOf(around, ignoreCase = true)
        val before = first >= 0 && first < ctx.indexOf(norm(h.text), ignoreCase = true)
        val loose = (if (byAround < 0) IntArray(0) else if (before) intArrayOf(byAround, byAround + 1, byAround - 1) else intArrayOf(byAround, byAround - 1, byAround + 1)) +
            (if (byOwn >= 0) intArrayOf(byOwn, byOwn - 1, byOwn + 1) else IntArray(0))
        return loose.firstOrNull { holds(it) }?.let { Start(it, sure = h.anchor.isBlank()) } ?: Start(-2, false)
    }

    /**
     * Engine thread. Whether screen [page] of a layout of [pages] screens, kept with [token], is that screen of the layout
     * the engine has now: as many screens, and that one starting where it did (its token, the engine's place for the
     * screen's first word). The count alone took another pagination of the same length for this one (10.8 pt and 11 pt
     * can give a book as many screens, each starting elsewhere): a highlight was looked for on the wrong screen and drawn
     * nowhere, and a ribbon sat a screen off. A place kept with no token (-1) goes by the count, as before.
     */
    private fun keptHere(b: Book, page: Int, pages: Int, token: Long): Boolean =
        pages == b.pageCount && (token < 0 || (try { b.tokenFor(page) } catch (_: Exception) { -1L }) == token)

    /** Engine thread. How [text] splits across the break after page [pg], if it does (Book.Anchors.splitAcross). */
    private fun splitAt(b: Book, pg: Int, text: String): Pair<String, String>? =
        if (pg + 1 >= b.pageCount) null else try { Book.Anchors.splitAcross(b.text(pg), b.text(pg + 1), text) } catch (_: Exception) { null }

    private fun norm(s: String) = s.replace(Regex("\\s+"), " ").trim()

    private val PUNCT = " \"'“”‘’.,;:!?—–-()[]"
    /** Engine thread. Hits for [text] on [page]; if the engine finds nothing (curly quotes and dashes are not always matched), the bare words. */
    private fun findText(b: Book, page: Int, text: String): List<RectF> {
        val hits = try { b.search(page, text) } catch (_: Exception) { emptyList() }
        if (hits.isNotEmpty()) return hits
        val bare = text.trim { it in PUNCT }
        if (bare.isEmpty() || bare == text) return emptyList()
        Log.d(TAG, "anchor: '$text' not found on page $page, trying '$bare'")
        return try { b.search(page, bare) } catch (_: Exception) { emptyList() }
    }

    /**
     * Engine thread. The highlighted text with up to 40 characters of the page on either side, taken from the
     * occurrence the selection sits on (the n-th hit in reading order), so "of" can be told from every other "of".
     */
    private fun anchorFor(b: Book, idx: Int, text: String, top: Float, left: Float): String {
        val hits = findText(b, idx, text)
        val n = hits.indices.minByOrNull { abs(hits[it].top - top) * 10 + abs(hits[it].left - left) } ?: return ""
        val pageText = norm(b.text(idx)); val needle = norm(text)
        var at = -1
        repeat(n + 1) { at = pageText.indexOf(needle, at + 1, ignoreCase = true); if (at < 0) return "" }
        val around = Book.Anchors.AROUND
        return pageText.substring((at - around).coerceAtLeast(0), (at + needle.length + around).coerceAtMost(pageText.length))
    }

    private fun quadsJson(q: List<RectF>): String = JSONArray().also { a -> q.forEach { r -> a.put(JSONArray().put(r.left).put(r.top).put(r.right).put(r.bottom)) } }.toString()

    /**
     * Bookmarks from another layout: each is looked for here once per layout, by its words. One found is kept at the page
     * it was found on; a miss shows at its guess (in proportion, bookmarksAtGuess) and keeps its place, so the ribbon
     * shows, the search is never repeated and the place never drifts. It used to run again on every page turn, up to 161
     * screens of engine time ahead of the prefetch and the next tap, for any bookmark it could not find: a cover or
     * picture page (its label is "Page N", words no page has) or words the new layout splits across a break.
     */
    private fun placeBookmarks() {
        val b = book ?: return
        if (!b.isReflowable) return
        val marks = db.bookmarks(record.id).filter { it.pages > 0 }
        if (marks.isEmpty()) return
        val gen = generation
        engine.post {
            if (gen != generation) return@post
            val count = b.pageCount
            for (m in marks) {
                // one kept in this very layout (keptHere) is where it is
                if (keptHere(b, m.page, m.pages, m.token) || !bookmarksPlaced.add(m.id)) continue
                val guess = Pages.rescale(m.page, m.pages, count)
                val pg = if (searchable(m.label)) b.locate(Book.Anchors.anchorOf(m.label).ifBlank { m.label }, guess) else -1
                if (pg >= 0) db.placeBookmark(m.id, pg, count, try { b.tokenFor(pg) } catch (_: Exception) { -1L }) else bookmarksMissed.add(m.id)
            }
            val missed = engineLayout to bookmarksMissed.toSet()
            main.post {
                if (gen != generation) return@post
                bookmarksAtGuess = missed
                // the page this layout's relayout asked for is rendered after this and draws the ribbon as it lands; only a
                // page of this layout already on the glass is given it here
                if (wanted < 0 && shown?.index == pageIndex && shown?.layout == missed.first) page.bookmarked = bookmarkOn(db.bookmarksOf(record.id), pageIndex) != null
            }
        }
    }

    /** Of [marks], the one on screen [idx] of this layout: kept there, or not found in this layout and shown at its guess. */
    private fun bookmarkOn(marks: List<Db.Bookmark>, idx: Int): Db.Bookmark? =
        marks.firstOrNull { it.page == idx && it.pages == pageCount }
            ?: marks.firstOrNull { bookmarksAtGuess.first == shownLayout && it.id in bookmarksAtGuess.second && Pages.rescale(it.page, it.pages, pageCount) == idx }

    private fun turn(delta: Int) {
        engine.post { burstPlace = null }   // the reader has moved: the next relayout keeps this page's words
        // turned while the preview is up and the book is still being laid out: kept, and made once its page lands
        if (pageCount <= 0) { if (previewToken >= 0) turnsWaiting += delta; return }
        val next = pageIndex + delta
        if (next < 0 || next >= pageCount) return
        notePace(delta)
        // a dark page turn is told to the daemon first: it paints the turn, and the cleans are this app's count
        if (prefs.darkMode) backend.turnHint()
        offX = 0f; offY = 0f; turnAt = SystemClock.elapsedRealtime()
        atRest(next)
        show(next, direction = if (delta < 0) -1 else 1)
    }

    /** A fixed page's viewport resets on a turn or a jump: a cached one left panned is rendered again, one at rest is kept. */
    private fun atRest(idx: Int) {
        if (book?.isReflowable != false) return
        val r = cache[idx] ?: return
        if (r.panX != 0f || r.panY != 0f) { cache.remove(idx); drop(r) }
    }

    /**
     * Jump to screen [idx]. [clean] cleans the screen with the new page; a jump answered in a dialog (Go to page, a
     * search's Find) passes false, since the dialog's own clean (PanelClean) follows once its window and keyboard have
     * gone: two full flashes for one jump otherwise, the first over the departing keyboard. That clean is held for the
     * page (holdDialogClean), however long it takes to come.
     */
    fun goTo(idx: Int, clean: Boolean = true) {
        engine.post { burstPlace = null }   // the reader has moved: the next relayout keeps this page's words
        if (idx in 0 until pageCount) { offX = 0f; offY = 0f; atRest(idx); show(idx, clean = clean) } else jumpCameToNothing()
    }

    /**
     * A dialog's answer has set a page going (Go to page, a search's Find): the dialog's clean waits for that page
     * (PanelClean.hold), which it cleans with, once; released when it lands (present), or when none will (nothing found,
     * the search stopped, the render failed). The clean used to go out 450 ms after the dialog whatever had happened, and a
     * far search hit (or a slow render) came after it: the flash went over the page being left and the new page had none.
     * Whichever page lands first takes it: a turn made while a Find still searches cleans with the page turned to, and the
     * hit, later, has its own (found).
     */
    private var dialogJump = false
    private fun holdDialogClean() { dialogJump = true; PanelClean.hold(this) }
    private fun releaseDialogClean() {
        if (!dialogJump) return
        dialogJump = false
        // a sheet opened while a search ran: the held clean would flash it, so it is owed to the sheet's close instead
        if (sheet != null) { sheetDirty = true; PanelClean.release(this, clean = false) } else PanelClean.release(this)
    }

    /**
     * The clean the page is owed ([sheetDirty], [cleanOnLanding]): the palette's clean. A dialog's residue (what it and its
     * keyboard left on pixels already repainted) is reached by the flash in the light and by the dark clean on dark pages,
     * which pushes every background pixel to black again (2026-09-26 afternoon; until then dark pages owed a flash for it).
     */
    private fun owedClean() = UpdateQuality.CLEAN

    /** Engine thread: the last anchor [anchorOf] took, with the engine layout and the page it is of. */
    private var anchorMemo: Triple<Int, Int, String>? = null

    /**
     * Engine thread: page [idx]'s anchor in the engine's current layout. A forward turn took it twice, once for the
     * furthest page (noteFurthest) and again for the save 700 ms later (saveRunnable), each a text extraction of the page
     * (sweep of 2026-09-26); the second now reuses the first. Kept per layout: the same page number in another layout has
     * other words.
     */
    internal fun anchorOf(b: Book, idx: Int): String {
        anchorMemo?.let { (layout, page, a) -> if (layout == engineLayout && page == idx) return a }
        return b.pageAnchor(idx).also { anchorMemo = Triple(engineLayout, idx, it) }
    }

    private val saveRunnable = Runnable {
        val b = book ?: return@Runnable
        val idx = pageIndex; val count = pageCount; val seen = shownLayout
        // Nothing laid out yet (the book still opening, or a window never measured): there is no place to save. Saving
        // one wrote page 0 of 0 over the real place and marked the book finished (the 09-21 install restarted blind).
        if (count <= 0) return@Runnable
        // the next screen of this book waits for this save before it reads where to open (placeSaved)
        val key = record.path; val done = CountDownLatch(1); saving[key] = done
        val posted = engine.post { try { savePlace(b, idx, count, seen) } finally { done.countDown(); saving.remove(key, done) } }
        if (!posted) { done.countDown(); saving.remove(key, done) }
    }

    /** Engine thread: screen [idx] of [count], on the glass from engine layout [seen], saved as the reader's place. */
    private fun savePlace(b: Book, idx: Int, count: Int, seen: Int) {
        // A relayout has replaced the layout these numbers are from and its page has not landed: the place is the
        // one it found. Page idx of the old count, with the new layout's text as its anchor, was somewhere else.
        val here = if (seen == engineLayout) Place(anchorOf(b, idx), idx, count) else enginePlace
        if (here.count <= 0) return
        val token = try { b.tokenFor(here.page) } catch (_: Exception) { -1L }
        // Arriving at the last screen marks the book finished; being there does not. Each save there marked it again
        // (the next came 700 ms after any page landed, and on leaving), undoing a Mark as unfinished made there.
        val arrived = here.page >= here.count - 1 && !(record.pageCount > 0 && record.page >= record.pageCount - 1)
        record.page = here.page; record.pageCount = here.count; record.token = token; record.anchor = here.anchor
        record.progress = if (here.count > 1) here.page / (here.count - 1f) else 1f
        if (arrived) record.finished = true
        record.opened = System.currentTimeMillis()
        db.saveProgress(record)
        // the line on the glass belongs to this page only when the page on the glass is from this layout
        if (seen == engineLayout && token >= 0) saveStatus(token)
    }

    /**
     * Engine thread, before the book is first laid out: where it was saved, read again once a save of it still on its way
     * from the screen before this one has been written. A screen started again (the reader turned round, Dark switched)
     * read the place as its onCreate began, while the last screen's save as it went still waited on that screen's engine
     * behind a page it was rendering: a page turned just before opened a page back.
     */
    private fun placeSaved() {
        saving[record.path]?.await(SAVE_WAIT_MS, TimeUnit.MILLISECONDS)
        val now = db.book(record.id) ?: return
        record.page = now.page; record.pageCount = now.pageCount; record.token = now.token; record.anchor = now.anchor
        record.progress = now.progress; record.finished = now.finished
    }
    private fun saveProgressSoon() { main.removeCallbacks(saveRunnable); main.postDelayed(saveRunnable, 700) }

    // ------------------------------------------------------------------ input

    private var downX = 0f; private var downY = 0f; private var downAt = 0L; private var dragging = false
    private var longPressed = false
    private val longPress = Runnable { longPressed = true; startSelection(downX, downY) }
    /** 0: not adjusting; 1: the start of the selection follows the finger; 2: the end does */
    private var adjusting = 0

    private fun onPageTouch(e: MotionEvent): Boolean {
        val b = book ?: return true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; downAt = e.eventTime; dragging = false; longPressed = false; adjusting = 0
                if (selA != null) {
                    // a touch near either end of the selection picks that end up; anywhere else lets go of the selection on release
                    val q = page.selection; val grab = Design.dp(this, 28f)
                    val first = q.minByOrNull { it.top }; val last = q.maxByOrNull { it.bottom }
                    val dEnd = if (last != null && e.y > last.top - grab && e.y < last.bottom + grab) abs(e.x - last.right) else Float.MAX_VALUE
                    val dStart = if (first != null && e.y > first.top - grab && e.y < first.bottom + grab) abs(e.x - first.left) else Float.MAX_VALUE
                    adjusting = when { minOf(dEnd, dStart) >= grab -> 0; dEnd <= dStart -> 2; else -> 1 }
                    return true
                }
                main.postDelayed(longPress, 450)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - downX; val dy = e.y - downY
                // the selection only grows once the finger has really moved: the jitter of a long press stays inside
                // the word, and a point a few pixels below the word's centre line would read as "to the end of the line"
                if (selA != null) {
                    if (adjusting == 0 && longPressed && (abs(dx) > 24 || abs(dy) > 24)) adjusting = 2
                    if (adjusting != 0 && (abs(dx) > 8 || abs(dy) > 8)) extendSelection(e.x, e.y, adjusting == 1)
                    return true
                }
                if (!dragging && (abs(dx) > 24 || abs(dy) > 24)) { main.removeCallbacks(longPress); dragging = true }
                if (dragging && !b.isReflowable && scale > 0f) {
                    // a page larger than the glass moves with the finger; it is drawn again once, when the finger lifts
                    offX -= dx; offY -= dy; downX = e.x; downY = e.y
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                main.removeCallbacks(longPress)
                if (longPressed) { longPressed = false; return true }
                if (selA != null) {
                    val moved = abs(e.x - downX) > 24 || abs(e.y - downY) > 24
                    if (adjusting == 0 && !moved) clearSelection() else finishSelection()
                    adjusting = 0; return true
                }
                if (dragging) {
                    // the page on the glass stays there until its re-render at the new pan lands
                    if (!b.isReflowable) { cache.remove(pageIndex)?.let { drop(it) }; show(pageIndex) }
                    else { val dx = e.x - downX; if (abs(dx) > 120) turn(if (dx < 0) 1 else -1) }
                    return true
                }
                tap(e.x, e.y); return true
            }
            MotionEvent.ACTION_CANCEL -> { main.removeCallbacks(longPress); return true }
        }
        return true
    }

    private fun tap(x: Float, y: Float) {
        if (chrome.visibility == View.VISIBLE) { hideChrome(); return }
        if (sheet != null) { dismissSheet(); return }
        highlightRects.firstOrNull { it.first.contains(x, y) || (y >= it.first.top - 12f && y <= it.first.bottom + 20f && x >= it.first.left && x <= it.first.right) }?.let { highlightPopup(it.second, it.first); return }
        // A link under the finger wins over a page turn. The page's links came with its render, so this is answered
        // here: a tap turn used to wait for a trip to the engine, up to half a second behind a text count or a search.
        val r = shown
        if (r != null && r.index == pageIndex) {
            val p = toPage(x, y)
            r.links.firstOrNull { it.box.contains(p.x, p.y) }?.let { hit ->
                if (hit.page >= 0) goTo(hit.page)
                else hit.external?.let { u -> try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u))) } catch (_: Exception) {} }
                return
            }
        }
        tapZone(x)
    }

    /**
     * Thirds, always: the left third turns back, the right third forward, and the middle third shows the options (the
     * bar with the text and layout controls). The "halves" choice of before left no way to reach them by a tap, and
     * "left third back, rest forward" took the middle for a turn as well (2026-09-26: "only allow one third
     * back and one third forward, otherwise end user unable to have their text and layout options"). The setting is
     * on or off only ("Tap to turn pages"); off, the side buttons and swipes turn, the middle third still shows the
     * options, and the two side thirds do nothing at all (2026-10-16: they showed the options too, and a hand
     * resting at the edge of the page brought the bar up by accident).
     */
    private fun tapZone(x: Float) {
        val w = page.width.toFloat()
        val middle = x >= w / 3f && x < w * 2f / 3f
        if (!prefs.tapTurnsPages) { if (middle) showChrome(); return }
        when {
            x < w / 3f -> turn(-1)
            x >= w * 2f / 3f -> turn(1)
            else -> showChrome()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            // the side buttons arrive as PAGE_UP / PAGE_DOWN (the display daemon's rule for this app); raw volume
            // keys only reach here when that rule is absent, and then they turn pages too, unless "Volume buttons turn
            // pages" is off: then they are the system's volume keys (and the daemon sends them as such)
            KeyEvent.KEYCODE_VOLUME_UP -> if (prefs.volumeTurnsPages) { turn(-1); return true }
            KeyEvent.KEYCODE_VOLUME_DOWN -> if (prefs.volumeTurnsPages) { turn(1); return true }
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP -> { turn(-1); return true }
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_SPACE -> { turn(1); return true }
            KeyEvent.KEYCODE_MENU -> { if (chrome.visibility == View.VISIBLE) hideChrome() else showChrome(); return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) && prefs.volumeTurnsPages) true else super.onKeyUp(keyCode, event)

    /** Back peels one layer: sheet, selection, search bar, menu chrome; only then does it leave the book. */
    private fun handleBack(): Boolean {
        when {
            // the status line settings go back from a place's page to their main page first
            sheet != null -> if (statusSheet?.takeIf { it.sheet === sheet }?.back() != true) dismissSheet()
            selA != null -> clearSelection()
            searchBar.visibility == View.VISIBLE -> closeSearch()
            chrome.visibility == View.VISIBLE -> hideChrome()
            else -> return false
        }
        return true
    }

    // targetSdk 36 turns on predictive back, under which the system finishes the activity itself and this method is
    // never called. The manifest sets enableOnBackInvokedCallback="false" so the plain path below stays in force.
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (!handleBack()) @Suppress("DEPRECATION") super.onBackPressed() }

    // ------------------------------------------------------------------ selection

    private fun startSelection(x: Float, y: Float) {
        val b = book ?: return
        val p = toPage(x, y); val idx = pageIndex
        engine.post {
            // the word under the finger, or the nearest one within a finger's width (a press on the gap between words)
            val tol = 40f / b.pixelsPerPoint
            val word = try { val ws = b.words(idx); ws.firstOrNull { it.box.contains(p.x, p.y) } ?: ws.minByOrNull { w -> gap(w.box, p) }?.takeIf { gap(it.box, p) <= tol } } catch (_: Exception) { null } ?: return@post
            // the first selection is exactly the word under the finger: its own text and box, not a point-to-point
            // engine selection, which drops the last glyphs when the end point sits inside them
            val a = PointF(word.box.left + 0.5f, word.box.centerY()); val c = PointF(word.box.right + 2f, word.box.centerY())
            Log.d(TAG, "word '${word.text}' box=${word.box} view=${toView(word.box)}")
            main.post { if (idx != pageIndex) return@post; selA = a; selB = c; selText = word.text; selQuads = listOf(RectF(word.box)); page.selection = listOf(toView(word.box)); selectionBar.visibility = View.VISIBLE; positionSelectionBar() }
        }
    }

    private fun gap(r: RectF, p: PointF): Float { val dx = maxOf(r.left - p.x, 0f, p.x - r.right); val dy = maxOf(r.top - p.y, 0f, p.y - r.bottom); return maxOf(dx, dy) }

    private var extendPending = false
    /** Grows or shrinks the selection to the word under the finger, from the fixed other end. Whole words only. */
    private fun extendSelection(x: Float, y: Float, movingStart: Boolean = false) {
        val b = book ?: return; val a = selA ?: return; val bEnd = selB ?: return
        if (extendPending) return
        extendPending = true
        val p = toPage(x, y); val idx = pageIndex
        engine.post {
            val tol = 40f / b.pixelsPerPoint
            val word = try { val ws = b.words(idx); ws.firstOrNull { it.box.contains(p.x, p.y) } ?: ws.minByOrNull { w -> gap(w.box, p) }?.takeIf { gap(it.box, p) <= tol } } catch (_: Exception) { null }
            val sel = if (word == null) null else try {
                val na = if (movingStart) PointF(word.box.left + 0.5f, word.box.centerY()) else a
                val nb = if (movingStart) bEnd else PointF(word.box.right - 0.5f, word.box.centerY())
                // if the moving end passes the fixed one, the ends swap and the finger keeps the one it is holding
                val crossed = na.y > nb.y + 2f || (abs(na.y - nb.y) <= 2f && na.x > nb.x)
                val (fa, fb) = if (!crossed) na to nb else {
                    val fixedWord = if (movingStart) nb else na
                    if (movingStart) PointF(fixedWord.x - 1f, fixedWord.y) to PointF(word.box.right - 0.5f, word.box.centerY())
                    else PointF(word.box.left + 0.5f, word.box.centerY()) to PointF(fixedWord.x + 1f, fixedWord.y)
                }
                b.select(idx, fa, fb)?.let { Triple(it, fa, fb) }
            } catch (_: Exception) { null }
            main.post { extendPending = false; if (sel != null && idx == pageIndex) { if (sel.second !== a && sel.third !== bEnd) adjusting = if (movingStart) 2 else 1; selA = sel.second; selB = sel.third; selText = sel.first.text; selQuads = sel.first.quads; page.selection = sel.first.quads.map { toView(it) }; positionSelectionBar() } }
        }
    }

    private fun finishSelection() { positionSelectionBar() }

    private fun clearSelection() { selA = null; selB = null; selText = ""; selQuads = emptyList(); page.selection = emptyList(); selectionBar.visibility = View.GONE }

    private fun positionSelectionBar() {
        val top = page.selection.minOfOrNull { it.top } ?: return
        val bottom = page.selection.maxOfOrNull { it.bottom } ?: return
        defineButton.visibility = if (selText.trim().contains(Regex("\\s"))) View.GONE else View.VISIBLE
        val lp = selectionBar.layoutParams as FrameLayout.LayoutParams
        val h = Design.dp(this, 48f)
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        lp.topMargin = if (top > h + 40) (top - h - 18).toInt() else (bottom + 18).toInt().coerceAtMost(page.height - h - 8)
        selectionBar.layoutParams = lp
    }

    private lateinit var defineButton: View

    /** A compact popup over the selection: plain text actions with rules between, no filled buttons. */
    private fun buildSelectionBar(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Design.dp(this@ReaderActivity, 48f), Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = Design.dpf(this@ReaderActivity, 12f); setColor(Design.PAPER); setStroke(Design.dp(this@ReaderActivity, 1.5f), Design.INK) }
        setPadding(Design.dp(context, 4f), 0, Design.dp(context, 4f), 0)
        fun item(label: String, f: () -> Unit): View = Design.text(context, label, 14.5f, 500).apply {
            gravity = Gravity.CENTER; setPadding(Design.dp(context, 16f), 0, Design.dp(context, 16f), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
            isClickable = true; setOnClickListener { f() }
        }
        fun rule() = addView(View(context).apply { setBackgroundColor(Design.OUTLINE); layoutParams = LinearLayout.LayoutParams(Design.dp(context, 1f), Design.dp(context, 24f)) })
        addView(item("Highlight") { addHighlight("") }); rule()
        addView(item("Note") { promptNote() }); rule()
        defineButton = item("Define") { define(selText) }; addView(defineButton); rule()
        addView(item("Copy") { (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("text", selText)); toast("Copied"); clearSelection() })
        addView(Design.IconButton(this@ReaderActivity, Design.Icon.CLOSE, 18f, 40f, 48f).apply { setOnClickListener { clearSelection() } })
    }

    private fun addHighlight(note: String) {
        if (selText.isEmpty()) return
        val b = book ?: return; val idx = pageIndex
        val quads = quadsJson(selQuads)
        val text = selText
        val selTop = selQuads.minOfOrNull { it.top } ?: 0f; val selLeft = selQuads.minOfOrNull { it.left } ?: 0f
        engine.post {
            val token = try { b.tokenFor(idx) } catch (_: Exception) { -1L }
            val anchor = if (b.isReflowable) try { anchorFor(b, idx, text, selTop, selLeft) } catch (_: Exception) { "" } else ""
            db.addHighlight(record.id, idx, token, text, quads, note, anchor, pageCount)
            main.post { clearSelection(); highlightsChanged(); requestPageUpdate(UpdateQuality.TEXT) }
        }
    }

    private fun promptNote() { noteDialog(selText, "", onSave = { addHighlight(it) }) }

    /**
     * The note editor is a card in the middle of the screen (Modal.note). Once it and its keyboard have gone the
     * screen is cleaned in full mode (PanelClean). It used to ask for a TEXT repaint of the page twice, and with the
     * page filling the screen neither was ever posted (EpdBridgeBackend.wouldFlash), so the card's border and
     * buttons were left to the daemon's partial and stayed as a ghost (2026-09-23).
     */
    private fun noteDialog(passage: String, initial: String, onSave: (String) -> Unit, onDelete: (() -> Unit)? = null) {
        Modal.note(this, passage, initial, onSave, onDelete) { }
    }

    private fun parseQuads(s: String): List<RectF> = try {
        val a = JSONArray(s); (0 until a.length()).map { i -> val q = a.getJSONArray(i); RectF(q.getDouble(0).toFloat(), q.getDouble(1).toFloat(), q.getDouble(2).toFloat(), q.getDouble(3).toFloat()) }
    } catch (_: Exception) { emptyList() }

    /** The page's picture for a request, drawn and posted off the main thread (PagePictures); made with the backend. */
    private val pictures by lazy { PagePictures(backend as? com.bookedos.reader.epd.EpdBridgeBackend) }

    /**
     * Asks the daemon to paint the page area at [q]; true when a request was posted, or is about to be from the picture
     * thread (a whole-page TEXT without a picture is not, see present). The request carries this screen's own picture
     * of the page (EpdBridgeBackend.requestUpdate with a picture, 2026-10-16: the daemon paints it into the panel's
     * buffer at once instead of waiting for a screencap), drawn from the view's values on the picture thread; only
     * while the page view is all that shows, no options bar, sheet or selection bar over it, the picture being the page
     * view alone. A caller whose change brings something up over the page passes [picture] false, and the daemon paints
     * the screen as it finds it. [darkClean], on dark pages, is the dark clean a caller asks alongside the page (the
     * options bar going, a sheet's box): with the picture it goes in the same pass as the page, one update in the clean
     * table (the daemon joins a clean asked alongside a page); without, three frames on, as before (askWhenShown).
     * 2026-10-01: the turn's own table no longer cleans (it is the quiet one); the clean is the daemon's quick grey
     * clean, which it sends as ONE update with the page when the clean is asked for alongside. So a dark CLEAN, the
     * automatic one every N page turns and Clean the screen, is the page update and the clean.
     */
    private fun requestPageUpdate(q: UpdateQuality, picture: Boolean = true, darkClean: Rect? = null): Boolean {
        // a whole-screen clean with no sheet up pays whatever was owed: the count to the next periodic one starts again,
        // and a sheet closed next owes nothing (the status line settings clean as they go, then the sheet is dismissed)
        if ((q == UpdateQuality.CLEAN || q == UpdateQuality.FLASH) && sheet == null) { turnsSinceClean = 0; sheetDirty = false }
        if (q == UpdateQuality.CLEAN || q == UpdateQuality.FLASH) cleanedAt = SystemClock.uptimeMillis()
        if (!backend.fastPathAvailable) return false
        // a flash: a dark clean asked just before it (closeSheet's, for Flash the screen) stands aside (askWhenShown)
        if (q == UpdateQuality.FLASH) PanelClean.flashAsked()
        // dark pages: a clean is the daemon's dark clean (EpdBridgeBackend.waveFor), asked once the page's frame is up so
        // the daemon reads this page's black and not an older frame's; a flash too, so it flashes the page as it is then
        // (the sheet gone) rather than a frame still in flight. A turn takes the light's path: the whole page is left to
        // the daemon's settle, as before 2026-09-24 (the dark refresh on every turn was rolled back on 09-25)
        // 2026-09-29: a dark whole-page CLEAN (the periodic clean turn, Clean the screen) takes the turn's own path too: one
        // full update in the dark-mode table paints the page AND pushes its black, and needs no daemon clean after it
        if (prefs.darkMode && q == UpdateQuality.FLASH) { askWhenShown(q); return true }
        val qq = if (prefs.darkMode && q == UpdateQuality.CLEAN) UpdateQuality.TEXT else q
        val rect = pageRect()
        val pictured = picture && pictures.available && page.width > 0 && page.height > 0 && sheet == null
            && chrome.visibility != View.VISIBLE && topBar.visibility != View.VISIBLE && selectionBar.visibility != View.VISIBLE
        if (pictured) {
            val clean = if (!prefs.darkMode) null else if (q == UpdateQuality.CLEAN) rect else darkClean
            pictures.post(page.picture(), rect, qq, clean)
            return true
        }
        val posted = backend.requestUpdate(rect, qq)
        if (prefs.darkMode && q == UpdateQuality.CLEAN) askWhenShown(UpdateQuality.CLEAN)
        else if (prefs.darkMode && darkClean != null) askWhenShown(UpdateQuality.CLEAN, box = if (darkClean == rect) null else darkClean)
        return posted
    }

    /** The page view's place on the screen. */
    private fun pageRect(): Rect { val loc = IntArray(2); page.getLocationOnScreen(loc); return Rect(loc[0], loc[1], loc[0] + page.width, loc[1] + page.height) }

    /**
     * [q] for the page three frames on, then with a frame of its own (see requestPageUpdate). The dark clean stands
     * aside ([PanelClean.standsAside]) for a flash asked since [since] (Flash the screen, a dialog's clean released with
     * its page) or on its way, and while a dialog, a popup or the keyboard is up (Go to page, a note card coming up): the
     * clean that follows covers the page anyway (review 2026-09-24).
     */
    private fun askWhenShown(q: UpdateQuality, left: Int = 3, since: Long = SystemClock.uptimeMillis(), box: Rect? = null) {
        page.postOnAnimation {
            if (left > 1) { askWhenShown(q, left - 1, since, box); return@postOnAnimation }
            if (isFinishing || isDestroyed || !com.bookedos.reader.epd.InFront.resumed(this)) return@postOnAnimation
            if (q != UpdateQuality.FLASH && PanelClean.standsAside(this, since)) return@postOnAnimation
            val loc = IntArray(2); page.getLocationOnScreen(loc)
            // no frame of its own after the request (the 24q dark refresh wanted one): the daemon's dark clean reads the
            // page from the plane once the settle has painted it, and a frame landing as its first pass went out flipped
            // the buffer under it (2026-09-26)
            backend.requestUpdate(box ?: Rect(loc[0], loc[1], loc[0] + page.width, loc[1] + page.height), q)
        }
    }

    // ------------------------------------------------------------------ dictionary

    private fun define(word: String) {
        val w = word.trim().split(Regex("\\s+")).firstOrNull()?.trim { !it.isLetterOrDigit() } ?: return
        if (w.isEmpty()) return
        clearSelection()
        val dir = prefs.dictionaryDir
        val waiting = Design.Sheet(this, w) { dismissSheet() }.also { it.content.addView(Design.text(this, "Looking up\u2026", 14f, 400, Design.SECONDARY).apply { setPadding(Design.dp(context, 20f), Design.dp(context, 16f), Design.dp(context, 20f), Design.dp(context, 24f)) }); openSheet(it) }
        Thread {
            val dict = Dictionary(this)
            val local = try { dict.lookupAll(dir, w) } catch (_: Exception) { emptyList() }
            val hasLocal = local.isNotEmpty() || dict.any(dir)
            val online = if (local.isEmpty()) try { Dictionary.online(w) } catch (e: Exception) { listOf(Dictionary.Entry("", w, "")) .also { onlineError = e } } else emptyList()
            main.post {
                if (sheet !== waiting) return@post
                val s = Design.Sheet(this, w) { dismissSheet() }
                val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                val entries = if (local.isNotEmpty()) local else online.filter { it.definition.isNotBlank() }
                if (entries.isEmpty()) {
                    val why = Dictionary.notFound(hasLocal, unreachable = onlineError != null)
                    body.addView(Design.text(this, why, 14.5f, 400, Design.SECONDARY).apply { setPadding(Design.dp(context, 20f), Design.dp(context, 16f), Design.dp(context, 20f), Design.dp(context, 8f)); setLineSpacing(0f, 1.3f) })
                    body.addView(Design.pillButton(this, "Dictionaries", null, false) { closeSheet(); startActivity(Intent(this, DictionariesActivity::class.java)) }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(context, 46f)).apply { setMargins(Design.dp(context, 20f), Design.dp(context, 8f), Design.dp(context, 20f), Design.dp(context, 20f)) } })
                } else body.addView(DefinitionView.build(this, entries))
                val tall = min(Design.dp(this, 420f), resources.displayMetrics.heightPixels - Design.dp(this, 150f))
                s.content.addView(InkScroll(this).apply { addView(body); isVerticalScrollBarEnabled = false; layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, tall) })
                openSheet(s)
                onlineError = null
            }
        }.start()
    }
    private var onlineError: Exception? = null

    // ------------------------------------------------------------------ chrome and sheets

    private lateinit var titleLabel: TextView
    private lateinit var pageLabel: TextView

    private fun buildChrome(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        setBackgroundColor(Design.PAPER)
        addView(View(this@ReaderActivity).apply { setBackgroundColor(Design.INK); layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(context, 2f)) })
        val head = Design.bar(this@ReaderActivity, 60f, Design.PAPER, 20f, 8f)
        titleLabel = Design.text(this@ReaderActivity, record.title, 16f, 500).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) }
        head.addView(titleLabel)
        pageLabel = Design.text(this@ReaderActivity, "", 14f, 400).apply { setPadding(0, 0, Design.dp(context, 22f), 0) }
        head.addView(pageLabel)
        /* the X closes the menu, not the book (2026-11-14); Return to home above closes the book */
        head.addView(Design.IconButton(this@ReaderActivity, Design.Icon.CLOSE).apply { setOnClickListener { hideChrome() } })
        addView(head)
        addView(Design.hairline(this@ReaderActivity))
        val row = LinearLayout(this@ReaderActivity).apply { orientation = LinearLayout.HORIZONTAL; setPadding(Design.dp(context, 12f), Design.dp(context, 10f), Design.dp(context, 12f), Design.dp(context, 14f)) }
        fun action(label: String, icon: Design.Icon, f: () -> Unit) = row.addView(LinearLayout(this@ReaderActivity).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            isClickable = true; setOnClickListener { f() }
            addView(android.widget.ImageView(context).apply { setImageDrawable(Design.IconDrawable(icon, Design.dp(context, 24f), Design.INK)); layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(context, 40f)); scaleType = android.widget.ImageView.ScaleType.CENTER })
            addView(Design.text(context, label, 12f, 500).apply { gravity = Gravity.CENTER; layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) })
        })
        action(if (Book.isFixed(record.format)) "View" else "Text", Design.Icon.TEXT) { if (book?.isReflowable == true) openTypography() else openPdfView() }
        action("Contents", Design.Icon.LIST) { openToc() }
        action("Search", Design.Icon.SEARCH) { openSearch() }
        action("Notes", Design.Icon.MARKER) { openNotes() }
        action("More", Design.Icon.MORE) { openMore() }
        addView(row)
    }

    /**
     * Dark pages: the bar is asked for like a turn, as its going is (hideChrome). Left to the daemon it was drawn when
     * one of its detectors happened to see the frame, 0.7 to 2 s after the tap, and a second tap made in that wait hid a
     * bar the panel had not shown yet (2026-10-01: "on page center click options does not clean"; traced with
     * real touches). Light pages keep the daemon's own partial: a whole-page request there would be the flash.
     * With the clean, three frames on, as its going has: tried without for comings on 2026-10-01 ("let's try only doing
     * clean on close"), and the owner's verdict was "seems like they all need cleans".
     */
    private fun showChrome() {
        if (statusStale) updateStatus(); pageLabel.text = if (pageCount > 0) pageText(pageIndex).replace(" of ", " / ") else ""; bookmarkButton.setSelectedState(page.bookmarked); chrome.visibility = View.VISIBLE; topBar.visibility = View.VISIBLE
        if (prefs.darkMode) requestPageUpdate(UpdateQuality.TEXT, picture = false, darkClean = barsRect())
    }
    /**
     * The two strips the menu is made of, on screen, for the dark clean: the bars' own boxes and nothing else, the same
     * coming up and going (2026-10-18: cleaning the whole page for two strips re-drove the book's text and looked
     * different every time). Before the first layout the strips have no size: the page then, once.
     */
    private fun barsRect(): Rect {
        val r = Rect(); val loc = IntArray(2)
        for (v in listOf(topBar, chrome)) { if (v.width == 0 || v.height == 0) continue; v.getLocationOnScreen(loc); r.union(Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)) }
        return if (r.isEmpty) pageRect() else r
    }

    private lateinit var topBar: LinearLayout
    /** The strip along the top while the menu is open: a back arrow, a house and "Return to home", the bookmark at the right. */
    private fun buildTopBar(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
        setBackgroundColor(Design.PAPER)
        // E-Ink Settings' edge strip lies over the top 36 dp of every app (EinkEventService): it takes every touch there
        // and a short pull opens the shade. The bar starts just under it, TOP_CLEAR_DP down (it started at 28 dp, its top
        // 8 dp under the strip: a tap there was lost, a small slide opened notifications)
        addView(View(this@ReaderActivity).apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(context, Design.TOP_CLEAR_DP)) })
        // the whole bar is the one target: its gaps took no tap and let it fall through to the page, which closed the
        // menu and then turned back a page (seen on the Go 7, 2026-09-24)
        val bar = Design.bar(this@ReaderActivity, 52f, Design.PAPER, 4f, 8f).apply { isClickable = true; setOnClickListener { finish() }; contentDescription = "Return to home" }
        bar.addView(Design.IconButton(this@ReaderActivity, Design.Icon.BACK, 22f, Design.TAP_DP, Design.TAP_DP).apply { setOnClickListener { finish() }; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO })
        bar.addView(Design.IconButton(this@ReaderActivity, Design.Icon.HOME, 22f, Design.TAP_DP, Design.TAP_DP).apply { setOnClickListener { finish() }; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO })
        bar.addView(Design.text(this@ReaderActivity, "Return to home", 16f, 500).apply { setPadding(Design.dp(context, 4f), 0, 0, 0); layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
        // the bookmark, top right (2026-09-28): outlined while the page has none; a tap places one there and
        // fills it, another takes it off. The Bookmarks sheet and its pill went with this; More still jumps to it.
        bookmarkButton = android.widget.ImageView(this@ReaderActivity).apply {
            scaleType = android.widget.ImageView.ScaleType.CENTER; layoutParams = LinearLayout.LayoutParams(Design.dp(context, Design.TAP_DP), Design.dp(context, Design.TAP_DP))
            isClickable = true; setOnClickListener { toggleBookmark() }; contentDescription = "Bookmark this page"
        }
        bar.addView(bookmarkButton)
        addView(bar)
        addView(View(this@ReaderActivity).apply { setBackgroundColor(Design.INK); layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(context, 2f)) })
        // and the strip as a whole keeps every touch from the page under it (the room above the bar, the rule)
        isClickable = true
        visibility = View.GONE
    }

    private lateinit var bookmarkButton: android.widget.ImageView
    /** outline when the page is not bookmarked, solid when it is */
    private fun android.widget.ImageView.setSelectedState(on: Boolean) { setImageDrawable(Design.IconDrawable(if (on) Design.Icon.PIN_FILLED else Design.Icon.PIN, Design.dp(context, 22f), Design.INK)) }

    /**
     * The label a bookmark on screen [idx] is kept by: the page's first words, found again after a relayout. A page with
     * no words (a cover, a picture) is "Page N", as the reader counts pages, and is placed by proportion instead.
     */
    private fun bookmarkLabel(b: Book, idx: Int, placeholder: String): String = b.pageAnchor(idx).ifBlank { placeholder }

    /**
     * The ribbon on the page and the button in the chrome: one tap adds a bookmark here, another removes it. The bookmark
     * is written at the tap, so the next tap finds it: it used to be written later, on the engine, and a second tap before
     * that found none to take off and added another. Its words and token follow from the engine, of the layout the page on
     * the glass belongs to; while a relayout's page is on its way, the engine's screen of that number has other words, and
     * the place that relayout found (by the words the page on the glass starts with) is kept instead.
     */
    private fun toggleBookmark() {
        val b = book ?: return; val idx = pageIndex; val count = pageCount; val seen = shownLayout
        if (count <= 0) return
        val all = db.bookmarks(record.id)
        val here = bookmarkOn(all, idx)
        if (here != null) { db.deleteBookmark(here.id); page.bookmarked = false; bookmarkButton.setSelectedState(false); requestPageUpdate(UpdateQuality.TEXT); return }
        // one bookmark per book: setting it here moves it here
        all.forEach { db.deleteBookmark(it.id) }
        val placeholder = "Page ${displayPage(idx)}"
        val id = db.addBookmark(record.id, idx, -1L, placeholder, count)
        page.bookmarked = true; bookmarkButton.setSelectedState(true); requestPageUpdate(UpdateQuality.TEXT)
        engine.post {
            val at = if (seen == engineLayout) Place(bookmarkLabel(b, idx, ""), idx, count) else enginePlace
            if (at.count <= 0) return@post
            val token = try { b.tokenFor(at.page) } catch (_: Exception) { -1L }
            // a bookmark taken off meanwhile has no row left, and this writes nothing
            db.placeBookmark(id, at.page, at.count, token, at.anchor.ifBlank { placeholder })
        }
    }

    // ------------------------------------------------------------------ status line and reading pace

    /** Space kept for the status line (PageView.bands), as the book was last laid out for it. */
    private var bands = PageView.Bands(0, 0)
    /** whether the last layout built the chapter starts, which only the chapter and its time left need */
    private var chaptersWanted = false
    private fun wantsChapters(l: StatusLayout) = l.shows(StatusItem.CHAPTER) || l.shows(StatusItem.CHAPTER_TIME)
    /** Where the book is laid out and drawn: the page between the status bands. */
    internal val bookArea: Rect get() = bookArea(page.width, page.height, bands)
    /** the progress line's place for the page on screen, or -1 when it is off (or there is nowhere to go) */
    private fun progressAt(): Float = if (prefs.showProgressLine && pageCount > 1) pageIndex / (pageCount - 1f) else -1f

    /** Remembers the furthest page reached, by text anchor, so "Jump to furthest read" survives a relayout. */
    private fun noteFurthest() {
        val b = book ?: return; val idx = pageIndex; val count = pageCount; val seen = shownLayout
        if (count <= 0) return
        val (fp, fn, _) = prefs.furthest(record.id)
        val here = idx.toDouble() / count; val far = if (fn > 0) fp.toDouble() / fn else -1.0
        if (here <= far) return
        // only from the layout this page belongs to: after a relayout the engine's page idx has other words
        engine.post { if (seen != engineLayout) return@post; val a = anchorOf(b, idx); main.post { prefs.setFurthest(record.id, idx, count, a) } }
    }

    private var lastTurnAt = 0L
    /** Seconds for the whole book at the current pace, and how many turns fed it. Learned from forward turns
     *  between 3 s and 3 min apart; the first estimate needs five of them. Stored per book, layout-independent. */
    private fun notePace(delta: Int) {
        val now = SystemClock.elapsedRealtime()
        val gap = if (lastTurnAt > 0) (now - lastTurnAt) / 1000f else -1f
        lastTurnAt = now
        if (delta != 1 || gap < 3f || gap > 180f || pageCount <= 0) return
        val (cur, n) = prefs.pace(record.id)
        val sample = gap * pageCount
        val next = if (n == 0) sample else cur + (sample - cur) * 0.2f
        prefs.setPace(record.id, next, n + 1)
    }

    /** The page the next chapter starts on, from the layout's cached chapter starts (no outline walk per turn). */
    private fun chapterEnd(idx: Int): Int = chapters.endOf(idx, pageCount)

    /** Same words as the shelf's line (data/ReadingTime.kt), starting the status item with a capital. */
    private fun timeLeft(pagesLeft: Int): String {
        val (secPerBook, n) = prefs.pace(record.id)
        if (pageCount <= 0) return "Learning your pace"
        val sec = ReadingTime.secondsLeft(secPerBook, n, pagesLeft.toFloat() / pageCount) ?: return "Learning your pace"
        return ReadingTime.left(sec).replaceFirstChar { it.uppercase() }
    }

    // ------------------------------------------------------------------ pages, as a reader counts them

    /**
     * See data/Pages.kt. The exact text count is made once per book and kept in its record; until it
     * lands (about ten seconds on a first open, a few screens at a time between page turns), a
     * sixteen-screen sample stands in. Fixed-layout books keep their real page numbers.
     */
    private var textCharsEstimate = 0
    private var textCountGen = -1
    private fun physicalKnown() = book?.isReflowable == true && (record.textChars > 0 || textCharsEstimate > 0)
    private fun physicalPages() = Pages.total(if (record.textChars > 0) record.textChars else textCharsEstimate)
    private fun physicalPage(idx: Int) = Pages.at(idx, pageCount, physicalPages())
    private fun pageText(idx: Int) = if (physicalKnown()) "${physicalPage(idx)} of ${physicalPages()}" else "${idx + 1} of $pageCount"
    /** The number a reader sees for screen [idx] of this layout, the status line's and Go to page's (Pages.shown). */
    private fun displayPage(idx: Int) = Pages.shown(idx, pageCount, if (physicalKnown()) physicalPages() else 0)

    private fun ensureTextCount(b: Book, count: Int) {
        if (record.textChars > 0 || textCountGen == generation || count <= 0) return
        textCountGen = generation
        val gen = generation
        engine.post {
            val k = min(16, count); var sum = 0L
            for (i in 0 until k) { val p = if (k == 1) 0 else i * (count - 1) / (k - 1); sum += try { b.text(p).length } catch (_: Exception) { 0 } }
            val est = (sum * count / k.coerceAtLeast(1)).toInt()
            // Not drawn here: the page on its way, rendered after this, draws the line as it lands. Drawn here, the line went
            // on the blank page (or the page being left) a frame before the page came. A page already there draws it with the next.
            main.post { if (gen == generation) { textCharsEstimate = est; if (wanted < 0) statusStale = true } }
            var total = 0L; var next = 0
            fun chunk() {
                if (gen != generation) return          // relaid out or closed: the next layout starts over
                // a few screens at a time (about 90 ms), then back in the queue: a render or a save waiting behind the
                // count gets in between (at 40 a chunk, about 0.4 s)
                val end = min(count, next + TEXT_COUNT_CHUNK)
                for (p in next until end) total += try { b.text(p).length } catch (_: Exception) { 0 }
                next = end
                if (next < count) engine.post { chunk() }
                else main.post {
                    if (gen != generation || total <= 0) return@post
                    record.textChars = total.toInt(); db.saveTextChars(record.id, record.textChars)
                    Log.d(TAG, "text count: ${record.textChars} chars, ${physicalPages()} pages at ${Pages.CHARS_PER_PAGE} a page")
                    // the counted numbers come with the next page, or the menu as it opens, as the minute's clock does: drawn
                    // now, they were a frame of their own, the whole page painted again for them with nothing turned
                    statusStale = true
                }
            }
            chunk()
        }
    }

    /** What the page's status line says for the current page, in the places and styles the status line settings give it. */
    /** How many times the line was asked for (the tests: a minute asks, a page at rest with page turns does not). */
    internal var statusUpdates = 0
    private fun updateStatus() {
        statusStale = false; statusUpdates++
        val layout = prefs.statusLayout
        val (p, n) = when { pageCount <= 0 -> 0 to 0; physicalKnown() -> physicalPage(pageIndex) to physicalPages(); else -> pageIndex + 1 to pageCount }
        val facts = StatusFacts(
            clock = StatusLayout.clockText(), battery = if (layout.shows(StatusItem.BATTERY)) PageView.battery(this) else "",
            // the chapter the page is in: nothing before the first contents entry or in a book without contents
            title = record.title, chapter = chapters.titleAt(pageIndex), page = p, pages = n,
            percent = if (pageCount > 1) pageIndex * 100 / (pageCount - 1) else -1,
            chapterLeft = timeLeft(chapterEnd(pageIndex) - pageIndex), bookLeft = timeLeft(pageCount - pageIndex))
        page.setStatus(layout, layout.texts(facts))
        page.dark = prefs.darkMode
    }

    /**
     * Once a minute on the minute, for the clock and the battery. With "With page turns" (the status line settings'
     * Updates) the line is only marked stale and the page at rest is left alone: the daemon paints a changed digit at once
     * in GC16, a blink beside the text every minute. The next page draws it (present), or the menu as it opens.
     */
    private val clockTick = object : Runnable {
        override fun run() {
            // nothing on the line that moves with the minute: no tick until the next onStart (the settings come back through it)
            if (!prefs.statusLayout.let { it.shows(StatusItem.CLOCK) || it.shows(StatusItem.BATTERY) }) return
            if (prefs.clockWithTurns) statusStale = true else updateStatus()
            main.postDelayed(this, 60_000L - (System.currentTimeMillis() % 60_000L))
        }
    }
    /** The clock or the battery has moved on since the line was drawn (With page turns). */
    private var statusStale = false
    /**
     * Dark pages: when the bar was up, its going is asked for with a clean as well as the page (the clean three frames
     * on, as a sheet's is). Where the bar stood the page is empty black, and black that was white a second ago is not
     * the black beside it: the bar's shape stayed on the page until the next turn (2026-10-01: "remains of the
     * bar on the page after it goes"). The daemon sends the two requests as one update, its quick grey clean.
     */
    private fun hideChrome(picture: Boolean = true) {
        val was = chrome.visibility == View.VISIBLE
        topBar.visibility = View.GONE; chrome.visibility = View.GONE
        requestPageUpdate(UpdateQuality.TEXT, picture = picture, darkClean = if (was) barsRect() else null)
    }

    private fun openSheet(v: View) {
        closeSheet(); hideChrome(picture = false); sheet = v; root.addView(v)   // the sheet comes up over the page in this frame: no picture of the page alone
        // a tap on the page around the panel closes the sheet, as its X or Back would: the Text panel has no X and hides
        // the menu's bar, so Back was the only way out of it (the panel keeps its own taps, Design.Sheet)
        if (v is Design.Sheet) v.setOnClickListener { if (sheet === v) dismissSheet() }
        // dark pages: the sheet's box gets the dark clean once its frame is up (2026-09-26: residue "going to the
        // section where jump to and such is located"). Left out for comings on 2026-10-01 at his ask ("only doing clean
        // on close") and put back the same day: "seems like they all need cleans". The daemon sends it with the page
        // update as one update, its quick grey clean.
        if (prefs.darkMode) v.postOnAnimation { v.postOnAnimation { v.postOnAnimation {
            if (sheet !== v || isFinishing || isDestroyed || !backend.fastPathAvailable) return@postOnAnimation
            val loc = IntArray(2); v.getLocationOnScreen(loc)
            backend.requestUpdate(Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height), UpdateQuality.CLEAN)
        } } }
    }
    /** Takes the sheet off (no longer [sheet] while it goes, so what its going sets off sees the page without it). */
    private fun closeSheet(darkClean: Rect? = null) { val s = sheet; sheet = null; sheetLeaving = null; askWaiting = null; peopleWaiting = false   /* closed by its X, Back or a tap beside it: nothing opens by itself later */
        s?.let { root.removeView(it) }; requestPageUpdate(UpdateQuality.TEXT, darkClean = darkClean) }

    /**
     * The sheet a row of which set a jump going (a Contents row, a note, More's jumps). It stays up until the page it asked
     * for lands and goes in that page's frame, with the page's clean (present). Taken off first, it bared the page being
     * left in a frame of its own, and the new page came a render later, while the panel still drove that frame.
     */
    private var sheetLeaving: View? = null

    /** A row of the sheet on screen jumps: [go] sets the page going, and the sheet goes when a page lands. */
    private fun jumpFromSheet(go: () -> Unit) { sheetLeaving = sheet; go() }

    /** The jump a sheet's row set going brings no page (none to go to, the render failed): the sheet goes as its X takes it. */
    private fun jumpCameToNothing() { val s = sheetLeaving ?: return; sheetLeaving = null; if (sheet === s) dismissSheet() }

    /**
     * In front again after another of the app's screens (Settings, the dictionaries, a Libby screen): one clean, once that
     * screen has gone from the glass, as after a sheet: owed to the sheet when one is up, or paid when a page on its way
     * lands (ScreenCleans, 2026-09-24, on ghosting when going back). Not a second one when the return has already
     * had its own (a status line changed there lays the page out again, and a small book lands it within the wait), and
     * not once the reader has left the front again.
     */
    override fun screenReturned() {
        val at = SystemClock.uptimeMillis()
        // once the screen left has gone from the glass, in either palette (the dark clean reads the page's black from the
        // frame, so it too wants the return painted first; the daemon also waits for its settle)
        window.decorView.postDelayed({
            if (isFinishing || isDestroyed || !com.bookedos.reader.epd.InFront.resumed(this) || cleanedAt >= at) return@postDelayed
            when {
                sheet != null -> sheetDirty = true
                relayoutPending || wanted >= 0 -> cleanOnLanding = true
                else -> requestPageUpdate(UpdateQuality.CLEAN)
            }
        }, PanelClean.AFTER_DIALOG_MS)
    }
    /** When a whole-screen clean was last asked for (uptime), so a return does not ask for a second. */
    private var cleanedAt = 0L

    /**
     * The reader closes a sheet: its X, Back, or a tap on the page. What changed under it (the Text panel's relayouts,
     * PDF View's renders, a clean that fell due) is paid for with one clean now, or, when the page it changed is still
     * on its way, when that page lands. A sheet replaced by another, or rebuilt in place, owes nothing yet.
     */
    private fun dismissSheet() {
        // dark pages: what the sheet leaves under the page's text once it has gone is residue only a push to black
        // reaches (2026-09-28: Contents "leaves residue of the screen when clicking X"); the sheet's box gets
        // the dark clean with the page (requestPageUpdate), as the box got it when the sheet opened. A clean owed to
        // the sheet's close covers the box: it is the page's whole clean then, and no box clean
        val dirty = sheetDirty
        closeSheet(darkClean = if (dirty) null else sheetPanelBox())
        if (dirty) {
            sheetDirty = false
            if (relayoutPending || wanted >= 0) cleanOnLanding = true else requestPageUpdate(owedClean())
        }
    }

    /**
     * The part of the page the sheet covered, on the screen: a sheet's panel, or a popup (the highlight's) whole. Null when
     * none is up. A popup's first child was taken for its panel, and its close cleaned only its "Add note" label.
     */
    private fun sheetPanelBox(): Rect? { val s = sheet ?: return null; return PanelClean.screenBox((s as? Design.Sheet)?.getChildAt(0) ?: s) }

    private fun listSheet(title: String, build: (LinearLayout) -> Unit): Design.Sheet {
        val s = Design.Sheet(this, title) { dismissSheet() }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        build(body)
        s.content.addView(InkScroll(this).apply { addView(body); layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(this@ReaderActivity, 560f)) })
        return s
    }

    private fun row(label: String, meta: String = "", depth: Int = 0, onClick: () -> Unit, onLong: (() -> Unit)? = null, weight: Int = 400, marked: Boolean = false): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(Design.dp(context, 20f + depth * 18f), 0, Design.dp(context, 20f), 0)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(context, 54f))
        isClickable = true; setOnClickListener { onClick() }; if (onLong != null) setOnLongClickListener { onLong(); true }
        addView(Design.text(context, label, 15f, weight).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
        if (marked) addView(Design.bookmarkMark(context))
        if (meta.isNotEmpty()) addView(Design.text(context, meta, 13f, weight, Design.SECONDARY).apply { setPadding(Design.dp(context, 12f), 0, 0, 0) })
    }

    /**
     * The contents, opened at the chapter the reader is in: that entry in bold and the list scrolled so it sits one row
     * down from the top. A hundred chapters in a list of ten rows meant flicking through pages of it on the panel to
     * reach the next chapter (Life of Pi, 2026-09-27); the chapters around the reader's are the ones wanted.
     */
    private fun openToc() {
        val b = book ?: return
        val here = pageIndex
        engine.post {
            val toc = b.toc()
            main.post {
                if (toc.isEmpty()) { toast("This book has no table of contents"); return@post }
                // the entry that starts last on or before this page; of several on one page, the last in contents order
                val current = toc.indices.lastOrNull { toc[it].page in 0..here }
                // the entries holding a bookmark (2026-11-17: the contents should show where one is), each the
                // entry that starts last on or before the bookmark's page, as the current one is found
                val marked = db.bookmarks(record.id).filter { it.pages > 0 }.mapNotNull { m -> val p = Pages.rescale(m.page, m.pages, pageCount); toc.indices.lastOrNull { toc[it].page in 0..p } }.toSet()
                var at: View? = null
                val s = listSheet("Contents") { body ->
                    for ((i, e) in toc.withIndex()) {
                        val r = row(e.title.ifBlank { "(untitled)" }, if (e.page >= 0) "${displayPage(e.page)}" else "", e.depth, { if (e.page >= 0) jumpFromSheet { goTo(e.page) } }, weight = if (i == current) 700 else 400, marked = i in marked)
                        if (i == current) at = r
                        body.addView(r); body.addView(Design.rowRule(this))
                    }
                }
                openSheet(s)
                at?.let { r -> scrollListTo(s, r) }
            }
        }
    }

    /** Once the sheet's list is laid out, scrolls it so [r] sits one row down from the top (in the list's first frame, so nothing repaints twice). */
    private fun scrollListTo(s: Design.Sheet, r: View) {
        val scroll = s.content.getChildAt(s.content.childCount - 1) as? InkScroll ?: return
        scroll.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(v: View, l: Int, t: Int, rr: Int, bb: Int, ol: Int, ot: Int, or: Int, ob: Int) {
                if (scroll.height <= 0 || r.height <= 0) return
                scroll.removeOnLayoutChangeListener(this)
                scroll.scrollTo(0, (r.top - r.height).coerceAtLeast(0))
            }
        })
    }

    /** Jump to the page holding [text] (a bookmark's words or a highlight), guessing from where it was when it had [pages] pages. */
    private fun goToAnchor(text: String, page: Int, pages: Int) {
        val b = book ?: return jumpCameToNothing()
        engine.post {
            val count = b.pageCount
            val guess = Pages.rescale(page, pages, count)
            // a search that fails goes to the guess: the jump always brings a page, which the sheet it came from waits for
            val idx = if (b.isReflowable && text.isNotBlank() && searchable(text)) (try { b.locate(Book.Anchors.anchorOf(text).ifBlank { text }, guess) } catch (_: Exception) { -1 }).let { if (it >= 0) it else guess } else guess
            Log.d(TAG, "go to '${text.take(30)}': guess $guess -> page $idx of $count")
            main.post { goTo(idx.coerceIn(0, (pageCount - 1).coerceAtLeast(0))) }
        }
    }

    // ------------------------------------------------------------------ ask about the book (offline, the book's own words)

    /**
     * The book's index of people and places (data/BookIndex), built from the pages' text when Ask about the book or People
     * and places is opened, and kept until the next layout. Until 2026-12-28 it was built at every open and every font or
     * margin change: the whole book read for two rows of the menu that are rarely opened.
     */
    private var bookIndex: BookIndex? = null
    private var indexGen = -1
    /** A question asked before the index was ready: answered the moment it is. */
    private var askWaiting: String? = null
    /** People and places was opened before the index was ready: its list takes the note's place the moment it is. */
    private var peopleWaiting = false
    private val indexWanted: Boolean get() = askWaiting != null || peopleWaiting
    /** How many times an index was started (the tests: an open and a font change start none). */
    internal var indexBuilds = 0
        private set

    /** Main thread: builds the index for the layout on the screen, unless it is there or on its way. A layout on its way starts it as it lands. */
    private fun startIndex() {
        val b = book ?: return
        val count = pageCount
        if (bookIndex != null || relayoutPending || indexGen == generation || count <= 0) return
        indexGen = generation; indexBuilds++
        val gen = generation
        val texts = ArrayList<String>(count)
        engine.post {
            fun chunk() {
                if (gen != generation) return
                val end = min(count, texts.size + TEXT_COUNT_CHUNK)
                for (q in texts.size until end) texts += try { b.text(q) } catch (_: Exception) { "" }
                if (texts.size < count) engine.post { chunk() }
                else { val ix = BookIndex.build(texts); main.post { if (gen == generation) { bookIndex = ix; Log.d(TAG, "book index: ${ix.entities.size} names from ${ix.pages} pages"); indexReady() } } }
            }
            chunk()
        }
    }

    private fun indexReady() {
        val q = askWaiting; val people = peopleWaiting
        askWaiting = null; peopleWaiting = false
        if (q != null) answer(q) else if (people) openPeople()
    }

    private var lastQuestion = ""
    private fun openAsk() {
        startIndex()   // while the question is typed
        val input = SteadyEdit(this).apply { setTextColor(Design.DIALOG_INK); hint = "Who is… / What happened with…"; inputType = InputType.TYPE_CLASS_TEXT; setText(lastQuestion); setSelection(lastQuestion.length); setPadding(Design.dp(context, 16f), Design.dp(context, 12f), Design.dp(context, 16f), Design.dp(context, 12f)) }
        Modal.show(Design.dialog(this).setTitle("Ask about the book").setView(input)
            .setPositiveButton("Ask") { _, _ -> val q = input.text.toString().trim(); if (q.isNotEmpty()) { lastQuestion = q; answer(q) } }
            .setNegativeButton("Cancel", null), input)
    }

    /** The answer sheet: the book's own sentences, up to the reader's page; a row jumps to its passage. */
    private fun answer(q: String) {
        val ix = bookIndex
        if (ix == null) {
            openSheet(Design.Sheet(this, q) { dismissSheet() }.also { it.content.addView(Design.sheetNote(this, "Reading the book…")) })
            askWaiting = q   // after openSheet, which closes the sheet before it and with it what was waited for
            startIndex()
            return
        }
        val a = ix.ask(q, pageIndex)
        val s = Design.Sheet(this, q) { dismissSheet() }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun excerpt(m: BookIndex.Mention) {
            body.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(Design.dp(context, 20f), Design.dp(context, 10f), Design.dp(context, 20f), Design.dp(context, 10f)); isClickable = true
                setOnClickListener { jumpFromSheet { goToAnchor(m.text, m.page, ix.pages) } }
                addView(Design.text(context, m.text, 14.5f, 400).apply { maxLines = 4; ellipsize = android.text.TextUtils.TruncateAt.END; setLineSpacing(0f, 1.2f) })
                val ch = chapters.titleAt(Pages.rescale(m.page, ix.pages, pageCount)).let { if (it.isBlank()) "" else "  ·  ${com.bookedos.reader.data.Chapters.displayName(it)}" }
                addView(Design.text(context, "p. ${displayPage(Pages.rescale(m.page, ix.pages, pageCount))}$ch", 12.5f, 400, Design.SECONDARY).apply { setPadding(0, Design.dp(context, 3f), 0, 0) })
            })
            body.addView(Design.rowRule(this))
        }
        val e = a.entity
        when {
            a.terms.isEmpty() -> body.addView(Design.sheetNote(this, "Ask about a person, a place or a thing in the book: “Who is Richard Parker?”, “What happened with the lifeboat?”"))
            e == null && a.mentions.isEmpty() -> body.addView(Design.sheetNote(this, if (a.ahead > 0) "Nothing about that up to your page; ${a.ahead} mention${if (a.ahead == 1) "" else "s"} ahead of you." else "Nothing in the book about “${a.terms.joinToString(" ")}”."))
            else -> {
                if (e != null) {
                    body.addView(Design.sectionLabel(this, "${e.name}  ·  ${e.count} mention${if (e.count == 1) "" else "s"}"))
                    if (a.intro != null) { body.addView(Design.sheetNote(this, "First appears on p. ${displayPage(Pages.rescale(a.intro.page, ix.pages, pageCount))}")); excerpt(a.intro) }
                    if (a.mentions.isNotEmpty()) body.addView(Design.sectionLabel(this, if (a.kind == BookIndex.Kind.WHO) "Since then" else "What the book says, in order"))
                } else body.addView(Design.sectionLabel(this, "Passages with “${a.terms.joinToString(" ")}”"))
                for (m in a.mentions) excerpt(m)
                if (a.ahead > 0) body.addView(Design.sheetNote(this, "${a.ahead} more ahead of your page, not shown."))
            }
        }
        val tall = min(Design.dp(this, 520f), resources.displayMetrics.heightPixels - Design.dp(this, 150f))
        s.content.addView(InkScroll(this).apply { addView(body); isVerticalScrollBarEnabled = false; layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, tall) })
        openSheet(s)
    }

    /** The book's people and places so far, most mentioned first; a row asks about that one. */
    private fun openPeople() {
        val ix = bookIndex
        if (ix == null) {
            openSheet(Design.Sheet(this, "People and places") { dismissSheet() }.also { it.content.addView(Design.sheetNote(this, "Reading the book…")) })
            peopleWaiting = true
            startIndex()
            return
        }
        val list = ix.people().filter { it.first.page <= pageIndex }.take(60)
        val s = Design.Sheet(this, "People and places") { dismissSheet() }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (list.isEmpty()) body.addView(Design.sheetNote(this, "No names found up to your page."))
        for (e in list) { body.addView(row(e.name, "${e.mentions.count { it.page <= pageIndex }}  ·  p. ${displayPage(Pages.rescale(e.first.page, ix.pages, pageCount))}", 0, { closeSheet(); lastQuestion = "Who is ${e.name}?"; answer(lastQuestion) })); body.addView(Design.rowRule(this)) }
        val tall = min(Design.dp(this, 520f), resources.displayMetrics.heightPixels - Design.dp(this, 150f))
        s.content.addView(InkScroll(this).apply { addView(body); isVerticalScrollBarEnabled = false; layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, tall) })
        openSheet(s)
    }

    private fun openNotes() {
        val list = db.highlights(record.id)
        openSheet(listSheet("Highlights and notes") { body ->
            if (list.isEmpty()) body.addView(Design.sheetNote(this, "No highlights yet."))
            for (h in list) {
                body.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL; setPadding(Design.dp(context, 20f), Design.dp(context, 12f), Design.dp(context, 20f), Design.dp(context, 12f))
                    isClickable = true; setOnClickListener { jumpFromSheet { goToAnchor(h.anchor.ifBlank { h.text }, h.page, h.pages) } }
                    setOnLongClickListener { editHighlight(h); true }
                    addView(Design.text(context, h.text, 15f).apply { maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END })
                    if (h.note.isNotEmpty()) addView(Design.text(context, h.note, 14f, 400).apply { setPadding(0, Design.dp(context, 4f), 0, 0); setTypeface(typeface, android.graphics.Typeface.ITALIC) })
                    addView(Design.text(context, "p. ${highlightPage(h)}", 12.5f, 400, Design.SECONDARY).apply { setPadding(0, Design.dp(context, 4f), 0, 0) })
                })
                body.addView(Design.rowRule(this))
            }
            if (list.isNotEmpty()) body.addView(Design.pillButton(this, "Export as text", Design.Icon.SHARE, false) { exportAnnotations() }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(context, 52f)).apply { setMargins(Design.dp(context, 20f), Design.dp(context, 12f), Design.dp(context, 20f), Design.dp(context, 12f)) } })
        })
    }

    /** A highlight's page as the reader shows pages, from wherever it was last placed (another layout, in proportion). */
    private fun highlightPage(h: Db.Highlight) = displayPage(Pages.rescale(h.page, h.pages, pageCount))

    private fun editHighlight(h: Db.Highlight) {
        closeSheet()
        noteDialog(h.text, h.note, onSave = { db.setNote(h.id, it); highlightsChanged(); requestPageUpdate(UpdateQuality.TEXT) },
            onDelete = { db.deleteHighlight(h.id); highlightsChanged(); requestPageUpdate(UpdateQuality.TEXT) })
    }

    private fun exportAnnotations() {
        val text = notesMarkdown(record.title, record.author, db.highlights(record.id)) { highlightPage(it) }
        val dir = File(cacheDir, "export").also { it.mkdirs() }
        val f = File(dir, record.title.replace(Regex("[^A-Za-z0-9 _-]"), "").ifBlank { "book" } + " - notes.md")
        f.writeText(text)
        val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", f)
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/markdown").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Export notes"))
    }

    // ------------------------------------------------------------------ search

    private lateinit var searchLabel: TextView
    private fun buildSearchBar(): LinearLayout = Design.bar(this, 52f, Design.PAPER, 12f, 4f).apply {
        // at the bottom: the top edge is the system's swipe-for-bars zone while the bars are hidden, and taps there were eaten
        layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(this@ReaderActivity, 52f), Gravity.BOTTOM).apply { bottomMargin = Design.dp(this@ReaderActivity, 6f) }
        background = android.graphics.drawable.GradientDrawable().apply { setColor(Design.PAPER); setStroke(Design.dp(this@ReaderActivity, 2f), Design.INK) }
        searchLabel = Design.text(this@ReaderActivity, "", 14f, 500).apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f); maxLines = 1 }
        addView(searchLabel)
        addView(Design.pillButton(this@ReaderActivity, "Previous", Design.Icon.BACK, false) { findFrom(pageIndex - 1, -1) })
        addView(Design.spacer(this@ReaderActivity).apply { layoutParams = LinearLayout.LayoutParams(Design.dp(context, 6f), 1) })
        addView(Design.pillButton(this@ReaderActivity, "Next", Design.Icon.CHEVRON_RIGHT, true) { findFrom(pageIndex + 1, 1) })
        addView(Design.IconButton(this@ReaderActivity, Design.Icon.CLOSE).apply { setOnClickListener { closeSearch() } })
    }

    private fun openSearch() {
        hideChrome()
        val input = SteadyEdit(this).apply { setTextColor(Design.DIALOG_INK); hint = "Find in book"; inputType = InputType.TYPE_CLASS_TEXT; setText(searchNeedle); setSelection(searchNeedle.length); setPadding(Design.dp(context, 16f), Design.dp(context, 16f), Design.dp(context, 16f), Design.dp(context, 16f)) }
        // the hit is shown without a clean of its own: the dialog's clean, held for the hit's page, follows once its window
        // and keyboard have gone and the page has landed
        Modal.show(Design.dialog(this).setTitle("Search").setView(input)
            .setPositiveButton("Find") { _, _ -> val q = input.text.toString().trim(); if (q.isNotEmpty()) { searchNeedle = q; searchLabel.text = "\"$q\""; searchBar.visibility = View.VISIBLE; holdDialogClean(); findFrom(pageIndex, 1, clean = false) } }
            .setNegativeButton("Cancel", null), input)
    }

    /** The search bar goes: a search still running stops where it is, and its boxes go from the page. */
    private fun closeSearch() { stopSearch(); searchNeedle = ""; searchBar.visibility = View.GONE; loadOverlays() }

    /** Bumped to stop a search: read by the engine between screens. */
    @Volatile private var searchGen = 0
    private var searching = false
    private fun stopSearch() { searchGen++; searching = false; releaseDialogClean() }

    /**
     * Looks for the needle from screen [start] in direction [dir], ten screens at a time with the queue in between, so a
     * turn's render, a save or a link waits for one slice, not for the whole book. It stops when the bar is closed, on
     * Back, when the screen goes, and when the book is laid out again (its screen numbers would be the old layout's). It
     * used to run on to the end of the book whatever happened, and then jump to its hit.
     */
    private fun findFrom(start: Int, dir: Int, clean: Boolean = true) {
        val b = book ?: return; val q = searchNeedle; if (q.isEmpty()) return
        val gen = ++searchGen; val layout = generation; val count = pageCount
        searching = true
        searchLabel.text = "Searching…"
        var i = start; var n = 0
        fun slice() {
            val end = n + SEARCH_SLICE
            while (i in 0 until count && n < count && n < end) {
                if (gen != searchGen || layout != generation) return
                if (try { b.search(i, q).isNotEmpty() } catch (_: Exception) { false }) { val f = i; main.post { found(gen, layout, q, f, dir, clean) }; return }
                i += dir; n++
            }
            if (gen != searchGen || layout != generation) return
            if (i in 0 until count && n < count) engine.post { slice() } else main.post { found(gen, layout, q, -1, dir, clean) }
        }
        engine.post { slice() }
    }

    /**
     * The search's answer, on the main thread: screen [f] (-1: none), unless it was stopped or the book laid out since.
     * A Find's hit lands without a clean of its own while the dialog's clean is still held for it (present). A page that
     * landed first (a turn while it searched) took that clean with it, so the hit then brings its own; it used to come
     * with none.
     */
    private fun found(gen: Int, layout: Int, q: String, f: Int, dir: Int, clean: Boolean) {
        if (gen != searchGen || layout != generation) return
        searching = false
        if (f >= 0) { searchLabel.text = "\"$q\"  p. ${displayPage(f)}"; goTo(f, clean || !dialogJump) }
        else { searchLabel.text = "\"$q\"  not found ${if (dir > 0) "after" else "before"} this page"; releaseDialogClean() }
    }

    // ------------------------------------------------------------------ typography and PDF view

    private fun openTypography() {
        val panel = TextPanel(this, { typo }, { prefs.darkMode }, { on -> if (prefs.darkMode != on) { prefs.darkMode = on; recreate() } },
            // each change lays the book out again behind the sheet, the page above it the live preview; no clean while the
            // sheet is up (it would flash the sheet with the page, once a tap): one when it is closed (dismissSheet)
            onChange = { saveTypo(); sheetDirty = true; relayout(restore = false, keepCurrent = true, clean = false); saveProgressSoon() },
            onUseForAll = { prefs.typography = typo.copy(); toast("Saved as the default for every book") },
            onReset = { val before = typo.copy(); typo = prefs.typography; db.saveTypography(record.id, ""); record.typography = ""
                if (typo != before) { sheetDirty = true; relayout(restore = false, keepCurrent = true, clean = false) } },
            onClose = { dismissSheet() })
        openSheet(panel.sheet)
    }

    private fun step(size: Float, dir: Int): Float? { val i = Typography.SIZES.indexOfFirst { abs(it - size) < 0.01f }.let { if (it < 0) Typography.SIZES.indexOfFirst { it >= size }.coerceAtLeast(0) else it }; val j = i + dir; return if (j in Typography.SIZES.indices) Typography.SIZES[j] else null }
    private fun saveTypo() { val j = typo.toJson(); record.typography = j; db.saveTypography(record.id, j) }

    private fun openPdfView() {
        val s = Design.Sheet(this, "View") { dismissSheet() }
        val c = s.content
        // the page behind the sheet is rendered again with each change, and cleaned once, when the sheet is closed
        fun apply() { db.savePdfView(record.id, pdfView.toJson()); offX = 0f; offY = 0f; newPages(); clearCache(); sheetDirty = true; show(pageIndex, clean = false) }
        fun refresh() { closeSheet(); openPdfView() }
        /** [f] changes the view; nothing is rendered when it did not (the choice already in force, a zoom at its end). */
        fun change(f: () -> Unit) { val before = pdfView.toJson(); f(); if (pdfView.toJson() != before) apply(); refresh() }
        c.addView(Design.sectionLabel(this, "Fit"))
        val modes = listOf("fit-page", "fit-width", "zoom")
        c.addView(Design.segmented(this, listOf("Whole page", "Width", "Zoom ${(pdfView.zoom * 100).toInt()}%"), modes.indexOf(pdfView.mode).coerceAtLeast(0)) { i -> change { pdfView.mode = modes[i] } })
        c.addView(LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(Design.dp(context, 20f), Design.dp(context, 10f), Design.dp(context, 20f), 0)
            addView(Design.pillButton(context, "Zoom out", Design.Icon.BACK, false) { change { pdfView.mode = "zoom"; pdfView.zoom = (pdfView.zoom / 1.25f).coerceAtLeast(1f) } })
            addView(Design.spacer(context).apply { layoutParams = LinearLayout.LayoutParams(Design.dp(context, 10f), 1) })
            addView(Design.pillButton(context, "Zoom in", Design.Icon.ZOOM, false) { change { pdfView.mode = "zoom"; pdfView.zoom = (pdfView.zoom * 1.25f).coerceAtMost(6f) } })
        })
        c.addView(Design.sectionLabel(this, "Margins"))
        c.addView(Design.switchRow(this, "Crop white margins", pdfView.crop, true) { change { pdfView.crop = !pdfView.crop } })
        openSheet(s)
    }

    private fun openMore() {
        val s = Design.Sheet(this, record.title) { dismissSheet() }
        val c = s.content
        c.addView(row("Ask about the book…", "", 0, { closeSheet(); openAsk() }))
        c.addView(Design.rowRule(this))
        c.addView(row("People and places", "", 0, { closeSheet(); openPeople() }))
        c.addView(Design.rowRule(this))
        c.addView(row("Go to page…", "", 0, { closeSheet(); promptGoTo() }))
        c.addView(Design.rowRule(this))
        val (fp, fn, fa) = prefs.furthest(record.id)
        if (fn > 0) { c.addView(row("Jump to furthest read", "p. ${displayPage(Pages.rescale(fp, fn, pageCount))}", 0, { jumpFromSheet { goToAnchor(fa, fp, fn) } })); c.addView(Design.rowRule(this)) }
        val marks = db.bookmarks(record.id)
        if (marks.isNotEmpty()) {
            val m = marks.first()
            c.addView(row("Jump to bookmark", "p. ${displayPage(Pages.rescale(m.page, m.pages, pageCount))}", 0, { jumpFromSheet { goToAnchor(m.label, m.page, m.pages) } })); c.addView(Design.rowRule(this))
        }
        // asked for by name: a flash whatever the palette, the one clean that reaches residue on pixels that do not change
        // the palette's clean: the flash in the light, the dark clean on dark pages (nothing bright); on dark pages the
        // white flash stays available by name, the one clean that also re-drives the text (2026-09-26)
        c.addView(row("Clean the screen", "", 0, { closeSheet(); requestPageUpdate(UpdateQuality.CLEAN) }))
        if (prefs.darkMode) { c.addView(Design.rowRule(this)); c.addView(row("Flash the screen", "", 0, { closeSheet(); requestPageUpdate(UpdateQuality.FLASH) })) }
        c.addView(Design.rowRule(this))
        c.addView(row("Status Line Options", "", 0, { closeSheet(); openStatusSheet() }))
        c.addView(Design.rowRule(this))
        // the mark alone: the whole record written from this copy could put back an older place than the one saved since
        c.addView(row(if (record.finished) "Mark as unfinished" else "Mark as finished", "", 0, { record.finished = !record.finished; db.saveFinished(record.id, record.finished); dismissSheet() }))
        c.addView(Design.rowRule(this))
        c.addView(row("Settings", "", 0, { closeSheet(); startActivity(Intent(this, SettingsActivity::class.java)) }))
        c.addView(Design.rowRule(this))
        openSheet(s)
    }


    /** the status line settings while they are open: the book behind is laid out for them once, when they close */
    private var statusSheet: StatusConfigurator? = null

    /**
     * The status line settings (StatusConfigurator). Nothing is laid out behind the sheet while it is open (a wake does
     * not either, see onResume): once it has gone, the page is brought in line with the saved line once (statusClosed).
     */
    internal fun openStatusSheet() {
        val c = StatusConfigurator(this, prefs, onClose = { dismissSheet() }) { changed -> statusSheet = null; if (!isDestroyed) statusClosed(changed) }
        statusSheet = c
        openSheet(c.sheet)
    }

    /**
     * The status line settings have gone. [changed] says the line is not what it was when they opened; the page is also
     * brought in line when what it shows is not the saved line, which happens when the minute's tick or a side-button
     * turn drew an edit behind the sheet that was then undone. Otherwise nothing is done.
     */
    private fun statusClosed(changed: Boolean) { if (changed || !statusShown()) statusChanged(); armClock() }
    /** The minute's tick, from the next minute: at onStart, and when the status sheet closes (it stops itself while the line shows neither the clock nor the battery). */
    internal fun armClock() { main.removeCallbacks(clockTick); main.postDelayed(clockTick, 60_000L - (System.currentTimeMillis() % 60_000L)) }

    /**
     * Whether the page shows the saved line: laid out for its bands and chapter starts, drawn in its places and styles,
     * and (once there is a page) the progress line as set.
     */
    private fun statusShown(): Boolean {
        val l = prefs.statusLayout
        return PageView.bands(l) == bands && (chaptersWanted || !wantsChapters(l)) && page.statusLayout == l && (pageCount <= 0 || page.progress == progressAt())
    }

    /**
     * The status line is not what the page shows. The book is laid out again only when the bands moved or a chapter item
     * now needs the chapter starts (a page render, which ends in a clean); otherwise the line is drawn again and the page
     * cleaned once.
     */
    private fun statusChanged() {
        page.progress = progressAt()
        val l = prefs.statusLayout
        if (PageView.bands(l) != bands || (wantsChapters(l) && !chaptersWanted)) {
            Log.d(TAG, "status line changed: laying the book out for bands ${PageView.bands(l)}")
            relayout(restore = false, keepCurrent = true)
            // its first page draws the line; with no book open (still opening, or unreadable) the line is drawn now
            if (book == null) updateStatus()
        } else {
            Log.d(TAG, "status line changed: drawing it again")
            updateStatus()
            requestPageUpdate(UpdateQuality.CLEAN)
        }
    }

    private fun promptGoTo() {
        val phys = physicalKnown(); val top = if (phys) physicalPages() else pageCount
        val input = SteadyEdit(this).apply { inputType = InputType.TYPE_CLASS_NUMBER; hint = "1 to $top"; setTextColor(Design.DIALOG_INK); setPadding(Design.dp(context, 16f), Design.dp(context, 16f), Design.dp(context, 16f), Design.dp(context, 16f)) }
        // the jump is shown without a clean of its own: the dialog's clean, held for the page, follows once its window and
        // keyboard have gone and the page has landed
        Modal.show(Design.dialog(this).setTitle("Go to page").setView(input)
            .setPositiveButton("Go") { _, _ -> input.text.toString().toIntOrNull()?.let { n ->
                val idx = if (phys) Pages.screenFor(n, physicalPages(), pageCount) else n - 1
                if (idx in 0 until pageCount) { holdDialogClean(); goTo(idx, clean = false) }
            } }.setNegativeButton("Cancel", null), input)
    }

    private fun toast(s: String) = PanelClean.toast(this, s)

    // ------------------------------------------------------------------ lifecycle

    /** The palette this screen was built in: Dark App switched in Settings meanwhile rebuilds it, as the shelf does. */
    private var builtDark = false

    /**
     * The system's night mode switching while this screen is up (Battery Saver, the Quick Panel's Dark): with the Theme at
     * System default the screen is built again in the other palette, as a switch in Settings builds it; with Light or
     * Dark chosen nothing happens, the book stays open (the manifest keeps uiMode for this).
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::prefs.isInitialized && prefs.theme == Prefs.THEME_SYSTEM && prefs.darkMode != builtDark) recreate()
    }

    /** Debug builds only: `adb shell am broadcast -a com.bookedos.reader.NUDGE` makes the window compose one more frame
     *  (a 1 px view toggled), for measuring the display plane's one-frame lag behind the compositor (2026-09-30). */
    private val nudge by lazy { if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { nudgeView.alpha = if (nudgeView.alpha < 0.5f) 1f else 0.4f; nudgeView.invalidate(); android.util.Log.i("Reader", "nudge: one more frame") }
    } else null }
    private var nudgeOn = false
    private val nudgeView by lazy { View(this).apply { setBackgroundColor(android.graphics.Color.BLACK); layoutParams = FrameLayout.LayoutParams(1, 1); root.addView(this) } }

    override fun onResume() {
        super.onResume()
        if (isFinishing) return
        // once per screen: it was registered again at every return to the book (the system logged "already registered")
        if (!nudgeOn) nudge?.let { nudgeOn = runCatching { registerReceiver(it, android.content.IntentFilter("com.bookedos.reader.NUDGE"), Context.RECEIVER_EXPORTED) }.isSuccess }
        // the reading opt-ins (Settings): the screen kept on from now, and Do Not Disturb while the book is in front
        pageOn.touched(); Quiet.reading(this)
        if (prefs.darkMode != builtDark) { recreate(); return }
        // back from sleep with the status line settings still open: they bring the page in line when they close
        if (statusSheet != null) return
        page.progress = progressAt()
        // the status line may have changed in Settings: other bands, or a chapter item that needs the chapter starts, lay
        // the book out again; otherwise the line is only drawn again
        val l = prefs.statusLayout
        if (book != null && (PageView.bands(l) != bands || (wantsChapters(l) && !chaptersWanted))) relayout(restore = false, keepCurrent = true)
        else if (pageCount > 0) updateStatus()
    }

    override fun onPause() {
        super.onPause()
        pageOn.paused(); Quiet.away(this)
        main.removeCallbacks(saveRunnable); saveRunnable.run()
        prefs.flush()   // the turns' pace and furthest page, kept in memory until now
    }

    /**
     * The minute's clock runs only while the screen can be seen (sweep of 2026-09-26: it went on waking the app once a
     * minute behind the home screen until Android ended the process, about 10 ms each, the only thing the reader did by
     * itself then). onResume draws the line as the screen comes back, so the clock is right the moment it is seen.
     * The neighbours given up while hidden ([dropNeighbours]) are drawn again, before the reader turns to them: both
     * sides, starting with the side the last turn went to (follow-up, 2026-09-26). The trim also comes with the screen
     * going off, and before the sweep every page once shown stayed cached, so a turn back just after waking came from the
     * cache; with only one side drawn again it rendered instead, about 130 ms. Drawing both keeps page turns as they were.
     */
    override fun onStart() {
        super.onStart()
        armClock()
        if (neighboursDropped) { neighboursDropped = false; prefetch(lastDirection); prefetch(-lastDirection) }
    }

    override fun onStop() {
        super.onStop()
        main.removeCallbacks(clockTick)
    }

    /**
     * Hidden (the home screen, another app, the screen off): the prefetched pages go, about 8.5 MB each plus the same
     * again as a texture once drawn (sweep of 2026-09-26: the app kept 135 MB at the home screen, among the first
     * processes Android ends when memory is short). The page on the glass stays; onStart draws both neighbours again.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) dropNeighbours()
    }

    /** Whether [dropNeighbours] has let the prefetched pages go since the screen was last started. */
    private var neighboursDropped = false

    /** Every cached page but the one on the glass is recycled; a prefetch on its way still lands. */
    private fun dropNeighbours() {
        val it = cache.entries.iterator()
        while (it.hasNext()) { val e = it.next(); if (e.value !== shown) { it.remove(); drop(e.value) } }
        neighboursDropped = true
    }

    /** "Keep the page on" (Settings): the minutes run from the last touch or key, on the page, a sheet or the menu. */
    private val pageOn by lazy { PageOn(window) { prefs.keepPageOnMinutes } }
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean { if (ev.actionMasked == MotionEvent.ACTION_DOWN) pageOn.touched(); return super.dispatchTouchEvent(ev) }
    override fun dispatchKeyEvent(event: KeyEvent): Boolean { if (event.action == KeyEvent.ACTION_DOWN) pageOn.touched(); return super.dispatchKeyEvent(event) }

    /** singleTop: a second book handed to the running reader replaces the current one. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val id = intent.getLongExtra(EXTRA_BOOK, -1)
        if (id > 0 && (!this::record.isInitialized || id != record.id)) { finish(); startActivity(Intent(this, ReaderActivity::class.java).putExtra(EXTRA_BOOK, id)) }
    }

    override fun onDestroy() {
        if (nudgeOn) nudge?.let { runCatching { unregisterReceiver(it) } }
        main.removeCallbacks(clockTick)
        // the update ring's file and map (sweep of 2026-09-26: one left open per book opened); the ring stays as it is
        pictures.close()
        if (this::backend.isInitialized) backend.close()
        super.onDestroy()
        stopSearch()
        inflight?.abort()
        generation++
        book = null
        engine.post { opened?.close(); opened = null; engineThread.quitSafely() }
        if (this::page.isInitialized) page.bitmap = null
        val all = cache.values.toMutableList(); shown?.let { if (all.none { r -> r === it }) all.add(it) }
        for (r in all) r.bitmap.recycle()
        cache.clear(); shown = null
    }

    // ------------------------------------------------------------------ for the tests

    /** Waits until the engine thread has run everything posted to it so far. */
    internal fun engineIdle(timeoutMs: Long = 5_000) { val l = CountDownLatch(1); engine.post { l.countDown() }; l.await(timeoutMs, TimeUnit.MILLISECONDS) }
    /** The screen on the glass and the screens in the layout. */
    internal val place: Pair<Int, Int> get() = pageIndex to pageCount
    /** The words of screen [idx] of the layout the engine has now, read on the engine thread. */
    internal fun textOfPage(idx: Int): String { val b = book ?: return ""; var t = ""; val l = CountDownLatch(1); engine.post { t = try { b.text(idx) } catch (_: Exception) { "" }; l.countDown() }; l.await(20, TimeUnit.SECONDS); return t }
    /** The contents as the Contents sheet lists them, read on the engine thread. */
    internal fun contentsForTest(): List<Book.TocEntry> { val b = book ?: return emptyList(); var t = emptyList<Book.TocEntry>(); val l = CountDownLatch(1); engine.post { t = try { b.toc() } catch (_: Exception) { emptyList() }; l.countDown() }; l.await(20, TimeUnit.SECONDS); return t }
    /** The pages held rendered, the one on the glass among them when it is cached. */
    internal val cachedPages: Set<Int> get() = cache.keys.toSet()
    /** Whether the minute's clock is waiting to run. */
    internal val clockQueued: Boolean get() = main.hasCallbacks(clockTick)

    companion object {
        /** Where the status line of each book's saved page is kept, for the next open's preview. */
        private const val STATUS_PREFS = "reader_status_lines"
        const val EXTRA_BOOK = "book"
        /** screens searched between visits to the engine's queue (about 0.1 s) */
        private const val SEARCH_SLICE = 10
        /** screens counted between visits to the engine's queue */
        private const val TEXT_COUNT_CHUNK = 8

        /**
         * Saves of a book's place on their way to the database, by the book's file: a screen's save runs on its own
         * engine, and the next screen of the book waits for it before reading where to open (placeSaved).
         */
        private val saving = java.util.concurrent.ConcurrentHashMap<String, CountDownLatch>()
        /** the longest that wait: the engine the save waits on may be finishing a page first */
        private const val SAVE_WAIT_MS = 3_000L

        /** The page between the status [bands] on a [w] x [h] view: where the book is laid out, rendered and drawn. */
        internal fun bookArea(w: Int, h: Int, bands: PageView.Bands): Rect = Rect(0, bands.top, w, (h - bands.bottom).coerceAtLeast(bands.top))

        /** How a book is opened: the engine on the device; a stand-in in the tests. */
        @JvmStatic internal var openBook: (File, Typography) -> Book = { f, t -> Book.open(f, t) }
        /** The panel's channel when set (a recorder in the tests); otherwise the daemon's ring when it is there, else none. */
        @JvmStatic internal var panelFor: ((Activity) -> DeviceBackend)? = null

        /** A bookmark label with words to find: not the "Page N" of a page that had none, which no page's text contains. */
        internal fun searchable(label: String) = !PLACEHOLDER.matches(label.trim())
        private val PLACEHOLDER = Regex("Page \\d+")

        /**
         * [h]'s page as this screen shows it (highlightPage), from [b]'s record alone, for Settings' export of every book's
         * notes: its place carried over to the book's last layout, then as a page of the book's counted text. A book whose
         * text was never counted (a PDF, or one not read long enough) shows the screen, from 1, as this screen does then.
         */
        internal fun savedPage(b: Db.Book, h: Db.Highlight): Int =
            Pages.shown(Pages.rescale(h.page, h.pages, b.pageCount), b.pageCount, if (b.textChars > 0) Pages.total(b.textChars) else 0)

        /** The notes as Markdown: each passage quoted, its note, and its page as the reader shows pages ([pageOf]). */
        internal fun notesMarkdown(title: String, author: String, highlights: List<Db.Highlight>, pageOf: (Db.Highlight) -> Int): String {
            val sb = StringBuilder("# $title\n")
            if (author.isNotEmpty()) sb.append("$author\n")
            sb.append("\n")
            for (h in highlights) { sb.append("> ${h.text}\n"); if (h.note.isNotEmpty()) sb.append("${h.note}\n"); sb.append("(p. ${pageOf(h)})\n\n") }
            return sb.toString()
        }

        private const val TAG = "Reader"
        fun open(ctx: Context, id: Long) = ctx.startActivity(Intent(ctx, ReaderActivity::class.java).putExtra(EXTRA_BOOK, id))
    }
}
