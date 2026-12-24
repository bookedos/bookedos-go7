// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.Gravity
import android.view.View
import android.widget.RadioButton
import android.widget.RadioGroup
import kotlin.math.cos
import kotlin.math.sin

/** Keep the rating outside the catalog section so its network reply cannot replace a tap. */
internal class PersonalStars(a: LibraryActivity) : LibraryViews(a) {
    fun row(initial: Int, write: (Int?, (Boolean) -> Unit) -> Unit): View {
        val group =
            RadioGroup(a).apply {
                orientation = RadioGroup.HORIZONTAL
                contentDescription = "My rating"
            }
        val stars =
            (1..5).map { value -> Star(value).apply { group.addView(this, dp(48), dp(48)) } }
        var saved = initial
        var busy = false
        var wanted = initial
        val clear = button("Clear") {}
        val retry = button("Rating wasn’t saved. Retry") {}.apply { visibility = View.GONE }
        fun show(value: Int) {
            stars.forEachIndexed { i, star ->
                star.filled = i < value
                star.invalidate()
            }
            if (value == 0) group.clearCheck() else group.check(stars[value - 1].id)
            clear.visibility = if (value == 0) View.INVISIBLE else View.VISIBLE
        }
        fun choose(value: Int) {
            if (busy) {
                show(wanted)
                return
            }
            retry.visibility = View.GONE
            if (value == saved) {
                show(saved)
                return
            }
            busy = true
            wanted = value
            show(value)
            write(value.takeIf { it > 0 }) { ok ->
                busy = false
                if (ok) saved = value
                else {
                    show(saved)
                    retry.visibility = View.VISIBLE
                }
            }
        }
        stars.forEachIndexed { i, star -> star.setOnClickListener { choose(i + 1) } }
        clear.setOnClickListener { choose(0) }
        retry.setOnClickListener { choose(wanted) }
        show(saved)
        // About survives rotation and split-screen resizing. Measure the actual available
        // width on each pass, including font scaling and the space reserved for Clear.
        val title = label("My rating", 17)
        val controls =
            object : android.widget.FrameLayout(a) {
                private var stacked = false
                private var header = 0

                init {
                    addView(title)
                    addView(group)
                    addView(clear)
                }

                override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                    val width = MeasureSpec.getSize(widthSpec)
                    val natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                    for (v in listOf(title, group, clear)) v.measure(natural, natural)
                    header = maxOf(title.measuredHeight, clear.measuredHeight)
                    stacked =
                        group.measuredWidth +
                            2 * (maxOf(title.measuredWidth, clear.measuredWidth) + dp(8)) > width
                    setMeasuredDimension(
                        width,
                        if (stacked) header + group.measuredHeight
                        else maxOf(header, group.measuredHeight),
                    )
                }

                override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                    fun place(v: View, x: Int, y: Int) =
                        v.layout(x, y, x + v.measuredWidth, y + v.measuredHeight)
                    val mid = if (stacked) header / 2 else height / 2
                    place(title, 0, mid - title.measuredHeight / 2)
                    place(clear, width - clear.measuredWidth, mid - clear.measuredHeight / 2)
                    place(
                        group,
                        (width - group.measuredWidth) / 2,
                        if (stacked) header else mid - group.measuredHeight / 2,
                    )
                }
            }
        return column().apply {
            addView(controls, -1, -2)
            addView(retry)
        }
    }

    private inner class Star(value: Int) : RadioButton(a) {
        var filled = false
        private val pen =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                strokeWidth = dp(2).toFloat()
                strokeJoin = Paint.Join.ROUND
            }
        private val star =
            Path().apply {
                for (i in 0..9) {
                    val angle = Math.PI * i / 5 - Math.PI / 2
                    val r = if (i % 2 == 0) dp(12) else dp(6)
                    val x = (cos(angle) * r).toFloat()
                    val y = (sin(angle) * r).toFloat()
                    if (i == 0) moveTo(x, y) else lineTo(x, y)
                }
                close()
            }

        init {
            id = View.generateViewId()
            buttonDrawable = null
            background = null
            contentDescription = "$value of 5 stars"
            isFocusable = true
            gravity = Gravity.CENTER
        }

        override fun onDraw(canvas: Canvas) {
            pen.color = ink
            pen.style = Paint.Style.STROKE
            if (isFocused && !isInTouchMode) canvas.drawRect(3f, 3f, width - 3f, height - 3f, pen)
            canvas.save()
            canvas.translate(width / 2f, height / 2f)
            if (filled) pen.style = Paint.Style.FILL_AND_STROKE
            canvas.drawPath(star, pen)
            canvas.restore()
        }
    }
}
