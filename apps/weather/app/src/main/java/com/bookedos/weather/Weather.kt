// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.weather

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import com.bookedos.weather.core.AtomicFiles
import com.bookedos.weather.core.Forecast
import com.bookedos.weather.core.ForecastError
import com.bookedos.weather.core.IpApi
import com.bookedos.weather.core.Nws
import com.bookedos.weather.core.OpenMeteo
import com.bookedos.weather.core.Place
import com.bookedos.weather.core.PlaceList
import com.bookedos.weather.core.Policy
import com.bookedos.weather.core.Search
import com.bookedos.weather.core.Snapshot
import com.bookedos.weather.core.Units
import com.bookedos.weather.core.WidgetBinding
import com.bookedos.weather.core.WidgetUpdates
import com.bookedos.weather.core.Json
import java.io.File
import java.util.concurrent.Executors

/**
 * The app's data: places, settings, widget places and each place's saved forecast, all in noBackupFilesDir (never in
 * a backup), each file written whole or not at all. Updates run off the main thread, one operation per place at a time,
 * shared by the pages, the reconnect after wake, the widget job and its first pass (a second request for a place
 * already updating joins it). Listeners hear twice per operation: when it starts (the status line only) and once
 * when it is done (one settled repaint). A place removed or replaced while its update runs is never written back
 * (a generation fence).
 *
 * Nothing about places or searches is logged.
 */
object Weather {
    private lateinit var app: Context
    private lateinit var dir: File
    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(2)

    /** The clock and the network, swapped by the tests. */
    var clock: () -> Long = { System.currentTimeMillis() }
    var net: Fetcher = Http
    var online: () -> Boolean = { isOnline() }
    /** The default network as the pages watch it while shown (the tests drive a fake). */
    var netWatch: NetWatch = SystemNetWatch
    /** Where background work runs (the tests run it at once). */
    var runner: (Runnable) -> Unit = { pool.execute(it) }

    var places = PlaceList(); private set
    var units = Units.US; private set
    var widgetUpdates = WidgetUpdates.HOURLY; private set
    var bindings: List<WidgetBinding> = emptyList(); private set

    private val snapshots = HashMap<String, Snapshot>()
    private val parsed = HashMap<String, Pair<String, Forecast?>>()
    /** The operation in flight for each place; joiners wait on it. */
    private val updating = HashMap<String, java.util.concurrent.CountDownLatch>()
    /** Bumped when a place is removed or replaced: an update started before writes nothing. */
    private val generations = HashMap<String, Int>()
    private val blockedUntil = HashMap<String, Long>()
    val cooldown = Policy.Cooldown()
    /** [placeId] null: everything (places, units). [done] false: an update just started (redraw the status line only). */
    fun interface Listener { fun changed(placeId: String?, done: Boolean) }
    private val listeners = ArrayList<Listener>()
    private var ready = false

    @Synchronized fun init(ctx: Context) {
        if (ready) return
        app = ctx.applicationContext
        dir = File(app.noBackupFilesDir, "weather")
        load()
        ready = true
    }

    private fun load() {
        places = PlaceList.decode(AtomicFiles.read(File(dir, "places.json")))
        val s = AtomicFiles.read(File(dir, "settings.json"))?.let { runCatching { Json.obj(it) }.getOrNull() }
        units = Units.decode(s?.get("units") as? String)
        widgetUpdates = WidgetUpdates.of(s?.get("widgets") as? String)
        bindings = PlaceList.decodeBindings(AtomicFiles.read(File(dir, "widgets.json")))
        snapshots.clear(); parsed.clear()
    }

    // ------------------------------------------------------------------ listening

    fun listen(l: Listener) { listeners += l }
    fun unlisten(l: Listener) { listeners -= l }
    private fun changed(placeId: String? = null, done: Boolean = true) { main.post { listeners.toList().forEach { it.changed(placeId, done) } } }

    @Synchronized private fun gen(id: String): Int = generations[id] ?: 0
    @Synchronized private fun bump(id: String) { generations[id] = gen(id) + 1 }

    // ------------------------------------------------------------------ places and settings

    /**
     * Every file of the app is saved here. One that cannot be written (the storage is full) is logged and the app goes on
     * with what it has in memory; the next change saves again. Until 2026-12-28 the failure closed the app.
     */
    private fun save(f: File, text: String) {
        try { AtomicFiles.write(f, text) } catch (e: java.io.IOException) { android.util.Log.w("Weather", "${f.name} not saved: ${e.message}") }
    }
    private fun savePlaces() = save(File(dir, "places.json"), places.encode())
    private fun saveSettings() = save(File(dir, "settings.json"), Json.write(linkedMapOf("units" to units.encode(), "widgets" to widgetUpdates.name)))
    private fun saveBindings() = save(File(dir, "widgets.json"), PlaceList.encodeBindings(bindings))

