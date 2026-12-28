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
        assertEquals("Not checked yet", s.heading)
        assertEquals(MainAction.CHECK, s.action)
    }

    @Test fun upToDate() {
        val s = PageState.of(input(checkedAt = 1_763_200_000_000))
        assertEquals("Your device is up to date", s.heading)
        assertTrue(s.lines.single().startsWith("Last checked "))
        assertEquals(MainAction.CHECK, s.action)
    }

    @Test fun availableShowsNotesAndInstall() {
        val s = PageState.of(input(offered = "0.0.3", notes = "- One\n- Two"))
        assertEquals("BookedOS 0.0.3 is available", s.heading)
        assertEquals("128.0 MB. A restart finishes it.", s.lines.single())
        assertEquals("• One\n• Two", s.notes)
        assertNull(s.summary)
        assertEquals(MainAction.INSTALL, s.action)
    }

    @Test fun downloadingRoundsDownToTens() {
        val s = PageState.of(input(offered = "0.0.3", phase = Phase.DOWNLOADING, percent = 47))
        assertEquals("Downloading 40%", s.heading)
        assertNull(s.action)
    }

    @Test fun installingSaysHowFarItIsAndTheTimeLeft() {
        val s = PageState.of(input(offered = "0.0.3", phase = Phase.INSTALLING, percent = 47).copy(minutesLeft = 12))
        assertEquals("Installing 45%", s.heading)
        assertEquals(listOf("BookedOS 0.0.3", "About 12 minutes left. Keep the device on."), s.lines)
        assertNull(s.action)
        // the engine has given a percent but cannot tell the time yet, or has said nothing (an older engine)
        assertEquals("This can take up to 45 minutes. Keep the device on.", PageState.of(input(offered = "0.0.3", phase = Phase.INSTALLING, percent = 5)).lines.last())
        assertEquals("Installing BookedOS 0.0.3", PageState.of(input(offered = "0.0.3", phase = Phase.INSTALLING)).heading)
        assertEquals("About 1 minute left.", PageState.of(input(offered = "0.0.3", phase = Phase.DOWNLOADING, percent = 80).copy(minutesLeft = 1)).lines.last())
    }

    @Test fun installingAfterTheProcessCameBackUsesTheMarkersName() {
        val s = PageState.of(input(phase = Phase.INSTALLING, workingOn = "0.0.3"))
        assertEquals("Installing BookedOS 0.0.3", s.heading)
        assertNull(s.action)
    }

    @Test fun readyToRestart() {
        val s = PageState.of(input(status = mapOf("state" to "restart", "pending" to mapOf("name" to "0.0.3", "notes" to "- New")), offered = "0.0.3"))
        assertEquals("Restart to finish", s.heading)
        assertEquals(MainAction.RESTART, s.action)
        assertEquals("• New", s.notes)
    }

    @Test fun rolledBackComesFirstAndAsksForOk() {
        val st = mapOf("state" to "restart", "pending" to mapOf("name" to "0.0.3"), "rolled_back" to mapOf("name" to "0.0.3", "reason" to "not well"))
        val s = PageState.of(input(status = st, phase = Phase.CHECKING))
        assertEquals("The update was undone", s.heading)
        assertEquals(MainAction.ACK, s.action)
        val i = PageState.of(input(status = mapOf("rolled_back" to mapOf("name" to "0.0.3", "reason" to "interrupted"))))
        assertEquals("The update was interrupted", i.heading)
    }

    @Test fun anUndoneUpdateSaysWhatTheStartWasMissing() {
        val st = mapOf("rolled_back" to mapOf("name" to "1.1.10", "reason" to "health"), "unwell" to mapOf("why" to "epdbridge is restarting"))
        assertEquals("What it found: epdbridge is restarting.", PageState.of(input(status = st)).lines.last())
        // a start that never got as far as the check (the early guard undid it) has no words of its own
        val early = mapOf("rolled_back" to mapOf("name" to "1.1.10", "reason" to "starts"), "unwell" to mapOf("why" to "epdbridge is restarting"))
        assertEquals(1, PageState.of(input(status = early)).lines.size)
        assertEquals(1, PageState.of(input(status = mapOf("rolled_back" to mapOf("name" to "1.1.10", "reason" to "health")))).lines.size)
    }

    @Test fun confirmingHasNoAction() {
        val s = PageState.of(input(status = mapOf("state" to "confirming", "pending" to mapOf("name" to "0.0.3"))))
        assertEquals("Finishing the update", s.heading)
        assertNull(s.action)
    }

    @Test fun noNotesShowsTheLastUpdate() {
        val s = PageState.of(input(status = mapOf("state" to "idle", "history" to history), checkedAt = 1))
        assertEquals("Last update: BookedOS 0.0.2\nInstalled, Nov 15, 2026", s.summary)
        assertEquals(listOf("0.0.2", "0.0.1"), s.history.map { it.name })
        assertEquals("• Faster pages", s.history[0].notes)
        assertNull(s.history[1].notes)
    }

    @Test fun unreadableDateSaysSo() {
        val s = PageState.of(input(status = mapOf("history" to listOf(mapOf("name" to "0.0.1", "at" to "yesterday", "result" to "installed")))))
        assertEquals("Date unavailable", s.history[0].date)
    }

    @Test fun errorStaysWithTheOffer() {
        val s = PageState.of(input(offered = "0.0.3", message = "Charge to 30% or plug in, then install."))
        assertEquals("Charge to 30% or plug in, then install.", s.error)
        assertEquals(MainAction.INSTALL, s.action)
    }

    @Test fun testChannelOnlyWhenGiven() {
        assertNull(PageState.of(input()).testChannel)
        assertEquals("http://127.0.0.1:8765/test/", PageState.of(input(test = "http://127.0.0.1:8765/test/")).testChannel)
    }
}
