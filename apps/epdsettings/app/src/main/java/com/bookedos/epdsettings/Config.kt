// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.epdsettings

import android.content.Context
import java.io.File

/**
 * The settings live in one small text file the e-paper bridge (a root service, tools/epdbridge)
 * re-reads whenever it changes:
 *
 *   mode=quality|fast|a2|regal      system default refresh mode
 *   settle_ms=180                   pause after the last drawn frame before the panel redraws
 *   full_every=0                    full clean every N settles; 0 = automatic (every 10 settles for the
 *                                   modes without two-tone residue), -1 = never
 *   bold_text=0|150|300             Android font weight adjustment; 1 is the legacy spelling of 300
 *   volume_panel=1                  the side buttons open this app's volume panel (0 = Android's dialog)
 *   volume_keys=<package>[:panel]   the volume keys go to this app itself, no panel (readers that turn pages
 *                                   on them; Kindle, Mihon and others are built in); kept as an extra line
 *   cold=0..32                      white frontlight channel (brightness); Android's slider also drives it
 *   warm=0..32                      amber frontlight channel
 *   app=<package>:<mode>            per-app override, one line each
 *
 * The file is written to this app's device-protected files directory, which the bridge reads as
 * /data/user_de/0/com.bookedos.epdsettings/files/epd.conf (APP_CONF in epdbridge.c). It has to be
 * device-protected rather than external so it exists before the first unlock after a reboot.
 */
/**
 * [hidden] modes are not offered as a system-wide default: they only appear in the per-app
 * list. WEB is the experimental fast-scrolling mode, safe to point at one app, not something
 * to run the whole reader in.
 */
val ADAPTIVE_GOALS = setOf("auto", "speed", "balanced", "quality")

enum class Mode(val key: String, val title: String, val blurb: String, val hidden: Boolean = false) {
    QUALITY("quality", "Normal", "Full greys, about two redraws a second, a full clean every 10 screens. The default."),
    FAST("fast", "Fast", "Two-tone (DU) while things move, a clean redraw when they stop."),
    A2("a2", "Two-Tone", "Black and white only. Residue is cleaned after a burst or a new screen, never on a timer."),
    REGAL("regal", "Balanced", "Redraws only when things stop, in the Regal text waveform. Least ghosting for reading."),
    WEB("web", "Web browser", "Two-tone (DU) while things move, with a longer pause tuned for pages and video.", hidden = true),
    /* 2026-10-17: the reading apps' treatment, BookedReader's by default and any other reader's by choice (epdbridge.c
       MODE_READING): full greys only, nothing drawn while a page moves, a full clean every 10 pages for an app that
       does not clean itself. Per-app only, as Web browser. */
    READING("reading", "Reading", "Full greys only, nothing drawn while a page moves, a full clean every 10 pages.", hidden = true);

    companion object {
        fun fromKey(k: String) = entries.firstOrNull { it.key == k } ?: QUALITY
        /** the modes offered as a system-wide default */
        val shown get() = entries.filterNot { it.hidden }
    }
}

data class AppMode(val pkg: String, val mode: Mode)

/** One physical-button assignment. scope "*" = device default, otherwise a package. slot: ut uh lt lh both. */
data class BtnRule(val scope: String, val slot: String, val action: String)

object BtnActions {
    /** key, label, one-line note. "repeat" is only meaningful in a hold slot. */
    val all = listOf(
        "prev_page" to "Previous page", "next_page" to "Next page",
        "scroll_up" to "Scroll up", "scroll_down" to "Scroll down",
        "vol_up" to "Volume up", "vol_down" to "Volume down",
        "refresh" to "Full refresh", "page_refresh" to "Next page, then refresh",
        "quick_adjust" to "Quick adjustments", "ink_cycle" to "Cycle ink boost",
        "light_up" to "Brighter", "light_down" to "Dimmer", "warm_up" to "Warmer", "warm_down" to "Cooler",
        "preset_next" to "Next preset", "back" to "Back", "touch_lock" to "Toggle touch lock", "none" to "No action",
    )
    val holdOnly = listOf("repeat" to "Repeat the tap action")
    fun label(key: String) = (all + holdOnly).firstOrNull { it.first == key }?.second ?: key
    val slots = listOf("ut" to "Upper tap", "uh" to "Upper hold", "lt" to "Lower tap", "lh" to "Lower hold", "both" to "Both held")
    /** stock: the rocker is the volume rocker, nothing on hold or both */
    val defaults = mapOf("ut" to "vol_up", "lt" to "vol_down", "uh" to "none", "lh" to "none", "both" to "none")
    /** the reading mapping offered as one tap */
    val reading = mapOf("ut" to "prev_page", "lt" to "next_page", "uh" to "refresh", "lh" to "quick_adjust", "both" to "touch_lock")
    fun note(key: String) = when (key) {
        "prev_page", "next_page" -> "Page Up / Page Down key."
        "scroll_up", "scroll_down" -> "A swipe by the scroll distance under Reading."
        "vol_up", "vol_down" -> "The volume key itself."
        "refresh" -> "One whole-screen clean."
        "page_refresh" -> "Page Down, then a clean."
        "quick_adjust" -> "Opens the adjust-by-buttons page."
        "ink_cycle" -> "Off, Text only, Everything."
        "preset_next" -> "Reading, Browsing, Night, Illustrated."
        "touch_lock" -> "Blocks touches. Both buttons held releases it."
        "repeat" -> "Repeats the tap action while held."
        else -> ""
    }
}

