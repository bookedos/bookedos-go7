// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.weather

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bookedos.weather.core.WidgetUpdates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The widget job: only while a widget is placed, and on an unmetered network only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WidgetJobTest {
    private lateinit var ctx: Context
    private val js get() = ctx.getSystemService(JobScheduler::class.java)
    private val periodic get() = js.getPendingJob(WidgetJob.PERIODIC)
    private val once get() = js.getPendingJob(WidgetJob.ONCE)

    @Before fun setUp() { ctx = ApplicationProvider.getApplicationContext(); Weather.resetForTest(ctx) }

    private fun place() = shadowOf(AppWidgetManager.getInstance(ctx)).createWidget(SmallWidget::class.java, R.layout.widget_small)

    @Test fun noWidgetNoJob() {
        WidgetJob.sync(ctx)
        assertNull(periodic); assertNull(once)
    }

    @Test fun aPlacedWidgetIsUpdatedOnAnUnmeteredNetworkOnly() {
        place(); WidgetJob.sync(ctx); WidgetJob.soon(ctx)
        assertEquals(JobInfo.NETWORK_TYPE_UNMETERED, periodic!!.networkType)
        assertEquals(3_600_000L, periodic!!.intervalMillis)
        assertEquals(JobInfo.NETWORK_TYPE_UNMETERED, once!!.networkType)
        Weather.setWidgetUpdates(WidgetUpdates.OFF)
        assertNull(periodic); assertNull(once)
    }

    /** One scheduled by 1.1.7 (any network) is replaced, not left alone for having the right interval. */
    @Test fun aJobOnAnyNetworkIsReplaced() {
        place(); js.cancelAll()
        js.schedule(JobInfo.Builder(WidgetJob.PERIODIC, ComponentName(ctx, WidgetJob::class.java)).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPeriodic(3_600_000L).build())
        WidgetJob.sync(ctx)
        assertEquals(JobInfo.NETWORK_TYPE_UNMETERED, periodic!!.networkType)
    }
}
