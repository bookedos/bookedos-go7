// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.inknotes

import android.os.Looper
import android.util.Log
import com.bookedos.inknotes.ui.LatestOnly
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The library's search runs off the screen's thread, and only the newest answer is shown (2026-09-26). */
@RunWith(RobolectricTestRunner::class)
class LatestOnlyTest {

    /** Anything that escapes the work onto the thread, which on the device would end the app. */
    private val escaped = Collections.synchronizedList(ArrayList<Throwable>())
    private val pool = Executors.newSingleThreadExecutor { r ->
        Thread(r).apply { setUncaughtExceptionHandler { _, e -> escaped.add(e) } }
    }
    private val runner = LatestOnly(pool)

    /** Let the worker finish, then let the main thread run what it was handed. */
    private fun settle() {
        pool.shutdown()
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun `the work runs off the main thread and the answer comes back on it`() {
        val main = Thread.currentThread()
        var workedOn: Thread? = null
        var deliveredOn: Thread? = null
        runner.submit({ workedOn = Thread.currentThread(); 42 }) { deliveredOn = Thread.currentThread(); assertEquals(42, it) }
        settle()
        assertNotSame(main, workedOn)
        assertEquals(main, deliveredOn)
    }

    @Test fun `an answer overtaken by a newer search is not shown`() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val shown = ArrayList<String>()
        runner.submit({ started.countDown(); release.await(5, TimeUnit.SECONDS); "old" }) { shown.add(it) }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        runner.submit({ "new" }) { shown.add(it) }
        release.countDown()
        settle()
        assertEquals(listOf("new"), shown)
    }

    @Test fun `a search queued behind a newer one is not even run`() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ran = ArrayList<String>()
        runner.submit({ started.countDown(); release.await(5, TimeUnit.SECONDS); synchronized(ran) { ran.add("first") } }) {}
        assertTrue(started.await(5, TimeUnit.SECONDS))   // or, on a busy machine, the first is overtaken before it starts
        runner.submit({ synchronized(ran) { ran.add("second") } }) {}
        runner.submit({ synchronized(ran) { ran.add("third") } }) {}
        release.countDown()
        settle()
        assertEquals(listOf("first", "third"), ran)
    }

    @Test fun `a search that fails shows nothing, and the next search still runs`() {
        // a notebook deleted on the main thread while the search reads it (follow-up, 2026-09-26)
        val shown = ArrayList<String>()
        runner.submit<String>({ throw IllegalStateException("notebook gone mid-search") }) { shown.add(it) }
        pool.submit {}.get(5, TimeUnit.SECONDS)            // the failed search has finished on its thread
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("nothing is shown for a failed search", shown.isEmpty())
        assertTrue("the failure must not escape onto the thread: ${escaped.firstOrNull()}", escaped.isEmpty())
        assertEquals(listOf(Log.WARN), ShadowLog.getLogsForTag("InkNotes/search").map { it.type })
        runner.submit({ "next" }) { shown.add(it) }
        settle()
        assertEquals(listOf("next"), shown)
        assertTrue(escaped.isEmpty())
    }

    @Test fun `cancelling drops an answer still on its way`() {
        val shown = ArrayList<Int>()
        runner.submit({ 1 }) { shown.add(it) }
        runner.cancel()
        settle()
        assertTrue(shown.isEmpty())
    }
}
