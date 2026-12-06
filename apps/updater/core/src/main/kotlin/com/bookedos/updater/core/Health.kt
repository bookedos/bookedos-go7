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
 */
class Health(
    private val prop: (String) -> String,
    private val pidOf: (String) -> String,
    /** A command's output, or null when it failed or did not end in time. */
    private val run: (List<String>) -> String?,
    private val sleep: (Long) -> Unit,
    private val settleMs: Long = 30_000L,
    private val homeMs: Long = 10_000L,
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
        val pkg = home() ?: return "no home screen"
        if (pkg == CHOOSER) return null                 // two home screens and no choice yet: the person is asked, nothing crashed
        var pid = pidOf(pkg)
        if (pid.isEmpty() || (homeBefore != null && homeBefore.isNotEmpty() && pid != homeBefore)) {
            // it was restarted once or is still coming up: it must now stay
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
    }
}