/** A saved, named bundle of the per-app settings (mode, ink boost, night, weight). */
data class Profile(val name: String, val mode: Mode, val enh: String, val invert: Boolean, val weight: Int) {
    fun spec() = "${mode.key},$enh,${if (invert) 1 else 0},$weight"
    companion object {
        fun parse(name: String, spec: String): Profile? {
            val p = spec.split(','); if (p.size < 4) return null
            return Profile(name, Mode.fromKey(p[0]), p[1].takeIf { it in listOf("off", "text", "all") } ?: return null, p[2] == "1", p[3].toIntOrNull() ?: -1)
        }
        /** The built-in presets. Illustrated keeps every grey (no ink boost) in the quality waveform. */
        val presets = listOf(
            Profile("Reading", Mode.QUALITY, "text", false, -1),
            Profile("Browsing", Mode.FAST, "off", false, -1),
            Profile("Night", Mode.QUALITY, "text", true, -1),
            Profile("Illustrated", Mode.QUALITY, "off", false, -1),
        )
    }
}

/**
 * Darkness / contrast, honestly scoped to what the panel driver can do (measured 2026-09-15): the
 * driver re-renders an update in 1-bit when asked (grey text goes solid black, light backgrounds go
 * white), it can invert the whole panel, and Android can thicken fonts. It cannot adjust gamma, edit
 * pixels, or separate images from text by itself, so the bridge decides per band whether a region
 * looks like text (few mid-greys) before applying the 1-bit render in "text" level.
 *   enh_default=<off|text|all>[,invert]   enh_gray_pct=N   enh=<pkg>[/<Activity>]:<level>[,invert][,weight=N]
 */
data class EnhRule(val key: String, val enh: String, val invert: Boolean, val weight: Int, val dark: Int = -1) {   // weight -1 = inherit; dark -1 = inherit, 0..100 = gamma darkening of every update
    val pkg get() = key.substringBefore('/')
    fun spec() = buildString { append(enh); if (invert) append(",invert"); if (weight >= 0) append(",weight=$weight"); if (dark >= 0) append(",dark=$dark") }
    companion object {
        data class Spec(val enh: String, val invert: Boolean, val weight: Int, val dark: Int)
        fun parseSpec(v: String): Spec? {
            var enh = "off"; var inv = false; var w = -1; var d = -1
            v.split(',').forEach { p ->
                when {
                    p == "off" || p == "text" || p == "all" -> enh = p
                    p == "invert" -> inv = true
                    p.startsWith("weight=") -> w = p.removePrefix("weight=").toIntOrNull()?.coerceIn(0, 300) ?: return null
                    p.startsWith("dark=") -> d = p.removePrefix("dark=").toIntOrNull()?.coerceIn(0, 100) ?: return null
                    p.isBlank() -> {}
                    else -> return null
                }
            }
            return Spec(enh, inv, w, d)
        }
    }
}

