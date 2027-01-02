// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater

import android.content.Context
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.bookedos.ui.Icon
import com.bookedos.ui.IconDrawable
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

/** A row of its own at the foot or in a list: a name, a chevron, the whole width to tap. */
private fun rowBackground(v: View, label: String, onClick: () -> Unit) = v.apply {
    isClickable = true; isFocusable = true; contentDescription = label
    setOnClickListener { onClick() }
}

private fun chevron(ctx: Context): View = ImageView(ctx).apply {
    setImageDrawable(IconDrawable(Icon.NEXT, Ui.dp(ctx, 24f), Palette.INK))
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

/**
 * The System update page under the header (2027-01-02, one message and one thing to press): the wordmark, the heading, the
 * progress bar while there is one, one or two lines, What's new when an update is offered; at the foot the one action
 * and the way to the past updates. The heading and the action keep their place in every state. Built once; [bind]
 * changes only what changed.
 */
class MainPage(ctx: Context, private val onAction: (MainAction) -> Unit, onHistory: () -> Unit, onNotes: () -> Unit) : LinearLayout(ctx) {
    /** The BookedOS wordmark alone (owner, 2027-01-02: "no additional logo needed"), branding/wordmark-mask.png; ink in both themes. */
    private val wordmark = ImageView(ctx).apply {
        setImageResource(R.drawable.bookedos_wordmark); imageTintList = ColorStateList.valueOf(Palette.INK)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    val heading: TextView = Ui.digits(ctx, "", 30f, 700).apply { isAccessibilityHeading = true; gravity = Gravity.CENTER; maxLines = 3 }
    val bar = ProgressBar(ctx)
    val lines: TextView = Ui.text(ctx, "", 18f).apply { setLineSpacing(0f, 1.4f); gravity = Gravity.CENTER }
    private val whatsNew = Ui.button(ctx, "What's new", false, heightDp = 52f) { onNotes() }
    private val channel = Ui.text(ctx, "", 15f).apply { gravity = Gravity.CENTER }
    private val foot = Ui.vertical(ctx)
    private var shownAction: Triple<MainAction, String, Boolean>? = null

    init {
        orientation = VERTICAL
        val m = Ui.dp(ctx, Ui.MARGIN_DP)
        fun centred(w: Int, h: Int, top: Float) = LayoutParams(w, h).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = Ui.dp(ctx, top) }
        addView(wordmark, centred(Ui.dp(ctx, 268f), Ui.dp(ctx, 45f), 64f))
        addView(heading, Ui.matchWrap().apply { topMargin = Ui.dp(ctx, 48f); leftMargin = m; rightMargin = m })
        addView(bar, centred(Ui.dp(ctx, 356f), Ui.dp(ctx, 16f), 24f))
        addView(lines, Ui.matchWrap().apply { topMargin = Ui.dp(ctx, 18f); leftMargin = m; rightMargin = m })
        addView(whatsNew, centred(Ui.dp(ctx, 244f), Ui.dpText(ctx, 52f), 26f))
        addView(View(ctx), Ui.fill())
        addView(channel, Ui.matchWrap().apply { leftMargin = m; rightMargin = m; bottomMargin = Ui.dp(ctx, 10f) })
        addView(foot, Ui.matchWrap().apply { leftMargin = m; rightMargin = m; bottomMargin = Ui.dp(ctx, 24f) })
        addView(Ui.hairline(ctx))
        addView(rowBackground(Ui.horizontal(ctx), "Past updates") { onHistory() }.apply {
            setPadding(m, 0, Ui.dp(ctx, 14f), 0)
            (this as LinearLayout).addView(Ui.text(ctx, "Past updates", 17f, 500), Ui.weighted())
            addView(chevron(ctx))
        }, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dpText(ctx, 64f)))
    }

    fun bind(s: PageState) {
        heading.put(s.heading)
        val showBar = if (s.progress != null) View.VISIBLE else View.GONE
        if (bar.visibility != showBar) bar.visibility = showBar
        s.progress?.let { bar.percent = it }
        lines.accessibilityLiveRegion = if (s.error != null) View.ACCESSIBILITY_LIVE_REGION_POLITE else View.ACCESSIBILITY_LIVE_REGION_NONE
        lines.put(s.lines.joinToString("\n"))
        val showNotes = if (s.notes != null) View.VISIBLE else View.GONE
        if (whatsNew.visibility != showNotes) whatsNew.visibility = showNotes
        channel.put(s.testChannel?.let { "Test channel: $it" })
        val a = s.action?.let { Triple(it, s.actionLabel ?: it.label, s.actionFilled) }
        if (a != shownAction) {
            shownAction = a
            foot.removeAllViews()
            if (a != null) foot.addView(Ui.button(context, a.second, a.third, heightDp = 60f, labelSp = 18f) { onAction(a.first) },
                LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dpText(context, 60f)))
        }
    }
}

