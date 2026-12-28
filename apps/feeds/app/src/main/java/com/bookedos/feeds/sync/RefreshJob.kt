// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.feeds.sync

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import com.bookedos.feeds.Settings
import com.bookedos.feeds.data.Db
import com.bookedos.feeds.data.Store

/** The refresh as the app sees it: running or not, its progress, and listeners for the Home screen's status line. */
object RefreshState {
    @Volatile var running = false; private set
    @Volatile var progress: Progress? = null; private set
    private val listeners = LinkedHashSet<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    fun listen(l: () -> Unit) { listeners += l }
    fun unlisten(l: () -> Unit) { listeners -= l }
    internal fun set(r: Boolean, p: Progress?) { running = r; progress = p; main.post { listeners.toList().forEach { it() } } }

    /** "Refresh now": on a thread of its own; joins nothing (the store's lock makes a second one return at once). */
    fun now(ctx: Context, all: Boolean = true) {
        if (running) return
        val app = ctx.applicationContext
        Thread({ runOnce(app, "manual", all) }, "feeds-refresh").start()
    }

    /**
     * One refresh, then the accounts' sync, then the widgets and the Edition. The status line changes only for the run
     * that holds the store's lock (its first progress report means it has it): a second run that finds the lock taken
     * returns at once and leaves the first one's status alone.
     */
    internal fun runOnce(ctx: Context, owner: String, all: Boolean): Refresher.Result? {
        val store = Store(Db.get(ctx).writableDatabase)
        Net.cookies = SignIns.cookieSource(ctx)
        var mine = false
        return try {
            val r = Refresher(store, Net, pictures = com.bookedos.feeds.data.Pictures(ctx, store, Net), progress = { mine = true; set(true, it) })
                .run("$owner-${java.util.UUID.randomUUID()}", all, aheadTexts = Settings.aheadTexts(ctx) && unmetered(ctx), mutedWords = Settings.muted(ctx))
            if (r != null) { Accounts.syncAll(ctx, store) { p -> set(true, p) }; Background.follow(ctx) }   // a sync can bring an account back
            r
        } catch (e: Exception) { android.util.Log.w("Feeds/refresh", "refresh failed", e); null }
        finally { if (mine) { EditionAlarm.make(ctx); set(false, null) } }
    }

    fun unmetered(ctx: Context): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }
}

/** Feeds' work in the background, the refresh and the Edition's alarm: there only while a feed or an account is. */
object Background {
    /** Called at start, after a restart, and whenever a feed or an account is added or goes. */
    fun follow(ctx: Context) { RefreshJob.schedule(ctx); EditionAlarm.schedule(ctx) }
}

/**
 * The scheduled refresh: JobScheduler, every [Settings.interval] minutes on any network (Wi-Fi only when the setting
 * says so), battery not low, persisted across restarts. The work runs on its own thread; the store's lock keeps it from
 * overlapping a manual refresh.
 */
class RefreshJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Thread({
            RefreshState.runOnce(this, if (params.jobId == EDITION_ID) "edition" else "job", all = false)
            jobFinished(params, false)   /* periodic: the next run comes at its time; a failed feed backs off by itself */
        }, "feeds-job").start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = true

    companion object {
        private const val ID = 4101
        private const val EDITION_ID = 4102

        /** The network the refresh and the Edition's own refresh may use: one setting, "Only on Wi-Fi". */
        private fun network(ctx: Context) = if (Settings.wifiOnly(ctx)) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY

        /**
         * The Edition's time came: a one-off refresh (and the issue after it) as a job of its own. It has no deadline: one
         * makes Android run the job without the network it asks for. A tablet that sleeps through the time gets its issue
         * once it is awake on that network, or from what is stored when Feeds is opened first ([EditionAlarm.makeOnOpen]). Persisted: a restart does not lose it.
         */
        fun edition(ctx: Context) {
            ctx.getSystemService(JobScheduler::class.java)?.schedule(JobInfo.Builder(EDITION_ID, ComponentName(ctx, RefreshJob::class.java))
                .setRequiredNetworkType(network(ctx)).setPersisted(true).build())
        }

        fun cancelEdition(ctx: Context) { ctx.getSystemService(JobScheduler::class.java)?.cancel(EDITION_ID) }
        /** Whether the Edition's own refresh is still to run (or running). */
        fun editionWaits(ctx: Context) = ctx.getSystemService(JobScheduler::class.java)?.getPendingJob(EDITION_ID) != null
        /** Whether a network the refresh may use is there now. */
        fun canFetch(ctx: Context): Boolean {
            if (Settings.wifiOnly(ctx)) return RefreshState.unmetered(ctx)
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return false
            return cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        }

        /**
         * The periodic refresh, scheduled only when it is missing or its settings changed (scheduling again restarts its
         * window). With no feed and no account there is nothing to fetch: both jobs go.
         */
        fun schedule(ctx: Context) {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return
            if (!Store(Db.get(ctx).writableDatabase).hasSources()) { js.cancel(ID); js.cancel(EDITION_ID); return }
            val net = network(ctx)
            js.getPendingJob(EDITION_ID)?.let { if (it.networkType != net) edition(ctx) }
            val minutes = Settings.interval(ctx)
            if (minutes <= 0) { js.cancel(ID); return }
            js.getPendingJob(ID)?.let { if (it.intervalMillis == minutes * 60_000L && it.networkType == net) return }
            js.schedule(JobInfo.Builder(ID, ComponentName(ctx, RefreshJob::class.java))
                .setPeriodic(minutes * 60_000L, minOf(minutes * 60_000L / 3, 30 * 60_000L))
                .setRequiredNetworkType(net)
                .setRequiresBatteryNotLow(true)
                .setPersisted(true)
                .build())
        }
    }
}
