// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.epdsettings

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import java.io.File

/**
 * The stock refresh profile's app classes (2026-12-12). 4.3.1 gives preinstalled apps HD and no Regal, every other app
 * Speed. The bridge reads which is which from stock_system.list in this app's device-protected files directory (one
 * package a line; epdbridge.c STOCK_LIST): preinstalled = FLAG_SYSTEM or FLAG_UPDATED_SYSTEM_APP. Written when the event
 * service connects (every boot) and whenever a package is added, replaced or removed; only rewritten when it changed,
 * by one rename, so the bridge never reads half a list. Without a list the bridge runs every app in HD.
 */
object StockClassList {
    const val NAME = "stock_system.list"

    /** The list's text for these packages: the preinstalled ones, sorted, one a line. */
    fun text(apps: List<Pair<String, Int>>): String =
        apps.filter { (_, flags) -> flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0 }
            .map { it.first }.distinct().sorted().joinToString("") { "$it\n" }

    @Synchronized   // one enumeration at a time, so the list written last is always the latest enumeration
    fun write(ctx: Context) {
        try {
            @Suppress("DEPRECATION")
            val apps = ctx.packageManager.getInstalledApplications(PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_UNINSTALLED_PACKAGES)
                .map { it.packageName to it.flags }
            val want = text(apps)
            val f = File(Store.dir(ctx), NAME)
            if (f.exists() && f.readText() == want) return
            val tmp = File.createTempFile("$NAME.", ".tmp", f.parentFile)
            tmp.writeText(want)
            tmp.setReadable(true, false)
            if (!tmp.renameTo(f)) tmp.delete()
        } catch (e: Exception) { android.util.Log.w("StockClassList", "write failed", e) }
    }

    /** Rewrites the list on every package change while [ctx] (the event service) lives. */
    fun watch(ctx: Context): BroadcastReceiver {
        val r = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { Thread { write(c.applicationContext) }.start() } }
        val f = IntentFilter().apply { addAction(Intent.ACTION_PACKAGE_ADDED); addAction(Intent.ACTION_PACKAGE_REPLACED); addAction(Intent.ACTION_PACKAGE_REMOVED); addAction(Intent.ACTION_PACKAGE_CHANGED); addDataScheme("package") }
        ctx.registerReceiver(r, f, Context.RECEIVER_EXPORTED)
        return r
    }
}
