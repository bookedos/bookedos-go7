// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * BookedOS Notes v2 house style, taken from the design project rather than invented here.
 *
 * Two things about this panel decide the whole look and they are both hardware, not taste. There is
 * no colour, so every state has to read as fill or outline. And an update costs about 100 ms, so
 * nothing animates and nothing moves that did not have to.
 *
 * The design is drawn at 632 x 840 dp, which is exactly the Go 7's 1264 x 1680 at 2x, so the
 * measurements below are the design's own numbers with no rescaling.
 *
 * Icons are drawn here rather than bundled. Material Symbols would be a 300 KB font for sixteen
 * glyphs, and on a monochrome panel a hairline geometric set at a known stroke width reads better
 * than a variable font we cannot tune. Each one is 24 units square and scales to whatever size the
 * caller asks for.
 */
object Design {

    // ------------------------------------------------------------------ colour

    /** Text, strokes, and the fill of anything selected. Not pure black: the design's own value. */
    var INK = 0xFF0A0A09.toInt()

    /** The writing surface, and the only thing allowed to be pure white. */
    var PAPER = 0xFFFFFFFF.toInt()

    /** Header and tool rail. A half step off the paper so the writing area reads as the subject. */
    var CHROME = 0xFFFAFAF8.toInt()

    /** Every rule and divider in the app is this, one pixel, and nothing heavier. */
    var HAIRLINE = 0xFFE4E2DD.toInt()

    /** "Saved", timestamps, meta lines under a title. */
    var SECONDARY = 0xFF8D8B84.toInt()

    /** Chevrons, and rows that are present but unavailable. */
    var TERTIARY = 0xFFA9A7A1.toInt()

    /** Undo and redo when their stack is empty. Still legible, clearly not pressable. */
    var DISABLED = 0xFFC6C4BE.toInt()

    /** The selected nib's background. The one fill that is neither ink nor paper. */
    var CHIP = 0xFFEEECE8.toInt()

    // ------------------------------------------------------------------ measurement

    /** True black paper, white ink, and greys re-derived for it. Set before any view is built (each Activity's onCreate). */
    var dark = false; private set
    /**
     * Ink only (2026-10-21: the Settings screen with "no grays in dark mode or light mode for any text or toggles"):
     * while a screen has this on, every text, icon, switch knob and slider number that would be a grey is drawn in INK.
     * Rules and outlines stay as they are. The Settings screen sets it as it comes to the front and clears it as it leaves.
     */
    var inkOnly = false
    private fun inked(color: Int): Int = if (inkOnly && (color == SECONDARY || color == TERTIARY || color == DISABLED)) INK else color
    fun setDark(on: Boolean) {
        dark = on
        // the panel follows the palette: dark pages are cleaned with the daemon's dark clean, not the flash (EpdBridgeBackend.waveFor)
        com.bookedos.reader.epd.EpdBridgeBackend.darkPages = on
        if (on) {
            INK = 0xFFFFFFFF.toInt(); PAPER = 0xFF000000.toInt(); CHROME = 0xFF0C0C0C.toInt(); HAIRLINE = 0xFF2A2A2A.toInt()
            SECONDARY = 0xFF9C9C98.toInt(); TERTIARY = 0xFF7A7A76.toInt(); DISABLED = 0xFF4A4A48.toInt(); CHIP = 0xFF202020.toInt()
            SHEET_EDGE = 0xFF3A3A3A.toInt(); ROW_RULE = 0xFF1E1E1E.toInt(); OUTLINE = 0xFF3C3C3A.toInt(); FIELD = 0xFF161616.toInt()
            DIALOG_INK = 0xFFFFFFFF.toInt()
        } else {
            DIALOG_INK = 0xFF0A0A09.toInt()
            INK = 0xFF0A0A09.toInt(); PAPER = 0xFFFFFFFF.toInt(); CHROME = 0xFFFAFAF8.toInt(); HAIRLINE = 0xFFE4E2DD.toInt()
            SECONDARY = 0xFF8D8B84.toInt(); TERTIARY = 0xFFA9A7A1.toInt(); DISABLED = 0xFFC6C4BE.toInt(); CHIP = 0xFFEEECE8.toInt()
            SHEET_EDGE = 0xFFD6D4CE.toInt(); ROW_RULE = 0xFFEEECE8.toInt(); OUTLINE = 0xFFCFCDC7.toInt(); FIELD = 0xFFF2F0EC.toInt()
        }
    }
    /**
     * A dialog builder whose dialogs clean the screen once they have gone (PanelClean). Every AlertDialog in the
     * app is built here, so none is left out.
     *
     * Light in dark mode too. The device's theme turns every dark system surface white and dark "on" colours black,
     * for the panel (booxtheme.sh, 2026-09-21), so a dark dialog was already drawn white with a black title. Its
     * list items were not: they take a fixed near-white from the dark theme that the remap never reaches, and every
     * list dialog in dark mode (sort, text size, font, flash-clean, the book menu) showed radio buttons with no words
     * beside them (found 2026-09-23). The light theme's list text is black, and nothing else about the dialog changes.
     * On dark pages (2026-10-16: "don't have the modal pop ups be in white") the same light theme with its colours
     * turned round in our own style (Theme.Reader.DialogDark: black paper, white edge, white ink, buttons and radios), so
     * the device's remap of dark surfaces never applies.
     */
    fun dialog(ctx: Context): android.app.AlertDialog.Builder =
        CleaningBuilder(ctx, if (dark) com.bookedos.reader.R.style.Theme_Reader_DialogDark else com.bookedos.reader.R.style.Theme_Reader_DialogLight)

