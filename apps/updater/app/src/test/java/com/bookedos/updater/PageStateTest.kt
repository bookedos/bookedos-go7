// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** The page's precedence and wording (agreed design, contract 3 and 4), without views. */
class PageStateTest {
    private fun input(
        status: Map<String, Any?>? = mapOf("state" to "idle"),
        channel: Boolean = true,
        offered: String? = null,
        notes: String? = null,
        phase: Phase = Phase.IDLE,
        percent: Int = 0,
        checkedAt: Long = 0,
        message: String? = null,
        workingOn: String? = null,
        test: String? = null,
    ) = PageState.Companion.Input(status, "0.0.2", 2026111501, channel, test, offered, 134_217_728, notes, phase, percent, workingOn, message, checkedAt, Locale.US)

    private val history = listOf(
        mapOf("name" to "0.0.1", "at" to "2026-11-14T10:00:00Z", "result" to "interrupted"),
        mapOf("name" to "0.0.2", "at" to "2026-11-15T10:00:00Z", "result" to "installed", "notes" to "- Faster pages"),
    )

    @Test fun noChannel() {
        val s = PageState.of(input(channel = false))
        assertEquals("Updates are not set up", s.heading)
        assertNull(s.action)
    }

    @Test fun neverCheckedStillOffersTheCheck() {
        val s = PageState.of(input(checkedAt = 0))
        assertEquals("Check for updates", s.heading)
        assertEquals(MainAction.CHECK, s.action)
        assertEquals("Check now", s.actionLabel)
    }

    @Test fun upToDateNamesTheVersionAndWhenItLooked() {
        val at = 1_763_200_000_000
        val s = PageState.of(input(checkedAt = at).copy(now = at + 1000))
        assertEquals("You're up to date", s.heading)
        assertEquals("Version 0.0.2", s.lines[0])
        assertTrue(s.lines[1], s.lines[1].startsWith("Checked today at "))
        assertTrue(PageState.of(input(checkedAt = at).copy(now = at + 5L * 86_400_000)).lines[1].startsWith("Checked Nov 1"))
        assertEquals(MainAction.CHECK, s.action)
        assertTrue("nothing to do, so nothing filled", !s.actionFilled)
    }

    @Test fun availableIsOneMessageAndOneButton() {
        val s = PageState.of(input(offered = "0.0.3", notes = "- One\n- Two"))
        assertEquals("Update available", s.heading)
        assertEquals(listOf("Version 0.0.3, 128 MB", "You'll need to restart."), s.lines)
        assertEquals("• One\n• Two", s.notes)
        assertEquals("BookedOS 0.0.3", s.notesName)
        assertEquals(MainAction.INSTALL, s.action)
        assertTrue(s.actionFilled)
        assertNull(s.progress)
    }

    @Test fun downloadingRoundsDownToTens() {
        val s = PageState.of(input(offered = "0.0.3", phase = Phase.DOWNLOADING, percent = 47))
        assertEquals("Downloading 40%", s.heading)
        assertEquals(40, s.progress)
        assertNull(s.action)
        assertNull("no notes while it works", s.notes)
    }

    @Test fun installingSaysHowFarItIsAndTheTimeLeft() {
        val s = PageState.of(input(offered = "0.0.3", phase = Phase.INSTALLING, percent = 47).copy(minutesLeft = 12))
        assertEquals("Installing 45%", s.heading)
        assertEquals(45, s.progress)
        assertEquals("About 12 minutes left.", s.lines[0])
        assertEquals("You can keep reading or turn the screen off.", s.lines[1])
        assertNull(s.action)
        // before the engine can tell the time, the size says which kind of wait it is
        fun wait(size: Long) = PageState.of(input(offered = "0.0.3", phase = Phase.INSTALLING).copy(offeredSize = size)).lines[0]
        assertEquals("This can take a few minutes.", wait(17_298_218))
        assertEquals("This can take up to 45 minutes.", wait(859_146_094))
        assertEquals("Installing", PageState.of(input(offered = "0.0.3", phase = Phase.INSTALLING)).heading)
        assertEquals("About 1 minute left.", PageState.of(input(offered = "0.0.3", phase = Phase.DOWNLOADING, percent = 80).copy(minutesLeft = 1)).lines[0])
    }

    @Test fun installingAfterTheProcessCameBack() {
        val s = PageState.of(input(phase = Phase.INSTALLING, workingOn = "0.0.3"))
        assertEquals("Installing", s.heading)
        assertEquals("This can take a while.", s.lines[0])
        assertNull(s.action)
    }

