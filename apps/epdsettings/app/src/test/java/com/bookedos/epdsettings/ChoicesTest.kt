// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.epdsettings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChoicesTest {
    private val chrome = "com.android.chrome"

    @Test
    fun deviceRefreshChoices() {
        val c = Config(mode = Mode.FAST, adaptive = "auto")
        assertEquals("auto", RefreshStyle.current(c, "*"))
        val q = RefreshStyle.apply(c, "*", "quality")
        assertEquals(Mode.QUALITY, q.mode); assertEquals("quality", q.adaptive)
        assertEquals("quality", RefreshStyle.current(Config.parse(q.serialize()), "*"))
        // page by page reads as itself whatever goal is set
        assertEquals("calm", RefreshStyle.current(c.copy(mode = Mode.REGAL, adaptive = "off"), "*"))
        // a pairing no choice makes is custom
        assertNull(RefreshStyle.current(c.copy(mode = Mode.A2, adaptive = "quality"), "*"))
        assertEquals("Manual", RefreshStyle.title(c.copy(fullEvery = -1), "*"))
    }

    @Test
    fun appRefreshChoices() {
        val c = Config(mode = Mode.FAST, adaptive = "auto")
        assertEquals(RefreshStyle.AS_DEVICE, RefreshStyle.current(c, chrome))
        val f = RefreshStyle.apply(c, chrome, "fast")
        assertEquals(Mode.A2, f.scope(chrome).mode); assertEquals("speed", f.adaptiveApps[chrome])
        assertEquals("fast", RefreshStyle.current(f, chrome))
        val back = RefreshStyle.apply(f, chrome, RefreshStyle.AS_DEVICE)
        assertEquals(RefreshStyle.AS_DEVICE, RefreshStyle.current(back, chrome))
        assertFalse(back.apps.any { it.pkg == chrome }); assertFalse(back.adaptiveApps.containsKey(chrome))
        // the reader with nothing of its own is on its reading treatment, not "as device"
        assertEquals("calm", RefreshStyle.current(c, READER_PKG))
        assertEquals("web", RefreshStyle.current(RefreshStyle.apply(c, chrome, "web"), chrome))
    }

    @Test
    fun styleLandsOnARefreshChoice() {
        val c = Config(mode = Mode.FAST, adaptive = "auto", refreshExperimental = true).applyStyle("*", Profile.presets.first { it.name == "Reading" })
        assertEquals("quality", RefreshStyle.current(c, "*"))
        assertEquals("Reading", c.presetOf["*"])
    }

    // under the stock refresh profile a style is its appearance only (2026-12-12)
    @Test
    fun underStockAStyleLeavesTheRefreshAlone() {
        val before = Config(mode = Mode.FAST, adaptive = "auto")
        val c = before.applyStyle("*", Profile.presets.first { it.name == "Reading" })
        assertEquals(before.mode, c.mode); assertEquals(before.adaptive, c.adaptive); assertEquals(before.stockApps, c.stockApps)
        assertEquals("Reading", c.presetOf["*"])
        val app = before.applyProfile("com.example.a", Profile.presets.first { it.name == "Browsing" })   // the side button's Next preset, Copy to
        assertEquals(before.apps, app.apps); assertEquals("Browsing", app.presetOf["com.example.a"])
    }

    @Test
    fun textWeightMax() {
        val c = TextWeight.apply(Config(), "*", TextWeight.MAX)
        assertTrue(c.highContrast); assertEquals(300, c.boldText)
        assertEquals(TextWeight.MAX, TextWeight.current(c, "*"))
        val b = TextWeight.apply(c, "*", "150")
        assertFalse(b.highContrast); assertEquals("150", TextWeight.current(b, "*"))
        assertEquals("-1", TextWeight.current(TextWeight.apply(b, "*", "-1"), "*"))
        // an app's weight never touches the device's high-contrast text
        val a = TextWeight.apply(c, chrome, "300")
        assertTrue(a.highContrast); assertEquals("300", TextWeight.current(a, chrome))
        assertFalse(TextWeight.options(chrome).any { it.first == TextWeight.MAX })
    }

    @Test
    fun buttonSets() {
        val c = Config()
        assertEquals("volume", ButtonSets.current(c, "*")?.key)
        val p = ButtonSets.apply(c, "*", ButtonSets.all.first { it.key == "pages" })
        assertEquals("pages", ButtonSets.current(p, "*")?.key)
        assertEquals("pages", ButtonSets.current(p, chrome)?.key)   // an app follows the device
        val s = ButtonSets.apply(p, chrome, ButtonSets.all.first { it.key == "scroll" })
        assertEquals("scroll", ButtonSets.current(s, chrome)?.key)
        assertEquals("volume", ButtonSets.current(ButtonSets.apply(p, "*", ButtonSets.all.first { it.key == "volume" }), "*")?.key)
        assertTrue(ButtonSets.apply(p, "*", ButtonSets.all.first { it.key == "volume" }).btnRules.none { it.scope == "*" })
        assertNull(ButtonSets.current(c.withScopeBtn("*", "uh", "back"), "*"))
    }

    @Test
    fun buttonLogInPlainWords() {
        assertEquals("Lower tap: Scroll down", friendlyBtnLine("lower tap -> scroll_down : scroll gesture down (accessibility service)"))
        assertEquals("Upper tap: Volume panel", friendlyBtnLine("upper tap -> volume panel (up)"))
        assertEquals("Upper tap: Volume up", friendlyBtnLine("upper tap -> vol_up : VOLUME_UP key (stock pass-through)"))
        assertEquals("Upper: ignored while asleep", friendlyBtnLine("upper: pressed while asleep, dropped"))
    }

    @Test
    fun units() {
        assertEquals("0.6 s", Units.seconds(600)); assertEquals("0.18 s", Units.seconds(180)); assertEquals("2.0 s", Units.seconds(2000))
        assertEquals("none", Units.inches(0)); assertEquals("1.00 in", Units.inches(300))
    }

    @Test
    fun lightPerApp() {
        val c = Config(cold = 10, warm = 4)
        assertEquals(10 to 4, c.lightOf(chrome))
        val a = c.withLight(chrome, c = 20)
        assertEquals(20 to 4, a.lightOf(chrome)); assertEquals(10, a.cold)   // the device's light untouched
        val back = Config.parse(a.copy(lightEdit = chrome).serialize())
        assertEquals(20 to 4, back.lightOf(chrome)); assertEquals(chrome, back.lightEdit)
        assertTrue(chrome in back.ownScopes()); assertTrue(back.scope(chrome).overridden)
        assertEquals(10 to 4, back.resetScope(chrome).lightOf(chrome))
        // a panel over an app with no light of its own changes the device's
        assertEquals(12, c.withShownLight(chrome, c = 12).cold); assertFalse(c.withShownLight(chrome, c = 12).lightApps.containsKey(chrome))
        assertEquals(12, a.withShownLight(chrome, c = 12).lightOf(chrome).first)
        // holding a light tile: the light showing (the device's here) becomes the app's own, the device's stays
        val held = c.copy(cold = 18, warm = 7).lightSavedFor(chrome, "*")
        assertEquals(18 to 7, held.lightApps[chrome]); assertEquals(18, held.cold)
        assertEquals(20 to 4, a.lightSavedFor("other.app", chrome).lightApps["other.app"])
    }

    /** The Quick Panel's refresh row over the home screen says "all apps" (2026-12-28): it must be all of them. */
    @Test
    fun aRefreshModeOverHomeIsEveryAppsButKeepsAnAppsOwn() {
        val before = Config.parse("stock_system=hd\nstock_other=speed\n").copy(stockApps = mapOf("home.app" to StockMode.FAST, "com.example.a" to StockMode.REGAL))
        assertEquals("two different ones: no button is lit", null, before.stockForAll())
        val file = Config.replaceStockLines("cold=3\n", before.withStockForAll(StockMode.AUTO, "home.app"))
        val after = Config.parse(file)
        assertEquals(StockMode.AUTO, after.stockForAll())
        assertEquals(StockMode.AUTO to StockMode.AUTO, after.stockSystem to after.stockOther)
        assertEquals(mapOf("com.example.a" to StockMode.REGAL), after.stockApps)
    }
}
