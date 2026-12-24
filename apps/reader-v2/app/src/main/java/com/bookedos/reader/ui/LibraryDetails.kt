// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.ui

import android.graphics.Bitmap
import android.view.Gravity
import android.view.View
import android.widget.*
import com.bookedos.reader.data.*

internal class LibraryDetails(
    a: LibraryActivity,
    private val store: LibraryMetadata,
    private val mutate: (() -> Unit) -> Unit,
) : LibraryViews(a) {
    class Screen(val view: View, val scroll: InkScroll, val update: (BookInfo) -> Unit)

    fun screen(
        e: LibraryEntry,
        bitmap: Bitmap?,
        synopsis: String,
        synopsisSource: String,
        reviews: List<Review>,
        cached: BookInfo?,
        fetching: Boolean,
        index: Int,
        total: Int,
        related: List<LibraryEntry>,
        back: () -> Unit,
        step: (Int) -> Unit,
        open: (LibraryEntry) -> Unit,
        bind: (View, ShelfItem) -> Unit,
        rate: (Int?, (Boolean) -> Unit) -> Unit,
    ): Screen {
        val item = e.item
        val id = (item as? ShelfItem.Book)?.book?.id
        val body = column().apply { setPadding(0, dp(14), 0, dp(16)) }
        val scroll = InkScroll(a, continuous = true).apply { addView(body) }
        val side = dp(if (narrow) 12 else 22)
        val root =
            column().apply {
                setPadding(side, 0, side, 0)
                setBackgroundColor(paper)
            }
        root.addView(
            row().apply {
                addView(icon(Design.Icon.BACK, "Back", back))
                addView(label("About", 23, serif), weight())
                if (index >= 0 && total > 1) {
                    fun next(dir: Int) =
                        button(if (dir < 0) "‹" else "›") { step(dir) }
                            .apply {
                                contentDescription = if (dir < 0) "Previous book" else "Next book"
                                textSize = 27f
                                isEnabled = index + dir in 0 until total
                                if (!isEnabled) setTextColor(Design.SECONDARY)
                            }
                    addView(next(-1))
                    addView(label("${index+1} / $total", 15))
                    addView(next(1))
                }
            }
        )
        root.addView(rule())
        root.addView(scroll, fill())
        fun section(name: String, target: LinearLayout = body) {
            target.addView(label(name, 22, serif).apply { setPadding(0, dp(19), 0, dp(5)) })
            target.addView(rule())
        }
        fun paragraph(content: CharSequence) =
            label("", 18, serif).apply {
                text = content
                setLineSpacing(0f, 1.22f)
                setPadding(0, dp(8), 0, dp(8))
            }
        val width = if (narrow) 92 else 138
        body.addView(
            row().apply {
                gravity = Gravity.TOP
                addView(cover(e, bitmap), dp(width), dp(width * 3 / 2))
                addView(
                    column().apply {
                        setPadding(dp(16), 0, 0, 0)
                        addView(label(item.title, if (narrow) 22 else 27, serif))
                        if (item.author.isNotEmpty())
                            addView(
                                label(item.author, 19).apply { setPadding(0, dp(4), 0, dp(12)) }
                            )
                        val m = e.meta
                        val reader = if (e.fromKo) "KOReader" else "BookedReader"
                        val ko = KoProgress(a)
                        val stale =
                            e.fromKo &&
                                (!ko.authorized ||
                                    e.external && e.data.history.koTime < e.item.opened)
                        val reading =
                            when {
                                item !is ShelfItem.Book -> e.progress
                                e.reread -> "Read\nRereading at ${e.rereadPercent}% in $reader"
                                e.progress == "Opened" -> "KOReader · No saved progress yet"
                                e.status == "Reading" && stale ->
                                    "KOReader · ${e.progress} (last saved)"
                                e.status == "Reading" -> "$reader · ${e.progress}"
                                else -> e.progress
                            }
                        val facts =
                            listOf(e.seriesLabel, reading, ShelfList.detail(item))
                                .filter(String::isNotBlank)
                        addView(
                            label(facts.joinToString("\n"), 16).apply { setLineSpacing(0f, 1.18f) }
                        )
                        if (stale && e.reread) addView(label("Last saved in KOReader", 15))
                        if (
                            item is ShelfItem.Book &&
                                item.source != Source.LIBBY &&
                                (e.external || e.fromKo || Prefs(a).readerChoice == "KOReader") &&
                                !ko.authorized
                        ) {
                            addView(
                                button(
                                    if (ko.connected) "Reconnect KOReader"
                                    else "Connect KOReader progress"
                                ) {
                                    a.startActivity(
                                        android.content
                                            .Intent(a, SettingsActivity::class.java)
                                            .putExtra("koProgress", true)
                                    )
                                }
                            )
                        }
                        val positions =
                            if (e.koPercent != null && e.internalPercent != null)
                                "BookedReader · ${e.internalPercent}%\nKOReader · ${e.koPercent}%"
                            else ""
                        val technical =
                            label(
                                listOf(
                                        positions,
                                        e.format,
                                        m.publisher,
                                        m.date,
                                        m.language,
                                        m.identifiers.joinToString("\n"),
                                    )
                                    .filter(String::isNotBlank)
                                    .joinToString("\n"),
                                15,
                            )
                        technical.visibility = View.GONE
                        val toggle = button("Book details   +") {}
                        toggle.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                        toggle.setOnClickListener {
                            val expand = technical.visibility == View.GONE
                            toggle.text = if (expand) "Book details   −" else "Book details   +"
                            technical.visibility = if (expand) View.VISIBLE else View.GONE
                        }
                        addView(toggle)
                        addView(technical)
                    },
                    weight(),
                )
            }
        )
        if (id != null) body.addView(PersonalStars(a).row(e.data.rating, rate))
        body.addView(
            row().apply {
                addView(
                    label(e.selected.joinToString(", ").ifEmpty { Categories.REVIEW }).apply {
                        setTextColor(muted)
                    },
                    weight(),
                )
                if (id != null) addView(button("Edit category") { categories(id, e) })
            }
        )
        val panel = column()
        body.addView(panel)
        fun display(data: BookInfo?, loading: Boolean) {
            panel.removeAllViews()
            val copy = synopsis.ifBlank { data?.synopsis.orEmpty() }
            if (copy.isNotBlank()) {
                section("Synopsis", panel)
                panel.addView(paragraph(SynopsisText.format(copy)))
                val credit = if (synopsis.isBlank()) data?.source.orEmpty() else synopsisSource
                if (credit.isNotBlank())
                    panel.addView(label(credit, 14).apply { setTextColor(muted) })
            }
            section("Reviews", panel)
            val info = e.info
            if (info != null && info.starCount > 0)
                panel.addView(label("Libby · ${info.stars} / 5 · ${info.starCount} ratings"))
            if (data != null && data.ratings > 0 && data.stars in 1.0..5.0) {
                val rating =
                    java.lang.String.format(java.util.Locale.getDefault(), "%.1f", data.stars)
                val count = java.text.NumberFormat.getIntegerInstance().format(data.ratings)
                panel.addView(
                    label("${data.ratingSource}  ·  $rating / 5  ·  $count ratings").apply {
                        setPadding(0, dp(10), 0, dp(4))
                    }
                )
            }
            val entries = data?.reviews.orEmpty() + reviews
            val notice =
                when {
                    loading -> "Looking up book details…"
                    data?.unavailable == true && entries.isEmpty() ->
                        "Reviews unavailable. Reopen About to retry."
                    data?.unavailable == true -> "Couldn’t refresh book details."
                    entries.isNotEmpty() -> ""
                    !Prefs(a).onlineBookDetails ->
                        "Online book details are off in Library settings."
                    data == null -> "An ISBN or title and author are needed for lookup."
                    data.source.isBlank() -> "No matching catalog entry found."
                    else -> "No written reviews for this edition."
                }
            if (notice.isNotEmpty()) panel.addView(paragraph(notice))
            for ((i, review) in entries.withIndex()) {
                if (i > 0) panel.addView(rule())
                val by =
                    if (i < data?.reviews.orEmpty().size && data?.ratings != 0) review.writer
                    else if (review.source.isEmpty()) "Your review"
                    else "${review.writer} · ${review.source}"
                val stars = if (review.stars > 0) "${review.stars} / 5" else ""
                panel.addView(
                    label(
                            listOf(by, stars, review.date)
                                .filter(String::isNotBlank)
                                .joinToString("   ·   "),
                            15,
                        )
                        .apply { setPadding(0, dp(13), 0, 0) }
                )
                val text = paragraph(review.body)
                if (review.spoiler) {
                    text.visibility = View.GONE
                    val show = button("Show spoiler") {}
                    show.setOnClickListener {
                        val reveal = text.visibility == View.GONE
                        text.visibility = if (reveal) View.VISIBLE else View.GONE
                        show.text = if (reveal) "Hide spoiler" else "Show spoiler"
                    }
                    panel.addView(show)
                }
                panel.addView(text)
            }
            if (data != null && data.link.isNotEmpty()) {
                panel.addView(
                    button("View on ${data.source}  ›") {
                        try {
                            a.startActivity(
                                android.content.Intent(
                                    android.content.Intent.ACTION_VIEW,
                                    android.net.Uri.parse(data.link),
                                )
                            )
                        } catch (_: android.content.ActivityNotFoundException) {
                            PanelClean.toast(a, "No browser available")
                        }
                    }
                )
            }
        }
        display(cached, fetching)
        if (related.isNotEmpty()) {
            section("Related books")
            related.forEachIndexed { i, r ->
                val why =
                    if (e.meta.series.isNotBlank() && r.meta.series == e.meta.series) {
                        val next =
                            i == 0 &&
                                r.meta.number != null &&
                                r.meta.number > (e.meta.number ?: -1.0)
                        (if (next) "Next in library · " else "") + r.seriesLabel
                    } else "More by " + r.item.author
                body.addView(label(why, 15).apply { setTextColor(muted) })
                body.addView(
                    button(r.item.title) { open(r) }.apply { gravity = Gravity.CENTER_VERTICAL },
                    -1,
                    -2,
                )
            }
        }
        root.addView(rule())
        val action =
            when (item) {
                is ShelfItem.LibbyHold -> "Hold details"
                is ShelfItem.LibbyLoan ->
                    if (item.loan.info.readable || item.loan.info.downloadFormat != null) "Read"
                    else "Loan details"
                is ShelfItem.Book ->
                    when {
                        item.loanEnded -> "Loan ended"
                        else -> BookOpener.label(a, item)
                    }
            }
        if (action == "Reader options")
            body.addView(
                label("KOReader is unavailable for this book. You can open it in BookedReader.", 16)
            )
        val read =
            button(action) {}
                .apply {
                    bind(this, item)
                    contentDescription = action
                    setBackgroundColor(ink)
                    setTextColor(paper)
                    if (action == "Loan ended") setOnClickListener { performLongClick() }
                }
        root.addView(
            row().apply {
                addView(button("More actions") { read.performLongClick() }, weight())
                addView(read, weight())
            }
        )
        return Screen(root, scroll) { display(it, false) }
    }

    private fun folderRule(folder: String) {
        val options = listOf("No default") + Categories.names
        Design.dialog(a)
            .setTitle("Default for " + folder.substringAfter(':'))
            .setItems(options.toTypedArray()) { _, i ->
                val choice = options[i].takeIf { i != 0 }
                Design.dialog(a)
                    .setTitle(choice ?: "Remove folder default?")
                    .setMessage(
                        "Applies only to books directly in this folder without subjects or manual categories. You can change or remove this default here."
                    )
                    .setPositiveButton("Apply") { _, _ ->
                        mutate { Prefs(a).setFolderCategory(folder, choice) }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun categories(id: Long, e: LibraryEntry) {
        val names = Categories.names
        val chosen = e.selected.toMutableSet()
        val explanation =
            when {
                e.data.categories != null -> "Your selection"
                e.meta.subjects.isEmpty() && e.folderRule != null -> "From folder default"
                e.meta.subjects.isEmpty() -> "No subjects supplied"
                chosen.isEmpty() -> "Unrecognized or conflicting subjects"
                else -> "From subjects"
            }
        val evidence =
            e.meta.subjects.joinToString(", ") {
                listOf(it.term, it.code).filter(String::isNotBlank).distinct().joinToString(" · ")
            }
        val box =
            column().apply {
                setPadding(dp(18), dp(6), dp(18), 0)
                addView(label(explanation, 17))
                val local = e.item as? ShelfItem.Book
                if (local?.source == Source.LOCAL)
                    parentFolder(local.book)?.let { folder ->
                        addView(
                            button("Folder default · ${e.folderRule ?: "None"}") {
                                    folderRule(folder)
                                }
                                .apply { setTextColor(Design.DIALOG_INK) }
                        )
                    }
                if (evidence.isNotBlank())
                    addView(label(evidence, 15).apply { setTextColor(muted) })
                addView(
                    label(
                            "Automatic · " +
                                Categories.assign(e.meta.subjects).joinToString().ifEmpty {
                                    if (e.meta.subjects.isEmpty()) e.folderRule ?: Categories.REVIEW
                                    else Categories.REVIEW
                                },
                            15,
                        )
                        .apply { setPadding(0, dp(8), 0, dp(8)) }
                )
                names.forEach { category ->
                    addView(
                        CheckBox(a).apply {
                            typeface = sans
                            text = category
                            minHeight = dp(48)
                            isChecked = category in chosen
                            setTextColor(Design.DIALOG_INK)
                            setOnCheckedChangeListener { _, on ->
                                if (on) chosen += category else chosen -= category
                            }
                        }
                    )
                }
            }
        Design.dialog(a)
            .setTitle("Edit category")
            .setView(InkScroll(a).apply { addView(box) })
            .setPositiveButton("Save") { _, _ -> mutate { store.choose(id, chosen) } }
            .setNeutralButton("Use automatic") { _, _ -> mutate { store.choose(id, null) } }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
