// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.epdsettings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigTest {
    @Test
    fun adaptiveModeKeepsTheSavedProfile() {
        val original = "refresh_profile=experimental\nstock_other=regal\nstock_app=com.android.launcher3:auto\n# keep\n"
        val before = Config.parse(original)
        val on = before.copy(adaptiveMode = true)
        val enabled = Config.replaceStockLines(original, on)
        assertEquals(on, Config.parse(enabled))
        assertTrue(Config.parse(on.serialize()).adaptiveMode)
        assertTrue(Config.parse(Config.keepStockLines(enabled, before.serialize())).adaptiveMode)
        assertEquals(before, Config.parse(Config.replaceStockLines(enabled, before)))
        assertFalse(Config.parse("adaptive_mode=yes\n").adaptiveMode)
    }
    @Test
    fun roundTrip() {
        val c = Config(mode = Mode.FAST, settleMs = 250, fullEvery = 7, warm = 12, cold = 20,
            apps = listOf(AppMode("com.android.chrome", Mode.A2), AppMode("com.google.android.apps.books", Mode.REGAL)))
        val back = Config.parse(c.serialize())
        assertEquals(c.copy(apps = c.apps.sortedBy { it.pkg }), back)
    }

    @Test
    fun defaultsAndClamping() {
        val c = Config.parse("mode=bogus\nsettle_ms=5\nfull_every=999\nwarm=-3\n# comment\njunk line\n")
        assertEquals(Mode.QUALITY, c.mode)
        assertEquals(60, c.settleMs)
        // 50: the parse clamp matches the slider on screen (0..50), and -1 is the one value below it,
        // "never", which only the Manual refresh switch writes.
        assertEquals(50, c.fullEvery)
        assertEquals(-1, Config.parse("full_every=-1\n").fullEvery)
        assertEquals(-1, Config.parse("full_every=-7\n").fullEvery)
        assertEquals(0, c.warm)
        assertTrue(c.apps.isEmpty())
    }

    @Test
    fun bridgeKeysPresent() {
        val text = Config().serialize()
        for (k in listOf("mode=", "settle_ms=", "full_every=", "cold=", "warm=", "animate=")) assertTrue(k, text.contains("\n$k"))
    }

    /**
     * clean_on_switch was a Boolean here, so 2 ("flash on every switch", which is the bridge's own
     * default) could never be written from this app at all, and reading a 2 back yielded true and
     * rewrote 1. The setting was silently demoted and could not be restored from the settings screen.
     */
    @Test
    fun cleanOnSwitchKeepsAllThreeStates() {
        assertEquals(0, Config.parse("clean_on_switch=0\n").cleanOnSwitch)
        assertEquals(1, Config.parse("clean_on_switch=1\n").cleanOnSwitch)
        assertEquals(2, Config.parse("clean_on_switch=2\n").cleanOnSwitch)
        assertEquals(2, Config.parse(Config(cleanOnSwitch = 2).serialize()).cleanOnSwitch)
        assertEquals(2, Config.parse("clean_on_switch=9\n").cleanOnSwitch)   // clamped, not dropped
    }

    /**
     * bold_text carries the font weight adjustment itself (150 = Medium, 300 = Bold), so Medium can be
     * chosen at the device scope and read back. 1 is what earlier builds wrote for bold.
     */
    @Test
    fun boldTextRoundTripsTheWeight() {
        val c = Config(boldText = 150)
        assertTrue(c.serialize().contains("\nbold_text=150\n"))
        assertEquals(150, Config.parse(c.serialize()).boldText)
        assertEquals(150, Config.parse(c.serialize()).scope("*").weight)
        assertEquals(300, Config.parse("bold_text=1\n").boldText)
        assertEquals(0, Config.parse("bold_text=0\n").boldText)
        assertEquals(150, Config().withScopeEnh("*", weight = 150).boldText)
        assertEquals(0, Config().withScopeEnh("*", weight = -1).boldText)
    }

    @Test
    fun volumePanelAndRetainedButtonKeys() {
        assertEquals(false, Config.parse("volume_panel=0\n").volumePanel)
        assertEquals(true, Config.parse(Config().serialize()).volumePanel)
        val text = Config.parse("btn_double=1\nbtn_double_ms=300\nscroll_clean=1\n").serialize()
        assertTrue(text.contains("btn_double=1")); assertTrue(text.contains("btn_double_ms=300")); assertTrue(!text.contains("scroll_clean"))
    }

    /**
     * The "Largest stroke update" slider used to write ink_tile=, a key the bridge parses into a
     * variable it reads NOWHERE, so the control did nothing at all while the counter beneath it
     * reported the real value and always disagreed with it. It now writes plot_tile=, and a leftover
     * ink_tile= line must be dropped rather than preserved forever as an unknown extra.
     */
    @Test
    fun strokeTileWritesTheKeyTheBridgeReads() {
        val text = Config(penTile = 64).serialize()
        assertTrue("writes plot_tile", text.contains("\nplot_tile=64"))
        assertTrue("no ink_tile", !text.contains("ink_tile="))
        assertEquals(64, Config.parse(text).penTile)
        val stale = Config.parse("ink_tile=400\n")
        assertEquals(32, stale.penTile)                                  // the retired key sets nothing
        assertTrue("ink_tile dropped", !stale.serialize().contains("ink_tile="))
    }

    /** Deep sleep (2026-09-27, its time the user's since 2026-10-04): 30 minutes by default, written as the bridge's minutes key. */
    /** Adaptive Refresh (2026-10-25): off by default, which the bridge sees as observe (telemetry only); a goal makes it adaptive;
     *  the Lab's switches map to disabled and safe; every combination round-trips through the file. */
    @Test fun adaptiveRefreshRoundTrips() {
        val c = Config()
        assertEquals("off", c.adaptive)
        assertTrue(c.serialize().lines().contains("engine_mode=observe"))
        assertTrue("no goal line while off", c.serialize().lines().none { it.startsWith("engine_goal=") })
        for (g in listOf("auto", "speed", "balanced", "quality")) {
            val a = c.copy(adaptive = g)
            assertTrue(a.serialize().lines().contains("engine_mode=adaptive"))
            assertTrue(a.serialize().lines().contains("engine_goal=$g"))
            assertEquals(a, Config.parse(a.serialize()))
        }
        val quiet = c.copy(engineTelemetry = false)
        assertTrue(quiet.serialize().lines().contains("engine_mode=disabled"))
        assertEquals(quiet, Config.parse(quiet.serialize()))
        val safe = c.copy(adaptive = "speed", engineSafe = true)
        assertTrue(safe.serialize().lines().contains("engine_mode=safe"))
        assertEquals(safe, Config.parse(safe.serialize()))
        val offSafe = c.copy(engineSafe = true)
        assertEquals(offSafe, Config.parse(offSafe.serialize()))
        assertEquals("the goal may come first in a hand-edited file", "quality", Config.parse("engine_goal=quality\nengine_mode=adaptive\n").adaptive)
        assertEquals("a goal with no adaptive mode stays off", "off", Config.parse("engine_goal=quality\n").adaptive)
        assertEquals("junk keeps the default", "off", Config.parse("engine_mode=turbo\n").adaptive)
    }

    @Test fun deepSleepTimeIsTheUsersAndRoundTrips() {
        val c = Config()
        assertEquals(30, c.deepSleepMin)
        assertTrue(c.serialize().lines().contains("deep_sleep_min=30"))
        for (m in SleepTimes.DEEP + 0) assertEquals(m, Config.parse(c.copy(deepSleepMin = m).serialize()).deepSleepMin)
        assertEquals("the 09-27 build wrote 30 or 0", 0, Config.parse("deep_sleep_min=0\n").deepSleepMin)
        assertEquals(45, Config.parse("deep_sleep_min=45\n").deepSleepMin)
        assertEquals(SleepTimes.MAX, Config.parse("deep_sleep_min=999999\n").deepSleepMin)
        assertEquals("junk keeps the default", 30, Config.parse("deep_sleep_min=soon\n").deepSleepMin)
    }

    /** Turning off when asleep (2026-10-04): off by default (a new behaviour of the bridge's), the minutes the user's. */
    @Test fun turningOffWhenAsleepIsOffByDefaultAndRoundTrips() {
        val c = Config()
        assertEquals(0, c.offAfterMin)
        assertTrue(c.serialize().lines().contains("off_after_min=0"))
        for (m in SleepTimes.OFF) assertEquals(m, Config.parse(c.copy(offAfterMin = m).serialize()).offAfterMin)
    }

    /** How a time reads on the slider and in the change history, and which stop a time set by hand shows at. */
    @Test fun sleepTimesReadPlainly() {
        assertEquals("off", SleepTimes.label(0))
        assertEquals("5 min", SleepTimes.label(5))
        assertEquals("1 h", SleepTimes.label(60))
        assertEquals("12 h", SleepTimes.label(720))
        assertEquals("1 h 30 min", SleepTimes.label(90))
        assertEquals("1 day", SleepTimes.label(1440))
        assertEquals("3 days", SleepTimes.label(4320))
        assertEquals(2, SleepTimes.index(SleepTimes.DEEP, 30))
        assertEquals("45 minutes shows at the 30 minute stop", 2, SleepTimes.index(SleepTimes.DEEP, 45))
        assertEquals(SleepTimes.DEEP.size - 1, SleepTimes.index(SleepTimes.DEEP, 100_000))
        for (stops in listOf(SleepTimes.DEEP, SleepTimes.OFF)) assertEquals(stops.sorted(), stops)
        assertTrue(SleepTimes.DEEP_DEFAULT in SleepTimes.DEEP && SleepTimes.OFF_DEFAULT in SleepTimes.OFF)
    }

    /** Reading (2026-10-17): BookedReader's mode without a rule, any app's by choice, kept through a save; per-app only. */
    @Test
    fun readingIsTheReadersDefaultAndAnyAppsChoice() {
        val c = Config.parse("mode=fast\n")
        assertEquals(Mode.READING, c.scope(READER_PKG).mode)
        assertEquals(Mode.FAST, c.scope("com.amazon.kindle").mode)
        val k = Config.parse(c.withScopeMode("com.amazon.kindle", Mode.READING).serialize())
        assertEquals(Mode.READING, k.scope("com.amazon.kindle").mode)
        assertTrue(k.serialize().contains("app=com.amazon.kindle:reading"))
        val r = Config.parse(c.withScopeMode(READER_PKG, Mode.FAST).serialize())
        assertEquals("a chosen mode for the reader sticks", Mode.FAST, r.scope(READER_PKG).mode)
        assertTrue(Mode.READING !in Mode.shown)
    }

    // 2026-12-12, the stock refresh profile: saving any setting must not rewrite records the edit did not touch.
    private val shippedDefault = java.io.File("../../tools/epdbridge/epd.conf.default").let { if (it.exists()) it else java.io.File("../../../tools/epdbridge/epd.conf.default") }
    private fun records(text: String) = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toList().sorted()

    @Test
    fun theShippedDefaultSurvivesASaveRecordForRecord() {
        // every record of the shipped file comes back unchanged (a save may add keys the file did not have, as it always has)
        val raw = shippedDefault.readText()
        val out = records(Config.parse(raw).serialize())
        records(raw).forEach { assertTrue("$it kept", it in out) }
    }

    @Test
    fun aHandTunedFileKeepsItsValuesWhenAnotherSettingIsSaved() {
        val raw = "mode=live\nsettle_ms=40\nlive=-1\nbands=4\nburst_ms=90\napp=com.example.video:live\nfull_every=0\nengine_goal=speed\n"
        val edited = Config.parse(raw).let { it.copy(warm = it.warm + 1) }.serialize()
        val after = records(edited)
        listOf("settle_ms=40", "live=-1", "bands=4", "burst_ms=90", "app=com.example.video:live", "full_every=0", "mode=live", "engine_goal=speed").forEach {
            assertTrue("$it kept", it in after)
        }
    }

    @Test
    fun aRealEditStillChangesItsOwnLine() {
        val raw = "settle_ms=900\nlive=-1\n"
        val c = Config.parse(raw)
        val out = records(c.copy(settleMs = 200, live = false).serialize())
        assertTrue("settle_ms=200" in out); assertTrue("live=0" in out)
        assertFalse("settle_ms=900" in out); assertFalse("live=-1" in out)
    }

    // the stock refresh profile (2026-12-12)
    @Test
    fun aFreshInstallStartsInRegalForEveryApp() {
        val c = Config.parse(shippedDefault.readText())
        assertFalse(c.refreshExperimental)
        assertEquals(StockMode.REGAL, c.stockSystem); assertEquals(StockMode.REGAL, c.stockOther); assertTrue(c.stockApps.isEmpty())
        val hd = Config.parse(Config.replaceStockLines(shippedDefault.readText(), c.copy(stockSystem = StockMode.HD, stockOther = StockMode.SPEED)))
        assertEquals("the old defaults chosen on a fresh install are kept", StockMode.HD to StockMode.SPEED, hd.stockSystem to hd.stockOther)
    }

    @Test
    fun fastAndAutoAreSavedForAnAppAndForTheDevice() {
        val out = Config.replaceStockLines("cold=3\n", Config.parse("cold=3\n").copy(stockApps = mapOf("com.example.a" to StockMode.AUTO), stockOther = StockMode.FAST))
        assertTrue("stock_app=com.example.a:auto" in out.lines() && "stock_other=fast" in out.lines())
        val c = Config.parse(out)
        assertEquals(StockMode.FAST, c.stockOther); assertEquals(StockMode.AUTO, c.stockApps["com.example.a"])
    }

    @Test
    fun theModePickedForNowIsReadForItsOwnAppOnly() {
        assertEquals(StockMode.FAST, StockMode.temporary("com.example.a:fast", "com.example.a"))
        assertNull(StockMode.temporary("com.example.a:fast", "com.example.b"))
        assertNull(StockMode.temporary("", "com.example.a")); assertNull(StockMode.temporary(null, "com.example.a"))
    }

    @Test
    fun noProfileKeyMeansStockAndItsDefaults() {
        val c = Config.parse("cold=3\n")   // a device set up before 2026-12-15 keeps what it had
        assertFalse(c.refreshExperimental)
        assertEquals(StockMode.HD, c.stockSystem); assertEquals(StockMode.SPEED, c.stockOther)
        assertEquals(20, c.stockGcTaps); assertTrue(c.stockDragSpeed); assertTrue(c.stockApps.isEmpty())
    }

    @Test
    fun stockRecordsRoundTripAndRegalIsASystemDefaultToo() {
        val c = Config.parse("refresh_profile=experimental\nstock_system=regal\nstock_other=regal\nstock_gc_taps=99\nstock_drag_speed=0\nstock_app=com.example.a:hd\nstock_app=com.example.b:bogus\n")
        assertTrue(c.refreshExperimental)
        assertEquals(StockMode.REGAL, c.stockSystem); assertEquals(StockMode.REGAL, c.stockOther)
        assertEquals(50, c.stockGcTaps); assertFalse(c.stockDragSpeed)
        assertEquals(mapOf("com.example.a" to StockMode.HD), c.stockApps)
        assertTrue("an unknown stock mode is kept as its raw line", "stock_app=com.example.b:bogus" in c.extra)
        assertEquals(c, Config.parse(c.serialize()))
    }

    @Test
    fun theSwitchOnALegacyFileAddsOneLineAndTouchesNothingElse() {
        val raw = shippedDefault.readText()
        val on = Config.replaceStockLines(raw, Config.parse(raw).copy(refreshExperimental = true))
        assertEquals("only the profile line is added, every other byte as it was", raw + "refresh_profile=experimental\n", on)
        val off = Config.replaceStockLines(on, Config.parse(on).copy(refreshExperimental = false))
        assertEquals("back to stock: the line now says stock, in place", raw + "refresh_profile=stock\n", off)
        assertEquals("nothing to change, nothing written", off, Config.replaceStockLines(off, Config.parse(off)))
    }

    @Test
    fun stockEditsKeepCrlfIndentationAndALastLineWithoutNewline() {
        val raw = "mode=fast\r\n refresh_profile=experimental\r\nstock_app=com.example.a:hd\r\nwarm=3"
        val c = Config.parse(raw)
        assertFalse("an indented line is not a record, for the bridge or for us", c.refreshExperimental)
        val out = Config.replaceStockLines(raw, c.copy(stockApps = mapOf("com.example.a" to StockMode.SPEED)))
        assertEquals("mode=fast\r\n refresh_profile=experimental\r\nstock_app=com.example.a:speed\r\nwarm=3", out)
        val removed = Config.replaceStockLines(out, Config.parse(out).copy(stockApps = emptyMap()))
        assertEquals("mode=fast\r\n refresh_profile=experimental\r\nwarm=3", removed)
        assertFalse("a whole save does not turn the indented line into a record", Config.keepStockLines(raw, "mode=fast\n").lines().contains("refresh_profile=experimental"))
    }

    @Test
    fun untouchedStockRecordsKeepTheirSpellingDuplicatesAndLineEndings() {
        val raw = "stock_gc_taps=020\r\nstock_other=hd\nstock_other=speed\nrefresh_profile=stock\n"
        assertEquals("nothing to change: not a byte", raw, Config.replaceStockLines(raw, Config.parse(raw)))
        val out = Config.replaceStockLines(raw, Config.parse(raw).copy(refreshExperimental = true))
        assertEquals("stock_gc_taps=020\r\nstock_other=hd\nstock_other=speed\nrefresh_profile=experimental\n", out)
        val whole = Config.keepStockLines(raw, "cold=4\n")
        assertTrue("a whole save keeps each stock line as it was, its CR included", whole.contains("stock_gc_taps=020\r\n") && whole.contains("stock_other=hd\nstock_other=speed\n"))
    }

    @Test
    fun stockValuesReadAsTheBridgeReadsThem() {
        assertFalse("00 is a number, and zero", Config.parse("stock_drag_speed=00\n").stockDragSpeed)
        assertTrue("not a number but not empty: on", Config.parse("stock_drag_speed=yes\n").stockDragSpeed)
        assertTrue("empty: the default", Config.parse("stock_drag_speed=\n").stockDragSpeed)
        assertEquals("out of range is pinned, as strtol then the clamp", 50, Config.parse("stock_gc_taps=99999999999999999999\n").stockGcTaps)
        assertEquals("a malformed number is ignored", 20, Config.parse("stock_gc_taps=1x\n").stockGcTaps)
        assertEquals("spaces around the value are the bridge's too", StockMode.REGAL, Config.parse("stock_app= com.example.a:regal \n").stockApps["com.example.a"])
        val long = "a." + "b".repeat(126)   // 128 characters: longer than the bridge's front-app name
        assertNull(Config.parse("stock_app=$long:hd\n").stockApps[long])
        val ok = "a." + "b".repeat(125)     // 127: matched
        assertEquals(StockMode.HD, Config.parse("stock_app=$ok:hd\n").stockApps[ok])
    }

    @Test
    fun aRuleIsNotAddedPastTheBridgesTable() {
        val full = (0 until Config.STOCK_APPS_MAX).joinToString("") { "stock_app=com.example.p$it:hd\n" }
        val c = Config.parse(full)
        val out = Config.replaceStockLines(full, c.copy(stockApps = c.stockApps + ("com.example.new" to StockMode.SPEED)))
        assertEquals(full, out)
        val changed = Config.replaceStockLines(full, c.copy(stockApps = c.stockApps + ("com.example.p3" to StockMode.SPEED)))
        assertTrue("an app already in the table can still change", "stock_app=com.example.p3:speed" in changed.lines())
    }

    @Test
    fun aRuleBeyondTheBridgesTableIsNotShownAsApplied() {
        val raw = (0..Config.STOCK_APPS_MAX).joinToString("") { "stock_app=com.example.p$it:hd\n" }
        assertEquals(Config.STOCK_APPS_MAX, Config.parse(raw).stockApps.size)
    }

    // whole saves are a three-way merge (2026-12-12)
    @Test
    fun aChangeMadeElsewhereSurvivesASaveFromAScreenOpenedBefore() {
        val base = "warm=5\ncold=4\nlight_app=com.example.a:1:2\n"
        val screen = Config.parse(base)                                     // the panel, opened
        val theirs = "warm=5\ncold=4\nlight_app=com.example.a:9:9\n"     // the rocker changed the app's light meanwhile
        val out = Config.merge3(screen.readBack.text, screen.copy(cold = 7).serialize(), theirs).lines()
        assertTrue("light_app=com.example.a:9:9" in out); assertTrue("cold=7" in out); assertFalse("light_app=com.example.a:1:2" in out)
    }

    /** A whole save as ConfigStore does it, on [file]'s text: returns the new text and moves the screen's base. */
    private fun save(c: Config, file: String, trial: String? = null): String { val (out, ours) = Config.wholeSaveText(c, file, trial); c.readBack.text = ours; return out }

    @Test
    fun aValueMovedAndMovedBackIsWrittenBack() {
        var f = "cold=4\nwarm=5\n"
        val screen = Config.parse(f)
        f = save(screen.copy(cold = 9), f); assertTrue("cold=9" in f.lines())
        f = save(screen.copy(cold = 4), f); assertTrue("back where it started", "cold=4" in f.lines())
    }

    @Test
    fun anOutsideChangeSurvivesEverySaveFromAnOlderScreen() {
        var f = "warm=5\ncold=4\nlight_app=com.example.a:1:2\n"
        val screen = Config.parse(f)
        f = f.replace("light_app=com.example.a:1:2", "light_app=com.example.a:9:9")   // the rocker, meanwhile
        f = save(screen.copy(cold = 7), f)
        f = save(screen.copy(cold = 8), f)
        f = save(screen.copy(cold = 9, warm = 3), f)
        assertTrue(f, "light_app=com.example.a:9:9" in f.lines()); assertTrue("cold=9" in f.lines()); assertTrue("warm=3" in f.lines())
    }

    @Test
    fun aKeyTheFileLackedIsNotTakenForAnEditWhenAnotherWriterAddsIt() {
        val screen = Config.parse("cold=4\n")
        val theirs = "cold=4\nwarm=11\n"   // another writer adds warm meanwhile; the screen only ever had the default
        val out = save(screen.copy(cold = 6), theirs)
        assertTrue(out, "warm=11" in out.lines()); assertTrue("cold=6" in out.lines())
    }

    @Test
    fun aPreviewAnotherWriterAddedIsNotCarriedByAnOrdinarySave() {
        val screen = Config.parse("cold=4\n")
        val out = save(screen.copy(cold = 5), "cold=4\nenh_trial=all;123\n")
        assertFalse(out.contains("enh_trial"))
        val trial = save(Config.parse(out).copy(cold = 6), out, "enh_trial=text;456")
        assertEquals(1, trial.lines().count { it.startsWith("enh_trial=") })
    }

    @Test
    fun darknessInEnhDefaultIsReadAsTheBridgeReadsIt() {
        val c = Config.parse("enh_default=off,dark=70\n")
        assertEquals(70, c.enhDark)
        assertTrue("enh_dark=70" in c.copy(warm = 1).serialize().lines())
        assertEquals("a later enh_dark line wins, as on the bridge", 10, Config.parse("enh_default=off,dark=70\nenh_dark=10\n").enhDark)
        // the other order: enh_dark first, a later enh_default's dark= in force; an unrelated save keeps 70 in force
        val r = Config.parse("enh_dark=10\nenh_default=off,dark=70\n")
        assertEquals(70, r.enhDark)
        assertEquals(70, Config.parse(r.copy(warm = 2).serialize()).enhDark)
    }

    @Test
    fun aRepeatedKeyKeepsItsEffectiveValue() {
        val out = Config.parse("live=0\nlive=-1\n").copy(warm = 1).serialize().lines()
        assertTrue("live=-1" in out); assertFalse("live=1" in out)
    }

    @Test
    fun liveIsReadAsItselfAndAChosenModeReallyChangesIt() {
        val c = Config.parse("mode=live\napp=com.example.video:live\n")
        assertEquals(Mode.LIVE, c.mode)
        assertTrue("mode=live" in c.copy(warm = 1).serialize().lines())
        assertTrue("choosing Normal writes Normal", "mode=quality" in c.copy(mode = Mode.QUALITY).serialize().lines())
        assertFalse("resetting the app removes its live rule", c.resetScope("com.example.video").serialize().lines().any { it.startsWith("app=com.example.video:") })
        assertFalse("Live is never offered", Mode.LIVE in Mode.shown)
    }

    @Test
    fun aPreviewLineIsNeverKeptByAnOrdinarySave() {
        assertFalse(Config.parse("warm=3\nenh_trial=all;123\n").copy(cold = 2).serialize().contains("enh_trial"))
    }

    @Test
    fun aWholeSaveKeepsTheFilesStockRecordsNotItsOwnStaleCopy() {
        val current = "mode=fast\nrefresh_profile=experimental\nstock_app=com.example.a:regal\n"
        val stale = Config.parse("mode=fast\n").copy(warm = 3)   // a screen opened before the switch moved
        val out = Config.keepStockLines(current, stale.serialize()).lines()
        assertTrue("refresh_profile=experimental" in out); assertTrue("stock_app=com.example.a:regal" in out)
        assertFalse("refresh_profile=stock" in out)
        assertTrue("warm=3" in out)
    }

    @Test
    fun aWholeSaveKeepsTheDarknessThatWinsInAReversedFile() {
        val file = "enh_dark=10\nenh_default=off,dark=70\n"
        val c = Config.parse(file)
        assertEquals(70, c.enhDark)
        val out = save(c.copy(warm = 2), file)
        assertEquals("a brightness-only save leaves the darkness at 70", 70, Config.parse(out).enhDark)
        val out2 = save(Config.parse(out).let { it.copy(enhDark = 40) }, out)
        assertEquals("a darkness edit lands", 40, Config.parse(out2).enhDark)
    }

    @Test
    fun asDeviceRemovesASpacedStockRule() {
        val file = "stock_app= com.example.a:regal \n"
        val c = Config.parse(file)
        val off = Config.replaceStockLines(file, c.copy(stockApps = c.stockApps - "com.example.a"))
        assertNull(Config.parse(off).stockApps["com.example.a"])
        val moved = Config.replaceStockLines(file, c.copy(stockApps = c.stockApps + ("com.example.a" to StockMode.SPEED)))
        assertEquals("one rule, rewritten in place", listOf("stock_app=com.example.a:speed"), moved.lines().filter { it.isNotEmpty() })
    }

    @Test
    fun aStockResetLeavesTheExperimentalRecords() {
        val c = Config.parse("app=com.example.a:fast\nengine_app=com.example.a:quality\nwarm=3\n")
        val kept = c.resetScope("com.example.a", keepRefresh = true)
        assertTrue(kept.apps.any { it.pkg == "com.example.a" }); assertEquals("quality", kept.adaptiveApps["com.example.a"])
        val gone = c.resetScope("com.example.a")
        assertFalse(gone.apps.any { it.pkg == "com.example.a" }); assertNull(gone.adaptiveApps["com.example.a"])
    }

    @Test
    fun aWholeSaveKeepsTheInversionThatWinsInAReversedFile() {
        val file = "enh_invert=0\nenh_default=text,invert\n"
        val c = Config.parse(file)
        assertTrue(c.enhInvert)
        val out = save(c.copy(warm = 2), file)
        assertTrue("a brightness-only save leaves the screen inverted", Config.parse(out).enhInvert)
        val off = save(Config.parse(out).copy(enhInvert = false), out)
        assertFalse("turning inversion off lands", Config.parse(off).enhInvert)
    }

    @Test
    fun turningInversionOffAsTheFirstEditOfAReversedFileLands() {
        val file = "enh_invert=0\nenh_default=text,invert\n"
        assertFalse(Config.parse(Config.wholeSaveText(Config.parse(file).copy(enhInvert = false), file).first).enhInvert)
        val dark = "enh_dark=10\nenh_default=off,dark=70\n"
        assertEquals(40, Config.parse(Config.wholeSaveText(Config.parse(dark).copy(enhDark = 40), dark).first).enhDark)
        assertEquals("a first edit back to the base's own number lands too", 10, Config.parse(Config.wholeSaveText(Config.parse(dark).copy(enhDark = 10), dark).first).enhDark)
    }

    @Test
    fun aReversedFileSurvivesItsOwnSerialization() {
        val c = Config.parse("enh_invert=0\nenh_default=text,invert\nenh_dark=10\nenh_default=off,dark=70\n")
        val again = Config.parse(c.serialize())
        assertEquals(c.enhInvert, again.enhInvert); assertEquals(c.enhDark, again.enhDark)
    }

    @Test
    fun aStockRulePastTheCapReadsAsNotApplied() {
        val full = (0 until 512).joinToString("") { "stock_app=com.example.p$it:hd\n" }
        val c = Config.parse(full)
        val out = Config.replaceStockLines(full, c.copy(stockApps = c.stockApps + ("com.example.extra" to StockMode.REGAL)))
        assertNull(Config.parse(out).stockApps["com.example.extra"])
    }

    @Test fun rebaseKeepsCancelToThisScreensOwnChanges() {
        // Quick Adjust's rebase after a refusal (R15.4, R16.5): Cancel's target = merge3(old base, file now, opening values)
        val opening = Config.parse(Config().withLight("com.example.a", c = 10).withLight("com.example.b", c = 12).serialize())
        val screen = opening.withLight("com.example.a", c = 20)            // this screen's own change, saved
        val file = screen.withLight("com.example.b", c = 30)               // another writer's change since
        val target = Config.parse(Config.merge3(screen.serialize(), file.serialize(), opening.serialize()))
        assertEquals(10, target.lightOf("com.example.a").first)                 // this screen's change taken back
        assertEquals(30, target.lightOf("com.example.b").first)                 // the other writer's kept
        // and Cancel itself (a whole merge with the rebased base = the file) writes exactly that
        val written = Config.parse(Config.merge3(file.serialize(), target.serialize(), file.serialize()))
        assertEquals(10, written.lightOf("com.example.a").first); assertEquals(30, written.lightOf("com.example.b").first)
    }

    @Test fun rebaseKeepsAnotherWritersValueOnTheSameRecord() {
        // r15 #5: opens at 10, this screen writes 12, another writer sets the same record to 18; Cancel must leave 18
        val opening = Config.parse(Config().withLight("com.example.a", c = 10).serialize())
        val screen = opening.withLight("com.example.a", c = 12)
        val file = screen.withLight("com.example.a", c = 18)
        val target = Config.parse(Config.merge3(screen.serialize(), file.serialize(), opening.serialize()))
        val written = Config.parse(Config.merge3(file.serialize(), target.serialize(), file.serialize()))
        assertEquals(18, written.lightOf("com.example.a").first)
    }

    @Test fun undoKeepsAWriteThatCameAfterThisScreensLast() {
        // r16 #3: opens at 10, this screen writes 12 (its base), another writer sets 18 afterwards; Cancel (undo) leaves 18
        val opening = Config.parse(Config().withLight("com.example.a", c = 10).serialize())
        val mine = opening.withLight("com.example.a", c = 12)
        val target = Config.parse(opening.serialize()).also { it.readBack.text = mine.serialize() }
        val after18 = Config.parse(Config.wholeSaveText(target, mine.withLight("com.example.a", c = 18).serialize(), undo = true).first)
        assertEquals(18, after18.lightOf("com.example.a").first)
        // companion: the file still holds this screen's 12, so Cancel restores 10
        val target2 = Config.parse(opening.serialize()).also { it.readBack.text = mine.serialize() }
        val back = Config.parse(Config.wholeSaveText(target2, mine.serialize(), undo = true).first)
        assertEquals(10, back.lightOf("com.example.a").first)
    }
}
