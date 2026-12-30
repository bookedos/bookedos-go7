// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.inknotes.ui

import android.app.Activity
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.bookedos.inknotes.data.Library
import com.bookedos.inknotes.data.Prefs
import com.bookedos.inknotes.data.Search
import com.bookedos.inknotes.data.label
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The shelf, laid out as the owner drew it (2026-09-22): the wordmark and Settings, a search field,
 * the folders as cards with a card for making another, the notes as rows of name and when they
 * were last open, and New note across the foot.
 *
 * Search happens here, in the main area. Typing puts the filter chips and the hits where the
 * folders and the list were, and emptying the field puts the shelf back. It used to be a screen of
 * its own, which meant leaving the shelf to look for something on it. The field holds no focus
 * until it is tapped, so the keyboard never covers the list uninvited, and typing waits half a
 * second before searching: a word is then one pass over the panel rather than five.
 *
 * Two kinds of thing here: notes, and the folders that hold them. Each section shows the first few
 * with See all beside it; a folder opens to its own notes, with its name as the title and a back
 * arrow. Long press a note or a folder for the things that would otherwise need a button on every
 * row: pin, rename, paper, move, delete.
 */
class LibraryActivity : Activity() {

    /** Which shelf is on screen. An open [folder] sits on top of HOME. */
    private enum class Screen { HOME, FOLDERS, NOTES }

    private lateinit var library: Library
    private lateinit var prefs: Prefs
    private lateinit var fixed: LinearLayout
    private lateinit var list: LinearLayout
    private lateinit var title: TextView
    private lateinit var back: View
    private lateinit var search: EditText
    private lateinit var clear: View

    /** The open folder, or null at the top level. */
    private var folder: String? = null
    private var screen = Screen.HOME
    private var query = ""
    private var filter = 0     // 0 all, 1 handwriting, 2 typed, 3 title
    private val runSearch = Runnable { refresh() }

