// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.bookedos.ui.ActionRow
import com.bookedos.ui.PagedListView
import com.bookedos.ui.Palette
import com.bookedos.ui.Ui

/** Sets [s] only when it changed: an unchanged answer from the engine repaints nothing on the panel. */
private fun TextView.put(s: CharSequence?) {
    val v = s ?: ""
    if (text.toString() != v.toString()) text = v
    val show = if (v.isEmpty()) View.GONE else View.VISIBLE
    if (visibility != show) visibility = show
}

private fun Context.margins(v: View, top: Float = 0f): View = v.apply {
    setPadding(Ui.dp(context, Ui.MARGIN_DP), Ui.dp(context, top), Ui.dp(context, Ui.MARGIN_DP), 0)
}

/**
 * The System update page under the header (agreed design, contract 3): the installed version, the status, the error
 * box, the notes or the last update, the test channel, and one action row (the main action filled, History outlined).
 * Built once; [bind] changes only what changed.
 */
class MainPage(ctx: Context, private val onAction: (MainAction) -> Unit, private val onHistory: () -> Unit, private val onFeed: (String) -> Unit = {}) : LinearLayout(ctx) {
    private val installed = Ui.text(ctx, "", 18f, 700)
    private val build = Ui.digits(ctx, "", 16f)
    val heading: TextView = Ui.text(ctx, "", 28f, 700).apply { isAccessibilityHeading = true; maxLines = 3 }
    val lines: TextView = Ui.text(ctx, "", Ui.BODY_SP).apply { setLineSpacing(0f, 1.25f) }
    private val error = Ui.text(ctx, "", Ui.BODY_SP, 500).apply {
        setPadding(Ui.dp(ctx, 14f), Ui.dp(ctx, 12f), Ui.dp(ctx, 14f), Ui.dp(ctx, 12f))
        background = Ui.rounded(ctx, Palette.PAPER, Palette.INK, 10f, 2f)
        setLineSpacing(0f, 1.2f)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val notesTitle = Ui.text(ctx, "What's new", 18f, 700).apply { isAccessibilityHeading = true }
    val notes = PagedText(ctx)
    private val summary = Ui.text(ctx, "", 16f).apply { setLineSpacing(0f, 1.25f) }
    private val channel = Ui.text(ctx, "", 15f).apply { setLineSpacing(0f, 1.2f) }
    private val feedTitle = Ui.text(ctx, "Channel", 16f, 700).apply { isAccessibilityHeading = true }
    private val feedRow = ActionRow(ctx)
    private var shownFeeds: List<FeedOption>? = null
    private val actions = ActionRow(ctx)
    private var shownAction: MainAction? = null
    private var actionsBuilt = false

    init {
        orientation = VERTICAL
        val m = Ui.dp(ctx, Ui.MARGIN_DP)
        addView(Ui.vertical(ctx).apply {
            setPadding(m, Ui.dp(ctx, 8f), m, Ui.dp(ctx, 14f))
            addView(installed)
            addView(build, Ui.matchWrap().apply { topMargin = Ui.dp(ctx, 6f) })
        })
        addView(Ui.hairline(ctx))
        addView(Ui.vertical(ctx).apply {
            setPadding(m, Ui.dp(ctx, 20f), m, 0)
            addView(heading)
            addView(lines, Ui.matchWrap().apply { topMargin = Ui.dp(ctx, 10f) })
            addView(error, Ui.matchWrap().apply { topMargin = Ui.dp(ctx, 16f) })
        })
        addView(Ui.vertical(ctx).apply {
            layoutParams = Ui.fill()
            setPadding(m, Ui.dp(ctx, 22f), m, Ui.dp(ctx, 8f))
            addView(notesTitle)
            addView(notes, Ui.fill().apply { topMargin = Ui.dp(ctx, 10f) })
            addView(summary)
        })
        ctx.margins(channel)
        addView(channel, Ui.matchWrap().apply { bottomMargin = Ui.dp(ctx, 8f) })
        ctx.margins(feedTitle, 6f)
        addView(feedTitle)
        addView(feedRow)
        addView(actions)
        // About, last and quiet (2026-11-19): the app's name, its version and who made it
        addView(Ui.hairline(ctx).apply { (layoutParams as? MarginLayoutParams)?.topMargin = Ui.dp(ctx, 12f) })
        addView(Ui.vertical(ctx).apply {
            setPadding(m, Ui.dp(ctx, 14f), m, Ui.dp(ctx, 14f))
            addView(Ui.text(ctx, "About", 18f, 700).apply { isAccessibilityHeading = true })
            addView(Ui.text(ctx, ctx.applicationInfo.loadLabel(ctx.packageManager), 16f, 500), Ui.matchWrap().apply { topMargin = Ui.dp(ctx, 8f) })
            val version = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
            for (line in listOf("Version $version", "A BookedOS Development app, made in 2026"))
                addView(Ui.text(ctx, line, 15f), Ui.matchWrap().apply { topMargin = Ui.dp(ctx, 4f) })
        })
    }

    fun bind(s: PageState) {
        installed.put(s.installedName?.let { "Installed: BookedOS $it" } ?: "Installed: BookedOS")
        build.put(s.installedBuild?.let { "Build $it" })
        heading.put(s.heading)
        lines.put(s.lines.joinToString("\n"))
        error.put(s.error)
        val hasNotes = s.notes != null
        notesTitle.visibility = if (hasNotes) View.VISIBLE else View.GONE
        notes.visibility = if (hasNotes) View.VISIBLE else View.GONE
        if (hasNotes) notes.setText(s.notes!!, keepPlace = true)
        summary.put(if (hasNotes) null else s.summary)
        channel.put(s.testChannel?.let { "Test channel: $it" })
        if (s.feeds != shownFeeds) {
            shownFeeds = s.feeds
            feedTitle.visibility = if (s.feeds.isEmpty()) View.GONE else View.VISIBLE
            feedRow.set(*s.feeds.map { f -> ActionRow.Action(f.label, filled = f.selected) { if (!f.selected) onFeed(f.name) } }.toTypedArray())
        }
        if (!actionsBuilt || s.action != shownAction) {
            actionsBuilt = true; shownAction = s.action
            val history = ActionRow.Action("History") { onHistory() }
            val a = s.action
            if (a == null) actions.set(history) else actions.set(ActionRow.Action(a.label, filled = true) { onAction(a) }, history)
        }
    }
}

/** Update history: paged rows, newest first; an installed row opens its release notes. */
class HistoryPage(ctx: Context, private val onNotes: (HistoryLine) -> Unit) : LinearLayout(ctx) {
    val list = PagedListView<HistoryLine>(ctx, ROW_DP) { h, _ -> row(h) }.apply {
        emptyText = "No update history yet"
        hideSinglePage = true
        layoutParams = Ui.fill()
    }
    private var shown: List<HistoryLine>? = null

