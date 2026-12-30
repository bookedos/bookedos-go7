// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.epdsettings

import org.junit.Assert.assertTrue
import org.junit.Test

class CommandsClosedTest {
    /** Commands (ink boost, preset, scroll the app in front) are taken from the bridge and adb only (2026-12-28). */
    @Test fun onlyAHolderOfDumpCanSendCommands() {
        val m = java.io.File("src/main/AndroidManifest.xml").readText()
        val tag = Regex("<receiver[^>]*\"\\.CmdReceiver\"[^>]*>").find(m)!!.value
        assertTrue(tag, "android:permission=\"android.permission.DUMP\"" in tag)
    }
}
