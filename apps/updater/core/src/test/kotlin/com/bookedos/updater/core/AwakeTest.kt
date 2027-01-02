// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater.core

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AwakeTest {
    @get:Rule val tmp = TemporaryFolder()
    private val lock by lazy { File(tmp.root, "lock") }
    private val unlock by lazy { File(tmp.root, "unlock") }

    @Test fun heldWhileTheWorkRunsAndGivenBackAfter() {
        val out = Awake(lock, unlock).during {
            assertEquals("bookedos-update 600000000000", lock.readText())
            assertFalse(unlock.exists())
            7
        }
        assertEquals(7, out)
        assertEquals("bookedos-update", unlock.readText())
    }

    @Test fun givenBackWhenTheInstallFails() {
        try { Awake(lock, unlock).during { throw IllegalStateException("x") }; fail() } catch (_: IllegalStateException) {}
        assertEquals("bookedos-update", unlock.readText())
    }

    @Test fun renewedWhileItRunsAndNeverAfter() {
        Awake(lock, unlock, renewMs = 20).during { lock.delete(); val end = System.currentTimeMillis() + 5000; while (!lock.exists() && System.currentTimeMillis() < end) Thread.sleep(5); assertTrue(lock.exists()) }
        lock.delete(); Thread.sleep(100)
        assertFalse(lock.exists())
    }

    @Test fun noLockIsNoReasonToRefuse() {
        val none = File(tmp.root, "missing/lock")
        assertEquals(1, Awake(none, none).during { 1 })
    }
}
