// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.inknotes

import android.app.Activity
import android.app.Application
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.system.Os
import androidx.core.view.WindowCompat
import com.bookedos.inknotes.ui.AppLock
import com.bookedos.inknotes.ui.Design

/**
 * The app lock's watch over the activities, which has to be in place before the first one is created, and so cannot live
 * in any of them; and the palette (Design.setDark), set from the device's Dark theme just before each screen is created,
 * so every view a screen builds is drawn in it. A change of Dark theme recreates the screen (uiMode is not among the
 * activities' configChanges), and this runs again for the new one.
 */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // ONNX Runtime, which reads handwriting, reports its use to Microsoft unless this is set before its library loads
        // (OcrEngine, long after this). The manifest leaves out the part that sends, and the app has no network permission.
        Os.setenv("ORT_DISABLE_TELEMETRY", "1", true)
        AppLock.install(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
                Design.setDark(isNight(activity))
                // the window's own background before the first frame, so a black screen does not open on a white one
                activity.window.setBackgroundDrawable(ColorDrawable(Design.PAPER))
            }
            override fun onActivityPostCreated(activity: Activity, savedInstanceState: Bundle?) {
                WindowCompat.getInsetsController(activity.window, activity.window.decorView).apply {
                    isAppearanceLightStatusBars = !Design.dark; isAppearanceLightNavigationBars = !Design.dark
                }
            }
            override fun onActivityResumed(activity: Activity) {
                // back to a screen made in the other palette (Dark theme changed while it was behind another): this one's
                Design.setDark(isNight(activity))
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    private fun isNight(a: Activity) = (a.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
}
