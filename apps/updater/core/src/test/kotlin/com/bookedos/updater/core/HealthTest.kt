// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HealthTest {
    private class Device {
        val props = hashMapOf("sys.boot_completed" to "1", "init.svc.zygote" to "running", "init.svc.surfaceflinger" to "running",
            "init.svc.servicemanager" to "running", "init.svc.epdbridge" to "running")
        var system = listOf("900")
        var home = listOf("3229")                       // one pid per look; the last one repeats
        var homeLine: String? = "priority=0 preferredOrder=0\ncom.android.launcher3/.uioverrides.QuickstepLauncher"
        var packages: String? = "package:/system/framework/framework-res.apk"
        val slept = ArrayList<Long>()
        private val looks = HashMap<String, Int>()
        private fun next(name: String, l: List<String>): String { val i = looks.getOrDefault(name, 0); looks[name] = i + 1; return l[minOf(i, l.size - 1)] }
        /** One answer per look at the open screens; the last one repeats. */
        var screens = listOf("  * Hist  #0: ActivityRecord{1 u0 com.android.settings/.FallbackHome t1}")
        fun health(firstStart: Boolean = false) = Health({ props[it] ?: "" }, { if (it == "system_server") next(it, system) else next(it, home) },
            { c -> if ("path" in c) packages else if ("activities" in c) next("screens", screens) else homeLine }, { slept.add(it) }, firstStart = firstStart)
    }

    /** Every reason has its own number, none is 0 (not said) or 1 (well); the installer's REASONS has the same list. */
    @Test fun everyReasonHasItsNumber() {
        val reasons = listOf("the system is not up" to 2, "the system process restarted" to 3, "zygote is stopped" to 4, "surfaceflinger is missing" to 5,
            "servicemanager is restarting" to 6, "epdbridge is missing" to 7, "the package manager does not answer" to 8, "no home screen" to 9,
            "the home screen is not running" to 10, "the home screen keeps restarting" to 11, "marked not well for a test" to 12)
        for ((words, n) in reasons) assertEquals(words, n, Health.code(words))
        assertEquals(0, Health.code("something new"))
        for (s in Health.SERVICES) assert(Health.code("$s is stopped") in 4..7) { s }
    }

    @Test fun aGoodStartIsKeptAfterOneWait() { val d = Device(); assertNull(d.health().problem()); assertEquals(listOf(30_000L), d.slept) }

    @Test fun notUpOrRestartedIsNotWell() {
        assertEquals("the system is not up", Device().apply { props["sys.boot_completed"] = "0" }.health().problem())
        assertEquals("the system is not up", Device().apply { system = listOf("") }.health().problem())
        assertEquals("the system process restarted", Device().apply { system = listOf("900", "1400") }.health().problem())
    }

    @Test fun aMissingOrStoppedDisplayServiceIsNotWell() {
        assertEquals("epdbridge is missing", Device().apply { props.remove("init.svc.epdbridge") }.health().problem())
        assertEquals("epdbridge is restarting", Device().apply { props["init.svc.epdbridge"] = "restarting" }.health().problem())
        assertEquals("surfaceflinger is stopped", Device().apply { props["init.svc.surfaceflinger"] = "stopped" }.health().problem())
    }

    @Test fun aPackageManagerThatHangsOrAHomeScreenThatIsGoneIsNotWell() {
        assertEquals("the package manager does not answer", Device().apply { packages = null }.health().problem())
        assertEquals("no home screen", Device().apply { homeLine = "No activity found" }.health().problem())
        assertEquals("no home screen", Device().apply { homeLine = null }.health().problem())
    }

    @Test fun aHomeScreenThatKeepsCrashingIsNotWell() {
        assertEquals("the home screen keeps restarting", Device().apply { home = listOf("10", "20", "30", "40") }.health().problem())
        assertEquals("the home screen is not running", Device().apply { home = listOf("10", "", "") }.health().problem())
        // restarted once (a theme change at start does this) and then stays: well
        val once = Device().apply { home = listOf("10", "20", "20", "20") }
        assertNull(once.health().problem()); assertEquals(listOf(30_000L, 10_000L, 10_000L), once.slept)
    }

    @Test fun aHomeScreenThatAppearsLateMustAlsoStay() {
        // absent at the first look, there after the wait, gone at the next look: not well
        assertEquals("the home screen is not running", Device().apply { home = listOf("", "50", "", "") }.health().problem())
        assertEquals("the home screen keeps restarting", Device().apply { home = listOf("", "50", "50", "60") }.health().problem())
        val late = Device().apply { home = listOf("", "50", "50", "50") }
        assertNull(late.health().problem()); assertEquals(listOf(30_000L, 10_000L, 10_000L), late.slept)
    }

    private val question = "    * Hist  #0: ActivityRecord{19192136 u0 com.android.systemui/.usb.UsbDebuggingActivity t7}"

    /** BK-W6QZQ3 (2026-12-28): setup opened late, and the one look had already said "not running". */
    @Test fun aFirstStartWaitsForSetupBehindTheUsbQuestion() {
        val hour = 720                                   // looks, 5 s apart: far past the time setup gets on its own
        val d = Device().apply { home = List(hour) { "" } + "77"; screens = listOf(question) }
        assertNull(d.health(firstStart = true).problem())
        assertEquals(hour - 1, d.slept.count { it == Health.LOOK_MS })
        // the same device at an update's start: no wait, the guard is counting
        val update = Device().apply { home = List(hour) { "" } + "77"; screens = listOf(question) }
        assertEquals("the home screen is not running", update.health().problem())
        assertEquals(listOf(30_000L, 10_000L), update.slept)
    }

    @Test fun aFirstStartWithoutAHomeScreenStillEnds() {
        val d = Device().apply { home = listOf("") }
        assertEquals("the home screen is not running", d.health(firstStart = true).problem())
        assertEquals(Health.FIRST_WAIT_MS, d.slept.count { it == Health.LOOK_MS } * Health.LOOK_MS)
        // a question named only as the last paused screen is not open any more
        val gone = Device().apply { home = listOf(""); screens = listOf(question.replace("* Hist  #0", "mLastPausedActivity")) }
        assertEquals("the home screen is not running", gone.health(firstStart = true).problem())
        assertEquals(Health.FIRST_WAIT_MS, gone.slept.count { it == Health.LOOK_MS } * Health.LOOK_MS)
    }

    @Test fun aFirstStartStillSeesACrashingHomeScreenAndARestartedSystem() {
        val crash = Device().apply { home = listOf("", "10", "20", "30") }
        assertEquals("the home screen keeps restarting", crash.health(firstStart = true).problem())
        val restarted = Device().apply { system = listOf("900", "900", "1400"); home = listOf("", "", "", "50") }
        assertEquals("the system process restarted", restarted.health(firstStart = true).problem())
        val quick = Device()
        assertNull(quick.health(firstStart = true).problem()); assertEquals(listOf(30_000L), quick.slept)
    }

    @Test fun twoHomeScreensAndNoChoiceYetIsWell() {
        assertNull(Device().apply { homeLine = "android/com.android.internal.app.ResolverActivity"; home = listOf("") }.health().problem())
    }
}
