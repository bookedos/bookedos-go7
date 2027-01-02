// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater

import android.app.Application
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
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
import org.robolectric.shadows.ShadowPowerManager

/** A download or install keeps the device awake, from its first moment to its last. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KeepGoingTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before fun start() { KeepGoing.resetForTest(); Work.resetForTest(); Work.initForTest(Updates(app), app); ShadowPowerManager.reset() }
    @After fun end() { Work.resetForTest(); KeepGoing.resetForTest() }

    @Test fun startsWithTheDownloadStaysForTheInstallAndEndsWithIt() {
        Work.setForTest(Phase.CHECKING)
        assertNull(shadowOf(app).nextStartedService)
        Work.setForTest(Phase.DOWNLOADING)
        assertEquals(KeepGoing::class.java.name, shadowOf(app).nextStartedService.component?.className)
        Work.setForTest(Phase.DOWNLOADING, percent = 40)
        Work.setForTest(Phase.INSTALLING)
        assertNull("started once", shadowOf(app).nextStartedService)
        assertNull("not ended between the two", shadowOf(app).nextStoppedService)
        Work.setForTest(Phase.IDLE, message = "The download stopped")
        assertNotNull(shadowOf(app).nextStoppedService)
    }

    @Test fun holdsTheLockTheDisplayServiceLooksForAndLetsGo() {
        val s = Robolectric.buildService(KeepGoing::class.java).create().startCommand(0, 1)
        val lock: PowerManager.WakeLock = ShadowPowerManager.getLatestWakeLock()
        assertTrue(lock.isHeld)
        assertEquals("bookedos-update", shadowOf(lock).tag)
        assertEquals(com.bookedos.updater.core.Awake.NAME, KeepGoing.LOCK)
        assertNotNull(shadowOf(s.get()).lastForegroundNotification)
        s.destroy()
        assertFalse(lock.isHeld)
    }
}