data class Config(
    val mode: Mode = Mode.QUALITY,
    val settleMs: Int = 180,
    val fullEvery: Int = 0,              // 0 = automatic, -1 = never, else every N settles
    val warm: Int = 8,
    val cold: Int = 13,
    val animate: Boolean = true,
    val live: Boolean = true,            // redraw while dragging (off = only after the finger lifts)
    val idleCleanS: Int = 0,             // residue-clearing redraw after N s idle, 0 = off
    // 0 = never, 1 = only when the previous screen left two-tone residue, 2 = every switch.
    // This was a Boolean, so it could only ever write 0 or 1 while the bridge's own default is 2,
    // and reading a 2 back yielded true and rewrote 1: the setting was silently demoted and could
    // never be restored from this screen.
    val cleanOnSwitch: Int = 1,
    val boldText: Int = 0,               // Android font weight adjustment: 0 off, 150 Medium, 300 Bold (1 = legacy 300)
    val highContrast: Boolean = false,   // Android high-contrast text
    val picturesFollowTheme: Boolean = false,   // wallpaper and sleep screen inverted to match Dark theme (ThemePictures)
    val offPicturesFollowTheme: Boolean = true,   // the powered-off picture inverted to match the theme (ThemePictures.offInverted; the display service reads off_pics_theme)
    val adbRoot: Boolean = true,         // adbd runs as root (LineageOS called it Rooted debugging)
    val apps: List<AppMode> = emptyList(),
    // Keys this app does not know, kept verbatim and written back. The daemon grows keys faster
    // than this screen does, and every rewrite used to drop them: a setting made over adb
    // silently vanished the next time any slider moved. Now it survives.
    val extra: List<String> = emptyList(),
    // Stylus. Kept as its own group on purpose: everything here affects the pen path only, so a
    // setting that turns out badly costs a stroke and never a page of text.
    val penFast: Boolean = true,         // draw the stroke ourselves, ahead of the app (plotter mode)
    val penNib: Int = 3,                 // half width of our preview stroke, in pixels
    val penGateMs: Int = 140,            // spacing between stroke updates; the bridge's own default, and it floors it at the waveform's time
    val penWave: Int = 4,                // waveform for strokes: 4 = A2, measured 103 ms, the fastest this panel has
    val penWorker: Boolean = true,       // commit stroke updates from the worker thread
    // The bridge's plot tile. This used to be written as ink_tile=, which the bridge parses into a
    // variable it reads NOWHERE: the slider did nothing at all, and the counter under it (which
    // reports the real TILE) always disagreed with it. plot_tile is the key that actually drives it.
    val penTile: Int = 32,               // square one stroke update covers (bridge TILE, 16..128)
    // Folio cover (the onyx-hall Hall-effect sensor, read by the bridge, which owns the power
    // button and the cover exclusively). Closing = the same sleep sequence as a power press:
    // sleep image on the panel, then Android sleeps. Opening = wake, our lock screen, and
    // optionally an app started underneath it (or straight away when the lock is skipped).
    val coverClose: Boolean = true,      // closing the cover puts the reader to sleep
    val deepSleepMin: Int = SleepTimes.DEEP_DEFAULT,   // minutes asleep (not charging) before deep sleep: Wi-Fi and Bluetooth off, deepest idle, until the next wake; 0 = never
    val offAfterMin: Int = 0,            // minutes asleep (not charging) before the device turns itself off, ending on the powered-off picture; 0 = never
    val sleepFast: Boolean = false,      // deep sleep as soon as the sleep screen is up (seconds, not minutes): Wi-Fi and Bluetooth off until the next wake (2026-10-20)
    // Adaptive Refresh (2026-10-25, docs/refresh-engine/DESIGN.md): off|auto|speed|balanced|quality. Off is the user's
    // default; the bridge then runs its engine in observe (telemetry for the Refresh Lab, nothing changes on the panel)
    // unless engineTelemetry is off too. engineSafe pins the verified baseline whatever the choice (the Lab's switch).
    val adaptive: String = "off",
    val engineTelemetry: Boolean = true,
    val engineSafe: Boolean = false,
    val coverOpen: Boolean = true,       // opening the cover wakes it
    val coverOpenAny: Boolean = false,   // the Palma: opening also wakes after a power-button or timeout sleep (sensors kept on)
    val coverDelayMs: Int = 0,           // grace before the close sleeps; reopening inside it cancels
    val coverApp: String = "",           // package to open after a cover wake, "" = none
    val coverSkipLock: Boolean = false,  // dismiss the (PIN-less) lock so the app is on screen at once
    val coverHome: Boolean = false,      // a cover wake goes straight to the home screen (only with no screen lock set; wins over coverApp)
    val skipSwipe: Boolean = true,       // no swipe up on the lock screen while no PIN, pattern or password is set (2026-11-23, on by default)
    val powerApp: String = "",           // package to open after a power-button wake, "" = none
    // Darkness (see EnhRule). enhDefault: "off" | "text" | "all"; enhInvert: the whole panel inverted.
    val enhDefault: String = "off",
    val enhInvert: Boolean = false,
    val enhDark: Int = 0,                // device-wide darkness 0..100 (gamma on every update; the stock reader's dark color enhancement)
    val enhGrayPct: Int = 12,            // advanced: a band with fewer mid-greys than this % counts as text
    val enhRules: List<EnhRule> = emptyList(),
    // Physical buttons (the volume rocker). Read by the bridge, which grabs the rocker and re-emits
    // the chosen key through a virtual keyboard.
    val btnRules: List<BtnRule> = emptyList(),
    val btnHoldMs: Int = 600,
    val btnRepeatDelayMs: Int = 500,
    val btnRepeatMs: Int = 250,
    val btnReverse: Boolean = false,
    val btnFollowRotation: Boolean = true,
    val btnGuardMs: Int = 0,
    val volumePanel: Boolean = true,     // volume presses open our VolumeActivity rather than Android's dialog
    // Reading and scrolling (the scroll actions are gestures by our accessibility service)
    val scrollPct: Int = 85,             // one screenful = this much of the visible height (the rest is overlap)
    val scrollHeaderPx: Int = 0,
    val scrollFooterPx: Int = 0,
    val scrollButtons: Boolean = false,  // onscreen up/down arrows from the accessibility service
    val scrollApps: Map<String, Int> = emptyMap(),   // per-app screenful percentage
    val cleanAfterIme: Int = 1,          // 0 never, 1 after residue, 2 always
    val pageHoldMs: Int = 300,           // the bridge freezes the panel this long after a commanded page turn, then paints once (EinkBro's page jump, for every app)
    val tapZones: Boolean = false,       // tap the left / right edge to page (accessibility overlay)
    val dragSettleApps: List<String> = emptyList(),   // apps whose drags paint only once settled (drag=<pkg>:settle)
    // Adaptive Refresh per app (2026-11-04): package -> off|auto|speed|balanced|quality, the bridge's engine_app=<pkg>:<goal>;
    // an app with none follows the device's choice
    val adaptiveApps: Map<String, String> = emptyMap(),
    // An app's own frontlight (2026-11-04): package -> (cold, warm) 0..32, the bridge's light_app=<pkg>:<cold>:<warm>
    val lightApps: Map<String, Pair<Int, Int>> = emptyMap(),
    // The scope E-Ink Settings' main page is editing while it is open ("" when closed): its light shows there
    val lightEdit: String = "",
    val presetOf: Map<String, String> = emptyMap(),  // scope -> preset name last applied (display only)
    val profiles: List<Profile> = emptyList(),       // user-named profiles
) {
    /** The bridge's engine_mode for this choice: adaptive carries the goal, off is observe (telemetry) or disabled, safe pins the baseline. */
    fun engineMode(): String = when { engineSafe -> "safe"; adaptive in ADAPTIVE_GOALS -> "adaptive"; engineTelemetry -> "observe"; else -> "disabled" }
    fun serialize(): String = buildString {
        appendLine("# written by E-Ink Settings; the bridge reloads this within a second")
        appendLine("mode=${mode.key}")
        appendLine("settle_ms=$settleMs")
        appendLine("full_every=$fullEvery")
        appendLine("cold=$cold")
        appendLine("warm=$warm")
        appendLine("animate=${if (animate) 1 else 0}")
        appendLine("live=${if (live) 1 else 0}")
        appendLine("idle_clean_s=$idleCleanS")
        appendLine("clean_on_switch=$cleanOnSwitch")   // 0 = never, 1 = only after two-tone residue, 2 = every switch
        appendLine("bold_text=$boldText")
        appendLine("high_contrast=${if (highContrast) 1 else 0}")
        appendLine("pics_theme=${if (picturesFollowTheme) 1 else 0}")
        appendLine("off_pics_theme=${if (offPicturesFollowTheme) 1 else 0}")
        appendLine("adb_root=${if (adbRoot) 1 else 0}")
        appendLine("bands=8")
        appendLine("burst_ms=150")
        appendLine("pen=1")
        appendLine("ink=${if (penFast) 1 else 0}")
        appendLine("ink_w=$penNib")
        appendLine("pen_gate_ms=$penGateMs")
        appendLine("plot_tile=$penTile")
        appendLine("worker=${if (penWorker) 1 else 0}")
        if (penWave >= 0) appendLine("wave_pen=$penWave")
        appendLine("cover_close=${if (coverClose) 1 else 0}")
        appendLine("deep_sleep_min=$deepSleepMin")   // the bridge's deep sleep: minutes asleep before it, 0 = never
        appendLine("off_after_min=$offAfterMin")     // the bridge turns the device off after this many minutes asleep, 0 = never
        appendLine("sleep_fast=${if (sleepFast) 1 else 0}")   // the bridge's deep sleep seconds after the sleep screen, not minutes
        appendLine("engine_mode=${engineMode()}")
        if (adaptive in ADAPTIVE_GOALS) appendLine("engine_goal=$adaptive")   // no line when off: the bridge's default goal is auto, and Off + Safe baseline must read back as Off
        appendLine("cover_open=${if (coverOpen) 1 else 0}")
        appendLine("cover_open_any=${if (coverOpenAny) 1 else 0}")
        appendLine("cover_delay_ms=$coverDelayMs")
        appendLine("cover_skip_lock=${if (coverSkipLock) 1 else 0}")
        appendLine("cover_home=${if (coverHome) 1 else 0}")
        appendLine("skip_swipe=${if (skipSwipe) 1 else 0}")
        if (coverApp.isNotBlank()) appendLine("cover_app=$coverApp")
        if (powerApp.isNotBlank()) appendLine("power_app=$powerApp")
        appendLine("enh_default=$enhDefault")
        appendLine("enh_invert=${if (enhInvert) 1 else 0}")
        appendLine("enh_dark=$enhDark")
        appendLine("enh_gray_pct=$enhGrayPct")
        enhRules.sortedBy { it.key }.forEach { appendLine("enh=${it.key}:${it.spec()}") }
        apps.sortedBy { it.pkg }.forEach { appendLine("app=${it.pkg}:${it.mode.key}") }
        btnRules.sortedWith(compareBy({ it.scope }, { it.slot })).forEach { appendLine("btn=${it.scope}:${it.slot}=${it.action}") }
        appendLine("btn_hold_ms=$btnHoldMs"); appendLine("btn_repeat_delay_ms=$btnRepeatDelayMs"); appendLine("btn_repeat_ms=$btnRepeatMs")
        appendLine("btn_reverse=${if (btnReverse) 1 else 0}"); appendLine("btn_follow_rotation=${if (btnFollowRotation) 1 else 0}")
        appendLine("btn_guard_ms=$btnGuardMs")
        appendLine("volume_panel=${if (volumePanel) 1 else 0}")
        appendLine("scroll_pct=$scrollPct"); appendLine("scroll_header_px=$scrollHeaderPx"); appendLine("scroll_footer_px=$scrollFooterPx")
        appendLine("scroll_buttons=${if (scrollButtons) 1 else 0}")
        scrollApps.toSortedMap().forEach { (k, v) -> appendLine("scroll=$k:$v") }
        appendLine("clean_after_ime=$cleanAfterIme")
        appendLine("page_hold_ms=$pageHoldMs"); appendLine("tap_zones=${if (tapZones) 1 else 0}")
        dragSettleApps.sorted().forEach { appendLine("drag=$it:settle") }
        adaptiveApps.toSortedMap().forEach { (k, v) -> appendLine("engine_app=$k:$v") }
        lightApps.toSortedMap().forEach { (k, v) -> appendLine("light_app=$k:${v.first}:${v.second}") }
        if (lightEdit.isNotEmpty()) appendLine("light_edit=$lightEdit")
        presetOf.toSortedMap().forEach { (k, v) -> appendLine("preset=$k:$v") }
        profiles.forEach { appendLine("profile=${it.name}:${it.spec()}") }
        extra.forEach { appendLine(it) }
    }

    companion object {
        fun parse(text: String): Config {
            var c = Config()
            var pendingGoal: String? = null   // engine_goal read before engine_mode=adaptive
            val apps = mutableListOf<AppMode>()
            val enhRules = mutableListOf<EnhRule>()
            val btn = mutableListOf<BtnRule>(); val dragSettle = mutableListOf<String>(); val adaptiveApps = mutableMapOf<String, String>(); val lightApps = mutableMapOf<String, Pair<Int, Int>>(); val scrollApps = mutableMapOf<String, Int>(); val presetOf = mutableMapOf<String, String>(); val profiles = mutableListOf<Profile>()
            val extra = mutableListOf<String>()
            text.lineSequence().forEach { raw ->
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) return@forEach
                val eq = line.indexOf('=')
                if (eq < 0) return@forEach
                val k = line.substring(0, eq)
                val v = line.substring(eq + 1)
                when (k) {
                    "mode" -> c = c.copy(mode = Mode.fromKey(v))
                    // Clamps match the sliders on screen. They used to be wider, so a value set from
                    // the override file pinned the thumb at the max and was silently written back
                    // down to the slider's maximum the next time anything was touched.
                    "settle_ms" -> v.toIntOrNull()?.let { c = c.copy(settleMs = it.coerceIn(60, 600)) }
                    "full_every" -> v.toIntOrNull()?.let { c = c.copy(fullEvery = it.coerceIn(-1, 50)) }
                    "live" -> c = c.copy(live = v.trim() != "0")
                    "idle_clean_s" -> v.toIntOrNull()?.let { c = c.copy(idleCleanS = it.coerceIn(0, 60)) }
                    "clean_on_switch" -> v.toIntOrNull()?.let { c = c.copy(cleanOnSwitch = it.coerceIn(0, 2)) }
                    // 1 is what earlier builds wrote for bold; anything above 1 is the weight adjustment itself
                    "bold_text" -> v.trim().toIntOrNull()?.let { c = c.copy(boldText = when { it <= 0 -> 0; it == 1 -> 300; else -> it.coerceAtMost(300) }) }
                    "high_contrast" -> c = c.copy(highContrast = v.trim() == "1")
                    "pics_theme" -> c = c.copy(picturesFollowTheme = v.trim() == "1")
                    "off_pics_theme" -> c = c.copy(offPicturesFollowTheme = v.trim() != "0")
                    "adb_root" -> c = c.copy(adbRoot = v.trim() != "0")
                    "cold" -> v.toIntOrNull()?.let { c = c.copy(cold = it.coerceIn(0, 32)) }
                    "warm" -> v.toIntOrNull()?.let { c = c.copy(warm = it.coerceIn(0, 32)) }
                    "animate" -> c = c.copy(animate = v.trim() != "0")
                    "ink" -> c = c.copy(penFast = v.trim() == "1")
                    "ink_w" -> v.toIntOrNull()?.let { c = c.copy(penNib = it.coerceIn(1, 12)) }
                    "pen_gate_ms" -> v.toIntOrNull()?.let { c = c.copy(penGateMs = it.coerceIn(80, 600)) }
                    "plot_tile" -> v.toIntOrNull()?.let { c = c.copy(penTile = it.coerceIn(16, 128)) }
                    // -1 was written by earlier builds and meant "the default fast one". That is
                    // now A2, so map it across rather than leaving the picker with nothing selected.
                    "wave_pen" -> v.toIntOrNull()?.let { c = c.copy(penWave = if (it < 0) 4 else it) }
                    "worker" -> c = c.copy(penWorker = v.trim() == "1")
                    "cover_close" -> c = c.copy(coverClose = v.trim() != "0")
                    "deep_sleep_min" -> v.trim().toIntOrNull()?.let { c = c.copy(deepSleepMin = it.coerceIn(0, SleepTimes.MAX)) }
                    "off_after_min" -> v.trim().toIntOrNull()?.let { c = c.copy(offAfterMin = it.coerceIn(0, SleepTimes.MAX)) }
                    "sleep_fast" -> c = c.copy(sleepFast = v.trim() == "1")
                    "engine_mode" -> c = when (v.trim()) {
                        "disabled" -> c.copy(adaptive = "off", engineTelemetry = false, engineSafe = false)
                        "observe" -> c.copy(adaptive = "off", engineTelemetry = true, engineSafe = false)
                        "safe" -> c.copy(engineSafe = true, engineTelemetry = true)
                        "adaptive" -> c.copy(adaptive = pendingGoal ?: if (c.adaptive in ADAPTIVE_GOALS) c.adaptive else "auto", engineTelemetry = true, engineSafe = false)
                        else -> c
                    }
                    "engine_goal" -> v.trim().let { g -> if (g in ADAPTIVE_GOALS) { if (c.adaptive in ADAPTIVE_GOALS || c.engineSafe) c = c.copy(adaptive = g) else pendingGoal = g } }
                    "cover_open" -> c = c.copy(coverOpen = v.trim() != "0")
                    "cover_open_any" -> c = c.copy(coverOpenAny = v.trim() == "1")
                    "cover_delay_ms" -> v.toIntOrNull()?.let { c = c.copy(coverDelayMs = it.coerceIn(0, 10_000)) }
                    "cover_skip_lock" -> c = c.copy(coverSkipLock = v.trim() == "1")
                    "cover_home" -> c = c.copy(coverHome = v.trim() == "1")
                    "skip_swipe" -> c = c.copy(skipSwipe = v.trim() == "1")
                    "cover_app" -> c = c.copy(coverApp = v.trim())
                    "power_app" -> c = c.copy(powerApp = v.trim())
                    "enh_default" -> EnhRule.parseSpec(v.trim())?.let { (e, inv, _) -> c = c.copy(enhDefault = e, enhInvert = c.enhInvert || inv) }
                    "enh_invert" -> c = c.copy(enhInvert = v.trim() == "1")
                    "enh_gray_pct" -> v.toIntOrNull()?.let { c = c.copy(enhGrayPct = it.coerceIn(1, 60)) }
                    "enh_dark" -> v.toIntOrNull()?.let { c = c.copy(enhDark = it.coerceIn(0, 100)) }
                    "enh" -> {
                        val colon = v.indexOf(':')
                        if (colon > 0) EnhRule.parseSpec(v.substring(colon + 1).trim())?.let { sp -> enhRules += EnhRule(v.substring(0, colon).trim(), sp.enh, sp.invert, sp.weight, sp.dark) }
                    }
                    "enh_trial" -> {}   // a 6-second preview request; never persisted
                    "btn" -> { val c = v.indexOf(':'); val e = if (c > 0) v.indexOf('=', c) else -1; if (c > 0 && e > c) btn += BtnRule(v.substring(0, c), v.substring(c + 1, e), v.substring(e + 1).trim()) }
                    "btn_hold_ms" -> v.toIntOrNull()?.let { c = c.copy(btnHoldMs = it.coerceIn(200, 2000)) }
                    "btn_repeat_delay_ms" -> v.toIntOrNull()?.let { c = c.copy(btnRepeatDelayMs = it.coerceIn(100, 2000)) }
                    "btn_repeat_ms" -> v.toIntOrNull()?.let { c = c.copy(btnRepeatMs = it.coerceIn(80, 1500)) }
                    "btn_reverse" -> c = c.copy(btnReverse = v.trim() == "1")
                    "btn_follow_rotation" -> c = c.copy(btnFollowRotation = v.trim() != "0")
                    "btn_guard_ms" -> v.toIntOrNull()?.let { c = c.copy(btnGuardMs = it.coerceIn(0, 300)) }
                    "volume_panel" -> c = c.copy(volumePanel = v.trim() != "0")
                    "scroll_clean" -> {}   // retired key (btn_double and btn_double_ms are still read by the bridge, so they stay as extras)
                    "scroll_pct" -> v.toIntOrNull()?.let { c = c.copy(scrollPct = it.coerceIn(20, 100)) }
                    "scroll_header_px" -> v.toIntOrNull()?.let { c = c.copy(scrollHeaderPx = it.coerceIn(0, 600)) }
                    "scroll_footer_px" -> v.toIntOrNull()?.let { c = c.copy(scrollFooterPx = it.coerceIn(0, 600)) }
                    "scroll_buttons" -> c = c.copy(scrollButtons = v.trim() == "1")
                    "scroll" -> { val colon = v.lastIndexOf(':'); if (colon > 0) v.substring(colon + 1).toIntOrNull()?.let { scrollApps[v.substring(0, colon)] = it.coerceIn(20, 100) } }
                    "clean_after_ime" -> v.toIntOrNull()?.let { c = c.copy(cleanAfterIme = it.coerceIn(0, 2)) }
                    "page_hold_ms" -> v.toIntOrNull()?.let { c = c.copy(pageHoldMs = it.coerceIn(0, 800)) }
                    "tap_zones" -> c = c.copy(tapZones = v.trim() == "1")
                    "engine_app" -> { val colon = v.lastIndexOf(':'); if (colon > 0) v.substring(colon + 1).trim().let { g -> if (g == "off" || g in ADAPTIVE_GOALS) adaptiveApps[v.substring(0, colon)] = g } }
                    "light_app" -> { val p = v.split(':'); if (p.size >= 3) { val cc = p[p.size - 2].toIntOrNull(); val ww = p[p.size - 1].toIntOrNull(); if (cc != null && ww != null) lightApps[p.dropLast(2).joinToString(":")] = cc.coerceIn(0, 32) to ww.coerceIn(0, 32) } }
                    "light_edit" -> c = c.copy(lightEdit = v.trim())
                    "drag" -> { val colon = v.lastIndexOf(':'); if (colon > 0 && v.substring(colon + 1) == "settle") dragSettle += v.substring(0, colon) }
                    "preset" -> { val colon = v.lastIndexOf(':'); if (colon > 0) presetOf[v.substring(0, colon)] = v.substring(colon + 1) }
                    "profile" -> { val colon = v.indexOf(':'); if (colon > 0) Profile.parse(v.substring(0, colon), v.substring(colon + 1))?.let { profiles += it } }
                    "app" -> {
                        val colon = v.lastIndexOf(':')
                        if (colon > 0) apps += AppMode(v.substring(0, colon), Mode.fromKey(v.substring(colon + 1)))
                    }
                    // serialize() writes these itself; filing them under extra appended another copy on
                    // every save. ink_tile is retired (the bridge parsed it into a dead variable) and
                    // must be dropped here too, or it would be preserved forever as an extra line.
                    "bands", "burst_ms", "pen", "ink_tile" -> {}
                    else -> extra += line
                }
            }
            pendingGoal?.let { g -> if (c.adaptive in ADAPTIVE_GOALS || c.engineSafe) c = c.copy(adaptive = g) }
            return c.copy(apps = apps, enhRules = enhRules, extra = extra, btnRules = btn, dragSettleApps = dragSettle, adaptiveApps = adaptiveApps, lightApps = lightApps, scrollApps = scrollApps, presetOf = presetOf, profiles = profiles)
        }
    }
}

