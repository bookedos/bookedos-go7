// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.plugin.libby

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log

/**
 * The Libby link kept alive without the reader being used (2026-10-17: "libby signs out every 7 days. find a fix
 * where that's not needed"). The link is an identity Libby gives for about a week, renewed for a fresh week by a renewal
 * while it is still good; the reader renewed it only when it talked to Libby with under two days left, so a week without
 * Libby in it ran the link out and it had to be linked again.
 *
 * Once a day, when the system next has Wi-Fi (an unmetered network) for it (a job of the system's scheduler: it waits for a maintenance
 * window in Doze and costs nothing while it waits), the identity is renewed if under [WITHIN_MS] is left: one request
 * every few days, nothing at all while the link is fresh or when there is no link. Persisted, so it survives a reboot
 * (RECEIVE_BOOT_COMPLETED). The job is there only while Libby is linked ([follow]). A link already run out is left as it is: only linking again mends that.
 */
class LibbyKeepLinked : JobService() {

    @Volatile private var worker: Thread? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val store = LibbyStore(applicationContext)
        if (!store.linked || store.expired) return false
        worker = Thread {
            var retry = false
            try { LibbyPlugin.api(applicationContext).refreshIfOld(WITHIN_MS) }
            catch (e: LibbyApi.LibbyError) { Log.i(TAG, "link not renewed: ${e.message}"); retry = e.code == 0 || e.code >= 500 }
            catch (e: Exception) { Log.i(TAG, "link not renewed: $e"); retry = true }   // no network after all: again later
            jobFinished(params, retry)
        }.also { it.start() }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean { worker?.interrupt(); return true }

    companion object {
        private const val TAG = "Reader/libby-link"
        const val JOB_ID = 4801
        /** Renewed with under this left: four days, so a day or two of Doze delays never reach the end of the week. */
        const val WITHIN_MS = 4 * 24 * 3_600_000L
        private const val EVERY_MS = 24 * 3_600_000L
        private const val NETWORK = JobInfo.NETWORK_TYPE_UNMETERED

        /**
         * The daily look scheduled while Libby is linked (one already scheduled as it should be is left alone), taken away
         * while it is not. From the Application, and from [LibbyStore] whenever the link comes or goes.
         */
        fun follow(ctx: Context, linked: Boolean = LibbyStore(ctx).linked) {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return
            if (!linked) { js.cancel(JOB_ID); return }
            if (js.getPendingJob(JOB_ID)?.networkType == NETWORK) return
            val job = JobInfo.Builder(JOB_ID, ComponentName(ctx, LibbyKeepLinked::class.java))
                .setRequiredNetworkType(NETWORK)
                .setPeriodic(EVERY_MS)
                .setPersisted(true)
                .build()
            try { js.schedule(job) } catch (e: Exception) { Log.w(TAG, "not scheduled: $e") }
        }
    }
}
