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

enum class MainAction(val label: String) { CHECK("Check for update"), INSTALL("Download and install"), RESTART("Restart now"), ACK("OK") }

/** One of the image's feeds the person can pick (Stable, Beta). */
data class FeedOption(val name: String, val label: String, val selected: Boolean)

/** One line of the update history. */
data class HistoryLine(val name: String, val result: String, val date: String, val notes: String?)

data class PageState(
    val installedName: String?,
    val installedBuild: Long?,
    val heading: String,
    /** One or two short lines under the heading. */
    val lines: List<String>,
    /** The persistent error box, or null. */
    val error: String?,
    /** The release notes shown on the page, or null. */
    val notes: String?,
    /** With no notes, the latest history entry as one line, or null. */
    val summary: String?,
    val action: MainAction?,
    /** The test channel's address, shown only for a test channel. */
    val testChannel: String?,
    val history: List<HistoryLine>,
    /** Stable or Beta: shown when the image offers more than one feed (not on a test channel). */
    val feeds: List<FeedOption> = emptyList(),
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
            /** The channel's feeds and the one picked. */
            val feeds: List<String> = emptyList(),
            val feed: String? = null,
            /** Minutes left of the download or install, once that can be said. */
            val minutesLeft: Int? = null,
        )

        fun of(i: Input): PageState {
            val s = i.status
            val state = s?.get("state") as? String ?: "idle"
            val pending = s?.get("pending") as? Map<*, *>
            val rolled = s?.get("rolled_back") as? Map<*, *>
            val history = history(s, i.locale)
            val offered = i.offeredName
            val working = offered ?: i.workingOn
            val installed = i.installedName

            var heading: String
            var lines: List<String> = emptyList()
            var notes: String? = null
            var action: MainAction? = null
            when {
                rolled != null -> {
                    val name = rolled["name"] as? String
                    if (rolled["reason"] == "interrupted") {
                        heading = "The update was interrupted"
                        lines = listOf("The update${name?.let { " to BookedOS $it" } ?: ""} was interrupted before it finished, so nothing was changed.")
                    } else {
                        heading = "The update was undone"
                        // what the start was missing, when the engine kept it (updater 1.4.6): the words to pass on with a report
                        val why = ((s?.get("unwell") as? Map<*, *>)?.get("why") as? String)?.takeIf { it.isNotBlank() && rolled["reason"] == "health" }
                        lines = listOf("The device could not start on BookedOS ${name ?: "the update"}, so it went back to ${installed?.let { "BookedOS $it" } ?: "the version before"}.") +
                            listOfNotNull(why?.let { "What it found: $it." })
                    }
                    action = MainAction.ACK
                }
                i.phase == Phase.RESTARTING -> {
                    heading = "Restarting…"
                    lines = listOf(working?.let { "Finishing the installation of BookedOS $it." } ?: "Finishing the installation.")
                }
                state == "restart" && pending != null -> {
                    heading = "Restart to finish"
                    lines = listOf("BookedOS ${pending["name"]} is ready.")
                    notes = pending["notes"] as? String
                    action = MainAction.RESTART
                }
                state == "confirming" -> {
                    heading = "Finishing the update"
                    lines = listOf("The device is checking that ${pending?.get("name")?.let { "BookedOS $it" } ?: "the update"} starts well.")
                }
                i.phase == Phase.CHECKING -> {
                    heading = "Checking for an update"
                    lines = listOfNotNull(lastChecked(i.checkedAt, i.locale))
                }
                i.phase == Phase.DOWNLOADING && offered != null -> {
                    heading = "Downloading ${i.percent / 10 * 10}%"
                    lines = listOfNotNull("BookedOS $offered, ${size(i.offeredSize)}", i.minutesLeft?.let { Progress.words(it) })
                    notes = i.offeredNotes
                }
                i.phase == Phase.INSTALLING -> {
                    // percent 0: the engine has not said yet
                    heading = if (i.percent > 0) "Installing ${i.percent / Work.STEP * Work.STEP}%" else working?.let { "Installing BookedOS $it" } ?: "Installing the update"
                    lines = if (i.percent > 0) listOfNotNull(working?.let { "BookedOS $it" }, "${i.minutesLeft?.let { Progress.words(it) } ?: "This can take up to 45 minutes."} Keep the device on.")
                        else listOf("This can take up to 45 minutes. Keep the device on.")
                    notes = if (offered != null) i.offeredNotes else null
                }
                offered != null -> {
                    heading = "BookedOS $offered is available"
                    lines = listOf("${size(i.offeredSize)}. A restart finishes it.")
                    notes = i.offeredNotes
                    action = MainAction.INSTALL
                }
                !i.channelSet -> {
                    heading = "Updates are not set up"
                    lines = listOf("No update channel is set on this device.")
                }
                i.checkedAt > 0 -> {
                    heading = "Your device is up to date"
                    lines = listOfNotNull(lastChecked(i.checkedAt, i.locale))
                    action = MainAction.CHECK
                }
                else -> {
                    heading = "Not checked yet"
                    lines = listOf("Check to see whether an update is available.")
                    action = MainAction.CHECK
                }
            }
            val shownNotes = notes?.let { plain(it) }?.takeIf { it.isNotBlank() }
            val summary = if (shownNotes == null) history.firstOrNull()?.let { "Last update: BookedOS ${it.name}\n${it.result}, ${it.date}" } else null
            return PageState(
                installedName = installed, installedBuild = i.installedBuild,
                heading = heading, lines = lines, error = i.message, notes = shownNotes, summary = summary,
                action = action, testChannel = i.testChannel, history = history,
                feeds = if (i.feeds.size < 2 || i.testChannel != null) emptyList() else i.feeds.map { FeedOption(it, label(it), it == i.feed) },
            )
        }

        /** go7-lineage-stable reads Stable, go7-lineage-beta Beta. */
        fun label(feed: String): String = feed.substringAfterLast('-').replaceFirstChar { it.titlecase(Locale.US) }

        /** Newest first. */
        fun history(status: Map<String, Any?>?, locale: Locale): List<HistoryLine> =
            ((status?.get("history") as? List<*>)?.filterIsInstance<Map<*, *>>() ?: emptyList()).reversed().map { h ->
                val result = when (h["result"]) {
                    "installed" -> "Installed"
                    "undone" -> "Could not start, undone"
                    else -> "Interrupted, nothing changed"
                }
                val date = try { DateFormat.getDateInstance(DateFormat.MEDIUM, locale).format(Date.from(Instant.parse(h["at"] as String))) } catch (_: Exception) { "Date unavailable" }
                HistoryLine(h["name"] as? String ?: "unknown", result, date, (h["notes"] as? String)?.takeIf { h["result"] == "installed" }?.let { plain(it) })
            }

        private fun lastChecked(at: Long, locale: Locale): String? =
            if (at > 0) "Last checked ${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale).format(Date(at))}" else null

        /** The notes are plain text with "- " lists; shown as written, with a dot for each list line. */
        fun plain(notes: String): String = notes.trim().lines().joinToString("\n") { l ->
            val t = l.trimEnd()
            if (t.startsWith("- ") || t.startsWith("* ")) "• " + t.substring(2) else t.removePrefix("## ").removePrefix("# ")
        }

        fun size(bytes: Long): String = when {
            bytes >= 1L shl 30 -> String.format(Locale.US, "%.1f GB", bytes / 1073741824.0)
            bytes >= 1L shl 20 -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
            bytes >= 1L shl 10 -> "${bytes / 1024} KB"
            else -> "$bytes bytes"
        }
    }
}
