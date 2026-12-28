// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader

import android.app.AutomaticZenRule
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.service.notification.ZenPolicy
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.bookedos.reader.data.Prefs
import com.bookedos.reader.data.StatusItem
import com.bookedos.reader.data.StatusLayout
import com.bookedos.reader.plugin.libby.LibbyReadActivity
import com.bookedos.reader.ui.Design
import com.bookedos.reader.ui.PageView
import com.bookedos.reader.ui.PanelClean
import com.bookedos.reader.ui.Quiet
import com.bookedos.reader.ui.QuietReceiver
import com.bookedos.reader.ui.SettingsActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.time.Duration

/**
 * The reading opt-ins ("the best possible refreshes to have a perfect reading experience and nothing else can
 * impede it from the operating system"), all off or as before until switched on: Quiet while reading, Keep the page on,
 * the clock with page turns; and the two fixes that need no switch, a night-mode switch that no longer reopens a book and
 * the top bar below E-Ink Settings' edge strip. Each in the reading screen and the Libby window.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReadingOptInsTest {

    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private fun all(v: View, out: MutableList<View> = mutableListOf()): List<View> { out += v; if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out); return out }
    private fun idle(ms: Long = 0) = if (ms > 0) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms)) else shadowOf(Looper.getMainLooper()).idle()
    private fun clickText(root: View, text: String) {
        var v: View = all(root).first { it is TextView && it.text.toString() == text }
        while (!v.hasOnClickListeners()) v = v.parent as View
        v.performClick()
    }

    /** Android's Do Not Disturb as the app sees it: whether access is given, and the app's one rule. */
    private class FakeZen : Quiet.Zen {
        var granted = false; var exists = false; var active = false
        val calls = mutableListOf<String>()
        override fun granted() = granted
        override fun set(on: Boolean) { calls += if (on) "on" else "off"; if (on) exists = true; if (exists) active = on }
        override fun remove() { calls += "remove"; exists = false; active = false }
    }
    private val zen = FakeZen()

    @Before fun setUp() {
        Quiet.reset(); Quiet.zenFor = { zen }
        PanelClean.reset()
        Prefs(ctx).statusLayout = StatusLayout.default(); Prefs(ctx).cleanEvery = 0
    }

    @After fun tearDown() {
        Quiet.zenFor = null; Quiet.reset()
        Reading.reset(); FakeLibby.reset(); PanelClean.sink = null; PanelClean.reset(); Design.setDark(false)
        LibbyReadTestSupport.putBack(ctx)
    }

    // ------------------------------------------------------------------ Auto Clean Screen (Settings, Screen)

    /**
     * "Auto Clean Screen" is a switch with nothing written under it, and with it on a slider on the screen itself picks
     * the page turns between cleans, 1 to 10: no dialog (2026-10-01). Off is never; on again goes back to the
     * count it had; a count kept from the old choices (16, 32) reads as the longest now offered.
     */
    @Test fun autoCleanScreenIsASwitchAndASliderFromOneToTen() {
        Prefs(ctx).cleanEvery = 8
        try {
            val a = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
            a.openSection("Screen"); idle()   // the sections open collapsed (2026-10-20)
            fun texts() = all(a.window.decorView).filterIsInstance<TextView>().map { it.text.toString() }
            fun slider() = all(a.window.decorView).filterIsInstance<com.bookedos.reader.ui.Design.StepSlider>().singleOrNull()
            fun tap(v: View, x: Float) {
                val t = android.os.SystemClock.uptimeMillis()
                v.dispatchTouchEvent(android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, x, v.height / 2f, 0))
                v.dispatchTouchEvent(android.view.MotionEvent.obtain(t, t + 20, android.view.MotionEvent.ACTION_UP, x, v.height / 2f, 0))
                idle()
            }
            assertTrue(texts().toString(), "Auto Clean Screen" in texts())
            assertTrue("nothing written under the switch, no row of words for the count: ${texts()}",
                texts().none { it.contains("leftover") || it.contains("page turn") || it == "Clean after" || it == "Flash-clean the page" })
            val s = slider()!!
            assertTrue("the slider is laid out", s.width > 0)
            assertEquals("it says where it stands", "8 of 10", s.contentDescription.toString())
            tap(s, s.stopX(3))
            assertEquals("a tap on the third stop", 3, Prefs(ctx).cleanEvery)
            assertEquals("3 of 10", slider()!!.contentDescription.toString())
            assertEquals("and no dialog came up for it", null, org.robolectric.shadows.ShadowDialog.getLatestDialog())
            tap(slider()!!, slider()!!.width.toFloat())
            assertEquals("the far end is ten", 10, Prefs(ctx).cleanEvery)
            tap(slider()!!, 0f)
            assertEquals("the near end is one", 1, Prefs(ctx).cleanEvery)
            tap(slider()!!, slider()!!.stopX(6) + 4f)
            assertEquals("a touch let go beside a stop takes the stop", 6, Prefs(ctx).cleanEvery)

            clickText(a.window.decorView, "Auto Clean Screen"); idle()
            assertEquals("off is never", 0, Prefs(ctx).cleanEvery)
            assertEquals("and the slider goes with it", null, slider())
            clickText(a.window.decorView, "Auto Clean Screen"); idle()
            assertEquals("on again: the count it had", 6, Prefs(ctx).cleanEvery)
            assertEquals("6 of 10", slider()!!.contentDescription.toString())

            Prefs(ctx).cleanEvery = 32
            assertEquals("a count from the old choices reads as the longest offered", 10, Prefs(ctx).cleanEvery)
        } finally { Prefs(ctx).cleanEvery = 0 }
    }

    // ------------------------------------------------------------------ Quiet while reading (O-3)

    /**
     * The switch asks Android for Do Not Disturb access first, on the system's own screen, and stays off, saying what it
     * needs, until that is given; given there, it is on when Settings is back. Off again, the app's rule goes.
     */
    @Test fun quietAsksForAccessFirstAndStaysOffUntilItIsGiven() {
        val ctl = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val a = ctl.get()
        fun texts() = all(a.window.decorView).filterIsInstance<TextView>().map { it.text.toString() }
        assertTrue(texts().toString(), "Needs Do Not Disturb access: tap to allow it. Alarms still ring." in texts())
        clickText(a.window.decorView, "Quiet while reading")
        assertEquals("Android's access screen", android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS, shadowOf(a).nextStartedActivity.action)
        assertFalse("off until the access is given", Prefs(ctx).quietWhileReading)
        ctl.pause().resume()
        assertFalse("back without giving it: still off", Prefs(ctx).quietWhileReading)
        assertTrue("and still says why", "Needs Do Not Disturb access: tap to allow it. Alarms still ring." in texts())

        clickText(a.window.decorView, "Quiet while reading")
        assertEquals(android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS, shadowOf(a).nextStartedActivity.action)
        zen.granted = true
        ctl.pause().resume()
        assertTrue("given there: on", Prefs(ctx).quietWhileReading)
        assertTrue("Notifications wait while a book is open. Alarms still ring." in texts())
        assertTrue("nothing is silenced by the switch itself: ${zen.calls}", zen.calls.isEmpty())

        clickText(a.window.decorView, "Quiet while reading")
        assertFalse(Prefs(ctx).quietWhileReading)
        assertEquals("off: the app's rule is taken away", listOf("remove"), zen.calls)
        assertEquals("no second trip to Android's screen", null, shadowOf(a).nextStartedActivity)
    }

    /**
     * On with access: Do Not Disturb from the moment the book is in front until LINGER_MS after it has left, and a book
     * back within that (a trip to the app's own Settings, the screen built again) keeps it on without a switch off and on.
     */
    @Test fun quietHoldsWhileTheBookIsInFrontAndEndsAfterIt() {
        Prefs(ctx).quietWhileReading = true; zen.granted = true
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        val ctl = Reading.controller(ctx, id, FakeBook())
        val a = ctl.setup().windowFocusChanged(true).get(); Reading.settle(a)
        assertTrue("quiet with the book in front", zen.active)
        ctl.pause(); idle(Quiet.LINGER_MS - 500)
        assertTrue("still, a moment after it went", zen.active)
        ctl.resume(); idle(Quiet.LINGER_MS * 2)
        assertEquals("back in time: never switched off and on", listOf("on"), zen.calls)
        ctl.pause(); idle(Quiet.LINGER_MS + 100)
        assertFalse("the book left: Do Not Disturb as it was", zen.active)
        assertEquals(listOf("on", "off"), zen.calls)
        ctl.stop().destroy()
    }

    /**
     * The quiet's icon leaves the status bar when the quiet ends, and it must not leave while the clean of the screen
     * that took the book's place still has the panel: for that long the daemon paints no other change, and the icon
     * stayed on the glass (2026-10-01, light pages: the shelf's clean, the icon gone from the screen 1.3 s later, nothing
     * sent to the panel). So the quiet outlasts that clean with room to spare, however late the clean was asked.
     */
    @Test fun theQuietEndsClearOfTheCleanOfTheScreenAfterTheBook() {
        assertTrue("the quiet ends ${Quiet.LINGER_MS} ms after the book, the next screen's clean holds the panel for ${PanelClean.HOLDS_PANEL_MS}",
            Quiet.LINGER_MS >= PanelClean.HOLDS_PANEL_MS + 500)
        assertTrue("and that reckoning starts from the latest the clean is asked", PanelClean.HOLDS_PANEL_MS >= PanelClean.AFTER_DIALOG_MS + 1_800)
    }

    /**
     * The power button or the timeout with a book open: the quiet ends as the book is paused, not LINGER_MS of uptime later.
     * Uptime stops while the device sleeps, so the rule stayed on through the whole sleep and held back the first message
     * that woke it. Back on the page, it starts again.
     */
    @Test fun quietEndsAtOnceWhenTheScreenGoesOff() {
        Prefs(ctx).quietWhileReading = true; zen.granted = true
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        val ctl = Reading.controller(ctx, id, FakeBook())
        val a = ctl.setup().windowFocusChanged(true).get(); Reading.settle(a)
        assertTrue(zen.active)
        val power = shadowOf(ctx.getSystemService(PowerManager::class.java))
        power.setIsInteractive(false)
        ctl.pause()
        assertFalse("off with the pause, no time needed", zen.active)
        assertEquals(listOf("on", "off"), zen.calls)
        power.setIsInteractive(true)
        ctl.resume()
        assertTrue("the page back: quiet again", zen.active)
        ctl.pause().stop().destroy(); idle(Quiet.LINGER_MS + 100)
    }

    /** The screen going off within the linger (Back to the shelf, then the power button): the quiet ends then, not later. */
    @Test fun quietEndsWhenTheScreenGoesOffWithinTheLinger() {
        Prefs(ctx).quietWhileReading = true; zen.granted = true
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        val ctl = Reading.controller(ctx, id, FakeBook())
        val a = ctl.setup().windowFocusChanged(true).get(); Reading.settle(a)
        ctl.pause(); idle(500)
        assertTrue("left for another screen of the app: it lingers", zen.active)
        ctx.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF)); idle()
        assertFalse("the screen off: ended", zen.active)
        assertEquals(listOf("on", "off"), zen.calls)
        // the watch went with it: a later screen off, or the linger's end, asks nothing more
        ctx.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF)); idle(Quiet.LINGER_MS + 100)
        assertEquals(listOf("on", "off"), zen.calls)
        // and a trip back in time (no screen off) still keeps it on without a switch off and on
        ctl.resume(); ctl.pause(); idle(500); ctl.resume(); idle(Quiet.LINGER_MS * 2)
        assertEquals(listOf("on", "off", "on"), zen.calls)
        ctx.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF)); idle()
        assertEquals("no watch while the book is in front", listOf("on", "off", "on"), zen.calls)
        ctl.pause().stop().destroy(); idle(Quiet.LINGER_MS + 100)
    }

    /**
     * An update of the app (adb install -r) or a reboot with a book open ended the process, and nothing started it again:
     * Do Not Disturb stayed on until the app was next opened. Either now starts it, and its start switches the rule off.
     */
    @Test fun quietLeftOnByAnUpdateOrARebootEndsWithoutOpeningTheApp() {
        Prefs(ctx).quietWhileReading = true; zen.granted = true
        for (action in listOf(Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_BOOT_COMPLETED)) {
            Quiet.reset(); zen.calls.clear(); zen.exists = true; zen.active = true   // a new process, the rule left on
            ctx.sendBroadcast(Intent(action).setPackage(ctx.packageName)); idle()
            assertFalse(action, zen.active)
            assertEquals(action, listOf("off"), zen.calls)
        }
    }

    /** A boot broadcast that comes after a book has been opened (it can be late on a busy start) leaves that book's quiet on. */
    @Test fun aLateBootBroadcastLeavesTheBooksQuietOn() {
        Prefs(ctx).quietWhileReading = true; zen.granted = true
        Quiet.appStarted(ctx)   // the process's start, as ReaderApp
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        val ctl = Reading.controller(ctx, id, FakeBook())
        val a = ctl.setup().windowFocusChanged(true).get(); Reading.settle(a)
        ctx.sendBroadcast(Intent(Intent.ACTION_BOOT_COMPLETED).setPackage(ctx.packageName)); idle()
        assertTrue(zen.active)
        assertEquals(listOf("off", "on"), zen.calls)
        ctl.pause(); idle(Quiet.LINGER_MS + 100)
        assertFalse(zen.active)
    }

    /**
     * The receiver that an update or a reboot starts is off unless the setting is on: with the setting off (the default)
     * nothing starts the app, as before. It follows the switch in Settings, and a setting changed any other way (a restore)
     * at the app's next start.
     */
    @Test fun theRestartReceiverIsOnlyOnWithTheSetting() {
        val pm = ctx.packageManager; val c = ComponentName(ctx, QuietReceiver::class.java)
        assertFalse("off in the manifest", pm.getReceiverInfo(c, PackageManager.MATCH_DISABLED_COMPONENTS).enabled)
        assertTrue(pm.queryBroadcastReceivers(Intent(Intent.ACTION_BOOT_COMPLETED).setPackage(ctx.packageName), PackageManager.MATCH_DISABLED_COMPONENTS).any { it.activityInfo.name == QuietReceiver::class.java.name })
        assertTrue(pm.queryBroadcastReceivers(Intent(Intent.ACTION_MY_PACKAGE_REPLACED).setPackage(ctx.packageName), PackageManager.MATCH_DISABLED_COMPONENTS).any { it.activityInfo.name == QuietReceiver::class.java.name })
        Quiet.appStarted(ctx)
        assertEquals("the setting off: left as the manifest has it", PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, pm.getComponentEnabledSetting(c))

        zen.granted = true
        val ctl = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        clickText(ctl.get().window.decorView, "Quiet while reading")
        assertTrue(Prefs(ctx).quietWhileReading)
        assertEquals("on with the setting", PackageManager.COMPONENT_ENABLED_STATE_ENABLED, pm.getComponentEnabledSetting(c))
        clickText(ctl.get().window.decorView, "Quiet while reading")
        assertFalse(Prefs(ctx).quietWhileReading)
        assertEquals("off with it", PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, pm.getComponentEnabledSetting(c))

        Prefs(ctx).quietWhileReading = true   // put back by a restore, not through the switch
        Quiet.reset(); Quiet.appStarted(ctx)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, pm.getComponentEnabledSetting(c))
        Prefs(ctx).quietWhileReading = false
        Quiet.reset(); Quiet.appStarted(ctx)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, pm.getComponentEnabledSetting(c))
    }

    /** Off (the default), or on without the access: nothing is asked of Do Not Disturb at all. */
    @Test fun quietOffOrWithoutAccessTouchesNothing() {
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        zen.granted = true
        val first = Reading.controller(ctx, id, FakeBook())
        first.setup(); Reading.settle(first.get()); first.pause(); idle(Quiet.LINGER_MS + 100); first.stop().destroy()
        Prefs(ctx).quietWhileReading = true; zen.granted = false   // the access taken back in Android's settings
        val second = Reading.controller(ctx, id, FakeBook())
        second.setup(); Reading.settle(second.get()); second.pause(); idle(Quiet.LINGER_MS + 100); second.stop().destroy()
        assertTrue(zen.calls.toString(), zen.calls.isEmpty())
    }

    /** The app died with a book in front: its next start switches the rule off, so the device is never left silenced. */
    @Test fun quietLeftOnByADeadAppEndsAtTheNextStart() {
        Prefs(ctx).quietWhileReading = true; zen.granted = true; zen.exists = true; zen.active = true
        Quiet.appStarted(ctx)
        assertFalse(zen.active)
        assertEquals(listOf("off"), zen.calls)
    }

    /** The Libby window is a book in front too. */
    @Config(sdk = [35], shadows = [FakeLibbyWebView::class])
    @Test fun quietHoldsInTheLibbyWindow() {
        Prefs(ctx).quietWhileReading = true; zen.granted = true
        val ctl = FakeLibby.open(ctx)
        assertTrue(zen.active)
        ctl.pause(); idle(Quiet.LINGER_MS + 100)
        assertFalse(zen.active)
        assertEquals(listOf("on", "off"), zen.calls)
    }

    /**
     * The rule the app keeps: alarms (BookedClock's ring) and media through; calls, messages, conversations, reminders,
     * events, system sounds and priority channels held, with no heads-up card or full-screen notice for them, while they
     * still wait in the shade. Its settings page is the app's Settings.
     */
    @Test fun quietsRuleLetsAlarmsThroughAndHoldsTheRest() {
        val r: AutomaticZenRule = Quiet.rule(ctx)
        assertEquals(Quiet.CONDITION, r.conditionId)
        assertEquals(NotificationManager.INTERRUPTION_FILTER_PRIORITY, r.interruptionFilter)
        assertEquals(ComponentName(ctx, SettingsActivity::class.java), r.configurationActivity)
        assertEquals(AutomaticZenRule.TYPE_IMMERSIVE, r.type)
        assertTrue(r.isEnabled)
        val p = r.zenPolicy!!
        assertEquals("alarms ring", ZenPolicy.STATE_ALLOW, p.priorityCategoryAlarms)
        assertEquals(ZenPolicy.STATE_ALLOW, p.priorityCategoryMedia)
        for ((what, state) in listOf("messages" to p.priorityCategoryMessages, "calls" to p.priorityCategoryCalls, "conversations" to p.priorityCategoryConversations,
            "reminders" to p.priorityCategoryReminders, "events" to p.priorityCategoryEvents, "system" to p.priorityCategorySystem, "repeat callers" to p.priorityCategoryRepeatCallers,
            "priority channels" to p.priorityChannelsAllowed))
            assertEquals("$what held", ZenPolicy.STATE_DISALLOW, state)
        assertEquals("no heads-up card over the page", ZenPolicy.STATE_DISALLOW, p.visualEffectPeek)
        assertEquals(ZenPolicy.STATE_DISALLOW, p.visualEffectFullScreenIntent)
        assertEquals("still in the shade afterwards", ZenPolicy.STATE_ALLOW, p.visualEffectNotificationList)
    }

    /** On the device's own NotificationManager: the rule is made once, and taken away when the setting goes off. */
    @Test fun quietKeepsOneRuleOnAndroidsSide() {
        Quiet.zenFor = null
        val nm = ctx.getSystemService(NotificationManager::class.java)
        shadowOf(nm).setNotificationPolicyAccessGranted(true)
        Prefs(ctx).quietWhileReading = true
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        val ctl = Reading.controller(ctx, id, FakeBook())
        ctl.setup(); Reading.settle(ctl.get())
        ctl.pause(); ctl.resume(); ctl.pause(); idle(Quiet.LINGER_MS + 100)
        assertEquals("one rule, the app's", listOf(Quiet.CONDITION), nm.automaticZenRules.values.map { it.conditionId })
        assertEquals("switched on with the book, off after it, once each", listOf("quiet while reading: on", "quiet while reading: off"), ShadowLog.getLogsForTag("Quiet").map { it.msg })
        Quiet.switchedOff(ctx)
        assertTrue(nm.automaticZenRules.isEmpty())
        ctl.stop().destroy()
    }

    // ------------------------------------------------------------------ Keep the page on (O-4)

    private fun keptOn(w: android.view.Window) = w.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0

    /** The system's timeout by default; with 20 minutes, on from the last touch or key for that long, and never paused. */
    @Test fun keepThePageOnFromTheLastTouch() {
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        val plain = Reading.open(ctx, id, FakeBook())
        plain.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_DOWN)); Reading.settle(plain)
        assertFalse("System timeout, as before", keptOn(plain.window))
        plain.finish()

        Prefs(ctx).keepPageOnMinutes = 20
        val ctl = Reading.controller(ctx, id, FakeBook())
        val a = ctl.setup().windowFocusChanged(true).get(); Reading.settle(a)
        assertTrue("on from the book's opening", keptOn(a.window))
        idle(19 * 60_000L)
        val t = SystemClock.uptimeMillis()
        a.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 10f, 900f, 0))
        a.dispatchTouchEvent(MotionEvent.obtain(t, t + 50, MotionEvent.ACTION_UP, 10f, 900f, 0)); Reading.settle(a)
        idle(19 * 60_000L)
        assertTrue("a touch starts the 20 minutes again", keptOn(a.window))
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_DOWN)); Reading.settle(a)
        idle(20 * 60_000L - 1_000L)
        assertTrue("and a side-button turn", keptOn(a.window))
        idle(2_000L)
        assertFalse("20 minutes after the last: the system's timeout again", keptOn(a.window))
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_DOWN)); Reading.settle(a)
        assertTrue(keptOn(a.window))
        ctl.pause()
        assertFalse("lifted as the book leaves the front", keptOn(a.window))
    }

    @Config(sdk = [35], shadows = [FakeLibbyWebView::class])
    @Test fun keepThePageOnInTheLibbyWindow() {
        Prefs(ctx).keepPageOnMinutes = 30
        val ctl = FakeLibby.open(ctx)
        val a = ctl.get()
        assertTrue(keptOn(a.window))
        idle(29 * 60_000L)
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_DOWN)); a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_PAGE_DOWN))
        idle(29 * 60_000L)
        assertTrue("a turn starts the minutes again", keptOn(a.window))
        idle(2 * 60_000L)
        assertFalse(keptOn(a.window))
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_DOWN)); assertTrue(keptOn(a.window))
        ctl.pause()
        assertFalse(keptOn(a.window))
    }

    // ------------------------------------------------------------------ the clock with page turns (O-7)

    /**
     * Every minute by default; With page turns, the page at rest is left alone and the next page, or the menu, draws the
     * line. (What the line says is drawn afresh each time, a new set of texts: the tests' clock does not move the wall
     * clock, so the drawing is what is watched.)
     */
    @Test fun theClockWithPageTurnsWaitsForThePage() {
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        val a = Reading.open(ctx, id, FakeBook())
        val page = all(a.window.decorView).filterIsInstance<PageView>().single()
        val first = a.statusUpdates
        idle(61_000)
        assertTrue("every minute, as before (the same texts draw nothing new: the tests' clock stands still)", a.statusUpdates > first)

        Prefs(ctx).clockWithTurns = true
        val atRest = page.statusTexts
        idle(3 * 61_000L)
        assertSame("with page turns: the page at rest is left alone", atRest, page.statusTexts)
        a.onKeyDown(KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_DOWN)); Reading.settle(a)
        assertNotSame("the next page draws it", atRest, page.statusTexts)
        idle(61_000)
        val stale = a.statusUpdates
        a.onKeyDown(KeyEvent.KEYCODE_MENU, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU))
        assertTrue("and the menu as it opens, when a minute has gone by", a.statusUpdates > stale)
        assertEquals(StatusLayout.clockText(), page.statusTexts[StatusItem.CLOCK])
    }

    @Config(sdk = [35], shadows = [FakeLibbyWebView::class])
    @Test fun theClockWithPageTurnsInTheLibbyWindow() {
        Prefs(ctx).clockWithTurns = true
        val a = FakeLibby.open(ctx).get()
        val page = all(a.window.decorView).filterIsInstance<PageView>().first()
        val atRest = page.statusTexts
        idle(3 * 61_000L)
        assertSame("the page at rest is left alone", atRest, page.statusTexts)
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_DOWN)); a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_PAGE_DOWN))
        idle(2_000)
        assertNotSame("the next page draws it", atRest, page.statusTexts)
        Prefs(ctx).clockWithTurns = false
        a.armClock()   // what the status sheet's close does: the tick stops itself while it has nothing to draw
        val drawn = a.statusUpdates
        idle(61_000)
        assertTrue("every minute, as before", a.statusUpdates > drawn)
    }

    // ------------------------------------------------------------------ the system's night mode (O-6)

    private fun night(c: Configuration) = Configuration(c).apply { uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES }

    /** With nothing chosen (System default, 0.1.5) the system's Dark theme rebuilds the page in the other palette, at its place. */
    @Test fun aSystemNightModeSwitchTurnsTheBookDarkAtItsPlace() {
        val id = Reading.addBook(ctx, page = 20, pages = 28, anchor = FakeBook.run(2180, 2187))
        val fake = FakeBook()
        val ctl = Reading.controller(ctx, id, fake)
        com.bookedos.reader.ui.ReaderActivity.openBook = { _, _ -> fake }
        val a = ctl.setup().windowFocusChanged(true).get(); Reading.settle(a)
        assertFalse(com.bookedos.reader.ui.Design.dark)
        ctl.configurationChange(night(a.resources.configuration)); Reading.settle(a); val b = ctl.get(); Reading.settle(b)
        assertNotSame("built again", a, b)
        assertTrue(com.bookedos.reader.ui.Design.dark)
        assertEquals(20 to 28, b.place)
    }

    /** Light or Dark chosen: Battery Saver's dark theme, or the system's, leaves the book open where it is. */
    @Test fun aSystemNightModeSwitchKeepsTheBookOpen() {
        Prefs(ctx).theme = Prefs.THEME_LIGHT
        val id = Reading.addBook(ctx, page = 20, pages = 28, anchor = FakeBook.run(2180, 2187))
        var opens = 0
        val fake = FakeBook()
        val ctl = Reading.controller(ctx, id, fake)
        com.bookedos.reader.ui.ReaderActivity.openBook = { _, _ -> opens++; fake }
        val a = ctl.setup().windowFocusChanged(true).get(); Reading.settle(a)
        val panel = mutableListOf<Any>(); PanelClean.sink = { _, _, q -> panel += q }
        val layouts = fake.layouts.get()
        ctl.configurationChange(night(a.resources.configuration)); Reading.settle(a)
        assertSame("the same screen, not a new one", a, ctl.get())
        assertEquals(1, opens)
        assertEquals("nothing laid out again", layouts, fake.layouts.get())
        assertEquals(20 to 28, a.place)
        assertTrue(panel.isEmpty())
    }

    @Config(sdk = [35], shadows = [FakeLibbyWebView::class])
    @Test fun aSystemNightModeSwitchLeavesTheLibbyWindowAlone() {
        Prefs(ctx).theme = Prefs.THEME_LIGHT      // chosen; with System default it takes the other palette in place
        val ctl = FakeLibby.open(ctx)
        val a = ctl.get()
        ctl.configurationChange(night(a.resources.configuration)); idle(LibbyReadActivity.REFLOW_MS + 500)
        assertSame("Libby's reader is not loaded again", a, ctl.get())
        assertTrue("nothing laid out or cleaned: ${ShadowLog.getLogsForTag("LibbyRead").map { it.msg }}", ShadowLog.getLogsForTag("LibbyRead").none { it.msg.startsWith("clean") })
        assertTrue(FakeLibby.scripts.none { it.startsWith("where(") })
        // a real resize still lays the page out again and cleans once
        val day = Configuration(a.resources.configuration).apply { uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_NO }
        assertTrue(LibbyReadActivity.onlyNightMode(day, night(day)))
        assertFalse(LibbyReadActivity.onlyNightMode(day, Configuration(day).apply { screenWidthDp -= 100 }))
        assertFalse("night mode with a turn is a turn", LibbyReadActivity.onlyNightMode(day, night(day).apply { orientation = if (orientation == Configuration.ORIENTATION_LANDSCAPE) Configuration.ORIENTATION_PORTRAIT else Configuration.ORIENTATION_LANDSCAPE }))
    }

    // ------------------------------------------------------------------ the top bar under the edge strip (O-8)

    /** "Return to home" starts below E-Ink Settings' 36 dp edge strip, which takes every touch along the top. */
    @Test fun returnToHomeIsBelowTheEdgeStrip() {
        val id = Reading.addBook(ctx, page = 3, pages = 28)
        val a = Reading.open(ctx, id, FakeBook())
        a.onKeyDown(KeyEvent.KEYCODE_MENU, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU)); idle(100)
        assertBelowTheStrip(a.window.decorView)
    }

    @Config(sdk = [35], shadows = [FakeLibbyWebView::class])
    @Test fun returnToHomeIsBelowTheEdgeStripInTheLibbyWindow() {
        val a = FakeLibby.open(ctx).get()
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU)); idle(100)
        assertBelowTheStrip(a.window.decorView)
    }

    private fun assertBelowTheStrip(root: View) {
        root.measure(View.MeasureSpec.makeMeasureSpec(1264, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1680, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 1264, 1680)
        val label = all(root).first { it is TextView && it.text.toString() == "Return to home" && it.isShown }
        val back = (label.parent as ViewGroup).getChildAt(0)
        for (v in listOf(label, back)) {
            val xy = IntArray(2); v.getLocationInWindow(xy)
            assertTrue("${v.javaClass.simpleName} at ${xy[1]} px, the strip ends at ${Design.dp(ctx, 36f)}", xy[1] >= Design.dp(ctx, 36f))
        }
        val bar = label.parent as View; val xy = IntArray(2); bar.getLocationInWindow(xy)
        assertEquals("the bar starts TOP_CLEAR_DP down", Design.dp(ctx, Design.TOP_CLEAR_DP), xy[1])
    }
}

/** What LibbyReadTest puts back after a Libby window, for other test classes that open one. */
object LibbyReadTestSupport {
    fun putBack(ctx: android.content.Context) {
        com.bookedos.reader.plugin.libby.LibbyPlugin.http = { com.bookedos.reader.plugin.libby.UrlHttp(com.bookedos.reader.plugin.libby.LibbyPlugin.USER_AGENT) }
        com.bookedos.reader.plugin.libby.LibbyStore(ctx).identity = ""
    }
}
