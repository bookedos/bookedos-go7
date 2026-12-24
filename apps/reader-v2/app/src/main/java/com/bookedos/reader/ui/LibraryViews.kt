// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.ui

import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.*
import android.widget.*
import kotlin.math.abs

/** A measured viewport owns one page and intercepts a flick before a child can open. */
internal class LibraryPage(ctx: Context, private val turn: (Int) -> Unit) : LinearLayout(ctx) {
    private var start = 0f
    private var swiping = false

    init {
        orientation = VERTICAL
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            start = ev.y
            swiping = false
        }
        if (
            ev.actionMasked == MotionEvent.ACTION_MOVE &&
                abs(ev.y - start) > Design.dp(context, 18f)
        )
            swiping = true
        return swiping
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (
            event.actionMasked == MotionEvent.ACTION_UP &&
                abs(event.y - start) > Design.dp(context, 36f)
        )
            turn(if (event.y < start) 1 else -1)
        return true
    }
}

internal open class LibraryViews(protected val a: LibraryActivity) {
    private fun font(name: String) =
        Typeface.createFromAsset(a.assets, "fonts/reading/$name-Regular.ttf")

    protected val sans = font("AtkinsonHyperlegible")
    protected val serif = font("SourceSerif4")

    protected fun dp(n: Int) = Design.dp(a, n.toFloat())

    protected val scale
        get() = a.resources.configuration.fontScale.coerceAtLeast(1f)

    protected val narrow
        get() = a.resources.configuration.screenWidthDp < 482 * scale

    protected val ink
        get() = Design.INK

    protected val paper
        get() = Design.PAPER

    protected val muted
        get() = if (Design.dark) Color.LTGRAY else Color.DKGRAY

