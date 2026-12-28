// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.feeds

import android.content.Context
import com.bookedos.reader.data.Typography

/** The app's settings, in its own preferences. Defaults are the plan's (the Feeds design). */
object Settings {
    private fun p(ctx: Context) = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /**
     * minutes between scheduled refreshes; 0 = only by hand. Six hours until the person picks another (it was one hour
     * before 0.1.2); only a pick is ever stored, so one made before, an hour included, stays.
     */
    fun interval(ctx: Context) = p(ctx).getInt("interval", 360)
    fun wifiOnly(ctx: Context) = p(ctx).getBoolean("wifi_only", true)
    /** fetch webpage text and pictures ahead on an unmetered network */
    fun aheadTexts(ctx: Context) = p(ctx).getBoolean("ahead", true)
    fun pictures(ctx: Context) = p(ctx).getBoolean("pictures", true)
    fun muted(ctx: Context): List<String> = p(ctx).getString("muted", "")!!.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    /** "compact", "expansive" or "front" */
    fun layout(ctx: Context) = p(ctx).getString("layout", "expansive")!!
    fun unreadOnly(ctx: Context) = p(ctx).getBoolean("unread_only", true)
    fun oldestFirst(ctx: Context) = p(ctx).getBoolean("oldest_first", false)
    fun markOnTurn(ctx: Context) = p(ctx).getBoolean("mark_on_turn", false)
    fun volumeTurns(ctx: Context) = p(ctx).getBoolean("volume_turns", true)
    /** a full clean of the panel every this many article page turns; 0 = never */
    fun cleanEvery(ctx: Context) = p(ctx).getInt("clean_every", 8)

    /** the daily Edition: on, and its time in minutes after midnight (6:30 AM) */
    fun editionOn(ctx: Context) = p(ctx).getBoolean("edition", true)
    fun editionTime(ctx: Context) = p(ctx).getInt("edition_time", 390)

    fun typography(ctx: Context): Typography = p(ctx).let { s ->
        Typography(fontSize = s.getFloat("font_size", 10.5f), font = s.getString("font", "Literata")!!, lineHeight = s.getFloat("line_height", 1.4f),
            paragraphSpacing = 0.6f, marginH = s.getFloat("margin_h", 24f), marginV = s.getFloat("margin_v", 20f),
            align = if (s.getBoolean("justify", true)) "justify" else "left", hyphenate = s.getBoolean("hyphenate", true), publisherStyles = false)
    }

    fun put(ctx: Context, key: String, v: Any) = p(ctx).edit().apply {
        when (v) { is Boolean -> putBoolean(key, v); is Int -> putInt(key, v); is Float -> putFloat(key, v); is String -> putString(key, v) }
    }.apply()
}
