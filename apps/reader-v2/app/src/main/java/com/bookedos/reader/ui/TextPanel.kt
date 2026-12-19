// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.bookedos.reader.data.Typography
import kotlin.math.abs

/**
 * The "Aa" panel: Font, Layout and Themes tabs, every choice drawn as what it does (a face in its own
 * face, spacing as lines, margins as a page, themes as a small page preview), and the book behind the
 * sheet re-laid out live as you tap. Nothing here talks to the screen's light: that stays in the OS.
 */
class TextPanel(
    private val ctx: Context,
    private val typo: () -> Typography,
    private val isDark: () -> Boolean,
    private val setDark: (Boolean) -> Unit,
    private val onChange: () -> Unit,          // save the book's typography and relayout, keeping the place
    private val onUseForAll: () -> Unit,
    private val onReset: () -> Unit,
    private val onClose: () -> Unit,
) {
    private var tab = 0
    val sheet: Design.Sheet = Design.Sheet(ctx, "Text", false, onClose)   /* an X again (2026-11-14: "add the X"); a tap on the page or Back also closes it */
    private val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

    init {
        sheet.content.addView(tabs())
        sheet.content.addView(Design.hairline(ctx))
        // Each tab is as tall as its rows and no taller. A fixed 352 dp (the Font tab's height) left
        // the Layout and Themes tabs over 115 to 140 dp of empty panel (2026-09-21). The sheet hangs
        // from the bottom, so a shorter tab simply starts lower; 12 dp keeps the last row off the edge.
        body.setPadding(0, 0, 0, Design.dp(ctx, 12f))
        sheet.content.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        rebuild()
    }

    // ------------------------------------------------------------------ tabs

    private lateinit var tabViews: List<TextView>
    private fun tabs(): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(ctx, 48f))
        tabViews = listOf("Font", "Layout", "Themes").mapIndexed { i, s ->
            Design.text(ctx, s, 15f, 500).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                setOnClickListener { tab = i; styleTabs(); rebuild() }
            }
        }
        tabViews.forEach { addView(it) }
        styleTabs()
    }
    private fun styleTabs() {
        tabViews.forEachIndexed { i, t ->
            val on = i == tab
            t.setTextColor(if (on) Design.INK else Design.SECONDARY)
            t.background = if (on) Underline(ctx) else null
        }
    }
    /** A 2 dp ink rule along the bottom of the selected tab. */
    private class Underline(ctx: Context) : android.graphics.drawable.Drawable() {
        private val p = Paint().apply { color = Design.INK }
        private val h = Design.dpf(ctx, 2f)
        override fun draw(c: Canvas) { val b = bounds; c.drawRect(b.left + b.width() * 0.22f, b.bottom - h, b.right - b.width() * 0.22f, b.bottom.toFloat(), p) }
        override fun setAlpha(a: Int) {}
        override fun setColorFilter(cf: android.graphics.ColorFilter?) {}
        @Deprecated("deprecated in Drawable") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
    }

    /** Rebuilds the current tab in place, so the sheet stays put while the page behind it changes. */
    fun rebuild() {
        body.removeAllViews()
        if (tab != 2) {
            val t = typo()
            body.addView(TextView(ctx).apply {
                text = "Beyond the harbour, the last light faded. A fishing boat slipped quietly past the pier."
                typeface = previewFace(t.font, t.bold)
                textSize = t.fontSize * 1.33f
                setTextColor(Design.INK)
                setLineSpacing(0f, t.lineHeight)
                val inset = Design.dp(ctx, 16f + t.marginH)
                setPadding(inset, Design.dp(ctx, 10f), inset, Design.dp(ctx, 8f))
                maxLines = 3
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            body.addView(Design.hairline(ctx))
        }
        when (tab) { 0 -> fontTab(); 1 -> layoutTab(); else -> themesTab() }
    }

    /** Applies [f]; the book is laid out again only when the typography really changed (a relayout ends in a new page). */
    private fun change(f: (Typography) -> Unit) { val before = typo().copy(); f(typo()); if (typo() != before) onChange(); rebuild() }

    private fun label(s: String): View = Design.text(ctx, s.uppercase(), 11.5f, 500, Design.SECONDARY).apply {
        letterSpacing = 0.08f; setPadding(Design.dp(ctx, 20f), Design.dp(ctx, 12f), Design.dp(ctx, 20f), Design.dp(ctx, 4f))
    }

    // ------------------------------------------------------------------ font

    private fun fontTab() {
        val t = typo()
        body.addView(label("Page"))
        body.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(Design.dp(ctx, 20f), 0, Design.dp(ctx, 20f), 0)
            addView(pageColour("Light", false, !isDark()) { setDark(false); rebuild() })
            addView(Design.spacer(ctx).apply { layoutParams = LinearLayout.LayoutParams(Design.dp(ctx, 8f), 1) })
            addView(pageColour("Dark", true, isDark()) { setDark(true); rebuild() })
        })
        body.addView(label("Font"))
        // four to a row (eight fonts since 2026-09-26: the engine's three and the book's own, then the bundled four),
        // each drawn in its own face
        Typography.FONTS.chunked(4).forEachIndexed { row, fonts ->
            body.addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL; setPadding(Design.dp(ctx, 20f), if (row > 0) Design.dp(ctx, 8f) else 0, Design.dp(ctx, 20f), 0)
                fonts.forEachIndexed { i, (css, name) ->
                    addView(sampleChoice(name, t.font == css, previewFace(css, false), 50f) { change { it.font = css } }.apply { if (i > 0) (layoutParams as LinearLayout.LayoutParams).leftMargin = Design.dp(ctx, 8f) })
                }
            })
        }
        body.addView(label("Size  ·  ${t.fontSize.toInt()} pt"))
        body.addView(SizeStrip(ctx, t.fontSize) { change { tt -> tt.fontSize = it } })
        body.addView(label("Weight"))
        body.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(Design.dp(ctx, 20f), 0, Design.dp(ctx, 20f), 0)
            addView(sampleChoice("Regular", !t.bold, previewFace(t.font, false), 50f) { change { it.bold = false } })
            addView(Design.spacer(ctx).apply { layoutParams = LinearLayout.LayoutParams(Design.dp(ctx, 8f), 1) })
            addView(sampleChoice("Bold", t.bold, previewFace(t.font, true), 50f) { change { it.bold = true } })
        })
    }

    private fun previewFace(css: String, bold: Boolean): Typeface = Design.readingFace(ctx, css, bold)

    /**
     * A choice drawn as a sample of itself: "Aa" in the face, selected = filled. A tap on the one already chosen does
     * nothing: it used to lay the book out again and clean the screen for the same page (only the size strip checked).
     */
    private fun sampleChoice(label: String, on: Boolean, face: Typeface, heightDp: Float, onPick: () -> Unit): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(0, Design.dp(ctx, heightDp), 1f)
        background = choiceBg(on)
        setOnClickListener { if (!on) onPick() }
        val full = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        addView(TextView(ctx).apply { text = "Aa"; gravity = Gravity.CENTER; typeface = face; setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f); setTextColor(if (on) Design.PAPER else Design.INK); includeFontPadding = false; layoutParams = full })
        addView(TextView(ctx).apply { text = label; gravity = Gravity.CENTER; setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f); setTextColor(if (on) Design.PAPER else Design.SECONDARY); setPadding(0, Design.dp(ctx, 2f), 0, 0); layoutParams = full })
    }

    private fun choiceBg(on: Boolean) = GradientDrawable().apply {
        cornerRadius = Design.dpf(ctx, 10f); setColor(if (on) Design.INK else Design.PAPER); setStroke(Design.dp(ctx, 1f), if (on) Design.INK else Design.OUTLINE)
    }

    /** Eleven stops from small A to large A; the current one is filled. Tap a stop or the ends. */
    private inner class SizeStrip(ctx: Context, private val size: Float, private val onPick: (Float) -> Unit) : View(ctx) {
        private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Design.INK }
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Design.OUTLINE; strokeWidth = Design.dpf(ctx, 2f) }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Design.INK; style = Paint.Style.STROKE; strokeWidth = Design.dpf(ctx, 1.5f) }
        private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Design.INK; typeface = Typeface.SERIF; textAlign = Paint.Align.CENTER }
        init { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(ctx, 56f)) }
        private val pad get() = Design.dpf(ctx, 44f)
        private fun xFor(i: Int) = pad + (width - 2 * pad) * i / (Typography.SIZES.size - 1)
        override fun onDraw(c: Canvas) {
            val cy = height * 0.5f
            label.textSize = Design.dpf(ctx, 13f); c.drawText("A", Design.dpf(ctx, 20f), cy + label.textSize * 0.35f, label)
            label.textSize = Design.dpf(ctx, 24f); c.drawText("A", width - Design.dpf(ctx, 20f), cy + label.textSize * 0.35f, label)
            c.drawLine(xFor(0), cy, xFor(Typography.SIZES.size - 1), cy, line)
            val cur = Typography.SIZES.indexOfFirst { abs(it - size) < 0.01f }
            for (i in Typography.SIZES.indices) {
                val x = xFor(i)
                if (i == cur) c.drawCircle(x, cy, Design.dpf(ctx, 9f), ink)
                else { c.drawCircle(x, cy, Design.dpf(ctx, 5f), Paint().apply { color = Design.PAPER }); c.drawCircle(x, cy, Design.dpf(ctx, 5f), ring) }
            }
        }
        override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
            if (e.actionMasked == android.view.MotionEvent.ACTION_UP) {
                val i = ((e.x - pad) / ((width - 2 * pad) / (Typography.SIZES.size - 1)) + 0.5f).toInt().coerceIn(0, Typography.SIZES.size - 1)
                if (abs(Typography.SIZES[i] - size) > 0.01f) onPick(Typography.SIZES[i])
            }
            return true
        }
    }

    // ------------------------------------------------------------------ layout

    private val spacings = listOf(1.15f, 1.35f, 1.6f, 1.9f)
    private val margins = listOf(16f, 34f, 56f)

    private fun layoutTab() {
        val t = typo()
        body.addView(label("Line spacing"))
        body.addView(iconRow(spacings.indices.map { i -> Glyph(ctx, Glyph.Kind.SPACING, i) }, spacings.indexOfFirst { abs(it - t.lineHeight) < 0.05f }) { i -> change { it.lineHeight = spacings[i] } })
        body.addView(label("Margins"))
        body.addView(iconRow(margins.indices.map { i -> Glyph(ctx, Glyph.Kind.MARGIN, i) }, margins.indexOfFirst { abs(it - t.marginH) < 1f }) { i -> change { it.marginH = margins[i]; it.marginV = margins[i] * 0.9f } })
        body.addView(View(ctx).apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(ctx, 10f)) })
        body.addView(Design.switchRow(ctx, "Publisher's styles", t.publisherStyles, true) { change { it.publisherStyles = !it.publisherStyles } })
    }

    /** Equal cells with a drawn glyph and an optional caption; the selected cell is filled, and a tap on it does nothing. */
    private fun iconRow(glyphs: List<Glyph>, selected: Int, captions: List<String>? = null, onPick: (Int) -> Unit): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL; setPadding(Design.dp(ctx, 20f), 0, Design.dp(ctx, 20f), Design.dp(ctx, 6f))
        glyphs.forEachIndexed { i, g ->
            val on = i == selected
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, Design.dp(ctx, if (captions == null) 56f else 70f), 1f).apply { if (i > 0) leftMargin = Design.dp(ctx, 8f) }
                background = choiceBg(on)
                setOnClickListener { if (!on) onPick(i) }
                g.tint = if (on) Design.PAPER else Design.INK
                addView(g, LinearLayout.LayoutParams(Design.dp(ctx, 36f), Design.dp(ctx, 30f)))
                if (captions != null) addView(TextView(ctx).apply { text = captions[i]; gravity = Gravity.CENTER; setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f); setTextColor(if (on) Design.PAPER else Design.SECONDARY); setPadding(0, Design.dp(ctx, 4f), 0, 0); layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) })
            })
        }
    }

    /** The layout glyphs: lines at a spacing, a page with a margin, lines aligned three ways. */
    class Glyph(ctx: Context, private val kind: Kind, private val level: Int) : View(ctx) {
        enum class Kind { SPACING, MARGIN, ALIGN_BOOK, ALIGN_LEFT, ALIGN_JUSTIFY }
        var tint = Design.INK
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
        private val d = ctx.resources.displayMetrics.density
        override fun onDraw(c: Canvas) {
            p.color = tint; p.strokeWidth = 2f * d; p.style = Paint.Style.STROKE
            val w = width.toFloat(); val h = height.toFloat()
            when (kind) {
                // level 0 is the tightest spacing (1.15) and must draw the closest lines; this used to
                // widen the gap as the level FELL, so the tight choice wore the airy icon (2026-09-21)
                Kind.SPACING -> { val gap = h / (5.9f - level * 0.9f); var y = h * 0.5f - gap * 1.5f; for (i in 0 until 4) { c.drawLine(w * 0.15f, y, w * 0.85f, y, p); y += gap } }
                Kind.MARGIN -> {
                    p.strokeWidth = 1.5f * d; c.drawRoundRect(RectF(w * 0.12f, h * 0.06f, w * 0.88f, h * 0.94f), 3f * d, 3f * d, p)
                    val m = w * (0.12f + 0.08f * level) + 3f * d; p.strokeWidth = 2f * d
                    var y = h * 0.28f; while (y < h * 0.8f) { c.drawLine(m, y, w - m, y, p); y += h * 0.17f }
                }
                Kind.ALIGN_BOOK -> { val ys = listOf(0.2f, 0.4f, 0.6f, 0.8f); val ends = listOf(0.85f, 0.7f, 0.85f, 0.55f); ys.forEachIndexed { i, y -> c.drawLine(w * 0.15f, h * y, w * ends[i], h * y, p) } }
                Kind.ALIGN_LEFT -> { val ys = listOf(0.2f, 0.4f, 0.6f, 0.8f); val ends = listOf(0.85f, 0.62f, 0.8f, 0.5f); ys.forEachIndexed { i, y -> c.drawLine(w * 0.15f, h * y, w * ends[i], h * y, p) } }
                Kind.ALIGN_JUSTIFY -> { for (y in listOf(0.2f, 0.4f, 0.6f, 0.8f)) c.drawLine(w * 0.15f, h * y, w * 0.85f, h * y, p) }
            }
        }
    }

    // ------------------------------------------------------------------ themes

    class Theme(val name: String, val size: Float, val lineHeight: Float, val marginH: Float, val bold: Boolean, val font: String = "")
    private val themes = listOf(
        Theme("Compact", 10f, 1.15f, 16f, false),
        Theme("Standard", 11f, 1.35f, 34f, false),
        Theme("Large", 14f, 1.6f, 34f, false),
        Theme("Low vision", 18f, 1.6f, 34f, true, "sans-serif"),
    )
    private fun Theme.matches(t: Typography) = abs(t.fontSize - size) < 0.01f && abs(t.lineHeight - lineHeight) < 0.05f && abs(t.marginH - marginH) < 1f && t.bold == bold && t.font == font

    private fun themesTab() {
        val t = typo()
        body.addView(label("Presets"))
        body.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(Design.dp(ctx, 20f), 0, Design.dp(ctx, 12f), 0)
            for (th in themes) addView(themeCard(th, th.matches(t)) { change { it.fontSize = th.size; it.lineHeight = th.lineHeight; it.marginH = th.marginH; it.marginV = th.marginH * 0.9f; it.bold = th.bold; it.font = th.font } })
        })
        body.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(Design.dp(ctx, 20f), Design.dp(ctx, 12f), Design.dp(ctx, 20f), 0)
            addView(Design.pillButton(ctx, "Use for all books", null, true) { onUseForAll() }.apply { (layoutParams as LinearLayout.LayoutParams).height = Design.dp(ctx, 42f) })
            addView(Design.spacer(ctx).apply { layoutParams = LinearLayout.LayoutParams(Design.dp(ctx, 8f), 1) })
            addView(Design.pillButton(ctx, "Reset this book", null, false) { onReset(); rebuild() }.apply { (layoutParams as LinearLayout.LayoutParams).height = Design.dp(ctx, 42f) })
        })
    }

    /** Light or dark page as a sample of itself: "Aa" in ink on paper, or paper on ink. */
    private fun pageColour(name: String, dark: Boolean, on: Boolean, onPick: () -> Unit): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, Design.dp(ctx, 42f), 1f)
        background = GradientDrawable().apply { cornerRadius = Design.dpf(ctx, 10f); setColor(Design.PAPER); setStroke(Design.dp(ctx, if (on) 2f else 1f), if (on) Design.INK else Design.OUTLINE) }
        setPadding(Design.dp(ctx, 14f), 0, Design.dp(ctx, 14f), 0)
        setOnClickListener { if (!on) onPick() }
        addView(TextView(ctx).apply { text = "Aa"; typeface = Typeface.SERIF; setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f); setTextColor(Design.INK); includeFontPadding = false; setPadding(0, 0, Design.dp(ctx, 10f), 0) })
        addView(TextView(ctx).apply { text = name; setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); setTextColor(Design.INK); layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
        if (on) addView(ImageView(ctx).apply { setImageDrawable(Design.IconDrawable(Design.Icon.CHECK, Design.dp(ctx, 18f), Design.INK)); layoutParams = LinearLayout.LayoutParams(Design.dp(ctx, 18f), Design.dp(ctx, 18f)) })
    }

    /** A small page drawn with the theme's size, spacing and margins, its name under it; a tap on the one in force does nothing. */
    private fun themeCard(th: Theme, on: Boolean, onPick: () -> Unit): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = Design.dp(ctx, 8f) }
        setOnClickListener { if (!on) onPick() }
        addView(FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(ctx, 104f))
            background = GradientDrawable().apply { cornerRadius = Design.dpf(ctx, 8f); setColor(Design.PAPER); setStroke(Design.dp(ctx, if (on) 2f else 1f), if (on) Design.INK else Design.OUTLINE) }
            addView(PagePreview(ctx, th), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            if (on) addView(ImageView(ctx).apply { setImageDrawable(Design.IconDrawable(Design.Icon.CHECK, Design.dp(ctx, 16f), Design.PAPER)); background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Design.INK) }; setPadding(Design.dp(ctx, 3f), Design.dp(ctx, 3f), Design.dp(ctx, 3f), Design.dp(ctx, 3f)) },
                FrameLayout.LayoutParams(Design.dp(ctx, 22f), Design.dp(ctx, 22f), Gravity.TOP or Gravity.END).apply { setMargins(0, Design.dp(ctx, 6f), Design.dp(ctx, 6f), 0) })
        })
        addView(TextView(ctx).apply { text = th.name; setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f); maxLines = 1; setTextColor(Design.INK); typeface = Typeface.create(Typeface.SANS_SERIF, if (on) Typeface.BOLD else Typeface.NORMAL); setPadding(0, Design.dp(ctx, 8f), 0, 0) })
    }

    /** Real text at a scaled size, so "Large" looks large and "Compact" looks compact. */
    class PagePreview(ctx: Context, private val th: Theme) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Design.INK }
        private val sample = "It was the best of times, it was the worst of times, it was the age of wisdom, it was the age of foolishness, it was the epoch of belief, it was the epoch of incredulity, it was the season of light, it was the season of darkness"
        override fun onDraw(c: Canvas) {
            val d = context.resources.displayMetrics.density
            p.textSize = th.size * 0.62f * d
            p.typeface = Typeface.create(if (th.font == "sans-serif") Typeface.SANS_SERIF else Typeface.SERIF, if (th.bold) Typeface.BOLD else Typeface.NORMAL)
            val m = (6f + th.marginH * 0.18f) * d
            val lineH = p.textSize * th.lineHeight
            var y = m + p.textSize; var i = 0
            while (y < height - m * 0.6f && i < sample.length) {
                val n = p.breakText(sample, i, sample.length, true, width - 2 * m, null)
                var end = i + n; if (end < sample.length) { val sp = sample.lastIndexOf(' ', end); if (sp > i) end = sp }
                c.drawText(sample, i, end, m, y, p)
                i = end + 1; y += lineH
            }
        }
    }
}
