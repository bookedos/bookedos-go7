// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.feeds.sync

import android.app.AlarmManager
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.bookedos.feeds.MainActivity
import com.bookedos.feeds.Settings
import com.bookedos.feeds.data.Db
import com.bookedos.feeds.data.Store
import com.bookedos.feeds.sync.accounts.Service
import com.bookedos.feeds.ui.FeedScreen
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The refresh job and the Edition's alarm: there only while a feed or an account is, and on the network the setting allows. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BackgroundTest {
    private lateinit var ctx: Context
    private lateinit var store: Store
    private val now = 1_795_000_000_000L
    private val js get() = ctx.getSystemService(JobScheduler::class.java)
    private val refresh get() = js.getPendingJob(4101)
    private val edition get() = js.getPendingJob(4102)
    private val alarms get() = shadowOf(ctx.getSystemService(AlarmManager::class.java)).scheduledAlarms.size

    @Before fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        Db.resetForTest()
        MainActivity.backgroundAtStart = false
        Accounts.afterSave = {}
        store = Store(Db.get(ctx).writableDatabase)
    }
    @After fun tearDown() { Db.resetForTest(); Accounts.afterSave = { RefreshState.now(it, all = false) } }

    private fun hours(h: Int) = h * 3_600_000L
    private fun send(action: String) = EditionAlarm().onReceive(ctx, Intent(action))

    @Test fun openingFeedsWithNothingInItSchedulesNothing() {
        store.save("https://a.test/page", "A saved page", now)          // the Saved list is not a feed
        Robolectric.buildActivity(MainActivity::class.java).setup()
        assertFalse(store.hasSources()); assertNull(refresh); assertEquals(0, alarms)
    }

    @Test fun openingFeedsWithAFeedSchedulesBoth() {
        store.addFeed("https://a.test/feed", "A", now = now)
        Robolectric.buildActivity(MainActivity::class.java).setup()
        assertEquals(1, alarms)
        val j = refresh!!
        assertEquals("every six hours until another is picked", hours(6), j.intervalMillis)
        assertEquals(JobInfo.NETWORK_TYPE_UNMETERED, j.networkType)
        assertTrue(j.isRequireBatteryNotLow && j.isPersisted)
    }

    @Test fun theLastFeedGoingCancelsBoth() {
        val a = store.addFeed("https://a.test/feed", "A", now = now); val b = store.addFeed("https://b.test/feed", "B", now = now)
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        RefreshJob.edition(ctx)
        unsubscribe(act, a)
        assertNotNull(refresh); assertEquals(1, alarms)
        unsubscribe(act, b)
        assertTrue(store.feeds().isEmpty())
        assertNull(refresh); assertNull(edition); assertEquals(0, alarms)
    }

    @Test fun anAccountCountsAsAFeedDoes() {
        Service.Feedbin.save(ctx, mapOf("user" to "reader@example.org"))
        assertNull("no password yet: no account", refresh)
        Service.Feedbin.save(ctx, mapOf("password" to "secret"))
        assertNotNull(refresh); assertEquals(1, alarms)
        Service.Feedbin.signOut(ctx)
        assertNull(refresh); assertEquals(0, alarms)
    }

    @Test fun aPickedIntervalIsKept() {
        store.addFeed("https://a.test/feed", "A", now = now)
        Settings.put(ctx, "interval", 60)
        Background.follow(ctx)
        assertEquals(hours(1), refresh!!.intervalMillis)
        Settings.put(ctx, "interval", 0)
        Background.follow(ctx)
        assertNull("by hand", refresh); assertEquals("the Edition has its own switch", 1, alarms)
    }

    /** What 0.1.1 left behind, met at the first restart on this version. */
    @Test fun anHourlyJobFromBeforeGoesOrMovesToSixHours() {
        fun old() = js.schedule(JobInfo.Builder(4101, ComponentName(ctx, RefreshJob::class.java)).setPeriodic(hours(1))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED).setRequiresBatteryNotLow(true).setPersisted(true).build())
        old(); send(Intent.ACTION_BOOT_COMPLETED)
        assertNull("no feeds: gone", refresh); assertEquals(0, alarms)
        old(); store.addFeed("https://a.test/feed", "A", now = now); send(Intent.ACTION_BOOT_COMPLETED)
        assertEquals(hours(6), refresh!!.intervalMillis); assertEquals(1, alarms)
    }

    private fun article() {
        val f = store.addFeed("https://a.test/feed", "A", now = now)
        val id = store.save("https://a.test/1", "One", now)
        store.db.execSQL("UPDATE articles SET feed_id = ? WHERE id = ?", arrayOf<Any>(f, id))   // as if the feed had brought it
    }
    private fun issues() = store.db.rawQuery("SELECT COUNT(*) FROM editions", null).use { it.moveToFirst(); it.getInt(0) }
    private fun wifi(on: Boolean) {
        val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
        val c = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
        if (on) { shadowOf(c).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED); shadowOf(c).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) }
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, c)
    }

    @Test fun openingFeedsWithoutWifiMakesTheIssueAfterAWait() {
        article(); wifi(false); RefreshJob.edition(ctx)
        var waited = 0L
        assertTrue(EditionAlarm.makeOnOpen(ctx, sleep = { waited += it }))
        assertEquals("Wi-Fi gets its 20 seconds first", 20_000L, waited)
        assertEquals("made from what is stored", 1, issues())
    }

    @Test fun openingFeedsWithWifiLeavesTheIssueToItsFetch() {
        article(); wifi(false); RefreshJob.edition(ctx)
        var waited = 0L
        assertFalse(EditionAlarm.makeOnOpen(ctx, sleep = { waited += it; if (waited == 3_000L) wifi(true) }))
        assertEquals("only until Wi-Fi is back", 3_000L, waited); assertEquals(0, issues())
        js.cancel(4102)
        EditionAlarm.makeOnOpen(ctx, sleep = { throw AssertionError("no fetch waits: no wait") })
        assertEquals(1, issues())
    }

    @Test fun turningTheEditionOffTakesItsFetchAway() {
        store.addFeed("https://a.test/feed", "A", now = now)
        RefreshJob.edition(ctx); assertTrue("a restart keeps it", edition!!.isPersisted)
        Settings.put(ctx, "edition", false); EditionAlarm.schedule(ctx)
        assertNull(edition)
    }

    @Test fun theEditionsRefreshAsksForTheSameNetwork() {
        send("com.bookedos.feeds.EDITION")
        assertNull("nothing to read: no job", edition); assertEquals(0, alarms)
        store.addFeed("https://a.test/feed", "A", now = now)
        send("com.bookedos.feeds.EDITION")
        assertEquals(JobInfo.NETWORK_TYPE_UNMETERED, edition!!.networkType)
        assertEquals("a deadline would run it on any network", 0L, edition!!.maxExecutionDelayMillis)
        assertEquals("the next day's alarm is set", 1, alarms)
        Settings.put(ctx, "wifi_only", false)
        RefreshJob.schedule(ctx)                                         // as the switch in Settings does
        assertEquals(JobInfo.NETWORK_TYPE_ANY, edition!!.networkType); assertEquals(JobInfo.NETWORK_TYPE_ANY, refresh!!.networkType)
        Settings.put(ctx, "edition", false)
        js.cancel(4102); send("com.bookedos.feeds.EDITION")
        assertNull(edition); assertEquals(0, alarms)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Unsubscribe on the feed's page, then in the sheet that asks. */
    private fun unsubscribe(a: MainActivity, id: Long) {
        a.push(FeedScreen(a, id)); a.push(FeedScreen(a, id)); idle()     // two deep: it closes the page and the list under it
        repeat(2) { tapLast(a, "Unsubscribe"); idle() }
        assertNull(store.feed(id))
    }

    private fun tapLast(a: MainActivity, label: String) {
        fun all(v: View): List<View> = if (v is ViewGroup) (0 until v.childCount).flatMap { all(v.getChildAt(it)) } else listOf(v)
        var v: View? = all(a.window.decorView).last { it is TextView && it.text.toString() == label }
        while (v != null && !v.isClickable) v = v.parent as? View
        v!!.performClick()
    }
}
