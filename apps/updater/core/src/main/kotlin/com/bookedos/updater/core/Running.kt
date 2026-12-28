// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater.core

import java.io.File

/**
 * The install the engine is working on, noted in the engine's own folder while it runs. A note still there at the next
 * start is an install that a restart or an empty battery cut off: its request is gone, so without this nothing would
 * ever answer it, and the page would say "Installing" until its 90 minutes were over (2026-12-27).
 */
class Running(private val file: File) {
    /** Never lets an install fail for the sake of the note. */
    fun start(id: String) { try { file.writeText(id) } catch (_: Exception) {} }

    fun end() { file.delete() }

    /** The request that was cut off, once: the note is gone after this. */
    fun cutOff(): String? {
        val id = try { file.takeIf { it.isFile }?.readText()?.trim() } catch (_: Exception) { null }
        file.delete()
        return id?.takeIf { it.isNotEmpty() }
    }
}