    /**
     * A [dialog] of [items] to pick one from, [title] over them and Close under them (Libby's Subjects, fifty names and
     * more). The rows scroll in an [InkScroll], a flick a page and each scroll one clean of the list: AlertDialog's own
     * setItems list glided and stretched, and nothing cleaned it while the dialog was up (review, 2026-09-24 night). A
     * tap on a row answers [onPick] and closes the dialog, in setItems' order.
     */
    fun pickDialog(ctx: Context, title: String, items: List<String>, onPick: (Int) -> Unit): android.app.AlertDialog {
        lateinit var d: android.app.AlertDialog
        val rows = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(ctx, 6f), 0, dp(ctx, 6f)) }
        items.forEachIndexed { i, name ->
            rows.addView(TextView(ctx).apply {
                text = name; setTextColor(DIALOG_INK); setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f); gravity = Gravity.CENTER_VERTICAL
                minHeight = dp(ctx, 48f); setPadding(dp(ctx, 24f), dp(ctx, 8f), dp(ctx, 24f), dp(ctx, 8f))
                isClickable = true; setOnClickListener { onPick(i); d.dismiss() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        d = dialog(ctx).setTitle(title).setView(ScrollRail.around(ctx, rows)).setNegativeButton("Close", null).create()
        d.show()
        return d
    }

    /**
     * The ink of a text field inside [dialog]: black on the light dialog, white on the dark one (2026-10-16; until then the
     * dialog was light in dark mode too, and a field in [INK] showed nothing as it was typed in, found 2026-09-23).
     */
    var DIALOG_INK = 0xFF0A0A09.toInt(); private set

    /**
     * Hooks show and dismiss on the dialog it creates; a dismiss listener a caller sets still runs, first.
     *
     * And the note card's two rules (Modal.prepare), which these dialogs never had: no dim behind, which on this panel
     * is a grey wash over the whole screen painted in when the dialog opens and out when it closes, and no window
     * animation, whose frames the daemon paints in the fast two-tone waveform.
     */
    private class CleaningBuilder(private val host: Context, theme: Int) : android.app.AlertDialog.Builder(host, theme) {
        private var theirs: android.content.DialogInterface.OnDismissListener? = null
        override fun setOnDismissListener(l: android.content.DialogInterface.OnDismissListener?): android.app.AlertDialog.Builder { theirs = l; return this }
        override fun create(): android.app.AlertDialog = super.create().also { d ->
            // The empty platform style, not 0: 0 means "the theme's", and the window takes the theme's dialog
            // animation when it is built at show(), after this runs. The note card sets 0 only after its window exists.
            d.window?.let { w -> w.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND); w.setWindowAnimations(android.R.style.Animation) }
            d.setOnShowListener {
                if (host is LibraryActivity || host is AddBooksActivity || host is SettingsActivity) {
                    for (id in -3..-1) d.getButton(id)?.apply {
                        isAllCaps = false
                        typeface = android.graphics.Typeface.DEFAULT
                        minHeight = dp(host, 48f)
                    }
                }
                PanelClean.dialogShown(d)
            }
            d.setOnDismissListener { theirs?.onDismiss(it); PanelClean.dialogGone(d, host) }
        }
    }

    const val HEADER_DP = 56f
    const val RAIL_DP = 54f
    /**
     * Every box and button is a rectangle with these rounded corners, the search field's (2026-09-24: "Make all
     * surrounding boxes and buttons the rounded rectangle"), not a capsule or a circle; the small ones (a chip, a 38 dp
     * button) a little less. A switch's track keeps its own shape.
     */
    const val BOX_RADIUS_DP = 12f

    /**
     * A light line for an icon [sizeDp] across: the same drawn width at any size (IconDrawable's stroke grows with the
     * square of its size), about 1.4 dp on the Go 7. The shelf's header, its menus and Add books use it (the owner,
     * 2026-09-24: the view icons, the gear and Add books' icons looked too thick).
     */
    fun lightWeight(sizeDp: Float): Float = 0.66f * (22f / sizeDp) * (22f / sizeDp)
    const val SMALL_RADIUS_DP = 10f
    const val TAP_DP = 48f          // the smallest thing that can be hit while holding a stylus
    /** Below E-Ink Settings' 36 dp edge strip, which takes every touch along the top of the screen: the reading screens' top bar starts here. */
    const val TOP_CLEAR_DP = 40f
    const val TOOL_W_DP = 44f
    const val TOOL_H_DP = 40f
    const val NIB_W_DP = 34f
    const val TOOL_RADIUS_DP = 9f

    fun dp(ctx: Context, v: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics
    ).toInt()

    fun dpf(ctx: Context, v: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics
    )

    // ------------------------------------------------------------------ icons

    /**
     * The icon set, drawn as paths in a 24 x 24 box.
     *
     * Outlined at a constant 1.9 units, which lands on close to 2 physical pixels at the sizes the
     * rail uses. Anything thinner disappears into the panel's own texture once A2 has been over it.
     */
    enum class Icon { ZOOM, BACK, CHEVRON_DOWN, BOLT, SHARE, MORE, PEN, MARKER, ERASER, LASSO, TEXT,
        UNDO, REDO, COPY, MOVE, MOVE_DOWN, DELETE, PIN, CHECK, SEARCH, ADD, PAGES, SETTINGS,
        CLOSE, SAVE, CHEVRON_RIGHT, FOLDER, PDF, SORT, GLOBE, DOWNLOAD, BOOK, LIST, PIN_FILLED, GRABBER, BOOKS, MINUS,
        FILTER, CARD, VIEW_LIST, VIEW_GRID, VIEW_COMPACT, FILE, HOME }

    /** Paths that are stroked. */
    private fun strokePath(icon: Icon): Path? {
        val p = Path()
        when (icon) {
            Icon.BACK -> { p.moveTo(15f, 4.5f); p.lineTo(7.5f, 12f); p.lineTo(15f, 19.5f) }
            Icon.HOME -> {
                // a house: the roof over two walls, a door in the middle (the top bar, beside "Return to home")
                p.moveTo(3.5f, 11.5f); p.lineTo(12f, 4.5f); p.lineTo(20.5f, 11.5f)
                p.moveTo(5.5f, 10f); p.lineTo(5.5f, 19.5f); p.lineTo(18.5f, 19.5f); p.lineTo(18.5f, 10f)
                p.moveTo(10f, 19.5f); p.lineTo(10f, 14f); p.lineTo(14f, 14f); p.lineTo(14f, 19.5f)
            }
            Icon.CHEVRON_DOWN -> { p.moveTo(6f, 9.5f); p.lineTo(12f, 15.5f); p.lineTo(18f, 9.5f) }
            Icon.MORE -> return null
            Icon.SHARE -> {
                p.moveTo(12f, 3.5f); p.lineTo(12f, 15f)
                p.moveTo(7.5f, 8f); p.lineTo(12f, 3.5f); p.lineTo(16.5f, 8f)
                p.moveTo(5.5f, 12.5f); p.lineTo(5.5f, 20f); p.lineTo(18.5f, 20f); p.lineTo(18.5f, 12.5f)
            }
            Icon.PEN -> {
                p.moveTo(4f, 20f); p.lineTo(4f, 16f); p.lineTo(16f, 4f); p.lineTo(20f, 8f)
                p.lineTo(8f, 20f); p.close()
                p.moveTo(13.5f, 6.5f); p.lineTo(17.5f, 10.5f)
            }
            Icon.MARKER -> {
                p.moveTo(5f, 20f); p.lineTo(5f, 15.5f); p.lineTo(14.5f, 6f); p.lineTo(19f, 10.5f)
                p.lineTo(9.5f, 20f); p.close()
                p.moveTo(3f, 20f); p.lineTo(21f, 20f)
            }
            Icon.ERASER -> {
                p.moveTo(9.5f, 19.5f); p.lineTo(4f, 14f); p.lineTo(13f, 5f); p.lineTo(20f, 12f)
                p.lineTo(12f, 20f); p.lineTo(21f, 20f)
                p.moveTo(7f, 11f); p.lineTo(14f, 18f)
            }
            Icon.LASSO -> {
                // An oval with a short tail hanging off it: the shape a lasso leaves on the page,
                // and the only one in this set that has to read at 21 dp without a fill.
                p.addOval(RectF(2.5f, 3.5f, 21.5f, 14.5f), Path.Direction.CW)
                p.moveTo(11f, 14.3f); p.cubicTo(11.5f, 17f, 14f, 18f, 15f, 21f)
            }
            Icon.TEXT -> {
                p.moveTo(4f, 7f); p.lineTo(4f, 5f); p.lineTo(20f, 5f); p.lineTo(20f, 7f)
                p.moveTo(12f, 5f); p.lineTo(12f, 19f)
                p.moveTo(8.5f, 19f); p.lineTo(15.5f, 19f)
            }
            Icon.UNDO -> {
                p.moveTo(9f, 6f); p.lineTo(4.5f, 10.5f); p.lineTo(9f, 15f)
                p.moveTo(4.5f, 10.5f); p.lineTo(14f, 10.5f)
                p.cubicTo(19f, 10.5f, 19.5f, 19f, 13f, 19f)
            }
            Icon.REDO -> {
                p.moveTo(15f, 6f); p.lineTo(19.5f, 10.5f); p.lineTo(15f, 15f)
                p.moveTo(19.5f, 10.5f); p.lineTo(10f, 10.5f)
                p.cubicTo(5f, 10.5f, 4.5f, 19f, 11f, 19f)
            }
            Icon.COPY -> {
                p.addRoundRect(RectF(8f, 3.5f, 20.5f, 16f), 2f, 2f, Path.Direction.CW)
                p.moveTo(16f, 19.5f); p.lineTo(4.5f, 19.5f); p.lineTo(4.5f, 8f)
            }
            Icon.MOVE -> {
                p.moveTo(12f, 3f); p.lineTo(12f, 21f)
                p.moveTo(3f, 12f); p.lineTo(21f, 12f)
                p.moveTo(9f, 6f); p.lineTo(12f, 3f); p.lineTo(15f, 6f)
                p.moveTo(9f, 18f); p.lineTo(12f, 21f); p.lineTo(15f, 18f)
                p.moveTo(6f, 9f); p.lineTo(3f, 12f); p.lineTo(6f, 15f)
                p.moveTo(18f, 9f); p.lineTo(21f, 12f); p.lineTo(18f, 15f)
            }
            Icon.MOVE_DOWN -> {
                p.moveTo(12f, 4f); p.lineTo(12f, 17f)
                p.moveTo(7f, 12f); p.lineTo(12f, 17f); p.lineTo(17f, 12f)
                p.moveTo(4f, 20.5f); p.lineTo(20f, 20.5f)
            }
            Icon.DELETE -> {
                p.moveTo(4.5f, 6.5f); p.lineTo(19.5f, 6.5f)
                p.moveTo(9.5f, 6.5f); p.lineTo(9.5f, 4f); p.lineTo(14.5f, 4f); p.lineTo(14.5f, 6.5f)
                p.moveTo(6.5f, 6.5f); p.lineTo(7.5f, 20.5f); p.lineTo(16.5f, 20.5f); p.lineTo(17.5f, 6.5f)
                p.moveTo(10.5f, 10f); p.lineTo(10.5f, 17f)
                p.moveTo(13.5f, 10f); p.lineTo(13.5f, 17f)
            }
            Icon.PIN_FILLED -> return null
            Icon.PIN -> {
                // an outlined bookmark ribbon; the filled one read as a blob on the panel
                p.moveTo(6.5f, 3.5f); p.lineTo(17.5f, 3.5f); p.lineTo(17.5f, 20.5f); p.lineTo(12f, 16f); p.lineTo(6.5f, 20.5f); p.close()
            }
            Icon.CHECK -> { p.moveTo(4.5f, 12.5f); p.lineTo(9.5f, 17.5f); p.lineTo(19.5f, 6.5f) }
            Icon.SEARCH -> {
                p.addCircle(10.5f, 10.5f, 6f, Path.Direction.CW)
                p.moveTo(14.9f, 14.9f); p.lineTo(20.5f, 20.5f)
            }
            Icon.ZOOM -> {
                // a magnifier with a plus in the lens
                p.addCircle(10.5f, 10.5f, 6.5f, Path.Direction.CW)
                p.moveTo(15.3f, 15.3f); p.lineTo(20.5f, 20.5f)
                p.moveTo(10.5f, 7.5f); p.lineTo(10.5f, 13.5f); p.moveTo(7.5f, 10.5f); p.lineTo(13.5f, 10.5f)
            }
            Icon.ADD -> { p.moveTo(12f, 4.5f); p.lineTo(12f, 19.5f); p.moveTo(4.5f, 12f); p.lineTo(19.5f, 12f) }
            Icon.MINUS -> { p.moveTo(4.5f, 12f); p.lineTo(19.5f, 12f) }
            Icon.PAGES -> {
                p.addRoundRect(RectF(3.5f, 6.5f, 14f, 20.5f), 1.5f, 1.5f, Path.Direction.CW)
                p.moveTo(7f, 3.5f); p.lineTo(20.5f, 3.5f); p.lineTo(20.5f, 17f)
            }
            Icon.SETTINGS -> {
                // a gear: eight teeth on a 24-unit grid, hub in the middle
                val teeth = 6; val outer = 9.4f; val inner = 7.3f
                for (k in 0 until teeth * 2) {
                    val a0 = Math.PI * 2 * k / (teeth * 2) - Math.PI / 2
                    val a1 = Math.PI * 2 * (k + 1) / (teeth * 2) - Math.PI / 2
                    val r = if (k % 2 == 0) outer else inner
                    val ax = 12f + (r * Math.cos(a0)).toFloat(); val ay = 12f + (r * Math.sin(a0)).toFloat()
                    val bx = 12f + (r * Math.cos(a1)).toFloat(); val by = 12f + (r * Math.sin(a1)).toFloat()
                    if (k == 0) p.moveTo(ax, ay) else p.lineTo(ax, ay)
                    p.lineTo(bx, by)
                }
                p.close()
                p.addCircle(12f, 12f, 3f, Path.Direction.CW)
            }
            Icon.BOLT -> { p.moveTo(13f, 2.5f); p.lineTo(5f, 13.5f); p.lineTo(11f, 13.5f)
                p.lineTo(10f, 21.5f); p.lineTo(18f, 10f); p.lineTo(12f, 10f); p.close() }
            Icon.CLOSE -> {
                p.moveTo(5.5f, 5.5f); p.lineTo(18.5f, 18.5f)
                p.moveTo(18.5f, 5.5f); p.lineTo(5.5f, 18.5f)
            }
            Icon.CHEVRON_RIGHT -> { p.moveTo(9.5f, 6f); p.lineTo(15.5f, 12f); p.lineTo(9.5f, 18f) }
            Icon.BOOKS -> {
                // three books standing on a shelf, different heights, one leaning
                p.addRoundRect(RectF(3.5f, 5f, 8f, 20.5f), 1f, 1f, Path.Direction.CW)
                p.addRoundRect(RectF(9.5f, 8f, 14f, 20.5f), 1f, 1f, Path.Direction.CW)
                p.moveTo(15f, 7.5f); p.lineTo(19.5f, 6f); p.lineTo(21f, 19.5f); p.lineTo(16.5f, 20.5f); p.close()
            }
            Icon.GRABBER -> { for (y in listOf(9f, 15f)) { p.moveTo(5f, y); p.lineTo(19f, y) } }
            Icon.FILTER -> {
                // three rules, each shorter than the one above: narrowing down (the Libby tab's filters)
                p.moveTo(4f, 7f); p.lineTo(20f, 7f)
                p.moveTo(7f, 12f); p.lineTo(17f, 12f)
                p.moveTo(10f, 17f); p.lineTo(14f, 17f)
            }
            Icon.VIEW_LIST -> {
                // the shelf as rows: each a small cover and its line
                for (y in listOf(4.5f, 13f)) { p.addRoundRect(RectF(3.5f, y, 8.5f, y + 6.5f), 1f, 1f, Path.Direction.CW); p.moveTo(11.5f, y + 2f); p.lineTo(20.5f, y + 2f); p.moveTo(11.5f, y + 5f); p.lineTo(17f, y + 5f) }
            }
            Icon.VIEW_GRID -> {
                // the shelf as covers: four books, two by two, each taller than wide
                for (x in listOf(4f, 13f)) for (y in listOf(3f, 12.5f)) p.addRoundRect(RectF(x, y, x + 7f, y + 8.5f), 1f, 1f, Path.Direction.CW)
            }
            Icon.VIEW_COMPACT -> {
                // the shelf as lines of text only, close together
                for (y in listOf(5f, 9.7f, 14.3f, 19f)) { p.moveTo(4f, y); p.lineTo(20f, y) }
            }
            Icon.CARD -> {
                // a library card: the card, a stripe for the barcode, and two lines of name
                p.addRoundRect(RectF(3f, 5.5f, 21f, 18.5f), 2f, 2f, Path.Direction.CW)
                p.moveTo(6.5f, 9.5f); p.lineTo(13f, 9.5f)
                p.moveTo(6.5f, 12.5f); p.lineTo(11f, 12.5f)
                p.moveTo(15.5f, 15f); p.lineTo(15.5f, 9f); p.moveTo(17.5f, 15f); p.lineTo(17.5f, 9f)
            }
            Icon.LIST -> {
                // a table of contents: three entries, each a dot and a line
                for (y in listOf(6.5f, 12f, 17.5f)) { p.moveTo(4.5f, y); p.lineTo(5.5f, y); p.moveTo(9.5f, y); p.lineTo(20f, y) }
            }
            Icon.GLOBE -> {
                p.addCircle(12f, 12f, 8.5f, Path.Direction.CW)
                p.moveTo(3.5f, 12f); p.lineTo(20.5f, 12f)
                p.moveTo(12f, 3.5f); p.cubicTo(8f, 7f, 8f, 17f, 12f, 20.5f)
                p.moveTo(12f, 3.5f); p.cubicTo(16f, 7f, 16f, 17f, 12f, 20.5f)
            }
            Icon.DOWNLOAD -> {
                p.moveTo(12f, 3.5f); p.lineTo(12f, 15f)
                p.moveTo(7.5f, 10.5f); p.lineTo(12f, 15f); p.lineTo(16.5f, 10.5f)
                p.moveTo(4.5f, 19.5f); p.lineTo(19.5f, 19.5f)
            }
            Icon.BOOK -> {
                p.moveTo(12f, 7f); p.cubicTo(10f, 5f, 7f, 4.5f, 3.5f, 5f); p.lineTo(3.5f, 18.5f)
                p.cubicTo(7f, 18f, 10f, 18.5f, 12f, 20.5f); p.cubicTo(14f, 18.5f, 17f, 18f, 20.5f, 18.5f)
                p.lineTo(20.5f, 5f); p.cubicTo(17f, 4.5f, 14f, 5f, 12f, 7f); p.lineTo(12f, 20.5f)
            }
            Icon.FOLDER -> {
                // a plain folder, soft corners, the tab on the left and the front's edge under it; no plus inside, which at
                // this size only crowded it (2026-09-23: "a bit larger and cleaner looking")
                p.moveTo(3.5f, 7f); p.quadTo(3.5f, 5.5f, 5f, 5.5f); p.lineTo(9f, 5.5f); p.lineTo(11f, 7.5f); p.lineTo(19f, 7.5f)
                p.quadTo(20.5f, 7.5f, 20.5f, 9f); p.lineTo(20.5f, 17f); p.quadTo(20.5f, 18.5f, 19f, 18.5f)
                p.lineTo(5f, 18.5f); p.quadTo(3.5f, 18.5f, 3.5f, 17f); p.close()
                p.moveTo(3.5f, 10.5f); p.lineTo(20.5f, 10.5f)
            }
            Icon.PDF, Icon.FILE -> {
                // a page with its corner folded and two lines of text: a PDF, or any one file (Add books, "File")
                p.moveTo(6f, 3.5f); p.lineTo(14f, 3.5f); p.lineTo(18.5f, 8f); p.lineTo(18.5f, 20.5f)
                p.lineTo(6f, 20.5f); p.close()
                p.moveTo(14f, 3.5f); p.lineTo(14f, 8f); p.lineTo(18.5f, 8f)
                p.moveTo(9f, 12.5f); p.lineTo(15.5f, 12.5f); p.moveTo(9f, 16f); p.lineTo(13.5f, 16f)
            }
            Icon.SORT -> {
                p.moveTo(9f, 5f); p.lineTo(12f, 2.5f); p.lineTo(15f, 5f)
                p.moveTo(9f, 19f); p.lineTo(12f, 21.5f); p.lineTo(15f, 19f)
            }
            Icon.SAVE -> {
                p.moveTo(4f, 6f); p.lineTo(4f, 18f); p.lineTo(20f, 18f); p.lineTo(20f, 9f)
                p.lineTo(17f, 6f); p.close()
                p.moveTo(8f, 6f); p.lineTo(8f, 11f); p.lineTo(15f, 11f); p.lineTo(15f, 6f)
                p.moveTo(7.5f, 18f); p.lineTo(7.5f, 14f); p.lineTo(16.5f, 14f); p.lineTo(16.5f, 18f)
            }
        }
        return p
    }

    /** The two icons that are dots rather than outlines. */
    private fun fillPath(icon: Icon): Path? = when (icon) {
        Icon.MORE -> Path().apply {
            addCircle(12f, 5.2f, 1.9f, Path.Direction.CW)
            addCircle(12f, 12f, 1.9f, Path.Direction.CW)
            addCircle(12f, 18.8f, 1.9f, Path.Direction.CW)
        }
        Icon.PIN_FILLED -> Path().apply { moveTo(6.5f, 3.5f); lineTo(17.5f, 3.5f); lineTo(17.5f, 20.5f); lineTo(12f, 16f); lineTo(6.5f, 20.5f); close() }
        else -> null
    }

    /**
     * An icon at a given size and colour.
     *
     * The stroke is scaled with the icon rather than fixed, so a 15 dp pin and a 22 dp back arrow
     * have the same visual weight. Anti-aliasing is on: the chrome is redrawn by Android with a
     * quality waveform, not by the ink path, so it gets the panel's full grey range.
     */
    /**
     * [weight] scales the line: the stroke is set in pixels and then drawn on a canvas scaled to the icon, so it grows
     * with the square of the size, and a larger icon wants a lighter weight to match the header's at 22 dp.
     */
    class IconDrawable(private val icon: Icon, private val sizePx: Int, tintIn: Int, private val weight: Float = 1f) : Drawable() {
        private var tint: Int = inked(tintIn)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        override fun getIntrinsicWidth() = sizePx
        override fun getIntrinsicHeight() = sizePx

        override fun draw(canvas: Canvas) {
            val b = bounds
            val s = minOf(b.width(), b.height()) / 24f
            if (s <= 0f) return
            stroke.color = tint; fill.color = tint
            stroke.strokeWidth = 1.15f * s * weight
            val save = canvas.save()
            canvas.translate(b.left + (b.width() - 24f * s) / 2f, b.top + (b.height() - 24f * s) / 2f)
            canvas.scale(s, s)
            strokePath(icon)?.let { canvas.drawPath(it, stroke) }
            fillPath(icon)?.let { canvas.drawPath(it, fill) }
            canvas.restoreToCount(save)
        }

        fun recolour(c: Int) { if (c != tint) { tint = c; invalidateSelf() } }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(cf: ColorFilter?) {}
        @Deprecated("deprecated in Drawable") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    // ------------------------------------------------------------------ components

    /**
     * A round-cornered icon button.
     *
     * Selection inverts it: ink fill, paper glyph. That is one update and reads at arm's length,
     * where a tint change or a shadow would read as nothing at all.
     */
    class IconButton(
        ctx: Context, val icon: Icon, sizeDp: Float = 21f,
        wDp: Float = TOOL_W_DP, hDp: Float = TOOL_H_DP, weight: Float = 1f
    ) : ImageView(ctx) {
        private val glyph = IconDrawable(icon, dp(ctx, sizeDp), INK, weight)
        private var on = false
        private var enabledTint = INK

        init {
            setImageDrawable(glyph)
            scaleType = ScaleType.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(ctx, wDp), dp(ctx, hDp))
            isClickable = true
            isFocusable = true
            setSelectedState(false)
        }

        fun setSelectedState(v: Boolean) {
            on = v
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpf(context, TOOL_RADIUS_DP)
                setColor(if (v) INK else Color.TRANSPARENT)
            }
            glyph.recolour(if (v) PAPER else enabledTint)
        }

        /** Undo and redo go grey rather than vanishing, so the rail keeps its shape. */
        fun setAvailable(v: Boolean) {
            enabledTint = if (v) INK else DISABLED
            isEnabled = v
            if (!on) glyph.recolour(enabledTint)
        }

        /** For the inverted select rail, where the whole bar is ink and the glyphs are paper. */
        fun setOnDark() {
            enabledTint = PAPER
            glyph.recolour(PAPER)
        }
    }

    /** The nib sizes, shown as the dot they will actually draw rather than as a number. */
    // ------------------------------------------------------------------ building blocks

    fun hairline(ctx: Context): View = View(ctx).apply {
        setBackgroundColor(HAIRLINE)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
    }

    /** A vertical hairline, the one used between the tools and the nibs. */
    fun vrule(ctx: Context, heightDp: Float = 26f, marginDp: Float = 10f): View = View(ctx).apply {
        setBackgroundColor(HAIRLINE)
        layoutParams = LinearLayout.LayoutParams(1, dp(ctx, heightDp)).apply {
            leftMargin = dp(ctx, marginDp); rightMargin = dp(ctx, marginDp)
            gravity = Gravity.CENTER_VERTICAL
        }
    }

    fun spacer(ctx: Context): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
    }

    fun bar(ctx: Context, heightDp: Float, bg: Int, padLeftDp: Float = 0f, padRightDp: Float = 0f):
        LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(bg)
        setPadding(dp(ctx, padLeftDp), 0, dp(ctx, padRightDp), 0)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, heightDp)
        )
    }

    private val brandFaces = HashMap<String, android.graphics.Typeface>()
    /** The wordmark's faces (Montserrat, bundled): "Bold" for the first word, "Regular" for the second. */
    fun brandTypeface(ctx: Context, weight: String = "Bold"): android.graphics.Typeface =
        brandFaces.getOrPut(weight) { try { android.graphics.Typeface.createFromAsset(ctx.assets, "fonts/Montserrat-$weight.ttf") } catch (_: Exception) { if (weight == "Bold") android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT } }

    /** "Booked" bold, the second word regular, set tight, in the boot logo's lettering. */
    fun brandText(ctx: Context, first: String, second: String): CharSequence =
        android.text.SpannableString(first + second).apply {
            setSpan(android.text.style.TypefaceSpan(brandTypeface(ctx, "Bold")), 0, first.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(android.text.style.TypefaceSpan(brandTypeface(ctx, "Regular")), first.length, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

    fun wordmark(ctx: Context, sizeSp: Float = 24f, second: String = "Reader"): TextView = TextView(ctx).apply {
        text = brandText(ctx, second, "")
        setTextColor(INK); setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        letterSpacing = -0.02f; includeFontPadding = false; gravity = Gravity.CENTER_VERTICAL; maxLines = 1
    }

    /** A screen header: back arrow, title, optional actions. Same bar on every screen that is not the library. */
    fun header(ctx: Context, title: String, onBack: () -> Unit): LinearLayout = bar(ctx, HEADER_DP, PAPER, 4f, 8f).apply {
        addView(IconButton(ctx, Icon.BACK, 22f, TAP_DP, TAP_DP).apply { setOnClickListener { onBack() } })
        val regular = (ctx is SettingsActivity || ctx is AddBooksActivity)
        addView(text(ctx, title, if (regular) 21f else 18f, if (regular) 400 else 500).apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f); setPadding(dp(ctx, 4f), 0, 0, 0); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
    }

    /** The one text field style: outlined, 48 dp, an optional leading icon. */
    /** A text field: its outline, its icon and its hint all in ink, no greys (2026-09-23, the shelf's search). */
    fun field(ctx: Context, hintText: String, icon: Icon? = null): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 48f))
        background = GradientDrawable().apply { cornerRadius = dpf(ctx, 12f); setColor(PAPER); setStroke(dp(ctx, 1.5f), INK) }
        setPadding(dp(ctx, 14f), 0, dp(ctx, 14f), 0)
        if (icon != null) addView(ImageView(ctx).apply { setImageDrawable(IconDrawable(icon, dp(ctx, 20f), INK)); layoutParams = LinearLayout.LayoutParams(dp(ctx, 20f), dp(ctx, 20f)).apply { rightMargin = dp(ctx, 10f) } })
        addView(SteadyEdit(ctx).apply {
            hint = hintText; setTextColor(INK); setHintTextColor(INK); setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            background = null; setPadding(0, 0, 0, 0); maxLines = 1; isSingleLine = true; includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
    }
    fun fieldEdit(f: LinearLayout): android.widget.EditText = f.getChildAt(f.childCount - 1) as android.widget.EditText

    /** A list row's sign that a bookmark lies in it (the contents): the reading screen's filled bookmark, small, in ink. */
    fun bookmarkMark(ctx: Context): android.widget.ImageView = android.widget.ImageView(ctx).apply {
        setImageDrawable(IconDrawable(Icon.PIN_FILLED, dp(ctx, 18f), INK))
        scaleType = android.widget.ImageView.ScaleType.CENTER
        contentDescription = "Bookmarked"
        layoutParams = android.widget.LinearLayout.LayoutParams(dp(ctx, 30f), dp(ctx, 30f))
    }

    fun text(ctx: Context, s: String, sizeSp: Float, weight: Int = 400, color: Int = INK): TextView =
        TextView(ctx).apply {
            text = s
            setTextColor(inked(color))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            typeface = android.graphics.Typeface.create(
                android.graphics.Typeface.SANS_SERIF,
                if (weight >= 500) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL
            )
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
        }

    /**
     * The "Ink paused" pill.
     *
     * It is not decoration. Every sheet in this app covers the writing rectangle, and when that
     * happens the app withdraws its pad_rect so the daemon stops painting raw pen straight to the
     * panel. The pill is the honest report of that, and "Saved" is what shows the rest of the time.
     */
    fun pausedPill(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(ctx, 10f), 0, dp(ctx, 10f), 0)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpf(ctx, SMALL_RADIUS_DP)
            setColor(INK)
        }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(ctx, 30f)
        )
        addView(ImageView(ctx).apply {
            setImageDrawable(IconDrawable(Icon.BOLT, dp(ctx, 15f), PAPER))
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 15f), dp(ctx, 15f)).apply {
                rightMargin = dp(ctx, 6f)
            }
        })
        addView(text(ctx, "Ink paused", 11.5f, 500, PAPER))
    }

    // ------------------------------------------------------------------ sheets

    /** The one border the design uses that is not the hairline: the lip of a sheet. */
    var SHEET_EDGE = 0xFFD6D4CE.toInt()

    /** The lighter rule used between rows inside a sheet. */
    var ROW_RULE = 0xFFEEECE8.toInt()

    /** The outline on an unselected segment or an outline button. */
    var OUTLINE = 0xFFCFCDC7.toInt()

    /**
     * A sheet.
     *
     * It fills the screen and is clickable, so nothing behind it can be drawn on or tapped while it
     * is up. That matters more here than in most apps: the daemon paints from the digitizer without
     * knowing a sheet exists, so the view being on top is not by itself enough. The caller pairs
     * this with withdrawing pad_rect, and the header says "Ink paused" while it is open.
     *
     * [full]: the panel takes the whole height and [content] the rest under the head, for a sheet whose rows should not
     * move when what is in them grows or shrinks (the status line settings).
     */
    class Sheet(ctx: Context, title: String, full: Boolean, onClose: () -> Unit, close: Boolean = true) : FrameLayout(ctx) {
        constructor(ctx: Context, title: String, onClose: () -> Unit) : this(ctx, title, false, onClose)

        /** Rows go in here. */
        val content: LinearLayout = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        init {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            isClickable = true      // swallow everything aimed at the paper underneath
            val panel = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(PAPER)
                // the panel keeps every tap on it: one that no row takes is not a tap around the sheet, which a screen may
                // take for closing it (the reading screen)
                isClickable = true
                layoutParams = LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, if (full) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM
                ).apply {
                    // a full-height sheet's header would sit under E-Ink Settings' edge strip, which takes every touch in
                    // the top 36 dp of the screen: its close button was dead there (the status line settings in a reading
                    // screen, seen on the Go 7, 2026-09-24). It starts under the strip: TOP_CLEAR_DP from the top of the
                    // glass, less what already covers it (Settings' status bar), measured where the sheet lands.
                    if (full) topMargin = dp(ctx, TOP_CLEAR_DP)
                }
            }
            // where it landed decides it, and the panel is laid out again in the same pass (a later pass would be a
            // second repaint of the panel)
            if (full) addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                val at = IntArray(2).also { v.getLocationOnScreen(it) }[1]
                val lp = panel.layoutParams as LayoutParams
                val want = (dp(ctx, TOP_CLEAR_DP) - at).coerceAtLeast(0)
                if (lp.topMargin != want) {
                    lp.topMargin = want
                    panel.measure(MeasureSpec.makeMeasureSpec(v.width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec((v.height - want).coerceAtLeast(0), MeasureSpec.EXACTLY))
                    panel.layout(0, want, v.width, v.height)
                }
            }
            panel.addView(View(ctx).apply {
                setBackgroundColor(SHEET_EDGE)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
            })
            val head = bar(ctx, 58f, PAPER, 20f, 6f)
            head.addView(text(ctx, title, 17f, 500).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            // [close] false: no X in the head (the text panel; a tap on the page or Back closes it, the owner 2026-09-26)
            if (close) head.addView(IconButton(ctx, Icon.CLOSE, 22f, TAP_DP, TAP_DP).apply {
                setOnClickListener { onClose() }
            })
            panel.addView(head)
            panel.addView(hairline(ctx))
            panel.addView(content, if (full) LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(panel)
        }
    }

    /** The segmented control the design uses for every "which of these" choice. */
    fun segmented(ctx: Context, labels: List<String>, selected: Int, onPick: (Int) -> Unit): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 44f)
            ).apply {
                leftMargin = dp(ctx, 20f); rightMargin = dp(ctx, 20f); topMargin = dp(ctx, 18f)
            }
            labels.forEachIndexed { i, label ->
                val on = i == selected
                addView(text(ctx, label, 12.5f, 500, if (on) PAPER else INK).apply {
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        setColor(if (on) INK else PAPER)
                        setStroke(1, if (on) INK else OUTLINE)
                        val r = dpf(ctx, 8f)
                        cornerRadii = when (i) {
                            0 -> floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
                            labels.size - 1 -> floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
                            else -> FloatArray(8)
                        }
                    }
                    setOnClickListener { onPick(i) }
                })
            }
        }

    /**
     * A section label: "Format", "Paper", and so on. Ink, a shade bigger and heavier than it was, with more air above
     * it, so the sections read as sections (2026-09-27: they "visually melt together").
     */
    fun sectionLabel(ctx: Context, s: String): TextView =
        text(ctx, s.uppercase(), 13f, 600, INK).apply {
            letterSpacing = 0.08f
            setPadding(dp(ctx, 20f), dp(ctx, 30f), dp(ctx, 20f), dp(ctx, 10f))
        }

    /**
     * The box a settings section's rows sit in: an outlined rounded rectangle (BOX_RADIUS_DP, no pill), 12 dp in from
     * the screen's edges, so where one section ends and the next begins is drawn, not implied by a gap.
     */
    fun sectionBox(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        clipToOutline = true
        background = GradientDrawable().apply { cornerRadius = dpf(ctx, BOX_RADIUS_DP); setColor(PAPER); setStroke(dp(ctx, 1.2f).coerceAtLeast(2), OUTLINE) }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(ctx, 12f); rightMargin = dp(ctx, 12f); bottomMargin = dp(ctx, 4f)
        }
    }

    /**
     * A choice row: a check slot that stays reserved whether or not it is ticked, a title with a
     * subtitle under it, and a value on the right. The slot is reserved on purpose, so picking a
     * different row does not shift every title sideways by 22 dp.
     */
    fun choiceRow(
        ctx: Context, title: String, hint: String, value: String, checked: Boolean, valueFace: android.graphics.Typeface? = null, onPick: () -> Unit
    ): LinearLayout = choiceRow(ctx, title, hint, value, checked, checkable = false, chevron = true, valueFace = valueFace, onPick = onPick)

    /** [valueFace]: the value drawn in a typeface of its own (the reading font's name in that font), else the app's. */
    fun choiceRow(
        ctx: Context, title: String, hint: String, value: String, checked: Boolean, checkable: Boolean, chevron: Boolean, valueFace: android.graphics.Typeface? = null, onPick: () -> Unit
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(ctx, 20f), 0, dp(ctx, 20f), 0)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, if (hint.isEmpty()) 58f else 68f))
        setOnClickListener { onPick() }
        if (checkable) addView(ImageView(ctx).apply {
            if (checked) setImageDrawable(IconDrawable(Icon.CHECK, dp(ctx, 20f), INK))
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 22f), dp(ctx, 20f)).apply {
                rightMargin = dp(ctx, 14f)
            }
        })
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(text(ctx, title, 16f))
            if (hint.isNotEmpty()) addView(text(ctx, hint, 13.5f, 400, TERTIARY).apply {
                setPadding(0, dp(ctx, 4f), 0, 0)
            })
        })
        if (value.isNotEmpty()) addView(text(ctx, value, 14.5f, 400, SECONDARY).apply { maxLines = 1; setPadding(dp(ctx, 12f), 0, 0, 0); if (valueFace != null) typeface = valueFace })
        if (chevron) addView(ImageView(ctx).apply {
            setImageDrawable(IconDrawable(Icon.CHEVRON_RIGHT, dp(ctx, 18f), TERTIARY))
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 18f), dp(ctx, 18f)).apply { leftMargin = dp(ctx, 8f) }
        })
    }

    /**
     * The typeface that stands for a reading font family on the settings screen. A bundled family is its own file
     * (assets/fonts/reading). The engine's own families are drawn with the platform's serif, sans and mono, their close
     * relatives; "" (the book's own fonts) is shown as serif, which is what the engine falls back to when a book names
     * none.
     */
    fun readingFace(ctx: Context, family: String, bold: Boolean): android.graphics.Typeface {
        com.bookedos.reader.data.Typography.BUNDLED[family]?.let { stem ->
            val key = "$stem-${if (bold) "Bold" else "Regular"}"
            readingFaces[key]?.let { return it }
            try { return android.graphics.Typeface.createFromAsset(ctx.assets, "${com.bookedos.reader.data.BookedFonts.ASSET_DIR}/$key.ttf").also { readingFaces[key] = it } } catch (_: Exception) {}
        }
        val base = when (family) {
            "sans-serif" -> android.graphics.Typeface.SANS_SERIF
            "monospace" -> android.graphics.Typeface.MONOSPACE
            else -> android.graphics.Typeface.SERIF
        }
        return android.graphics.Typeface.create(base, if (bold) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
    }
    private val readingFaces = HashMap<String, android.graphics.Typeface>()

    /**
     * A picker of reading fonts: each [names] entry drawn in its own [faces] typeface, so the row shows the font rather
     * than naming it (2026-09-26: "font type needs to be visually representative of the font"). The dialog's own
     * single-choice rows, the face travelling as a span on the label; [hints] under each name in the app's face.
     */
    fun fontPicker(ctx: Context, title: String, names: List<String>, hints: List<String>, faces: List<android.graphics.Typeface>, current: Int, onPick: (Int) -> Unit): android.app.AlertDialog {
        val labels = Array<CharSequence>(names.size) { i ->
            val head = names[i]; val hint = hints[i]
            android.text.SpannableString(if (hint.isEmpty()) head else "$head\n$hint").apply {
                setSpan(android.text.style.TypefaceSpan(faces[i]), 0, head.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(android.text.style.AbsoluteSizeSpan(dp(ctx, 19f)), 0, head.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (hint.isNotEmpty()) {
                    setSpan(android.text.style.AbsoluteSizeSpan(dp(ctx, 12.5f)), head.length + 1, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(android.text.style.ForegroundColorSpan(0xFF6A6A66.toInt()), head.length + 1, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        }
        return dialog(ctx).setTitle(title).setSingleChoiceItems(labels, current) { d, i -> onPick(i); d.dismiss() }.show()
    }

    /**
     * A picker of [sizes] (points), each row drawn in [face] at its own size on the page's scale ([pxPerPt]): the
     * picker shows the sizes rather than naming them. The rows are the dialog's own single-choice rows (the mark on
     * the left, as in every other picker here); the size and face travel as spans on the labels.
     */
    fun sizePicker(ctx: Context, title: String, sizes: FloatArray, current: Float, face: android.graphics.Typeface, pxPerPt: Float, onPick: (Int) -> Unit): android.app.AlertDialog {
        val labels = Array<CharSequence>(sizes.size) { i ->
            android.text.SpannableString("${sizes[i].toInt()} pt").apply {
                setSpan(android.text.style.AbsoluteSizeSpan((sizes[i] * pxPerPt).toInt()), 0, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(android.text.style.TypefaceSpan(face), 0, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        return dialog(ctx).setTitle(title).setSingleChoiceItems(labels, sizes.indexOfFirst { it == current }) { d, i -> onPick(i); d.dismiss() }.show()
    }

    /**
     * A row with a switch. The track fills when on, which is the only state change on the panel. Switched off by something
     * else ([enabled] false), it is drawn grey whichever way it stands, so it never reads as a live On (review, U1).
     */
    /**
     * A strip of [count] stops, numbered 1 to [count] under them, the [current] one filled: a number picked on the row
     * itself, no dialog (Settings, Auto Clean Screen, 2026-10-01: "instead of a popup just have a slider that's
     * 1-10"). A tap on a stop picks it, and so does a drag let go over one, as on the text panel's size strip.
     */
    class StepSlider(ctx: Context, private val count: Int, private val current: Int, private val onPick: (Int) -> Unit) : View(ctx) {
        private val ink = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = INK }
        private val line = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = OUTLINE; strokeWidth = dpf(ctx, 2f) }
        private val ring = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = INK; style = android.graphics.Paint.Style.STROKE; strokeWidth = dpf(ctx, 1.5f) }
        private val hole = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = PAPER }
        private val num = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = android.graphics.Paint.Align.CENTER
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13f, ctx.resources.displayMetrics)
        }
        private val plain = android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, android.graphics.Typeface.NORMAL)
        private val bold = android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, android.graphics.Typeface.BOLD)
        init {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 68f))
            contentDescription = "$current of $count"
        }
        private val pad get() = dpf(context, 14f)
        /** where stop [i] (1 to [count]) sits across the strip */
        fun stopX(i: Int): Float = pad + (width - 2 * pad) * (i - 1) / (count - 1)
        override fun onDraw(c: android.graphics.Canvas) {
            val cy = dpf(context, 22f)
            c.drawLine(stopX(1), cy, stopX(count), cy, line)
            for (i in 1..count) {
                val x = stopX(i)
                if (i == current) c.drawCircle(x, cy, dpf(context, 9f), ink)
                else { c.drawCircle(x, cy, dpf(context, 5f), hole); c.drawCircle(x, cy, dpf(context, 5f), ring) }
                num.color = if (i == current) INK else inked(SECONDARY); num.typeface = if (i == current) bold else plain
                c.drawText(i.toString(), x, cy + dpf(context, 30f), num)
            }
        }
        override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
            if (e.actionMasked == android.view.MotionEvent.ACTION_UP && width > 2 * pad) {
                val i = ((e.x - pad) / ((width - 2 * pad) / (count - 1)) + 0.5f).toInt().coerceIn(0, count - 1) + 1
                if (i != current) onPick(i)
            }
            return true
        }
    }

    fun switchRow(ctx: Context, label: String, on: Boolean, enabled: Boolean, hint: String = "", onToggle: () -> Unit):
        LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(ctx, 20f), 0, dp(ctx, 20f), 0)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, if (hint.isEmpty()) 60f else 74f))
        if (enabled) setOnClickListener { onToggle() }
        // with a hint under it, as a choice row has (what the switch does, or what it needs first)
        if (hint.isEmpty()) addView(text(ctx, label, 16f, 400, if (enabled) INK else TERTIARY).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }) else addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(ctx, 12f) }
            addView(text(ctx, label, 16f, 400, if (enabled) INK else TERTIARY))
            addView(text(ctx, hint, 13.5f, 400, TERTIARY).apply { setPadding(0, dp(ctx, 4f), 0, 0); setLineSpacing(0f, 1.2f) })
        })
        addView(FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 48f), dp(ctx, 28f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpf(ctx, 14f)
                setColor(if (on && enabled) INK else PAPER)
                setStroke(if (inkOnly) dp(ctx, 1.5f) else 1, if ((on && enabled) || inkOnly) INK else OUTLINE)
            }
            addView(View(ctx).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (on && enabled) PAPER else if (inkOnly) INK else if (enabled) TERTIARY else OUTLINE)
                }
                layoutParams = FrameLayout.LayoutParams(dp(ctx, 20f), dp(ctx, 20f), Gravity.CENTER_VERTICAL).apply {
                    leftMargin = dp(ctx, if (on) 23f else 3f)
                }
            })
        })
    }

    /** The two buttons at the foot of a sheet: one outlined, one filled. */
    fun pillButton(ctx: Context, label: String, icon: Icon?, filled: Boolean, onClick: () -> Unit):
        LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(0, dp(ctx, 52f), 1f)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpf(ctx, BOX_RADIUS_DP)
            setColor(if (filled) INK else PAPER)
            if (!filled) setStroke(1, OUTLINE)
        }
        setOnClickListener { onClick() }
        if (icon != null) addView(ImageView(ctx).apply {
            setImageDrawable(IconDrawable(icon, dp(ctx, 19f), if (filled) PAPER else INK))
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 19f), dp(ctx, 19f)).apply {
                rightMargin = dp(ctx, 8f)
            }
        })
        addView(text(ctx, label, 14.5f, 500, if (filled) PAPER else INK).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
    }

    /** The closing line of a sheet: what the button you are about to press actually does. */
    fun sheetNote(ctx: Context, s: String): TextView =
        text(ctx, s, 12.5f, 400, TERTIARY).apply {
            setPadding(dp(ctx, 20f), dp(ctx, 12f), dp(ctx, 20f), dp(ctx, 18f))
            setLineSpacing(0f, 1.5f)
            gravity = Gravity.START
        }

    /** A rule between rows inside a sheet, lighter than the hairline that separates regions. */
    fun rowRule(ctx: Context): View = View(ctx).apply {
        setBackgroundColor(ROW_RULE)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
    }

    // ------------------------------------------------------------------ paper

    /** The neutral field behind the search box. The only tinted surface in the app. */
    var FIELD = 0xFFF2F0EC.toInt()

    /**
     * A rectangle of paper: the template drawn as the design draws its covers, plus an optional
     * page picture over it, an optional ring, and an optional marked region for a search hit.
     * Used for notebook covers, page thumbnails and search results, so the three cannot drift.
     */
    fun whenLabel(at: Long): String {
        if (at <= 0) return ""
        val d = System.currentTimeMillis() - at
        val m = d / 60_000; val h = d / 3_600_000
        return when {
            m < 1 -> "now"
            m < 60 -> "${m}m"
            h < 24 -> "${h}h"
            d < 7L * 86_400_000 -> java.text.SimpleDateFormat("EEE", java.util.Locale.getDefault()).format(java.util.Date(at))
            else -> java.text.SimpleDateFormat("MMM d", java.util.Locale.getDefault()).format(java.util.Date(at))
        }
    }

    /** The design's round icon button with an outline, as in the library's bottom bar. */
    fun roundOutlineButton(ctx: Context, icon: Icon, enabled: Boolean, onClick: () -> Unit): ImageView =
        ImageView(ctx).apply {
            setImageDrawable(IconDrawable(icon, dp(ctx, 21f), if (enabled) INK else DISABLED))
            scaleType = ImageView.ScaleType.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 54f), dp(ctx, 54f)).apply { leftMargin = dp(ctx, 10f) }
            background = GradientDrawable().apply { cornerRadius = dpf(ctx, BOX_RADIUS_DP); setColor(PAPER); setStroke(1, OUTLINE) }
            isClickable = enabled
            if (enabled) setOnClickListener { onClick() }
        }

    /**
     * A bare icon to tap, no ring around it: the shelf's folder and catalog buttons at the foot (2026-09-23).
     * 26 dp, a little larger than the header's, drawn at the header's line weight (see IconDrawable's weight).
     */
    fun bareIconButton(ctx: Context, icon: Icon, onClick: () -> Unit): ImageView =
        ImageView(ctx).apply {
            setImageDrawable(IconDrawable(icon, dp(ctx, 26f), INK, 0.72f))
            scaleType = ImageView.ScaleType.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 54f), dp(ctx, 54f)).apply { leftMargin = dp(ctx, 8f) }
            isClickable = true
            setOnClickListener { onClick() }
        }

    /** Wrap a view so it can sit centred in a fixed-size tap target. */
    fun tap(ctx: Context, v: View, wDp: Float = TAP_DP, hDp: Float = TAP_DP): FrameLayout =
        FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(ctx, wDp), dp(ctx, hDp))
            addView(v, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
            ))
        }
}
