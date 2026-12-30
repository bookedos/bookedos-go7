// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.weather

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.bookedos.weather.core.Place
import com.bookedos.weather.core.Snapshot
import com.bookedos.weather.core.Units
import com.bookedos.weather.core.WidgetUpdates
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration

/** 2026-12-28: a file that cannot be written no longer closes the app, and a map tile that failed is asked for again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FullStorageTest {
    private lateinit var ctx: Context
    private val main get() = shadowOf(Looper.getMainLooper())
    private lateinit var blocked: File
    private val CELSIUS = Units.US.copy(temp = Units.Temp.C)
    private val PLACE = Place("p1", "Dayton", "Ohio", "United States", "US", 39.76, -84.19)

    @Before fun setUp() { ctx = ApplicationProvider.getApplicationContext(); Weather.resetForTest(ctx) }
    @After fun tearDown() { if (this::blocked.isInitialized) blocked.delete(); MapTiles.fetch = { throw NetError(0, "no map in tests", offline = true) } }

    @Test fun nothingCanBeWrittenAndTheAppGoesOnWithWhatItHas() {
        // a plain file where the app's folder goes: every write in it fails, as on a full storage
        blocked = File(ctx.noBackupFilesDir, "weather"); blocked.deleteRecursively(); blocked.writeText("in the way")
        assertTrue("nothing can be written", runCatching { com.bookedos.weather.core.AtomicFiles.write(File(blocked, "x.json"), "{}") }.isFailure)
        val p = PLACE
        Weather.add(p); Weather.setUnits(CELSIUS); Weather.setWidgetUpdates(WidgetUpdates.OFF); Weather.bind(1, p.id); Weather.unbind(intArrayOf(1))
        assertEquals(CELSIUS, Weather.units)
        assertNotNull(Weather.places[p.id])
        Weather.putForTest(p.id, Snapshot(offline = true)); assertNotNull(Weather.snapshot(p.id))
        Weather.remove(p.id); assertNull(Weather.places[p.id])
    }

    @Test fun aTileThatCannotBeKeptIsDrawnAllTheSame() {
        blocked = File(ctx.cacheDir, "maptiles"); blocked.deleteRecursively(); blocked.writeText("in the way")
        MapTiles.fetch = { ByteArray(0) }   // an empty tile: no layers, and it reads
        var told = 0; val ready = { told++; Unit }
        assertNull(MapTiles.get(ctx, 4, 3, 3, ready)); Thread.sleep(300); main.idle()
        assertEquals(1, told); assertNotNull(MapTiles.get(ctx, 4, 3, 3, ready))
    }

    @Test fun aTileThatFailedIsAskedForAgainAMinuteLater() {
        var asked = 0; var told = 0
        MapTiles.fetch = { asked++; throw NetError(0, "offline", offline = true) }
        fun settle() { Thread.sleep(300); main.idle() }
        val ready = { told++; Unit }
        assertNull(MapTiles.get(ctx, 3, 1, 2, ready)); settle()
        val first = asked
        assertNull(MapTiles.get(ctx, 3, 1, 2, ready)); settle()
        assertEquals("left alone for a minute", first, asked); assertEquals(0, told)
        main.idleFor(Duration.ofMillis(MapTiles.RETRY_MS))
        assertEquals("the map is told once, however often it drew", 1, told)
        assertNull(MapTiles.get(ctx, 3, 1, 2, ready)); settle()
        assert(asked > first) { "asked for again" }
    }
}
