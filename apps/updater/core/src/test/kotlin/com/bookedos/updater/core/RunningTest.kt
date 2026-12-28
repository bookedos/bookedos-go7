// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RunningTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `an install cut off by a restart is named once at the next start`() {
        val f = File(tmp.root, "installing")
        Running(f).start("a1")
        assertEquals("a1", Running(f).cutOff())
        assertNull(Running(f).cutOff())
    }

    @Test fun `an install that ended leaves nothing`() {
        val r = Running(File(tmp.root, "installing"))
        r.start("a1"); r.end()
        assertNull(r.cutOff())
    }

    @Test fun `a folder that cannot be written does not stop an install`() {
        val r = Running(File(tmp.root, "missing/installing"))
        r.start("a1"); r.end()
        assertNull(r.cutOff())
    }
}
