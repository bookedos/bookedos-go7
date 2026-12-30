// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.epdsettings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Quick Panel's light bars save the settings file a few times a second at most, and always where the finger left them. */
class SliderSavesTest {
    private var due: Runnable? = null
    private val saved = ArrayList<Int>()
    private val s = SliderSaves(10, { r, ms -> assertEquals(150L, ms); assertNull("one wait at a time", due); due = r }, { due = null }, { saved += it })
    private fun wait150() { val r = due; due = null; r?.run() }

    @Test fun aDragSavesOnceAWaitWithTheValueItHasThen() {
        for (v in 11..20) s.moved(v)
        assertTrue("nothing yet", saved.isEmpty())
        wait150(); assertEquals(listOf(20), saved)
        for (v in 21..25) s.moved(v)
        wait150(); assertEquals(listOf(20, 25), saved)
        s.moved(26); s.now(27)
        assertEquals("the lift saves at once", listOf(20, 25, 27), saved)
        assertNull(due)
    }

    @Test fun nothingIsSavedTwiceAndAButtonSavesAtOnce() {
        s.now(10); assertTrue("the value it opened with", saved.isEmpty())
        s.now(11); s.now(11); assertEquals(listOf(11), saved)
        s.moved(12); s.moved(11); wait150(); assertEquals("back where it was", listOf(11), saved)
    }

    @Test fun aPanelThatGoesAwayMidDragSavesWhatItOwes() {
        s.moved(14); s.flush(); assertEquals(listOf(14), saved); assertNull(due)
        s.flush(); assertEquals(listOf(14), saved)
    }
}
