// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.feeds.sync

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.bookedos.feeds.Settings
import com.bookedos.feeds.data.Db
import com.bookedos.feeds.data.Editions
import com.bookedos.feeds.data.Store

/**
 * The Edition's time: an alarm at the next target (inexact, allowed while idle: a few minutes late is fine, waking the
 * tablet exactly is not worth the battery), then a refresh and the issue. Also after a restart (the alarm does not
 * survive one) and whenever a refresh ends ([RefreshState.runOnce] calls [make]). No feed and no account: no alarm.
 */
class EditionAlarm : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val app = ctx.applicationContext
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) { Background.follow(app); return }
        // the next alarm first, then the refresh as a job (a broadcast has about a minute; a refresh can take longer)
        if (schedule(app)) RefreshJob.edition(app)
    }

    companion object {
        /** The next alarm set, or taken away with the Edition off or nothing to read. Returns whether one is set. */
        fun schedule(ctx: Context): Boolean {
            val am = ctx.getSystemService(AlarmManager::class.java) ?: return false
            val pi = PendingIntent.getBroadcast(ctx, 0, Intent(ctx, EditionAlarm::class.java).setAction("com.bookedos.feeds.EDITION"),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val store = Store(Db.get(ctx).writableDatabase)
            if (!Settings.editionOn(ctx) || !store.hasSources()) { am.cancel(pi); RefreshJob.cancelEdition(ctx); return false }
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, Editions(store).next(System.currentTimeMillis(), Settings.editionTime(ctx)), pi)
            return true
        }

        private val opening = java.util.concurrent.atomic.AtomicBoolean()

        /**
         * Feeds came to the front: the issue due now is made from the stored articles when its fetch cannot run. While that
         * fetch still waits, Wi-Fi gets [waitMs] first (it takes some seconds to come back after sleep), and with a network
         * the job makes the issue itself, with the night's articles in it. Never on the main thread. Returns whether one was made.
         */
        fun makeOnOpen(ctx: Context, waitMs: Long = 20_000L, sleep: (Long) -> Unit = { Thread.sleep(it) }): Boolean {
            if (!Settings.editionOn(ctx) || !opening.compareAndSet(false, true)) return false
            return try {
                var left = waitMs
                while (RefreshJob.editionWaits(ctx)) {
                    if (RefreshJob.canFetch(ctx)) return false
                    if (left <= 0) break
                    sleep(1_000); left -= 1_000
                }
                Editions(Store(Db.get(ctx).writableDatabase)).makeIfDue(System.currentTimeMillis(), Settings.editionTime(ctx)) != null
            } catch (e: Exception) { android.util.Log.w("Feeds/edition", "edition not made", e); false }
            finally { opening.set(false) }
        }

        /** After every refresh: the widgets drawn again, then the issue for the latest target if it is due and not made yet. */
        fun make(ctx: Context) {
            try { com.bookedos.feeds.Widgets.updateAll(ctx) } catch (_: Exception) {}
            if (!Settings.editionOn(ctx)) return
            try { Editions(Store(Db.get(ctx).writableDatabase)).makeIfDue(System.currentTimeMillis(), Settings.editionTime(ctx)) }
            catch (e: Exception) { android.util.Log.w("Feeds/edition", "edition not made", e) }
        }
    }
}