/** An app's mode when it has no rule of its own: BookedReader reads (the display service does the same, reading_pkg). */
private fun Config.defaultModeFor(pkg: String): Mode = if (pkg == READER_PKG) Mode.READING else mode
const val READER_PKG = "com.bookedos.reader"

/** The per-scope view the screens edit: "*" is the device default, anything else a package. */
data class ScopeSettings(val mode: Mode, val enh: String, val invert: Boolean, val weight: Int, val scrollPct: Int, val overridden: Boolean, val dark: Int = 0)

fun Config.scope(pkg: String): ScopeSettings {
    if (pkg == "*") return ScopeSettings(mode, enhDefault, enhInvert, if (boldText > 0) boldText else -1, scrollPct, false, enhDark)
    val am = apps.firstOrNull { it.pkg == pkg }; val r = enhRules.firstOrNull { it.key == pkg }
    return ScopeSettings(am?.mode ?: defaultModeFor(pkg), r?.enh ?: enhDefault, r?.invert ?: enhInvert, r?.weight ?: -1, scrollApps[pkg] ?: scrollPct, am != null || r != null || scrollApps.containsKey(pkg) || btnRules.any { it.scope == pkg } || pkg in dragSettleApps || adaptiveApps.containsKey(pkg) || lightApps.containsKey(pkg), r?.dark?.takeIf { it >= 0 } ?: enhDark)
}
fun Config.withScopeMode(pkg: String, m: Mode) = if (pkg == "*") copy(mode = m) else copy(apps = apps.filterNot { it.pkg == pkg } + AppMode(pkg, m))
fun Config.withScopeEnh(pkg: String, enh: String? = null, invert: Boolean? = null, weight: Int? = null, dark: Int? = null): Config {
    if (pkg == "*") return copy(enhDefault = enh ?: enhDefault, enhInvert = invert ?: enhInvert, boldText = weight?.let { if (it > 0) it else 0 } ?: boldText, enhDark = dark ?: enhDark)
    val cur = enhRules.firstOrNull { it.key == pkg } ?: EnhRule(pkg, enhDefault, enhInvert, -1)
    val n = cur.copy(enh = enh ?: cur.enh, invert = invert ?: cur.invert, weight = weight ?: cur.weight, dark = dark ?: cur.dark)
    return copy(enhRules = enhRules.filterNot { it.key == pkg } + n)
}
fun Config.withScopeScroll(pkg: String, pct: Int) = if (pkg == "*") copy(scrollPct = pct) else copy(scrollApps = scrollApps + (pkg to pct))
fun Config.withScopeBtn(pkg: String, slot: String, action: String?): Config {
    val rest = btnRules.filterNot { it.scope == pkg && it.slot == slot }
    return copy(btnRules = if (action == null) rest else rest + BtnRule(pkg, slot, action))
}
fun Config.btnAction(pkg: String, slot: String): String =
    btnRules.firstOrNull { it.scope == pkg && it.slot == slot }?.action
        ?: (if (pkg != "*") btnRules.firstOrNull { it.scope == "*" && it.slot == slot }?.action else null)
        ?: BtnActions.defaults[slot] ?: "none"
