// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProgressTest {
    @Test fun aPartOfTheWork() {
        assertEquals(2, Progress.part(2, 96, 0, 904_054_903))
        assertEquals(49, Progress.part(2, 96, 452_027_452, 904_054_903))
        assertEquals(96, Progress.part(2, 96, 904_054_903, 904_054_903))
        assertEquals("never 100", 99, Progress.part(96, 100, 10, 10))
        assertEquals("more than said, or nothing to do", listOf(96, 2), listOf(Progress.part(2, 96, 11, 10), Progress.part(2, 96, 0, 0)))
    }

    @Test fun theBytesReadAreCounted() {
        val at = ArrayList<Long>()
        Progress.Counted(ByteArray(1000).inputStream()) { at += it }.use { s ->
            val b = ByteArray(300)
            s.read(); while (s.read(b, 0, b.size) >= 0) {}
        }
        assertEquals(listOf(1L, 301L, 601L, 901L, 1000L), at)
    }

    @Test fun theTimeLeftFollowsThePaceSoFar() {
        assertNull("too early", Progress.minutesLeft(4, 60_000))
        assertNull("too early", Progress.minutesLeft(30, 5_000))
        assertEquals(12, Progress.minutesLeft(50, 12 * 60_000L)!!)
        assertEquals("rounded up", 1, Progress.minutesLeft(99, 25 * 60_000L)!!)
        assertEquals(listOf("Less than a minute left.", "About 1 minute left.", "About 12 minutes left."), listOf(0, 1, 12).map { Progress.words(it) })
    }
}
