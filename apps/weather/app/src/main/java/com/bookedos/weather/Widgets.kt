// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.weather

import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import com.bookedos.weather.core.Freshness
import com.bookedos.weather.core.Hour
import com.bookedos.weather.core.Place
import com.bookedos.weather.core.Policy
import com.bookedos.weather.core.Present
import com.bookedos.weather.core.Times
import com.bookedos.weather.core.WidgetBinding
import com.bookedos.weather.core.WidgetUpdates
import com.bookedos.weather.core.Wmo
import com.bookedos.ui.Ui
import java.time.ZoneId

/**
 * The five widgets (agreed file, Widgets): plain RemoteViews, ink on their own paper (resource colours, so the launcher
 * draws them in Dark theme by itself; the drawings are white masks it tints), heavy figures, and every one prints the
 * time of its forecast. Nothing on them changes by itself between updates.
 */
object Widgets {
    enum class Kind(val label: String, val size: String, val shows: String, val provider: Class<out AppWidgetProvider>, val layout: Int, val page: MainActivity.Tab) {
        SMALL("Small", "1 x 1", "Icon and temperature", SmallWidget::class.java, R.layout.widget_small, MainActivity.Tab.NOW),
        TEMPERATURE("Temperature", "2 x 1", "Temperature, condition, high and low", TemperatureWidget::class.java, R.layout.widget_temperature, MainActivity.Tab.NOW),
        NEXT_HOURS("Next hours", "4 x 1", "Now and the next 4 hours", NextHoursWidget::class.java, R.layout.widget_next_hours, MainActivity.Tab.HOURS),
        TODAY("Today", "4 x 2", "Now, high and low, and 5 days", TodayWidget::class.java, R.layout.widget_today, MainActivity.Tab.DAYS),
        FULL("Full", "4 x 3", "Now, the 12 hour chart, and 5 days", FullWidget::class.java, R.layout.widget_full, MainActivity.Tab.NOW),
    }

    fun ids(ctx: Context): Map<Kind, IntArray> {
        val awm = AppWidgetManager.getInstance(ctx) ?: return emptyMap()
        return Kind.entries.associateWith { awm.getAppWidgetIds(ComponentName(ctx, it.provider)) ?: IntArray(0) }
    }

    fun allIds(ctx: Context): List<Int> = ids(ctx).values.flatMap { it.toList() }

    fun kindOf(ctx: Context, id: Int): Kind? = ids(ctx).entries.firstOrNull { id in it.value }?.key

    /** "Today", for the sheet that removes a widget's place. */
    fun nameOf(ctx: Context, id: Int): String? = kindOf(ctx, id)?.label

    /** The bindings of the widgets placed now (a widget never configured follows the default place). */
    fun bindings(ctx: Context): List<WidgetBinding> = allIds(ctx).map { Weather.binding(it) ?: WidgetBinding(it, null) }

    /** Draw every widget again from what is saved (no network). */
    fun refresh(ctx: Context) {
        val awm = AppWidgetManager.getInstance(ctx) ?: return
        for ((k, ids) in ids(ctx)) for (id in ids) runCatching { awm.updateAppWidget(id, views(ctx, k, id, awm.getAppWidgetOptions(id))) }
    }