fun Config.applyProfile(pkg: String, p: Profile): Config =
    withScopeMode(pkg, p.mode).withScopeEnh(pkg, p.enh, p.invert, p.weight).copy(presetOf = presetOf + (pkg to p.name))
/** Everything one app carries, removed: back to the device defaults. */
fun Config.resetScope(pkg: String) = copy(apps = apps.filterNot { it.pkg == pkg }, enhRules = enhRules.filterNot { it.pkg == pkg },
    scrollApps = scrollApps - pkg, btnRules = btnRules.filterNot { it.scope == pkg }, presetOf = presetOf - pkg, dragSettleApps = dragSettleApps - pkg, adaptiveApps = adaptiveApps - pkg, lightApps = lightApps - pkg)
/** The light [pkg] shows: its own, or the device's. */
fun Config.lightOf(pkg: String): Pair<Int, Int> = lightApps[pkg] ?: (cold to warm)
/** A new light for [pkg]: an app gets one of its own, the device's sliders set the device's. */
fun Config.withLight(pkg: String, c: Int = lightOf(pkg).first, w: Int = lightOf(pkg).second): Config =
    if (pkg == "*") copy(cold = c, warm = w) else copy(lightApps = lightApps + (pkg to (c.coerceIn(0, 32) to w.coerceIn(0, 32))))
