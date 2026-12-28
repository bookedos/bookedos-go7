// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bookedos.reader.plugin.libby.LibbyKeepLinked
import com.bookedos.reader.plugin.libby.LibbyStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The daily look at the Libby link: scheduled only while there is a link, on an unmetered network. */
@RunWith(RobolectricTestRunner::class)
class LibbyKeepLinkedTest {
    private lateinit var ctx: Context
    private lateinit var store: LibbyStore
    private val js get() = ctx.getSystemService(JobScheduler::class.java)
    private val job get() = js.getPendingJob(LibbyKeepLinked.JOB_ID)

    @Before fun setUp() { ctx = ApplicationProvider.getApplicationContext(); store = LibbyStore(ctx); store.unlink(); js.cancelAll() }
    @After fun tearDown() { store.unlink() }

    /** The job as 0.1.3 left it, for everyone and on any network. */
    private fun old() = js.schedule(JobInfo.Builder(LibbyKeepLinked.JOB_ID, ComponentName(ctx, LibbyKeepLinked::class.java))
        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPeriodic(24 * 3_600_000L).setPersisted(true).build())

    @Test fun linkingSchedulesItAndUnlinkingTakesItAway() {
        store.identity = "a.b.c"
        val j = job!!
        assertEquals(JobInfo.NETWORK_TYPE_UNMETERED, j.networkType); assertEquals(24 * 3_600_000L, j.intervalMillis); assertTrue(j.isPersisted)
        assertTrue(store.swapIdentity("a.b.c", "d.e.f")); assertNotNull("a renewal keeps it", job)
        store.unlink()
        assertNull(job)
    }

    @Test fun startingWithoutALinkTakesAnOldJobAway() {
        old()
        LibbyKeepLinked.follow(ctx)                                      // what ReaderApp does at every start
        assertNull(job)
    }

    @Test fun startingWithALinkMovesAnOldJobToAnUnmeteredNetwork() {
        store.identity = "a.b.c"; old()
        LibbyKeepLinked.follow(ctx)
        assertEquals(JobInfo.NETWORK_TYPE_UNMETERED, job!!.networkType)
    }
}
