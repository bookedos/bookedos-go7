// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.epdsettings

import android.app.Activity
import android.content.Context
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.text.Normalizer
import java.util.Locale

/**
 * Setup's time zone list with search (2026-11-21, the owner: "time zones need type of search as it's cumbersome. for some
 * reason it shows halfway down the list by default too"). LineageOS's setup app cannot take a page from another app, so
 * EinkEventService opens this list in place of its own time zone dialog; the choice goes to the daemon (TZ_SET), which
 * sets it, and Lineage's page shows it on TIMEZONE_CHANGED. The detected zone sits first, under the search.
 */
class TimeZoneActivity : Activity() {
    data class Zone(val id: String, val city: String, val country: String, val longName: String, val offsetMs: Int, val key: String)

    companion object {
        private val MARKS = Regex("\\p{M}+")
        private val SPACES = Regex("\\s+")
        private fun fold(s: String) = Normalizer.normalize(s, Normalizer.Form.NFD).replace(MARKS, "").lowercase(Locale.ROOT)

        fun gmt(ms: Int): String {
            val m = Math.abs(ms) / 60000
            return String.format(Locale.ROOT, "GMT%s%02d:%02d", if (ms < 0) "-" else "+", m / 60, m % 60)
        }

        /** Every canonical location zone (one per place, no aliases), west to east, then by city. */
        fun zones(locale: Locale = Locale.getDefault()): List<Zone> {
            val now = System.currentTimeMillis()
            val names = android.icu.text.TimeZoneNames.getInstance(locale)
            val ids = android.icu.util.TimeZone.getAvailableIDs(android.icu.util.TimeZone.SystemTimeZoneType.CANONICAL_LOCATION, null, null)
            return ids.map { id ->
                val tz = java.util.TimeZone.getTimeZone(id)
                val city = names.getExemplarLocationName(id) ?: id.substringAfterLast('/').replace('_', ' ')
                val region = android.icu.util.TimeZone.getRegion(id)
                val country = if (region.isNullOrEmpty() || region == "001") "" else Locale("", region).getDisplayCountry(locale)
                val dst = tz.inDaylightTime(java.util.Date(now))
                val long = tz.getDisplayName(dst, java.util.TimeZone.LONG, locale)
                Zone(id, city, country, long, tz.getOffset(now), fold("$city $country $long $id ${id.replace('_', ' ')}"))
            }.sortedWith(compareBy({ it.offsetMs }, { it.city }))
        }

        /** The query's folded words, made once per search (2026-11-23: per zone, two patterns compiled ~400 times a key). */
        fun words(query: String): List<String> = fold(query).split(SPACES).filter { it.isNotEmpty() }

        fun matches(z: Zone, words: List<String>): Boolean = words.all { z.key.contains(it) }

        fun matches(z: Zone, query: String): Boolean = matches(z, words(query))
    }

    private val REFRESH_MS = 150L
    private lateinit var all: List<Zone>
    private var shown: List<Zone> = emptyList()
    private val ink get() = Ink.fg(this)
    private val paper get() = Ink.bg(this)

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        all = zones()
        /* the detected zone, or the one already chosen here; neither: no row goes first (2026-12-28) */
        fun first(): String? = EinkEventService.tzSuggested ?: if (EinkEventService.tzPicked) java.util.TimeZone.getDefault().id else null
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(paper) }
        root.addView(TextView(this).apply {
            text = "Time zone"; textSize = 28f; setTextColor(ink); typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(24f), dp(28f), dp(24f), dp(12f))
        })
        val search = EditText(this).apply {
            hint = "Search a city, country or zone"; textSize = 18f; setTextColor(ink); setHintTextColor(android.graphics.Color.argb(150, android.graphics.Color.red(ink), android.graphics.Color.green(ink), android.graphics.Color.blue(ink)))
            /* black and white only: the underline and the cursor in ink, not the theme's teal accent */
            backgroundTintList = android.content.res.ColorStateList.valueOf(ink)
            textCursorDrawable = android.graphics.drawable.GradientDrawable().apply { setColor(ink); setSize(dp(2f), 0) }
            highlightColor = android.graphics.Color.argb(80, android.graphics.Color.red(ink), android.graphics.Color.green(ink), android.graphics.Color.blue(ink))
            isSingleLine = true; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setOnEditorActionListener { v, _, _ -> (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0); true }
        }
        root.addView(search, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(20f), 0, dp(20f), dp(8f)) })
        val list = ListView(this).apply {
            divider = android.graphics.drawable.ColorDrawable(ink); dividerHeight = 1
            overScrollMode = View.OVER_SCROLL_NEVER; isVerticalFadingEdgeEnabled = false; selector = android.graphics.drawable.ColorDrawable(0)
        }
        val adapter = object : BaseAdapter() {
            override fun getCount() = shown.size
            override fun getItem(p: Int) = shown[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, convert: View?, parent: ViewGroup): View {
                val row = (convert as? LinearLayout) ?: LinearLayout(this@TimeZoneActivity).apply {
                    orientation = LinearLayout.VERTICAL; setPadding(dp(24f), dp(14f), dp(24f), dp(14f)); gravity = Gravity.CENTER_VERTICAL
                    addView(TextView(this@TimeZoneActivity).apply { textSize = 19f; typeface = Typeface.DEFAULT_BOLD })
                    addView(TextView(this@TimeZoneActivity).apply { textSize = 15f })
                }
                val z = shown[p]
                (row.getChildAt(0) as TextView).apply {
                    text = if (p == 0 && z.id == EinkEventService.tzSuggested && search.text.isEmpty()) "${z.city} (suggested)" else z.city
                    setTextColor(ink)
                }
                (row.getChildAt(1) as TextView).apply {
                    text = listOf(z.country, gmt(z.offsetMs), z.longName).filter { it.isNotEmpty() }.joinToString("  ·  ")
                    setTextColor(ink)
                }
                return row
            }
        }
        fun refresh() {
            val q = search.text.toString()
            val w = words(q)
            val f = first()
            shown = if (w.isEmpty()) all.filter { it.id == f } + all.filter { it.id != f } else all.filter { matches(it, w) }
            adapter.notifyDataSetChanged(); list.setSelection(0)
        }
        list.adapter = adapter
        list.setOnItemClickListener { _, _, p, _ ->
            val z = shown[p]
            EinkEventService.tzPicked = true
            EinkEventService.emit(this, "TZ_SET ${z.id}")
            finish()
        }
        /* The list follows the box a moment later (2026-11-23, the owner on the Palma: typing in the time zone search "feels
           slower"): filtering in afterTextChanged held each letter off the screen until the list was rebuilt. Now the
           letter draws first and the list is filtered once the keys pause for REFRESH_MS, once for a run of quick keys. */
        val refreshLater = Runnable { refresh() }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { list.removeCallbacks(refreshLater); list.postDelayed(refreshLater, REFRESH_MS) }
        })
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        refresh()
        /* the zone came in with the list open: put it first, unless the person is already searching or scrolling */
        EinkEventService.tzArrived = { if (search.text.isEmpty() && list.firstVisiblePosition == 0) refresh() }
        setContentView(root)
        Ink.bars(window, this)   /* after the content: the bars need the decor view */
    }

    override fun onDestroy() { EinkEventService.tzArrived = null; super.onDestroy() }
}