/** The scope whose light is showing now, from the bridge's state file: an app with its own light, else "*". */
fun shownLightScope(ctx: Context): String = try { Store.file(ctx, "state").readLines().firstOrNull { it.startsWith("light_own=") }?.substringAfter('=')?.trim()?.ifEmpty { null } ?: "*" } catch (_: Exception) { "*" }
/** A light change from a panel over [pkg]: the app's own when it has one, else the device's. */
fun Config.withShownLight(pkg: String, c: Int = lightOf(pkg).first, w: Int = lightOf(pkg).second): Config =
    withLight(if (lightApps.containsKey(pkg)) pkg else "*", c, w)
/** Holding a light tile: the light showing now (scope [shown]) becomes [pkg]'s own. */
fun Config.lightSavedFor(pkg: String, shown: String): Config { val (c, w) = lightOf(shown); return withLight(pkg, c, w) }
fun Config.profileOf(pkg: String): Profile { val s = scope(pkg); return Profile(presetOf[pkg] ?: "Custom", s.mode, s.enh, s.invert, s.weight) }

object ConfigStore {
    private const val NAME = "epd.conf"
    const val SYSTEM_DEFAULT = "/system/etc/booxos/epd.conf.default"
    const val EXPORT_HEADER = "# epdsettings-export v1"
    /** Snapshots of the config before each change, newest first; 12 kept. */
    fun history(ctx: Context): List<File> = (Store.dir(ctx).listFiles { f -> f.name.startsWith("hist-") && f.name.endsWith(".conf") } ?: emptyArray()).sortedByDescending { it.name }
    private fun snapshot(ctx: Context) {
        try {
            val f = file(ctx); if (!f.exists()) return
            val now = System.currentTimeMillis()
            val last = history(ctx).firstOrNull()
            if (last != null && last.readText() == f.readText()) return
            if (last != null && now - last.name.removePrefix("hist-").removeSuffix(".conf").toLong() < 3000) return   // one snapshot per burst of slider moves
            f.copyTo(File(Store.dir(ctx), "hist-$now.conf"))
            history(ctx).drop(12).forEach { it.delete() }
        } catch (_: Exception) {}
    }
    fun rollback(ctx: Context, snap: File): Boolean = try { save(ctx, Config.parse(snap.readText())); true } catch (_: Exception) { false }
    fun exportText(ctx: Context): String = "$EXPORT_HEADER device=${android.os.Build.MODEL} app=${try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName } catch (_: Exception) { "?" }} at=${System.currentTimeMillis()}\n" + load(ctx).serialize()