    protected fun row() = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL }

    protected fun column() = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }

    protected fun weight(w: Float = 1f) = LinearLayout.LayoutParams(0, -2, w)

    protected fun fill() = LinearLayout.LayoutParams(-1, 0, 1f)

    protected fun rule() =
        View(a).apply {
            setBackgroundColor(if (Design.dark) Color.DKGRAY else Color.LTGRAY)
            layoutParams = LinearLayout.LayoutParams(-1, 1)
        }

    protected fun frame() = GradientDrawable().apply { setStroke(dp(1), muted) }

    protected fun label(s: String, size: Int = 16, face: Typeface = sans) =
        TextView(a).apply {
            typeface = face
            textSize = size.toFloat()
            setTextColor(ink)
            text = s
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
        }

    protected fun TextView.limit(n: Int = 1) = apply {
        maxLines = n
        ellipsize = TextUtils.TruncateAt.END
    }

    protected fun button(s: String, action: () -> Unit) =
        label(s).apply {
            gravity = Gravity.CENTER
            minHeight = dp(48)
            accessibilityDelegate =
                object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(
                        host: View,
                        info: android.view.accessibility.AccessibilityNodeInfo,
                    ) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.className = Button::class.java.name
                    }
                }
            minWidth = dp(48)
            setPadding(dp(5), 0, dp(5), 0)
            isFocusable = true
            setOnClickListener { action() }
        }

    protected fun icon(type: Design.Icon, name: String, action: () -> Unit) =
        Design.IconButton(a, type, 21f, 48f, 48f).apply {
            contentDescription = name
            setOnClickListener { action() }
        }

    protected fun about(entry: LibraryEntry, action: () -> Unit) =
        object : View(a) {
                private val line =
                    Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = ink
                        style = Paint.Style.STROKE
                        strokeWidth = dp(2).toFloat()
                        strokeCap = Paint.Cap.ROUND
                    }

                override fun onDraw(canvas: Canvas) {
                    // A miniature About page: cover on the left, details to the right.
                    canvas.save()
                    canvas.translate(width / 2f, height / 2f)
                    val density = resources.displayMetrics.density
                    canvas.scale(density, density)
                    line.strokeWidth = 1.8f
                    line.style = Paint.Style.STROKE
                    canvas.drawRoundRect(-12f, -9f, 12f, 9f, 2f, 2f, line)
                    line.style = Paint.Style.FILL
                    canvas.drawRect(-9f, -5.5f, -2f, 5.5f, line)
                    line.style = Paint.Style.STROKE
                    canvas.drawLine(1.5f, -4f, 8.5f, -4f, line)
                    canvas.drawLine(1.5f, 0f, 8.5f, 0f, line)
                    canvas.drawLine(1.5f, 4f, 6f, 4f, line)
                    canvas.restore()
                }
            }
            .apply {
                layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
                accessibilityDelegate =
                    object : View.AccessibilityDelegate() {
                        override fun onInitializeAccessibilityNodeInfo(
                            host: View,
                            info: android.view.accessibility.AccessibilityNodeInfo,
                        ) {
                            super.onInitializeAccessibilityNodeInfo(host, info)
                            info.className = Button::class.java.name
                        }
                    }
                contentDescription = "About ${entry.item.title}"
                isFocusable = true
                setOnClickListener { action() }
            }

    protected fun cover(e: LibraryEntry, bmp: Bitmap?, reserve: Boolean = false): View =
        if (bmp != null)
            ImageView(a).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setImageBitmap(bmp)
            }
        else
            object : FrameLayout(a) {
                    override fun onMeasure(w: Int, h: Int) {
                        super.onMeasure(w, h)
                        val width = minOf(measuredWidth, measuredHeight * 2 / 3)
                        // Only the generated jacket adapts its type. The two-line caption
                        // beneath it always respects the full system type scale.
                        val title = (getChildAt(0) as LinearLayout).getChildAt(0) as TextView
                        val probe =
                            Paint(title.paint).apply {
                                textSize = 18f * resources.displayMetrics.scaledDensity
                            }
                        val longest =
                            e.item.title.split(' ').maxOfOrNull { probe.measureText(it) } ?: 1f
                        val fit = ((width - dp(14)) / longest.coerceAtLeast(1f)).coerceIn(.72f, 1f)
                        val size = probe.textSize * fit
                        if (abs(title.textSize - size) > 0.5f)
                            title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, size)
                        getChildAt(0)
                            .measure(
                                MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                                MeasureSpec.makeMeasureSpec(width * 3 / 2, MeasureSpec.EXACTLY),
                            )
                    }
                }
                .apply {
                    addView(
                        column().apply {
                            background = frame()
                            setPadding(
                                dp(6),
                                dp(6),
                                dp(6),
                                if (reserve) dp((12 + 26 * scale).toInt()) else dp(6),
                            )
                            addView(
                                label(e.item.title, 18, serif).limit(4).apply {
                                    gravity = Gravity.CENTER
                                },
                                fill(),
                            )
                            addView(rule())
                            addView(
                                label(e.item.author.ifBlank { e.format }, 13).limit(2).apply {
                                    gravity = Gravity.CENTER
                                    setPadding(0, dp(6), 0, dp(4))
                                },
                                -1,
                                -2,
                            )
                        },
                        FrameLayout.LayoutParams(-1, -1, Gravity.CENTER),
                    )
                }

    /**
     * Align the banner to the book itself, including letterboxed and missing artwork. This view is
     * decoration only. The enclosing tile owns the single reading action.
     */
    protected fun jacket(e: LibraryEntry, bitmap: Bitmap?, ribbon: String?): View {
        val art = cover(e, bitmap, ribbon != null)
        if (ribbon == null) return art
        val ratio = if (bitmap == null) 2f / 3f else bitmap.width.toFloat() / bitmap.height
        val badge =
            label(ribbon, 14).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setTextColor(Color.WHITE)
                setPadding(dp(12), dp(2), dp(7), dp(2))
                gravity = Gravity.CENTER
                minHeight = dp(24)
                minWidth = dp(48)
                background =
                    object : android.graphics.drawable.Drawable() {
                        private val brush = Paint(Paint.ANTI_ALIAS_FLAG)
                        private val path = Path()

                        override fun onBoundsChange(bounds: Rect) {
                            val right = bounds.width().toFloat() - 1
                            val bottom = bounds.height().toFloat() - 1
                            path.rewind()
                            path.moveTo(1f, 1f)
                            path.lineTo(right, 1f)
                            path.lineTo(right, bottom)
                            path.lineTo(1f, bottom)
                            path.lineTo(1f + dp(5), bottom / 2f)
                            path.close()
                        }

                        override fun draw(canvas: Canvas) {
                            brush.color = Color.BLACK
                            brush.style = Paint.Style.FILL
                            canvas.drawPath(path, brush)
                            brush.style = Paint.Style.STROKE
                            brush.strokeWidth = dp(1).toFloat()
                            brush.color = Color.WHITE
                            canvas.drawPath(path, brush)
                        }

                        override fun setAlpha(alpha: Int) {
                            brush.alpha = alpha
                        }

                        override fun setColorFilter(filter: ColorFilter?) {
                            brush.colorFilter = filter
                        }

                        @Deprecated("Drawable API")
                        override fun getOpacity() = PixelFormat.TRANSLUCENT
                    }
            }
        return object : FrameLayout(a) {
            init {
                addView(art, -1, -1)
                addView(badge, -2, -2)
            }

            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                super.onLayout(changed, l, t, r, b)
                val w = minOf(width, (height * ratio).toInt())
                val h = minOf(height, (width / ratio).toInt())
                val x = ((width + w) / 2 - badge.measuredWidth).coerceAtLeast(0)
                val inset = dp(7)
                val y = ((height + h) / 2 - inset - badge.measuredHeight).coerceAtLeast(0)
                badge.layout(x, y, x + badge.measuredWidth, y + badge.measuredHeight)
            }
        }
    }

    protected fun caption(e: LibraryEntry, onAbout: () -> Unit) =
        row().apply {
            addView(
                column().apply {
                    addView(
                        row().apply {
                            addView(
                                label(e.item.title, 16).limit(2).apply {
                                    minLines = 2
                                    gravity = Gravity.TOP
                                },
                                weight(),
                            )
                            addView(about(e, onAbout))
                        },
                        -1,
                        -2,
                    )
                    addView(
                        row().apply {
                            addView(
                                label(e.item.author, 16).limit().apply { setTextColor(muted) },
                                weight(),
                            )
                            if (e.item is ShelfItem.LibbyHold) addView(label("On hold", 14))
                        },
                        -1,
                        -2,
                    )
                },
                weight(),
            )
        }
}
