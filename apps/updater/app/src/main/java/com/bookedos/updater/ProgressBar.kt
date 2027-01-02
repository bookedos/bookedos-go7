// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import com.bookedos.ui.Palette
import com.bookedos.ui.Ui

/** How far a download or install is: an outlined bar that fills with ink, in steps, never moving by itself. */
class ProgressBar(ctx: Context) : View(ctx) {
    var percent = 0
        set(v) { if (field != v) { field = v; contentDescription = "$v%"; invalidate() } }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.INK }

    override fun onDraw(c: Canvas) {
        val s = Ui.dpf(context, 2f)
        paint.style = Paint.Style.STROKE; paint.strokeWidth = s
        c.drawRoundRect(s / 2, s / 2, width - s / 2, height - s / 2, s * 2, s * 2, paint)
        paint.style = Paint.Style.FILL
        if (percent > 0) c.drawRect(2 * s, 2 * s, 2 * s + (width - 4 * s) * percent.coerceAtMost(100) / 100f, height - 2 * s, paint)
    }
}
