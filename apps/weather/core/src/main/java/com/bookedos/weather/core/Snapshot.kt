// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.weather.core

import java.io.File
import java.io.FileOutputStream

/**
 * What is kept for one place: the last good answer of each source, as received (checked before it was kept), with the
 * time it arrived, and the last failure. Sources fail apart: a failed alert check never changes the forecast's time,
 * and a failed forecast never makes the alerts look checked.
 */
data class Snapshot(
    val forecast: String? = null, val forecastAt: Long? = null,
    val air: String? = null, val airAt: Long? = null,
    val alerts: String? = null, val alertsAt: Long? = null,
    /** api.weather.gov's /points answer for this place: true covered, false not, null not yet known. */
    val covered: Boolean? = null, val coveredAt: Long? = null,
    /** The last failed update of the forecast, and whether the device was offline then. */
    val failedAt: Long? = null, val offline: Boolean = false,
    val alertsFailedAt: Long? = null,
) {
    fun encode(): String = Json.write(linkedMapOf(
        "forecast" to forecast, "forecastAt" to forecastAt, "air" to air, "airAt" to airAt,
        "alerts" to alerts, "alertsAt" to alertsAt, "covered" to covered, "coveredAt" to coveredAt,
        "failedAt" to failedAt, "offline" to offline, "alertsFailedAt" to alertsFailedAt))

    /** The forecast, or null when none is kept (or it no longer reads). */
    fun forecastOrNull(): Forecast? = forecast?.let { runCatching { OpenMeteo.parseForecast(it) }.getOrNull() }

    fun airOrNull(now: Long): OpenMeteo.Air? = air?.let { runCatching { OpenMeteo.parseAir(it, now) }.getOrNull() }

    /** What Now says about alerts for [place] at [now]. */
    fun alertState(place: Place, now: Long): AlertState {
        if (!place.us || covered == false) return AlertState.Unavailable
        val at = alertsAt ?: return AlertState.NotChecked(null)
        val list = alerts?.let { runCatching { Nws.parseAlerts(it) }.getOrNull() } ?: return AlertState.NotChecked(null)
        val active = list.filter { it.activeAt(now) }
        if (active.isNotEmpty()) return AlertState.Active(active, at)
        val failedSince = alertsFailedAt?.let { it > at } == true
        return if (!failedSince && now - at in 0..Policy.ALERTS_FRESH_MS) AlertState.None(at) else AlertState.NotChecked(at)
    }

    companion object {
        fun decode(text: String?): Snapshot? {
            if (text.isNullOrBlank()) return null
            val o = runCatching { Json.obj(text) }.getOrNull() ?: return null
            fun l(k: String) = o.num(k)?.toLong()
            return Snapshot(o.str("forecast"), l("forecastAt"), o.str("air"), l("airAt"), o.str("alerts"), l("alertsAt"),
                o["covered"] as? Boolean, l("coveredAt"), l("failedAt"), o["offline"] == true, l("alertsFailedAt"))
        }
    }
}

sealed class AlertState {
    /** Checked within the hour and nothing active. */
    data class None(val checkedAt: Long) : AlertState()
    data class Active(val alerts: List<Nws.Alert>, val checkedAt: Long) : AlertState()
    /** Not checked, or the last check is over an hour old or failed since: never "No active alerts". */
    data class NotChecked(val lastAt: Long?) : AlertState()
    /** Outside the US (the weather.gov alerts cover US places only). */
    object Unavailable : AlertState()
}

/** Files written whole or not at all: a temporary file beside the target, synced, then renamed over it. */
object AtomicFiles {
    fun write(f: File, text: String) {
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        try { FileOutputStream(tmp).use { o -> o.write(text.toByteArray(Charsets.UTF_8)); o.fd.sync() } }
        catch (e: java.io.IOException) { tmp.delete(); throw e }   // half a file on a full storage only makes it fuller
        if (!tmp.renameTo(f)) { f.delete(); if (!tmp.renameTo(f)) { tmp.delete(); throw java.io.IOException("could not replace ${f.name}") } }
    }

    /** The file's text, or null when it is missing or unreadable. A left-over temporary file is ignored. */
    fun read(f: File): String? = runCatching { if (f.isFile) f.readText(Charsets.UTF_8) else null }.getOrNull()
}
