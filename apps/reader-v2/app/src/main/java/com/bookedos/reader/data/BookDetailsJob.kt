// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.data

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicLong

/** A single network-constrained job survives leaving the library. Imports only signal work. */
class BookDetailsJob : JobService() {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var worker: Thread? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (!Prefs(this).onlineBookDetails) return false
        val generation = requests.get()
        worker =
            Thread {
                    val current = Thread.currentThread()
                    fun active() = worker === current && !current.isInterrupted
                    val retry =
                        try {
                            BookEnrichment(applicationContext)
                                .runBatch(
                                    limit = 20,
                                    active = ::active,
                                    // Up to three Apple requests per book. Leave capacity for
                                    // opening About.
                                    pause = { Thread.sleep(12500) },
                                    changed = { main.post { observers.toList().forEach { it() } } },
                                )
                        } catch (_: InterruptedException) {
                            false
                        } catch (_: Exception) {
                            true
                        }
                    main.post {
                        if (worker === current) {
                            worker = null
                            jobFinished(
                                params,
                                Prefs(this).onlineBookDetails &&
                                    (retry || generation != requests.get()),
                            )
                        }
                    }
                }
                .also { it.name = "Reader book details" }
        worker?.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val previous = worker
        worker = null
        previous?.interrupt()
        return Prefs(this).onlineBookDetails
    }

    companion object {
        internal const val ID = 4802
        internal val observers = mutableSetOf<() -> Unit>()
        private val requests = AtomicLong()

        @Synchronized
        fun schedule(ctx: Context) {
            // Scheduling failure must never fail an already committed import.
            runCatching {
                val scheduler = ctx.getSystemService(JobScheduler::class.java) ?: return
                if (!Prefs(ctx).onlineBookDetails) {
                    scheduler.cancel(ID)
                    return
                }
                requests.incrementAndGet()
                if (scheduler.getPendingJob(ID) != null) return
                scheduler.schedule(
                    JobInfo.Builder(ID, ComponentName(ctx, BookDetailsJob::class.java))
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                        .setMinimumLatency(1500)
                        .setBackoffCriteria(30000, JobInfo.BACKOFF_POLICY_LINEAR)
                        .build()
                )
            }
        }
    }
}
