// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.ui

import android.text.InputType
import android.view.View
import android.widget.*
import androidx.core.widget.doAfterTextChanged
import com.bookedos.reader.data.Categories
import com.bookedos.reader.data.Db
import com.bookedos.reader.data.normalized

internal class LibraryMenus(a: LibraryActivity) : LibraryViews(a) {
    fun jump(max: Int, letters: Map<String, Int>, go: (Int) -> Unit) {
        val number =
            EditText(a).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                hint = "Page number"
                setTextColor(Design.DIALOG_INK)
            }
        val invalid =
            label("", 15).apply {
                visibility = View.GONE
                setTextColor(Design.DIALOG_INK)
            }
        val input =
            column().apply {
                setPadding(dp(20), dp(8), dp(20), dp(8))
                addView(number)
                addView(invalid)
            }
        val dialog =
            Design.dialog(a)
                .setTitle("Page 1 to $max")
                .setView(input)
                .setPositiveButton("Jump", null)
                .setNegativeButton("Cancel", null)
        if (letters.isNotEmpty())
            dialog.setNeutralButton("By letter") { _, _ ->
                val keys = letters.keys.toList()
                Design.pickDialog(a, "First letter", keys) { i -> go(letters.getValue(keys[i])) }
            }
        val window = dialog.show()
        window.getButton(-1).setOnClickListener {
            val page = number.text.toString().toIntOrNull()
            if (page == null || page !in 1..max) {
                invalid.text = "Enter a number from 1 to $max"
                invalid.visibility = View.VISIBLE
            } else {
                window.dismiss()
                go(page)
            }
        }
    }

    fun sortMenu(order: List<String>, name: (String) -> String, pick: (String) -> Unit) {
        val common = listOf("recent", "opened", "added", "title", "author", "my_rating")
        val rest =
            listOf(
                "format",
                "category",
                "status",
                "progress",
                "series",
                "series_index",
                "date",
                "rating",
                "language",
                "publisher",
            )
        fun entry(k: String): String {
            val i = order.indexOfFirst { it.removePrefix("-") == k }
            return if (i < 0) name(k)
            else "${i+1}. " + name(k) + (if (order[i].startsWith("-")) " ↓" else " ↑")
        }
        val summary =
            order.joinToString(", then ") {
                name(it.removePrefix("-")) + if (it.startsWith("-")) " ↓" else " ↑"
            }
        val choices = common.map(::entry) + listOf("More fields…", "Reset to Recent")
        Design.pickDialog(a, "Sort by $summary", choices) { i ->
            when (i) {
                common.size ->
                    Design.pickDialog(a, "More fields", rest.map(::entry)) { j -> pick(rest[j]) }
                common.size + 1 -> pick("")
                else -> pick(common[i])
            }
        }
    }

    /** Keep the visible index bounded. The hardware does not need kinetic scrolling. */
    private fun browse(title: String, values: List<String>, choose: (String) -> Unit) {
        val search =
            EditText(a).apply {
                hint = "Find in $title"
                setSingleLine()
                setTextColor(Design.DIALOG_INK)
            }
        val index = values.distinct().map { it to normalized(it) }.sortedBy { it.second }
        val list = column()
        val scroll = InkScroll(a).apply { addView(list) }
        val body =
            column().apply {
                setPadding(dp(16), 0, dp(16), 0)
                addView(search)
                addView(scroll, -1, -2)
            }
        val dialog =
            Design.dialog(a).setTitle(title).setView(body).setNegativeButton("Cancel", null).show()
        var shown = index
        fun draw(page: Int) {
            list.removeAllViews()
            scroll.scrollTo(0, 0)
            if (shown.isEmpty()) list.addView(label("No matches", 16))
            if (shown.size > 8)
                list.addView(
                    row().apply {
                        addView(
                            button("Previous") { draw(page - 1) }.apply { isEnabled = page > 0 },
                            weight(),
                        )
                        addView(label("${page+1} / ${(shown.size+7)/8}"))
                        addView(
                            button("Next") { draw(page + 1) }
                                .apply { isEnabled = (page + 1) * 8 < shown.size },
                            weight(),
                        )
                    }
                )
            for ((name, _) in shown.dropPage(page, 8)) {
                list.addView(
                    button(name) {
                            dialog.dismiss()
                            choose(name)
                        }
                        .apply {
                            gravity =
                                android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                        }
                )
            }
        }
        search.doAfterTextChanged {
            val q = normalized(it.toString())
            shown = index.filter { it.second.contains(q) }
            draw(0)
        }
        draw(0)
    }

    fun search(add: (String) -> Unit) {
        val fields = LibraryQuery.fields
        val input =
            EditText(a).apply {
                hint = "Value"
                setTextColor(Design.DIALOG_INK)
            }
        val options =
            listOf("Contains" to "", "Equals" to "=", "At least" to ">=", "At most" to "<=")
        fun choices(items: List<String>) =
            Spinner(a).apply {
                adapter = ArrayAdapter(a, android.R.layout.simple_spinner_dropdown_item, items)
                minimumHeight = dp(48)
            }
        val field =
            choices(
                fields.map {
                    if (it == "rating") "Catalog rating"
                    else it.replace('_', ' ').replaceFirstChar(Char::uppercase)
                }
            )
        val operator = choices(options.map { it.first })
        val box =
            column().apply {
                setPadding(dp(16), 0, dp(16), 0)
                addView(field)
                addView(operator)
                addView(input)
            }
        Design.dialog(a)
            .setTitle("Search by field")
            .setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Add") { _, _ ->
                val s = input.text.toString().trim().replace("\"", "")
                val op = options[operator.selectedItemPosition].second
                if (s.isNotEmpty()) add("${fields[field.selectedItemPosition]}:$op\"$s\"")
            }
            .show()
    }

    fun filters(
        current: Scope,
        books: List<LibraryEntry>,
        collections: List<Db.Collection>,
        pending: (Scope?) -> Unit,
        apply: (Scope) -> Unit,
    ) {
        var draft = current
        val box = column().apply { setPadding(dp(20), 0, dp(20), 0) }
        val scroll = InkScroll(a).apply { addView(box) }
        val dialog =
            Design.dialog(a)
                .setTitle("Categories")
                .setOnDismissListener { pending(null) }
                .setView(scroll)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Show books") { _, _ -> apply(draft) }
                .show()
        fun draw() {
            pending(draft)
            box.removeAllViews()
            val (statuses, cats) = draft.counts(books)
            val items = books.filter(draft::matches)
            val holds = items.count { it.item is ShelfItem.LibbyHold }
            val count = items.size - holds
            dialog.getButton(-1).text =
                if (holds > 0) "Show $count + $holds on hold"
                else "Show $count " + if (count == 1) "book" else "books"
            fun heading(s: String) {
                box.addView(rule())
                box.addView(label(s, 20, serif).apply { setPadding(0, dp(10), 0, dp(4)) })
            }
            fun choice(name: String, checked: Boolean, n: Int?, change: () -> Unit) {
                box.addView(
                    row().apply {
                        isFocusable = true
                        isSelected = checked
                        contentDescription =
                            name + (n?.let { ", $it" } ?: "") + if (checked) ", selected" else ""
                        minimumHeight = dp(48)
                        addView(label(if (checked) "✓" else "", 17), dp(28), -2)
                        addView(label(name, 17), weight())
                        if (n != null) addView(label(n.toString()))
                        setOnClickListener {
                            change()
                            draw()
                        }
                    },
                    -1,
                    -2,
                )
            }
            heading("Browse")
            fun index(
                name: String,
                selected: String,
                options: List<String>,
                choose: (String) -> Unit,
            ) {
                if (options.isEmpty() && selected.isEmpty()) return
                choice(
                    if (selected.isEmpty()) "$name   ›" else "$name · $selected   ×",
                    selected.isNotEmpty(),
                    null,
                ) {
                    if (selected.isNotBlank()) choose("")
                    else
                        browse(name, options) {
                            choose(it)
                            draw()
                        }
                }
            }
            index(
                "Authors",
                draft.author,
                books.filter(draft.copy(author = "")::matches).flatMap { it.authors },
            ) {
                draft = draft.copy(author = it)
            }
            index(
                "Series",
                draft.series,
                books
                    .filter(draft.copy(series = "")::matches)
                    .map { it.meta.series }
                    .filter(String::isNotBlank),
            ) {
                draft = draft.copy(series = it)
            }
            val groups = collections.associateBy { it.name }
            index(
                "Collections",
                if (draft.collection < 0) ""
                else
                    collections.firstOrNull { it.id == draft.collection }?.name
                        ?: "Missing collection",
                groups.keys.toList(),
            ) {
                draft = draft.copy(collection = groups[it]?.id ?: -1)
            }
            heading("Reading status")
            for (s in listOf("Unread", "Reading", "Finished", "On hold", "Unknown")) {
                if (s in statuses || s == draft.status)
                    choice(
                        if (s == "Finished") "Read" else s,
                        s == draft.status,
                        statuses[s] ?: 0,
                    ) {
                        draft = draft.copy(status = if (draft.status == s) "" else s)
                    }
            }
            if (cats.isNotEmpty() || draft.category.isNotEmpty()) heading("Subject")
            for (s in Categories.names) {
                if (s in cats || s == draft.category)
                    choice(s, s == draft.category, cats[s] ?: 0) {
                        draft = draft.copy(category = if (draft.category == s) "" else s)
                    }
            }
            val sources =
                books
                    .filter(draft.copy(source = "")::matches)
                    .groupingBy { it.item.source.key }
                    .eachCount()
            if (sources.isNotEmpty() || draft.source.isNotEmpty()) heading("Source")
            for (s in Source.entries) if (s.key in sources || draft.source == s.key)
                choice(s.label, draft.source == s.key, sources[s.key] ?: 0) {
                    draft = draft.copy(source = if (draft.source == s.key) "" else s.key)
                }
            box.addView(
                button("Clear all filters") {
                    draft = Scope()
                    draw()
                }
            )
        }
        draw()
    }
}
