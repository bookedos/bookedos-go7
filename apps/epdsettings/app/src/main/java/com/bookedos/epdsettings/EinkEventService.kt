// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.epdsettings

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import java.io.File

/**
 * The reader's eyes and ears for the e-paper bridge. An accessibility service is told about
 * window changes the moment they happen, and a broadcast receiver gets screen off / on and
 * unlock at once; the bridge used to discover all of this by polling dumpsys once a second,
 * and that second is exactly when Android's lock animation frames were being drawn wrong.
 * Events are appended to the app's files/events; the bridge tails that file every 12 ms.
 */
class EinkEventService : AccessibilityService() {
    companion object {
        @Volatile private var instance: EinkEventService? = null
        /** One screenful scroll as a swipe, by the configured distance; header/footer bands are kept out of the swipe. */
        fun scroll(down: Boolean, pkg: String) { instance?.doScroll(down, pkg) }
        fun toast(ctx: Context, text: String) { try { android.os.Handler(ctx.mainLooper).post { android.widget.Toast.makeText(ctx, text, android.widget.Toast.LENGTH_SHORT).show() } } catch (_: Exception) {} }
        /** True while the service is connected in this process; the Screenshot tile greys out otherwise. */
        fun running(): Boolean = instance != null
        /** Take a screenshot 600 ms from now, once the shade has folded away; false with no connected instance. */
        fun screenshotSoon(): Boolean {
            val s = instance ?: return false
            android.os.Handler(s.mainLooper).postDelayed({ s.performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT) }, 600)
            return true
        }
        /** light_cover: register the cover's sensors again (the bridge after a sensor-service restrict, which leaves them
         *  switched off in the HAL while listed as active; and at every screen on). */
        fun coverRenew() { instance?.let { it.coverStop(); it.coverStart() } }
        /** light_cover, asleep (speed and battery plan step 1, 2026-11-24): the bridge says whether the cover caused this
         *  sleep. Not armed (button, timeout, Sleep tile): an opening cannot wake, so no sensor stays registered (the wake-up
         *  proximity woke the chip about 15 times a second with the screen off). Armed: only the wake-up proximity stays (the
         *  opening), its events batched (COVER_BATCH_US). The screen on registers both again; no word keeps both. */
        fun coverSleep(armed: Boolean) { instance?.let { s -> s.main.post { s.coverAsleep(armed) } } }
        /** The daemon asks for the current state (state_sync): it opened the feed, released the boot, or the display came on. */
        fun stateSync() { instance?.let { s -> s.main.post { s.syncState() } } }
        fun eventsFile(ctx: Context): File = Store.file(ctx, "events")
        /** When a line was last written (uptime ms): the heartbeat empties the feed only after a quiet spell (trimEventFeed). */
        @Volatile private var lastEmitAt = 0L
        /** Past this size the feed is emptied: the limit the service start used until 2026-10-09. */
        private const val EVENTS_LIMIT = 200_000L
        /** light_cover: at or below this many lux with the proximity sensor near, the cover is closed (tuned with a real folio). */
        private const val COVER_DARK_LUX = 5f
        /** light_cover: an open reading at least this bright lets a paired light drop shorten the close hold (a trial value). */
        private const val COVER_BRIGHT_LUX = 10f
        /** light_cover: the wake-up proximity's batching while asleep under the cover (a trial value: the opening reaches
         *  the bridge at most this late, then its 0.3 s hold). */
        private const val COVER_BATCH_US = 500_000
        /** Setup's time zone (TimeZoneActivity): the detected zone, shown first in the list, and whether the person chose one. */
        @Volatile var tzSuggested: String? = null
        @Volatile var tzPicked = false
        /** The open time zone list, told when the detected zone comes in. Main thread only. */
        var tzArrived: (() -> Unit)? = null
        private const val SUW = "org.lineageos.setupwizard"
        /** The Palma's vendor build.prop sets persist.sys.timezone=Asia/Shanghai: a fresh setup starts there. */
        private const val VENDOR_TZ = "Asia/Shanghai"
        fun emit(ctx: Context, line: String) {
            lastEmitAt = android.os.SystemClock.uptimeMillis()
            try { val f = eventsFile(ctx); f.parentFile?.mkdirs(); f.appendText("${System.currentTimeMillis()} $line\n") }
            catch (e: Exception) { Log.w("EinkEvents", "emit failed: $line", e) }
        }
    }

    private var lastWindow = ""
    /* The config is re-read on every scroll gesture and every overlay refresh; parsing it each time
       is wasted work when the file has not changed, so it is cached on the file's stamp and size. */
    private var cfgStamp = -1L; private var cfgSize = -1L; private var cfgCached: Config? = null
    private fun config(): Config {
        val f = ConfigStore.file(this)
        val stamp = f.lastModified(); val size = f.length()
        cfgCached?.let { if (stamp == cfgStamp && size == cfgSize) return it }
        return ConfigStore.load(this).also { cfgCached = it; cfgStamp = stamp; cfgSize = size }
    }
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> { hideCloseAll(); emit(ctx, "SCREEN_OFF") }   /* before the sleep picture: never in it */
                Intent.ACTION_SCREEN_ON -> { emit(ctx, "SCREEN_ON keyguard=${keyguardUp()}"); coverStop(); coverStart() }
                Intent.ACTION_USER_PRESENT -> emit(ctx, "UNLOCKED")
                Intent.ACTION_POWER_CONNECTED -> emit(ctx, "POWER plugged=1")   /* the bridge's charger deadlines (speed and battery step 6) */
                Intent.ACTION_POWER_DISCONNECTED -> emit(ctx, "POWER plugged=0")
                Intent.ACTION_SHUTDOWN, Intent.ACTION_REBOOT -> { hideCloseAll(); emit(ctx, "SHUTDOWN") }   // started outside our power menu: freeze on the sleep screen
            }
        }
    }

    private fun keyguardUp(): Int {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        return if (km.isKeyguardLocked) 1 else 0
    }

    private var strip: android.view.View? = null
    private fun screenWidth(): Int = try { (getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager).currentWindowMetrics.bounds.width() } catch (_: Exception) { resources.displayMetrics.widthPixels }
    /* The display rotation, for the bridge (2026-09-21, reports/rotation-investigation.md B1): its only other source was a
       window dump that runs after 120 s without events, i.e. never while this service is alive, so it missed every
       rotation. "ROTATION n" (n = Surface.ROTATION_*) goes out when the service starts and on every change; the overlays
       sized from the screen width (edge strip, scroll buttons, tap zones) are laid out again for the new shape. */
    private var lastRotation = -1
    /* Auto-rotate turned on or off anywhere (Android Settings too): the bridge sets the matching window-manager and sensor
       modes (a lock is absolute there, so Auto from Android Settings alone would never rotate). */
    private val autoRotateObserver = object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            val v = try { android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.ACCELEROMETER_ROTATION) } catch (_: Exception) { return }
            emit(this@EinkEventService, "AUTO_ROTATE $v")
        }
    }
    private val displayListener = object : android.hardware.display.DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) { if (id == android.view.Display.DEFAULT_DISPLAY) reportRotation() }
    }
    private fun reportRotation() {
        val d = (getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager).getDisplay(android.view.Display.DEFAULT_DISPLAY) ?: return
        val r = d.rotation
        if (r == lastRotation) return
        lastRotation = r
        emit(this, "ROTATION $r")
    }
    /* The overlays are laid out again here, not in onDisplayChanged: by the time the configuration change reaches the
       service its resources describe the new shape (refreshTapZones and refreshScrollButtons size themselves from
       resources.displayMetrics, which can still hold the old width when the display callback fires). 180 degrees keeps
       the shape, so only a change of orientation relays them. */
    private var lastOrientation = 0
    /** Android's Dark theme as last told to the bridge (-1: not yet): its key dark_sys acts only while it is on (2026-10-07). */
    private var nightTold = -1
    private fun tellNight(c: android.content.res.Configuration) {
        val n = if ((c.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES) 1 else 0
        if (n != nightTold) {
            nightTold = n; emit(this, "NIGHT $n")
            val app = applicationContext; Thread { WallpaperReceiver.setLock(app, n == 1) }.start()   /* the lock wallpaper in the theme's paper */
        }
    }
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        tellNight(newConfig)
        IconTheme.configChanged(this, newConfig)   /* this app's own launcher icon, at a theme change only */
        if (newConfig.orientation == lastOrientation) return
        val first = lastOrientation == 0
        lastOrientation = newConfig.orientation
        if (first) return
        val wm = getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
        strip?.let { v -> try { val lp = v.layoutParams as android.view.WindowManager.LayoutParams; lp.width = screenWidth(); wm.updateViewLayout(v, lp) } catch (e: Exception) { Log.w("EinkEvents", "edge strip relayout failed", e) } }
        tapZones?.let { try { wm.removeView(it) } catch (_: Exception) {} }; tapZones = null
        scrollButtons?.let { try { wm.removeView(it) } catch (_: Exception) {} }; scrollButtons = null
        refreshScrollButtons(); refreshTapZones()
        Log.i("EinkEvents", "orientation ${newConfig.orientation}: overlays laid out for ${resources.displayMetrics.widthPixels} px")
    }
    private var tappingThrough = false
    private var tapCameBack = false   /* the repeated tap landed on the strip again */
    /* A tap on the edge strip belongs to what is under it (a full-screen reader's menu zone reaches the top of the screen;
       2026-12-04, a KOReader user). The strip lets touches pass for the moment the same tap is made again, as long as the
       finger held it, so a long press stays one. Only swipes down are the strip's own. */
    private fun tapThrough(x: Float, y: Float, heldMs: Long) {
        val v = strip ?: return
        if (tappingThrough) return
        val wm = getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
        val pass = android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        fun touchable(on: Boolean) = try {
            val lp = v.layoutParams as android.view.WindowManager.LayoutParams
            lp.flags = if (on) lp.flags and pass.inv() else lp.flags or pass
            wm.updateViewLayout(v, lp)
        } catch (e: Exception) { Log.w("EinkEvents", "edge strip tap", e) }
        tappingThrough = true; touchable(false)
        val done = { if (tappingThrough) { tappingThrough = false; touchable(true) } }
        /* The input side learns of the flag a frame or more after updateViewLayout returns: a tap made too early lands on
           the strip again (the first version's 40 ms always did), so it is made again a little later. */
        fun attempt(left: Int) {
            tapCameBack = false
            val tap = android.accessibilityservice.GestureDescription.StrokeDescription(
                android.graphics.Path().apply { moveTo(x, y) }, 0, heldMs.coerceIn(40, 1000))
            val ok = dispatchGesture(android.accessibilityservice.GestureDescription.Builder().addStroke(tap).build(), object : GestureResultCallback() {
                override fun onCompleted(d: android.accessibilityservice.GestureDescription?) { if (tapCameBack && left > 0 && tappingThrough) v.postDelayed({ attempt(left - 1) }, 60) else done() }
                override fun onCancelled(d: android.accessibilityservice.GestureDescription?) { done() }
            }, null)
            if (!ok) done()
        }
        v.postDelayed({ attempt(5) }, 60)
        v.postDelayed({ done() }, 1500)   /* never left open if no answer comes */
    }
    private fun addEdgeStrip() {
        /* An invisible strip over the right half of the status bar. A swipe down on it opens the
           Quick Panel; the left half stays Android's pull-down (notifications). Accessibility
           services may add TYPE_ACCESSIBILITY_OVERLAY windows without any extra permission. */
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
            val dm = resources.displayMetrics
            val height = (36 * dm.density).toInt()
            val lp = android.view.WindowManager.LayoutParams(
                screenWidth(), height,   /* the whole status bar: left half = notifications, right half = Quick Panel */
                android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                android.graphics.PixelFormat.TRANSLUCENT)
            lp.gravity = android.view.Gravity.TOP or android.view.Gravity.END; lp.x = 0; lp.y = 0
            val v = android.view.View(this)
            var downX = 0f; var downY = -1f; var opened = false; var moved = false
            val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
            v.setOnTouchListener { _, e ->
                if (tappingThrough) { tapCameBack = true; downY = -1f; return@setOnTouchListener true }
                // SystemUI's shade gesture pilfers the pointer ~50 px in (we get ACTION_CANCEL), so
                // decide early: a short downward move, or a cancel after any downward move, opens
                val open = {
                    if (!opened) {
                        opened = true
                        val right = e.rawX > screenWidth() / 2   /* the width now: after a rotation dm still held the old one */
                        emit(this, if (right) "OPEN_PANEL" else "OPEN_SHADE"); Log.i("EinkEvents", "edge strip swipe -> ${if (right) "quick panel" else "notifications"}")
                    }
                }
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; opened = false; moved = false }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        if (kotlin.math.hypot(e.rawX - downX, e.rawY - downY) > slop) moved = true
                        if (downY >= 0 && e.rawY - downY > 12 * dm.density) open()
                    }
                    android.view.MotionEvent.ACTION_CANCEL -> { if (downY >= 0 && e.rawY - downY > 6 * dm.density) open(); downY = -1f }
                    android.view.MotionEvent.ACTION_UP -> {
                        if (downY >= 0 && !opened && !moved) tapThrough(downX, downY, e.eventTime - e.downTime)
                        downY = -1f
                    }
                }
                true
            }
            wm.addView(v, lp); strip = v
            Log.i("EinkEvents", "edge strip added: ${lp.width}x${lp.height} top")
        } catch (e: Exception) { Log.w("EinkEvents", "edge strip failed", e) }
    }

    private fun doScroll(down: Boolean, pkg: String) {
        val c = config(); val pct = c.scope(pkg).scrollPct
        val dm = resources.displayMetrics; val h = dm.heightPixels; val w = dm.widthPixels
        val top = c.scrollHeaderPx.toFloat().coerceAtMost(h / 3f); val bottom = (h - c.scrollFooterPx).toFloat().coerceAtLeast(h * 2 / 3f)
        // Stay out of the system's edge zones. With gesture navigation a swipe that starts within the
        // bottom inset IS the home gesture, and this started 8 px from the edge: every rocker scroll
        // in a browser went to the launcher (Chrome and Brave alike, 2026-09-21). The top edge is
        // the notification shade. 56 dp clears both insets at this density.
        val edge = (56f * dm.density).coerceAtLeast(h * 0.06f)
        // and a swipe up the page starts below the app's own top bar: started 56 dp under the status bar it went down from
        // Brave's address bar, which is Brave's own gesture for the tab switcher (2026-11-04); 14% of the height clears an
        // app bar and a browser's address bar at this density
        val topIn = top + maxOf(edge, h * 0.14f); val bottomIn = bottom - edge
        val usable = bottom - top
        val dist = (usable * pct / 100f).coerceAtMost(bottomIn - topIn).coerceAtLeast(h * 0.2f)
        val x = w * 0.5f
        val (y0, y1) = if (down) bottomIn to (bottomIn - dist) else topIn to (topIn + dist)
        val path = android.graphics.Path().apply { moveTo(x, y0); lineTo(x, y1) }
        // a swipe with a still hold at the end so the app does not fling past the screenful. The hold is the same finger
        // going on (continueStroke, a second gesture once the first is done): built as a second stroke it was a new finger
        // put down where the swipe ended, near the top of the page, so every press ended with a tap there and in Brave
        // opened the address bar with the keyboard instead of scrolling (2026-11-04: "buttons mapped to scroll,
        // yet they don't scroll")
        val swipe = android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 160, true)
        val hold = swipe.continueStroke(android.graphics.Path().apply { moveTo(x, y1); lineTo(x, y1 + 0.5f) }, 0, 120, false)
        val g = android.accessibilityservice.GestureDescription.Builder().addStroke(swipe).build()
        emit(this, "SCROLL_GESTURE")   /* the bridge freezes the panel through the app's scroll and paints the finished page once */
        val ok = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(d: android.accessibilityservice.GestureDescription?) { dispatchGesture(android.accessibilityservice.GestureDescription.Builder().addStroke(hold).build(), null, null) }
        }, null)
        emit(this, "SCROLL ${if (down) "down" else "up"} ${dist.toInt()}px ${if (ok) "sent" else "REFUSED"}")
    }

    private var scrollButtons: android.view.View? = null
    private var tapZones: android.view.View? = null
    /** EinkBro-style tap zones: a tap on the left edge pages up, on the right edge pages down; the middle stays the app's. */
    private fun refreshTapZones() {
        val want = try { config().tapZones } catch (_: Exception) { false }
        val wm = getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
        if (!want) { tapZones?.let { try { wm.removeView(it) } catch (_: Exception) {} }; tapZones = null; return }
        if (tapZones != null) return
        try {
            val dm = resources.displayMetrics
            val zoneW = (dm.widthPixels * 0.12f).toInt(); val zoneH = (dm.heightPixels * 0.6f).toInt()
            val row = android.widget.FrameLayout(this)
            fun zone(left: Boolean) = android.view.View(this).apply {
                layoutParams = android.widget.FrameLayout.LayoutParams(zoneW, zoneH, (if (left) android.view.Gravity.START else android.view.Gravity.END) or android.view.Gravity.CENTER_VERTICAL)
                setOnClickListener { doScroll(!left, "*") }
            }
            row.addView(zone(true)); row.addView(zone(false))
            val lp = android.view.WindowManager.LayoutParams(dm.widthPixels, zoneH,
                android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, android.graphics.PixelFormat.TRANSLUCENT)
            lp.gravity = android.view.Gravity.CENTER_VERTICAL
            // only the two edge views take touches; the frame between them must not: make the window two views wide by using a transparent frame that passes touches through
            row.setOnTouchListener { _, _ -> false }
            wm.addView(row, lp); tapZones = row
        } catch (e: Exception) { Log.w("EinkEvents", "tap zones failed", e) }
    }
    /** Onscreen scroll arrows (Reading and scrolling > Onscreen scrolling buttons). */
    fun refreshScrollButtons() {
        val want = try { config().scrollButtons } catch (_: Exception) { false }
        val wm = getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
        if (!want) { scrollButtons?.let { try { wm.removeView(it) } catch (_: Exception) {} }; scrollButtons = null; return }
        if (scrollButtons != null) return
        try {
            val dm = resources.displayMetrics
            val col = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
            fun arrow(text: String, down: Boolean) = android.widget.Button(this).apply {
                this.text = text; textSize = 22f; setTextColor(Ink.fg(this@EinkEventService)); setBackgroundColor(Ink.bg(this@EinkEventService))
                background = android.graphics.drawable.GradientDrawable().apply { setColor(Ink.bg(this@EinkEventService)); setStroke((2 * dm.density).toInt(), Ink.fg(this@EinkEventService)); cornerRadius = 8 * dm.density }
                layoutParams = android.widget.LinearLayout.LayoutParams((56 * dm.density).toInt(), (56 * dm.density).toInt()).apply { topMargin = (8 * dm.density).toInt() }
                setOnClickListener { doScroll(down, "*") }
            }
            col.addView(arrow("\u25B2", false)); col.addView(arrow("\u25BC", true))
            val lp = android.view.WindowManager.LayoutParams(
                android.view.WindowManager.LayoutParams.WRAP_CONTENT, android.view.WindowManager.LayoutParams.WRAP_CONTENT,
                android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, android.graphics.PixelFormat.TRANSLUCENT)
            lp.gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL; lp.x = (8 * dm.density).toInt()
            wm.addView(col, lp); scrollButtons = col
        } catch (e: Exception) { Log.w("EinkEvents", "scroll buttons failed", e) }
    }
    // lazy: a service has no Context in its constructor, so this must not be a field initialiser
    private val cfgObserver by lazy { object : android.os.FileObserver(Store.dir(this).path, CLOSE_WRITE or MOVED_TO) {
        /* not once the service is gone: release() has dropped the overlays, and this would put them back with no owner */
        override fun onEvent(event: Int, path: String?) { if (path == "epd.conf") android.os.Handler(mainLooper).post { if (instance === this@EinkEventService) { refreshScrollButtons(); refreshTapZones() } } }
    } }

    /* light_cover (the Palma, 2026-11-20): the board has no hall switch (magnet test: 0 interrupts), so the cover is
       read from the proximity sensor (its wake-up instance, which keeps reporting during suspend: that is the opening)
       and the light sensor: near and dark = covered. Only a change is reported (COVER_SENSE covered=0|1); the bridge
       decides (held 2 s with no touch or key, the opening armed only by a sleep the cover caused). The sensor service
       must admit this package: the bridge's locked-rotation allow-list is com.bookedos.epdsettings on the Palma. */
    private val palma: Boolean by lazy { try { File("/system/etc/epdbridge.device").readText().trim() == "palma1" } catch (_: Exception) { false } }
    /* Design review 2026-11-20: each registration starts with both readings unknown (a retained bright or dark value
       suppressed or made closes), and light can only confirm "darker than open", never demand an absolute level: the
       front light shines under a closed folio, so 5 lux was never reached once the light sensor reported (17 lux open).
       covered = near, and, when light has reported in this registration, light at most half the last open reading or
       at most 5 lux. Every raw reading goes to the feed as COVER_RAW (a change of proximity, or light moving by a
       quarter) so a close made at any time can be read afterwards. */
    /* Dark rooms (review draft, option 1, agreed 2026-11-20): proximity alone decides when light cannot (a dark room, or
       the light sensor silent, as it was all of the first day's tests), and the bridge then holds the close 4 s so a
       hand resting near the top can move away; a fresh paired light drop (open at least 10 lux within the 10 s before
       near, then at most half of it while near) marks the close fast=1 and the bridge holds 2 s. A close needs a far
       reading earlier in the same registration (a renew under a closed folio is not a close). */
    private var coverNear: Boolean? = null; private var coverLux = -1f; private var coverLuxAt = 0L; private var coverOpenLux = -1f; private var coverOpenAt = 0L
    private var coverSawFar = false; private var coverNearAt = 0L; private var coverSent = ""
    private var rawLux = -1f
    private val coverListener = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(e: android.hardware.SensorEvent) {
            val now = android.os.SystemClock.elapsedRealtime()
            when (e.sensor.type) {
                android.hardware.Sensor.TYPE_PROXIMITY -> {
                    val near = e.values[0] < e.sensor.maximumRange
                    if (near != coverNear) { emit(this@EinkEventService, "COVER_RAW prox=${e.values[0]} near=${if (near) 1 else 0}"); if (near) coverNearAt = now }
                    if (!near) coverSawFar = true
                    coverNear = near
                }
                android.hardware.Sensor.TYPE_LIGHT -> {
                    val lx = e.values[0]
                    if (rawLux < 0f || kotlin.math.abs(lx - rawLux) > maxOf(1f, rawLux / 4f)) { rawLux = lx; emit(this@EinkEventService, "COVER_RAW lux=$lx") }
                    coverLux = lx; coverLuxAt = now
                    if (coverNear == false) { coverOpenLux = lx; coverOpenAt = now }   /* the open level: light while nothing is near */
                }
                else -> return
            }
            val near = coverNear ?: return
            /* Near with no far seen since this registration is unknown, not open (review 2026-11-21, finding 4): a renewal
               under a closed folio used to send covered=0, which the daemon took for an opening and woke the screen. */
            if (near && !coverSawFar) return
            val covered = near && coverSawFar
            val fast = covered && coverOpenLux >= COVER_BRIGHT_LUX && coverNearAt - coverOpenAt in 0..10_000L && coverLuxAt >= coverNearAt && coverLux <= coverOpenLux / 2f
            val key = "${if (covered) 1 else 0}${if (fast) 1 else 0}"
            if (key != coverSent) { coverSent = key; coverHold(); emit(this@EinkEventService, "COVER_SENSE covered=${if (covered) 1 else 0} fast=${if (fast) 1 else 0} near=${if (near) 1 else 0} lux=$coverLux open=$coverOpenLux") }
        }
        override fun onAccuracyChanged(s: android.hardware.Sensor, a: Int) {}
    }
    /* The CPU held 2 s across a cover change (review 2026-11-21, finding 3): a wake-up sensor event keeps the chip awake
       only for its own delivery, so an opening written here could wait in the file, the chip asleep again, until the
       next wake; the daemon takes its own wake lock once it has read the line. */
    private val coverLock by lazy {
        (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "bookedos:cover").apply { setReferenceCounted(false) }
    }
    private fun coverHold() { try { coverLock.acquire(2_000L) } catch (e: Exception) { Log.w("EinkEvents", "cover wake lock", e) } }
    private fun coverStart() {
        if (!palma) return
        val sm = getSystemService(Context.SENSOR_SERVICE) as android.hardware.SensorManager
        val prox = sm.getDefaultSensor(android.hardware.Sensor.TYPE_PROXIMITY, true) ?: sm.getDefaultSensor(android.hardware.Sensor.TYPE_PROXIMITY)
        val light = sm.getDefaultSensor(android.hardware.Sensor.TYPE_LIGHT)
        coverSent = ""; coverNear = null; coverLux = -1f; coverLuxAt = 0L; rawLux = -1f; coverSawFar = false   /* each registration starts unknown */
        val okP = prox != null && sm.registerListener(coverListener, prox, android.hardware.SensorManager.SENSOR_DELAY_NORMAL)
        val okL = light != null && sm.registerListener(coverListener, light, android.hardware.SensorManager.SENSOR_DELAY_NORMAL)
        Log.i("EinkEvents", "light cover: proximity ${prox?.name} wakeup=${prox?.isWakeUpSensor} ok=$okP, light ${light?.name} ok=$okL")
    }
    private fun coverAsleep(armed: Boolean) {
        if (!palma) return
        if ((getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive) { Log.i("EinkEvents", "light cover: asleep word ignored, the screen is on"); return }
        val sm = getSystemService(Context.SENSOR_SERVICE) as android.hardware.SensorManager
        if (!armed) { coverStop(); Log.i("EinkEvents", "light cover: asleep, not armed: no sensors"); return }
        sm.getDefaultSensor(android.hardware.Sensor.TYPE_LIGHT)?.let { sm.unregisterListener(coverListener, it) }
        val prox = sm.getDefaultSensor(android.hardware.Sensor.TYPE_PROXIMITY, true)
        /* batched only when the HAL has a FIFO for it, and with no gap: a second listener registers batched first, then the
           unbatched one lets go (a listener already on a sensor cannot change its rate: registerListener returns false) */
        val ok = prox != null && prox.fifoMaxEventCount > 0 && sm.registerListener(coverBatchListener, prox, android.hardware.SensorManager.SENSOR_DELAY_NORMAL, COVER_BATCH_US)
        if (ok) sm.unregisterListener(coverListener, prox)
        Log.i("EinkEvents", "light cover: asleep, armed: proximity only, batched=$ok")
    }
    private val coverBatchListener = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(e: android.hardware.SensorEvent) = coverListener.onSensorChanged(e)
        override fun onAccuracyChanged(s: android.hardware.Sensor, a: Int) {}
    }
    private fun coverStop() { try { val sm = getSystemService(Context.SENSOR_SERVICE) as android.hardware.SensorManager; sm.unregisterListener(coverListener); sm.unregisterListener(coverBatchListener) } catch (_: Exception) {} }

    private var stockWatch: android.content.BroadcastReceiver? = null
    override fun onServiceConnected() {
        Thread { StockClassList.write(applicationContext) }.start()   // the stock refresh profile's app classes, every boot
        if (stockWatch == null) stockWatch = try { StockClassList.watch(this) } catch (_: Exception) { null }
        main.postDelayed(animBoxLater, 1500)   /* setup's welcome page may already be up (first boot) */
        // the switcher's actions row is found by its view id (the Close all pill): ids are reported only when asked
        // window-list changes too, for the notification shade on Android 17 QPR2 (see shadeCheck)
        try { serviceInfo = serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            eventTypes = eventTypes or AccessibilityEvent.TYPE_WINDOWS_CHANGED
        } } catch (_: Exception) {}
        super.onServiceConnected()
        if (instance === this) { release(); nightTold = -1; lastRotation = -1 }   /* connected again: see release; told again as at a start */
        instance = this
        addEdgeStrip()
        refreshScrollButtons(); refreshTapZones()
        IconTheme.start(this)   /* the theme the icon was drawn in; nothing is changed at a start */
        try { cfgObserver.startWatching() } catch (_: Exception) {}
        registerReceiver(screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT); addAction(Intent.ACTION_SHUTDOWN); addAction(Intent.ACTION_REBOOT)
            addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED)
        })
        /* The feed is no longer emptied here (2026-10-09): the bridge skips whatever is written right after a cut, and
           these are the lines it most needs at boot. The heartbeat keeps it small instead (trimEventFeed). */
        emit(this, "SERVICE_UP keyguard=${keyguardUp()}")
        tellNight(resources.configuration)   /* the bridge's only source for it at boot */
        try { (getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager).registerDisplayListener(displayListener, android.os.Handler(mainLooper)) } catch (_: Exception) {}
        lastOrientation = resources.configuration.orientation
        reportRotation()
        coverStart()
        try { contentResolver.registerContentObserver(android.provider.Settings.System.getUriFor(android.provider.Settings.System.ACCELEROMETER_ROTATION), false, autoRotateObserver) } catch (_: Exception) {}
        /* The bridge only learns the front app from window events, and the event for a window that was already
           up when this service (re)started is gone: a restart left the bridge believing the launcher was in front
           while the settings page was (2026-09-17). Report what is in front right now. */
        try {
            rootInActiveWindow?.packageName?.toString()?.let { pkg ->
                /* Never report OURSELVES. This service owns several overlay windows (the wallpaper,
                   the scroll buttons, the tap zones, the edge strip) and during startup
                   rootInActiveWindow can resolve to one of them rather than to the app the person
                   is actually using. The bridge believed it, and from then on treated this package
                   as the front app: it stopped honouring the notes app's writing rectangle, so the
                   pen left no ink until it was lifted, and it detached from that app's update ring.
                   If what is in front looks like us, say nothing and let the bridge poll. */
                if (pkg != packageName) {
                    lastWindow = "$pkg/"
                    if (pkg != "com.android.systemui") appWindow = pkg to "android.view.View"
                    emit(this, "WINDOW $pkg android.view.View keyguard=${keyguardUp()}")
                }
            }
        } catch (_: Exception) {}
        heartbeat.post(beat)
    }

    /* A line every 45 s so the bridge knows this service is alive. Without it the bridge cannot tell
     * an idle reader from a dead service and falls back to polling system_server, and that poll is
     * what stalled unlocks and PIN dots (2026-09-17).
     * It also keeps the feed small (2026-10-09): past EVENTS_LIMIT, and only after 10 s with nothing
     * written (the bridge has read it all, and a quiet reader is unlikely to write in the next instant),
     * the file is emptied and this line waits a second, so it is not itself the line written in the
     * moment before the bridge looks at the empty file (trimEventFeed). */
    private val heartbeat = android.os.Handler(android.os.Looper.getMainLooper())
    private val beat = object : Runnable { override fun run() {
        val cut = try { trimEventFeed(eventsFile(this@EinkEventService), EVENTS_LIMIT, android.os.SystemClock.uptimeMillis() - lastEmitAt, 10_000) } catch (_: Exception) { false }
        if (cut) { heartbeat.postDelayed(this, 1_000); return }
        emit(this@EinkEventService, "HEARTBEAT"); heartbeat.postDelayed(this, 45_000)
    } }

    // ---------------------------------------------------------------- Close all, in the app switcher

    /*
     * A "Close all" pill in the app switcher (2026-10-08, asked: "add feature in app switcher to have close all as a pull
     * button below the apps"; then "put the close all button to the right of the screenshot button ... match the font
     * and size of close all to screenshot button"). The launcher's own Clear all sits past the last card, out of sight
     * until the cards are scrolled to their end. Since 2026-10-16 ("get rid of screenshot as an option and center close
     * all") the pill sits OVER the Screenshot button, its size, which the launcher centres: the button is neither seen nor
     * touched, and Close all is centred. Its type is the launcher's button (sans-serif at weight 600, 14 sp), its look the
     * pill's edge on the paper colour. It shows at the first sight of the button (looked at every 60 ms after the switcher
     * comes, then every 0.7 s while it shows), so it lands in the switcher's own panel update, and goes when the button
     * does or another app comes in front. A tap asks the bridge to go home and then
     * remove every task but the home screen's (as a swipe away removes one) and to go home.
     */
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private var closeAll: android.view.View? = null
    private var closeAllAt: android.graphics.Rect? = null
    /** The button was seen at the last look: shown only when seen twice running, so a switcher fading away gets none. */
    private var anchorSeen = false
    /**
     * When it was tapped (uptime ms, 0 none): not shown again until the switcher has gone, as the bridge closes the apps
     * and goes home; 15 s at most, in case the way home sends no event.
     */
    private var closeAllTappedAt = 0L
    private val closeAllTapped get() = closeAllTappedAt != 0L && android.os.SystemClock.uptimeMillis() - closeAllTappedAt < 15_000
    /**
     * The home screen's package. Asked again until the user is unlocked: before that Android's home is Settings' stand-in
     * (FallbackHome), and the answer kept from then left the pill off after every restart (2026-10-08).
     */
    private var homeKnown: String? = null
    private val homePkg: String get() = homeKnown ?: run {
        val p = try { packageManager.resolveActivity(android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME), 0)?.activityInfo?.packageName } catch (_: Exception) { null }
        val unlocked = try { getSystemService(android.os.UserManager::class.java)?.isUserUnlocked == true } catch (_: Exception) { false }
        if (p != null && p != "android" && unlocked) homeKnown = p
        p ?: "com.android.launcher3"
    }

    /**
     * The switcher's Screenshot button on screen, or null. The button only: the actions row's own container stays
     * visible on the home screen (only the buttons inside it are hidden there), and taking it for the switcher kept the
     * pill on the home screen after a tap (2026-10-08).
     */
    private fun overviewAnchor(): android.graphics.Rect? = try {
        val root = rootInActiveWindow
        if (root == null || root.packageName?.toString() != homePkg) null
        else root.findAccessibilityNodeInfosByViewId("$homePkg:id/action_screenshot")
            .firstOrNull { it.isVisibleToUser }?.let { n -> android.graphics.Rect().also { n.getBoundsInScreen(it) } }?.takeIf { !it.isEmpty }
    } catch (_: Exception) { null }

    /** Looks left before the pill is shown: the switcher's actions row can take a moment to be laid out. */
    private var overviewTries = 0
    private val overviewCheck = object : Runnable {
        override fun run() {
            val anchor = overviewAnchor()
            if (anchor == null) {
                anchorSeen = false; closeAllTappedAt = 0L
                if (closeAll == null && overviewTries-- > 0) main.postDelayed(this, 60) else hideCloseAll()
                return
            }
            when {
                closeAllTapped -> {}                       // the switcher still up after a tap: watched until it goes
                closeAll != null -> placeCloseAll(anchor)
                // shown at the first sight of the button, so it lands in the same panel update as the switcher (2026-10-16:
                // a second later it was a second update, and the Screenshot button showed alone until then)
                else -> showCloseAll(anchor)
            }
            main.postDelayed(this, 700)
        }
    }

    private fun closeAllParams(anchor: android.graphics.Rect): android.view.WindowManager.LayoutParams {
        val lp = android.view.WindowManager.LayoutParams(
            anchor.width(), anchor.height(),
            android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT)
        lp.fitInsetsTypes = 0   // placed in screen pixels, as the button's bounds are
        lp.gravity = android.view.Gravity.TOP or android.view.Gravity.LEFT
        // over the Screenshot button itself (2026-10-16: "get rid of screenshot as an option and center close all"):
        // the launcher centres that button, so the pill is centred, and the button under it is neither seen nor touched
        lp.x = anchor.left
        lp.y = anchor.top
        return lp
    }

    private fun showCloseAll(anchor: android.graphics.Rect) {
        if (closeAll != null) return
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
            val d = resources.displayMetrics.density
            val ink = Ink.fg(this); val paper = Ink.bg(this)
            val pill = android.widget.TextView(this).apply {
                text = "Close all"; textSize = 14f; setTextColor(ink)
                typeface = android.graphics.Typeface.create(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL), 600, false)
                includeFontPadding = false; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = android.view.Gravity.CENTER; setPadding((16 * d).toInt(), (4 * d).toInt(), (16 * d).toInt(), (4 * d).toInt())
                background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = 28 * d; setStroke((2 * d).toInt(), ink); setColor(paper) }
                contentDescription = "Close all apps"
                setOnClickListener { hideCloseAll(); closeAllTappedAt = android.os.SystemClock.uptimeMillis(); emit(this@EinkEventService, "CLOSE_ALL") }
            }
            wm.addView(pill, closeAllParams(anchor)); closeAll = pill; closeAllAt = android.graphics.Rect(anchor)
        } catch (e: Exception) { Log.w("EinkEvents", "close all pill failed", e) }
    }

    /** The button moved or changed size (a turn of the screen): the pill follows. */
    private fun placeCloseAll(anchor: android.graphics.Rect) {
        val v = closeAll ?: return
        if (anchor == closeAllAt) return
        try { (getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager).updateViewLayout(v, closeAllParams(anchor)); closeAllAt = android.graphics.Rect(anchor) } catch (_: Exception) {}
    }

    private fun hideCloseAll() {
        main.removeCallbacks(overviewCheck)
        val v = closeAll ?: return
        closeAll = null; closeAllAt = null
        try { (getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager).removeView(v) } catch (_: Exception) {}
    }

    /*
     * The notification shade on Android 17 QPR2 (2026-11-13: the notification bar's refreshes did not carry over):
     * June's shade sent a window-state event when it opened and the app under it sent one when it closed; QPR2's sends
     * neither, so the bridge never learned the shade had gone (the stock pull-down stayed unblocked, and the screen the
     * shade uncovered got no clean of its own). The window list still shows it: a SystemUI window of the system type
     * covering half the screen or more, outside the keyguard. Its coming and going are told to the bridge as June's were:
     * "WINDOW com.android.systemui NotificationShade", then the app under it again. Where the shade does send its own
     * events, lastWindow keeps the two from being told twice.
     */
    private var shadeUp = false
    private var appWindow: Pair<String, String>? = null
    private fun shadeCheck() {
        val up = keyguardUp() == 0 && try {
            val h = try { (getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager).currentWindowMetrics.bounds.height() } catch (_: Exception) { resources.displayMetrics.heightPixels }
            val r = android.graphics.Rect()
            windows.any { w -> w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM && run { w.getBoundsInScreen(r); r.height() * 2 >= h } &&
                (w.root?.let { n -> (n.packageName?.toString() == "com.android.systemui").also { n.recycle() } } ?: false) }
        } catch (_: Exception) { shadeUp }
        if (up == shadeUp) return
        shadeUp = up
        if (up) {
            val key = "com.android.systemui/NotificationShade"
            if (lastWindow.startsWith("com.android.systemui/")) return
            lastWindow = key; emit(this, "WINDOW com.android.systemui NotificationShade keyguard=0")
        } else {
            val (p, c) = appWindow ?: return
            if (!lastWindow.startsWith("com.android.systemui/")) return   /* another app came up meanwhile and was told */
            lastWindow = "$p/$c"; emit(this, "WINDOW $p $c keyguard=${keyguardUp()}")
        }
    }

    /* Setup's time zone (2026-11-21, the owner: "have it detect which time zone they're in", "time zones need type of
       search"). Since 2026-12-28 ("auto suggest time zones correctly. it's still defaulting to New York"): once Wi-Fi is on
       in setup, bookedos.dev/api/tz is asked for the zone of this connection, until it answers once; nothing is guessed from the
       language any more. Nothing known: no suggestion, and UTC in place of the vendor's China default. A fresh device's
       clock is wrong until the network sets it, and until then a secure connection can be refused: so it asks again
       every few seconds. Lineage's own time zone dialog is replaced by TimeZoneActivity (search, the suggestion first). */
    @Volatile private var tzDetecting = false; private var tzTries = 0
    private val tzAgain = Runnable { tzDetect() }
    private var setupSeenOver = false
    /** [setupDone], asked of Android only until it says yes: setup never comes back without a factory reset. */
    private fun setupOver(): Boolean { if (!setupSeenOver) setupSeenOver = setupDone(); return setupSeenOver }
    private fun setupDone() = android.provider.Settings.Secure.getInt(contentResolver, "user_setup_complete", 0) == 1
    private fun tzFromServer(): String? = try {
        val c = java.net.URL("https://bookedos.dev/api/tz").openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 4000; c.readTimeout = 4000; c.useCaches = false; c.instanceFollowRedirects = false
        c.setRequestProperty("User-Agent", "BookedOS")   /* the default one names the model and the build */
        val body = try { if (c.responseCode == 200) c.inputStream.bufferedReader().use { r -> val b = CharArray(256); val n = r.read(b); if (n > 0) String(b, 0, n) else "" } else "" } finally { c.disconnect() }
        /* the list holds Android's canonical names (Asia/Calcutta for Asia/Kolkata) */
        org.json.JSONObject(body).optString("timezone").takeIf { it.isNotEmpty() && java.util.TimeZone.getAvailableIDs().contains(it) }
            ?.let { android.icu.util.TimeZone.getCanonicalID(it) ?: it }
    } catch (e: Exception) { Log.i("EinkEvents", "time zone: lookup failed: ${e.javaClass.simpleName}"); null }
    /** Setup shows a window: look the zone up (again), for up to two minutes from here. */
    private fun tzStart(onZonePage: Boolean) {
        if (tzPicked || tzSuggested != null) return
        if (onZonePage && java.util.TimeZone.getDefault().id == VENDOR_TZ) emit(this, "TZ_SET Etc/UTC")
        tzTries = 40; tzDetect()
    }
    private fun tzDetect() {
        main.removeCallbacks(tzAgain)
        if (tzDetecting || tzPicked || tzSuggested != null || tzTries <= 0 || setupDone()) return
        tzTries--
        if (getSystemService(android.net.ConnectivityManager::class.java)?.activeNetwork == null) { main.postDelayed(tzAgain, 3000); return }
        tzDetecting = true
        Thread {
            val zone = tzFromServer()
            main.post {
                tzDetecting = false
                if (zone == null) { main.postDelayed(tzAgain, 3000); return@post }
                Log.i("EinkEvents", "time zone: the network's is $zone, was ${java.util.TimeZone.getDefault().id}")
                tzSuggested = zone
                if (!tzPicked && !setupDone() && zone != java.util.TimeZone.getDefault().id) emit(this, "TZ_SET $zone")
                tzArrived?.invoke()
            }
        }.start()
    }
    /* Setup's welcome page roll (2026-11-21, the Palma's device/palma/welcome): while the page is up (its accessibility
       button is on screen) the daemon is told the animation's box, setup's content area in screen pixels, so it drives that
       box per frame in DU; "off" when anything else comes in front. */
    private var animBoxSent = ""; private var animBoxPkg = ""; private var suwCls = "$SUW.WelcomeActivity"
    private val animBoxLater = Runnable { animBoxCheck(rootInActiveWindow?.packageName?.toString() ?: animBoxPkg) }
    /* Setup's page is the top app window, with no shade or lock screen over it. On the first boot of test system 15
       (2026-11-21) the welcome window had no input focus until a sleep and wake, so the active window, and the package of
       the events, was not setup's while its page was in front; the box went off 3 s after boot and the roll was drawn
       with full cleans. The window list does not depend on focus. */
    private fun suwInFront(): Boolean = try {
        !shadeUp && keyguardUp() == 0 && windows.filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
            .maxByOrNull { it.layer }?.root?.let { n -> (n.packageName?.toString() == SUW).also { n.recycle() } } == true
    } catch (_: Exception) { false }
    /* The daemon's view of the front window, the lock screen and the welcome page's box, sent again on its request
       (2026-11-21, review of the first-boot fixes): the feed is a log the daemon starts reading at its end, and
       its own guesses (the boot release, a display off) set the lock screen; one request answered with the current state
       replaces lines it never read and guesses that went stale. */
    private fun syncState() {
        val i = lastWindow.indexOf('/')
        if (i > 0) emit(this, "WINDOW ${lastWindow.substring(0, i)} ${lastWindow.substring(i + 1)} keyguard=${keyguardUp()}")
        animBoxCheck(rootInActiveWindow?.packageName?.toString() ?: animBoxPkg)
        if (animBoxSent.isNotEmpty() && animBoxSent != "off") emit(this, "ANIM_BOX $animBoxSent")
        Log.i("EinkEvents", "state sent to the daemon on its request: window ${lastWindow.ifEmpty { "none" }}, box ${animBoxSent.ifEmpty { "none" }}")
    }
    private var behindSetup: Pair<String, String>? = null
    private fun topAppPkg(): String? = try {
        windows.filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
            .maxByOrNull { it.layer }?.root?.let { n -> n.packageName?.toString().also { n.recycle() } }
    } catch (_: Exception) { null }
    private fun eventBehindSetup(windowId: Int): Boolean = try {
        suwInFront() && windows.firstOrNull { it.id == windowId }.let { w ->
            w == null || w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
    } catch (_: Exception) { false }
    private val installCode by lazy { InstallCode(this) }
    private fun animBoxCheck(pkg: String) {
        var box = "off"
        var codeSlot: android.graphics.Rect? = null
        if (pkg == SUW || suwInFront()) try {
            /* every window of setup's, not only the active one (its root can lag behind a page change) */
            val roots = (windows.mapNotNull { it.root } + listOfNotNull(rootInActiveWindow)).filter { it.packageName?.toString() == SUW }
            val btn = roots.firstNotNullOfOrNull { r0 -> r0.refresh(); r0.findAccessibilityNodeInfosByViewId("$SUW:id/launch_accessibility").firstOrNull() }
            if (btn != null) {
                /* the box: the page's frame round the animation (marked important in the overlay's layout, so it is the
                   button's first ancestor in this tree taller than half the screen); setup's content area */
                val r = android.graphics.Rect(); var n = btn.parent
                while (n != null) { n.getBoundsInScreen(r); if (r.height() > resources.displayMetrics.heightPixels / 2) break; n = n.parent }
                if (n != null && r.width() > 0) {
                    box = "${r.left} ${r.top} ${r.right} ${r.bottom}"
                    /* the installer's check code goes in the page's free space (InstallCode) */
                    fun bounds(list: (android.view.accessibility.AccessibilityNodeInfo) -> List<android.view.accessibility.AccessibilityNodeInfo>) =
                        roots.firstNotNullOfOrNull { list(it).firstOrNull() }?.let { x -> android.graphics.Rect().also(x::getBoundsInScreen) }
                    codeSlot = InstallCode.slot(r, bounds { it.findAccessibilityNodeInfosByText("Community Driven") }?.bottom,
                        bounds { it.findAccessibilityNodeInfosByViewId("$SUW:id/welcome_title") }?.top)
                }
            }
        } catch (e: Exception) { Log.w("EinkEvents", "anim box check", e) }
        if (codeSlot != null || animBoxSent.isNotEmpty()) installCode.place(codeSlot)
        /* setup on top but the daemon last told of another app: on test system 16's first boot the theme pass recreated
           the launcher behind setup, its event was reported as the foreground and the daemon (which drives the box only
           for setup) drew the roll with full cleans. Setup is told again; this check runs 0.4 and 1.2 s after each event. */
        behindSetup?.let { (bp, bc) ->   /* a held event's app came to the front after all: report it now */
            if (box == "off" && topAppPkg() == bp) {
                behindSetup = null
                if (!lastWindow.startsWith("$bp/")) { lastWindow = "$bp/$bc"; appWindow = bp to bc; emit(this, "WINDOW $bp $bc keyguard=${keyguardUp()}"); Log.i("EinkEvents", "$bp is in front after all: reported") }
            }
        }
        /* setup is over and something else is in front: whatever is still held never came (a keyboard or a dialog that
           closed at once is held too), and holding it kept this check running at every window change (2026-12-28) */
        if (behindSetup != null && setupOver() && topAppPkg().let { it != null && it != SUW }) behindSetup = null
        if (box != "off" && !lastWindow.startsWith("$SUW/")) {
            Log.i("EinkEvents", "setup is in front again (was ${lastWindow.substringBefore('/')})")
            lastWindow = "$SUW/$suwCls"; appWindow = SUW to suwCls
            emit(this, "WINDOW $SUW $suwCls keyguard=0")
            if (box == animBoxSent) emit(this, "ANIM_BOX $box")   /* the box again with it: the first one can have gone unread */
        }
        if (box != animBoxSent && !(box == "off" && animBoxSent == "")) {
            animBoxSent = box; emit(this, "ANIM_BOX $box"); Log.i("EinkEvents", "welcome animation box: $box")
            /* off while setup may still be in front (its page reloading its resources when the theme pass reorders the
               palette, test system 20): look again, since nothing else may come to say the page is back */
            if (box == "off") { main.postDelayed(animBoxLater, 1500); main.postDelayed(animBoxLater, 4000) }
        }
    }

    /** LineageOS setup's own words for "Time zone" (its dialog title and its page row), in the language in use. */
    private fun suwTimeZoneTitle(): String? = try { val r = packageManager.getResourcesForApplication(SUW); r.getString(r.getIdentifier("setup_time_zone", "string", SUW)) } catch (_: Exception) { null }
    /** What setup shows now: 2 its time zone dialog (title in alertTitle, the androidx one in setup's own id space), 1 its date and time page (the row), 0 else.
        Its windows report a framework class (android.view.View, the androidx dialog), so the screen's words decide. */
    private fun suwTimeZoneState(): Int {
        val title = suwTimeZoneTitle() ?: return 0
        val root = rootInActiveWindow ?: return 0
        return try {
            if (listOf("android:id/alertTitle", "$SUW:id/alertTitle").any { id -> root.findAccessibilityNodeInfosByViewId(id).any { it.text?.toString() == title } }) 2
            else if (root.findAccessibilityNodeInfosByText(title).any { it.text?.toString() == title }) 1 else 0
        } catch (_: Exception) { 0 }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            shadeCheck()
            /* setup's first page can come up before this service is bound, and no window event follows while it sits
               there: a windows change (its own drawing, the bars) looks again (2026-11-21, first boot of test system 14) */
            if (setupOver() && behindSetup == null) return   /* no welcome page any more, and no app's event held behind setup: this ran at every window change for the life of the device (2026-12-28) */
            if (event.packageName?.toString() == SUW || animBoxSent.isEmpty() || animBoxSent == "off") { main.removeCallbacks(animBoxLater); main.postDelayed(animBoxLater, 400) }
            return
        }
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        val cls = event.className?.toString() ?: ""
        if (pkg == SUW && cls.startsWith(SUW)) suwCls = cls
        /* An app behind setup: the theme pass force-stops the launcher after the first boot and it starts again behind the
           welcome page; its window event was reported as the front app, the roll stopped for 0.4 s and the daemon's
           switch clean flashed the whole screen (test system 19, 2026-11-21). An event whose window is not on screen, or
           is an app window under setup's, while setup is the top app, is held; the box check reports it if that app does
           come to the front (its window can show up in the list after its event). */
        if (pkg != SUW && pkg != "com.android.systemui" && pkg != packageName && eventBehindSetup(event.windowId)) {
            behindSetup = pkg to cls; Log.i("EinkEvents", "window event from $pkg behind setup: not reported")
            main.removeCallbacks(animBoxLater); main.postDelayed(animBoxLater, 400); main.postDelayed(animBoxLater, 1200)
            return
        }
        animBoxCheck(pkg)
        if (pkg == SUW || animBoxSent.isNotEmpty() && animBoxSent != "off") {   /* the new window's views come a moment after its event */
            main.removeCallbacks(animBoxLater); animBoxPkg = pkg
            main.postDelayed(animBoxLater, 400); main.postDelayed(animBoxLater, 1200)
        }
        if (pkg == SUW && !setupDone()) {
            val zonePage = suwTimeZoneState()
            when (zonePage) {
                2 -> {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    main.postDelayed({ startActivity(Intent(this, TimeZoneActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }, 150)
                    return
                }
                else -> tzStart(zonePage == 1)
            }
        }
        // the switcher: looked at a moment later, once its actions row is laid out; another app: the pill goes
        if (pkg == homePkg) { main.removeCallbacks(overviewCheck); overviewTries = 20; anchorSeen = false; main.postDelayed(overviewCheck, 40) }
        /* another app, or one of our own pages (the sleep picture, the Quick Panel, 2026-10-09 audit ES8: the pill stayed over
           them), comes in front: the pill goes. Our overlay windows report a framework class, not a page of ours, and keep it. */
        else if (pkg != "com.android.systemui" && (pkg != packageName || cls.startsWith(packageName))) { hideCloseAll(); closeAllTappedAt = 0L }
        /* This service owns several overlay windows: the live wallpaper, the scroll buttons, the
           tap zones and the edge strip. Adding any of them fires a window-state-changed event
           carrying OUR package, and reporting it told the bridge that this app was in front when
           the person was actually somewhere else. The bridge then stopped honouring the notes
           app's writing rectangle, so the pen left no ink until it lifted, and it detached from
           that app's update ring.
           Our real activities report their own class name; a raw overlay view reports a framework
           one such as android.view.View. So report ourselves only when it is genuinely a screen
           of this app. */
        if (pkg == packageName && !cls.startsWith(packageName)) return
        val key = "$pkg/$cls"
        if (pkg != "com.android.systemui" && !(pkg == packageName && !cls.startsWith(packageName))) appWindow = pkg to cls   /* the app the shade covers */
        if (key == lastWindow) return
        lastWindow = key
        emit(this, "WINDOW $pkg $cls keyguard=${keyguardUp()}")
    }

    override fun onInterrupt() {}

    /**
     * Everything onServiceConnected puts up, taken down: on destroy, and before a second connection of this same object
     * (2026-10-09 audit). onServiceConnected can run again on one object (bound again after an unbind it outlived), and
     * it would then put everything up a second time: the rotation observer registered twice (each AUTO_ROTATE written
     * twice), two heartbeats, a second edge strip with the first never taken down, while the arrows and tap zones, still
     * held as windows that went with the old connection, would not be put back.
     */
    private fun release() {
        hideCloseAll()
        installCode.place(null)
        heartbeat.removeCallbacks(beat)
        try { (getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager).unregisterDisplayListener(displayListener) } catch (_: Exception) {}
        try { contentResolver.unregisterContentObserver(autoRotateObserver) } catch (_: Exception) {}
        try { cfgObserver.stopWatching() } catch (_: Exception) {}
        try { unregisterReceiver(screenReceiver) } catch (_: Exception) {}
        coverStop()
        val wm = getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
        for (v in listOfNotNull(scrollButtons, tapZones, strip)) try { wm.removeView(v) } catch (_: Exception) {}
        scrollButtons = null; tapZones = null; strip = null
    }

    override fun onDestroy() {
        stockWatch?.let { try { unregisterReceiver(it) } catch (_: Exception) {} }; stockWatch = null
        instance = null
        release()
        super.onDestroy()
    }
}
