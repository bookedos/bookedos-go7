// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader

import android.app.Activity
import android.graphics.Rect
import android.os.Looper
import com.bookedos.reader.epd.EpdBridgeBackend
import com.bookedos.reader.epd.UpdateQuality
import com.bookedos.reader.ui.Design
import com.bookedos.reader.ui.Modal
import com.bookedos.reader.ui.PanelClean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * The clean after a dialog closes (2026-09-23: the BookedNotes ghost fix, brought here).
 *
 * What it must do: one full-mode clean of the whole screen once a dialog has gone, never while one is still up,
 * and one clean for a chain of dialogs rather than one each, since a clean with the next dialog showing would only
 * flash that dialog. Real dialogs, built the way the app builds them, on a real activity.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PanelCleanTest {

    private val cleans = mutableListOf<Pair<Rect, UpdateQuality>>()
    private lateinit var act: Activity
    private lateinit var actCtl: org.robolectric.android.controller.ActivityController<Activity>

    @Before fun setUp() {
        PanelClean.reset()
        PanelClean.sink = { _, r, q -> cleans.add(Rect(r) to q) }
        // the screen in front has the window focus: a clean is only ever for that screen
        actCtl = Robolectric.buildActivity(Activity::class.java).setup().windowFocusChanged(true)
        act = actCtl.get()
    }

    @After fun tearDown() { PanelClean.sink = null }

    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun screen() = Rect(act.windowManager.currentWindowMetrics.bounds)

    @Test fun aLineThatChangesItselfIsOneRegalBoxAndOnlyWhenSeen() {
        val ctl = Robolectric.buildActivity(Activity::class.java).setup().windowFocusChanged(true)
        val a = ctl.get()
        val v = android.widget.TextView(a).apply { text = "1:00"; gravity = android.view.Gravity.CENTER; textSize = 30f }
        a.setContentView(v); idle(50)
        PanelClean.text(a, v, "0:59", inFront = true)
        assertEquals("0:59", v.text.toString())
        assertEquals(listOf(UpdateQuality.TICK), cleans.map { it.second })
        val box = cleans[0].first; val xy = IntArray(2); v.getLocationOnScreen(xy)
        assertTrue("the box spans the line: $box", box.top <= xy[1] && box.bottom >= xy[1] + v.height)
        assertTrue("centred on the view, narrower than it: $box", kotlin.math.abs(box.centerX() - (xy[0] + v.width / 2)) <= 2 && box.width() < v.width)
        PanelClean.text(a, v, "0:59", inFront = true)
        assertEquals("unchanged: nothing asked", 1, cleans.size)
        PanelClean.text(a, v, "0:58", inFront = false)
        assertEquals("paused: the text changes, nothing asked", "0:58" to 1, v.text.toString() to cleans.size)
        ctl.windowFocusChanged(false)
        PanelClean.text(a, v, "0:57", inFront = true)
        assertEquals("under the shade: the text changes, nothing asked", "0:57" to 1, v.text.toString() to cleans.size)
    }

    /** Dark pages: a change the screen makes posts at once now, exactly as in the light (the whenShown wait is gone). */
    @Test fun onDarkPagesAChangeIsPostedAtOnce() {
        try {
            Design.setDark(true)
            PanelClean.changed(act, UpdateQuality.CLEAN)
            assertEquals("posted in the same call, no frame wait", listOf(screen() to UpdateQuality.CLEAN), cleans)
            cleans.clear()
            PanelClean.changed(act, UpdateQuality.TEXT, Rect(10, 10, 200, 200))
            assertEquals(listOf(Rect(10, 10, 200, 200) to UpdateQuality.TEXT), cleans)
            cleans.clear()
            // a list come to rest is up already: at once, as before
            PanelClean.changed(act, UpdateQuality.CLEAN, Rect(0, 100, 300, 400))
            assertEquals(listOf(Rect(0, 100, 300, 400) to UpdateQuality.CLEAN), cleans)
        } finally { Design.setDark(false) }
    }

    /** Dark pages: a new screen is painted after the usual wait now, as in the light (it no longer jumps the queue). */
    @Test fun onDarkPagesANewScreenWaitsTheUsualDelay() {
        try {
            Design.setDark(true)
            PanelClean.screenChanged(act)
            idle(PanelClean.AFTER_DIALOG_MS - 100)
            assertTrue("nothing before the window has had time to go: $cleans", cleans.isEmpty())
            idle(200)
            // the clean and the page asked for together (PanelClean.flash withPage, 2026-11-14): one update on the panel
            assertEquals(listOf(screen() to UpdateQuality.CLEAN, screen() to UpdateQuality.TEXT), cleans)
            idle(2_000)
            assertEquals("once", 2, cleans.size)
        } finally { Design.setDark(false) }
    }

    /** Dark pages: what a dialog left on pixels already repainted is the dark clean now (2026-09-26), not a flash. */
    @Test fun onDarkPagesTheDialogsCleanIsNowTheDarkCleanNotAFlash() {
        try {
            Design.setDark(true)
            val d = Design.dialog(act).setTitle("Sort by").setItems(arrayOf("Title", "Author")) { _, _ -> }.show()
            idle(10); d.dismiss(); idle(2_000)
            assertEquals(listOf(screen() to UpdateQuality.CLEAN), cleans)
        } finally { Design.setDark(false) }
    }

    /**
     * Dark pages: the old whenShown wait (three frames on the panel's 60 Hz, for the rolled-back GLR16NM refresh) is
     * gone. A slow frame pace here would show a lingering wait; there is none left to show.
     */
    @Test fun onDarkPagesAChangeNoLongerWaitsForAFrame() {
        org.robolectric.shadows.ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        try {
            Design.setDark(true)
            // a frame at the new pace first, so a lingering wait would still have one to land on
            act.window.decorView.postOnAnimation { }; idle(50)
            PanelClean.changed(act, UpdateQuality.CLEAN)
            assertEquals("posted in the same call", listOf(screen() to UpdateQuality.CLEAN), cleans)
        } finally { Design.setDark(false); org.robolectric.shadows.ShadowChoreographer.reset() }
    }

    /** Dark pages: a change requested while a dialog is up is not posted, as in the light; the dialog's own clean, once it has gone, is the dark clean. */
    @Test fun onDarkPagesAChangeRequestedWhileADialogIsUpIsNotPosted() {
        try {
            Design.setDark(true)
            val d = Design.dialog(act).setTitle("Go to page").setMessage("which").show()
            idle(10)
            PanelClean.changed(act, UpdateQuality.TEXT, Rect(10, 10, 200, 200))
            assertTrue("nothing painted under the card: $cleans", cleans.isEmpty())
            d.dismiss(); idle(2_000)
            assertEquals("the card's clean", listOf(screen() to UpdateQuality.CLEAN), cleans)
        } finally { Design.setDark(false) }
    }

    /** A reading screen's dark refresh stands aside for a flash asked since it was, and not for one asked before. */
    @Test fun aDarkRefreshStandsAsideForAFlashAskedSince() {
        val before = android.os.SystemClock.uptimeMillis()
        idle(10)
        assertTrue("nothing yet", !PanelClean.standsAside(act, before))
        PanelClean.flashAsked()
        assertTrue("a flash asked since", PanelClean.standsAside(act, before))
        idle(10)
        assertTrue("a flash asked before it was", !PanelClean.standsAside(act, android.os.SystemClock.uptimeMillis()))
        Design.dialog(act).setTitle("Open").setMessage("up").show(); idle(10)
        assertTrue("a dialog up", PanelClean.standsAside(act, android.os.SystemClock.uptimeMillis()))
    }

    /** Dark pages: a popup's and a dialog's own change post at once now, exactly as in the light (no frame wait). */
    @Test fun onDarkPagesAPopupsAndADialogsOwnChangePostAtOnce() {
        try {
            Design.setDark(true)
            val content = android.widget.TextView(act).apply { text = "Libraries" }
            val p = android.widget.PopupWindow(content, 300, 200)
            p.showAtLocation(act.window.decorView, android.view.Gravity.TOP or android.view.Gravity.START, 40, 60); idle(50)
            cleans.clear()
            PanelClean.popupChanged(act, p)
            assertEquals(listOf(UpdateQuality.TEXT), cleans.map { it.second })
            assertEquals(300 to 200, cleans[0].first.width() to cleans[0].first.height())
            p.dismiss(); idle(2_000); cleans.clear()

            val sw = android.widget.TextView(act).apply { text = "Check folders on opening" }
            val d = Design.dialog(act).setTitle("Folders").setView(sw).show(); idle(50)
            cleans.clear()
            PanelClean.dialogChanged(act, sw)
            assertEquals(listOf(UpdateQuality.TEXT), cleans.map { it.second })
            cleans.clear()
            d.dismiss(); idle(100)
            assertTrue("the dialog gone: nothing more of its own ($cleans)", cleans.none { it.second == UpdateQuality.TEXT })
        } finally { Design.setDark(false) }
    }

    /** Dark pages: what a popup or the keyboard leaves is the dark clean now (2026-09-26), as a dialog's is, not a flash. */
    @Test fun onDarkPagesAPopupsAndTheKeyboardsCleansAreCleansNotFlashes() {
        try {
            Design.setDark(true)
            val p = android.widget.PopupWindow(android.widget.TextView(act).apply { text = "Sort" }, 300, 200)
            p.showAtLocation(act.window.decorView, android.view.Gravity.TOP, 0, 0); PanelClean.popupShown(p); idle(50)
            p.dismiss(); PanelClean.popupGone(act); idle(2_000)
            assertEquals(listOf(screen() to UpdateQuality.CLEAN), cleans)
            cleans.clear()
            PanelClean.keyboardGone(act); idle(2_000)
            assertEquals(listOf(screen() to UpdateQuality.CLEAN), cleans)
        } finally { Design.setDark(false) }
    }

    /** Dark pages: a dialog's clean held for its page goes as the dark clean at once on release, not a flash three frames on. */
    @Test fun onDarkPagesAHeldDialogCleanReleasesAtOnceNotAFlash() {
        try {
            Design.setDark(true)
            PanelClean.hold(act)
            val d = Design.dialog(act).setTitle("Go to page").setMessage("10").show(); idle(10)
            d.dismiss(); idle(PanelClean.AFTER_DIALOG_MS + 100)
            assertTrue("held for the page: $cleans", cleans.isEmpty())
            assertEquals("cleaned now: the page has landed", false, PanelClean.release(act))
            assertEquals(listOf(screen() to UpdateQuality.CLEAN), cleans)

            // handed to the screen (a sheet up): it says the dialog's clean was due, for the screen to pay
            cleans.clear(); PanelClean.hold(act)
            val d2 = Design.dialog(act).setTitle("Find").setMessage("a word").show(); idle(10)
            d2.dismiss(); idle(PanelClean.AFTER_DIALOG_MS + 100)
            assertEquals(true, PanelClean.release(act, clean = false))
            idle(500)
            assertTrue(cleans.isEmpty())
        } finally { Design.setDark(false) }
    }

    @Test fun oneCleanOfTheWholeScreenOnceTheDialogHasGone() {
        val d = Design.dialog(act).setTitle("Sort by").setItems(arrayOf("Title", "Author")) { _, _ -> }.show()
        idle(10)
        d.dismiss(); idle(PanelClean.AFTER_DIALOG_MS - 100)
        assertEquals("nothing before the window has had time to go", 0, cleans.size)
        idle(200)
        assertEquals(1, cleans.size)
        assertEquals(screen(), cleans[0].first)
        assertEquals(UpdateQuality.CLEAN, cleans[0].second)
    }

    @Test fun nothingWhileADialogIsUp() {
        Design.dialog(act).setTitle("Open").setMessage("still here").show()
        idle(2_000)
        assertEquals(0, cleans.size)
    }

    @Test fun aMenuThenItsConfirmationGiveOneCleanAfterTheLast() {
        // the library's book menu leads into "Remove ...?": the menu goes as the confirmation comes
        val menu = Design.dialog(act).setTitle("Book").setItems(arrayOf("Remove")) { _, _ -> }.show()
        idle(10)
        val confirm = Design.dialog(act).setTitle("Remove it?").setPositiveButton("Remove") { _, _ -> }.show()
        menu.dismiss(); idle(2_000)
        assertEquals("the confirmation is up: a clean now would only flash it", 0, cleans.size)
        confirm.dismiss(); idle(2_000)
        assertEquals(1, cleans.size)
    }

    @Test fun twoDialogsClosedTogetherGiveOneClean() {
        val a = Design.dialog(act).setTitle("A").show(); val b = Design.dialog(act).setTitle("B").show()
        idle(10)
        a.dismiss(); b.dismiss(); idle(2_000)
        assertEquals(1, cleans.size)
    }

    @Test fun aCallersOwnDismissListenerStillRuns() {
        var ran = false
        val d = Design.dialog(act).setTitle("X").setOnDismissListener { ran = true }.show()
        idle(10); d.dismiss(); idle(2_000)
        assertTrue(ran)
        assertEquals(1, cleans.size)
    }

    @Test fun theNoteCardCleansOnceItHasGone() {
        var gone = false
        Modal.note(act, "a passage", "", onSave = { }, onDelete = null) { gone = true }
        idle(10)
        val d = org.robolectric.shadows.ShadowDialog.getLatestDialog()
        d.dismiss(); idle(PanelClean.AFTER_DIALOG_MS - 100)
        assertTrue(gone)
        assertEquals(0, cleans.size)
        idle(200)
        assertEquals(1, cleans.size)
        assertEquals(screen(), cleans[0].first)
    }

    @Test fun aDialogOnAnotherScreenDoesNotBlockThisOne() {
        // a screen further back left a dialog up; the one in front still cleans after its own dialog
        val behind = Robolectric.buildActivity(Activity::class.java).setup().get()
        Design.dialog(behind).setTitle("left open").show()
        val d = Design.dialog(act).setTitle("this screen's").show()
        idle(10); d.dismiss(); idle(2_000)
        assertEquals(1, cleans.size)
    }

    // The book menu's Open, "Added to your library" and its Open: the new screen comes up as the dialog goes. Its clean
    // went out over the new screen as it opened, a whole-screen flash on top of the reader's own first-page clean.
    @Test fun aDialogThatOpensAnotherScreenLeavesNoCleanForIt() {
        val ctl = Robolectric.buildActivity(Activity::class.java).setup().windowFocusChanged(true)
        val d = Design.dialog(ctl.get()).setTitle("Life of Pi").setItems(arrayOf("Open")) { _, _ -> }.show()
        idle(10)
        d.dismiss()
        ctl.windowFocusChanged(false)                // the reading screen has the focus now; this one is behind it
        idle(2_000)
        assertEquals("nothing sent for a screen that is no longer in front", 0, cleans.size)
        // the new screen paused this one at once, while its window still had the focus for a moment
        val next = Robolectric.buildActivity(Activity::class.java).setup().windowFocusChanged(true)
        val m = Design.dialog(next.get()).setTitle("Emma").setItems(arrayOf("Open")) { _, _ -> }.show()
        idle(10)
        m.dismiss(); next.pause(); idle(2_000)
        assertEquals("paused: the clean is not for it", 0, cleans.size)
        // nor for one that is closing
        val e = Design.dialog(act).setTitle("Remove it?").show(); idle(10)
        e.dismiss(); act.finish(); idle(2_000)
        assertEquals(0, cleans.size)
    }

    @Test fun dialogsDoNotDimTheScreenOrAnimate() {
        // a dim is a grey wash over the whole panel, in and out; the note card never had one, now none do
        val d = Design.dialog(act).setTitle("Sort by").setItems(arrayOf("Title")) { _, _ -> }.show()
        val lp = d.window!!.attributes
        assertEquals(0, lp.flags and android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        assertEquals("the empty platform style: no enter or exit animation", android.R.style.Animation, lp.windowAnimations)
    }

    @Test fun listItemsAreDarkOnTheWhiteDialogInDarkMode() {
        // the device paints dark system surfaces white; a dark dialog's list text stayed near-white on it
        val d = Design.dialog(act).setTitle("Sort by").setSingleChoiceItems(arrayOf("Title", "Author"), 0) { _, _ -> }.show()
        idle(10)
        val list = d.listView
        val row = list.adapter.getView(1, null, list) as android.widget.TextView
        val c = row.currentTextColor
        val lum = (0.299 * android.graphics.Color.red(c) + 0.587 * android.graphics.Color.green(c) + 0.114 * android.graphics.Color.blue(c))
        assertTrue("list text must be dark to read on a white dialog: got #${Integer.toHexString(c)}", lum < 100)
    }

    /**
     * A change's frame that committed late (past the daemon's wait, within the window that makes it that change's) is
     * asked for again, always as a partial: a whole-screen clean over the area laid out by then ([redo]), never a second
     * clean; a partial over the same box. Nothing on time, nothing much later, and nothing while a clean is on its way, a
     * dialog is up or the screen is not in front (review 2, S8: the tests never ran this).
     */
    @Test fun aLateFrameIsAskedForAgainAsAPartialOnly() {
        val box = Rect(0, 100, 600, 900); val laidOut = Rect(0, 120, 600, 1000)
        val late = PanelClean.LATE_FRAME_MS + 200
        PanelClean.lateFrame(act, UpdateQuality.CLEAN, screen(), { laidOut }, late)
        assertEquals("a clean: once more over the area as laid out, as a partial", listOf(laidOut to UpdateQuality.TEXT), cleans.toList())
        cleans.clear()
        PanelClean.lateFrame(act, UpdateQuality.CLEAN, screen(), null, late)
        assertTrue("a whole-screen clean with nothing to lay out is not asked again: $cleans", cleans.isEmpty())
        PanelClean.lateFrame(act, UpdateQuality.TEXT, box, null, late)
        assertEquals("a partial: the same box", listOf(box to UpdateQuality.TEXT), cleans.toList())
        cleans.clear()
        PanelClean.lateFrame(act, UpdateQuality.TEXT, box, null, PanelClean.LATE_FRAME_MS)
        PanelClean.lateFrame(act, UpdateQuality.TEXT, box, null, PanelClean.LATE_FRAME_LIMIT_MS + 1)
        assertTrue("on time, or some other frame much later: nothing: $cleans", cleans.isEmpty())
        // a clean on its way paints it anyway
        PanelClean.screenChanged(act)
        PanelClean.lateFrame(act, UpdateQuality.TEXT, box, null, late)
        assertTrue(cleans.toString(), cleans.isEmpty())
        idle(PanelClean.AFTER_DIALOG_MS + 50); cleans.clear()
        // a dialog up: nothing
        val d = Design.dialog(act).setTitle("Open").setMessage("still here").show(); idle(10)
        PanelClean.lateFrame(act, UpdateQuality.TEXT, box, null, late)
        assertTrue(cleans.toString(), cleans.isEmpty())
        d.setOnDismissListener(null); d.dismiss(); PanelClean.reset(); idle(10)
        // not in front: nothing
        val ctl = Robolectric.buildActivity(Activity::class.java).setup().windowFocusChanged(true)
        ctl.windowFocusChanged(false)
        PanelClean.lateFrame(ctl.get(), UpdateQuality.TEXT, box, null, late)
        assertTrue(cleans.toString(), cleans.isEmpty())
    }

    /**
     * A screen in another's place is cleaned with its first frame: a moment after that frame is committed, once, and not
     * again when the fixed wait runs out. The fixed wait alone lost a race with the daemon's own settle once the app
     * drew its screens quickly (2026-10-01: the shelf painted as a partial, then flashed 1.5 s later). A screen that
     * draws no frame still gets its clean at the fixed wait (the tests above), and a clean that waits for a dialog's
     * window to go does not go early with a frame.
     */
    @Test fun aNewScreensCleanGoesWithItsFirstFrame() {
        PanelClean.screenChanged(act)
        idle(30); PanelClean.screenFrame(act)
        idle(PanelClean.AFTER_FRAME_MS - 20)
        assertTrue("not before the compositor has shown the frame: $cleans", cleans.isEmpty())
        idle(40)
        assertEquals(listOf(screen() to UpdateQuality.CLEAN), cleans.toList())
        idle(2_000)
        assertEquals("once: the fixed wait asks nothing more", 1, cleans.size)
        // a second frame of the same screen asks nothing
        PanelClean.screenFrame(act); idle(PanelClean.AFTER_DIALOG_MS + 100)
        assertEquals(1, cleans.size)
        cleans.clear()
        // a dialog's clean waits for its window, whatever frames the screen draws meanwhile
        val d = Design.dialog(act).setTitle("Open").show(); idle(10)
        d.dismiss(); PanelClean.screenFrame(act)
        idle(PanelClean.AFTER_FRAME_MS + 100)
        assertTrue("the dialog's window has not had its time: $cleans", cleans.isEmpty())
        idle(PanelClean.AFTER_DIALOG_MS)
        assertEquals(listOf(UpdateQuality.CLEAN), cleans.map { it.second })
        cleans.clear()
        // a screen left before its frame: nothing, then or later
        val other = Robolectric.buildActivity(Activity::class.java).setup().windowFocusChanged(true)
        PanelClean.screenChanged(other.get())
        other.windowFocusChanged(false).pause()
        PanelClean.screenFrame(other.get()); idle(PanelClean.AFTER_DIALOG_MS + 100)
        assertTrue(cleans.toString(), cleans.isEmpty())
        // a late frame of the screen just left neither brings this screen's clean nor uses up its wait for its own frame
        PanelClean.screenChanged(act)
        PanelClean.screenFrame(other.get()); idle(PanelClean.AFTER_FRAME_MS + 30)
        assertTrue("the other screen's frame is not this screen's: $cleans", cleans.isEmpty())
        PanelClean.screenFrame(act); idle(PanelClean.AFTER_FRAME_MS + 30)
        assertEquals("with its own frame, not at the fixed wait", listOf(UpdateQuality.CLEAN), cleans.map { it.second })
    }

    /**
     * A screen coming back is resumed and draws its first frame before its window has the focus, some tens of ms later
     * when the device is busy. The clean that goes with the first frame then found the screen "not in front", asked
     * nothing and was spent: on the Go 7 the shelf came back from a book as the daemon's settled partial with no clean at
     * all, 3 returns of 9 with a screenshot being taken at that moment (2026-10-02; the fixed wait before 10-01n never
     * ran that early). It waits for the focus instead of giving up.
     */
    @Test fun aNewScreensCleanWaitsForItsWindowToTakeTheFocus() {
        val ctl = Robolectric.buildActivity(Activity::class.java).setup()      // resumed and drawn; the focus is not its window's yet
        val back = ctl.get()
        PanelClean.screenChanged(back)
        idle(30); PanelClean.screenFrame(back)
        idle(PanelClean.AFTER_FRAME_MS + 30)
        assertTrue("nothing asked while its window has not the focus: $cleans", cleans.isEmpty())
        ctl.windowFocusChanged(true)
        idle(PanelClean.FOCUS_POLL_MS + 10)
        assertEquals("asked as soon as the focus is its window's: not lost", listOf(UpdateQuality.CLEAN), cleans.map { it.second })
        idle(2_000)
        assertEquals("once", 1, cleans.size)
        cleans.clear()
        // a focus that never comes (another window stays over it): nothing, at the first frame or at the fixed wait
        val covered = Robolectric.buildActivity(Activity::class.java).setup()
        PanelClean.screenChanged(covered.get()); idle(30); PanelClean.screenFrame(covered.get())
        idle(PanelClean.AFTER_DIALOG_MS + 500)
        assertTrue(cleans.toString(), cleans.isEmpty())
        // and a screen that is left while its clean waits for the focus asks nothing later
        val left = Robolectric.buildActivity(Activity::class.java).setup()
        PanelClean.screenChanged(left.get()); idle(30); PanelClean.screenFrame(left.get())
        idle(PanelClean.AFTER_FRAME_MS + 10); left.pause(); left.windowFocusChanged(true)
        idle(PanelClean.AFTER_DIALOG_MS + 500)
        assertTrue("a screen no longer resumed: $cleans", cleans.isEmpty())
    }

    /**
     * A clean waiting for one screen holds back only that screen's own changes: another screen's change made meanwhile
     * (Back from Settings just after a dialog there, then a tab tapped on the shelf) is still asked for, since the waiting
     * clean posts nothing once its screen has left the front (review 2, S7).
     */
    @Test fun aCleanWaitingForOneScreenDoesNotSwallowAnothersChange() {
        val other = Robolectric.buildActivity(Activity::class.java).setup().windowFocusChanged(true).get()
        PanelClean.screenChanged(act)
        val box = Rect(0, 100, 600, 900)
        PanelClean.changed(act, UpdateQuality.TEXT, box)
        assertTrue("this screen's own change waits for its clean: $cleans", cleans.isEmpty())
        PanelClean.changed(other, UpdateQuality.TEXT, box)
        assertEquals("the other screen's is asked for", listOf(box to UpdateQuality.TEXT), cleans.toList())
    }

    /**
     * One of the app's screens taking another's place, opening it or going back to it, is cleaned once, after its frame
     * (2026-09-24: ghosting "when going back" from Settings and its screens; measured: only the daemon's partial
     * reached the panel). The same screen back after something that was not the app's (another app, the lock screen) is
     * left to the daemon's own repaint. A reading screen is asked to clean itself when it is returned to, not when it opens.
     */
    @Test fun aScreenTakingAnothersPlaceIsCleanedOnce() {
        val first = Robolectric.buildActivity(Activity::class.java).create().start().postCreate(null).resume().visible().windowFocusChanged(true)
        idle(PanelClean.AFTER_DIALOG_MS + 50); cleans.clear()
        // opening another
        val next = Robolectric.buildActivity(Activity::class.java).create().start()
        first.pause(); next.postCreate(null).resume().visible().windowFocusChanged(true); first.windowFocusChanged(false)
        idle(PanelClean.AFTER_DIALOG_MS - 100)
        assertTrue("not before its frame has had time to land: $cleans", cleans.isEmpty())
        idle(200)
        assertEquals("opening: one clean of the whole screen", listOf(screen() to UpdateQuality.CLEAN), cleans.toList())
        cleans.clear()
        // going back
        next.pause(); first.resume().windowFocusChanged(true); next.windowFocusChanged(false).stop().destroy()
        idle(PanelClean.AFTER_DIALOG_MS + 100)
        assertEquals("going back: one clean", listOf(UpdateQuality.CLEAN), cleans.map { it.second })
        cleans.clear()
        // away to another app (or the lock screen) and back: the daemon's own repaint, nothing asked
        first.pause(); first.resume()
        idle(PanelClean.AFTER_DIALOG_MS + 100)
        assertTrue(cleans.toString(), cleans.isEmpty())
        // a reading screen: its own clean, and only when it is returned to
        val book = Robolectric.buildActivity(SelfCleaning::class.java).create().start()
        first.pause(); book.postCreate(null).resume().visible().windowFocusChanged(true)
        assertEquals("opened: it cleans its own first page", 0, book.get().returned)
        val other = Robolectric.buildActivity(Activity::class.java).create().start()
        book.pause(); other.postCreate(null).resume(); other.pause(); book.resume()
        assertEquals("returned to: asked once", 1, book.get().returned)
    }

    /**
     * Back from another app (the document picker) through a screen that closes as it comes back (Add books, answered by
     * the picker): the daemon repaints the switch of app, and nothing more is asked, not a second flash (review, S3). A
     * screen already left (the shelf's keyboard going as a new screen opened) does not take the new screen's clean (S7).
     */
    @Test fun aReturnFromAnotherAppIsLeftToTheDaemon() {
        // one screen in front at a time, as on the device: the setup's own screen is put away first
        actCtl.pause().stop()
        val shelf = Robolectric.buildActivity(Activity::class.java).create().start().postCreate(null).resume().visible().windowFocusChanged(true)
        val add = Robolectric.buildActivity(Activity::class.java).create().start()
        shelf.pause(); add.postCreate(null).resume().visible().windowFocusChanged(true); shelf.windowFocusChanged(false).stop()
        idle(PanelClean.AFTER_DIALOG_MS + 100); cleans.clear()
        // the picker (another app) in front: Add books paused and stopped, none of the app's screens in front
        add.pause().stop()
        // it answers: Add books closes as it comes back, and the shelf is in front again
        add.get().finish(); add.start().resume(); add.pause()
        shelf.restart().start().resume().windowFocusChanged(true); add.stop().destroy()
        idle(PanelClean.AFTER_DIALOG_MS + 100)
        assertTrue("the daemon's repaint alone: $cleans", cleans.isEmpty())
        // a screen that has been left asks for nothing, and leaves the clean waiting for the one in front alone
        val settings = Robolectric.buildActivity(Activity::class.java).create().start()
        shelf.pause(); settings.postCreate(null).resume().visible().windowFocusChanged(true); shelf.windowFocusChanged(false)
        PanelClean.keyboardGone(shelf.get())
        idle(PanelClean.AFTER_DIALOG_MS + 100)
        assertEquals("the new screen's clean, once: $cleans", listOf(UpdateQuality.CLEAN), cleans.map { it.second })
    }

    /**
     * On light pages a screen coming to the front from outside the app (launched from the home screen, back from another
     * app) asks its own clean (2026-10-17: "have it do a cleanup when home is launched with app"): the daemon
     * stands aside for this app and painted the opening as a partial of the list. On dark pages it stays the daemon's.
     */
    @Test fun onLightPagesAReturnFromOutsideAsksItsOwnClean() {
        val launched = mutableListOf<Activity>()
        PanelClean.launchSink = { launched.add(it) }
        try {
            actCtl.pause().stop()
            val shelf = Robolectric.buildActivity(Activity::class.java).create().start().postCreate(null).resume().visible().windowFocusChanged(true)
            idle(PanelClean.AFTER_DIALOG_MS + 100)
            assertEquals("the app opening: its own clean", listOf(shelf.get()), launched.toList())
            launched.clear()
            shelf.pause().stop()                           // another app in front
            shelf.restart().start().resume().windowFocusChanged(true)
            assertEquals("back from another app: its own clean", listOf(shelf.get()), launched.toList())
            launched.clear()
            com.bookedos.reader.epd.EpdBridgeBackend.darkPages = true
            shelf.pause().stop(); shelf.restart().start().resume().windowFocusChanged(true)
            assertTrue("dark pages: the daemon's", launched.isEmpty())
        } finally { PanelClean.launchSink = null; com.bookedos.reader.epd.EpdBridgeBackend.darkPages = false }
    }

    /**
     * Back from sleep (2026-10-04: "If device it asleep and you have bookedreader open, the sleep screen ghosts
     * upon waking up on a page. have it do a screen clean on wake up"): the same screen coming back after the screen was
     * off asks its clean, a reading screen its own; one that stayed in front through the sleep is asked at the screen
     * coming on; a screen first in front long after the wake came from elsewhere and is left to the daemon. Never while the
     * display is still off (2026-10-06: the sleep page gives way to the book as the display goes off), and only on dark
     * pages: in the light the daemon's own repaint at the wake is the flash.
     */
    @Test fun aWakeIsAReturnToThePage() {
        EpdBridgeBackend.darkPages = true
        try { wakeCases() } finally { EpdBridgeBackend.darkPages = false }
    }

    private fun wakeCases() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        fun screen(on: Boolean) { app.sendBroadcast(android.content.Intent(if (on) android.content.Intent.ACTION_SCREEN_ON else android.content.Intent.ACTION_SCREEN_OFF)); idle(10) }
        actCtl.pause().stop()
        val book = Robolectric.buildActivity(SelfCleaning::class.java).create().start().postCreate(null).resume().visible().windowFocusChanged(true)
        idle(PanelClean.AFTER_DIALOG_MS + 50)
        assertEquals("opened: its own first page", 0, book.get().returned)
        // asleep and awake, the book in front: paused and stopped while the screen is off, back after it comes on
        screen(false); book.pause().stop()
        screen(true)
        assertEquals("not before it is back in front", 0, book.get().returned)
        book.restart().start().resume().windowFocusChanged(true)
        assertEquals("back from sleep: its own clean", 1, book.get().returned)
        // away to another app and back, no sleep: nothing more (the daemon's own repaint)
        book.pause().stop(); book.restart().start().resume()
        assertEquals("a plain return from another app asks nothing", 1, book.get().returned)
        // a screen that stayed in front through the sleep: asked as the screen comes on
        screen(false); screen(true)
        assertEquals("in front through the sleep: asked at the screen coming on", 2, book.get().returned)
        // the sleep page in front while the screen goes off, the book back behind it with the display still off: nothing
        // then (the panel is off), its clean at the screen coming on
        screen(false); book.pause().stop(); book.restart().start().resume().windowFocusChanged(true)
        assertEquals("back while the display is off: not yet", 2, book.get().returned)
        screen(true)
        assertEquals("the screen on: its clean", 3, book.get().returned)
        // light pages: the daemon's own repaint at the wake is the flash, nothing is asked
        EpdBridgeBackend.darkPages = false
        screen(false); screen(true)
        screen(false); book.pause().stop(); screen(true); book.restart().start().resume().windowFocusChanged(true)
        assertEquals("light pages: left to the daemon's flash", 3, book.get().returned)
        EpdBridgeBackend.darkPages = true
        // the shelf (cleaned by PanelClean, not itself): one clean of the whole screen after the wake
        book.pause().stop()
        val shelf = Robolectric.buildActivity(Activity::class.java).create().start().postCreate(null).resume().visible().windowFocusChanged(true)
        idle(PanelClean.AFTER_DIALOG_MS + 100); cleans.clear()
        screen(false); shelf.pause().stop(); screen(true)
        shelf.restart().start().resume().windowFocusChanged(true)
        idle(PanelClean.AFTER_DIALOG_MS + 100)
        assertEquals("the shelf back from sleep: one clean, with its page", listOf(UpdateQuality.CLEAN, UpdateQuality.TEXT), cleans.map { it.second })
        cleans.clear()
        // back long after the screen came on (another app opened after the wake): left to the daemon
        screen(false); shelf.pause().stop(); screen(true)
        idle(com.bookedos.reader.ui.ScreenCleans.WAKE_RETURN_MS + 1000)
        shelf.restart().start().resume().windowFocusChanged(true)
        idle(PanelClean.AFTER_DIALOG_MS + 100)
        assertTrue("a return long after the wake asks nothing: $cleans", cleans.isEmpty())
    }

    /** A screen that cleans itself, as the reading screens do. */
    class SelfCleaning : Activity(), com.bookedos.reader.ui.ScreenCleans.CleansItself {
        var returned = 0
        override fun screenReturned() { returned++ }
    }

    @Test fun theToastBandIsTheBottomOfTheScreen() {
        assertEquals(Rect(0, 1340, 1264, 1680), PanelClean.toastBand(Rect(0, 0, 1264, 1680), 340))
        assertEquals("landscape", Rect(0, 924, 1680, 1264), PanelClean.toastBand(Rect(0, 0, 1680, 1264), 340))
        assertEquals("never above the screen", Rect(0, 0, 100, 50), PanelClean.toastBand(Rect(0, 0, 100, 50), 340))
    }
}