    init {
        orientation = VERTICAL
        addView(list)
    }

    fun bind(history: List<HistoryLine>) {
        if (history == shown) return
        shown = history
        list.setItems(history, PagedListView.Place.KEEP)
    }

    private fun row(h: HistoryLine): View = Ui.vertical(context).apply {
        val m = Ui.dp(context, Ui.MARGIN_DP)
        setPadding(m, Ui.dp(context, 16f), m, 0)
        addView(Ui.text(context, "BookedOS ${h.name}", 18f, 700).apply { maxLines = 2 })
        addView(Ui.text(context, "${h.result}, ${h.date}", 16f).apply { maxLines = 2 }, Ui.matchWrap().apply { topMargin = Ui.dp(context, 6f) })
        if (h.notes != null) addView(Ui.button(context, "Release notes", false, heightDp = Ui.TAP_DP, labelSp = 15f) { onNotes(h) }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dpText(context, Ui.TAP_DP)).apply { topMargin = Ui.dp(context, 10f) }
        })
        addView(View(context), Ui.fill())
        addView(Ui.hairline(context))
    }

    private companion object { const val ROW_DP = 150f }
}

/** One release's notes, from History: its name and date above the notes, paged. */
class NotesPage(ctx: Context) : LinearLayout(ctx) {
    private val name = Ui.text(ctx, "", 24f, 700).apply { isAccessibilityHeading = true }
    private val date = Ui.text(ctx, "", 16f)
    val notes = PagedText(ctx)

    init {
        orientation = VERTICAL
        val m = Ui.dp(ctx, Ui.MARGIN_DP)
        addView(Ui.vertical(ctx).apply {
            setPadding(m, Ui.dp(ctx, 8f), m, Ui.dp(ctx, 14f))
            addView(name)
            addView(date, Ui.matchWrap().apply { topMargin = Ui.dp(ctx, 6f) })
        })
        addView(Ui.hairline(ctx))
        addView(notes, Ui.fill().apply { topMargin = Ui.dp(ctx, 18f) })
        notes.setPadding(m, 0, m, Ui.dp(ctx, 12f))
    }

    fun bind(h: HistoryLine) {
        name.put("BookedOS ${h.name}")
        date.put("${h.result}, ${h.date}")
        notes.setText(h.notes ?: "")
        gravity = Gravity.TOP
    }
}