/** Past updates: paged rows, newest first; an installed one opens its notes. The app's About is at the foot. */
class HistoryPage(ctx: Context, private val onNotes: (HistoryLine) -> Unit) : LinearLayout(ctx) {
    val list = PagedListView<HistoryLine>(ctx, ROW_DP) { h, _ -> row(h) }.apply {
        emptyText = "No past updates yet"
        hideSinglePage = true
        layoutParams = Ui.fill()
    }
    private val system = Ui.text(ctx, "", 15f)
    private var shown: List<HistoryLine>? = null

    init {
        orientation = VERTICAL
        addView(list)
        addView(Ui.hairline(ctx))
        addView(Ui.vertical(ctx).apply {
            val m = Ui.dp(ctx, Ui.MARGIN_DP)
            setPadding(m, Ui.dp(ctx, 14f), m, Ui.dp(ctx, 14f))
            addView(Ui.text(ctx, "About", 17f, 700).apply { isAccessibilityHeading = true })
            val version = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
            addView(system, Ui.matchWrap().apply { topMargin = Ui.dp(ctx, 8f) })
            for (line in listOf("${ctx.applicationInfo.loadLabel(ctx.packageManager)} version $version", "A BookedOS Development app, made in 2026"))
                addView(Ui.text(ctx, line, 15f), Ui.matchWrap().apply { topMargin = Ui.dp(ctx, 4f) })
        })
    }

    fun bind(s: PageState) {
        system.put(listOfNotNull(s.installedName?.let { "BookedOS $it" }, s.installedBuild?.let { "build $it" }).joinToString(", "))
        if (s.history == shown) return
        shown = s.history
        list.setItems(s.history, PagedListView.Place.KEEP)
    }

    private fun row(h: HistoryLine): View = Ui.vertical(context).apply {
        addView(Ui.horizontal(context).apply {
            setPadding(Ui.dp(context, Ui.MARGIN_DP), 0, Ui.dp(context, 14f), 0)
            addView(Ui.vertical(context).apply {
                addView(Ui.text(context, "BookedOS ${h.name}", 18f, 700).apply { maxLines = 2 })
                addView(Ui.text(context, "${h.result}, ${h.date}", 16f).apply { maxLines = 2 }, Ui.matchWrap().apply { topMargin = Ui.dp(context, 6f) })
            }, Ui.weighted())
            if (h.notes != null) {
                addView(Ui.text(context, "What's new", 16f, 500).apply { setPadding(Ui.dp(context, 12f), 0, Ui.dp(context, 6f), 0) })
                addView(chevron(context))
                rowBackground(this, "What's new in BookedOS ${h.name}") { onNotes(h) }
            }
        }, Ui.fill())
        addView(Ui.hairline(context))
    }

    private companion object { const val ROW_DP = 92f }
}

/** What the What's new page shows. */
data class Notes(val name: String, val line: String, val text: String)

/** One release's notes: the offered one's (its size under the name) or a past one's (its date), paged. */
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

    fun bind(n: Notes) {
        name.put(n.name)
        date.put(n.line)
        notes.setText(n.text)
        gravity = Gravity.TOP
    }
}
