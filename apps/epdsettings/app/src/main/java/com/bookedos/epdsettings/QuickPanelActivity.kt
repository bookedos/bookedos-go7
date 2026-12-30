// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.epdsettings

import android.app.Activity
import android.app.AlarmManager
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

/**
 * The reader's quick panel: opened by a swipe down on the right half of the status bar (the accessibility service's edge
 * strip). White page, black-outlined tiles, filled black when on. Toggles that need system rights are asked of the bridge
 * through the events file.
 *
 * 2026-10-07 ("the really need to be optimized to look better, and end user needs to be able to edit what shows
 * in there. Presently the tiles are quite massive", and the icons next to the battery shown in it): what it shows and in
 * what order is the person's own ([PanelLayout], Edit in the header); tiles are compact, a grid of four; the status row
 * names the icons the status bar shows beside the battery (the bridge reads them from SystemUI as the panel opens).
 */
class QuickPanelActivity : Activity() {
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private var config = Config()
    private var landscape = false
    private lateinit var body: LinearLayout
    private val repaints = mutableListOf<() -> Unit>()   /* tiles and rows that follow live state, painted again on resume */
    private var statusRow: LinearLayout? = null
    /** The system updater's line (an update is there, waits for a restart, was undone): a row above everything else, only while there is one. */
    private var noticeRow: LinearLayout? = null
    private var noticeText: String? = null
    /** Another app's tile is shown: its state comes with the status row's answer. */
    private var hasAppTiles = false
    private var statusSig: String? = null
    /** The page's two inks: black on white, or white on black in Dark theme ([Ink]). */
    private val ink get() = Ink.fg(this)
    private val paper get() = Ink.bg(this)
    /** When another app's tile was last tapped: if it opens a page of its own, the panel closes (as Android's shade does). */
    private var tileClickAt = 0L
    /** The bridge's answers about the status bar, painted as each lands (it writes the file and renames it into place). */
    private var sbWatch: android.os.FileObserver? = null
    /**
     * The repaints and the status row request that follow a tap by up to 5 s, dropped when the panel goes (2026-10-09
     * audit): posted on the views, they ran on a closed panel, asking every radio's state for nothing and the bridge for
     * a status bar read (three dumpsys) that no panel was there to show.
     */
    private val later = android.os.Handler(android.os.Looper.getMainLooper())

    private fun outline(on: Boolean, radius: Int = 10) = GradientDrawable().apply { cornerRadius = dp(radius).toFloat(); setStroke(dp(2), ink); setColor(if (on) ink else paper) }
    /** A section heading: plain bold words (2026-11-14 redesign: the spaced capitals went). */
    private fun heading(text: String) = TextView(this).apply { this.text = text; textSize = 15f; setTextColor(ink); typeface = Typeface.DEFAULT_BOLD; setPadding(dp(4), dp(12), 0, dp(6)) }

    // ------------------------------------------------------------------ state

