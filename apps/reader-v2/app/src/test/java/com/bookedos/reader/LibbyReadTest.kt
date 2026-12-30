// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import com.bookedos.reader.data.Prefs
import com.bookedos.reader.epd.UpdateQuality
import com.bookedos.reader.plugin.libby.LibbyPlugin
import com.bookedos.reader.plugin.libby.LibbyReadActivity
import com.bookedos.reader.plugin.libby.LibbyStore
import com.bookedos.reader.ui.Design
import com.bookedos.reader.ui.PanelClean
import java.time.Duration
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowWebView

/**
 * The Libby reading window's own guarantees that hold without a live Libby: keys, focus, menus,
 * what leaves the device.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LibbyReadTest {

    private val ctx
        get() = ApplicationProvider.getApplicationContext<android.app.Application>()

    private fun all(v: View, out: MutableList<View> = mutableListOf()): List<View> {
        out += v
        if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out)
        return out
    }

    @After
    fun putBack() {
        Design.setDark(false)
        FakeLibby.reset()
        PanelClean.sink = null
        PanelClean.reset()
        LibbyPlugin.http = { com.bookedos.reader.plugin.libby.UrlHttp(LibbyPlugin.USER_AGENT) }
        LibbyStore(ctx).identity = ""
    }

    private fun idle(ms: Long = 0) =
        if (ms > 0) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        else shadowOf(Looper.getMainLooper()).idle()

    private fun viewWith(a: LibbyReadActivity, text: String): View {
        var v: View =
            all(a.window.decorView).last {
                it is android.widget.TextView && it.text.toString() == text
            }
        while (!v.hasOnClickListeners()) v = v.parent as View
        return v
    }

    private fun tap(a: LibbyReadActivity, text: String) {
        viewWith(a, text).performClick()
    }

    private fun key(a: LibbyReadActivity, code: Int, repeat: Int = 0) {
        a.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, repeat))
        a.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_UP, code, 0))
    }

    private fun menu(a: LibbyReadActivity, action: String) {
        key(a, KeyEvent.KEYCODE_MENU)
        tap(a, action)
    }

    private val panel = PanelRecorder()
    /** The cleans a card asked for once it had gone (PanelClean), from [openWatched] on. */
    private val cardCleans = mutableListOf<UpdateQuality>()

    private fun openWatched(): ActivityController<LibbyReadActivity> {
        PanelClean.reset()
        PanelClean.sink = { _, _, q -> cardCleans += q }
        return FakeLibby.open(ctx, panel).windowFocusChanged(true).also {
            assertFalse(it.get().isFinishing)
            panel.requests.clear()
            cardCleans.clear()
        }
    }

    @Config(shadows = [FakeLibbyWebView::class])
    @Test
    fun v2LibbyLeavesTurnsToTheSystemUnlessACleanIsDue() {
        Prefs(ctx).cleanEvery = 2
        val a = openWatched().get()
        idle(1_000)
        key(a, KeyEvent.KEYCODE_PAGE_DOWN)
        idle(1_000)
        assertTrue(panel.requests.isEmpty())
        key(a, KeyEvent.KEYCODE_PAGE_DOWN)
        idle(1_000)
        assertEquals(listOf(UpdateQuality.CLEAN), panel.requests)
        panel.requests.clear()
        Prefs(ctx).cleanEvery = 0
        repeat(2) {
            key(a, KeyEvent.KEYCODE_PAGE_DOWN)
            idle(1_000)
        }
        assertTrue(panel.requests.isEmpty())
        menu(a, "More")
        tap(a, "Clean the screen")
        idle(1_000)
        assertEquals(listOf(UpdateQuality.CLEAN), panel.requests)
    }
}

/**
 * Libby's page for the tests: each script the window runs is answered by [FakeLibby] a moment
 * later, on the main thread, as a WebView answers evaluateJavascript. Nothing reaches Libby.
 */
@Implements(WebView::class)
class FakeLibbyWebView : ShadowWebView() {
    @Implementation
    override fun evaluateJavascript(script: String, callback: ValueCallback<String>?) {
        val answer = FakeLibby.answer(script)
        Handler(Looper.getMainLooper()).post { callback?.onReceiveValue(answer) }
    }
}

/**
 * Just enough of Libby's reader, through the skin's calls, for the window's own behaviour to be
 * seen.
 */
object FakeLibby {
    /**
     * The skin's calls as the window made them, less "window.__booked." ("turn(1, false)",
     * "where()", ...).
     */
    val scripts = mutableListOf<String>()
    /** The typography handed to Libby by each apply, in order. */
    val applied = mutableListOf<JSONObject>()
    var page = 10
    var pages = 300
    var trouble = false
    /** Try again fails again at once (offline): the part stays in trouble. */
    var stuck = false
    /**
     * Libby's more recent place from another device (percent, chapter, stamp), until it is taken or
     * dropped.
     */
    var offer: JSONObject? = null
    /** where() says the skin is still turning this many more times. */
    var turningFor = 0
    /** The skin has a turn waiting, so it does not take a held key's repeat. */
    var refuseHeld = false
    var found = """{"done":true,"server":true,"results":[]}"""
    /**
     * The reader's copy for offline reading: whether it can keep one, and how far it is at each
     * asking.
     */
    var offlineOk = true
    var offlineStates = ArrayDeque<String>()

