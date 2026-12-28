// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import java.io.File

/** The daily check: what it waits for, and when it asks the engine to keep Google's own OS updater off. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CheckJobTest {
    private val DAY = 24L * 60 * 60 * 1000
    private lateinit var ctx: Context
    private val js get() = ctx.getSystemService(JobScheduler::class.java)
    private val requests get() = File(ctx.createDeviceProtectedStorageContext().filesDir, "requests")

    @Before fun setUp() { ctx = ApplicationProvider.getApplicationContext(); requests.deleteRecursively() }

    private fun playServices(system: Boolean) = shadowOf(ctx.packageManager).installPackage(PackageInfo().apply {
        packageName = "com.google.android.gms"
        applicationInfo = ApplicationInfo().apply { packageName = "com.google.android.gms"; flags = if (system) ApplicationInfo.FLAG_SYSTEM else 0 }
    })

    /** One run of the job, and what it asked the engine for. */
    private fun run(): List<String> {
        val job = Robolectric.buildService(CheckJob::class.java).create().get()
        job.onStartJob(Shadow.newInstanceOf(JobParameters::class.java))
        val until = System.currentTimeMillis() + 10_000
        while (!shadowOf(job).isJobFinished && System.currentTimeMillis() < until) Thread.sleep(20)
        assertTrue("the job ended", shadowOf(job).isJobFinished)
        return requests.listFiles().orEmpty().map { it.readText() }
    }

    @Test fun onceADayOnWifiWithTheBatteryNotLow() {
        CheckJob.schedule(ctx)
        val j = js.allPendingJobs.single()
        assertEquals(DAY, j.intervalMillis); assertEquals(JobInfo.NETWORK_TYPE_UNMETERED, j.networkType)
        assertTrue(j.isRequireBatteryNotLow); assertTrue(j.isPersisted)
    }

    @Test fun aJobKeptFromBeforeGetsTheBatteryConditionOnce() {
        fun kept(days: Int, battery: Boolean) = js.schedule(JobInfo.Builder(1, ComponentName(ctx, CheckJob::class.java)).setPeriodic(days * DAY)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED).setRequiresBatteryNotLow(battery).setPersisted(true).build())
        kept(1, battery = false)
        CheckJob.schedule(ctx)
        assertTrue(js.allPendingJobs.single().isRequireBatteryNotLow)
        kept(2, battery = true)                                          // told apart by its interval
        CheckJob.schedule(ctx)
        assertEquals("one with the condition is left alone", 2 * DAY, js.allPendingJobs.single().intervalMillis)
    }

    @Test fun withoutGooglesUpdaterTheEngineIsNotStarted() {
        assertFalse(CheckJob.googleUpdater(ctx))
        assertEquals(emptyList<String>(), run())
    }

    @Test fun microgInstalledByThePersonIsNotGooglesUpdater() {
        playServices(system = false)
        assertFalse(CheckJob.googleUpdater(ctx))
        assertEquals(emptyList<String>(), run())
    }

    @Test fun withPlayServicesBuiltInTheEngineIsAsked() {
        playServices(system = true)
        assertTrue(CheckJob.googleUpdater(ctx))
        val asked = run()
        assertEquals(1, asked.size); assertTrue(asked[0], "\"daily\"" in asked[0])
    }
}
