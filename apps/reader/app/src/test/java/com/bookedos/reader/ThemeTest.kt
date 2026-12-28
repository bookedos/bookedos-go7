// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bookedos.reader.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Settings > Theme: Light, Dark, System default (2026-10-20). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ThemeTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun withNothingChosenItFollowsTheSystem() {
        assertEquals(Prefs.THEME_SYSTEM, Prefs(ctx).theme)
        RuntimeEnvironment.setQualifiers("+night"); assertTrue(Prefs(ctx).darkMode)
        RuntimeEnvironment.setQualifiers("+notnight"); assertFalse(Prefs(ctx).darkMode)
        assertEquals("looking saves nothing", Prefs.THEME_SYSTEM, Prefs(ctx).theme)
    }

    @Test fun theOldDarkAppValueIsTheThemeUntilOneIsSaved() {
        val saved = ctx.getSharedPreferences("reader", Context.MODE_PRIVATE)
        saved.edit().putBoolean("darkMode", false).commit()
        assertEquals(Prefs.THEME_LIGHT, Prefs(ctx).theme)
        saved.edit().putBoolean("darkMode", true).commit()
        assertEquals(Prefs.THEME_DARK, Prefs(ctx).theme)
        assertTrue(Prefs(ctx).darkMode)
    }

    @Test fun lightAndDarkAreWhatTheySay() {
        val p = Prefs(ctx)
        p.theme = Prefs.THEME_DARK; assertTrue(p.darkMode)
        p.theme = Prefs.THEME_LIGHT; assertFalse(p.darkMode)
        p.darkMode = true; assertEquals("the Text sheet's Dark names the palette", Prefs.THEME_DARK, p.theme)
    }

    @Test fun systemDefaultFollowsTheSystem() {
        val p = Prefs(ctx)
        p.theme = Prefs.THEME_SYSTEM
        RuntimeEnvironment.setQualifiers("+notnight"); assertFalse(Prefs(ctx).darkMode)
        RuntimeEnvironment.setQualifiers("+night"); assertTrue(Prefs(ctx).darkMode)
        RuntimeEnvironment.setQualifiers("+notnight"); assertFalse(Prefs(ctx).darkMode)
        assertEquals("the choice itself is kept", Prefs.THEME_SYSTEM, Prefs(ctx).theme)
    }
}
