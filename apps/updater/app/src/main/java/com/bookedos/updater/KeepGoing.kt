// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log

/**
 * Runs while an update is downloaded or installed, so it goes on with the screen off and with the page left. Until
 * 2027-01-01 nothing did: ten seconds after the screen went off the display service switched the Wi-Fi off and forced deep
 * idle, and the download stood still.
 *
 * It does no work itself ([Work] does): it keeps the process alive and holds a wake lock. The lock's name is what the
 * display service looks for before extreme sleep and before turning the device off (epdbridge.c, update_busy), so it is
 * never changed on one side only. The engine holds a lock of the same name for the install (core Awake.kt).
 */
class KeepGoing : Service() {
    private var lock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (lock == null) lock = getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, LOCK)?.apply { setReferenceCounted(false) }
        lock?.acquire(LONGEST_MS)
        try { startForeground(ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) } catch (e: Exception) { Log.w(TAG, "not in the foreground", e) }
        return START_NOT_STICKY
    }

    /** The system's own limit for this kind of service (six hours a day). */
    override fun onTimeout(startId: Int, fgsType: Int) { stopSelf() }

    override fun onDestroy() {
        lock?.let { if (it.isHeld) it.release() }
        lock = null
        super.onDestroy()
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.channel_progress), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        // no percentage here: every change of it would be a flash of the panel
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_update)
            .setContentTitle("An update is being installed")
            .setContentText("The device stays awake until it is done.")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val LOCK = "bookedos-update"
        private const val TAG = "BookedUpdater"
        private const val CHANNEL = "progress"
        private const val ID = 2
        private const val LONGEST_MS = 4L * 60 * 60 * 1000
        private var on = false

        /** Started and ended with the work; an update never fails because this could not be started. */
        fun follow(context: Context, busy: Boolean) {
            if (busy == on) return
            on = busy
            val i = Intent(context, KeepGoing::class.java)
            try { if (busy) context.startService(i) else context.stopService(i) } catch (e: Exception) { Log.w(TAG, "keep going: $busy", e); on = false }
        }

        internal fun resetForTest() { on = false }
    }
}
