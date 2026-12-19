// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.plugin.libby

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.text.InputType
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.bookedos.reader.data.Chapters
import com.bookedos.reader.data.Prefs
import com.bookedos.reader.data.ReadingTime
import com.bookedos.reader.data.StatusFacts
import com.bookedos.reader.data.StatusItem
import com.bookedos.reader.data.StatusLayout
import com.bookedos.reader.data.Typography
import com.bookedos.reader.dict.Dictionary
import com.bookedos.reader.epd.DeviceBackend
import com.bookedos.reader.epd.EpdBridgeBackend
import com.bookedos.reader.epd.InFront
import com.bookedos.reader.epd.PlainBackend
import com.bookedos.reader.epd.UpdateQuality
import com.bookedos.reader.ui.DefinitionView
import com.bookedos.reader.ui.Design
import com.bookedos.reader.ui.DictionariesActivity
import com.bookedos.reader.ui.Modal
import com.bookedos.reader.ui.PageOn
import com.bookedos.reader.ui.PageView
import com.bookedos.reader.ui.PanelClean
import com.bookedos.reader.ui.Quiet
import com.bookedos.reader.ui.SettingsActivity
import com.bookedos.reader.ui.StatusConfigurator
import com.bookedos.reader.ui.SteadyEdit
import com.bookedos.reader.ui.TextPanel
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.min
import com.bookedos.reader.ui.InkScroll

/**
 * A protected Libby loan read inside BookedReader, looking and behaving like a book on the shelf.
 *
 * Libby's own reader opens the loan (the signed pass from [LibbyApi.openLoan]) and decodes its pages, as it is licensed
 * to: this app never decodes, copies or keeps the book, and the loan ends on Libby's terms. Everything around and on the
 * page is this app's (assets/libby_skin.js does the page side):
 *  - the page: our typography and margins, laid out by Libby's own pagination so nothing is skipped; dark mode is the
 *    reading screen's, the whole page drawn inverted, pictures too;
 *  - the status line, the progress line, the menu and its Text, Contents and More sheets: the reading screen's pieces;
 *  - every touch and key: tap zones (the status bands included), swipes, side buttons, a long press to select words
 *    (highlight, note, dictionary), a tap on a highlight or a link; Libby's reader never receives a touch or key, and
 *    never takes the focus, so its own menus never open and its own page turns never run behind this window's back;
 *  - bookmarks, highlights with notes, and search: this window's menus and page marks over Libby's own bookmarks,
 *    highlights and search, so every mark stays in Libby and follows the person to Libby on their other devices. Book
 *    text reaches this window only to be shown: the word under a finger, a passage being highlighted, a search hit's
 *    surrounding words; none of it is stored here, and there is no Copy;
 *  - the panel: a page turn is left to the daemon's settled repaint and every Nth turn is a clean, as on the shelf's books;
 *    a burst of Text changes is laid out once, and the page cleaned once when the Text sheet closes; a clean that falls
 *    due under any sheet waits for its close, and one due under one of Libby's questions is left to the question's close.
 * Libby keeps the place in step with the person's other devices by itself. Its reader session (cookies, storage) stays
 * on this device: res/xml/backup_rules.xml and data_extraction_rules.xml leave app_webview out.
 *
 * Reading without a connection (2026-10-02: "libby allows you to download books not needing a wifi connection
 * ... Add the option for it to be downloaded"): More > "Download for offline" asks Libby's reader to keep its own copy
 * of the book, inside the web view's storage, the way Libby's app keeps a downloaded title (the skin's offline hooks);
 * this app keeps only the person's choice, whether the reader said the copy was complete, and the reader's address the
 * loan was last opened at ([LibbyStore.Offline]). Opened with no connection, such a loan is loaded at that address
 * straight away, with nothing asked of Libby's servers, and the reader serves it from its copy; a loan not kept that
 * way says so instead of "No connection". The copy goes with the loan, as it does in Libby.
 */
open class LibbyReadActivity : Activity(), com.bookedos.reader.ui.ScreenCleans.CleansItself {
    /**
     * True in [LibbyDownloadActivity]: the reader runs unseen over the library only to fetch Libby's copy of the book for
     * reading offline. Nothing of it is drawn or touched, the panel is never asked to paint, no Do Not Disturb, no question
     * is put, and it closes once the copy is complete or cannot be made.
     */
    protected open val unseen = false


    private lateinit var prefs: Prefs
    private lateinit var store: LibbyStore
    private lateinit var root: FrameLayout
    private lateinit var page: PageView
    private lateinit var web: WebView
    private lateinit var touch: View
    private lateinit var cover: TextView
    private lateinit var topBar: LinearLayout
    private lateinit var chrome: LinearLayout
    private lateinit var pctLabel: TextView
    /** Over Libby's page: the selection, the bookmark ribbon and the search hit, drawn as the reading screen draws them. */
    private lateinit var marks: PageView
    private lateinit var selectionBar: LinearLayout
    private lateinit var defineButton: View
    private lateinit var searchBar: LinearLayout
    private lateinit var searchLabel: TextView
    private lateinit var bookmarkButton: ImageView
    private var sheet: View? = null
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var backend: DeviceBackend = PlainBackend()
    private lateinit var typo: Typography

    private var cardId = ""; private var titleId = ""; private var kind = "ebook"; private var title = ""
    /** The skin is on and the page is ours: until then a cover hides Libby's own first layout. */
    private var skinned = false
    /** The skin is going on (injected, waiting for Libby's reader): a second page-finished does not start it again. */
    private var skinning = false
    /** Libby's page process has gone: nothing more is asked of the web view. */
    private var webGone = false
    private var where = Where()
    private var turnsSinceClean = 0
    private var lastTurnAt = 0L

    /** Where the reader is: the book, what is left of this chapter (a share of the book), pages as the shelf counts them,
     *  whether this page holds one of Libby's bookmarks, and whether the skin still has page turns to make. */
    data class Where(val percent: Float = 0f, val chapterLeft: Float = 0f, val chapter: String = "", val page: Int = 0, val pages: Int = 0, val bookmarked: Boolean = false, val spine: Int = 0, val turning: Boolean = false)

