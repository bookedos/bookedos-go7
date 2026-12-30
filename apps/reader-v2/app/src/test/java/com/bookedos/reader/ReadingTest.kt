// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader

import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.bookedos.reader.data.Prefs
import com.bookedos.reader.data.StatusLayout
import com.bookedos.reader.epd.UpdateQuality
import com.bookedos.reader.ui.Design
import com.bookedos.reader.ui.PageView
import com.bookedos.reader.ui.PanelClean
import com.bookedos.reader.ui.ReaderActivity
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReadingTest {

    private val ctx
        get() = ApplicationProvider.getApplicationContext<android.app.Application>()

    private val cleans = mutableListOf<UpdateQuality>()

    @Before
    fun setUp() {
        PanelClean.reset()
        PanelClean.sink = { _, _, q -> cleans.add(q) }
        Prefs(ctx).statusLayout = StatusLayout.default()
        Prefs(ctx).cleanEvery =
            0 // no periodic clean in the counts below unless a test asks for one
    }

    @After
    fun tearDown() {
        Reading.reset()
        PanelClean.sink = null
        PanelClean.reset()
    }

    private fun all(v: View, out: MutableList<View> = mutableListOf()): List<View> {
        out += v
        if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out)
        return out
    }

    private fun views(a: ReaderActivity) = all(a.window.decorView)

    private fun pageView(a: ReaderActivity) = views(a).filterIsInstance<PageView>().single()

    private fun sheet(a: ReaderActivity) = views(a).filterIsInstance<Design.Sheet>().single()

    /**
     * Clicks the control that carries the words [text] (the words, or the row or cell around them).
     */
    private fun click(root: View, text: String) {
        var v: View = all(root).first { it is TextView && it.text.toString() == text }
        while (!v.hasOnClickListeners()) v = v.parent as View
        v.performClick()
    }

    /** One of the menu's actions (Text, Contents, ...), or a row of a sheet, by its words. */
    private fun menu(a: ReaderActivity, action: String) = click(a.window.decorView, action)

    /** a sheet's X, or Back for a sheet without one (the text panel since 2026-09-26) */
    private fun closeSheet(a: ReaderActivity) {
        val x = all(sheet(a)).firstOrNull { it is Design.IconButton }
        if (x != null) x.performClick() else a.onBackPressed()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun key(a: ReaderActivity, code: Int) =
        a.onKeyDown(code, KeyEvent(KeyEvent.ACTION_DOWN, code))

    /**
     * A tap at the page's view pixel ([x], [y]), as the finger gives it: to the window, so whatever
     * lies over the page there (a sheet, the menu) takes it first, as on the glass. It went to the
     * page itself, under any sheet.
     */
    private fun tap(a: ReaderActivity, x: Float, y: Float) {
        val at = IntArray(2).also { pageView(a).getLocationInWindow(it) }
        val w = a.window.decorView
        val t = SystemClock.uptimeMillis()
        w.dispatchTouchEvent(
            MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x + at[0], y + at[1], 0)
        )
        w.dispatchTouchEvent(
            MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, x + at[0], y + at[1], 0)
        )
    }

    @Test
    fun v2TurnsOnlyCleanOnRequestOrAtTheConfiguredInterval() {
        val panel = PanelRecorder()
        Prefs(ctx).cleanEvery = 2
        val a = Reading.open(ctx, Reading.addBook(ctx), FakeBook(), panel)
        fun turn() {
            key(a, KeyEvent.KEYCODE_PAGE_DOWN)
            Reading.settle(a)
        }
        turn()
        assertEquals(1, a.place.first)
        assertTrue(panel.requests.isEmpty())
        turn()
        assertEquals(listOf(UpdateQuality.CLEAN), panel.requests)
        Prefs(ctx).cleanEvery = 0
        panel.requests.clear()
        repeat(3) { turn() }
        assertEquals(5, a.place.first)
        a.screenReturned()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(panel.requests.isEmpty())
        menu(a, "More")
        click(sheet(a), "Clean the screen")
        Reading.settle(a)
        assertEquals(listOf(UpdateQuality.CLEAN), panel.requests)
    }

    @Test
    fun v2DarkTurnsAndMenusStayQuietAndManualCleanStillWorks() {
        Prefs(ctx).darkMode = true
        try {
            val panel = PanelRecorder()
            val a = Reading.open(ctx, Reading.addBook(ctx), FakeBook(), panel)
            fun settle() {
                Reading.settle(a)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(800))
            }
            settle()
            tap(a, pageView(a).width * .9f, pageView(a).height * .5f)
            settle()
            assertEquals(1, a.place.first)
            menu(a, "More")
            settle()
            assertTrue(panel.requests.isEmpty())
            click(sheet(a), "Clean the screen")
            settle()
            assertEquals(listOf(UpdateQuality.CLEAN), panel.requests)
            menu(a, "More")
            click(sheet(a), "Flash the screen")
            settle()
            assertEquals(listOf(UpdateQuality.CLEAN, UpdateQuality.FLASH), panel.requests)
        } finally {
            Prefs(ctx).darkMode = false
            Design.setDark(false)
        }
    }
}
