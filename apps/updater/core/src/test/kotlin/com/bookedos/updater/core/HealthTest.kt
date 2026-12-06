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
        fun health() = Health({ props[it] ?: "" }, { if (it == "system_server") next(it, system) else next(it, home) },
            { c -> if ("path" in c) packages else homeLine }, { slept.add(it) })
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

    @Test fun twoHomeScreensAndNoChoiceYetIsWell() {
        assertNull(Device().apply { homeLine = "android/com.android.internal.app.ResolverActivity"; home = listOf("") }.health().problem())
    }
}
