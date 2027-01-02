// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.epdsettings

import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * What the system updater wants told: "BookedOS 17.0.5 is available", an update that waits for a restart, an update
 * that was undone; empty when there is nothing. The Quick Panel shows it as a row (2026-11-05: the panel has
 * no notification list, so an update only showed as an icon in the status bar).
 *
 * The line is the updater's own (com.bookedos.updater, NoticeProvider). The last answer is kept in memory, so the row is
 * there or not as the panel opens, and the updater is asked again behind it. Never on disk: a restart is what finishes an
 * update, and an answer from before it is wrong after it (2027-01-02: the panel still said "BookedOS 1.1.17 is available"
 * the first time it was opened on 1.1.17).
 */
object UpdateNotice {
    private const val UPDATER = "com.bookedos.updater"
    private val SOURCE: Uri get() = Uri.parse("content://$UPDATER.notice")
    @Volatile private var kept = ""

    /** What the updater said the last time it was asked since this process started; empty before that. */
    fun last(): String = kept

    /** Asks the updater, which is another process: never on the main thread. Keeps the answer and returns it. */
    fun ask(ctx: Context): String {
        val text = try {
            ctx.contentResolver.call(SOURCE, "notice", null, null)?.getString("text")?.lineSequence()?.firstOrNull()?.trim()?.take(80) ?: ""
        } catch (_: Exception) { "" }                       // no updater on this system: nothing to tell
        kept = text
        return text
    }

    /** Settings > System > System updates, the updater's own page. */
    fun open(ctx: Context) {
        try { ctx.startActivity(Intent("android.settings.SYSTEM_UPDATE_SETTINGS").setPackage(UPDATER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
    }
}