    /** A widget's views now. [opts] gives its size on the home screen, for the chart's bitmap. */
    fun views(ctx: Context, k: Kind, id: Int, opts: Bundle?): RemoteViews {
        Weather.init(ctx)
        val b = Weather.binding(id) ?: WidgetBinding(id, null)
        val p = Weather.places.resolve(b)
        if (p == null) {
            val choose = b.placeId != null
            return RemoteViews(ctx.packageName, R.layout.widget_message).apply {
                setTextViewText(R.id.message, if (choose) "Choose a place" else "Tap to set up")
                setOnClickPendingIntent(android.R.id.background, if (choose) configure(ctx, id) else open(ctx, k, id, null))
            }
        }
        val f = Weather.forecast(p.id)
        val s = Weather.snapshot(p.id)
        val now = Weather.clock()
        // a configured place with nothing saved yet: opening the app gets it
        if (f == null || s?.forecastAt == null) return RemoteViews(ctx.packageName, R.layout.widget_message).apply {
            setTextViewText(R.id.message, "Open to update")
            setTextViewText(R.id.place, p.name); setViewVisibility(R.id.place, View.VISIBLE)
            setOnClickPendingIntent(android.R.id.background, open(ctx, k, id, p))
        }
        val u = Weather.units
        val at = s.forecastAt!!
        val time = Times.stamp(at, ZoneId.systemDefault(), now)
        // the same reading of the saved forecast as Now: an estimate says it is one, beyond 72 hours there is no number
        val head = Present.of(f, at, now)
        val c = head.conditions?.takeIf { head.hasNumber }
        val today = f.day(Freshness.today(f, now))
        val d = ctx.resources.displayMetrics.density
        fun ic(i: Wmo.Icon, dp: Float, stroke: Float = 2f) = WeatherIcons.bitmap(i, (dp * d).toInt(), Color.WHITE, stroke * d)
        val nowIcon = Wmo.icon(c?.code, c?.isDay ?: true)
        val rv = RemoteViews(ctx.packageName, k.layout)
        rv.setOnClickPendingIntent(android.R.id.background, open(ctx, k, id, p))
        val words = when {
            c == null -> Present.noNumber(head, now)
            head.estimate -> "Forecast for ${Times.hour(c.validAt, f.zone)}"
            else -> Wmo.words(c.code)
        }
        // an estimate's time is when it was saved, said as such
        val stamp = if (head.kind == Present.Kind.CURRENT && !head.fromHour) time else "Saved $time"
        when (k) {
            Kind.SMALL -> {
                rv.setImageViewBitmap(R.id.icon, ic(nowIcon, 36f, 2.5f))
                rv.setTextViewText(R.id.temp, u.t(c?.temp))
                rv.setTextViewText(R.id.time, if (c == null || head.estimate) "Saved $time" else time)
                rv.setContentDescription(android.R.id.background, "${p.name}, ${u.t(c?.temp)}, $words, $stamp")
            }
            Kind.TEMPERATURE -> {
                rv.setTextViewText(R.id.temp, u.t(c?.temp))
                rv.setTextViewText(R.id.condition, words)
                rv.setTextViewText(R.id.highlow, "H ${u.t(today?.high)} L ${u.t(today?.low)}")
                rv.setTextViewText(R.id.place, "${p.name} $stamp")
            }
            Kind.NEXT_HOURS -> {
                rv.setTextViewText(R.id.place, "${p.name} $stamp")
                rv.removeAllViews(R.id.cols)
                rv.addView(R.id.cols, col(ctx, if (c != null && head.fromHour) Times.hour(c.validAt, f.zone) else "Now", ic(nowIcon, 26f), u.t(c?.temp), null))
                for (h in Freshness.nextHours(f, now, 4)) rv.addView(R.id.cols, col(ctx, Times.hour(h.time, f.zone), ic(Wmo.icon(h.code, h.isDay ?: true), 26f), u.t(h.temp), null))
            }
            Kind.TODAY, Kind.FULL -> {
                rv.setImageViewBitmap(R.id.icon, ic(nowIcon, 44f, 2.5f))
                rv.setTextViewText(R.id.temp, u.t(c?.temp))
                rv.setTextViewText(R.id.condition, words)
                rv.setTextViewText(R.id.highlow, "High ${u.t(today?.high)} Low ${u.t(today?.low)}")
                rv.setTextViewText(R.id.place, "${p.name} $stamp")
                rv.removeAllViews(R.id.days)
                val dayList = Freshness.days(f, now).take(5)
                val t0 = Freshness.today(f, now)
                for (day in dayList) rv.addView(R.id.days, col(ctx, if (day.date == t0) "Today" else Times.weekday(day.date),
                    ic(Wmo.icon(day.code), 26f), u.t(day.high), u.t(day.low)))
                if (k == Kind.FULL) {
                    val wDp = (opts?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH) ?: 0).takeIf { it > 0 } ?: 320
                    // the chart's slot: the widget less its now row, its days row and padding (about 170 dp)
                    val hDp = ((opts?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT) ?: 0).takeIf { it > 0 } ?: 260) - 170f * Ui.fontScale(ctx).coerceAtMost(1.3f)
                    rv.setImageViewBitmap(R.id.chart, chartBitmap(ctx, Freshness.hoursFrom(f, now, 12), f.zone, (wDp - 20).toFloat(), maxOf(90f, hDp)))
                }
            }
        }
        return rv
    }

    /** The 12 hour chart as a white mask on clear, for the launcher to tint ink. */
    fun chartBitmap(ctx: Context, hours: List<Hour>, zone: ZoneId, wDp: Float, hDp: Float): Bitmap {
        val d = ctx.resources.displayMetrics.density
        val w = (wDp * d).toInt().coerceAtLeast(1); val h = (hDp * d).toInt().coerceAtLeast(1)
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Chart.draw(Canvas(b), w, h, hours, Weather.units, zone, Color.WHITE, null, d, 12f * d)
        return b
    }

    private fun col(ctx: Context, top: String, icon: Bitmap, value: String, sub: String?): RemoteViews =
        RemoteViews(ctx.packageName, R.layout.widget_col).apply {
            setTextViewText(R.id.top, top); setImageViewBitmap(R.id.icon, icon); setTextViewText(R.id.value, value)
            if (sub != null) { setTextViewText(R.id.sub, sub); setViewVisibility(R.id.sub, View.VISIBLE) }
        }

    private fun open(ctx: Context, k: Kind, id: Int, p: Place?): PendingIntent {
        val i = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_PAGE, k.page.name)
            p?.let { putExtra(MainActivity.EXTRA_PLACE, it.id) }
        }
        return PendingIntent.getActivity(ctx, id, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun configure(ctx: Context, id: Int): PendingIntent {
        val i = Intent(ctx, ConfigureActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        }
        return PendingIntent.getActivity(ctx, 100_000 + id, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
}

/** The five providers share one body; each is its own entry in the launcher's widget list. */
open class WeatherWidget(private val kind: Widgets.Kind) : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, awm: AppWidgetManager, ids: IntArray) {
        Weather.init(ctx)
        for (id in ids) runCatching { awm.updateAppWidget(id, Widgets.views(ctx, kind, id, awm.getAppWidgetOptions(id))) }
        WidgetJob.sync(ctx)
    }

    override fun onAppWidgetOptionsChanged(ctx: Context, awm: AppWidgetManager, id: Int, opts: Bundle) {
        Weather.init(ctx)
        runCatching { awm.updateAppWidget(id, Widgets.views(ctx, kind, id, opts)) }
    }

    override fun onDeleted(ctx: Context, ids: IntArray) { Weather.init(ctx); Weather.unbind(ids) }

    override fun onEnabled(ctx: Context) { Weather.init(ctx); WidgetJob.sync(ctx) }

    override fun onDisabled(ctx: Context) { Weather.init(ctx); WidgetJob.sync(ctx) }
}

