// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater.core

import java.io.FilterInputStream
import java.io.InputStream

/**
 * How far a whole-system install is, for the page (owner, 2026-12-27: "no status at all, time remaining"). Checking the
 * download is the first 2%, unpacking it into the spare the next 94%, reading it back the last 4%: on a Go 7 the
 * unpacking is nearly all of the time. It is measured in packed bytes, since the image's empty blocks unpack at once.
 */
object Progress {
    const val COPIED = 2
    const val UNPACKED = 96
    /** 100 is never said: the install is over when the engine says so. */
    const val MOST = 99

    fun part(from: Int, to: Int, done: Long, of: Long): Int =
        if (of <= 0) from else (from + (to - from) * done.coerceIn(0, of) / of).toInt().coerceAtMost(MOST)

    /** Whole minutes left at the pace so far, rounded up; null while it is too early to say. */
    fun minutesLeft(percent: Int, elapsedMs: Long): Int? {
        if (percent < 5 || percent > 100 || elapsedMs < 20_000) return null
        return ((elapsedMs * (100 - percent) / percent + 59_999) / 60_000).toInt()
    }

    /** "About 12 minutes left." */
    fun words(minutes: Int): String = when {
        minutes <= 0 -> "Less than a minute left."
        minutes == 1 -> "About 1 minute left."
        else -> "About $minutes minutes left."
    }

    /** Tells [on] how many bytes were read so far. */
    class Counted(input: InputStream, private val on: (Long) -> Unit) : FilterInputStream(input) {
        private var n = 0L
        private fun add(r: Long) { if (r > 0) { n += r; on(n) } }
        override fun read(): Int = super.read().also { if (it >= 0) add(1) }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { add(it.toLong()) }
        override fun skip(k: Long): Long = super.skip(k).also { add(it) }
    }
}
