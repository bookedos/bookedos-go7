// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.bookedos.updater.core.Channel
import com.bookedos.updater.core.Json
import com.bookedos.updater.core.Kind
import com.bookedos.updater.core.Release
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Every state of the System update page, History and Release notes drawn at the Go 7's size (1264 x 1680, 340 dpi)
 * in light, dark and font scale 1.3, into build/screens. On each: no colour, every tap target at least 48 dp and on
 * screen, no text cut off. And the back path (agreed design): notes to history to the page to finish, with no request
 * left for the engine on the way.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreensTest {
    private lateinit var ctx: Context
    private lateinit var files: File

    private val longNotes = (listOf("This release makes reading smoother and the system pages clearer.", "") +
        (1..14).map { "- Change number $it: pages turn with less ghosting, and settings use the house style." } +
        listOf("", "Read every line: nothing is cut between pages.")).joinToString("\n")
    private val release = Release(Kind.PATCH, "0.0.3", 2026111601, "a17-20261115-0738", "releases/2026111601/bundle.zip", 134_217_728, "00", "2026-11-16", longNotes)
    private val shortNotes = release.copy(notes = "- Faster page turns\n- Clearer settings")

    private val installedNow = mapOf("schema" to 2L, "name" to "0.0.2", "build" to 2026111501L, "base" to "a17-20261115-0738", "device" to "Go7",
        "device_id" to "go7", "variant" to "lineage", "channel_family" to "go7-lineage")
    private val live = Channel("https://ota.bookedos.dev/v2", listOf("go7-lineage-stable"), "go7-lineage-stable").map()
    private val test = Channel("http://127.0.0.1:8765/v2", listOf("go7-lineage-test"), "go7-lineage-test", dev = true, key = "PEM").map()
    private val history = listOf(
        mapOf("name" to "0.0.1", "at" to "2026-11-14T10:00:00Z", "result" to "interrupted"),
        mapOf("name" to "0.0.2", "at" to "2026-11-15T10:00:00Z", "result" to "installed", "notes" to longNotes),
        mapOf("name" to "0.0.3", "at" to "2026-11-16T09:00:00Z", "result" to "undone"),
        mapOf("name" to "0.0.2", "at" to "2026-11-16T09:30:00Z", "result" to "installed", "notes" to "- Back on 0.0.2"),
    )

    @Before fun setUp() {
        ctx = ApplicationProvider.getApplicationContext<Context>()
        files = ctx.createDeviceProtectedStorageContext().filesDir
        Work.resetForTest()
    }

    private fun status(vararg extra: Pair<String, Any?>, channel: Map<String, Any?>? = live) {
        val m = linkedMapOf<String, Any?>("schema" to 1L, "installed" to installedNow, "channel" to channel, "state" to "idle", "history" to emptyList<Any>())
        for ((k, v) in extra) m[k] = v
        files.mkdirs()
        File(files, "status.json").writeText(Json.write(m))
    }

    private fun checked(at: Long) =
        ctx.createDeviceProtectedStorageContext().getSharedPreferences("updates", Context.MODE_PRIVATE).edit().putLong("checked_at", at).commit()

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun start(): ActivityController<MainActivity> {
        Work.initForTest(Updates(ctx))
        return Robolectric.buildActivity(MainActivity::class.java).setup().also { idle() }
    }

    private fun views(v: View): List<View> = if (v is ViewGroup) listOf(v) + (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else listOf(v)

    private fun shoot(a: MainActivity, name: String) {
        idle(); Thread.sleep(20); idle()
        val root = a.window.decorView
        val bmp = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        File("build/screens").apply { mkdirs() }.let { File(it, "$name.png").outputStream().use { o -> bmp.compress(Bitmap.CompressFormat.PNG, 100, o) } }
        var coloured = 0
        for (y in 0 until bmp.height step 2) for (x in 0 until bmp.width step 2) {
            val p = bmp.getPixel(x, y)
            if (maxOf(Color.red(p), Color.green(p), Color.blue(p)) - minOf(Color.red(p), Color.green(p), Color.blue(p)) > 12) coloured++
        }
        assertEquals("$name has colour pixels", 0, coloured)
        val d = a.resources.displayMetrics.density
        val screen = Rect(0, 0, root.width, root.height)
        var filled = 0
        for (v in views(root).filter { it.isShown }) {
            if (v.isClickable && v.isSelected) filled++
            val said = ((v as? TextView)?.text ?: "").toString() + (v.contentDescription ?: "")
            assertTrue("$name says '$said'", !Regex("stable|beta|patch", RegexOption.IGNORE_CASE).containsMatchIn(said))
            val r = Rect(); v.getGlobalVisibleRect(r)
            if (v.isClickable) {
                assertTrue("$name: '${v.contentDescription}' is ${v.height / d} dp high", v.height >= (48 * d).toInt() - 1)
                assertTrue("$name: '${v.contentDescription}' is off screen", screen.contains(r))
            }
            if (v is TextView && v.text.isNotEmpty() && v.layout != null) {
                val l = v.layout
                assertTrue("$name: text cut off: '${v.text.take(40)}'", l.getEllipsisCount(l.lineCount - 1) == 0)
                assertTrue("$name: text taller than its view: '${v.text.take(40)}'", l.height <= v.height - v.paddingTop - v.paddingBottom + 2)
            }
        }
        assertTrue("$name has $filled filled buttons", filled <= 1)
    }

    private fun tap(a: MainActivity, what: String) { views(a.window.decorView).first { it.contentDescription == what && it.isShown }.performClick(); idle() }

    private fun all(prefix: String) {
        status(channel = null); var c = start(); shoot(c.get(), "$prefix-01-no-channel"); c.pause().stop().destroy()
        status(); checked(0); c = start(); shoot(c.get(), "$prefix-02-not-checked"); c.pause().stop().destroy()
        status("history" to history); checked(1_763_300_000_000); c = start(); shoot(c.get(), "$prefix-03-up-to-date")
        Work.setForTest(Phase.CHECKING); shoot(c.get(), "$prefix-04-checking")
        Work.setForTest(Phase.IDLE, offered = shortNotes); shoot(c.get(), "$prefix-05-available")
        Work.setForTest(Phase.IDLE, offered = release); shoot(c.get(), "$prefix-06-available-long-notes")
        tap(c.get(), "What's new"); shoot(c.get(), "$prefix-07-whats-new")
        val notes = c.get().notesPage.notes
        assertTrue("long notes page", notes.pageCount > 1)
        assertEquals("every character is on some page", notes.allText().toString(), (0 until notes.pageCount).joinToString("") { notes.pageText(it) })
        notes.turn(1); shoot(c.get(), "$prefix-07b-whats-new-page-2")
        tap(c.get(), "Back to System update"); assertEquals(MainActivity.Page.MAIN, c.get().page)
        Work.setForTest(Phase.DOWNLOADING, percent = 40, offered = release); shoot(c.get(), "$prefix-08-downloading")
        Work.setForTest(Phase.INSTALLING, offered = release); shoot(c.get(), "$prefix-09-installing")
        Work.setForTest(Phase.INSTALLING, percent = 45, minutesLeft = 12, offered = release); shoot(c.get(), "$prefix-09b-installing-45")
        Work.setForTest(Phase.IDLE, offered = shortNotes, message = "Charge to 30% or plug in, then install."); shoot(c.get(), "$prefix-10-error-charge")
        Work.setForTest(Phase.IDLE, message = "The update server could not be reached"); shoot(c.get(), "$prefix-10b-error-connection")
        Work.setForTest(Phase.IDLE, offered = shortNotes, message = "The downloaded update does not match the update list"); shoot(c.get(), "$prefix-10c-error-other")
        c.pause().stop().destroy()
        status("state" to "restart", "pending" to mapOf("name" to "0.0.3", "build" to 2026111601L, "notes" to shortNotes.notes)); c = start()
        assertEquals("an old error goes when the engine's state moves on", null, c.get().state().error)
        shoot(c.get(), "$prefix-11-ready")
        Work.setForTest(Phase.RESTARTING); shoot(c.get(), "$prefix-12-restarting"); c.pause().stop().destroy()
        Work.resetForTest()                                              // the restart set by hand above
        status("state" to "confirming", "pending" to mapOf("name" to "0.0.3", "build" to 2026111601L)); c = start(); assertEquals("Finishing the update", c.get().state().heading); shoot(c.get(), "$prefix-13-confirming"); c.pause().stop().destroy()
        status("rolled_back" to mapOf("name" to "0.0.3", "reason" to "not well", "build" to 2026111601L), "history" to history); c = start(); shoot(c.get(), "$prefix-14-rolled-back"); c.pause().stop().destroy()
        status("rolled_back" to mapOf("name" to "0.0.3", "reason" to "interrupted"), "history" to history); c = start(); shoot(c.get(), "$prefix-15-interrupted"); c.pause().stop().destroy()
        status("history" to history, channel = test); checked(1_763_300_000_000); c = start(); shoot(c.get(), "$prefix-16-test-channel")
        tap(c.get(), "Past updates")
        shoot(c.get(), "$prefix-17-history")
        tap(c.get(), "What's new in BookedOS 0.0.2")
        shoot(c.get(), "$prefix-18-release-notes")
        c.pause().stop().destroy()
        status(); checked(1); c = start()
        tap(c.get(), "Past updates"); shoot(c.get(), "$prefix-19-history-empty")
        c.pause().stop().destroy()
        // one kind of update (2027-01-02): a Beta picked before counts for nothing, and no screen names one
        Work.resetForTest()
        ctx.createDeviceProtectedStorageContext().getSharedPreferences("updates", Context.MODE_PRIVATE).edit().putString("feed", "go7-lineage-beta").commit()
        val u = Updates(ctx)
        assertEquals("go7-lineage-stable", u.feed(u.channel(u.status())))
        ctx.createDeviceProtectedStorageContext().getSharedPreferences("updates", Context.MODE_PRIVATE).edit().remove("feed").commit()
    }

    @Test @Config(sdk = [35], qualifiers = "w595dp-h790dp-port-340dpi") fun light() = all("light")
    @Test @Config(sdk = [35], qualifiers = "w595dp-h790dp-port-night-340dpi") fun dark() = all("dark")
    @Test @Config(sdk = [35], qualifiers = "w595dp-h790dp-port-night-340dpi", fontScale = 1.3f) fun largeFont() = all("large")

    /** The picture for the website and the README: a device that is up to date. */
    @Test @Config(sdk = [35], qualifiers = "w595dp-h790dp-port-340dpi") fun publicPicture() {
        status("installed" to installedNow + mapOf("name" to "1.1.18", "build" to 2027010203L)); checked(System.currentTimeMillis())
        val c = start(); shoot(c.get(), "public-system-update"); c.pause().stop().destroy()
    }

    /** The arrow and back walk notes, history, page, then close; nothing is asked of the engine on the way. */
    @Test @Config(sdk = [35], qualifiers = "w595dp-h790dp-port-night-340dpi") fun backPath() {
        status("history" to history); checked(1)
        val c = start(); val a = c.get()
        val requests = File(files, "requests")
        requests.listFiles()?.forEach { it.delete() }
        tap(a, "Past updates")
        tap(a, "What's new in BookedOS 0.0.2")
        assertEquals(MainActivity.Page.NOTES, a.page)
        tap(a, "Back to Past updates")
        assertEquals(MainActivity.Page.HISTORY, a.page)
        a.navigateBack(); idle()
        assertEquals(MainActivity.Page.MAIN, a.page)
        assertTrue(!a.isFinishing)
        views(a.window.decorView).first { it.contentDescription == "Back" && it.isShown }.performClick(); idle()
        assertTrue(a.isFinishing)
        assertEquals("no request left by going back", 0, requests.listFiles()?.size ?: 0)
    }

    /** A process that comes back during an install shows Installing and offers no second install. */
    @Test @Config(sdk = [35], qualifiers = "w595dp-h790dp-port-night-340dpi") fun installSurvivesTheProcess() {
        status(); checked(1)
        Pending.write(File(files, "pending.json"), Marker("x1", Marker.INSTALL, System.currentTimeMillis(), "0.0.3"))
        val c = start(); val a = c.get()
        assertEquals("Installing", a.state().heading)
        assertEquals(null, a.state().action)
        shoot(a, "dark-20-installing-after-restart-of-app")
        // the engine says how far it is; another request's numbers are not this install's
        File(files, "progress.json").writeText("""{"id":"other","percent":80,"minutes_left":1}""")
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
        assertEquals("Installing", a.state().heading)
        File(files, "progress.json").writeText("""{"id":"x1","percent":32,"minutes_left":17}""")
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
        assertEquals("Installing 30%", a.state().heading)
        assertEquals("About 17 minutes left.", a.state().lines.first())
        File(files, "progress.json").delete()
        // the engine finishes: state restart, and the daily job's answer named in handled
        status("state" to "restart", "pending" to mapOf("name" to "0.0.3", "notes" to "- New"), "handled" to "daily")
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
        assertEquals("Restart to finish", a.state().heading)
        assertTrue(!File(files, "pending.json").exists())
        c.pause().stop().destroy()
    }
}