class SmallWidget : WeatherWidget(Widgets.Kind.SMALL)
class TemperatureWidget : WeatherWidget(Widgets.Kind.TEMPERATURE)
class NextHoursWidget : WeatherWidget(Widgets.Kind.NEXT_HOURS)
class TodayWidget : WeatherWidget(Widgets.Kind.TODAY)
class FullWidget : WeatherWidget(Widgets.Kind.FULL)

/**
 * The one widget job: every hour (or 3 hours), on Wi-Fi (an unmetered network) only, only while at least one widget is
 * placed and Widget updates is not Off. The app itself, while open, updates on any network (Weather.update). Android defers it in Doze and Battery Saver as it chooses. Each pass fetches each distinct
 * widget place once, however many widgets show it, then draws every widget once.
 */
class WidgetJob : JobService() {
    @Volatile private var stopped = false

    override fun onStartJob(params: JobParameters): Boolean {
        Weather.init(this)
        stopped = false
        Thread({
            val places = Policy.widgetPlaces(Widgets.bindings(this), Weather.places)
            val now = Weather.clock()
            for (p in places) {
                if (stopped) break                       // the system stopped the job: no more places
                // a quick first pass (a widget just placed) skips a place updated in the last half hour
                if (params.jobId == ONCE && !Policy.dueOnOpen(Weather.snapshot(p.id)?.forecastAt, now)) continue
                // the same operation as the app's: a place the app is updating now is joined, not fetched twice
                runCatching { Weather.updateNow(p) }
            }
            if (!stopped) { Widgets.refresh(this); jobFinished(params, false) }
        }, "widget-pass").start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean { stopped = true; return true }

    companion object {
        const val PERIODIC = 1
        const val ONCE = 2
        private const val NETWORK = JobInfo.NETWORK_TYPE_UNMETERED

        /** Start, change or cancel the job to match the widgets placed and the setting. */
        fun sync(ctx: Context) {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return
            val every = Weather.widgetUpdates
            if (Widgets.allIds(ctx).isEmpty() || every == WidgetUpdates.OFF) { js.cancel(PERIODIC); js.cancel(ONCE); return }
            val ms = every.hours * 3_600_000L
            val job = js.getPendingJob(PERIODIC)
            if (job?.intervalMillis != ms || job.networkType != NETWORK) {
                js.schedule(JobInfo.Builder(PERIODIC, ComponentName(ctx, WidgetJob::class.java))
                    .setRequiredNetworkType(NETWORK).setPeriodic(ms).build())
            }
        }

        /** One pass soon (a widget was just placed or given a place). */
        fun soon(ctx: Context) {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return
            if (Weather.widgetUpdates == WidgetUpdates.OFF) return
            js.schedule(JobInfo.Builder(ONCE, ComponentName(ctx, WidgetJob::class.java))
                .setRequiredNetworkType(NETWORK).build())
        }
    }
}
