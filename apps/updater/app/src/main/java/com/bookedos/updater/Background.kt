// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager

/** What the person is told without opening the app: an update is there, an update went in, an update was undone. */
object Notices {
    private const val CHANNEL = "updates"
    private const val ID = 1

    fun show(context: Context, title: String, text: String) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.channel_updates), NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(ID, Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_update)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build())
    }

    fun clear(context: Context) { context.getSystemService(NotificationManager::class.java)?.cancel(ID) }
}

/**
 * The daily check: once a day, on Wi-Fi, with the battery not low. One plain GET of the update list; a new release is
 * announced once. On a system with Google Play services the same job asks the engine for its daily upkeep.
 */
class CheckJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Thread {
            // the engine's daily upkeep (Google's own OS updater stays off); it does not depend on the check
            if (googleUpdater(this)) try { Updates(this).request("daily") } catch (_: Exception) {}
            try {
                val updates = Updates(this)
                val release = updates.check()
                if (release != null && release.build != updates.announcedBuild) {
                    updates.announcedBuild = release.build
                    Notices.show(this, "BookedOS ${release.name} is available", "Open System update to see what is new and install it.")
                }
            } catch (_: Exception) {
                // no network, no channel: the next day's check tries again
            }
            jobFinished(params, false)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = false

    companion object {
            private const val JOB = 1
            private const val DAY_MS = 24L * 60 * 60 * 1000

            /**
             * Whether Google's own OS updater can be on this system: it is part of Play services, there only when built in.
             * microG goes by the same package name but is installed by the person, and carries no such updater. The daily
             * upkeep starts the engine, a process of its own, so without the updater it is not asked for.
             */
            internal fun googleUpdater(context: Context): Boolean = try {
                context.packageManager.getApplicationInfo("com.google.android.gms", 0).flags and ApplicationInfo.FLAG_SYSTEM != 0
            } catch (_: PackageManager.NameNotFoundException) { false }

            fun schedule(context: Context) {
                val js = context.getSystemService(JobScheduler::class.java) ?: return
                // one kept from before 1.4.7 lacks the battery condition: scheduled again, once
                if (js.getPendingJob(JOB)?.isRequireBatteryNotLow == true) return
                js.schedule(JobInfo.Builder(JOB, ComponentName(context, CheckJob::class.java))
                    .setPeriodic(DAY_MS)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                    .setRequiresBatteryNotLow(true)
                    .setPersisted(true)
                    .build())
            }
        }
    }

    class BootReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
            CheckJob.schedule(context)
            // The engine's own word at a start often comes before this app may start, and is then dropped (2026-12-02);
            // what it published is read here too. Told once either way.
            EngineReceiver.tell(context)
        }
    }

    /** The engine finished its work after a restart: say what became of the update, once. */
    class EngineReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            CheckJob.schedule(context)
            tell(context)
        }

        companion object {
        /** What the engine last published that the person has not been told: an update's result. (The install check code is on
            setup's first screen only, NoticeProvider.) */
        fun tell(context: Context) {
            val updates = Updates(context)
            val last = (updates.status()?.get("history") as? List<*>)?.lastOrNull() as? Map<*, *> ?: return
            val at = last["at"] as? String ?: return
            if (at == updates.toldHistoryAt) return
            updates.toldHistoryAt = at
            val name = last["name"] as? String ?: return
            when (last["result"]) {
                "installed" -> Notices.show(context, "BookedOS $name is installed", "Open System update to see what is new.")
                "undone" -> Notices.show(context, "The update to BookedOS $name was undone", "The device could not start on it and went back to ${last["from_name"]}.")
            }
        }
    }
}