    fun reset() {
        scripts.clear()
        applied.clear()
        page = 10
        pages = 300
        trouble = false
        stuck = false
        offer = null
        turningFor = 0
        refuseHeld = false
        found = """{"done":true,"server":true,"results":[]}"""
        offlineOk = true
        offlineStates = ArrayDeque()
        LibbyReadActivity.panelFor = null
        com.bookedos.reader.plugin.libby.WebTimers.reset()
    }

    /**
     * The window as a loan opens in it: Libby's pass from a fake Libby service, then its page (this
     * fake) takes the skin, says it is ready, and the page is ours once Libby's reflow has had its
     * time. Needs [FakeLibbyWebView] as the shadow.
     */
    fun open(
        ctx: android.content.Context,
        panel: PanelRecorder? = null,
    ): ActivityController<LibbyReadActivity> {
        fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        LibbyReadActivity.panelFor = panel?.let { p -> { _ -> p } }
        val http = LibbyTest.FakeHttp()
        http.on(
            "GET",
            "/open/book/card/111/title/9001",
            200,
            """{"urls":{"web":"https://libbyapp.com/open/loan/111/9001"},"message":"?m=1"}""",
        )
        LibbyPlugin.http = { http }
        val b64 = java.util.Base64.getUrlEncoder().withoutPadding()
        LibbyStore(ctx).identity =
            b64.encodeToString("{\"alg\":\"none\"}".toByteArray()) +
                "." +
                b64.encodeToString(
                    JSONObject()
                        .put("chip", JSONObject().put("id", "abcd-1"))
                        .put("exp", System.currentTimeMillis() / 1000 + 7 * 86_400L)
                        .toString()
                        .toByteArray()
                ) +
                ".sig"
        val intent =
            Intent(ctx, LibbyReadActivity::class.java)
                .putExtra("card", "111")
                .putExtra("title", "9001")
                .putExtra("kind", "ebook")
                .putExtra("name", "A Book")
        val ctl = Robolectric.buildActivity(LibbyReadActivity::class.java, intent).setup()
        fun all(v: View): List<View> =
            listOf(v) +
                if (v is ViewGroup) (0 until v.childCount).flatMap { all(v.getChildAt(it)) }
                else emptyList()
        val web = all(ctl.get().window.decorView).filterIsInstance<WebView>().single()
        // the loan is opened on the window's worker thread: its answer reaches the page through the
        // main thread
        val t0 = System.currentTimeMillis()
        while (shadowOf(web).lastLoadedUrl == null && System.currentTimeMillis() - t0 < 5_000) {
            Thread.sleep(5)
            idle(0)
        }
        assertEquals("https://libbyapp.com/open/loan/111/9001?m=1", shadowOf(web).lastLoadedUrl)
        shadowOf(web).webViewClient.onPageFinished(web, "https://libbyapp.com/open/loan/111/9001")
        // the reflow, then Libby's question about another device's place, which is asked of it a
        // little later
        idle(LibbyReadActivity.REFLOW_MS + LibbyReadActivity.PULL_SETTLE_MS + 500)
        assertTrue(
            "the page is ours",
            ShadowLog.getLogsForTag("LibbyRead").any { it.msg == "open: the page is ours" },
        )
        scripts.clear()
        applied.clear()
        ShadowLog.clear()
        return ctl
    }

    fun answer(script: String): String {
        if (script.startsWith("/*")) return "null" // the skin going on
        val call =
            Regex("""window\.__booked\.(\w+\([^)]*\))""")
                .findAll(script)
                .lastOrNull()
                ?.groupValues
                ?.get(1) ?: return "null"
        scripts += if (call.startsWith("apply(")) "apply()" else call
        return when {
            call.startsWith("ready(") -> "true"
            call.startsWith("palette(") -> "true"
            call.startsWith("apply(") -> {
                applied += JSONObject(script.substringAfter("apply(").substringBeforeLast(")"))
                "true"
            }
            call.startsWith("where(") ->
                JSONObject()
                    .put("percent", page.toDouble() / pages)
                    .put("chapterLeft", 0.01)
                    .put("chapter", "One")
                    .put("page", page)
                    .put("pages", pages)
                    .put("bookmarked", false)
                    .put("spine", 3)
                    .put("trouble", trouble)
                    .put("turning", turningFor-- > 0)
                    .put("offer", offer ?: JSONObject.NULL)
                    .toString()
            call.startsWith("turn(") -> {
                val held = call.contains("true")
                if (held && refuseHeld) "false"
                else {
                    page = (page + if (call.startsWith("turn(-")) -1 else 1).coerceIn(1, pages)
                    "true"
                }
            }
            call.startsWith("retry(") -> {
                trouble = stuck
                "true"
            }
            call.startsWith("takeOffer(") -> {
                offer?.let {
                    page = LibbyReadActivity.pageOf(it.optDouble("percent").toFloat(), pages)
                }
                offer = null
                "true"
            }
            call.startsWith("dropOffer(") -> {
                offer = null
                "true"
            }
            call.startsWith("found(") -> found
            call.startsWith("markAt(") -> "null"
            call.startsWith("link(") -> "\"\""
            call.startsWith("toc(") -> "[]"
            call.startsWith("offline(") ->
                if (offlineOk) """{"ok":true,"via":"command download"}"""
                else
                    """{"ok":false,"why":"Libby's reader has no download of its own in this book"}"""
            call.startsWith("offlineState(") ->
                offlineStates.removeFirstOrNull() ?: """{"stored":false,"progress":-1,"error":""}"""
            else -> "true"
        }
    }
}
