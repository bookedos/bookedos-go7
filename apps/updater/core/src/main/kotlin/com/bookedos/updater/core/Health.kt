// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater.core

/**
 * Whether the system that just started is one to keep. Asked once per start, by the engine as root; "no" undoes an
 * unconfirmed update. Kept here, away from Android, so every answer has a test.
 *
 * It reached "boot completed"; the same system process is still there after a wait (no crash loop); the core
 * services and the display service all say "running" (a service the image does not have says nothing, and that is
 * not well either: without epdbridge the screen shows nothing); the package manager answers; and the home screen's
 * process is alive and not being restarted over and over.
 *
 * [firstStart]: the installer's check after a fresh install, whose answer is written once and undoes nothing. Android
 * does not start setup (the home screen until setup is done) while "Allow USB debugging?" is open, and a computer with
 * an adb server running asks that at the first start (our Go 7 2026-12-12, answered after 18 minutes; most likely a
 * user's BK-6SRE4B and BK-W6QZQ3). So a home screen that is not there yet is waited for: as long as that question is
 * open, and [FIRST_WAIT_MS] without it. An update's check never waits: the boot guard restarts a start that has not
 * said "ok" after 8 minutes.
 */
class Health(
    private val prop: (String) -> String,
    private val pidOf: (String) -> String,
    /** A command's output, or null when it failed or did not end in time. */
    private val run: (List<String>) -> String?,
    private val sleep: (Long) -> Unit,
    private val settleMs: Long = 30_000L,
    private val homeMs: Long = 10_000L,
    private val firstStart: Boolean = false,
) {
    /** null when well; else the reason, for the engine's log. */
    fun problem(): String? {
        val before = pidOf("system_server")
        if (before.isEmpty() || prop("sys.boot_completed") != "1") return "the system is not up"
        val homeBefore = home()?.let { pidOf(it) }
        sleep(settleMs)
        if (pidOf("system_server") != before) return "the system process restarted"
        for (service in SERVICES) {
            val state = prop("init.svc.$service")
            if (state != "running") return "$service is ${state.ifEmpty { "missing" }}"
        }
        if (run(listOf("/system/bin/cmd", "package", "path", "android"))?.startsWith("package:") != true) return "the package manager does not answer"
        if (firstStart) {
            waitForHome()
            if (pidOf("system_server") != before) return "the system process restarted"
        }
        val pkg = home() ?: return "no home screen"
        if (pkg == CHOOSER) return null                 // two home screens and no choice yet: the person is asked, nothing crashed
        var pid = pidOf(pkg)
        if (pid.isEmpty() || pid != homeBefore) {
            // it was not there at the first look, was restarted once, or is still coming up: it must now stay
            sleep(homeMs)
            val again = pidOf(pkg)
            if (again.isEmpty()) return "the home screen is not running"
            if (pid.isNotEmpty() && again != pid) return "the home screen keeps restarting"
            pid = again
            sleep(homeMs)
            if (pidOf(pkg) != pid) return "the home screen keeps restarting"
        }
        return null
    }

    /** Returns once the home screen runs (or Android asks which one to use), or the time for it is over. */
    private fun waitForHome() {
        var alone = 0L
        var asked = 0L
        while (true) {
            val pkg = home()
            if (pkg == CHOOSER || (pkg != null && pidOf(pkg).isNotEmpty())) return
            if (usbQuestion()) asked += LOOK_MS else alone += LOOK_MS
            if (alone > FIRST_WAIT_MS || asked > QUESTION_WAIT_MS) return
            sleep(LOOK_MS)
        }
    }

    /** Whether "Allow USB debugging?" is open. Its place in the task list counts, not the top: asleep, nothing is on top. */
    private fun usbQuestion(): Boolean = run(listOf("/system/bin/dumpsys", "activity", "activities"))
        ?.lineSequence()?.any { "Hist " in it && USB_QUESTION in it } == true

    /** The package of the home screen Android would open, or null. */
    private fun home(): String? {
        val out = run(listOf("/system/bin/cmd", "package", "resolve-activity", "--brief", "-a", "android.intent.action.MAIN",
            "-c", "android.intent.category.HOME")) ?: return null
        val last = out.lines().lastOrNull { it.isNotBlank() } ?: return null
        return if (last.contains('/')) last.substringBefore('/').trim() else null
    }

    companion object {
        val SERVICES = listOf("zygote", "surfaceflinger", "servicemanager", "epdbridge")
        const val CHOOSER = "android"
        const val USB_QUESTION = ".usb.UsbDebuggingActivity"
        const val LOOK_MS = 5_000L
        const val FIRST_WAIT_MS = 300_000L
        const val QUESTION_WAIT_MS = 12 * 3_600_000L

        /**
         * A number for each reason [problem] gives, carried in the installer's check code (InstallCheck) so the computer
         * can say why a first start was not well (2026-12-09: a user's code said "not well" and the reason stayed in a
         * log only root reads). 1 means well and 0 "not well, reason not said" (images up to 1.1.9), so neither is used
         * here. bookedos-installer/install.py REASONS holds the same numbers with the words the person reads; a test on
         * each side pins the list.
         */
        const val TEST_MARK = 12
        fun code(problem: String): Int = when {
            problem == "the system is not up" -> 2
            problem == "the system process restarted" -> 3
            problem.startsWith("zygote is ") -> 4
            problem.startsWith("surfaceflinger is ") -> 5
            problem.startsWith("servicemanager is ") -> 6
            problem.startsWith("epdbridge is ") -> 7
            problem == "the package manager does not answer" -> 8
            problem == "no home screen" -> 9
            problem == "the home screen is not running" -> 10
            problem == "the home screen keeps restarting" -> 11
            problem == "marked not well for a test" -> TEST_MARK
            else -> 0
        }
    }
}