    fun file(ctx: Context): File = Store.file(ctx, NAME)
    /** A fresh install (2026-11-14, the official image) starts from the system's tuned defaults, the same file
     *  booxboot.sh seeds the display service with, not from this class's own defaults. */
    private fun migrate(ctx: Context) {
        try {
            val f = file(ctx); if (f.exists()) return
            File(SYSTEM_DEFAULT).takeIf { it.canRead() }?.copyTo(f)
        } catch (_: Exception) {}
    }

    fun load(ctx: Context): Config {
        migrate(ctx)
        val f = file(ctx)
        val c = if (f.exists()) Config.parse(f.readText()) else Config()
        return adoptLight(ctx, c)
    }

    /** The light is driven by Android's backlight as well as by this app (Kindle's own slider, the
     *  system slider), so the saved cold= can be stale. The bridge publishes the real level in its
     *  state file; sliders start there and every save carries it, so the bar never disagrees with
     *  the light. Ignored while the screen is off (the bridge reports 0 then). */
    private fun adoptLight(ctx: Context, c: Config): Config = try {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        if (!pm.isInteractive) c else {
            val st = Store.file(ctx, "state").readLines().associate { it.substringBefore('=') to it.substringAfter('=', "") }
            val cold = st["cold"]?.toIntOrNull(); val warm = st["warm"]?.toIntOrNull()
            val own = st["light_own"].orEmpty()
            var out = c
            if (own.isNotEmpty()) {   /* an app's own light is showing: it is that app's level, not the device's */
                if (cold != null && warm != null && c.lightApps.containsKey(own) && cold in 0..32 && warm in 0..32) out = c.copy(lightApps = c.lightApps + (own to (cold to warm)))
            } else {
                if (cold != null && cold in 0..32) out = out.copy(cold = cold)
                if (warm != null && warm in 0..32) out = out.copy(warm = warm)
            }
            out
        }
    } catch (_: Exception) { c }

