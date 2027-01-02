// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater

import com.bookedos.updater.core.Progress
import java.text.DateFormat
import java.time.Instant
import java.util.Date
import java.util.Locale

/**
 * What the System update page shows, worked out from the engine's status and the app's own work, with no views, so the
 * precedence is tested on the JVM.
 */
enum class Phase { IDLE, CHECKING, DOWNLOADING, INSTALLING, RESTARTING }

enum class MainAction(val label: String) { CHECK("Check for updates"), INSTALL("Download and install"), RESTART("Restart now"), ACK("OK") }

/** One line of the past updates. */
data class HistoryLine(val name: String, val result: String, val date: String, val notes: String?)

/**
 * One message and one thing to press (owner, 2027-01-02: "make it better and more simple to use and understand"): the
 * wordmark, a heading, one or two short lines, and the action. What's new and the past updates are pages of their own.
 */
data class PageState(
    val heading: String,
    /** One or two short lines under the heading. */
    val lines: List<String>,
    /** How far the download or install is, or null when there is no bar. */
    val progress: Int?,
    /** What went wrong, as the work said it; the heading and lines already tell it. */
    val error: String?,
    /** The offered update's notes, for the What's new page, and the line over them; null when nothing is offered. */
    val notes: String?,
    val notesName: String?,
    val notesLine: String?,
    val action: MainAction?,
    /** The button's words: the action's own, or "Try again" after an error. */
    val actionLabel: String?,
    /** Filled when there is something to do; outlined when all is well. */
    val actionFilled: Boolean,
    /** The test channel's address, shown only for a test channel. */
    val testChannel: String?,
    val history: List<HistoryLine>,
    val installedName: String?,
    val installedBuild: Long?,
) {
    companion object {
        /** The inputs, gathered by Work; [now] and [locale] are passed in for the tests. */
        data class Input(
            val status: Map<String, Any?>?,
            val installedName: String?,
            val installedBuild: Long?,
            val channelSet: Boolean,
            val testChannel: String?,
            val offeredName: String?,
            val offeredSize: Long,
            val offeredNotes: String?,
            val phase: Phase,
            val percent: Int,
            /** The name an install or restart in flight is for (the marker's), when the offer is not known. */
            val workingOn: String?,
            val message: String?,
            val checkedAt: Long,
            val locale: Locale = Locale.getDefault(),
            /** Minutes left of the download or install, once that can be said. */
            val minutesLeft: Int? = null,
            val now: Long = System.currentTimeMillis(),
        )

        fun of(i: Input): PageState {
            val s = i.status
            val state = s?.get("state") as? String ?: "idle"
            val pending = s?.get("pending") as? Map<*, *>
            val rolled = s?.get("rolled_back") as? Map<*, *>
            val history = history(s, i.locale)
            val offered = i.offeredName
            // the wordmark over the heading says BookedOS; the lines say which
            val installed = i.installedName?.let { "Version $it" } ?: "The version before"
            val error = i.message?.trim()?.takeIf { it.isNotEmpty() }?.let { if (it.last() in ".!?") it else "$it." }

            val heading: String
            var lines: List<String> = emptyList()
            var progress: Int? = null
            var action: MainAction? = null
            var label: String? = null
            var allWell = false                                      // nothing to do: the button is only outlined
            var saysError = false                                   // the heading and lines are the error itself
            when {
                rolled != null -> {
                    heading = if (rolled["reason"] == "interrupted") "Update interrupted" else "Update undone"
                    // what the start was missing, when the engine kept it (updater 1.4.6): the words to pass on with a report
                    val why = ((s?.get("unwell") as? Map<*, *>)?.get("why") as? String)?.takeIf { it.isNotBlank() && rolled["reason"] == "health" }
                    lines = listOfNotNull("Your device is fine.", "$installed is still installed.", why?.let { "What it found: $it." })
                    action = MainAction.ACK
                }
                i.phase == Phase.RESTARTING -> {
                    heading = "Restarting"
                    lines = listOf("This can take a few minutes.")
                }
                state == "restart" && pending != null -> {
                    heading = "Restart to finish"
                    lines = listOf("Version ${pending["name"]} is ready.")
                    action = MainAction.RESTART
                }
                state == "confirming" -> {
                    heading = "Finishing the update"
                    lines = listOf(pending?.get("name")?.let { "Version $it" } ?: installed)
                }
                i.phase == Phase.CHECKING -> {
                    heading = "Checking for updates"
                    lines = listOf(installed)
                }
                i.phase == Phase.DOWNLOADING && offered != null -> {
                    progress = i.percent / 10 * 10
                    heading = "Downloading $progress%"
                    lines = listOfNotNull(i.minutesLeft?.let { Progress.words(it) }, KEEP_READING)
                }
                i.phase == Phase.INSTALLING -> {
                    progress = i.percent / Work.STEP * Work.STEP
                    heading = if (progress > 0) "Installing $progress%" else "Installing"
                    lines = listOf(i.minutesLeft?.let { Progress.words(it) } ?: howLong(if (offered != null) i.offeredSize else 0), KEEP_READING)
                }
                // an error with nothing under way: it is the message, and the button tries the same thing again
                error != null -> {
                    saysError = true
                    action = if (offered != null) MainAction.INSTALL else if (i.channelSet) MainAction.CHECK else null
                    when {
                        error.startsWith("Charge") -> { heading = "Charge your device"; label = MainAction.INSTALL.label; lines = listOf(error) }
                        "could not be reached" in error -> { heading = "No connection"; label = "Try again"; lines = listOf("Check your Wi-Fi, then try again.") }
                        else -> { heading = "That did not work"; label = "Try again"; lines = listOf(error) }
                    }
                }
                offered != null -> {
                    heading = "Update available"
                    lines = listOf("Version $offered, ${size(i.offeredSize)}", "You'll need to restart.")
                    action = MainAction.INSTALL
                }
                !i.channelSet -> {
                    heading = "Updates are not set up"
                    lines = listOf("This system does not get updates by itself.")
                }
                i.checkedAt > 0 -> {
                    heading = "You're up to date"
                    lines = listOf(installed, lastChecked(i.checkedAt, i.now, i.locale))
                    action = MainAction.CHECK; allWell = true
                }
                else -> {
                    heading = "Check for updates"
                    lines = listOf(installed)
                    action = MainAction.CHECK; label = "Check now"
                }
            }
            if (error != null && !saysError) lines = lines + error
            val notes = if (offered != null && action == MainAction.INSTALL && !saysError) i.offeredNotes?.let { plain(it) }?.takeIf { it.isNotBlank() } else null
            return PageState(
                heading = heading, lines = lines, progress = progress, error = error,
                notes = notes, notesName = offered?.let { "BookedOS $it" }, notesLine = offered?.let { size(i.offeredSize) },
                action = action, actionLabel = action?.let { label ?: it.label }, actionFilled = !allWell,
                testChannel = i.testChannel, history = history, installedName = i.installedName, installedBuild = i.installedBuild,
            )
        }

        /** True since 1.1.15: the work holds the device awake with the screen off and the page left (KeepGoing). */
        private const val KEEP_READING = "You can keep reading or turn the screen off."
        private const val SMALL = 200L shl 20

        /** Before the engine can tell the time: a whole system takes long, a small update does not. */
        private fun howLong(size: Long): String = when {
            size <= 0 -> "This can take a while."
            size < SMALL -> "This can take a few minutes."
            else -> "This can take up to 45 minutes."
        }

        /** Newest first. */
        fun history(status: Map<String, Any?>?, locale: Locale): List<HistoryLine> =
            ((status?.get("history") as? List<*>)?.filterIsInstance<Map<*, *>>() ?: emptyList()).reversed().map { h ->
                val result = when (h["result"]) { "installed" -> "Installed"; "undone" -> "Undone"; else -> "Interrupted" }
                val date = try { DateFormat.getDateInstance(DateFormat.MEDIUM, locale).format(Date.from(Instant.parse(h["at"] as String))) } catch (_: Exception) { "Date unavailable" }
                HistoryLine(h["name"] as? String ?: "unknown", result, date, (h["notes"] as? String)?.takeIf { h["result"] == "installed" }?.let { plain(it) })
            }

        private fun lastChecked(at: Long, now: Long, locale: Locale): String {
            val time = DateFormat.getTimeInstance(DateFormat.SHORT, locale).format(Date(at))
            val day = DateFormat.getDateInstance(DateFormat.MEDIUM, locale)
            return if (day.format(Date(at)) == day.format(Date(now))) "Checked today at $time" else "Checked ${day.format(Date(at))} at $time"
        }

        /** The notes are plain text with "- " lists; shown as written, with a dot for each list line. */
        fun plain(notes: String): String = notes.trim().lines().joinToString("\n") { l ->
            val t = l.trimEnd()
            if (t.startsWith("- ") || t.startsWith("* ")) "• " + t.substring(2) else t.removePrefix("## ").removePrefix("# ")
        }

        private fun one(v: Double) = String.format(Locale.US, "%.1f", v).removeSuffix(".0")

        fun size(bytes: Long): String = when {
            bytes >= 1L shl 30 -> one(bytes / 1073741824.0) + " GB"
            bytes >= 1L shl 20 -> one(bytes / 1048576.0) + " MB"
            bytes >= 1L shl 10 -> "${bytes / 1024} KB"
            else -> "$bytes bytes"
        }
    }
}
