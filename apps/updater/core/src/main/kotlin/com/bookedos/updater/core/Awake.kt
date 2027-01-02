// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater.core

import java.io.File

/**
 * Keeps the device awake while an update is installed. Until 2026-12-31 nothing did: on battery, with the screen off, the
 * chip slept and the install stood still until someone picked the device up (17:11 to 18:05 on the day it was seen).
 *
 * The lock is the kernel's own (/sys/power/wake_lock), since the engine runs outside any app. It is taken with an end, and
 * renewed while the work runs, so an engine that is killed can never keep the device awake for more than [HOLD_MS].
 */
class Awake(private val lock: File = File("/sys/power/wake_lock"), private val unlock: File = File("/sys/power/wake_unlock"), private val renewMs: Long = HOLD_MS / 2) {
    fun <T> during(work: () -> T): T {
        hold()
        val renew = Thread {
            try { while (true) { Thread.sleep(renewMs); hold() } } catch (_: InterruptedException) {}
        }.apply { isDaemon = true; name = "awake"; start() }
        try { return work() } finally {
            renew.interrupt(); try { renew.join(1000) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            try { unlock.writeText(NAME) } catch (_: Exception) {}
        }
    }

    /** No lock is no reason to refuse an update: it then goes on as it did before, pausing with the device. */
    private fun hold() { try { lock.writeText("$NAME ${HOLD_MS * 1_000_000}") } catch (_: Exception) {} }

    companion object { const val NAME = "bookedos-update"; const val HOLD_MS = 600_000L }
}