    @Synchronized fun add(p: Place): PlaceList.Added {
        val old = places[p.id]
        val (l, r) = if (p.here) places.setHere(p) else places.add(p)
        if (r == PlaceList.Added.ADDED) {
            // a new Here replaces the old one: its forecast was for another town
            if (p.here && old != null && (old.lat != p.lat || old.lon != p.lon)) { bump(p.id); snapshots.remove(p.id); parsed.remove(p.id); file(p.id).delete() }
            places = l; savePlaces(); changed(); Widgets.refresh(app)
        }
        return r
    }

    @Synchronized fun change(l: PlaceList) { places = l; savePlaces(); changed(); Widgets.refresh(app) }

    @Synchronized fun remove(id: String) {
        places = places.remove(id); savePlaces()
        bump(id); snapshots.remove(id); parsed.remove(id); file(id).delete()
        changed(); Widgets.refresh(app)
    }

    @Synchronized fun setUnits(u: Units) { units = u; saveSettings(); changed(); Widgets.refresh(app) }

    @Synchronized fun setWidgetUpdates(w: WidgetUpdates) { widgetUpdates = w; saveSettings(); changed(); WidgetJob.sync(app) }

    @Synchronized fun bind(widgetId: Int, placeId: String?) {
        bindings = bindings.filter { it.widgetId != widgetId } + WidgetBinding(widgetId, placeId); saveBindings()
    }

    @Synchronized fun unbind(ids: IntArray) { bindings = bindings.filter { it.widgetId !in ids }; saveBindings() }

    fun binding(widgetId: Int): WidgetBinding? = bindings.firstOrNull { it.widgetId == widgetId }

    /** Every place, forecast, setting and widget place, gone. Widgets then say "Tap to set up". */
    @Synchronized fun deleteAll() {
        dir.deleteRecursively()
        for (p in places.places) bump(p.id)
        places = PlaceList(); units = Units.US; widgetUpdates = WidgetUpdates.HOURLY
        snapshots.clear(); parsed.clear(); cooldown.clear(); blockedUntil.clear()
        // the widgets stay, with no place: they say "Tap to set up"
        bindings = bindings.map { it.copy(placeId = null) }; saveBindings()
        changed(); Widgets.refresh(app); WidgetJob.sync(app)
    }

    // ------------------------------------------------------------------ saved forecasts

    private fun file(id: String) = File(File(dir, "cache"), id.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".json")

    @Synchronized fun snapshot(id: String): Snapshot? =
        snapshots[id] ?: Snapshot.decode(AtomicFiles.read(file(id)))?.also { snapshots[id] = it }

    /** The saved forecast of [id], read once per arrival. */
    @Synchronized fun forecast(id: String): Forecast? {
        val s = snapshot(id) ?: return null
        val body = s.forecast ?: return null
        parsed[id]?.let { (b, f) -> if (b === body) return f }
        val f = s.forecastOrNull()
        parsed[id] = body to f
        return f
    }

    /** Keep [s] for [id], unless the place was removed or replaced since [generation] (then it is dropped). */
    @Synchronized private fun put(id: String, s: Snapshot, generation: Int = gen(id)) {
        if (generation != gen(id) || places[id] == null) return
        snapshots[id] = s
        save(file(id), s.encode())
    }

    /** For the tests and screenshots: a place's saved state, as if it had arrived. */
    fun putForTest(id: String, s: Snapshot) = put(id, s)

    fun isUpdating(id: String): Boolean = synchronized(updating) { id in updating }

    // ------------------------------------------------------------------ updates

    /** Start the operation for [p], or null when one is already in flight (then join that one). */
    private fun begin(p: Place): java.util.concurrent.CountDownLatch? = synchronized(updating) {
        if (p.id in updating) null else java.util.concurrent.CountDownLatch(1).also { updating[p.id] = it }
    }

    private fun end(p: Place, latch: java.util.concurrent.CountDownLatch) {
        synchronized(updating) { updating.remove(p.id) }
        latch.countDown()
        changed(p.id, done = true); Widgets.refresh(app)
    }

