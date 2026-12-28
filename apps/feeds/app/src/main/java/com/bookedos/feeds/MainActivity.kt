// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.feeds

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.widget.FrameLayout
import android.window.OnBackInvokedDispatcher
import com.bookedos.feeds.data.Db
import com.bookedos.feeds.data.Pictures
import com.bookedos.feeds.data.Store
import com.bookedos.feeds.sync.Background
import com.bookedos.feeds.sync.Net
import com.bookedos.feeds.ui.HomeScreen
import com.bookedos.feeds.ui.Screen
import com.bookedos.ui.Palette
import com.bookedos.ui.SheetHost
import com.bookedos.ui.Ui

/**
 * Feeds' one activity: a stack of [Screen]s under a [SheetHost] (sheets isolate the screen under them). Keys go to an
 * open sheet first, then the top screen; Back closes a sheet, then lets the screen handle it, then pops the screen.
 */
class MainActivity : Activity() {
    companion object {
        private const val OPEN_OPML = 11; private const val SAVE_OPML = 12
        /** a widget's list ("all", "today", "folder:<id>", ...), opened at once */
        const val EXTRA_LIST = "com.bookedos.feeds.LIST"
        private val PAGE_KEYS = setOf(KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN)
        /** off in the screen tests: the Edition check at start runs on a thread of its own */
        @Volatile var backgroundAtStart = true
    }
    lateinit var store: Store; private set
    lateinit var pictures: Pictures; private set
    lateinit var sheets: SheetHost; private set
    private lateinit var frame: FrameLayout
    private val stack = ArrayList<Screen>()
    val top: Screen? get() = stack.lastOrNull()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Palette.apply(this)
        Fonts.install(this)
        store = Store(Db.get(this).writableDatabase)
        Net.cookies = com.bookedos.feeds.sync.SignIns.cookieSource(this)
        pictures = Pictures(this, store, Net)
        // The screen's frame holds focus, even in touch mode: Android spends the first navigation key after a touch (the
        // page keys, which the side buttons send, are navigation keys) on leaving touch mode and focusing the first
        // button, unless something already holds focus there. Seen on the Go 7: the first PAGE_DOWN after opening a list
        // highlighted Back and the page stayed.
        frame = FrameLayout(this).apply { isFocusable = true; isFocusableInTouchMode = true; descendantFocusability = android.view.ViewGroup.FOCUS_BEFORE_DESCENDANTS }
        sheets = SheetHost(this).apply { setContent(frame) }
        setContentView(sheets)
        Ui.insetForSystemBars(sheets)
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { back() }
        Background.follow(this)
        push(HomeScreen(this))
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handle(intent) }
    /** A shared page: Save to Feeds keeps it as a Saved article (its text fetched in the background); Subscribe in
     *  Feeds opens Add with the address and looks for its feed. */
    private fun handle(intent: Intent?) {
        intent?.getStringExtra(EXTRA_LIST)?.let { s ->   // a widget's tap: its list
            intent.removeExtra(EXTRA_LIST)
            while (stack.size > 1) pop()
            push(com.bookedos.feeds.ui.ListScreen(this, Widgets.name(store, s), Widgets.parse(s)))
            return
        }
        if (intent?.action != Intent.ACTION_SEND) return
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() ?: return
        val url = Regex("https?://\\S+").find(text)?.value?.trimEnd('.', ',', ')', '"', '\'') ?: return
        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty()
        intent.action = null   // handled once, not again on a recreate
        if (intent.component?.className?.endsWith("SubscribeInFeeds") == true) { push(com.bookedos.feeds.ui.AddScreen(this, url)); return }
        val id = store.save(url, subject.ifEmpty { url }, System.currentTimeMillis())
        toast("Saved. Its text is being fetched for reading offline.")
        Thread {
            try {
                val a = Net.get(url, "", "")
                val x = com.bookedos.feeds.core.extract.Extract.webpageText(com.bookedos.feeds.sync.Refresher.text(a), a.url)
                store.putText(id, x.html, x.usable, x.leadImageUrl, System.currentTimeMillis())
                store.setTitle(id, x.title, x.byline)
            } catch (_: Exception) {}
            runOnUiThread { top?.onShow() }
        }.start()
    }

    override fun onResume() {
        super.onResume(); top?.onShow()
        if (!backgroundAtStart) return
        // the day's Edition, if it is due and its own fetch cannot run (no Wi-Fi): made from what is stored, then shown
        val app = applicationContext
        Thread { if (com.bookedos.feeds.sync.EditionAlarm.makeOnOpen(app)) runOnUiThread { if (!isDestroyed && !sheets.isOpen) top?.onShow() } }.start()
    }
    /** leaving Feeds: the widgets show the counts the reading left (not only after the next refresh) */
    override fun onPause() { super.onPause(); Thread { try { Widgets.updateAll(this) } catch (_: Exception) {} }.start() }

    fun push(s: Screen) {
        top?.onHide()
        stack += s
        frame.removeAllViews(); frame.addView(s.view); frame.requestFocus()
        s.onShow()
    }

    fun pop() {
        if (stack.size <= 1) { finish(); return }
        val s = stack.removeAt(stack.size - 1)
        s.onHide(); s.onDestroy()
        frame.removeAllViews(); top?.let { frame.addView(it.view); frame.requestFocus(); it.onShow() }
    }

    /** replaces the top screen (the next article in place of this one) */
    fun replace(s: Screen) {
        val old = stack.removeAt(stack.size - 1); old.onHide(); old.onDestroy()
        stack += s; frame.removeAllViews(); frame.addView(s.view); frame.requestFocus(); s.onShow()
    }

    fun back() {
        if (sheets.onBack()) return
        if (top?.onBack() == true) return
        pop()
    }

    /**
     * Keys reach the screen before the views: otherwise a page key moved keyboard focus between the header's buttons
     * (seen on the Go 7: PAGE_DOWN put focus on Back and the page stayed). A text field being typed in keeps its keys,
     * and an open sheet gets them first.
     */
    /** a field is taking the keys: one of ours, or a web page's (the site sign-in) */
    private fun typing() = currentFocus is android.widget.EditText || currentFocus is android.webkit.WebView

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && !sheets.isOpen && !typing()) {
            if (event.keyCode == KeyEvent.KEYCODE_ESCAPE) { back(); return true }
            if (top?.onKey(event.keyCode) == true) return true
        }
        if (event.action == KeyEvent.ACTION_UP && !sheets.isOpen && !typing() && event.keyCode in PAGE_KEYS) return true
        return super.dispatchKeyEvent(event)
    }

    // ------------------------------------------------------------------ OPML

    fun importOpml() = startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/x-opml", "text/xml", "application/xml", "text/plain", "application/octet-stream"))
    }, OPEN_OPML)

    fun exportOpml() = startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE); type = "text/x-opml"; putExtra(Intent.EXTRA_TITLE, "Feeds.opml")
    }, SAVE_OPML)

    @Deprecated("the platform's own result call; no AndroidX here")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        try {
            when (requestCode) {
                OPEN_OPML -> {
                    val feeds = contentResolver.openInputStream(uri)!!.use { com.bookedos.feeds.core.opml.Opml.read(it.readBytes()) }
                    val now = System.currentTimeMillis()
                    store.db.beginTransaction()
                    try {
                        for (f in feeds) store.addFeed(f.xmlUrl, f.title, f.htmlUrl, f.folders.lastOrNull()?.let { store.folderId(it) }, now)
                        store.db.setTransactionSuccessful()
                    } finally { store.db.endTransaction() }
                    Background.follow(this)
                    toast("${feeds.size} feeds imported. Updating them now.")
                    com.bookedos.feeds.sync.RefreshState.now(this)
                }
                SAVE_OPML -> {
                    val folders = store.folders().associate { it.id to it.name }
                    val text = com.bookedos.feeds.core.opml.Opml.write(store.feeds().map {
                        com.bookedos.feeds.core.OpmlFeed(it.url, it.title, it.siteUrl, listOfNotNull(it.folderId?.let { id -> folders[id] }))
                    }, "Feeds")
                    contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray()) }
                    toast("${store.feeds().size} feeds exported.")
                }
            }
        } catch (e: Exception) { toast("That file could not be read: ${e.message ?: "unknown error"}") }
        top?.onShow()
    }

    /** A short message in a sheet (no toasts: they fade, and every fade frame is a panel update). */
    fun toast(msg: String) {
        val s = com.bookedos.ui.Sheet(this, "Feeds") { sheets.close() }
        s.body.addView(Ui.text(this, msg).apply { setPadding(Ui.dp(this@MainActivity, Ui.MARGIN_DP), 0, Ui.dp(this@MainActivity, Ui.MARGIN_DP), Ui.dp(this@MainActivity, 12f)) })
        // a message, not a choice: one OK, no Cancel beside it
        s.body.addView(Ui.button(this, "OK", true) { sheets.close() }.apply {
            (layoutParams as? android.widget.LinearLayout.LayoutParams)?.let { it.leftMargin = Ui.dp(this@MainActivity, Ui.MARGIN_DP); it.rightMargin = it.leftMargin }
        })
        sheets.open(s)
    }

    override fun onDestroy() { top?.onHide(); stack.forEach { it.onDestroy() }; super.onDestroy() }
}