    /** Save plus a one-shot preview line the bridge honours for 6 seconds (never read back). */
    fun saveWithTrial(ctx: Context, c: Config, spec: String) {
        try {
            val f = file(ctx); f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, "$NAME.tmp")
            tmp.writeText(c.serialize() + "enh_trial=$spec;${System.currentTimeMillis() / 1000}\n")
            if (!tmp.renameTo(f)) { f.writeText(c.serialize()); tmp.delete() }
        } catch (e: Exception) { android.util.Log.w("EpdConfig", "trial save failed", e) }
    }

    fun save(ctx: Context, c: Config) {
        snapshot(ctx)
        // Unguarded, this ran straight out of a Compose onValueChange: an IOException would kill the
        // app mid-drag, and an ignored renameTo result meant a setting could vanish with no sign.
        try {
            val f = file(ctx)
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, "$NAME.tmp")
            tmp.writeText(c.serialize())
            if (!tmp.renameTo(f)) { f.writeText(c.serialize()); tmp.delete() }
        } catch (e: Exception) { android.util.Log.w("EpdConfig", "config save failed", e) }
    }
}

/**
 * How long the device is asleep before deep sleep, or before it turns itself off (2026-10-04: "allow end user to
 * dictate the length of time for deep sleep. also add turn off option as well, with length of time customizable"): the
 * stops of the two stepped sliders, in minutes, and how a time reads.
 */
object SleepTimes {
    val DEEP = listOf(5, 15, 30, 60, 120, 240, 480, 720)
    val OFF = listOf(30, 60, 120, 240, 480, 720, 1440, 2880, 4320)
    const val DEEP_DEFAULT = 30
    const val OFF_DEFAULT = 240
    const val MAX = 7 * 24 * 60

    fun label(min: Int): String = when {
        min <= 0 -> "off"
        min % 1440 == 0 -> (min / 1440).let { if (it == 1) "1 day" else "$it days" }
        min % 60 == 0 -> "${min / 60} h"
        min > 60 -> "${min / 60} h ${min % 60} min"
        else -> "$min min"
    }

    /** The stop nearest [min]: a time set by hand that is not a stop shows at the nearest one. */
    fun index(stops: List<Int>, min: Int): Int = stops.indices.minByOrNull { kotlin.math.abs(stops[it] - min) } ?: 0
}