    private fun dp(v: Float) = Design.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        library = Library(this)
        prefs = Prefs(this)
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Design.PAPER)
        }
        Eink.insetForStatusBar(root)

        // ---------------------------------------------------------------- title row
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20f), dp(24f), dp(20f), 0)
        }
        back = Design.IconButton(this, Design.Icon.BACK, 22f, Design.TAP_DP, Design.TAP_DP).apply {
            visibility = View.GONE
            setOnClickListener { goBack() }
        }
        head.addView(back)
        title = Design.text(this, "", 25f, 600).apply {
            text = Design.brandText(this@LibraryActivity, "Notes", ""); letterSpacing = -0.02f
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        head.addView(title)
        head.addView(Design.IconButton(this, Design.Icon.SETTINGS, 23f, Design.TAP_DP, Design.TAP_DP).apply {
            setOnClickListener { startActivity(android.content.Intent(this@LibraryActivity, SettingsActivity::class.java)) }
        })
        root.addView(head)
        root.addView(searchBox())

        // The shelf itself does not scroll (2026-09-22): the folders and both headings stay
        // where they are, and only the list under them moves.
        fixed = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(fixed)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply {
            addView(list)
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        })

        // ---------------------------------------------------------------- bottom bar
        root.addView(Design.hairline(this))
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Design.CHROME)
            setPadding(dp(20f), dp(14f), dp(20f), dp(18f))
        }
        bar.addView(Design.pillButton(this, "New note", Design.Icon.PEN, true) { newNotebook() }.apply {
            (layoutParams as LinearLayout.LayoutParams).height = dp(56f)
        })
        root.addView(bar)

        setContentView(root)
    }

    private fun searchBox(): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16f), 0, dp(8f), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54f)).apply {
                leftMargin = dp(20f); rightMargin = dp(20f); topMargin = dp(16f)
            }
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = Design.dpf(this@LibraryActivity, 12f); setColor(Design.PAPER)
                setStroke(dp(1.5f), Design.INK)
            }
        }
        box.addView(ImageView(this).apply {
            setImageDrawable(Design.IconDrawable(Design.Icon.SEARCH, dp(21f), Design.INK))
            layoutParams = LinearLayout.LayoutParams(dp(21f), dp(21f)).apply { rightMargin = dp(12f) }
        })
        search = EditText(this).apply {
            hint = "Search..."; setHintTextColor(Design.INK); setTextColor(Design.INK)   /* mid-grey type dithers into grain on this panel */
            background = null; setSingleLine(); isCursorVisible = false   /* a blinking caret repaints the whole panel every 1.5 s */
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_FULLSCREEN
            if (android.os.Build.VERSION.SDK_INT >= 33) isAutoHandwritingEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            isFocusable = false; isFocusableInTouchMode = false; isClickable = true
            setOnClickListener {
                isFocusable = true; isFocusableInTouchMode = true
                if (requestFocus()) setSelection(text.length)
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
            }
            setOnEditorActionListener { _, _, _ -> removeCallbacks(runSearch); hideKeyboard(); refresh(); true }
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    val q = s?.toString()?.trim().orEmpty()
                    if (q == query) return
                    query = q
                    clear.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
                    removeCallbacks(runSearch); postDelayed(runSearch, 500)
                }
            })
        }
        box.addView(search)
        clear = Design.IconButton(this, Design.Icon.CLOSE, 18f, 38f, 38f).apply {
            visibility = View.GONE
            setOnClickListener { search.setText(""); search.removeCallbacks(runSearch); hideKeyboard(); refresh() }
        }
        box.addView(clear)
        return box
    }

    private fun hideKeyboard() {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(search.windowToken, 0)
        search.clearFocus(); search.isFocusable = false; search.isFocusableInTouchMode = false
    }

    override fun onResume() {
        super.onResume(); resumed = true; refresh()
        /* Back from a note (2026-09-26: "when going out of a note back to home screen have it do a refresh to
           clean up that ghosting"). The daemon's own settle repaints only the pixels that changed, so the shadow of the
           note's A2-plotted ink and toolbar stays on the list. One whole-screen CLEAN through the ring, 300 ms on, once
           the list has drawn: the card's timing, and the same deep clean the cards already use. Not if another note
           has been opened in the meantime. */
        if (NoteActivity.closedJustNow()) {
            // with a search in the box the list lands when the search answers, not now, and the
            // clean has to come after it or the list would be drawn over the clean in partial mode
            if (query.isNotEmpty()) cleanWhenShown = true
            else list.postDelayed({ if (resumed) cleanScreen(com.bookedos.inknotes.epd.UpdateQuality.RESET) }, 300)   /* back from a note: the strongest clean (2026-10-17) */
        }
    }
    /** A clean owed to the note that just closed, for when the search answer is on screen. */
    private var cleanWhenShown = false

    override fun onPause() { super.onPause(); resumed = false }
    private var resumed = false

    private fun goBack() {
        when {
            query.isNotEmpty() -> { search.setText(""); hideKeyboard(); refresh() }
            screen != Screen.HOME -> { screen = Screen.HOME; refresh() }
            folder != null -> { folder = null; refresh() }
            else -> finish()
        }
    }

    override fun onBackPressed() {
        if (query.isNotEmpty() || screen != Screen.HOME || folder != null) goBack() else super.onBackPressed()
    }

    // ------------------------------------------------------------------ content

    private fun refresh() {
        if (query.isNotEmpty()) {
            // The search itself runs off this thread (2026-09-26: finding typed text replays every
            // page, and the keyboard froze while it did). The screen is still rebuilt in one go,
            // once the answer is in, and only if it answers what is in the box now.
            val q = query; val kinds = searchKinds()
            searcher().submit({ Search.find(library, q, kinds = kinds) }) { r ->
                if (q == query && kinds == searchKinds() && !isFinishing) {
                    show(r)
                    if (cleanWhenShown) { cleanWhenShown = false; list.postDelayed({ if (resumed) cleanScreen(com.bookedos.inknotes.epd.UpdateQuality.RESET) }, 300) }
                }
            }
            return
        }
        searcher?.cancel()
        show(null)
        // the box was emptied before a search could answer: the owed clean goes to the shelf
        if (cleanWhenShown) { cleanWhenShown = false; list.postDelayed({ if (resumed) cleanScreen(com.bookedos.inknotes.epd.UpdateQuality.RESET) }, 300) }
    }

    private var searcher: LatestOnly? = null
    private fun searcher() = searcher ?: LatestOnly().also { searcher = it }

    override fun onDestroy() { searcher?.shutdown(); super.onDestroy() }

    /** The screen as it stands: the shelf, or [found] when there is a search in the box. */
    private fun show(found: Search.Result?) {
        fixed.removeAllViews(); list.removeAllViews()
        val all = library.all()
        library.dedupeNames(all)   /* notes made before names had to be unique, and the date-named ones they collided with */
        fillMissingThumbnails(all)

        val here = folder
        val heading = when {
            query.isNotEmpty() -> "Search"
            here != null -> here
            screen == Screen.FOLDERS -> "Folders"
            screen == Screen.NOTES -> "Notes"
            else -> null
        }
        if (heading == null) {
            title.text = Design.brandText(this, "Notes", "")
            title.typeface = android.graphics.Typeface.SANS_SERIF
            title.textSize = 25f; title.letterSpacing = -0.02f
        } else {
            title.text = heading
            title.typeface = android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, android.graphics.Typeface.BOLD)
            title.textSize = 22f; title.letterSpacing = 0f
        }
        back.visibility = if (heading == null) View.GONE else View.VISIBLE

        if (query.isNotEmpty() && found != null) { searchResults(found); return }

        val here2 = here
        val mine = Library.sorted(if (here2 != null) all.filter { it.folder == here2 } else all, prefs.librarySort, prefs.librarySortAsc)
        when {
            here2 != null -> notes(mine, everything = true)
            screen == Screen.FOLDERS -> folders(all, everything = true)
            screen == Screen.NOTES -> notes(mine, everything = true)
            else -> { folders(all, everything = false); notes(mine, everything = false) }
        }
    }

    /**
     * "Folders" and "Notes": the name on the left, a control in the middle of the row, and See all
     * on the right. The middle one is centred on the row itself, not between the other two, because
     * Sort sits there whether or not See all does.
     */
    private fun sectionRow(name: String, center: View? = null, trailing: View? = null): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(20f), dp(18f), dp(20f), dp(10f))
        addView(Design.text(this@LibraryActivity, name, 19f, 600).apply {
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (center != null) addView(center)
        addView(LinearLayout(this@LibraryActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (trailing != null) addView(trailing)
        })
    }

    /** See all, with the chevron the rest of the app uses for "there is more this way". */
    private fun seeAll(onClick: () -> Unit): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12f), dp(6f), 0, dp(6f))
        isClickable = true
        setOnClickListener { onClick() }
        addView(Design.text(this@LibraryActivity, "See all", 14f, 500))
        addView(ImageView(this@LibraryActivity).apply {
            setImageDrawable(Design.IconDrawable(Design.Icon.CHEVRON_RIGHT, dp(17f), Design.INK))
            layoutParams = LinearLayout.LayoutParams(dp(17f), dp(17f)).apply { leftMargin = dp(3f) }
        })
    }

    // ---------------------------------------------------------------- folders

    private fun folders(all: List<Library.Notebook>, everything: Boolean) {
        val names = library.folders(all)
        val shown = if (everything) names else names.take(HOME_FOLDERS)
        fixed.addView(sectionRow("Folders",
            trailing = if (!everything && names.size > shown.size) seeAll { screen = Screen.FOLDERS; refresh() } else null))
        // the cards, and the one that makes another, in rows of four across the shelf
        val cards = shown.map { name -> folderCard(name, all.count { it.folder == name }) } + listOf(folderCard(null, 0))
        val holder = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), 0, dp(20f), 0)
        }
        for (row in cards.chunked(4)) {
            val line = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = dp(10f) }
            }
            for (i in 0 until 4) {
                val card = row.getOrNull(i) ?: View(this)
                card.layoutParams = LinearLayout.LayoutParams(0, dp(96f), 1f).apply {   /* Add folder is as tall as the rest */
                    if (i > 0) leftMargin = dp(10f)
                }
                line.addView(card)
            }
            holder.addView(line)
        }
        (if (everything) list else fixed).addView(holder)
    }

    /** One folder as a card: the glyph, the name, how many notes. [name] null is the Add folder card. */
    private fun folderCard(name: String?, count: Int): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(6f), dp(10f), dp(6f), dp(10f))
        background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = Design.dpf(this@LibraryActivity, 10f); setColor(Design.PAPER)
            setStroke(dp(1.5f), Design.INK)
        }
        isClickable = true
        if (name == null) setOnClickListener { newFolder() } else {
            setOnClickListener { folder = name; screen = Screen.HOME; refresh() }
            setOnLongClickListener { folderMenu(name, count); true }
        }
        addView(ImageView(this@LibraryActivity).apply {
            setImageDrawable(Design.IconDrawable(if (name == null) Design.Icon.ADD else Design.Icon.FOLDER, dp(30f), Design.INK, strokeUnits = 1.3f))   /* a big card glyph, lighter than the rail's weight */
            layoutParams = LinearLayout.LayoutParams(dp(30f), dp(30f)).apply { bottomMargin = dp(8f) }
        })
        addView(Design.text(this@LibraryActivity, name ?: "Add folder", 13.5f, 500).apply {
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; gravity = Gravity.CENTER
        })
        if (name != null) addView(Design.text(this@LibraryActivity, "$count note" + (if (count == 1) "" else "s"), 12.5f, 400, Design.INK).apply {
            setPadding(0, dp(3f), 0, 0); gravity = Gravity.CENTER
        })
    }

    // ---------------------------------------------------------------- notes

    private fun notes(books: List<Library.Notebook>, everything: Boolean) {
        val shown = if (everything) books else books.take(HOME_NOTES)
        fixed.addView(sectionRow("Notes", center = sortButton(),
            trailing = if (!everything && books.size > shown.size) seeAll { screen = Screen.NOTES; refresh() } else null))
        if (books.isEmpty()) {
            list.addView(Design.text(this, if (folder != null) "Nothing in ${folder} yet." else "No notes yet.", 16f, 500).apply {
                setPadding(dp(20f), dp(20f), dp(20f), dp(6f))
            })
            list.addView(Design.text(this, if (folder != null) "Long press a note and choose Move to folder, or tap New note."
                else "Tap New note to start one.", 13.5f, 400, Design.INK).apply {
                setPadding(dp(20f), 0, dp(20f), 0)
            })
            return
        }
        for (nb in shown) list.addView(noteRow(nb))
    }

    /**
     * The order the list is in, and an arrow for which way it runs. Tapping it opens the menu under
     * itself. The control is as wide as its longest label whichever order is chosen, so picking one
     * never shifts the heading sideways, and the menu takes that same width (2026-09-22).
     */
    private fun sortButton(): View {
        val b = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
            layoutParams = LinearLayout.LayoutParams(sortWidth(), ViewGroup.LayoutParams.WRAP_CONTENT)
            isClickable = true
            // "Sort:" starts in the same place and the arrow ends in the same place whichever order is
            // chosen; only the word between them changes
            addView(Design.text(this@LibraryActivity, "Sort: ${SORTS[prefs.librarySort]}", 14f, 500).apply {
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(ImageView(this@LibraryActivity).apply {
                setImageDrawable(Design.IconDrawable(arrow(), dp(16f), Design.INK))
                layoutParams = LinearLayout.LayoutParams(dp(16f), dp(16f)).apply { leftMargin = dp(5f) }
            })
        }
        b.setOnClickListener { sortMenu(b) }
        return b
    }

    /** Measured from the longest label in the app's own face, not guessed at. */
    private fun sortWidth(): Int {
        val probe = Design.text(this, "Sort: ${SORTS.maxByOrNull { it.length }}", 14f, 500)
        val text = Math.ceil(probe.paint.measureText(probe.text.toString()).toDouble()).toInt()
        return text + dp(10f) * 2 + dp(16f) + dp(5f) + dp(4f)   /* the padding either side, the arrow, its margin, and a little slack so a bigger system font cannot clip the longest word */
    }

    private fun arrow() = if (prefs.librarySortAsc) Design.Icon.ARROW_UP else Design.Icon.ARROW_DOWN

    /**
     * The order menu: a small panel directly under the control rather than a card in the middle of
     * the screen (2026-09-22). The order in force carries the arrow, up for A first and
     * oldest first, down for the other way. Tapping that row turns the arrow over; tapping another
     * row moves to it, the way round that order is normally read.
     */
    private fun sortMenu(anchor: View) {
        val w = if (anchor.width > 0) anchor.width else sortWidth()   /* the menu is the control's own width */
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4f), 0, dp(4f))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = Design.dpf(this@LibraryActivity, 12f); setColor(Design.PAPER); setStroke(dp(2f), Design.INK)
            }
        }
        val pop = android.widget.PopupWindow(panel, w, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            animationStyle = 0; elevation = 0f     /* no animation, no shadow: both are frames for nothing on this panel */
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            setOnDismissListener { list.postDelayed({ cleanScreen() }, 150) }
        }
        SORTS.forEachIndexed { i, name ->
            if (i > 0) panel.addView(Design.rowRule(this))
            val on = i == prefs.librarySort
            panel.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14f), 0, dp(12f), 0)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48f))
                isClickable = true
                setOnClickListener {
                    if (on) prefs.librarySortAsc = !prefs.librarySortAsc
                    else { prefs.librarySort = i; prefs.librarySortAsc = i == 1 }
                    pop.dismiss(); refresh()
                }
                addView(Design.text(this@LibraryActivity, name, 15f, if (on) 600 else 400).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                if (on) addView(ImageView(this@LibraryActivity).apply {
                    setImageDrawable(Design.IconDrawable(arrow(), dp(19f), Design.INK))
                    layoutParams = LinearLayout.LayoutParams(dp(19f), dp(19f))
                })
            })
        }
        pop.showAsDropDown(anchor, 0, dp(6f))   /* same width, so it sits squarely under it */
    }

    /** A note: the glyph, its name, and when it was last open. Long press for everything else. */
    private fun noteRow(nb: Library.Notebook): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20f), 0, dp(20f), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(66f))
            isClickable = true
            setOnClickListener { NoteActivity.open(this@LibraryActivity, nb.id) }
            setOnLongClickListener { notebookMenu(nb); true }
        }
        row.addView(preview(nb, null))
        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleLine = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        if (nb.pinned) titleLine.addView(ImageView(this).apply {   /* otherwise a pinned note is only pinned in the menu */
            setImageDrawable(Design.IconDrawable(Design.Icon.PIN, dp(14f), Design.INK))
            layoutParams = LinearLayout.LayoutParams(dp(14f), dp(14f)).apply { rightMargin = dp(6f) }
        })
        titleLine.addView(Design.text(this, nb.name, 17f, 600).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        text.addView(titleLine)
        text.addView(Design.text(this, stamp(nb.openedAt), 13.5f, 400, Design.INK).apply {
            setPadding(0, dp(5f), 0, 0)
        })
        row.addView(text)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(row); addView(Design.rowRule(this@LibraryActivity))
        }
    }

    private fun stamp(at: Long): String = STAMP.format(Date(at))

    /**
     * The note's first page, drawn small. Two notes named after the same day are told apart by what
     * is written on them, which is why this is a picture of the page and not a document glyph.
     * With a [hit], the page it was found on, and the words ringed where they sit.
     */
    private fun preview(nb: Library.Notebook, hit: Search.Hit?): View {
        val page = hit?.pageNumber ?: nb.pages.firstOrNull() ?: 1
        return Design.PaperView(this).apply {
            template = nb.template; pitchDp = 10f
            val thumb = nb.thumbFile(page)
            if (thumb.exists()) bitmap = android.graphics.BitmapFactory.decodeFile(thumb.absolutePath)
            if (hit != null) {
                val b = hit.bounds
                mark = android.graphics.RectF(
                    (b.left / com.bookedos.inknotes.data.Page.DEFAULT_W).coerceIn(0f, 1f),
                    (b.top / com.bookedos.inknotes.data.Page.DEFAULT_H).coerceIn(0f, 1f),
                    (b.right / com.bookedos.inknotes.data.Page.DEFAULT_W).coerceIn(0f, 1f),
                    (b.bottom / com.bookedos.inknotes.data.Page.DEFAULT_H).coerceIn(0f, 1f))
            }
            layoutParams = LinearLayout.LayoutParams(dp(38f), dp(48f)).apply { rightMargin = dp(14f) }
        }
    }

    /**
     * A page only gets its picture written when it is left in the editor, so a note that was only
     * ever read has none. Draw the missing ones (and one a power cut left half written) in the background, then rebuild once, never twice:
     * an empty page never gets a file, and retrying it rebuilt the list for ever (2026-09-21).
     */
    private var fillingThumbs = false
    private val thumbsTried = HashSet<String>()
    private fun fillMissingThumbnails(notebooks: List<Library.Notebook>) {
        if (fillingThumbs) return
        val missing = notebooks.filter { nb ->
            val n = nb.pages.firstOrNull() ?: 1
            nb.id !in thumbsTried && nb.pageFile(n).exists() && (!nb.thumbFile(n).exists() || com.bookedos.inknotes.data.pictureCutShort(nb.thumbFile(n)))
        }
        if (missing.isEmpty()) return
        for (nb in missing) thumbsTried.add(nb.id)
        fillingThumbs = true
        Thread {
            var written = 0
            for (nb in missing) {
                val n = nb.pages.firstOrNull() ?: 1
                val p = com.bookedos.inknotes.data.Page(nb.pageFile(n), template = nb.template)
                try { p.load(); if ((p.strokeCount > 0 || p.texts.isNotEmpty()) && com.bookedos.inknotes.data.PageExport.writeThumbnail(p, nb.thumbFile(n))) written++ }
                catch (_: Exception) {} finally { p.close() }
            }
            runOnUiThread { fillingThumbs = false; if (written > 0 && !isFinishing) refresh() }
        }.start()
    }

    // ---------------------------------------------------------------- search, in the main area

    private fun searchKinds(): Set<Search.Kind> = when (filter) {
        1 -> setOf(Search.Kind.HANDWRITING)
        2 -> setOf(Search.Kind.TYPED)
        3 -> setOf(Search.Kind.TITLE)
        else -> setOf(Search.Kind.HANDWRITING, Search.Kind.TYPED, Search.Kind.TITLE)
    }

    private fun searchResults(r: Search.Result) {
        val kinds = searchKinds()
        val chips = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(20f), dp(18f), dp(20f), dp(6f))
        }
        FILTERS.forEachIndexed { i, name ->
            val on = i == filter
            chips.addView(Design.text(this, name, 12.5f, 500, if (on) Design.PAPER else Design.INK).apply {
                gravity = Gravity.CENTER
                setPadding(dp(14f), 0, dp(14f), 0)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36f)).apply { rightMargin = dp(8f) }
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = Design.dpf(this@LibraryActivity, 18f)
                    setColor(if (on) Design.INK else Design.PAPER)
                    setStroke(1, if (on) Design.INK else Design.OUTLINE)
                }
                isClickable = true
                setOnClickListener { filter = i; refresh() }
            })
        }
        fixed.addView(chips)

        // what was actually looked at, in the units it was looked at in: pages for writing, names for titles
        val looked = ArrayList<String>()
        if (Search.Kind.HANDWRITING in kinds || Search.Kind.TYPED in kinds) looked.add("${r.pagesSearched} page" + (if (r.pagesSearched == 1) "" else "s"))
        if (Search.Kind.TITLE in kinds) looked.add("${r.titlesSearched} title" + (if (r.titlesSearched == 1) "" else "s"))
        val summary = StringBuilder("${r.hits.size} match" + (if (r.hits.size == 1) "" else "es") + " in " + looked.joinToString(" and "))
        if (r.pagesNotYetRead > 0) summary.append(" · ${r.pagesNotYetRead} written page" + (if (r.pagesNotYetRead == 1) " has" else "s have") + " not been read yet")
        fixed.addView(Design.text(this, summary.toString(), 12.5f, 400, Design.INK).apply {
            setPadding(dp(20f), dp(6f), dp(20f), dp(12f))
        })
        for (hit in r.hits) list.addView(hitRow(hit))
        if (r.hits.isEmpty() && (r.pagesSearched > 0 || r.titlesSearched > 0)) list.addView(Design.text(this, "Nothing found for “$query”.", 15f, 400, Design.INK).apply {
            setPadding(dp(20f), dp(20f), dp(20f), 0)
        })
    }

    /** A hit, in the same shape as a note row: the note it is in, the words, and where they are. */
    private fun hitRow(hit: Search.Hit): View {
        val nb = hit.notebook
        val isTitle = hit.kind == Search.Kind.TITLE
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20f), dp(14f), dp(20f), dp(14f))
            isClickable = true
            setOnClickListener {
                if (isTitle) NoteActivity.open(this@LibraryActivity, nb.id)
                else NoteActivity.openAt(this@LibraryActivity, nb.id, hit.pageNumber, hit.bounds)
            }
        }
        row.addView(preview(nb, if (isTitle) null else hit))
        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        text.addView(Design.text(this, nb.name, 17f, 600).apply {
            if (isTitle) setText(marked(nb.name), TextView.BufferType.SPANNABLE)   /* the match marked in the name, where it was found */
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        })
        if (!isTitle) text.addView(Design.text(this, "", 14f).apply {
            setText(marked(hit.lineText), TextView.BufferType.SPANNABLE)
            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(5f), 0, 0); setLineSpacing(0f, 1.3f)
        })
        val where = if (isTitle) "Note name · ${nb.pages.size} page" + (if (nb.pages.size == 1) "" else "s")
                    else "page ${hit.pageIndexInNotebook + 1} · " + (if (hit.kind == Search.Kind.TYPED) "text box" else "handwriting")
        text.addView(Design.text(this, where, 12.5f, 400, Design.INK).apply { setPadding(0, dp(5f), 0, 0) })
        row.addView(text)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(row); addView(Design.rowRule(this@LibraryActivity))
        }
    }

    /** The match inverted in place, as the design marks it, rather than bolded. */
    private fun marked(line: String): CharSequence {
        val s = SpannableString(line)
        if (query.isEmpty()) return s
        var i = line.indexOf(query, ignoreCase = true)
        while (i >= 0) {
            s.setSpan(BackgroundColorSpan(Design.INK), i, i + query.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            s.setSpan(ForegroundColorSpan(Design.PAPER), i, i + query.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            i = line.indexOf(query, i + query.length, ignoreCase = true)
        }
        return s
    }

    // ------------------------------------------------------------------ actions

    /** One channel to the panel daemon, for a clean whole-screen pass after a card has been over the list. */
    private val panel by lazy { com.bookedos.inknotes.epd.EpdBridgeBackend(this) }
    private fun cleanScreen(q: com.bookedos.inknotes.epd.UpdateQuality = com.bookedos.inknotes.epd.UpdateQuality.CLEAN) {
        val dm = resources.displayMetrics
        panel.requestUpdate(android.graphics.Rect(0, 0, dm.widthPixels, dm.heightPixels), q)
    }

    /** Every management card repaints the list clean when it is the last one; a card that opens another leaves that to it. */
    private fun card(title: String) = Design.Card(this, title, onShown = { list.postDelayed({ cleanScreen() }, 300) }) { list.postDelayed({ cleanScreen() }, 150) }
    private fun pages(nb: Library.Notebook) = "${nb.pages.size} page" + if (nb.pages.size == 1) "" else "s"

    private fun notebookMenu(nb: Library.Notebook) {
        val items = listOf(if (nb.pinned) "Unpin" else "Pin to top", "Rename", "Paper: ${nb.template.label()}",
            if (nb.folder.isEmpty()) "Move to folder" else "Move from ${nb.folder}", "Delete")
        card(nb.name).note("${pages(nb)}, ${nb.template.label().lowercase()} paper" + if (nb.folder.isEmpty()) "" else ", in ${nb.folder}")
            .options(items, emphasis = setOf(4)) { which ->
                when (which) {
                    0 -> { nb.pinned = !nb.pinned; library.write(nb); refresh(); false }
                    1 -> { renameNotebook(nb); true }
                    2 -> { chooseTemplate(nb); true }
                    3 -> { moveNotebook(nb); true }
                    else -> { confirmDelete(nb); true }
                }
            }
            .buttons(Triple("Cancel", false) { false })
            .show()
    }

    private fun moveNotebook(nb: Library.Notebook) {
        val folders = library.folders()
        if (folders.isEmpty()) { newFolder { moveNotebook(nb) }; return }
        val labels = listOf("No folder") + folders + "New folder"
        card("Move ${nb.name}").note(if (nb.folder.isEmpty()) "Not in a folder." else "Now in ${nb.folder}.")
            .options(labels) { which ->
                when (which) {
                    0 -> { library.move(nb, ""); refresh(); false }
                    labels.size - 1 -> { newFolder { moveNotebook(nb) }; true }
                    else -> { library.move(nb, folders[which - 1]); refresh(); false }
                }
            }
            .buttons(Triple("Cancel", false) { false })
            .show()
    }

    private fun newFolder(then: (() -> Unit)? = null) {
        val c = card("New folder"); c.label("Name")
        val input = c.field("", "Folder name")
        c.buttons(Triple("Cancel", false) { false }, Triple("Create", true) {
            val name = input.text.toString().trim()
            if (name.isEmpty()) return@Triple false
            if (!library.createFolder(name)) android.widget.Toast.makeText(this, "A folder called $name already exists.", android.widget.Toast.LENGTH_SHORT).show()
            refresh(); if (then != null) { then(); true } else false
        }).show()
    }

    private fun folderMenu(name: String, count: Int) {
        card(name).note("$count note" + if (count == 1) "" else "s")
            .options(listOf("Rename", "Remove folder"), emphasis = setOf(1)) { which ->
                when (which) {
                    0 -> {
                        val c = card("Rename folder"); c.label("Name")
                        val input = c.field(name, "Folder name")
                        c.buttons(Triple("Cancel", false) { false }, Triple("Save", true) {
                            val n = input.text.toString().trim()
                            if (n.isNotEmpty()) { library.renameFolder(name, n); if (folder == name) folder = n; refresh() }
                            false
                        }).show(); true
                    }
                    else -> {
                        card("Remove $name?").note(if (count == 0) "The folder is empty." else
                            "The $count note${if (count == 1) "" else "s"} inside move back to the top level. Nothing is deleted.")
                            .buttons(Triple("Keep", false) { false }, Triple("Remove", true) { library.deleteFolder(name); if (folder == name) folder = null; refresh(); false })
                            .show(); true
                    }
                }
            }
            .buttons(Triple("Cancel", false) { false })
            .show()
    }

    private fun chooseTemplate(nb: Library.Notebook) {
        var chosen = nb.template
        val c = card("Paper").note(nb.name); c.label("Paper")
        val host = android.widget.FrameLayout(this)
        fun picker(): View = Design.paperPicker(this, chosen) { chosen = it; host.removeAllViews(); host.addView(picker()) }.apply { setPadding(0, dp(6f), 0, dp(4f)) }
        host.addView(picker()); c.content(host)
        c.buttons(Triple("Cancel", false) { false }, Triple("Save", true) { nb.template = chosen; library.write(nb); refresh(); false }).show()
    }

    /**
     * The New note card (2026-09-21): the name pre-filled as MM/DD/YYYY, the four papers under it with
     * the default from Settings pre-selected, Cancel and Create. Create opens the note, which flashes the page
     * itself; Cancel leaves the clean pass to the card.
     */
    private fun newNotebook() {
        var chosen = prefs.defaultTemplate
        val c = card("New note"); c.label("Name")
        val input = c.field(SimpleDateFormat("MM/dd/yyyy", Locale.US).format(Date()), "Note name")
        c.label("Paper")
        val host = android.widget.FrameLayout(this)
        fun picker(): View = Design.paperPicker(this, chosen) { chosen = it; host.removeAllViews(); host.addView(picker()) }.apply { setPadding(0, dp(6f), 0, dp(4f)) }
        host.addView(picker()); c.content(host)
        c.buttons(Triple("Cancel", false) { false }, Triple("Create", true) {
            val name = input.text.toString().trim().ifBlank { "Untitled" }
            val nb = library.create(name, chosen)
            folder?.let { library.move(nb, it) }
            NoteActivity.open(this, nb.id); true
        }).show()
    }

    private fun renameNotebook(nb: Library.Notebook) {
        val c = card("Rename note"); c.label("Name")
        val input = c.field(nb.name, "Note name")
        c.buttons(Triple("Cancel", false) { false }, Triple("Save", true) {
            // a name another note is using comes back with " (1)" on it, so the list never has two the same
            nb.name = library.uniqueName(input.text.toString().trim().ifBlank { nb.name }, nb.id)
            library.write(nb); refresh(); false
        }).show()
    }

    private fun confirmDelete(nb: Library.Notebook) {
        // Naming what is about to be lost, rather than asking "are you sure": the number of pages
        // is the thing that tells you whether you meant this one.
        card("Delete ${nb.name}?")
            .note("This removes ${pages(nb)} and everything written on ${if (nb.pages.size == 1) "it" else "them"}. It cannot be undone.")
            .buttons(Triple("Keep", false) { false }, Triple("Delete", true) { library.delete(nb); refresh(); false })
            .show()
    }

    private companion object {
        /** How many of each the shelf shows before See all takes over. */
        const val HOME_FOLDERS = 3
        const val HOME_NOTES = 8
        val SORTS = arrayOf("Recent", "Name", "Created")
        val FILTERS = arrayOf("All", "Handwriting", "Typed", "Title")
        val STAMP = SimpleDateFormat("MMM d, yyyy   h:mm a", Locale.US)
    }
}