    @Test fun readyToRestart() {
        val s = PageState.of(input(status = mapOf("state" to "restart", "pending" to mapOf("name" to "0.0.3", "notes" to "- New")), offered = "0.0.3"))
        assertEquals("Restart to finish", s.heading)
        assertEquals(listOf("Version 0.0.3 is ready."), s.lines)
        assertEquals(MainAction.RESTART, s.action)
    }

    @Test fun rolledBackComesFirstAndAsksForOk() {
        val st = mapOf("state" to "restart", "pending" to mapOf("name" to "0.0.3"), "rolled_back" to mapOf("name" to "0.0.3", "reason" to "not well"))
        val s = PageState.of(input(status = st, phase = Phase.CHECKING))
        assertEquals("Update undone", s.heading)
        assertEquals(listOf("Your device is fine.", "Version 0.0.2 is still installed."), s.lines)
        assertEquals(MainAction.ACK, s.action)
        val i = PageState.of(input(status = mapOf("rolled_back" to mapOf("name" to "0.0.3", "reason" to "interrupted"))))
        assertEquals("Update interrupted", i.heading)
    }

    @Test fun anUndoneUpdateSaysWhatTheStartWasMissing() {
        val st = mapOf("rolled_back" to mapOf("name" to "1.1.10", "reason" to "health"), "unwell" to mapOf("why" to "epdbridge is restarting"))
        assertEquals("What it found: epdbridge is restarting.", PageState.of(input(status = st)).lines.last())
        // a start that never got as far as the check (the early guard undid it) has no words of its own
        val early = mapOf("rolled_back" to mapOf("name" to "1.1.10", "reason" to "starts"), "unwell" to mapOf("why" to "epdbridge is restarting"))
        assertEquals(2, PageState.of(input(status = early)).lines.size)
        assertEquals(2, PageState.of(input(status = mapOf("rolled_back" to mapOf("name" to "1.1.10", "reason" to "health")))).lines.size)
    }

    @Test fun confirmingHasNoAction() {
        val s = PageState.of(input(status = mapOf("state" to "confirming", "pending" to mapOf("name" to "0.0.3"))))
        assertEquals("Finishing the update", s.heading)
        assertNull(s.action)
    }

    @Test fun pastUpdatesAreNewestFirst() {
        val s = PageState.of(input(status = mapOf("state" to "idle", "history" to history), checkedAt = 1))
        assertEquals(listOf("0.0.2", "0.0.1"), s.history.map { it.name })
        assertEquals(listOf("Installed", "Interrupted"), s.history.map { it.result })
        assertEquals("• Faster pages", s.history[0].notes)
        assertNull(s.history[1].notes)
    }

    @Test fun unreadableDateSaysSo() {
        val s = PageState.of(input(status = mapOf("history" to listOf(mapOf("name" to "0.0.1", "at" to "yesterday", "result" to "installed")))))
        assertEquals("Date unavailable", s.history[0].date)
    }

    @Test fun anErrorIsTheMessageAndTheButtonTriesAgain() {
        val low = PageState.of(input(offered = "0.0.3", message = "Charge to 30% or plug in, then install."))
        assertEquals("Charge your device", low.heading)
        assertEquals(listOf("Charge to 30% or plug in, then install."), low.lines)
        assertEquals(MainAction.INSTALL, low.action)
        assertEquals("Download and install", low.actionLabel)
        // a check that failed never says "up to date"
        val off = PageState.of(input(checkedAt = 1, message = "The update server could not be reached"))
        assertEquals("No connection", off.heading)
        assertEquals(MainAction.CHECK, off.action)
        assertEquals("Try again", off.actionLabel)
        val other = PageState.of(input(offered = "0.0.3", message = "The downloaded update does not match the update list"))
        assertEquals("That did not work", other.heading)
        assertEquals(listOf("The downloaded update does not match the update list."), other.lines)
        assertEquals(MainAction.INSTALL, other.action)
    }

    @Test fun anErrorNeverHidesAStateOfTheEngine() {
        val s = PageState.of(input(status = mapOf("state" to "restart", "pending" to mapOf("name" to "0.0.3")), message = "The update service did not answer"))
        assertEquals("Restart to finish", s.heading)
        assertEquals("The update service did not answer.", s.lines.last())
        assertEquals(MainAction.RESTART, s.action)
    }

    @Test fun testChannelOnlyWhenGiven() {
        assertNull(PageState.of(input()).testChannel)
        assertEquals("http://127.0.0.1:8765/test/", PageState.of(input(test = "http://127.0.0.1:8765/test/")).testChannel)
    }
}