    /** Update [p] in the background unless it is already updating; pages and widgets hear once when it is done. */
    fun update(p: Place) {
        val latch = begin(p) ?: return
        changed(p.id, done = false)
        runner(Runnable { try { pass(p) } finally { end(p, latch) } })
    }

    /**
     * Update [p] on the calling thread (the widget job), or wait for the operation already in flight for it: one
     * request per place however many callers ask at once.
     */
    fun updateNow(p: Place) {
        val latch = begin(p)
        if (latch == null) { synchronized(updating) { updating[p.id] }?.await(30, java.util.concurrent.TimeUnit.SECONDS); return }
        changed(p.id, done = false)
        try { pass(p) } finally { end(p, latch) }
    }

    /**
     * One pass for [p], on the calling thread: the forecast, the air quality, and for a US place the alerts (with the
     * /points check once per 30 days). Each source keeps its last good answer when it fails.
     */
    private fun pass(p: Place) {
        val now = clock()
        val g = gen(p.id)
        var s = snapshot(p.id) ?: Snapshot()
        if (!online()) { put(p.id, s.copy(failedAt = now, offline = true, alertsFailedAt = if (p.us) now else s.alertsFailedAt), g); return }
        // forecast
        try {
            val body = fetch(OpenMeteo.forecastUrl(p.lat, p.lon), "application/json")
            OpenMeteo.parseForecast(body)      // checked before it is kept
            s = s.copy(forecast = body, forecastAt = now, failedAt = null, offline = false)
        } catch (e: NetError) { s = s.copy(failedAt = now, offline = e.offline) }
        catch (e: ForecastError) { s = s.copy(failedAt = now, offline = false) }
        // air quality
        try {
            val body = fetch(OpenMeteo.airUrl(p.lat, p.lon), "application/json")
            Json.obj(body).let { if (it["error"] == true) throw ForecastError("air") }
            s = s.copy(air = body, airAt = now)
        } catch (_: Exception) {}
        // alerts (US places)
        if (p.us) {
            if (Policy.pointsDue(s.coveredAt, now)) {
                try { s = s.copy(covered = Nws.parsePoints(fetch(Nws.pointsUrl(p.lat, p.lon), "application/geo+json")), coveredAt = now) }
                catch (e: NetError) { if (e.code == 404) s = s.copy(covered = false, coveredAt = now) }
                catch (_: Exception) {}
            }
            if (s.covered != false) try {
                val body = fetch(Nws.alertsUrl(p.lat, p.lon), "application/geo+json")
                Nws.parseAlerts(body)
                s = s.copy(alerts = body, alertsAt = now)
            } catch (_: Exception) { s = s.copy(alertsFailedAt = now) }
        }
        put(p.id, s, g)
    }

    /** A request, unless its host asked us to wait (Retry-After). */
    private fun fetch(url: String, accept: String): String {
        val host = java.net.URL(url).host
        synchronized(blockedUntil) { blockedUntil[host]?.let { if (clock() < it) throw NetError(429, "waiting") } }
        try { return net.get(url, accept) }
        catch (e: NetError) { e.retryAt?.let { t -> synchronized(blockedUntil) { blockedUntil[host] = t } }; throw e }
    }

    /** A search by name or ZIP code (a US ZIP first); on the calling thread. */
    fun search(q: String): List<OpenMeteo.Found> {
        if (!online()) throw NetError(0, "offline", offline = true)
        for (u in Search.urls(q)) {
            val r = OpenMeteo.parseGeocode(fetch(u, "application/json"))
            if (r.isNotEmpty()) return r
        }
        return emptyList()
    }

    /** Find my town: one request to ipapi.co, on the calling thread. Null when it gave no usable town. */
    fun guessTown(): IpApi.Guess? {
        if (!online()) throw NetError(0, "offline", offline = true)
        return IpApi.parse(fetch(IpApi.URL, "application/json"))
    }

    /** Update every saved place that has no forecast or one over 30 minutes old (Places' "Update saved places"). */
    fun updateDue(): Int {
        val now = clock()
        val due = places.places.filter { Policy.dueOnOpen(snapshot(it.id)?.forecastAt, now) }
        due.forEach { update(it) }
        return due.size
    }

    private fun isOnline(): Boolean {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /** For the tests: everything forgotten and read again from [ctx]'s files (deleted first). */
    fun resetForTest(ctx: Context) {
        ready = false; init(ctx); dir.deleteRecursively(); load()
        listeners.clear(); cooldown.clear(); blockedUntil.clear(); synchronized(updating) { updating.clear() }
        runner = { it.run() }
    }
}
