// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.epdsettings

/**
 * When a slider's value is saved. While the finger moves, at most once every [SAVE_MS], and then the value it has by that
 * time, so the light follows the finger; the last value at once when it lifts. A value already saved is not saved again.
 * [post] and [cancel] are the main thread's own delayed run and its undoing.
 */
class SliderSaves(initial: Int, private val post: (Runnable, Long) -> Unit, private val cancel: (Runnable) -> Unit, private val save: (Int) -> Unit) {
    private var saved = initial
    private var latest = initial
    private var due = false
    private val run = Runnable { due = false; commit() }

    /** The finger is at [v]. */
    fun moved(v: Int) { latest = v; if (!due) { due = true; post(run, SAVE_MS) } }

    /** The finger lifted at [v], or a button set it. */
    fun now(v: Int) { latest = v; if (due) { due = false; cancel(run) }; commit() }

    /** Save now what a drag still owes (the screen is going away). */
    fun flush() = now(latest)

    private fun commit() { if (latest != saved) { saved = latest; save(latest) } }

    companion object { const val SAVE_MS = 150L }
}