    /** One of Libby's marks on this book: a bookmark (no quote) or a highlight, with its note. */
    data class Mark(val uuid: String, val quote: String, val note: String, val chapter: String, val percent: Float)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lastConfig = Configuration(resources.configuration)
        prefs = Prefs(this); store = LibbyStore(this)
        Design.setDark(prefs.darkMode)
        cardId = intent.getStringExtra(EXTRA_CARD).orEmpty(); titleId = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        kind = intent.getStringExtra(EXTRA_KIND) ?: "ebook"; title = intent.getStringExtra(EXTRA_NAME).orEmpty()
        if (cardId.isEmpty() || titleId.isEmpty()) { finish(); return }
        typo = Typography.fromJson(store.typography(titleId)) ?: prefs.typography
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) WebView.setWebContentsDebuggingEnabled(true)
        backend = panelFor?.invoke(this) ?: try { EpdBridgeBackend(this).let { if (it.fastPathAvailable) it else { it.close(); PlainBackend() } } } catch (_: Exception) { PlainBackend() }

        // the page is the whole panel, as on the reading screen: no status or navigation bar
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (!unseen) WindowCompat.getInsetsController(window, window.decorView).apply {   // unseen: the bars stay as the screen below has them
            hide(WindowInsetsCompat.Type.systemBars()); systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        // see-through until the page is ours (Theme.Reader.Unseen, 2026-10-18: no blank screen while a downloaded book
        // opens): the shelf stays on the glass, Libby's own first layout is never shown, and the page comes in with one clean
        root = FrameLayout(this).apply { setBackgroundColor(Color.TRANSPARENT) }
        page = PageView(this).apply { layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT); dark = prefs.darkMode }
        root.addView(page)
        web = buildWeb().apply { layoutParams = pageArea() }
        web.visibility = View.INVISIBLE
        root.addView(web)
        marks = PageView(this).apply { layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT); paintsPaper = false; dark = prefs.darkMode }
        root.addView(marks)
        // every touch on the screen is this app's, the status bands included; Libby's reader never sees one
        touch = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setOnTouchListener { _, e -> onPageTouch(e) }
        }
        root.addView(touch)
        // a blank paper cover, no words (2026-10-18: "Opening book" showed the library through it; the words went with
        // it), and in dark mode the cover's own full update in the dark table pushes the library's ink out of the panel
        cover = Design.text(this, "", 15f, 400, Design.SECONDARY).apply {
            gravity = Gravity.CENTER; setBackgroundColor(Design.PAPER); isClickable = true
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        // the cover is not shown any more (see the window above); it stays as the object the rest of the code knows
        // the search bar goes under the menu, so an open menu is never covered by it
        searchBar = buildSearchBar().apply { visibility = View.GONE }; root.addView(searchBar)
        topBar = buildTopBar(); root.addView(topBar)
        chrome = buildChrome(); root.addView(chrome)
        selectionBar = buildSelectionBar().apply { visibility = View.GONE }; root.addView(selectionBar)
        root.visibility = View.INVISIBLE   // nothing of this screen until the page is ours: the shelf shows through the window
        setContentView(root)
        if (unseen) {
            root.alpha = 0f
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        }
        updateStatus()

        // Libby asked for a pause (too many requests): nothing is asked of it until then, as in the Libby tab
        if (LibbyPlugin.now() < store.slowUntil) {
            failed("Libby asked for a pause. Try after " + android.text.format.DateFormat.getTimeFormat(this).format(java.util.Date(store.slowUntil)))
            return
        }
        // the screen shows the shelf until the page is ours: the opening says so at once, or a tap looked
        // like nothing (2026-10-31: "I need to open a libby title twice for it to open")
        // a card in the middle of the screen in the app's own colours (2026-11-01: the toast at the bottom could
        // go unnoticed): drawn by this window over the shelf, and gone as the page comes in
        if (!unseen) { openingCard = buildOpeningCard(); addContentView(openingCard, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)) }
        val kept = store.offline(titleId)
        when (OfflineOpen.decide(online(), kept)) {
            is OfflineOpen.Offline -> openOffline(kept!!)
            else -> openOnline(kept)
        }
    }

    /** The book from Libby's servers: the pass, then the reader at the loan's own host. */
    private fun openOnline(kept: LibbyStore.Offline?) {
        val api = LibbyPlugin.api(this)
        worker.execute {
            val pass = try { api.openLoan(cardId, titleId, kind) } catch (e: Exception) {
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    // a connection that is there but goes nowhere (Wi-Fi without the internet): the kept copy, when there is one
                    if (e !is LibbyApi.LibbyError && kept?.stored == true && kept.url.isNotBlank()) { openOffline(kept); return@runOnUiThread }
                    failed((e as? LibbyApi.LibbyError)?.message ?: OfflineOpen.notConnected(kept))
                }
                return@execute
            }
            runOnUiThread {
                if (isDestroyed || webGone) return@runOnUiThread
                offlineCopy = false; opened = pass
                web.loadUrl(pass.url)
                // however the page load goes, a book that is not open in this long is reported rather than left on the cover
                main.postDelayed({ if (!skinned && !isDestroyed) failed("Libby's reader did not open this book. Try again, or read it in Libby.") }, OPEN_DEADLINE_MS)
            }
        }
    }

    /** The book from Libby's reader's own copy on this device: its address of the last opening, nothing asked of Libby. */
    private fun openOffline(kept: LibbyStore.Offline) {
        if (isDestroyed || webGone) return
        offlineCopy = true
        web.settings.cacheMode = android.webkit.WebSettings.LOAD_CACHE_ELSE_NETWORK   // the reader's own page from the web view's cache, with no network to ask
        web.loadUrl(kept.url)
        main.postDelayed({ if (!skinned && !isDestroyed) failed("Libby's reader did not open its copy of this book. Connect to Wi-Fi and open it again.") }, OPEN_DEADLINE_MS)
    }

    /** "Opening ..." while a slow opening goes on, taken away once the page is in. */
    private var openingCard: View? = null

    /** The card: the book's name and "Opening", ink on paper with an ink edge, as the app's own boxes are. */
    private fun buildOpeningCard(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
        val w = (resources.displayMetrics.widthPixels * 0.72f).toInt()
        minimumWidth = w
        setPadding(Design.dp(this@LibbyReadActivity, 28f), Design.dp(this@LibbyReadActivity, 26f), Design.dp(this@LibbyReadActivity, 28f), Design.dp(this@LibbyReadActivity, 24f))
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = Design.dp(this@LibbyReadActivity, 18f).toFloat(); setColor(Design.PAPER); setStroke(Design.dp(this@LibbyReadActivity, 2f), Design.INK)
        }
        isClickable = true   // a tap meanwhile lands on the card, not through to the shelf
        addView(Design.text(this@LibbyReadActivity, "Opening", 14f, 500, Design.INK).apply { gravity = Gravity.CENTER; letterSpacing = 0.08f; isAllCaps = true })
        addView(Design.text(this@LibbyReadActivity, title.ifBlank { "your book" }, 20f, 600, Design.INK).apply {
            gravity = Gravity.CENTER; maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END; maxWidth = w - Design.dp(this@LibbyReadActivity, 56f)
            setPadding(0, Design.dp(this@LibbyReadActivity, 10f), 0, 0); setLineSpacing(0f, 1.15f)
        })
    }

    /** This opening is from the reader's own copy, without a connection: no download is asked for, and none is reported. */
    private var offlineCopy = false
    /** The pass this opening was made with: its address is the one the reader's page is fetched and cached at (the page's
     *  script then rewrites the address bar to one of its own, without a fetch), so it is the way back in without a connection. */
    private var opened: LibbyApi.ReadPass? = null
    private val landed: String? get() = opened?.url

    /** The reader is up at this opening's address: kept as the way back in for a loan the person wants offline. */
    private fun landedAt(url: String?) {
        if (offlineCopy || url == null || !LibbyApi.isLibbyHost(url)) return
        store.offline(titleId)?.takeIf { it.wanted }?.let { store.setOffline(titleId, it.copy(url = url, expires = opened?.expires ?: it.expires, at = LibbyPlugin.now())) }
    }

    /** Libby sends new marks a few seconds after each one: leaving the window sends them now, for its other devices. */
    override fun onPause() {
        super.onPause()
        if (!unseen) { pageOn.paused(); Quiet.away(this) }
        pausedAt = SystemClock.elapsedRealtime()
        if (skinned) js("window.__booked && window.__booked.flush()")
        prefs.flush()   // the turns' pace, kept in memory until now
    }

    /**
     * Back after a while away (Libby on the phone, say): marks and the place are asked of Libby again, as its own reader
     * does after three minutes in the background. A further place elsewhere is then offered (see offerPlace).
     * Back from Settings (More > Settings) with Dark App switched: the page, the bands and the menus take the new palette
     * here too, in place, as the reading screen's page does at its next turn.
     */
    /** Debug builds only: `adb shell am broadcast -a com.bookedos.reader.LIBBY_JS --es js '<script>'` evaluates the
     *  script in Libby's page and logs the result (2026-09-29, the black page: nothing else can see the live layout). */
    private val jsProbe by lazy { if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { val code = i?.getStringExtra("js") ?: return; if (::web.isInitialized && !webGone) js(code) { r -> Log.i(TAG, "js probe: $r") } }
    } else null }

    override fun onResume() {
        super.onResume()
        jsProbe?.let { runCatching { registerReceiver(it, android.content.IntentFilter("com.bookedos.reader.LIBBY_JS"), Context.RECEIVER_EXPORTED) } }
        // the reading opt-ins (Settings), as on the reading screen: the screen kept on from now, Do Not Disturb while in front
        if (!isFinishing && !unseen) { pageOn.touched(); Quiet.reading(this) }
        if (skinned && pausedAt > 0 && SystemClock.elapsedRealtime() - pausedAt > PULL_AFTER_MS) {
            js("window.__booked && window.__booked.pull()") { main.postDelayed({ refreshWhere() }, PULL_SETTLE_MS) }
        }
        pausedAt = 0L
        if (prefs.darkMode != page.dark) {
            // a sheet still open was built in the old palette: the Text sheet opens again in the new one, any other goes
            // (a clean it was owed stays owed: the palette's clean below pays it when no sheet is left up)
            val text = sheet != null && sheet === textSheet
            if (sheet != null) closeSheet()
            applyDark(prefs.darkMode)
            if (text) openTypography()
            // a status line changed there too has moved the page's edges (fitPage, in applyDark): one clean for both
            cleanForPalette("light or dark, from Settings")
        }
        // a status line changed in Settings meanwhile: the bands and the page edges follow at once (fitPage)
        else if (skinned) updateStatus()
    }

    private var pausedAt = 0L

    /** "Keep the page on" (Settings): the minutes run from the last touch or key, as on the reading screen. */
    private val pageOn by lazy { PageOn(window) { prefs.keepPageOnMinutes } }
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean { if (ev.actionMasked == MotionEvent.ACTION_DOWN) pageOn.touched(); return super.dispatchTouchEvent(ev) }

    /**
     * In sight again: the minute's clock runs, and Libby's page and the web engine's timers if they were paused
     * ([pauseWeb]). onResume draws the bands as the window comes back, so the clock is right the moment it is seen.
     */
    override fun onStart() {
        super.onStart()
        inSight = true
        armClock()
        main.removeCallbacks(pauseWeb)
        WebTimers.started(this)
        if (webPaused) { webPaused = false; if (::web.isInitialized && !webGone) web.onResume() }
        lookSoon()
    }

    /**
     * Out of sight (the home screen, another app, Settings over it, the screen off): the clock stops, and after
     * [WEB_PAUSE_AFTER_MS] Libby's page and the web engine's timers are paused (sweep of 2026-09-26). Left running, they
     * cost about 120 ms of CPU a minute behind the home screen, for as long as Android kept the process, over an hour.
     * The watch on the reader's copy for offline reading stops too ([lookSoon]): onStart asks again.
     */
    override fun onStop() {
        super.onStop()
        inSight = false
        main.removeCallbacks(clockTick); main.removeCallbacks(offlineLook)
        WebTimers.stopped(this)
        main.removeCallbacks(pauseWeb)
        main.postDelayed(pauseWeb, WEB_PAUSE_AFTER_MS)
    }

    /** Whether [pauseWeb] has paused Libby's page, for onStart to resume it. */
    private var webPaused = false
    /** Whether the minute's clock is waiting to run (for the tests). */
    internal val clockQueued: Boolean get() = main.hasCallbacks(clockTick)

    /**
     * Libby's page paused (WebView.onPause), and the web engine's timers for the process (WebTimers) unless another of the
     * app's web screens is in front. Not at once: the marks onPause asked Libby's page to send have that long to go out,
     * so a pause cannot hold them back; any it did hold are sent as the window is back, and a return after three minutes
     * asks Libby again anyway ([PULL_AFTER_MS]).
     */
    private val pauseWeb = Runnable {
        if (isDestroyed || webGone || !::web.isInitialized || webPaused) return@Runnable
        web.onPause(); webPaused = true
        WebTimers.pauseIfNoneStarted(web)
    }

    override fun onDestroy() {
        jsProbe?.let { runCatching { unregisterReceiver(it) } }
        main.removeCallbacksAndMessages(null); worker.shutdown()
        if (::web.isInitialized && !webGone) {
            WebTimers.destroying(web)
            // the web engine's cache goes with the window (2026-09-23), unless a loan is kept for reading offline: the
            // reader's copy of a book IS that cache (the parts its sweep fetched), and it is one cache for every loan
            if (!store.anyOfflineWanted()) web.clearCache(true)
            web.destroy()
        }
        // the update ring's file and map (sweep of 2026-09-26: one left open per Libby book opened); the ring stays as it is
        backend.close()
        super.onDestroy()
    }

    /**
     * Turned, or the window resized: Libby lays the pages out again by itself; then the place is read and the panel
     * cleaned. The system's night mode alone (Battery Saver) changes nothing here: the page's palette is the app's own
     * Dark App, so there is nothing to lay out or clean.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        val before = lastConfig; lastConfig = Configuration(newConfig)
        super.onConfigurationChanged(newConfig)
        if (before != null && onlyNightMode(before, newConfig)) {
            // Theme at System default: the other palette in place, as the Text sheet's Light or Dark (no reload of the loan)
            if (prefs.theme == Prefs.THEME_SYSTEM && skinned) { val on = prefs.darkMode; if (on != page.dark) { applyDark(on); cleanForPalette("the system's theme") } }
            return
        }
        leavePage()
        if (skinned) settleReflow(clean = true)
    }

    /** The configuration last seen, to tell a night-mode switch from a resize. */
    private var lastConfig: Configuration? = null

    /** The page is about to move: a selection or a highlight's popup belongs to the words on it, and goes. */
    private fun leavePage() {
        if (selecting) clearSelection()
        if (sheet != null && sheet === popup) closeSheet()
    }

    private fun failed(why: String) { if (isFinishing) return; Log.i(TAG, "failed: $why"); PanelClean.toast(this, why, long = true); finish() }

    /** The page area: between the status bands (PageView.bands, as on the reading screen), and always clear of the progress line at the foot. */
    private fun pageArea() = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
        val b = bands
        topMargin = b.top; bottomMargin = maxOf(b.bottom, if (prefs.showProgressLine) PROGRESS_CLEAR else 0)
    }

    // ------------------------------------------------------------------ Libby's reader, underneath

    private fun buildWeb(): WebView = WebView(this).apply {
        setBackgroundColor(Color.WHITE)
        // never the focus: every key is this window's (the side buttons' PAGE_UP / PAGE_DOWN would otherwise go to Libby)
        isFocusable = false; isFocusableInTouchMode = false
        isVerticalScrollBarEnabled = false; isHorizontalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER
        settings.javaScriptEnabled = true             // Libby's reader is a script
        settings.domStorageEnabled = true
        settings.allowFileAccess = false; settings.allowContentAccess = false
        settings.textZoom = 100; settings.setSupportZoom(false)
        setInverted(this, prefs.darkMode)
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
        webViewClient = object : WebViewClient() {
            // Libby's own hosts stay in this window; a web or mail address from inside a book opens outside it
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url.toString()
                if (LibbyApi.isLibbyHost(u)) return false
                if (request.isForMainFrame) openOutside(u)
                return true
            }
            override fun onPageFinished(view: WebView, url: String) { if (!skinned && !skinning && LibbyApi.isLibbyHost(url)) injectSkin() }
            // the reading screen's bundled fonts, answered by the app at an address on the page's own host (see fontAsset)
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val u = request.url.toString()
                if (!LibbyApi.isLibbyHost(u)) return null
                // Libby's reader's program files: kept online, answered from the kept copy offline (LibbyStatic)
                if (LibbyStatic.keyOf(request.url) != null) {
                    if (offlineCopy || !online(this@LibbyReadActivity)) return LibbyStatic.answer(this@LibbyReadActivity, request.url, request.requestHeaders["Origin"] ?: request.requestHeaders["origin"])
                    LibbyStatic.keep(this@LibbyReadActivity, request.url); return null
                }
                val name = fontAsset(request.url.path ?: return null) ?: return null
                return try {
                    WebResourceResponse("font/ttf", null, 200, "OK", mapOf("Cache-Control" to "max-age=31536000"), assets.open("fonts/reading/$name"))
                } catch (_: Exception) { null }
            }
            // Libby's page process stopped (a crash, or the system reclaiming it): this window closes, the app stays
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                webGone = true
                main.removeCallbacksAndMessages(null)
                WebTimers.destroying(view)
                root.removeView(view); view.destroy()
                failed("Libby's reader stopped. Open the book again.")
                return true
            }
        }
    }

    private fun openOutside(url: String) {
        if (!(url.startsWith("https://") || url.startsWith("http://") || url.startsWith("mailto:"))) return
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) { PanelClean.toast(this, "Nothing on this reader opens that link") }
    }

    /**
     * Dark mode as the reading screen draws it, black paper and white ink with pictures inverted, done INSIDE the page by
     * the skin (2026-09-30). Until then the web view carried a hardware layer with an inverting colour filter, and with
     * it the web engine gave up drawing some spreads (the "black page", the page stuck on loading): the same book,
     * place and size drew 3 of 3 times without the filter and 0 of 3 with it. A software layer was worse still.
     */
    private fun setInverted(v: View, on: Boolean) {
        if (v.layerType != View.LAYER_TYPE_NONE) v.setLayerType(View.LAYER_TYPE_NONE, null)
        if (skinned && !webGone) js("window.__booked.palette(${on})") {}
    }

    private fun js(code: String, then: ((String) -> Unit)? = null) {
        if (isDestroyed || webGone) return
        web.evaluateJavascript(code) { r -> if (!isDestroyed && !webGone) then?.invoke(r ?: "null") }
    }

    private fun injectSkin() {
        val skin = try { assets.open("libby_skin.js").bufferedReader().use { it.readText() } } catch (_: Exception) { return }
        skinning = true
        js(skin) { waitForReader(0) }
    }

    /** Libby's reader takes a few seconds to open a book; the skin goes on once it has. */
    private fun waitForReader(tries: Int) {
        js("!!(window.__booked && window.__booked.ready())") { r ->
            when {
                r == "true" -> applySkin()
                tries < READY_TRIES -> main.postDelayed({ waitForReader(tries + 1) }, 250)
                else -> failed("Libby's reader did not open this book. Try again, or read it in Libby.")
            }
        }
    }

    /** Our typography and margins onto Libby's page as the book opens, then (after Libby's reflow) the page is shown. */
    private fun applySkin() {
        if (skinned) return
        js("window.__booked.apply(${skinOptions()})") {
            main.postDelayed({ whenSettled(0, null) {
                refreshWhere {
                    if (!skinned) {
                        skinned = true; skinning = false; if (cover.parent != null) root.removeView(cover); updateStatus(); Log.i(TAG, "open: the page is ours")
                        // Libby's bookmark, read now (and again once Libby has synced its marks) so More offers
                        // "Jump to bookmark" from the first look, not only after a bookmark was touched (2026-11-16)
                        withMarks { _, _ -> }; main.postDelayed({ if (!isFinishing) withMarks { _, _ -> } }, MARKS_SYNC_MS)
                        openingCard?.let { (it.parent as? ViewGroup)?.removeView(it) }; openingCard = null   // the page comes in in its place
                        root.setBackgroundColor(if (prefs.darkMode) Color.BLACK else Color.WHITE); web.visibility = View.VISIBLE; root.visibility = View.VISIBLE
                        root.postOnAnimation { root.postOnAnimation { if (!isFinishing) cleanNow("the page is in", flash = prefs.darkMode) } }   /* the shelf out, the page in, one full */
                        val before = if (offlineCopy) null else store.offline(titleId)
                        landedAt(landed)
                        // Libby's question about a further place on another device comes back from its server a little later
                        main.postDelayed({ refreshWhere() }, PULL_SETTLE_MS)
                        // the copy the person asked for, once the page is theirs (after Libby's own first fetches have
                        // settled), and again at an opening whose address is new (the parts' addresses go with the pass,
                        // so the cache has none of them yet); or the copy they let go of on the shelf
                        if (before != null && before.wanted && (!before.stored || before.url != landed)) main.postDelayed({ keepOffline(true) }, OFFLINE_START_MS)
                        else if (unseen) finish()   // nothing to fetch
                        else if (before != null && !before.wanted) { keepOffline(false); store.setOffline(titleId, null) }
                    }
                    cleanNow("open")
                }
            } }, REFLOW_MS)
        }
    }

    /**
     * Libby lays the chapter out again in our type for a moment after the skin goes on, and a place read then is off
     * (2026-11-01, on the Go 7: "Chapter 2, Page 9 of 233" over chapter 23's page, and a reading saved then turned the
     * shelf's "8% COMPLETED" into "STARTED"; the reading stayed the same for over 0.3 s, so two alike were no sign). The
     * page is shown, and the place first kept, once the page shown and Libby's record of the place agree (where().settled)
     * in two readings [SETTLE_LOOK_MS] apart, or after [SETTLE_LOOKS] readings whatever they say.
     */
    private fun whenSettled(tries: Int, last: String?, then: () -> Unit) {
        if (isDestroyed || webGone) return
        js("(function(){try{var w=window.__booked.where();return (w.settled?'':'~')+w.spine+'|'+w.page+'|'+w.chapter}catch(e){return '~'}})()") { r ->
            if (isDestroyed || webGone) return@js
            Log.i(TAG, "open: place $r")
            if ((r == last && !r.contains('~')) || tries >= SETTLE_LOOKS) then()
            else main.postDelayed({ whenSettled(tries + 1, r, then) }, SETTLE_LOOK_MS)
        }
    }

    private fun skinOptions(): String = skinOptions(typo, resources.displayMetrics.density, resources.displayMetrics.densityDpi, prefs.darkMode)

    // ------------------------------------------------------------------ Libby laying the page out again

    /** Libby is laying the page out again: our typography went on, the window was resized, or the page's edges moved. */
    private var reflowing = false
    /** One clean is owed once that has settled (held for the sheet's close while a sheet is open). */
    private var cleanOwed = false
    /** That clean is a new palette's too (why, for the log), so it is never held for a sheet's close. */
    private var paletteOwed: String? = null

    /**
     * Libby lays the page out by itself; the place is read again once REFLOW_MS has passed since the last reason to, with
     * one clean then when [clean] (a clean at every step of a burst would flash the page, and whatever is over it, each
     * time). One Runnable for all of them, so a burst leaves one settle behind it, not one per step.
     */
    private fun settleReflow(clean: Boolean = false) {
        reflowing = true
        if (clean) cleanOwed = true
        main.removeCallbacks(reflowSettle); main.postDelayed(reflowSettle, REFLOW_MS)
    }

    private val reflowSettle = Runnable {
        reflowing = false
        refreshWhere {
            if (!cleanOwed || reflowing) return@refreshWhere
            cleanOwed = false
            val palette = paletteOwed; paletteOwed = null
            // a new palette is cleaned sheet or not (the sheet changed palette too); anything else under a sheet waits for
            // its close, once, so the sheet is not flashed with the page (cleanNow)
            if (palette != null) cleanNow(palette, overSheet = true, late = true) else cleanNow("the page laid out again", late = true)
        }
    }

    private fun refreshWhere(then: (() -> Unit)? = null) {
        js("window.__booked && window.__booked.where()") { r ->
            try {
                val o = JSONObject(r)
                where = Where(o.optDouble("percent", 0.0).toFloat(), o.optDouble("chapterLeft", 0.0).toFloat(), o.optString("chapter"), o.optInt("page"), o.optInt("pages"), o.optBoolean("bookmarked"), o.optInt("spine"), o.optBoolean("turning"))
                // how far, for the shelf's chip on this loan's cover ("24% COMPLETED"), as Libby's own place says it
                if (o.has("percent") && titleId.isNotBlank()) store.setReadPercent(titleId, shelfPercent(where.percent, where.page, where.pages))
                // the furthest place reached, as the reading screen keeps it (Jump to furthest read): a share of the book in ten-thousandths
                if (o.has("percent")) { val fp = (where.percent * FURTHEST_SCALE).toInt(); if (fp > prefs.furthest(paceKey).first) prefs.setFurthest(paceKey, fp, FURTHEST_SCALE, "") }
            } catch (_: Exception) {}
            page.bookmarked = where.bookmarked; marks.bookmarked = where.bookmarked
            if (::bookmarkButton.isInitialized) bookmarkButton.setMarked(where.bookmarked)
            updateStatus()
            try { val o = JSONObject(r); o.optJSONObject("offer")?.let { offerPlace(it) }; if (o.optBoolean("trouble")) troubled() } catch (_: Exception) {}
            then?.invoke()
        }
    }

    // ------------------------------------------------------------------ turning pages

    /**
     * The turns sent to Libby since its page last settled: the place before the first, how many Libby took (backward
     * ones among them), and the reading time before the first press, for the pace.
     */
    private class Burst(val before: Where, val gap: Float) { var turns = 0; var backward = false }
    private var burst: Burst? = null
    /** Counts the presses: a settle that a later press overtook leaves the burst to that press's settle. */
    private var turnSeq = 0
    private var settleTries = 0

    /**
     * Every press turns, as on the reading screen: it goes to Libby at once, and the skin turns the pages one after
     * another as Libby's page moves (a held key's repeat only when no turn is waiting, so the pages stop soon after it is
     * let go). What follows a turn waits for the last press of a burst: the place is read once, the pace noted and the
     * panel asked once for the burst.
     */
    private fun turn(dir: Int, held: Boolean = false) {
        if (!skinned) return
        leavePage()
        val now = SystemClock.elapsedRealtime()
        val b = burst ?: Burst(where, if (lastTurnAt > 0) (now - lastTurnAt) / 1000f else -1f).also { burst = it }
        lastTurnAt = now
        val seq = ++turnSeq
        main.removeCallbacks(turnSettle)
        // a dark page turn is told to the daemon before Libby moves: it paints the turn, and the cleans are this app's count
        if (prefs.darkMode) backend.turnHint()
        js("window.__booked.turn($dir, $held)") { r ->
            if (r == "true") { b.turns++; if (dir < 0) b.backward = true }
            if (seq == turnSeq) { settleTries = 0; main.removeCallbacks(turnSettle); main.postDelayed(turnSettle, TURN_SETTLE_MS) }
        }
    }

    /** Libby moves its pages and paints; then the place is read, unless another press came meanwhile or the skin is still turning. */
    private val turnSettle: Runnable = object : Runnable {
        override fun run() {
            val seq = turnSeq
            refreshWhere {
                if (seq != turnSeq) return@refreshWhere
                if (where.turning && settleTries++ < SETTLE_TRIES) { main.postDelayed(this, TURN_SETTLE_MS / 2); return@refreshWhere }
                turned()
            }
        }
    }

    /** A burst of turns has settled: its pace, and the panel, as on the reading screen. */
    private fun turned() {
        val b = burst ?: return
        burst = null
        if (b.turns == 0) return
        // a backward turn only restarts the clock (re-reading is not reading pace); a burst's reading time is the first page's
        if (!b.backward) notePace(b.gap, (where.percent - b.before.percent) / b.turns)
        // every turn is left to the daemon's settled repaint, every Nth is a clean, counting each turn of a burst; on dark
        // pages both are the settle's, since Libby has drawn the turn and the settle painted it by now ([cleanNow] late)
        turnsSinceClean += b.turns
        val every = prefs.cleanEvery
        val clean = every > 0 && turnsSinceClean >= every
        Log.i(TAG, "turned ${b.turns}: page ${where.page} of ${where.pages}, ${if (clean) "a clean" else "left to the settle"}")
        // the periodic clean is the flash in either palette, asked once the settle has painted the turn: on dark pages the
        // white flash as well (2026-10-09: the grey clean did not clear the leftovers of the plain turns before it,
        // "the flashes arent actually cleaning"); every other clean keeps the palette's own
        if (clean) cleanNow("every $every turns", flash = prefs.darkMode) else if (!prefs.darkMode) requestPageUpdate(UpdateQuality.TEXT)
    }

    /**
     * In front again after another of the app's screens (Settings from the menu): one clean once it has gone
     * (ScreenCleans). Not when the return has set its own going: a new palette cleans at once, and a status line changed
     * there lays the page out again, which cleans when it settles (one clean, not two).
     */
    override fun screenReturned() {
        val at = SystemClock.uptimeMillis()
        main.postDelayed({
            if (isFinishing || isDestroyed || cleanedAt >= at || (reflowing && cleanOwed)) return@postDelayed
            cleanNow("back from another screen")
        }, PanelClean.AFTER_DIALOG_MS)
    }
    /** When a clean was last asked for (uptime), so a return does not ask for a second. */
    private var cleanedAt = 0L

    /**
     * One clean of the whole screen now; the count to the next periodic one starts again, as on the reading screen ([why]
     * is for the log). Not while one of Libby's questions is up: the clean would show the card coming up, and the card's
     * close cleans anyway (its own clean, or the one its Yes sets off, see [ask]). Not under a sheet either, unless
     * [overSheet] (a new palette, which the sheet has taken too): the sheet would flash with the page, so the clean is
     * owed to its close ([sheetDirty], dismissSheet), as on the reading screen.
     */
    /**
     * [flash]: the white flash whatever the palette (Flash the screen, asked for by name on dark pages); else the palette's
     * clean: the flash in the light, the daemon's dark clean on dark pages (2026-09-26). [late]: Libby has drawn the change
     * by itself and the daemon's settle paints it (a turn, a jump, a layout settled): on dark pages nothing is asked, the
     * settle is the turn (as before 2026-09-24); in the light the clean flashes as before.
     */
    private fun cleanNow(why: String, overSheet: Boolean = false, flash: Boolean = false, late: Boolean = false) {
        turnsSinceClean = 0
        when {
            offerShown || troubleShown -> Log.i(TAG, "clean left to the question: $why")
            sheet != null && !overSheet -> { sheetDirty = true; Log.i(TAG, "clean owed to the sheet: $why") }
            else -> {
                // with no sheet up, a whole-screen clean pays whatever a sheet was owed
                if (sheet == null) sheetDirty = false
                cleanedAt = SystemClock.uptimeMillis()
                if (late && prefs.darkMode) { Log.i(TAG, "left to the settle (dark pages): $why"); return }
                Log.i(TAG, "clean: $why"); requestPageUpdate(if (flash) UpdateQuality.FLASH else UpdateQuality.CLEAN)
            }
        }
    }

    private fun requestPageUpdate(q: UpdateQuality): Boolean {
        // only while this window is resumed: a settle, a jump or a turn burst falling due after More > Settings (or another
        // screen of this app) has opened over it would flash that screen, as the backend only asks whether some screen of
        // the app is in front. Not its window's focus: that comes after onResume, whose palette clean would be dropped.
        if (unseen || !backend.fastPathAvailable || !InFront.resumed(this)) return false
        // a flash: a dark clean asked just before it (closeSheet's, for Flash the screen) stands aside (askWhenShown)
        if (q == UpdateQuality.FLASH) PanelClean.flashAsked()
        // dark pages: the dark clean, and a flash too, asked once the frame is up (ReaderActivity.requestPageUpdate); a
        // quality repaint takes the light's path
        if (prefs.darkMode && q != UpdateQuality.TEXT) { askWhenShown(q); return true }
        val loc = IntArray(2); root.getLocationOnScreen(loc)
        return backend.requestUpdate(Rect(loc[0], loc[1], loc[0] + root.width, loc[1] + root.height), q)
    }

    /**
     * [q] for the page three frames on, then with a frame of its own. The dark clean stands aside for a flash asked since
     * [since], one on its way, and a dialog, popup or keyboard up (PanelClean.standsAside; ReaderActivity.askWhenShown).
     */
    private fun askWhenShown(q: UpdateQuality, left: Int = 3, since: Long = SystemClock.uptimeMillis(), area: (() -> Rect)? = null) {
        root.postOnAnimation {
            if (left > 1) { askWhenShown(q, left - 1, since, area); return@postOnAnimation }
            if (unseen || isFinishing || isDestroyed || !InFront.resumed(this)) return@postOnAnimation
            // the menu's own clean, when the menu has gone again meanwhile: not sent (it would paint the bars back)
            if (area != null && chrome.visibility != View.VISIBLE) return@postOnAnimation
            if (q != UpdateQuality.FLASH && PanelClean.standsAside(this, since)) return@postOnAnimation
            val loc = IntArray(2); root.getLocationOnScreen(loc)
            // no frame of its own after the request (the 24q dark refresh wanted one): the daemon's dark clean reads the
            // page from the plane once the settle has painted it, and a frame landing as its first pass went out flipped
            // the buffer under it (2026-09-26)
            backend.requestUpdate(area?.invoke() ?: Rect(loc[0], loc[1], loc[0] + root.width, loc[1] + root.height), q)
        }
    }

    // ------------------------------------------------------------------ the status line, and the reading pace

    private val bands: PageView.Bands get() = PageView.bands(prefs.statusLayout)
    /** the status line settings while they are open: Libby's page is laid out for them once, when they close */
    private var statusSheet: StatusConfigurator? = null

    /** This loan's reading pace, kept beside the shelf's books under a key of its own. */
    private val paceKey: Long get() = -(abs("libby:$titleId".hashCode().toLong()) + 1)

    /**
     * A forward turn moved [delta] of the book after [gap] seconds on the page: its time, per whole book, joins the pace
     * (as the reading screen's does, from turns between 3 s and 3 min apart).
     */
    private fun notePace(gap: Float, delta: Float) {
        if (gap < 3f || gap > 180f || delta <= 0f || delta > 0.05f) return
        val (cur, n) = prefs.pace(paceKey)
        val sample = gap / delta
        prefs.setPace(paceKey, if (n == 0) sample else cur + (sample - cur) * 0.2f, n + 1)
    }

    private fun timeLeft(fraction: Float): String {
        val (secPerBook, n) = prefs.pace(paceKey)
        val sec = ReadingTime.secondsLeft(secPerBook, n, fraction.coerceIn(0f, 1f)) ?: return "Learning your pace"
        return ReadingTime.left(sec).replaceFirstChar { it.uppercase() }
    }

    /**
     * The status line for the place in the book, through the same step as the reading screen's (StatusLayout.texts). The
     * page's edges follow the line it draws (fitPage), so a change made in Settings is never drawn over Libby's page or
     * hidden under it: it takes effect here with the next turn or minute, or when the window is back in front.
     */
    /** How many times the line was drawn (the tests). */
    internal var statusUpdates = 0
    /** The minute's tick, from the next minute: at onStart, and when the status sheet closes (it stops itself while it has nothing to draw). */
    internal fun armClock() { main.removeCallbacks(clockTick); main.postDelayed(clockTick, 60_000L - (System.currentTimeMillis() % 60_000L)) }
    private fun updateStatus() { drawStatus(); fitPage() }

    /** The bands and the progress line drawn for the place, without moving the page's edges (see [updateStatus]). */
    private fun drawStatus() {
        statusUpdates++
        val w = where
        val layout = prefs.statusLayout
        val facts = StatusFacts(
            clock = StatusLayout.clockText(), battery = if (layout.shows(StatusItem.BATTERY)) PageView.battery(this) else "",
            title = title, chapter = w.chapter, page = if (skinned) w.page else 0, pages = if (skinned) w.pages else 0,
            percent = if (skinned) (w.percent * 100).toInt() else -1,
            chapterLeft = if (skinned) timeLeft(w.chapterLeft) else "", bookLeft = if (skinned) timeLeft(1f - w.percent) else "")
        page.setStatus(layout, layout.texts(facts))
        page.progress = if (prefs.showProgressLine && skinned) w.percent.coerceIn(0f, 1f) else -1f
        if (::pctLabel.isInitialized) pctLabel.text = if (!skinned) "" else if (w.pages > 0) "${w.page} / ${w.pages}" else "${(w.percent * 100).toInt()}%"
    }

    /**
     * The WebView between the bands the saved line takes (pageArea). When its edges moved, Libby lays the page out again
     * once, then one clean; true then. Not while the status line settings are open: they are applied once, as they close.
     */
    private fun fitPage(): Boolean {
        if (statusSheet != null || !::web.isInitialized) return false
        val area = pageArea(); val now = web.layoutParams as FrameLayout.LayoutParams
        if (area.topMargin == now.topMargin && area.bottomMargin == now.bottomMargin) return false
        web.layoutParams = area
        if (skinned) settleReflow(clean = true)
        return true
    }

    /**
     * Once a minute on the minute, for the clock and the battery, while the window is started (onStart, onStop). Only the
     * bands while it is not in front (paused under something that leaves it in sight): a status line changed meanwhile
     * moves the page's edges when the window is back (onResume, fitPage), once Libby's page can really take the new size,
     * and not with a clean over the screen in front. Stopped behind More > Settings, the tick waits for the return, where
     * onResume draws the bands.
     */
    private val clockTick = object : Runnable {
        override fun run() {
            // With page turns (the status line settings' Updates): nothing on the minute; the next page draws the line
            // (refreshWhere), or the menu as it opens (showChrome), so a page at rest is left alone
            // nothing on the line that moves with the minute: no tick until the next onStart (the settings come back through it)
            if (!prefs.statusLayout.let { it.shows(StatusItem.CLOCK) || it.shows(StatusItem.BATTERY) } || prefs.clockWithTurns) return
            if (InFront.resumed(this@LibbyReadActivity)) updateStatus() else drawStatus()
            main.postDelayed(this, 60_000L - (System.currentTimeMillis() % 60_000L))
        }
    }

    // ------------------------------------------------------------------ touch and keys, as on the reading screen

    private var downX = 0f; private var downY = 0f; private var dragging = false; private var longPressed = false
    private val longPress = Runnable { longPressed = true; startSelection(downX, downY) }
    /** 0: not adjusting; 1: the start of the selection follows the finger; 2: the end does */
    private var adjusting = 0
    private val selecting get() = marks.selection.isNotEmpty()

    private fun onPageTouch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; dragging = false; longPressed = false; adjusting = 0
                if (selecting) {
                    // a touch near either end of the selection picks that end up; anywhere else lets go of it on release
                    val q = marks.selection; val grab = Design.dp(this, 28f)
                    val first = q.minByOrNull { it.top }; val last = q.maxByOrNull { it.bottom }
                    val dEnd = if (last != null && e.y > last.top - grab && e.y < last.bottom + grab) abs(e.x - last.right) else Float.MAX_VALUE
                    val dStart = if (first != null && e.y > first.top - grab && e.y < first.bottom + grab) abs(e.x - first.left) else Float.MAX_VALUE
                    adjusting = when { minOf(dEnd, dStart) >= grab -> 0; dEnd <= dStart -> 2; else -> 1 }
                    return true
                }
                main.postDelayed(longPress, 450)
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - downX; val dy = e.y - downY
                // the selection only grows once the finger has really moved, as on the reading screen
                if (selecting) {
                    if (adjusting == 0 && longPressed && (abs(dx) > 24 || abs(dy) > 24)) adjusting = 2
                    if (adjusting != 0 && (abs(dx) > 8 || abs(dy) > 8)) extendSelection(e.x, e.y, adjusting == 1)
                    return true
                }
                if (!dragging && (abs(dx) > 24 || abs(dy) > 24)) { main.removeCallbacks(longPress); dragging = true }
            }
            MotionEvent.ACTION_UP -> {
                main.removeCallbacks(longPress)
                if (longPressed) { longPressed = false; return true }
                if (selecting) {
                    val moved = abs(e.x - downX) > 24 || abs(e.y - downY) > 24
                    if (adjusting == 0 && !moved) clearSelection() else positionSelectionBar()
                    adjusting = 0; return true
                }
                if (dragging) { val dx = e.x - downX; if (abs(dx) > 120) turn(if (dx < 0) 1 else -1); return true }
                tap(e.x, e.y)
            }
            MotionEvent.ACTION_CANCEL -> main.removeCallbacks(longPress)
        }
        return true
    }

    /** A point on the screen in the page's CSS pixels, or null in the status bands (no book text there). */
    private fun onPage(x: Float, y: Float): Pair<Float, Float>? {
        if (y < web.top || y >= web.bottom) return null
        val d = resources.displayMetrics.density
        return x / d to (y - web.top) / d
    }

    private fun tap(x: Float, y: Float) {
        if (chrome.visibility == View.VISIBLE) { hideChrome(); return }
        if (sheet != null) { dismissSheet(); return }
        if (!skinned) return
        val p = onPage(x, y) ?: return tapZone(x)
        // a highlight under the finger, then a link, win over a page turn, as on the reading screen
        js("window.__booked.markAt(${p.first}, ${p.second})") { r ->
            val m = try { JSONObject(r) } catch (_: Exception) { null }
            if (m != null && m.optString("uuid").isNotEmpty()) highlightPopup(markOf(m), rectsOf(m.optJSONArray("rects")))
            else tapLink(x, p)
        }
    }

    private fun tapLink(x: Float, p: Pair<Float, Float>) {
        js("window.__booked.link(${p.first}, ${p.second})") { r -> linkAnswer(x, r, 0) }
    }

    /** What the book said about a tapped link: a footnote's words (shown over the page), a jump, an address, or nothing. */
    private fun linkAnswer(x: Float, r: String, tries: Int) {
        val link = try { JSONArray("[$r]").optString(0) } catch (_: Exception) { "" }
        Log.i(TAG, "link tap: ${link.take(40)}")
        when {
            link.startsWith("note:") -> footnote(link.removePrefix("note:"))
            /* a note in a file Libby has not laid out is fetched; asked again until it comes, about 3 s at most */
            link == "wait" && tries < 32 -> main.postDelayed({ js("window.__booked.noteResult()") { linkAnswer(x, it, tries + 1) } }, 150)
            link == "wait" -> PanelClean.toast(this, "That note did not load")
            link == "followed" -> main.postDelayed({ refreshWhere { cleanNow("a link followed", late = true) } }, TURN_SETTLE_MS * 2)
            link.isNotEmpty() -> openOutside(link)
            tries > 0 -> PanelClean.toast(this, "That note did not load")
            else -> tapZone(x)
        }
    }

    /** A footnote's words in a panel over the page: the page and Libby's reading place stay where they are. */
    private fun footnote(text: String) {
        val s = Design.Sheet(this, "Footnote") { dismissSheet() }
        val words = Design.text(this, text, 17f, 400).apply { setLineSpacing(0f, 1.25f); setPadding(Design.dp(context, 20f), Design.dp(context, 4f), Design.dp(context, 20f), Design.dp(context, 16f)) }
        if (text.length > 600) s.content.addView(InkScroll(this).apply { addView(words); layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(this@LibbyReadActivity, 420f)) })
        else s.content.addView(words)
        openSheet(s)
        sheetDirty = true   /* the panel leaves a light ghost on the page: a clean when it closes, as the Text sheet has */
    }

    /**
     * Thirds, as on the reading screen, and off with the same "Tap to turn pages" switch: then the middle third still
     * shows the options and the side thirds do nothing at all, as there (2026-10-16e made it so on the reading screen;
     * this screen kept showing the options on any tap, the owner 2026-10-18: "that was undone").
     */
    private fun tapZone(x: Float) {
        val w = touch.width.toFloat()
        val middle = x >= w / 3f && x < w * 2f / 3f
        if (!prefs.tapTurnsPages) { if (middle) showChrome(); return }
        when { x < w / 3f -> turn(-1); x >= w * 2f / 3f -> turn(1); else -> showChrome() }
    }

    /**
     * Keys come here before any view: the side buttons (PAGE_UP / PAGE_DOWN), the volume keys and the arrows turn pages,
     * the menu key opens the menu, as on the reading screen. Libby's page never sees them.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) pageOn.touched()
        val dir = when (event.keyCode) {
            // the volume keys turn only with "Volume buttons turn pages" on; off, they go on to the system's volume
            KeyEvent.KEYCODE_VOLUME_UP -> if (prefs.volumeTurnsPages) -1 else 0
            KeyEvent.KEYCODE_VOLUME_DOWN -> if (prefs.volumeTurnsPages) 1 else 0
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP -> -1
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_SPACE -> 1
            else -> 0
        }
        if (dir != 0) { if (event.action == KeyEvent.ACTION_DOWN) turn(dir, held = event.repeatCount > 0); return true }
        if (event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_DOWN) { if (chrome.visibility == View.VISIBLE) hideChrome() else showChrome() }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    /** Back as on the reading screen: an open sheet first, then the menu, then out of the book. */
    private fun handleBack(): Boolean {
        when {
            // the status line settings go back from a place's page to their main page first
            sheet != null -> if (statusSheet?.takeIf { it.sheet === sheet }?.back() != true) dismissSheet()
            selecting -> clearSelection()
            searchBar.visibility == View.VISIBLE -> endSearch()
            chrome.visibility == View.VISIBLE -> hideChrome()
            else -> return false
        }
        return true
    }

    // the manifest keeps the plain back path (enableOnBackInvokedCallback="false"), as for the reading screen
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (!handleBack()) @Suppress("DEPRECATION") super.onBackPressed() }

    // ------------------------------------------------------------------ the menu and its sheets

    private fun buildTopBar(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
        setBackgroundColor(Design.PAPER)
        // E-Ink Settings' edge strip lies over the top 36 dp of every app (EinkEventService): it takes every touch there
        // and a short pull opens the shade. The bar starts just under it, TOP_CLEAR_DP down (it started at 28 dp, its top
        // 8 dp under the strip: a tap there was lost, a small slide opened notifications)
        addView(View(this@LibbyReadActivity).apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(context, Design.TOP_CLEAR_DP)) })
        // the whole bar is the one target: its gaps took no tap and let it fall through to the page, which closed the
        // menu and then turned back a page (seen on the Go 7, 2026-09-24)
        val bar = Design.bar(this@LibbyReadActivity, 52f, Design.PAPER, 4f, 8f).apply { isClickable = true; setOnClickListener { finish() }; contentDescription = "Return to home" }
        bar.addView(Design.IconButton(this@LibbyReadActivity, Design.Icon.BACK, 22f, Design.TAP_DP, Design.TAP_DP).apply { setOnClickListener { finish() }; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO })
        bar.addView(Design.IconButton(this@LibbyReadActivity, Design.Icon.HOME, 22f, Design.TAP_DP, Design.TAP_DP).apply { setOnClickListener { finish() }; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO })
        bar.addView(Design.text(this@LibbyReadActivity, "Return to home", 16f, 500).apply { setPadding(Design.dp(context, 4f), 0, 0, 0); layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
        // the bookmark, top right, as on the reader's own screen (2026-09-28): outlined while the page has none,
        // a tap places one and fills it, another takes it off; Libby's list of them is under More
        bookmarkButton = ImageView(this@LibbyReadActivity).apply {
            scaleType = ImageView.ScaleType.CENTER; layoutParams = LinearLayout.LayoutParams(Design.dp(context, Design.TAP_DP), Design.dp(context, Design.TAP_DP))
            isClickable = true; setOnClickListener { toggleBookmark() }; setMarked(where.bookmarked); contentDescription = "Bookmark this page"
        }
        bar.addView(bookmarkButton)
        addView(bar)
        addView(View(this@LibbyReadActivity).apply { setBackgroundColor(Design.INK); layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(context, 2f)) })
        // and the strip as a whole keeps every touch from the page under it (the room above the bar, the rule)
        isClickable = true
        visibility = View.GONE
    }

    private fun buildChrome(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        setBackgroundColor(Design.PAPER)
        addView(View(this@LibbyReadActivity).apply { setBackgroundColor(Design.INK); layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(context, 2f)) })
        val head = Design.bar(this@LibbyReadActivity, 60f, Design.PAPER, 20f, 8f)
        head.addView(Design.text(this@LibbyReadActivity, title, 16f, 500).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
        pctLabel = Design.text(this@LibbyReadActivity, "", 14f, 400).apply { setPadding(0, 0, Design.dp(context, 22f), 0) }
        head.addView(pctLabel)
        /* the X closes the menu, not the book (2026-11-14); Return to home above closes the book */
        head.addView(Design.IconButton(this@LibbyReadActivity, Design.Icon.CLOSE).apply { setOnClickListener { hideChrome() } })
        addView(head)
        addView(Design.hairline(this@LibbyReadActivity))
        val row = LinearLayout(this@LibbyReadActivity).apply { orientation = LinearLayout.HORIZONTAL; setPadding(Design.dp(context, 12f), Design.dp(context, 10f), Design.dp(context, 12f), Design.dp(context, 14f)) }
        fun action(label: String, icon: Design.Icon, f: () -> Unit) = row.addView(LinearLayout(this@LibbyReadActivity).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            isClickable = true; setOnClickListener { f() }
            addView(android.widget.ImageView(context).apply { setImageDrawable(Design.IconDrawable(icon, Design.dp(context, 24f), Design.INK)); layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(context, 40f)); scaleType = android.widget.ImageView.ScaleType.CENTER })
            addView(Design.text(context, label, 12f, 500).apply { gravity = Gravity.CENTER; layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) })
        })
        action("Text", Design.Icon.TEXT) { openTypography() }
        action("Contents", Design.Icon.LIST) { openToc() }
        action("Search", Design.Icon.SEARCH) { openSearch() }
        action("Notes", Design.Icon.MARKER) { openNotes() }
        action("More", Design.Icon.MORE) { openMore() }
        addView(row)
        visibility = View.GONE
    }

    private fun showChrome() {
        clearSelection(); updateStatus(); bookmarkButton.setMarked(where.bookmarked); chrome.visibility = View.VISIBLE; topBar.visibility = View.VISIBLE
        // dark pages: the two bars cleaned once they are up, as the reading screen does (barsRect there): the book's
        // text under them left a darker residue in the menu (2026-11-14)
        // The clean waits for the menu's own paint to finish (MENU_CLEAN_MS): asked at once, the daemon folded it into
        // that paint and the flash came while the menu was still drawing in (2026-11-14)
        main.removeCallbacks(menuClean)
        if (prefs.darkMode) {
            // the menu painted by our own page update once its frame is drawn (the daemon's settle stands aside for it): left
            // to the settle, a dark page's settle paints and cleans in one flash and the menu came up inside it
            afterFrames(2) { if (chrome.visibility == View.VISIBLE) requestPageUpdate(UpdateQuality.TEXT) }
            main.postDelayed(menuClean, MENU_CLEAN_MS)
        }
    }
    private val menuClean = Runnable {
        if (chrome.visibility == View.VISIBLE && !unseen && backend.fastPathAvailable && InFront.resumed(this)) askWhenShown(UpdateQuality.CLEAN, area = ::barsRect)
    }

    /** The two menu bars on screen, nothing else; the page before they have a size. */
    private fun barsRect(): Rect {
        val r = Rect(); val loc = IntArray(2)
        for (v in listOf(topBar, chrome)) { if (v.width == 0 || v.height == 0) continue; v.getLocationOnScreen(loc); r.union(Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)) }
        if (r.isEmpty) { root.getLocationOnScreen(loc); return Rect(loc[0], loc[1], loc[0] + root.width, loc[1] + root.height) }
        return r
    }
    private fun hideChrome() {
        val was = topBar.visibility == View.VISIBLE || chrome.visibility == View.VISIBLE
        topBar.visibility = View.GONE; chrome.visibility = View.GONE; main.removeCallbacks(menuClean)
        // the page asked for once the frame without the bars is drawn: asked at once, the daemon could paint the frame
        // still on screen, the menu with it, and the menu came back after its X (2026-11-14: "pops up again")
        if (was) afterFrames(2) { if (topBar.visibility != View.VISIBLE && chrome.visibility != View.VISIBLE) requestPageUpdate(UpdateQuality.TEXT) }
        else requestPageUpdate(UpdateQuality.TEXT)
    }

    /** [f] after [n] frames have been drawn. */
    private fun afterFrames(n: Int, f: () -> Unit) { root.postOnAnimation { if (n > 1) afterFrames(n - 1, f) else root.post { if (!isDestroyed) f() } } }
    private fun openSheet(v: View) {
        closeSheet(); hideChrome(); sheet = v; root.addView(v)
        // a tap on the page around the panel closes the sheet, as on the reading screen (2026-10-17: the Text sheet
        // stayed up when the page was tapped; the panel keeps its own taps, Design.Sheet)
        if (v is Design.Sheet) v.setOnClickListener { if (sheet === v) dismissSheet() }
    }

    /**
     * Something changed under the open sheet (the Text sheet's layouts, a clean that fell due: every Nth turn from the side
     * buttons, a jump, a settle): one clean when the sheet is closed (dismissSheet), as on the reading screen.
     */
    private var sheetDirty = false

    /**
     * The open sheet goes, by an action in it or for another sheet: what it was owed stays owed, for the next sheet's
     * close, or for the clean the action makes itself (a jump, Clean the screen, which then pays it). No longer [sheet]
     * while it goes, so what its going sets off (the status line settings' onDone) sees the page without it.
     */
    private fun closeSheet() {
        val s = sheet; sheet = null
        if (s != null && s === textSheet) textSheet = null
        s?.let { root.removeView(it) }
        requestPageUpdate(UpdateQuality.TEXT)
    }

    /**
     * The sheet is closed: its X, Back, or a tap on the page. What changed under it is paid for with one clean, once
     * Libby's layout has settled; a sheet that changed nothing leaves nothing.
     */
    private fun dismissSheet() {
        val text = sheet != null && sheet === textSheet
        closeSheet()
        if (!sheetDirty) return
        sheetDirty = false
        cleanWhenLaidOut(if (text) "the Text sheet closed" else "the sheet closed")
    }

    // ------------------------------------------------------------------ the Text sheet

    /** The Text sheet while it is open. */
    private var textSheet: View? = null
    /** A Text change waits TYPE_SETTLE_MS for the next tap, so a burst of taps is laid out once. */
    private var typePending = false

    /**
     * Straight on once the taps pause, even while Libby is still laying out the last change: the page under the sheet
     * follows each choice (TextPanel: the book "re-laid out live as you tap"), and a burst still leaves one settle.
     */
    private val typeApply = Runnable { typePending = false; applyType() }

    /**
     * The typography as it is now onto Libby's page: one reflow by Libby, then the place is read (settleReflow, timed
     * from Libby's answer, and from the asking too, so a lost answer cannot leave the settle unset).
     */
    private fun applyType() {
        settleReflow()
        js("window.__booked.apply(${skinOptions()})") { settleReflow() }
    }

    /**
     * A tap in the Text sheet (a size, a font, spacing, margins, Reset): saved at once, laid out once the taps stop,
     * and never a clean per tap: the reflowed page under the sheet is left to the daemon's settled repaint, as a turn is,
     * and the page is cleaned once when the sheet closes (as on the reading screen).
     */
    private fun typeChanged() {
        sheetDirty = true; typePending = true
        main.removeCallbacks(typeApply); main.postDelayed(typeApply, TYPE_SETTLE_MS)
    }

    /** A sheet has closed after a change: a Text change still waiting goes on now, and one clean follows Libby's layout. */
    private fun cleanWhenLaidOut(why: String) {
        if (typePending) { main.removeCallbacks(typeApply); typeApply.run() }
        if (reflowing) cleanOwed = true else cleanNow(why)
    }

    private fun openTypography() {
        val panel = TextPanel(this, { typo }, { prefs.darkMode }, { on -> setDark(on) },
            onChange = { store.setTypography(titleId, typo.toJson()); typeChanged() },
            onUseForAll = { prefs.typography = typo.copy(); PanelClean.toast(this, "Saved as the default for every book") },
            // a book already on the defaults is left as it is: no layout by Libby, and no clean when the sheet closes
            onReset = { val before = typo.copy(); typo = prefs.typography; store.setTypography(titleId, ""); if (typo != before) typeChanged() },
            onClose = { dismissSheet() })
        openSheet(panel.sheet)
        textSheet = panel.sheet
    }

    /**
     * Light or dark from the Text sheet, in place: the page, the bands and the menu repaint in the other palette and the
     * Text sheet opens again in it. The reading screen recreates itself for this, which here would open the loan over the
     * network again.
     */
    private fun setDark(on: Boolean) {
        if (prefs.darkMode == on) return
        prefs.darkMode = on
        applyDark(on)
        openTypography()
        cleanForPalette("light or dark")
    }

    /**
     * The clean a new palette needs: now, or, while Libby is laying the page out again (new page edges, a Text change),
     * once with that layout's settle, so the page is not cleaned now and again when it has moved ([why] is for the log).
     */
    private fun cleanForPalette(why: String) {
        if (reflowing) { cleanOwed = true; paletteOwed = why } else cleanNow(why, overSheet = true)
    }

    /** The window in the light or dark palette [on], whatever it showed before (Settings may have switched it meanwhile). */
    private fun applyDark(on: Boolean) {
        Design.setDark(on)
        page.dark = on; marks.dark = on
        root.setBackgroundColor(if (on) Color.BLACK else Color.WHITE)
        if (!webGone) setInverted(web, on)
        if (cover.parent != null) { cover.setBackgroundColor(Design.PAPER); cover.setTextColor(Design.SECONDARY) }
        val searching = searchBar.visibility == View.VISIBLE; val label = searchLabel.text
        for (v in listOf(topBar, chrome, selectionBar, searchBar)) root.removeView(v)
        topBar = buildTopBar(); chrome = buildChrome()
        selectionBar = buildSelectionBar().apply { visibility = View.GONE }
        searchBar = buildSearchBar().apply { visibility = if (searching) View.VISIBLE else View.GONE }; searchLabel.text = label
        for (v in listOf(searchBar, topBar, chrome, selectionBar)) root.addView(v)
        updateStatus()
    }

    /**
     * The contents: the book's own entries, and under an entry the chapters inside its files that the entries leave out
     * (skin B.contents, 2026-11-17, The Curious Incident). A file Libby has not loaded yet is fetched first, so
     * the sheet can take a moment ("wait", then B.contentsResult, polled); Libby's own list is the fallback.
     */
    private fun openToc() {
        js("window.__booked ? (window.__booked.contents ? window.__booked.contents() : window.__booked.toc()) : []") { r -> tocAnswer(r, 0) }
    }

    private fun tocAnswer(r: String?, tries: Int) {
        if (isFinishing || webGone) return
        if (r == "\"wait\"" && tries < TOC_POLLS) {
            main.postDelayed({ js("window.__booked.contentsResult()") { r2 -> tocAnswer(r2, tries + 1) } }, TOC_POLL_MS)
            return
        }
        if (r == "\"wait\"") { js("window.__booked.toc()") { r2 -> showToc(r2) }; return }
        showToc(r)
    }

    private fun showToc(r: String?) {
        run {
            val toc = try { JSONArray(r) } catch (_: Exception) { JSONArray() }
            if (toc.length() == 0) { PanelClean.toast(this, "This book has no table of contents"); return }
            val s = Design.Sheet(this, "Contents") { dismissSheet() }
            val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            // the chapter shown is "here": an inner chapter's own row, not also the entry it sits under
            val names = (0 until toc.length()).map { val e = toc.getJSONObject(it); if (e.has("mark")) Chapters.displayName(e.optString("title")) else e.optString("title") }
            var hereRow: View? = null
            val hereAt = names.indexOfLast { it.equals(where.chapter, ignoreCase = true) || it.equals(Chapters.displayName(where.chapter), ignoreCase = true) }
            for (i in 0 until toc.length()) {
                val e = toc.getJSONObject(i)
                val path = JSONObject.quote(e.optString("path"))
                val go = if (e.has("mark")) "window.__booked.seekMark($path, ${e.optInt("mark")})" else "window.__booked.seek($path)"
                val r = row(names[i].ifBlank { "(untitled)" }, if (i == hereAt) "here" else "", e.optInt("depth"), marked = e.optBoolean("bookmarked")) {
                    closeSheet()
                    js(go) { main.postDelayed({ refreshWhere { cleanNow("a contents jump", late = true) } }, TURN_SETTLE_MS * 3) }
                }
                if (i == hereAt) hereRow = r
                body.addView(r)
                body.addView(Design.rowRule(this))
            }
            val scroll = InkScroll(this).apply { addView(body); layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(this@LibbyReadActivity, 560f)) }
            s.content.addView(scroll)
            // opened at the chapter shown, one row down from the top, in the list's first frame (as the reading screen's)
            hereRow?.let { h -> scroll.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                override fun onLayoutChange(v: View, l: Int, t: Int, rr: Int, bb: Int, ol: Int, ot: Int, or: Int, ob: Int) {
                    if (scroll.height <= 0 || h.height <= 0) return
                    scroll.removeOnLayoutChangeListener(this)
                    scroll.scrollTo(0, (h.top - h.height).coerceAtLeast(0))
                }
            }) }
            openSheet(s)
        }
    }

    /** The reading screen's More sheet, as far as it applies to a loan: cleaning, the status line, Libby, settings. */
    /** The menu, the reading screen's rows on a Libby book too (2026-10-25: "it needs to match the features we've worked on"). */
    private fun openMore() {
        val s = Design.Sheet(this, title) { dismissSheet() }
        val c = s.content
        if (skinned && where.pages > 0) { c.addView(row("Go to page…", "", 0) { closeSheet(); promptGoTo() }); c.addView(Design.rowRule(this)) }
        val (fp, fn, _) = prefs.furthest(paceKey)
        if (skinned && fn > 0 && fp > 0) { c.addView(row("Jump to furthest read", pageLabel(fp.toFloat() / fn), 0) { closeSheet(); seekPercent(fp.toFloat() / fn, "furthest read") }); c.addView(Design.rowRule(this)) }
        // the one bookmark (toggleBookmark keeps one): found in Libby's marks when the row is tapped, so the sheet opens at once
        if (skinned && (where.bookmarked || lastBookmark != null)) { c.addView(row("Jump to bookmark", lastBookmark?.let { pageLabel(it.percent) } ?: "", 0) { closeSheet(); withMarks { bookmarks, _ -> lastBookmark = bookmarks.firstOrNull(); val m = bookmarks.firstOrNull(); if (m != null) goToMark(m) else PanelClean.toast(this, "No bookmark yet") } }); c.addView(Design.rowRule(this)) }
        c.addView(row("Clean the screen", "", 0) { closeSheet(); cleanNow("Clean the screen") }); c.addView(Design.rowRule(this))
        if (prefs.darkMode) { c.addView(row("Flash the screen", "", 0) { closeSheet(); cleanNow("Flash the screen", flash = true) }); c.addView(Design.rowRule(this)) }
        c.addView(row("Status Line Options", "", 0) { closeSheet(); openStatusSheet() }); c.addView(Design.rowRule(this))
        if (titleId.isNotBlank()) {
            val finished = store.readPercent(titleId) >= 100
            c.addView(row(if (finished) "Mark as unfinished" else "Mark as finished", "", 0) { store.setReadPercent(titleId, if (finished) shelfPercent(where.percent, where.page, where.pages) else 100); dismissSheet() }); c.addView(Design.rowRule(this))
        }
        c.addView(row("Open in Libby", "", 0) { closeSheet(); LibbyPlugin.openLibby(this) }); c.addView(Design.rowRule(this))
        if (kind == "ebook") { c.addView(offlineRow()); c.addView(Design.rowRule(this)) }
        c.addView(row("Settings", "", 0) { closeSheet(); startActivity(Intent(this, SettingsActivity::class.java)) }); c.addView(Design.rowRule(this))
        openSheet(s)
    }

    // ------------------------------------------------------------------ the reader's own copy, for reading offline

    /** The switch in More: on = Libby's reader keeps its copy of this book on the device. Its words say how far that is. */
    private fun offlineRow(): View {
        val kept = store.offline(titleId)
        val on = kept?.wanted == true
        val label = when {
            on && kept?.stored == true -> "Downloaded for offline"
            on && offlineBusy -> "Downloading for offline" + (if (offlineProgress in 1..99) ", $offlineProgress%" else "")
            else -> "Download for offline"
        }
        return Design.switchRow(this, label, on, enabled = true) {
            val now = store.offline(titleId)
            if (now?.wanted == true) {
                offlineBusy = false
                // let go now when the reader is here to do it; else at the next opening with a connection (only it can)
                // (and with a connection: Libby's reader lets its copy go through its server; 2026-10-31 without Wi-Fi the
                // record went while the copy stayed)
                val canNow = skinned && !webGone && !offlineCopy && online()
                store.setOffline(titleId, if (canNow || !now.stored) null else now.copy(wanted = false))
                if (canNow) keepOffline(false)
                PanelClean.toast(this, if (canNow || !now.stored) "The copy for offline reading goes" else "The copy for offline reading goes the next time the book is opened with Wi-Fi")
            } else if (!online()) {
                // nothing asked without a connection, so nothing is left saying "Downloading" (2026-10-31)
                PanelClean.toast(this, "Not connected to Wi-Fi. Connect, then download")
            } else {
                store.setOffline(titleId, LibbyStore.Offline(cardId, wanted = true, stored = false, url = landed ?: "", expires = opened?.expires ?: 0L, at = LibbyPlugin.now()))
                keepOffline(true)
            }
            closeSheet()
        }
    }

    private var offlineBusy = false
    private var offlineProgress = -1
    private var offlineLooks = 0
    /** Started and not yet stopped: the window can be seen, so its page can move. */
    private var inSight = false

    /**
     * The next look at the copy's progress, [OFFLINE_LOOK_MS] from now, when a copy is being made and the window can be
     * seen. Out of sight the page's timers are paused (pauseWeb) and the copy cannot move: looking anyway spent the
     * looks it is given (15 minutes of them, all gone on the cable, where the Go 7 stays awake) and gave up with the copy
     * not recorded (audit of 2026-10-09). Whoever asks, one look at most is waiting, so a copy asked for again at once is
     * not watched twice; onStart asks again.
     */
    private fun lookSoon() {
        main.removeCallbacks(offlineLook)
        if (offlineBusy && inSight) main.postDelayed(offlineLook, OFFLINE_LOOK_MS)
    }

    /**
     * Libby's reader asked to keep its copy of the book ([on]), or to let it go, through the skin (whose offline hooks
     * find the reader's own means for it), then watched until it says the copy is complete, or that it cannot keep one.
     * Nothing of the book comes this way: the reader reports a share done and a yes or no.
     */
    /** The copy being kept is a renewal of one already stored ([keepOffline]). */
    private var offlineRenewing = false

    private fun keepOffline(on: Boolean) {
        if (!skinned || webGone || offlineCopy) return
        if (!on) { js("window.__booked && window.__booked.offline(false)") {}; return }
        if (offlineBusy) return
        // a copy already kept, renewed for an opening at a new address: quiet (2026-10-17: "Downloaded" came again
        // for a book already downloaded), no toast and no "Downloading" on the shelf
        offlineRenewing = store.offline(titleId)?.stored == true
        offlineBusy = true; offlineProgress = -1; offlineLooks = 0
        js("window.__booked && window.__booked.offline(true)") { r ->
            val o = try { JSONObject(r) } catch (_: Exception) { null }
            if (o == null || !o.optBoolean("ok", false)) { offlineFailed(o?.optString("why")?.ifBlank { null } ?: "Libby's reader could not keep a copy of this book on this device"); return@js }
            Log.i(TAG, "offline copy asked for: ${o.optString("via")}")
            lookSoon()
        }
    }

    private val offlineLook = object : Runnable {
        override fun run() {
            if (!offlineBusy || isDestroyed || webGone) return
            js("window.__booked && window.__booked.offlineState()") { r ->
                val o = try { JSONObject(r) } catch (_: Exception) { null }
                when {
                    o == null -> offlineFailed("Libby's reader did not answer about the copy")
                    o.optBoolean("stored") -> {
                        offlineBusy = false; offlineProgress = 100
                        store.offline(titleId)?.let { store.setOffline(titleId, it.copy(stored = true, url = it.url.ifBlank { landed ?: "" }, expires = if (it.url.isBlank()) opened?.expires ?: it.expires else it.expires, at = LibbyPlugin.now())) }
                        LibbyDownloadActivity.report(titleId, null)   // after the record says stored: the shelf reads "Downloaded"
                        if (!offlineRenewing) PanelClean.toast(this@LibbyReadActivity, "Downloaded for offline reading: \u201c$title\u201d")
                        offlineRenewing = false
                        if (unseen) finish()
                    }
                    o.optString("error").isNotBlank() -> offlineFailed(o.optString("error"))
                    ++offlineLooks > OFFLINE_LOOKS -> offlineFailed("Libby's reader is still downloading this book; it goes on while the book is open")
                    else -> { offlineProgress = o.optInt("progress", -1); if (offlineProgress >= 0 && !offlineRenewing) LibbyDownloadActivity.report(titleId, offlineProgress); lookSoon() }
                }
            }
        }
    }

    private fun offlineFailed(why: String) {
        offlineBusy = false; LibbyDownloadActivity.report(titleId, null)
        Log.i(TAG, "offline copy: $why")
        // a renewal that did not finish leaves the copy already kept: nothing to tell
        if (!offlineRenewing) PanelClean.toast(this, why, long = true)
        offlineRenewing = false
        if (unseen) finish()
    }

    /**
     * The reading screen's status line settings (StatusConfigurator). Libby's page is not laid out behind the sheet while
     * it is open: once it has gone, the line is drawn as saved and, if its bands (or the progress line) moved the page's
     * edges, Libby lays the page out once for them, then one clean (fitPage). Otherwise one clean if the line differs
     * from when the sheet opened, or from what the minute's tick drew behind it.
     */
    internal fun openStatusSheet() {
        val c = StatusConfigurator(this, prefs, onClose = { dismissSheet() }) { changed ->
            statusSheet = null
            if (!isDestroyed) {
                armClock()
                val drawn = page.statusLayout
                val moved = fitPage()
                updateStatus()
                if (!moved && (changed || drawn != page.statusLayout)) cleanNow("the status line changed")
            }
        }
        statusSheet = c
        openSheet(c.sheet)
    }

    private fun row(label: String, meta: String, depth: Int, onLong: (() -> Unit)? = null, marked: Boolean = false, onClick: () -> Unit): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(Design.dp(context, 20f + depth * 18f), 0, Design.dp(context, 20f), 0)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(context, 54f))
        isClickable = true; setOnClickListener { onClick() }; if (onLong != null) setOnLongClickListener { onLong(); true }
        addView(Design.text(context, label, 15f).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
        if (marked) addView(Design.bookmarkMark(context))
        if (meta.isNotEmpty()) addView(Design.text(context, meta, 13f, 400, Design.SECONDARY).apply { setPadding(Design.dp(context, 12f), 0, 0, 0) })
    }

    private fun listSheet(title: String, build: (LinearLayout) -> Unit): Design.Sheet {
        val s = Design.Sheet(this, title) { dismissSheet() }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        build(body)
        s.content.addView(InkScroll(this).apply { addView(body); layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(this@LibbyReadActivity, 560f)) })
        return s
    }

    private fun wide(v: View, topDp: Float = 8f): View = v.apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(context, 52f)).apply { setMargins(Design.dp(context, 20f), Design.dp(context, topDp), Design.dp(context, 20f), Design.dp(context, 8f)) }
    }

    // ------------------------------------------------------------------ selection and highlights (Libby's own)

    private var selText = ""
    private var extendPending = false

    /** A long press selects the word under the finger, as on the reading screen; either end then follows a drag. */
    private fun startSelection(x: Float, y: Float) {
        if (!skinned || sheet != null || chrome.visibility == View.VISIBLE) return
        val p = onPage(x, y) ?: return
        js("window.__booked.selectAt(${p.first}, ${p.second})") { r -> showSelection(r) }
    }

    /** Grows or shrinks the selection to the word under the finger, from the fixed other end. Whole words only. */
    private fun extendSelection(x: Float, y: Float, movingStart: Boolean) {
        if (extendPending) return
        val p = onPage(x, y) ?: return
        extendPending = true
        js("window.__booked.extendTo(${p.first}, ${p.second}, $movingStart)") { r -> extendPending = false; if (selecting) showSelection(r) }
    }

    private fun showSelection(r: String) {
        val o = try { JSONObject(r) } catch (_: Exception) { return }
        val rects = rectsOf(o.optJSONArray("rects"))
        if (rects.isEmpty() || o.optString("text").isBlank()) return
        // the moving end passed the fixed one: the finger now holds the other end
        if (o.optBoolean("swapped") && adjusting != 0) adjusting = 3 - adjusting
        selText = o.optString("text"); marks.selection = rects
        selectionBar.visibility = View.VISIBLE; positionSelectionBar()
    }

    private fun clearSelection() {
        if (!selecting && selectionBar.visibility != View.VISIBLE) return
        selText = ""; extendPending = false; marks.selection = emptyList(); selectionBar.visibility = View.GONE
        js("window.__booked && window.__booked.unselect()")
        requestPageUpdate(UpdateQuality.TEXT)
    }

    private fun positionSelectionBar() {
        val top = marks.selection.minOfOrNull { it.top } ?: return
        val bottom = marks.selection.maxOfOrNull { it.bottom } ?: return
        defineButton.visibility = if (selText.trim().contains(Regex("\\s"))) View.GONE else View.VISIBLE
        val lp = selectionBar.layoutParams as FrameLayout.LayoutParams
        val h = Design.dp(this, 48f)
        lp.topMargin = if (top > h + 40) (top - h - 18).toInt() else (bottom + 18).toInt().coerceAtMost(root.height - h - 8)
        selectionBar.layoutParams = lp
    }

    /**
     * The reading screen's popup over the selection, less Copy: the book's text stays in Libby's reader, which offers no
     * copy either. Define shows only for a single word.
     */
    private fun buildSelectionBar(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Design.dp(this@LibbyReadActivity, 48f), Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = Design.dpf(this@LibbyReadActivity, 12f); setColor(Design.PAPER); setStroke(Design.dp(this@LibbyReadActivity, 1.5f), Design.INK) }
        setPadding(Design.dp(context, 4f), 0, Design.dp(context, 4f), 0)
        fun item(label: String, f: () -> Unit): View = Design.text(context, label, 14.5f, 500).apply {
            gravity = Gravity.CENTER; setPadding(Design.dp(context, 16f), 0, Design.dp(context, 16f), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
            isClickable = true; setOnClickListener { f() }
        }
        fun rule() = View(context).apply { setBackgroundColor(Design.OUTLINE); layoutParams = LinearLayout.LayoutParams(Design.dp(context, 1f), Design.dp(context, 24f)) }
        addView(item("Highlight") { addHighlight("") }); addView(rule())
        addView(item("Note") { promptNote() })
        // the rule goes with Define, so a longer selection shows no stray rule
        defineButton = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
            addView(rule()); addView(item("Define") { define(selText) })
        }
        addView(defineButton)
        addView(Design.IconButton(this@LibbyReadActivity, Design.Icon.CLOSE, 18f, 40f, 48f).apply { setOnClickListener { clearSelection() } })
    }

    /** The selection becomes one of Libby's highlights (with [note], when one was written), drawn on the page as ours. */
    private fun addHighlight(note: String) {
        if (selText.isEmpty()) return
        js("window.__booked.highlight(${JSONObject.quote(note)})") { r ->
            clearSelection()
            if (str(r).isEmpty()) PanelClean.toast(this, "Libby did not take that highlight. Try again.")
            else main.postDelayed({ refreshWhere { requestPageUpdate(UpdateQuality.TEXT) } }, MARK_SETTLE_MS)
        }
    }

    private fun promptNote() { Modal.note(this, selText, "", { addHighlight(it) }, null) { } }

    /** Tapping a highlighted passage: a small popup to edit its note or delete it, as on the reading screen. */
    private fun highlightPopup(h: Mark, at: List<RectF>) {
        val top = at.minOfOrNull { it.top } ?: return; val bottom = at.maxOfOrNull { it.bottom } ?: return
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Design.dp(context, 48f), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = (if (top > Design.dp(context, 88f)) top - Design.dp(context, 66f) else bottom + Design.dp(context, 18f)).toInt() }
            background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = Design.dpf(context, 12f); setColor(Design.PAPER); setStroke(Design.dp(context, 1.5f), Design.INK) }
            setPadding(Design.dp(context, 4f), 0, Design.dp(context, 4f), 0)
            fun item(label: String, f: () -> Unit) = addView(Design.text(context, label, 14.5f, 500).apply { gravity = Gravity.CENTER; setPadding(Design.dp(context, 16f), 0, Design.dp(context, 16f), 0); layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT); isClickable = true; setOnClickListener { f() } })
            fun rule() = addView(View(context).apply { setBackgroundColor(Design.OUTLINE); layoutParams = LinearLayout.LayoutParams(Design.dp(context, 1f), Design.dp(context, 24f)) })
            item(if (h.note.isBlank()) "Add note" else "Edit note") { closeSheet(); editHighlight(h) }; rule()
            // a noted passage: the note and its underline go together
            item(if (h.note.isBlank()) "Delete highlight" else "Delete note") { closeSheet(); removeMark(h.uuid) }
            addView(Design.IconButton(this@LibbyReadActivity, Design.Icon.CLOSE, 18f, 40f, 48f).apply { setOnClickListener { dismissSheet() } })
        }
        openSheet(bar); popup = bar
    }

    /** The highlight popup while it is open: it points at words on this page. */
    private var popup: View? = null

    private fun editHighlight(h: Mark) {
        Modal.note(this, h.quote, h.note, onSave = { note -> js("window.__booked.setNote(${JSONObject.quote(h.uuid)}, ${JSONObject.quote(note)})") }, onDelete = { removeMark(h.uuid) }) { }
    }

    private fun removeMark(uuid: String, then: (() -> Unit)? = null) {
        js("window.__booked.unmark(${JSONObject.quote(uuid)})") { main.postDelayed({ refreshWhere { requestPageUpdate(UpdateQuality.TEXT); then?.invoke() } }, MARK_SETTLE_MS) }
    }

    private fun goToMark(m: Mark) {
        js("window.__booked.goToMark(${JSONObject.quote(m.uuid)})") { main.postDelayed({ refreshWhere { cleanNow("a jump to a mark", late = true) } }, TURN_SETTLE_MS * 3) }
    }

    /** Libby's bookmarks and highlights on this book, in reading order. */
    private fun withMarks(then: (bookmarks: List<Mark>, highlights: List<Mark>) -> Unit) {
        js("window.__booked ? window.__booked.marks() : null") { r ->
            val o = try { JSONObject(r) } catch (_: Exception) { JSONObject() }
            val bookmarks = marksOf(o.optJSONArray("bookmarks")); lastBookmark = bookmarks.firstOrNull()
            then(bookmarks, marksOf(o.optJSONArray("highlights")))
        }
    }

    private fun pageLabel(percent: Float) = if (where.pages > 0) "p. ${pageOf(percent, where.pages)}" else "${(percent * 100).toInt()}%"

    private fun openNotes() {
        withMarks { _, list ->
            openSheet(listSheet("Highlights and notes") { body ->
                if (list.isEmpty()) body.addView(Design.sheetNote(this, "No highlights yet. Press and hold a word to start one."))
                for (h in list) {
                    body.addView(LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL; setPadding(Design.dp(context, 20f), Design.dp(context, 12f), Design.dp(context, 20f), Design.dp(context, 12f))
                        isClickable = true; setOnClickListener { closeSheet(); goToMark(h) }
                        setOnLongClickListener { closeSheet(); editHighlight(h); true }
                        addView(Design.text(context, h.quote, 15f).apply { maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END })
                        if (h.note.isNotEmpty()) addView(Design.text(context, h.note, 14f, 400).apply { setPadding(0, Design.dp(context, 4f), 0, 0); setTypeface(typeface, android.graphics.Typeface.ITALIC) })
                        addView(Design.text(context, listOf(pageLabel(h.percent), chapterName(h.chapter)).filter { it.isNotBlank() }.joinToString("  ·  "), 12.5f, 400, Design.SECONDARY).apply { setPadding(0, Design.dp(context, 4f), 0, 0) })
                    })
                    body.addView(Design.rowRule(this))
                }
            })
        }
    }

    // ------------------------------------------------------------------ Libby's questions, asked by this window

    private var offerShown = false

    /**
     * Libby has a more recent place for this loan from another device (not always further on: the latest one read):
     * its own question, go there or stay, asked in the app's card with both places named as the status line names them.
     */
    private fun offerPlace(o: JSONObject) {
        if (unseen) return   // no question from a reader that is not on screen
        if (offerShown || isFinishing) return
        offerShown = true
        val there = pageOf(o.optDouble("percent", 0.0).toFloat(), where.pages)
        val t = offerText(there, o.optString("chapter"), o.optLong("stamp") * 1000L, where.page, where.chapter, System.currentTimeMillis())
        ask(t.title, t.body, t.stay, t.go,
            onYes = { offerShown = false; js("window.__booked.takeOffer()") { main.postDelayed({ refreshWhere { cleanNow("the other device's place") } }, TURN_SETTLE_MS * 3) } },
            onNo = { offerShown = false; js("window.__booked.dropOffer()") })
    }

    private var troubleShown = false
    /** Counts the tries again: the checks after an earlier one stop when a later one starts. */
    private var retryGen = 0

    /**
     * A part of the book Libby's reader could not fetch: why, as far as this reader can tell, and its "try again". Only
     * the card's own button closes the book: Back, or a tap beside the card (a quick second tap to turn the page, say),
     * leaves it up, since a closed loan has to be opened again over the network.
     */
    private fun troubled() {
        if (troubleShown || isFinishing) return
        troubleShown = true
        val t = troubleText(online())
        ask(t.first, t.second, "Close the book", "Try again", cancelable = false,
            onYes = { troubleShown = false; js("window.__booked.retry()") { checkAfterRetry() } },
            onNo = { troubleShown = false; finish() })
    }

    /**
     * One of Libby's questions in the app's card (Modal.ask), which cleans the whole screen 450 ms after it has gone
     * (PanelClean.dialogGone). A Yes here moves the page ("Go to page N", "Try again"), and this window cleans once Libby
     * has laid the new place out, which clears the card's ghost too: the card's own clean would be a second flash for one
     * answer, over the page being left (the reading screen's rule: a dialog that moves the page cleans once). So after a
     * Yes the card's clean is left out, unless a sheet is up, which holds the window's clean for its close. The window's
     * clean after a Yes is the palette's clean (cleanNow): it is the card's, for what the card left on pixels already
     * repainted, which the flash reaches in the light and the dark clean on dark pages. The other
     * button, Back and a tap outside move nothing and keep it. Modal.ask's close is replaced for that, keeping its rule
     * that Back or a tap outside is the other button.
     */
    private fun ask(title: String, body: CharSequence, no: String, yes: String, onYes: () -> Unit, onNo: () -> Unit, cancelable: Boolean = true) {
        var answer: Boolean? = null
        val d: Dialog = Modal.ask(this, title, body, no, yes, onYes = { answer = true; onYes() }, onNo = { answer = false; onNo() }, cancelable = cancelable)
        // posted, so a button's answer (given once dismiss() has returned) is known whenever the dismiss message comes
        d.setOnDismissListener {
            main.post {
                if (answer == null) onNo()
                if (answer != true || sheet != null) PanelClean.dialogGone(d, this@LibbyReadActivity)
            }
        }
    }

    /**
     * After Try again: the page is shown once Libby has laid it out, and asked about a few more times, since a slow server
     * can fail the part again well after that; the card comes back then, without waiting for the next turn.
     */
    private fun checkAfterRetry() {
        val gen = ++retryGen
        main.postDelayed({ if (gen == retryGen) refreshWhere { cleanNow("tried again") } }, REFLOW_MS)
        for (at in RETRY_CHECKS_MS) main.postDelayed({ if (gen == retryGen && !troubleShown) refreshWhere() }, at)
    }

    private fun online(): Boolean = online(this)

    // ------------------------------------------------------------------ bookmarks (Libby's own)

    private fun ImageView.setMarked(on: Boolean) { setImageDrawable(Design.IconDrawable(if (on) Design.Icon.PIN_FILLED else Design.Icon.PIN, Design.dp(context, 22f), Design.INK)) }

    /**
     * The ribbon and the button in the menu: one tap puts one of Libby's bookmarks on this page, another takes it off.
     * Libby keeps any number, so a bookmark made elsewhere (in Libby on a phone) is never moved or removed from here.
     */
    /** The bookmark last seen in Libby's marks (the row's page label); refreshed by every look at the marks. */
    private var lastBookmark: Mark? = null
    /** One bookmark per book, as on the reading screen (2026-10-25): setting it here takes it off every other page first. */
    private fun toggleBookmark() {
        if (!skinned) return
        if (where.bookmarked) { js("window.__booked.bookmark(false)") { main.postDelayed({ refreshWhere { requestPageUpdate(UpdateQuality.TEXT) }; withMarks { _, _ -> } }, MARK_SETTLE_MS) }; return }
        withMarks { bookmarks, _ ->
            val others = bookmarks.map { it.uuid }
            val others_js = others.joinToString(",") { JSONObject.quote(it) }
            js("(function(){ var B = window.__booked; [$others_js].forEach(function (u) { try { B.unmark(u); } catch (e) {} }); return B.bookmark(true); })()") {
                main.postDelayed({ refreshWhere { requestPageUpdate(UpdateQuality.TEXT) }; withMarks { _, _ -> } }, MARK_SETTLE_MS)
            }
        }
    }

    /** Go to page: Libby's pages are the shelf's fixed-length ones (where.pages); the page's share of the book is sought. */
    private fun promptGoTo() {
        val top = where.pages; if (top <= 0) return
        val input = SteadyEdit(this).apply { inputType = InputType.TYPE_CLASS_NUMBER; hint = "1 to $top"; setTextColor(Design.DIALOG_INK); setPadding(Design.dp(context, 16f), Design.dp(context, 12f), Design.dp(context, 16f), Design.dp(context, 12f)) }
        Modal.show(Design.dialog(this).setTitle("Go to page").setView(input)
            .setPositiveButton("Go") { _, _ -> input.text.toString().toIntOrNull()?.let { n -> if (n in 1..top) seekPercent((n - 1).toFloat() / top, "page $n") } }
            .setNegativeButton("Cancel", null), input)
    }

    /** The page at a share of the book, through the skin (which seek Libby took is logged for the device check). */
    private fun seekPercent(pct: Float, why: String) {
        leavePage()
        js("window.__booked ? window.__booked.seekPercent(${pct.coerceIn(0f, 1f)}) : 'no skin'") { r ->
            Log.i(TAG, "seek to $why (${"%.4f".format(pct)}): $r")
            main.postDelayed({ refreshWhere { cleanNow("a jump to $why", late = true) } }, TURN_SETTLE_MS * 3)
        }
    }

    private fun openBookmarks() {
        withMarks { list, _ ->
            openSheet(listSheet("Bookmarks") { body ->
                if (list.isEmpty()) body.addView(Design.sheetNote(this, "No bookmarks yet."))
                for (m in list) {
                    body.addView(row(chapterName(m.chapter).ifBlank { title }, pageLabel(m.percent), 0, onLong = { removeMark(m.uuid) { closeSheet(); openBookmarks() } }) { closeSheet(); goToMark(m) })
                    body.addView(Design.rowRule(this))
                }
                if (list.isNotEmpty()) body.addView(Design.sheetNote(this, "Press and hold a bookmark to remove it."))
            })
        }
    }

    // ------------------------------------------------------------------ search (Libby's own)

    /** One place Libby's search found: a few words around it ([hitStart] to [hitEnd] is the match), its chapter. */
    data class Hit(val excerpt: String, val hitStart: Int, val hitEnd: Int, val chapter: String, val spine: Int, val index: Int)

    /** How much of the book a search that has stopped covered: all of it, part of it (the hits so far), or nothing. */
    enum class Reach { WHOLE, PART, NONE }

    private var searchNeedle = ""
    private var hits: List<Hit> = emptyList()
    private var hitAt = -1
    private var searchGen = 0

    /** The reading screen's search bar, at the bottom: the top edge is the system's swipe-for-bars zone. */
    private fun buildSearchBar(): LinearLayout = Design.bar(this, 52f, Design.PAPER, 12f, 4f).apply {
        layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(this@LibbyReadActivity, 52f), Gravity.BOTTOM).apply { bottomMargin = Design.dp(this@LibbyReadActivity, 6f) }
        background = android.graphics.drawable.GradientDrawable().apply { setColor(Design.PAPER); setStroke(Design.dp(this@LibbyReadActivity, 2f), Design.INK) }
        // a tap on the words lists every hit; a search Libby could not answer says so, on two lines if need be
        searchLabel = Design.text(this@LibbyReadActivity, "", 14f, 500).apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f); gravity = Gravity.CENTER_VERTICAL; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; isClickable = true; setOnClickListener { openHits() } }
        addView(searchLabel)
        addView(Design.pillButton(this@LibbyReadActivity, "Previous", Design.Icon.BACK, false) { showHit(hitAt - 1) })
        addView(Design.spacer(this@LibbyReadActivity).apply { layoutParams = LinearLayout.LayoutParams(Design.dp(context, 6f), 1) })
        addView(Design.pillButton(this@LibbyReadActivity, "Next", Design.Icon.CHEVRON_RIGHT, true) { showHit(hitAt + 1) })
        addView(Design.IconButton(this@LibbyReadActivity, Design.Icon.CLOSE).apply { setOnClickListener { endSearch() } })
    }

    private fun openSearch() {
        hideChrome()
        val input = SteadyEdit(this).apply { setTextColor(Design.DIALOG_INK); hint = "Find in book"; inputType = InputType.TYPE_CLASS_TEXT; setText(searchNeedle); setSelection(searchNeedle.length); setPadding(Design.dp(context, 16f), Design.dp(context, 16f), Design.dp(context, 16f), Design.dp(context, 16f)) }
        Modal.show(Design.dialog(this).setTitle("Search").setView(input)
            .setPositiveButton("Find") { _, _ -> val q = input.text.toString().trim(); if (q.isNotEmpty()) startSearch(q) }
            .setNegativeButton("Cancel", null), input)
    }

    private fun startSearch(q: String) {
        if (!skinned) return
        val gen = ++searchGen
        searchNeedle = q; hits = emptyList(); hitAt = -1
        searchLabel.text = "Searching…"; searchBar.visibility = View.VISIBLE
        js("window.__booked.search(${JSONObject.quote(q)})") { r ->
            if (gen != searchGen) return@js
            if (r != "true") { searchLabel.text = SEARCH_FAILED; return@js }
            pollSearch(gen, 0)
        }
    }

    /**
     * Libby searches the whole book on its own; its hits are read until it is done, then the first one from here on is
     * shown. "Not found" is said only when Libby searched the whole book (searchReach): a search that could not reach
     * every chapter (no connection, a server error) says so, and hits from it are said to be the ones so far.
     */
    private fun pollSearch(gen: Int, tries: Int) {
        js("window.__booked.found()") { r ->
            if (gen != searchGen) return@js
            val o = try { JSONObject(r) } catch (_: Exception) { null }
            if (o == null) { searchLabel.text = SEARCH_FAILED; return@js }
            val list = hitsOf(o.optJSONArray("results"))
            val done = o.optBoolean("done", true)
            if (!done && tries < SEARCH_TRIES) {
                searchLabel.text = if (list.isEmpty()) "Searching…" else "Searching…  ${list.size}$SO_FAR"
                main.postDelayed({ pollSearch(gen, tries + 1) }, SEARCH_POLL_MS); return@js
            }
            val net = online()
            hits = list
            val skipped = o.optInt("skipped")
            hitsReach = searchReach(o.optBoolean("server"), o.optBoolean("spider"), skipped, list.size)
            hitsOnline = net
            Log.i(TAG, "search: ${list.size} hits, ${hitsReach.name.lowercase()}${if (skipped > 0) ", $skipped chapter files skipped" else ""}${if (done) "" else ", gave up waiting"}")
            if (list.isEmpty()) { searchLabel.text = noHitsText(searchNeedle, hitsReach, net); return@js }
            val first = o.optInt("first", -1)
            showHit(if (first in list.indices) first else firstHitFrom(list, where.spine))
        }
    }

    /** How much of the book the hits cover, and whether the reader was connected when the search stopped. */
    private var hitsReach = Reach.WHOLE
    private var hitsOnline = true

    private fun showHit(i: Int) {
        if (hits.isEmpty()) return
        if (i !in hits.indices) { searchLabel.text = "\"$searchNeedle\"  ${hitCount(hitAt, hits.size, hitsReach)}, none ${if (i < 0) "before" else "after"} it"; return }
        hitAt = i
        searchLabel.text = "\"$searchNeedle\"  ${hitCount(i, hits.size, hitsReach)}"
        leavePage()
        js("window.__booked.showResult(${hits[i].index})") { main.postDelayed({ refreshWhere { cleanNow("a search hit", late = true) } }, TURN_SETTLE_MS * 3) }
    }

    private fun openHits() {
        if (hits.isEmpty()) return
        openSheet(listSheet("\"$searchNeedle\"  ${count(hits.size)} found${if (hitsReach == Reach.PART) SO_FAR else ""}") { body ->
            if (hitsReach == Reach.PART) body.addView(Design.sheetNote(this, partNote(hitsOnline)))
            hits.forEachIndexed { i, h ->
                body.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL; setPadding(Design.dp(context, 20f), Design.dp(context, 12f), Design.dp(context, 20f), Design.dp(context, 12f))
                    isClickable = true; setOnClickListener { closeSheet(); showHit(i) }
                    addView(Design.text(context, "", 15f).apply { text = excerptText(h); maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END })
                    if (h.chapter.isNotBlank()) addView(Design.text(context, chapterName(h.chapter), 12.5f, 400, Design.SECONDARY).apply { setPadding(0, Design.dp(context, 4f), 0, 0) })
                })
                body.addView(Design.rowRule(this))
            }
        })
    }

    /** The hit's words in bold within its surroundings, as Libby's own list shows them. */
    private fun excerptText(h: Hit): CharSequence {
        val sp = android.text.SpannableString(h.excerpt)
        if (h.hitEnd > h.hitStart && h.hitEnd <= h.excerpt.length) sp.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), h.hitStart, h.hitEnd, 0)
        return sp
    }

    private fun endSearch() {
        searchGen++; hits = emptyList(); hitAt = -1
        searchBar.visibility = View.GONE; marks.searchHits = emptyList()
        js("window.__booked && window.__booked.endSearch()")
        requestPageUpdate(UpdateQuality.TEXT)
    }

    private fun rectsOf(a: JSONArray?): List<RectF> = rectsOf(a, resources.displayMetrics.density, web.top.toFloat())
    private fun markOf(o: JSONObject) = Mark(o.optString("uuid"), o.optString("quote"), o.optString("note"), o.optString("chapter"), o.optDouble("percent", 0.0).toFloat())
    private fun str(r: String): String = try { JSONArray("[$r]").optString(0).let { if (it == "null") "" else it } } catch (_: Exception) { "" }

    // ------------------------------------------------------------------ the dictionary, from the selection bar

    /** The same lookup as the reading screen's: the dictionaries on this reader first, then Wiktionary. */
    private fun define(word: String) {
        val w = word.trim { !it.isLetterOrDigit() }
        clearSelection()
        if (w.isEmpty()) return
        val dir = prefs.dictionaryDir
        val waiting = Design.Sheet(this, w) { dismissSheet() }.also {
            it.content.addView(Design.text(this, "Looking up…", 14f, 400, Design.SECONDARY).apply { setPadding(Design.dp(context, 20f), Design.dp(context, 16f), Design.dp(context, 20f), Design.dp(context, 24f)) })
            openSheet(it)
        }
        Thread {
            val dict = Dictionary(this)
            val local = try { dict.lookupAll(dir, w) } catch (_: Exception) { emptyList() }
            val hasLocal = local.isNotEmpty() || dict.any(dir)
            var offline = false
            val online = if (local.isEmpty()) try { Dictionary.online(w) } catch (_: Exception) { offline = true; emptyList() } else emptyList()
            main.post {
                if (sheet !== waiting || isDestroyed) return@post
                val s = Design.Sheet(this, w) { dismissSheet() }
                val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                val entries = if (local.isNotEmpty()) local else online.filter { it.definition.isNotBlank() }
                if (entries.isEmpty()) {
                    val why = Dictionary.notFound(hasLocal, unreachable = offline)
                    body.addView(Design.text(this, why, 14.5f, 400, Design.SECONDARY).apply { setPadding(Design.dp(context, 20f), Design.dp(context, 16f), Design.dp(context, 20f), Design.dp(context, 8f)); setLineSpacing(0f, 1.3f) })
                    body.addView(Design.pillButton(this, "Dictionaries", null, false) { closeSheet(); startActivity(Intent(this, DictionariesActivity::class.java)) }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(context, 46f)).apply { setMargins(Design.dp(context, 20f), Design.dp(context, 8f), Design.dp(context, 20f), Design.dp(context, 20f)) } })
                } else body.addView(DefinitionView.build(this, entries))
                val tall = min(Design.dp(this, 420f), resources.displayMetrics.heightPixels - Design.dp(this, 150f))
                s.content.addView(InkScroll(this).apply { addView(body); isVerticalScrollBarEnabled = false; layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, tall) })
                openSheet(s)
            }
        }.start()
    }

    companion object {
        private const val TAG = "LibbyRead"
        const val EXTRA_CARD = "card"
        /** the contents sheet waits up to 6 s for files Libby has to fetch (the skin itself gives up after 5 s) */
        const val TOC_POLLS = 40
        const val TOC_POLL_MS = 150L
        const val EXTRA_TITLE = "title"
        const val EXTRA_KIND = "kind"
        const val EXTRA_NAME = "name"
        /** The panel's channel when set (a recorder in the tests); otherwise the daemon's ring when it is there, else none. */
        @JvmStatic internal var panelFor: ((Activity) -> DeviceBackend)? = null
        /** Libby's reflow after the skin goes on (a few chapters are re-measured). */
        const val REFLOW_MS = 1_400L
        /** A page turn: Libby moves its pages and paints; then the place is read and the panel asked. */
        const val TURN_SETTLE_MS = 320L
        /** How many times a settle waits again (TURN_SETTLE_MS / 2 each) while the skin still has turns to make. */
        const val SETTLE_TRIES = 12
        /** The menu's clean on dark pages, after its paint: our update goes out about 0.2 s after the tap and takes 0.4 s. */
        const val MENU_CLEAN_MS = 800L
        /** A Text change waits this long for the next tap, so a burst of taps is one reflow by Libby. */
        const val TYPE_SETTLE_MS = 300L
        /** After Try again: when the page is checked for the part failing again (after the first look, at REFLOW_MS). */
        val RETRY_CHECKS_MS = longArrayOf(2_000L, 5_000L, 10_000L)
        /** Up to 30 s for Libby's reader to open the book once its page has loaded. */
        const val READY_TRIES = 120
        /** The place read as a book opens, until two readings this far apart agree, at most [SETTLE_LOOKS] times. */
        const val SETTLE_LOOK_MS = 300L
        const val SETTLE_LOOKS = 10
        /** The furthest place reached is kept as a share of the book in these parts (prefs.furthest, under paceKey). */
        const val FURTHEST_SCALE = 10_000
        /** The whole open, from loading Libby's page to the page being ours. */
        const val OPEN_DEADLINE_MS = 45_000L
        /** Pixels kept clear at the foot for the progress line when no bottom status item is on. */
        const val PROGRESS_CLEAR = 10
        /** A mark added or removed: Libby draws it (or takes it away) on the page, then the place is read again. */
        const val MARK_SETTLE_MS = 250L
        /** A second look at Libby's marks after the open: bookmarks made in Libby elsewhere arrive with its sync. */
        const val MARKS_SYNC_MS = 4000L
        /** Libby's search runs through the book in the background: its hits are read this often, for up to a minute. */
        const val SEARCH_POLL_MS = 400L
        const val SEARCH_TRIES = 150
        /** Back after this long away: marks and the place are asked of Libby again (its own reader waits three minutes). */
        const val PULL_AFTER_MS = 180_000L
        /** Libby's answer to that: a round trip to its server, then its marks are rebuilt. */
        const val PULL_SETTLE_MS = 2_500L
        /** The copy for offline reading is asked for this long after the page is ours: Libby's own first fetches first. */
        const val OFFLINE_START_MS = 4_000L
        /** How often the reader is asked how far its copy is, and for how long (15 minutes) before the asking stops. */
        const val OFFLINE_LOOK_MS = 3_000L
        const val OFFLINE_LOOKS = 300
        /** Out of sight this long, Libby's page and the web engine's timers are paused (onStop, pauseWeb). */
        const val WEB_PAUSE_AFTER_MS = 10_000L
        /** Libby's search stops at this many hits; a list that long may not be every one in the book. */
        const val SEARCH_CAP = 99

        /**
         * The reading screen's typography for the page, in its CSS pixels. The reading screen measures in points at the
         * panel's own density (densityDpi / 72 pixels to the point); the page counts CSS pixels of [density] pixels each.
         */
        fun skinOptions(typo: Typography, density: Float, densityDpi: Int, dark: Boolean = false): String {
            val px = densityDpi / 72f / density
            return JSONObject()
                .put("dark", dark)
                .put("fontPx", typo.fontSize * px)
                .put("font", when (typo.font) {
                    "serif" -> "\"Noto Serif\", serif"; "sans-serif" -> "Roboto, \"Noto Sans\", sans-serif"; "monospace" -> "\"Droid Sans Mono\", monospace"
                    in Typography.BUNDLED -> "\"${typo.font}\", serif"
                    else -> ""
                })
                .put("faces", fontFaces(typo.font))
                .put("bold", typo.bold).put("lineHeight", typo.lineHeight.toDouble()).put("paragraphSpacing", typo.paragraphSpacing.toDouble())
                .put("align", typo.align).put("hyphenate", typo.hyphenate).put("publisherStyles", typo.publisherStyles)
                .put("margins", JSONObject().put("t", (typo.marginV * px).toInt()).put("b", (typo.marginV * px).toInt()).put("x", (typo.marginH * px).toInt()))
                .toString()
        }

        /** A connection to the internet now (a download or a removal is Libby's reader talking to its server). */
        fun online(ctx: Context): Boolean = try {
            val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
            cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        } catch (_: Exception) { true }

        /** Where the page asks for a bundled font: on its own host, so a chapter's frame loads it like the book's own files. */
        const val FONT_PATH = "/__booked/fonts/"

        /**
         * The reading screen's bundled family as @font-face rules for Libby's page (2026-10-31: Merriweather, Literata,
         * Source Serif and Atkinson fell back to the book's own font on a Libby book, unlike on the reading screen), or "".
         */
        fun fontFaces(family: String): String {
            val stem = Typography.BUNDLED[family] ?: return ""
            return Typography.FACES.joinToString("") { (suffix, bold, italic) ->
                "@font-face { font-family: \"$family\";" + (if (bold) " font-weight: bold;" else "") + (if (italic) " font-style: italic;" else "") +
                    " src: url(\"$FONT_PATH$stem-$suffix.ttf\"); }\n"
            }
        }

        /** The bundled font file a page's request [path] names, or null: only those files, nothing else of the app's. */
        fun fontAsset(path: String): String? {
            if (!path.startsWith(FONT_PATH)) return null
            val name = path.removePrefix(FONT_PATH)
            val ok = Typography.BUNDLED.values.any { stem -> Typography.FACES.any { "$stem-${it.first}.ttf" == name } }
            return if (ok) name else null
        }

        /** Rectangles in the page's CSS pixels ([[left, top, right, bottom], ...]) in this window's pixels, the page [top] down. */
        fun rectsOf(a: JSONArray?, density: Float, top: Float): List<RectF> {
            if (a == null) return emptyList()
            val out = ArrayList<RectF>()
            for (i in 0 until a.length()) {
                val q = a.optJSONArray(i) ?: continue
                if (q.length() < 4) continue
                val r = RectF(q.optDouble(0).toFloat() * density, q.optDouble(1).toFloat() * density + top, q.optDouble(2).toFloat() * density, q.optDouble(3).toFloat() * density + top)
                if (r.width() > 0f && r.height() > 0f) out += r
            }
            return out
        }

        fun marksOf(a: JSONArray?): List<Mark> {
            if (a == null) return emptyList()
            return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.filter { it.optString("uuid").isNotEmpty() }.map {
                Mark(it.optString("uuid"), it.optString("quote"), it.optString("note"), it.optString("chapter"), it.optDouble("percent", 0.0).toFloat())
            }.sortedBy { it.percent }
        }

        fun hitsOf(a: JSONArray?): List<Hit> {
            if (a == null) return emptyList()
            return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.filter { it.optString("excerpt").isNotBlank() && it.optInt("i", -1) >= 0 }.map {
                val ex = it.optString("excerpt"); val lead = ex.length - ex.trimStart().length
                val t = ex.trim(); val a0 = (it.optInt("hitStart") - lead).coerceIn(0, t.length); val z0 = (it.optInt("hitEnd") - lead).coerceIn(a0, t.length)
                Hit(t, a0, z0, it.optString("chapter"), it.optInt("spine", -1), it.optInt("i", -1))
            }
        }

        /** The words of the "another device" question. */
        class Offer(val title: String, val body: CharSequence, val go: String, val stay: String)

        /**
         * Libby's place from another device ([there], a page as the status line counts them, 0 when unknown; its
         * chapter; when it was read there, [stampMs], 0 when Libby did not say) against this reader's ([here]).
         */
        fun offerText(there: Int, thereChapter: String, stampMs: Long, here: Int, hereChapter: String, now: Long): Offer {
            fun place(page: Int, chapter: String): String {
                val c = chapterName(chapter)
                return when { page > 0 && c.isNotBlank() -> "page $page ($c)"; page > 0 -> "page $page"; c.isNotBlank() -> c; else -> "another place" }
            }
            val sb = android.text.SpannableStringBuilder()
            fun bold(s: String) { val a = sb.length; sb.append(s); sb.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), a, sb.length, 0) }
            sb.append("Your most recent place in Libby is "); bold(place(there, thereChapter))
            sb.append(if (stampMs > 0) ", read on another device ${whenText(stampMs, now)}." else ", from another device.")
            sb.append("\n\nThis reader is on "); bold(place(here, hereChapter)); sb.append(".")
            return Offer(
                title = if (there > 0 && there < here) "Go back to your other device's page?" else "Continue from your other device?",
                body = sb,
                go = if (there > 0) "Go to page $there" else "Go there",
                stay = if (here > 0) "Stay on page $here" else "Stay here")
        }

        /** "today at 3:42 PM", "yesterday at 9:05 AM", "on Sep 21 at 3:42 PM", "on Sep 21, 2025 at 3:42 PM". */
        fun whenText(ms: Long, now: Long, zone: java.util.TimeZone = java.util.TimeZone.getDefault()): String {
            val loc = java.util.Locale.getDefault()
            fun fmt(p: String) = java.text.SimpleDateFormat(p, loc).apply { timeZone = zone }
            val day = fmt("yyyyMMdd"); val time = fmt("h:mm a").format(java.util.Date(ms))
            val d = day.format(java.util.Date(ms)); val today = day.format(java.util.Date(now)); val yesterday = day.format(java.util.Date(now - 86_400_000L))
            return when {
                d == today -> "today at $time"
                d == yesterday -> "yesterday at $time"
                d.take(4) == today.take(4) -> "on ${fmt("MMM d").format(java.util.Date(ms))} at $time"
                else -> "on ${fmt("MMM d, yyyy").format(java.util.Date(ms))} at $time"
            }
        }

        /** The "page did not load" card's heading and words: offline is said as such, else Libby's server is the cause. */
        fun troubleText(online: Boolean): Pair<String, String> =
            if (!online) "The page did not load" to "This reader is not connected to the internet, so Libby's reader could not fetch the next part of the book. Connect to Wi-Fi, then try again."
            else "The page did not load" to "Libby's reader could not fetch this part of the book from Libby. Its server may be slow right now. Try again in a moment."

        /** A chapter as a line in a list: as the status line names it (Chapters.displayName, "1" reads "Chapter 1"). */
        fun chapterName(c: String): String = com.bookedos.reader.data.Chapters.displayName(c)

        /** How many hits, with "+" when Libby's search stopped at its limit. */
        fun count(n: Int): String = if (n == SEARCH_CAP) "$n+" else "$n"

        /**
         * From what Libby's search said when it stopped, or when this window stopped waiting for it: its server's answer
         * ([server]) is the whole book, and so is the end of Libby's own pass through the chapters in the page ([spider],
         * its last batch) when that pass fetched every chapter ([skipped] is Libby's count of those it could not). Libby's
         * count, not the connection: Wi-Fi can be up while Libby's server fails, and chapters fetched earlier in the
         * session are searched offline too. Anything else is part of the book when there are [hits], and no answer at all
         * when there are none.
         */
        fun searchReach(server: Boolean, spider: Boolean, skipped: Int, hits: Int): Reach = when {
            server || (spider && skipped == 0) -> Reach.WHOLE
            hits > 0 -> Reach.PART
            else -> Reach.NONE
        }

        /** The search bar when Libby's reader could not start a search, or its answer was not one. */
        const val SEARCH_FAILED = "Libby's reader could not search. Try again."

        /**
         * The search bar with nothing to show: "not found" only when Libby searched the whole book. Two lines at most
         * beside Previous and Next on the Go 7 (about 24 letters each).
         */
        fun noHitsText(q: String, reach: Reach, online: Boolean): String = when {
            reach == Reach.WHOLE -> "\"$q\"  not found in this book"
            !online -> "Not connected, so Libby could not search it all."
            else -> "Libby's search did not finish. Try again."
        }

        /** Hit [at] (from 0) of [n] on the search bar, "so far" when the list may not hold every hit in the book. */
        fun hitCount(at: Int, n: Int, reach: Reach): String = "${at + 1} of ${count(n)}" + if (reach == Reach.PART) SO_FAR else ""

        /** After a count of hits that may not be all of them; "so far" kept on one line when the words wrap. */
        const val SO_FAR = " so\u00A0far"

        /** Over a list of hits that may not be all of them: why. */
        fun partNote(online: Boolean): String =
            if (!online) "This reader is not connected, so Libby could not search the whole book. There may be more."
            else "Libby's search did not finish, so there may be more."

        /**
         * How far a loan has been read, in percent, for the shelf: Libby's place, and the whole book on its last page (its
         * place there is a little short of 100%). Not for a book counted as one page (no sizes from Libby's spine): that
         * page is its first as much as its last, and the loan would read FINISHED as it opened (review, T6).
         */
        fun shelfPercent(percent: Float, page: Int, pages: Int): Int = if (pages > 1 && page >= pages) 100 else (percent.coerceIn(0f, 1f) * 100).toInt()

        /** The page, as the status line counts them, that [percent] of the book falls on (1 to [pages]). */
        fun pageOf(percent: Float, pages: Int): Int = if (pages <= 0) 0 else min(pages, (percent.coerceIn(0f, 1f) * pages).toInt() + 1)

        /** The first hit in the chapter file the search started from or after it; the first in the book when none follows. */
        fun firstHitFrom(hits: List<Hit>, spine: Int): Int = hits.indexOfFirst { it.spine >= spine }.let { if (it < 0) 0 else it }

        /** Whether [now] differs from [was] only in the night mode, which this window does not follow (see onConfigurationChanged). */
        internal fun onlyNightMode(was: Configuration, now: Configuration): Boolean {
            val d = now.diff(was)
            val page = ActivityInfo.CONFIG_ORIENTATION or ActivityInfo.CONFIG_SCREEN_SIZE or ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE or
                ActivityInfo.CONFIG_SCREEN_LAYOUT or ActivityInfo.CONFIG_DENSITY or ActivityInfo.CONFIG_KEYBOARD_HIDDEN or ActivityInfo.CONFIG_FONT_SCALE
            return d and ActivityInfo.CONFIG_UI_MODE != 0 && d and page == 0
        }

        fun open(ctx: Context, cardId: String, titleId: String, kind: String, title: String) {
            // the shelf's "Recently opened" takes the loan in with the books
            LibbyStore(ctx).markOpened(titleId, LibbyPlugin.now())
            ctx.startActivity(Intent(ctx, LibbyReadActivity::class.java)
                .putExtra(EXTRA_CARD, cardId).putExtra(EXTRA_TITLE, titleId).putExtra(EXTRA_KIND, kind).putExtra(EXTRA_NAME, title))
        }
    }
}