    private fun wifiOn() = try { (getSystemService(Context.WIFI_SERVICE) as WifiManager).isWifiEnabled } catch (e: Exception) { false }
    private fun wifiName(): String = try { val wm = getSystemService(Context.WIFI_SERVICE) as WifiManager; @Suppress("DEPRECATION") val s = wm.connectionInfo?.ssid ?: ""; if (s.isBlank() || s == "<unknown ssid>") "On" else s.trim('"') } catch (e: Exception) { "On" }
    private fun btOn() = try { BluetoothAdapter.getDefaultAdapter()?.isEnabled == true } catch (e: Exception) { false }
    private fun airplane() = Settings.Global.getInt(contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1
    private fun darkTheme() = try { (getSystemService(Context.UI_MODE_SERVICE) as android.app.UiModeManager).nightMode == android.app.UiModeManager.MODE_NIGHT_YES } catch (_: Exception) { false }
    private fun dndOn() = try { (getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager).currentInterruptionFilter.let { it != android.app.NotificationManager.INTERRUPTION_FILTER_ALL && it != android.app.NotificationManager.INTERRUPTION_FILTER_UNKNOWN } } catch (_: Exception) { false }
    private fun saverOn() = try { (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isPowerSaveMode } catch (_: Exception) { false }
    private fun locationOn() = try { (getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager).isLocationEnabled } catch (_: Exception) { false }
    private fun battery(): String { val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager; val p = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY); return if (bm.isCharging) "Charging $p%" else "$p%" }
    /**
     * The app in front (not this panel, not the launcher), or null. Once the panel shows, the bridge names the panel
     * itself as the app in front, so the app read when the panel opened stands in for it: without that the E-Ink tile
     * opened the device's settings over every app (2026-11-17: "If you have an app open and select eink, it should
     * take you to the eink settings for the applicable app you have open, or if you are just at device level, it goes to
     * device").
     */
    private fun liveFront(): String? = bridgeState(this)["fg"]?.takeIf { it.isNotBlank() && it != packageName && it != homePackage(this) }
    /** The app every tile acts on: the one the panel opened over (the Refresh row's too), else the app in front (R7.12). */
    private fun front(): String? = openedOver ?: liveFront()
    private fun label(p: String) = try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(p, 0)).toString() } catch (_: Exception) { p }
    /** Whose light the Brightness and Warmth rows change: the app in front's own if it has one, else the device's. */
    private var lightScope = "*"
    /** The app the panel opened over: once the panel shows, the bridge names the panel as the app in front. */
    private var openedOver: String? = null
    /** Holding the E-Ink tile (2026-11-04): the light showing now becomes the app in front's own. */
    private fun holdLight() {
        val app = front() ?: openedOver ?: run { android.widget.Toast.makeText(applicationContext, "Open an app first", android.widget.Toast.LENGTH_SHORT).show(); return }
        save(config.lightSavedFor(app, lightScope)); lightScope = app
        android.widget.Toast.makeText(applicationContext, "Light saved for ${label(app)}", android.widget.Toast.LENGTH_SHORT).show()
    }
    /** Night and Ink boost act on the app in front when it has its own E-Ink settings, else on the device. */
    private fun target(): String = front()?.takeIf { config.scope(it).overridden || config.stockApps.containsKey(it) } ?: "*"   // a stock rule makes it an app of its own too (R8.4)
    /* radios take a moment to report; the status row (Do Not Disturb, Bluetooth, location beside the battery) is read again
       once SystemUI has followed, and painted when the bridge's answer lands (sbWatch) */
    private fun ask(cmd: String) {
        EinkEventService.emit(this, "SET $cmd"); for (d in longArrayOf(900, 2500, 5000)) later.postDelayed({ repaintAll() }, d)
        if (statusRow != null || hasAppTiles) later.postDelayed({ EinkEventService.emit(this, "STATUS_ICONS") }, 900)
    }
    private fun save(c: Config) { config = c; ConfigStore.save(this, c) }
    /* the generic Bluetooth action lands on "Connected devices"; the Bluetooth page itself is this activity */
    private fun openBt() { try { startActivity(Intent().setClassName("com.android.settings", "com.android.settings.Settings\$BluetoothDashboardActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); finish() } catch (e: Exception) { open(Settings.ACTION_BLUETOOTH_SETTINGS) } }
    private fun open(action: String) { try { startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); finish() } catch (e: Exception) { } }
    private fun repaintAll() { repaints.forEach { it() } }

    // ------------------------------------------------------------------ tiles

    /** A compact tile: icon, name, and its state underneath when it has one. Tap acts; hold opens its own page, if any. */
    private fun tile(item: PanelItem, icon: Int, state: () -> Pair<Boolean, String>, onHold: (() -> Unit)? = null, onClick: () -> Unit): View =
        tile(item.title, getDrawable(icon), state, onHold, onClick = onClick)

    private fun tile(title: String, icon: android.graphics.drawable.Drawable?, state: () -> Pair<Boolean, String>, onHold: (() -> Unit)? = null, tint: Boolean = true, onClick: () -> Unit): View {
        val img = ImageView(this).apply { setImageDrawable(icon?.mutate()); layoutParams = LinearLayout.LayoutParams(dp(24), dp(24)) }
        val name = TextView(this).apply { text = title; textSize = 12f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(dp(2), dp(4), dp(2), 0) }
        val sub = TextView(this).apply { textSize = 10.5f; gravity = Gravity.CENTER; maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(dp(2), 0, dp(2), 0) }
        val v = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(0, dp(4), 0, dp(4))
            layoutParams = LinearLayout.LayoutParams(0, dp(70), 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }
            addView(img); addView(name); addView(sub)
            contentDescription = title
            setOnClickListener { onClick(); repaintAll() }
            if (onHold != null) setOnLongClickListener { onHold(); true }   /* hold: the radio's own settings page (2026-09-15) */
        }
        val paint = {
            val (on, s) = state()
            v.background = outline(on); val fg = if (on) paper else ink
            if (tint) img.setColorFilter(fg) else img.clearColorFilter(); name.setTextColor(fg); sub.setTextColor(fg)   /* an app's icon keeps its own look */
            sub.text = s; sub.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE
        }
        paint(); repaints += paint
        return v
    }

    private fun tileFor(item: PanelItem): View = when (item) {
        PanelItem.WIFI -> tile(item, R.drawable.ic_qp_wifi, { wifiOn().let { it to if (it) wifiName() else "Off" } }, { open(Settings.ACTION_WIFI_SETTINGS) }) { ask(if (wifiOn()) "wifi 0" else "wifi 1") }
        PanelItem.BLUETOOTH -> tile(item, R.drawable.ic_qp_bt, { btOn().let { it to if (it) "On" else "Off" } }, { openBt() }) { ask(if (btOn()) "bt 0" else "bt 1") }
        PanelItem.AIRPLANE -> tile(item, R.drawable.ic_qp_plane, { airplane().let { it to if (it) "On" else "Off" } }) { ask(if (airplane()) "airplane 0" else "airplane 1") }
        PanelItem.CLEAN -> tile(item, R.drawable.ic_tile_clean, { false to "" }) { Store.touchRefresh(this) }
        PanelItem.EINK -> tile(item, R.drawable.ic_drop, {
            false to (front()?.let { p -> label(p) } ?: "Device")
        }, { holdLight() }) { startActivity(Intent(this, MainActivity::class.java).putExtra("pkg", front() ?: "*").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)); finish() }
        PanelItem.SLEEP -> tile(item, R.drawable.ic_tile_sleep, { false to "" }) { EinkEventService.emit(this, "SLEEP_REQUEST"); finish() }
        PanelItem.POWER -> tile(item, R.drawable.ic_tile_power, { false to "" }) { startActivity(Intent(this, PowerMenuActivity::class.java)); finish() }
        PanelItem.SETTINGS -> tile(item, R.drawable.ic_qp_settings, { false to "" }) { open(Settings.ACTION_SETTINGS) }
        PanelItem.NIGHT -> tile(item, R.drawable.ic_qp_invert, { config.scope(target()).invert.let { it to if (it) "On" else "Off" } }) { val t = target(); save(config.withScopeEnh(t, invert = !config.scope(t).invert)) }
        PanelItem.INK -> tile(item, R.drawable.ic_qp_sliders, { (config.scope(target()).enh != "off").let { it to if (it) "On" else "Off" } },
            { startActivity(Intent(this, MainActivity::class.java).putExtra("pkg", target()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)); finish() }) { val t = target(); save(config.withScopeEnh(t, enh = if (config.scope(t).enh != "off") "off" else "text")) }
        PanelItem.ADJUST -> tile(item, R.drawable.ic_qp_wrench, { false to "" }) { startActivity(Intent(this, QuickAdjustActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("pkg", overApp ?: "*")); finish() }
        PanelItem.ALERTS -> tile(item, R.drawable.ic_qp_bell, { false to "" }) { EinkEventService.emit(this, "OPEN_SHADE"); finish() }
        PanelItem.DARK -> tile(item, R.drawable.ic_qp_dark, { darkTheme().let { it to if (it) "On" else "Off" } }, { open(Settings.ACTION_DISPLAY_SETTINGS) }) { ask("dark ${if (darkTheme()) 0 else 1}") }
        PanelItem.DND -> tile(item, R.drawable.ic_st_dnd, { dndOn().let { it to if (it) "On" else "Off" } }, { open(ZEN_SETTINGS) }) { ask("dnd ${if (dndOn()) 0 else 1}") }
        PanelItem.SAVER -> tile(item, R.drawable.ic_qp_saver, { saverOn().let { it to if (it) "On" else "Off" } }, { open(Settings.ACTION_BATTERY_SAVER_SETTINGS) }) { ask("saver ${if (saverOn()) 0 else 1}") }
        PanelItem.LOCATION -> tile(item, R.drawable.ic_st_location, { locationOn().let { it to if (it) "On" else "Off" } }, { open(Settings.ACTION_LOCATION_SOURCE_SETTINGS) }) { ask("location ${if (locationOn()) 0 else 1}") }   /* Android's own notification list */
        else -> View(this)
    }

    // ------------------------------------------------------------------ rows

    /** The light rows' savers, for a panel that goes away with a finger still on a bar. */
    private val lightSaves = ArrayList<SliderSaves>()

    /** One light row: icon, label, [-] bar [+]. Tap - / + steps by 1; hold - is off (0), hold + is the maximum (32). */
    private fun lightRow(parent: LinearLayout, icon: Int, label: String, initial: Int, onValue: (Int) -> Unit) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46)) }
        row.addView(ImageView(this).apply { setImageResource(icon); setColorFilter(ink); layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginStart = dp(4) } })
        row.addView(TextView(this).apply { text = label; textSize = 13f; setTextColor(ink); typeface = Typeface.DEFAULT_BOLD; layoutParams = LinearLayout.LayoutParams(dp(80), LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) } })
        lateinit var bar: SeekBar
        /* a drag saves the settings file at most every SAVE_MS, with where the finger is then, and once more at the lift
           (2026-12-28; every step of a drag wrote the whole file, and the bridge read it again each time) */
        val saves = SliderSaves(initial, { run, ms -> later.postDelayed(run, ms) }, { later.removeCallbacks(it) }, onValue).also { lightSaves += it }
        fun set(v: Int) { val c = v.coerceIn(0, 32); bar.progress = c; saves.now(c) }
        fun stepButton(text: String, tap: () -> Unit, hold: () -> Unit) = TextView(this).apply {
            this.text = text; textSize = 20f; setTextColor(ink); typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            background = outline(false, 8); layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginStart = dp(2); marginEnd = dp(2) }
            setOnClickListener { tap() }; setOnLongClickListener { hold(); true }
        }
        row.addView(stepButton("−", { set(bar.progress - 1) }, { set(0) }))
        bar = SeekBar(this).apply {
            max = 32; progress = initial; thumb.setTint(ink); setPadding(dp(12), 0, dp(12), 0)
            /* the track in the two inks only (2026-11-14 redesign): a 2dp outline, filled in ink up to the value. The stock
               track draws its unfilled part at reduced alpha, a grey bar on e-paper. */
            val r = dp(4).toFloat()
            progressDrawable = android.graphics.drawable.LayerDrawable(arrayOf(
                GradientDrawable().apply { cornerRadius = r; setStroke(dp(2), ink); setColor(paper) },
                android.graphics.drawable.ClipDrawable(GradientDrawable().apply { cornerRadius = r; setColor(ink) }, Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL),
            )).apply { setId(0, android.R.id.background); setId(1, android.R.id.progress) }
            minHeight = dp(14); maxHeight = dp(14)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) { if (fromUser) saves.moved(p) }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) { saves.now(sb.progress) }
            })
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        row.addView(bar)
        row.addView(stepButton("+", { set(bar.progress + 1) }, { set(32) }).apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(4) })
        parent.addView(row)
    }

    /** The app the panel opened over, for the stock Refresh row (R3.2): the opener's extra (the bridge passes it), kept across
     *  recreation, else the front app read at onCreate; the home screen's own package when opened from home. */
    private var overApp: String? = null
    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); out.putString("overApp", overApp ?: "") }

    /** The profile the Refresh row was built for (null: no Refresh row): a change while the panel shows rebuilds it (R10.7). */
    private var builtFor: Boolean? = null
    private val profileWatch = object : Runnable { override fun run() {
        val b = builtFor ?: return
        if (ConfigStore.inForce(this@QuickPanelActivity) != b) recreate() else later.postDelayed(this, 2000)
    } }
    private fun refreshRow(parent: LinearLayout) {
        builtFor = ConfigStore.inForce(this)
        if (!builtFor!!) { stockRefreshRow(parent); return }
        // the device's refresh style, in the same four names as Settings > Refresh (2026-11-14: "keep the new names"):
        // a style sets the waveform and the adaptive goal together, exactly as the Refresh page does
        parent.addView(heading("Refresh"))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        RefreshStyle.device.forEach { s ->
            row.addView(TextView(this).apply {
                text = s.title; textSize = 14f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; tag = s.key; maxLines = 1
                layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { setMargins(dp(4), 0, dp(4), 0) }
                setOnClickListener {   // checked again under the lock (save with expect): a profile change at any point rebuilds the panel (R11.7)
                    val c = RefreshStyle.apply(config, "*", s.key)
                    if (ConfigStore.inForce(this@QuickPanelActivity) && ConfigStore.save(this@QuickPanelActivity, c, expect = true)) { config = c; repaintAll() } else recreate()
                }   // the profile changed under the panel: rebuilt for the one in force (R8.11)
            })
        }
        val paint = { val cur = RefreshStyle.current(config, "*"); for (i in 0 until row.childCount) { val b = row.getChildAt(i) as TextView; val on = b.tag == cur; b.background = outline(on, 8); b.setTextColor(if (on) paper else ink) } }
        paint(); repaints += paint
        parent.addView(row)
    }

    /** The mode picked for now for the app the panel opened over (null: its saved one). The bridge holds it until the app is
     *  left; this copy shows a tap at once. */
    private var stockNow: StockMode? = null
    /** The stock profile's Refresh row (2026-12-12). Since 2026-12-15 (the owner: "if they hold down the refresh button of
     *  whatever they selected, it saves to the app's default refresh"): a tap uses the mode for now, until the app is left; a
     *  hold saves it for the app. Over the home screen the row is every app's (2026-12-28, the owner: "Trebuchet the default
     *  Auto. What in the world is that even supposed to mean?"): it named the home app by its internal name and set that
     *  app alone. An app with a mode of its own keeps it. */
    private fun stockRefreshRow(parent: LinearLayout) {
        val app = openedOver
        // over an app that schedules its own refresh no stock mode applies: the row says so and changes nothing
        if (app != null && app in STOCK_MANAGED) { parent.addView(heading("Refresh: ${label(app)}, managed by the app")); return }
        stockNow = app?.let { StockMode.temporary(bridgeState(this)["stock_temp"], it) }
        val saved: () -> StockMode? = { if (app == null) config.stockForAll() else stockModeOf(this, config, app) }   // null: system and other apps differ, no button is the one
        val title = heading("").apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }
        parent.addView(title)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        StockMode.offered(app != null && isSystemPackage(this, app)).forEach { m ->
            row.addView(TextView(this).apply {
                text = m.title; textSize = 14f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; tag = m.key; maxLines = 1
                layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { setMargins(dp(4), 0, dp(4), 0) }
                fun save(): Boolean {
                    val after = if (app == null) ConfigStore.editStock(this@QuickPanelActivity, false) { c -> c.withStockForAll(m, homePackage(this@QuickPanelActivity)) }
                        else ConfigStore.editStock(this@QuickPanelActivity, false) { c -> c.copy(stockApps = c.stockApps + (app to m)) }
                    if (after == null) { recreate(); return false }   // stock no longer in force (R11.7)
                    config = config.copy(stockApps = after.file.stockApps, stockOther = after.file.stockOther, stockSystem = after.file.stockSystem)   // what the file now says (R9.10)
                    return after.applied
                }
                setOnClickListener {
                    if (ConfigStore.inForce(this@QuickPanelActivity)) { recreate(); return@setOnClickListener }   // the profile changed under the panel (R8.11, R9.1)
                    if (app == null) save() else { EinkEventService.emit(this@QuickPanelActivity, "STOCK_TEMP $app ${m.key}"); stockNow = m }
                    repaintAll()
                }
                setOnLongClickListener {
                    if (save()) {
                        // the saved mode is the one in force too: the bridge drops any other picked for now
                        if (app != null) { EinkEventService.emit(this@QuickPanelActivity, "STOCK_TEMP $app ${m.key}"); stockNow = null }
                        android.widget.Toast.makeText(applicationContext, "${m.title} saved for ${if (app == null) "all apps" else label(app)}", android.widget.Toast.LENGTH_SHORT).show()
                    } else android.widget.Toast.makeText(applicationContext, "Not saved, try again", android.widget.Toast.LENGTH_SHORT).show()
                    repaintAll(); true
                }
            })
        }
        val paint = { title.text = "Refresh: ${app?.let { label(it) } ?: "all apps"}"
            val cur = (stockNow ?: saved())?.key; for (i in 0 until row.childCount) { val b = row.getChildAt(i) as TextView; val on = b.tag == cur; b.background = outline(on, 8); b.setTextColor(if (on) paper else ink) } }
        paint(); repaints += paint
        parent.addView(row)
    }

    /* user_rotation: 0 = top up, 1 = top to the left, 2 = upside down, 3 = top to the right */
    /* the device drawings follow the device: the image names it in /system/etc/epdbridge.device (palma1 on the Boox Palma,
       the file the display daemon reads too); no file is the Go 7 (2026-11-20, Palma drawings: tools/make-palma-rot-icons.py) */
    private val palma = try { java.io.File("/system/etc/epdbridge.device").readText().trim() == "palma1" } catch (_: Exception) { false }
    private val arrows = if (palma)
        listOf(Triple(R.drawable.rot_palma_left, 1, "Left"), Triple(R.drawable.rot_palma_up, 0, "Up"), Triple(R.drawable.rot_palma_down, 2, "Down"), Triple(R.drawable.rot_palma_right, 3, "Right"))
    else listOf(Triple(R.drawable.rot_left, 1, "Left"), Triple(R.drawable.rot_up, 0, "Up"), Triple(R.drawable.rot_down, 2, "Down"), Triple(R.drawable.rot_right, 3, "Right"))
    private fun autoRotate() = Settings.System.getInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1
    private fun rotation() = Settings.System.getInt(contentResolver, Settings.System.USER_ROTATION, 0)
    /** Auto follows the tilt sensor everywhere the app allows it; an arrow locks the screen there. */
    private fun rotateRow(parent: LinearLayout) {
        parent.addView(heading("Rotation"))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val cells = mutableListOf<Pair<LinearLayout, ImageView>>()
        fun cell(icon: Int, label: String, onClick: () -> Unit) {
            /* the device drawings (2026-11-14: "I liked the device logos used for the screen orientations"); the name is the description */
            val img = ImageView(this).apply { setImageResource(icon); layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)) }
            val c = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply { setMargins(dp(4), 0, dp(4), 0) }
                addView(img); contentDescription = label
                setOnClickListener { onClick(); for (d in longArrayOf(700, 2000)) later.postDelayed({ repaintAll() }, d) }
            }
            row.addView(c); cells += c to img
        }
        cell(if (palma) R.drawable.rot_palma_auto else R.drawable.rot_auto, "Auto") { EinkEventService.emit(this, "SET rotation ${if (autoRotate()) 0 else 1}") }
        for ((icon, value, label) in arrows) cell(icon, label) { EinkEventService.emit(this, "SET rotate $value") }
        val paint = {
            val auto = autoRotate(); val cur = rotation()
            cells.forEachIndexed { i, (c, img) -> val on = if (i == 0) auto else !auto && cur == arrows[i - 1].second; c.background = outline(on, 8); img.setColorFilter(if (on) paper else ink) }
        }
        paint(); repaints += paint
        parent.addView(row)
    }

    // ------------------------------------------------------------------ status: the icons beside the battery

    /** One icon the status bar shows next to the battery, named; a tap opens its own page. */
    private data class Status(val icon: Int, val label: String, val action: String?)

    /** What the bridge last read from SystemUI (APP_DIR/statusbar): the icons shown, and the Do Not Disturb modes that are on. */
    private fun statuses(): List<Status> {
        val f = Store.file(this, "statusbar")
        val lines = try { if (f.exists() && System.currentTimeMillis() - f.lastModified() < 15_000) f.readLines() else emptyList() } catch (_: Exception) { emptyList() }
        val icons = lines.firstOrNull { it.startsWith("icons=") }?.removePrefix("icons=")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        val modes = lines.filter { it.startsWith("mode=") }.map { it.removePrefix("mode=").split('|') }
        return icons.flatMap { slot ->
            when (slot) {
                "wifi" -> emptyList()   /* the Wi-Fi tile already says it (the row showed a bare "Wifi") */
                "rotate" -> emptyList()   /* the Rotation row already shows the lock (the row showed a bare "Rotate") */
                "zen" -> if (modes.isEmpty()) listOf(Status(R.drawable.ic_st_dnd, "Do Not Disturb", ZEN_SETTINGS))
                         else modes.map { m -> Status(if (m.getOrNull(1) == "5") R.drawable.ic_st_mode else R.drawable.ic_st_dnd, modeLabel(m.getOrNull(0)), ZEN_SETTINGS) }
                "alarm_clock" -> listOf(Status(R.drawable.ic_st_alarm, alarmLabel(), "alarm"))
                "bluetooth" -> listOf(Status(R.drawable.ic_qp_bt, "Bluetooth", Settings.ACTION_BLUETOOTH_SETTINGS))
                "volume" -> listOf(Status(R.drawable.ic_st_sound_off, soundLabel(), Settings.ACTION_SOUND_SETTINGS))
                "location" -> listOf(Status(R.drawable.ic_st_location, "Location", Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                "microphone" -> listOf(Status(R.drawable.ic_st_dot, "Microphone in use", Settings.ACTION_PRIVACY_SETTINGS))
                "camera" -> listOf(Status(R.drawable.ic_st_dot, "Camera in use", Settings.ACTION_PRIVACY_SETTINGS))
                "data_saver" -> listOf(Status(R.drawable.ic_st_dot, "Data Saver", Settings.ACTION_SETTINGS))
                "vpn" -> listOf(Status(R.drawable.ic_st_dot, "VPN", Settings.ACTION_VPN_SETTINGS))
                "hotspot" -> listOf(Status(R.drawable.ic_st_dot, "Hotspot", Settings.ACTION_WIRELESS_SETTINGS))
                "screen_record" -> listOf(Status(R.drawable.ic_st_dot, "Recording", null))
                "cast" -> listOf(Status(R.drawable.ic_st_dot, "Casting", Settings.ACTION_CAST_SETTINGS))
                "headset" -> listOf(Status(R.drawable.ic_st_dot, "Headphones", null))
                else -> listOf(Status(R.drawable.ic_st_dot, slot.replace('_', ' ').replaceFirstChar { it.uppercase() }, null))
            }
        }
    }
    private fun modeLabel(name: String?): String = when {
        name.isNullOrBlank() || name == "null" || name.equals("Do Not Disturb", true) -> "Do Not Disturb"
        name.endsWith("mode", true) -> name
        else -> "$name mode"
    }
    private fun alarmLabel(): String = try {
        val t = (getSystemService(Context.ALARM_SERVICE) as AlarmManager).nextAlarmClock?.triggerTime ?: return "Alarm"
        val time = android.text.format.DateFormat.getTimeFormat(this).format(java.util.Date(t))
        if (t - System.currentTimeMillis() < 20L * 60 * 60 * 1000) "Alarm $time" else "Alarm ${android.text.format.DateFormat.format("EEE", t)} $time"
    } catch (_: Exception) { "Alarm" }
    private fun soundLabel(): String = try { if ((getSystemService(Context.AUDIO_SERVICE) as AudioManager).ringerMode == AudioManager.RINGER_MODE_VIBRATE) "Vibrate" else "Silent" } catch (_: Exception) { "Silent" }
    private fun openStatus(s: Status) {
        when (s.action) {
            null -> {}
            "alarm" -> try { (getSystemService(Context.ALARM_SERVICE) as AlarmManager).nextAlarmClock?.showIntent?.let { startIntentSender(it.intentSender, null, 0, 0, 0) } ?: open(android.provider.AlarmClock.ACTION_SHOW_ALARMS) } catch (_: Exception) {}
            else -> open(s.action)
        }
    }

    /** The status row: painted only when what it shows changed, and absent when the bar shows nothing beside the battery. */
    private fun paintStatus() {
        val row = statusRow ?: return
        val list = statuses()
        val sig = list.joinToString("|") { it.label }
        if (sig == statusSig) return
        statusSig = sig
        row.removeAllViews()
        row.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        for (s in list) row.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), 0, dp(14), 0)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36))
            addView(ImageView(this@QuickPanelActivity).apply { setImageResource(s.icon); setColorFilter(ink); layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(6) } })
            addView(TextView(this@QuickPanelActivity).apply { text = s.label; textSize = 13f; setTextColor(ink); typeface = Typeface.DEFAULT_BOLD; maxLines = 1 })
            contentDescription = s.label
            if (s.action != null) setOnClickListener { openStatus(s) }
        })
    }

    // ------------------------------------------------------------------ the system update row

    /** Painted only when what it says changed; gone when the updater has nothing to tell. A tap opens System update. */
    private fun paintNotice(text: String) {
        val row = noticeRow ?: return
        if (text == noticeText) return
        noticeText = text
        row.removeAllViews()
        row.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        if (text.isEmpty()) return
        row.background = outline(false)
        row.contentDescription = text
        row.addView(ImageView(this).apply { setImageResource(R.drawable.ic_qp_update); setColorFilter(ink); layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(10) } })
        row.addView(TextView(this).apply { this.text = text; textSize = 13f; setTextColor(ink); typeface = Typeface.DEFAULT_BOLD; maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
    }

    // ------------------------------------------------------------------ the page

    private fun closeZone(lp: LinearLayout.LayoutParams) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; layoutParams = lp
        /* no Close panel button (2026-11-14): the X up top and a swipe up close it; a tap on this empty space still does */
        setOnClickListener { finish() }
    }

    /**
     * Another app's Quick Settings tile: its own icon and name, its state and second line as SystemUI holds them (read by
     * the bridge with the status row), a tap clicked through SystemUI by the bridge, a hold for the app's own tile settings.
     */
    private fun appTile(key: String): View? {
        val comp = PanelLayout.componentOf(key) ?: return null
        val si = try { packageManager.getServiceInfo(comp, 0) } catch (_: Exception) { return null }   /* uninstalled: left out */
        val name = si.loadLabel(packageManager).toString()
        val spec = "custom(${comp.flattenToShortString()})"
        return tile(name, si.loadIcon(packageManager), {
            val t = tileStates()[spec]
            (t?.first == 2) to (t?.third?.takeIf { it.isNotBlank() && it != "null" } ?: "")
        }, { openTileSettings(comp) }) {
            /* the bridge clicks it through SystemUI's own quick settings, out of sight, then reads the states again: the
               tile is painted when that answer lands (sbWatch); a tile that opens something takes the panel away */
            EinkEventService.emit(this, "QS_CLICK ${comp.flattenToString()}"); tileClickAt = System.currentTimeMillis()
        }
    }

    /** An app's own page for its tile, when it has one, else the app's details. */
    private fun openTileSettings(comp: android.content.ComponentName) {
        val prefs = Intent("android.service.quicksettings.action.QS_TILE_PREFERENCES").setPackage(comp.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { if (prefs.resolveActivity(packageManager) != null) { startActivity(prefs); finish(); return } } catch (_: Exception) {}
        try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:${comp.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); finish() } catch (_: Exception) {}
    }

    /** Every tile SystemUI holds, by spec: state (0 unavailable, 1 off, 2 on), label, second line (the bridge's statusbar file). */
    private fun tileStates(): Map<String, Triple<Int, String, String>> = try {
        Store.file(this, "statusbar").readLines().filter { it.startsWith("tile=") }.associate { l ->
            val p = l.removePrefix("tile=").split('|'); p[0] to Triple(p.getOrNull(1)?.toIntOrNull() ?: 1, p.getOrNull(2) ?: "", p.getOrNull(3) ?: "")
        }
    } catch (_: Exception) { emptyMap() }

    /** An app on the panel (2026-10-07): its own icon and name; a tap opens it, a hold its app info. */
    private fun appLaunchTile(key: String): View? {
        val pkg = PanelLayout.appOf(key) ?: return null
        val launch = packageManager.getLaunchIntentForPackage(pkg) ?: return null   /* uninstalled, or no longer opens: left out */
        val label = try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() } catch (_: Exception) { return null }
        return tile(label, try { packageManager.getApplicationIcon(pkg) } catch (_: Exception) { null }, { false to "" }, { openAppInfo(pkg) }, tint = false) {
            try { startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}; finish()
        }
    }

    /** One of an app's quick menu options (AppShortcuts): its icon and label; a tap opens it, a hold the app itself. */
    private fun shortcutTile(key: String): View? {
        val pkg = PanelLayout.appOf(key) ?: return null; val id = PanelLayout.shortcutIdOf(key) ?: return null
        val o = AppShortcuts.find(this, pkg, id) ?: return null   /* the app dropped it: left out */
        val g = o.glyph(this)   /* a launcher-style icon as its glyph, in the panel's ink */
        return tile(o.label, g ?: o.icon(this), { false to "" }, { packageManager.getLaunchIntentForPackage(pkg)?.let { try { startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {} }; finish() }, tint = g != null) {
            AppShortcuts.launch(this, o); finish()
        }
    }

    private fun openAppInfo(pkg: String) {
        try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); finish() } catch (_: Exception) {}
    }

    private fun tileView(key: String): View? = PanelItem.of(key)?.let { tileFor(it) } ?: when {
        key.startsWith(PanelLayout.APP_TILE) -> appTile(key)
        key.startsWith(PanelLayout.SHORTCUT) -> shortcutTile(key)
        key.startsWith(PanelLayout.APP) -> appLaunchTile(key)
        else -> null
    }

    /** The items, in their order, into [col]; tiles in grid lines of [PanelLayout.COLUMNS], each line as wide as the page. */
    private fun fill(col: LinearLayout, keys: List<String>) {
        var firstTiles = true
        for (block in PanelLayout.blocks(keys)) {
            val first = PanelItem.of(block.first())
            if (first != null && first.row) when (first) {
                PanelItem.STATUS -> statusRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE }.also { col.addView(it) }
                PanelItem.BRIGHTNESS -> lightRow(col, R.drawable.ic_tile_bright, "Brightness", config.lightOf(lightScope).first) { save(config.withLight(lightScope, c = it)) }
                PanelItem.WARMTH -> lightRow(col, R.drawable.ic_qp_warm, "Warmth", config.lightOf(lightScope).second) { save(config.withLight(lightScope, w = it)) }
                PanelItem.REFRESH -> refreshRow(col)
                PanelItem.ROTATE -> rotateRow(col)
                else -> {}
            } else col.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; setPadding(0, if (firstTiles) dp(8) else 0, 0, 0); firstTiles = false
                var n = 0
                block.forEach { k -> tileView(k)?.let { addView(it); n++ } }
                repeat(PanelLayout.COLUMNS - n) { addView(View(this@QuickPanelActivity).apply { layoutParams = LinearLayout.LayoutParams(0, dp(70), 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) } }) }
            })
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The status bar stays: hiding it emptied the top of the screen down to the battery figure (2026-09-20).
        // Only the navigation bar is hidden; the page pads itself below the status bar (fitsSystemWindows).
        // Dark icons on the white page: without LIGHT_STATUS_BAR the clock and icons were white on white (only the battery figure
        // showed). In Dark theme the page is black and the icons light (Ink).
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or (if (Ink.night(this)) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR)
        window.statusBarColor = paper
        Ink.bars(window, this)
        overridePendingTransition(0, 0)
        config = ConfigStore.load(this); lightScope = shownLightScope(this)
        // the app the panel opened over: kept across recreation, else the opener's extra, else the front app if it is not
        // this app; none (opened from E-Ink Settings itself) is the device. The E-Ink tile and the Refresh row use the same one.
        overApp = if (savedInstanceState != null) savedInstanceState.getString("overApp")?.takeIf { it.isNotEmpty() }
            else intent.getStringExtra("pkg")?.takeIf { it.isNotBlank() && it != packageName && it != "*" } ?: bridgeState(this)["fg"]?.takeIf { it.isNotBlank() && it != packageName }
        openedOver = overApp?.takeIf { it != homePackage(this) }   // over home or from E-Ink Settings: device level
        val m = resources.displayMetrics
        landscape = m.widthPixels > m.heightPixels
        // the window insets replace an inset view's own padding, so they go on a frame and the page's margins inside it
        val frame = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(paper); fitsSystemWindows = true }
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(4)); layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT) }
        frame.addView(page)
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), 0, 0, dp(2)) }
        head.addView(TextView(this).apply { text = "Quick Panel"; textSize = 20f; setTextColor(ink); typeface = Typeface.DEFAULT_BOLD; layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f) })
        head.addView(TextView(this).apply { text = battery(); textSize = 14f; setTextColor(ink); setPadding(0, 0, dp(6), 0) })
        head.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_qp_edit); setColorFilter(ink); contentDescription = "Edit"; setPadding(dp(11), dp(10), dp(11), dp(10))
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(42)); setOnClickListener { startActivity(Intent(this@QuickPanelActivity, QuickPanelEditActivity::class.java)); finish() }
        })
        head.addView(TextView(this).apply { text = "✕"; textSize = 20f; setTextColor(ink); gravity = Gravity.CENTER; contentDescription = "Close"; layoutParams = LinearLayout.LayoutParams(dp(44), dp(42)); setOnClickListener { finish() } })
        page.addView(head)
        page.addView(View(this).apply { setBackgroundColor(ink); layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(2)).apply { bottomMargin = dp(4) } })
        // the system update row: there as the panel opens when the updater last had something to tell (asked again in onResume)
        noticeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE; setPadding(dp(12), 0, dp(12), 0)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }
            setOnClickListener { UpdateNotice.open(this@QuickPanelActivity); finish() }
        }.also { page.addView(it) }
        paintNotice(UpdateNotice.last(this))
        val items = PanelLayout.load(this)
        hasAppTiles = items.any { it.startsWith(PanelLayout.APP_TILE) }
        if (landscape) {
            // side by side: the rows left, the tiles right, each in its own order
            val cols = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f) }
            val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = dp(8) } }
            val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply { marginStart = dp(8) } }
            fill(left, items.filter { PanelLayout.isRow(it) }); fill(right, items.filter { !PanelLayout.isRow(it) })
            cols.addView(left); cols.addView(right); page.addView(cols)
            page.addView(closeZone(LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44))))
        } else {
            body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            fill(body, items)
            page.addView(body)
            // close zone: everything under the items; a tap or a swipe up anywhere on the page closes the panel
            page.addView(closeZone(LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(4) }))
        }
        if (!::body.isInitialized) body = page
        paintStatus()
        setContentView(frame)
    }

    private var downY = -1f
    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) { MotionEvent.ACTION_DOWN -> downY = e.y; MotionEvent.ACTION_UP -> { if (downY >= 0 && downY - e.y > dp(140)) { finish(); return true }; downY = -1f } }
        return super.dispatchTouchEvent(e)
    }
    override fun onResume() {
        super.onResume(); config = ConfigStore.load(this); repaintAll()
        if (builtFor != null) { if (ConfigStore.inForce(this) != builtFor) { recreate(); return }; later.postDelayed(profileWatch, 2000) }
        // the updater is another process: asked off the main thread, the row painted again only if its line changed
        val app = applicationContext
        Thread { val text = UpdateNotice.ask(app); later.post { if (!isDestroyed) paintNotice(text) } }.start()
        // the bridge reads the status bar's icons (and the app tiles' states) for the panel; its answer lands a moment
        // after the request, and the panel paints it when the file is renamed into place
        if (statusRow != null || hasAppTiles) {
            val f = Store.file(this, "statusbar")
            sbWatch = object : android.os.FileObserver(f.parentFile!!, android.os.FileObserver.MOVED_TO or android.os.FileObserver.CLOSE_WRITE) {
                override fun onEvent(event: Int, path: String?) { if (path == f.name) body.post { paintStatus(); if (hasAppTiles) repaintAll() } }
            }.also { it.startWatching() }
            EinkEventService.emit(this, "STATUS_ICONS"); paintStatus()
        }
    }
    override fun onPause() { super.onPause(); lightSaves.forEach { it.flush() }; sbWatch?.stopWatching(); sbWatch = null; later.removeCallbacks(profileWatch) }
    override fun onDestroy() { later.removeCallbacksAndMessages(null); super.onDestroy() }
    override fun onStop() { super.onStop(); if (System.currentTimeMillis() - tileClickAt < 12_000) finish() }
    override fun onBackPressed() { finish() }

    companion object { const val ZEN_SETTINGS = "android.settings.ZEN_MODE_SETTINGS" }
}
