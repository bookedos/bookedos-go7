// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.inknotes

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.bookedos.inknotes.data.Page
import com.bookedos.inknotes.ui.Design
import com.bookedos.inknotes.ui.NoteCanvasView
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Settings > Draw with finger (2026-11-18): a finger or a passive stylus writes through the pen's own stroke path.
 *
 * The events are what the touchscreen hands the view (TOOL_TYPE_FINGER, a contact size for "pressure"); the pen's are
 * TOOL_TYPE_STYLUS. The same points through either must make the same stroke, saved and drawn the same, and with the
 * switch off a finger must leave nothing on the page.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FingerDrawTest {

    private val finger = MotionEvent.TOOL_TYPE_FINGER
    private val stylus = MotionEvent.TOOL_TYPE_STYLUS

    @After fun restorePalette() = Design.setDark(false)

    private fun newPage(): Page {
        val f = File.createTempFile("finger", ".ink").also { it.delete() }
        return Page(f).also { it.load() }
    }

    private fun canvas(fingerDraws: Boolean, pinch: Boolean = false): NoteCanvasView {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        return NoteCanvasView(ctx).apply {
            page = newPage()
            this.fingerDraws = fingerDraws
            pinchEnabled = pinch
            measure(View.MeasureSpec.makeMeasureSpec(1264, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1500, View.MeasureSpec.EXACTLY))
            layout(0, 0, 1264, 1500)
            draw(Canvas(Bitmap.createBitmap(1264, 1500, Bitmap.Config.ARGB_8888)))   // on screen once, as before any stroke
        }
    }

    private class P(val x: Float, val y: Float, val tool: Int, val pressure: Float = 0.5f)

    private fun ev(down: Long, t: Long, action: Int, pts: List<P>): MotionEvent {
        val props = Array(pts.size) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = pts[i].tool } }
        val coords = Array(pts.size) { i -> MotionEvent.PointerCoords().apply { x = pts[i].x; y = pts[i].y; pressure = pts[i].pressure; size = 0.1f } }
        val source = if (pts[0].tool == stylus) InputDevice.SOURCE_STYLUS else InputDevice.SOURCE_TOUCHSCREEN
        return MotionEvent.obtain(down, t, action, pts.size, props, coords, 0, 0, 1f, 1f, 0, 0, source, 0)
    }

    /** A loop of handwriting, as samples ten ms apart. */
    private val path: List<Pair<Float, Float>> = (0 until 40).map { i ->
        val a = i / 39.0 * Math.PI * 3
        (300f + i * 14f + (Math.cos(a) * 60).toFloat()) to (500f + (Math.sin(a) * 80).toFloat())
    }

    private fun stroke(v: NoteCanvasView, tool: Int, pressure: Float, t0: Long = 1_000L) {
        val pts = path
        v.onTouchEvent(ev(t0, t0, MotionEvent.ACTION_DOWN, listOf(P(pts[0].first, pts[0].second, tool, pressure))))
        for (i in 1 until pts.size - 1)
            v.onTouchEvent(ev(t0, t0 + i * 10, MotionEvent.ACTION_MOVE, listOf(P(pts[i].first, pts[i].second, tool, pressure))))
        val last = pts.last()
        v.onTouchEvent(ev(t0, t0 + (pts.size - 1) * 10, MotionEvent.ACTION_UP, listOf(P(last.first, last.second, tool, pressure))))
    }

    private fun shot(v: View): Bitmap = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888).also { v.draw(Canvas(it)) }

    @Test fun `a finger's stroke is the pen's stroke, point for point and pixel for pixel`() {
        val pen = canvas(fingerDraws = true)
        stroke(pen, stylus, NoteCanvasView.FINGER_PRESSURE)
        val hand = canvas(fingerDraws = true)
        stroke(hand, finger, 0.93f)   // a contact's size, not a press: ignored
        val a = pen.page!!.strokes.single(); val b = hand.page!!.strokes.single()
        assertEquals(path.size, b.pointCount)
        assertEquals(a.tool, b.tool); assertEquals(a.width, b.width, 0f)
        assertArrayEquals("same points, same times, the pen's mid pressure", a.packed(), b.packed(), 0f)
        // the wet line the view drew under the finger is gone: what is left is the dry stroke, as the pen's lift leaves it
        val pa = IntArray(1264 * 1500).also { shot(pen).getPixels(it, 0, 1264, 0, 0, 1264, 1500) }
        val pb = IntArray(1264 * 1500).also { shot(hand).getPixels(it, 0, 1264, 0, 0, 1264, 1500) }
        assertTrue("the stroke is drawn", pb.count { (it and 0xFF) < 128 } > 500)
        assertArrayEquals(pa, pb)
        // a brush whose dry stroke is unlike a plain line (the pencil's grey grain): the wet line under it must go too
        val pencil = canvas(fingerDraws = true).apply { tool = com.bookedos.inknotes.ink.Tool.PENCIL }
        stroke(pencil, finger, 0.5f)
        val pp = IntArray(1264 * 1500).also { shot(pencil).getPixels(it, 0, 1264, 0, 0, 1264, 1500) }
        pencil.redrawPage()
        assertArrayEquals("the pencil's page drawn afresh is the same", IntArray(1264 * 1500).also { shot(pencil).getPixels(it, 0, 1264, 0, 0, 1264, 1500) }, pp)
        hand.redrawPage()
        val fresh = IntArray(1264 * 1500).also { shot(hand).getPixels(it, 0, 1264, 0, 0, 1264, 1500) }
        assertArrayEquals("nothing of the wet line is left: the page drawn afresh is the same", fresh, pb)
    }

    @Test fun `with the switch off a finger draws nothing and the pen still writes`() {
        val v = canvas(fingerDraws = false)
        stroke(v, finger, 0.5f)
        assertEquals(0, v.page!!.strokeCount)
        stroke(v, stylus, 0.5f, t0 = 5_000L)
        assertEquals(1, v.page!!.strokeCount)
    }

    @Test fun `a finger's stroke is saved, undone and redone like the pen's`() {
        val v = canvas(fingerDraws = true)
        stroke(v, finger, 0.5f)
        assertEquals(1, v.page!!.strokeCount)
        assertTrue(v.page!!.canUndo)
        v.undo(); assertEquals(0, v.page!!.strokeCount)
        v.redo(); assertEquals(1, v.page!!.strokeCount)
    }

    @Test fun `a second finger ends the stroke unsaved and leaves no ink`() {
        val v = canvas(fingerDraws = true)
        val blank = IntArray(1264 * 1500).also { shot(v).getPixels(it, 0, 1264, 0, 0, 1264, 1500) }
        v.onTouchEvent(ev(1000, 1000, MotionEvent.ACTION_DOWN, listOf(P(300f, 500f, finger))))
        for (i in 1..10) v.onTouchEvent(ev(1000, 1000L + i * 10, MotionEvent.ACTION_MOVE, listOf(P(300f + i * 20, 500f, finger))))
        v.onTouchEvent(ev(1000, 1110, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            listOf(P(500f, 500f, finger), P(700f, 800f, finger))))
        for (i in 1..5) v.onTouchEvent(ev(1000, 1110L + i * 10, MotionEvent.ACTION_MOVE, listOf(P(500f, 500f + i * 30, finger), P(700f, 800f + i * 30, finger))))
        v.onTouchEvent(ev(1000, 1200, MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            listOf(P(500f, 650f, finger), P(700f, 950f, finger))))
        v.onTouchEvent(ev(1000, 1210, MotionEvent.ACTION_UP, listOf(P(500f, 650f, finger))))
        assertEquals(0, v.page!!.strokeCount)
        val after = IntArray(1264 * 1500).also { shot(v).getPixels(it, 0, 1264, 0, 0, 1264, 1500) }
        assertArrayEquals("the wet tail is drawn out again", blank, after)
    }

    @Test fun `with zoom on two fingers still zoom and one still writes`() {
        val v = canvas(fingerDraws = true, pinch = true)
        val z0 = v.viewScale
        v.onTouchEvent(ev(1000, 1000, MotionEvent.ACTION_DOWN, listOf(P(400f, 600f, finger))))
        v.onTouchEvent(ev(1000, 1010, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            listOf(P(400f, 600f, finger), P(600f, 600f, finger))))
        for (i in 1..10) v.onTouchEvent(ev(1000, 1010L + i * 10, MotionEvent.ACTION_MOVE, listOf(P(400f - i * 20, 600f, finger), P(600f + i * 20, 600f, finger))))
        v.onTouchEvent(ev(1000, 1200, MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            listOf(P(200f, 600f, finger), P(800f, 600f, finger))))
        v.onTouchEvent(ev(1000, 1210, MotionEvent.ACTION_UP, listOf(P(200f, 600f, finger))))
        assertTrue("zoomed", v.viewScale > z0 * 1.2f)
        assertEquals(0, v.page!!.strokeCount)
        stroke(v, finger, 0.5f, t0 = 5_000L)
        assertEquals(1, v.page!!.strokeCount)
    }

    @Test fun `while the pen is near a finger does not draw`() {
        val v = canvas(fingerDraws = true)
        // the pen hovering at 900 ms: a hand landing within the lockout is the hand, not writing
        v.onGenericMotionEvent(ev(900, 900, MotionEvent.ACTION_HOVER_MOVE, listOf(P(300f, 300f, stylus))))
        stroke(v, finger, 0.5f, t0 = 1_000L)
        assertEquals(0, v.page!!.strokeCount)
        stroke(v, finger, 0.5f, t0 = 900L + NoteCanvasView.FINGER_LOCKOUT_MS + 100)
        assertEquals(1, v.page!!.strokeCount)
    }

    @Test fun `the pen landing over a finger's stroke wins`() {
        val v = canvas(fingerDraws = true)
        v.onTouchEvent(ev(1000, 1000, MotionEvent.ACTION_DOWN, listOf(P(300f, 500f, finger))))
        for (i in 1..5) v.onTouchEvent(ev(1000, 1000L + i * 10, MotionEvent.ACTION_MOVE, listOf(P(300f + i * 20, 500f, finger))))
        v.onTouchEvent(ev(1000, 1060, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            listOf(P(400f, 500f, finger), P(300f, 900f, stylus))))
        for (i in 1..5) v.onTouchEvent(ev(1000, 1060L + i * 10, MotionEvent.ACTION_MOVE, listOf(P(400f, 500f, finger), P(300f + i * 20, 900f, stylus))))
        v.onTouchEvent(ev(1000, 1120, MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            listOf(P(400f, 500f, finger), P(400f, 900f, stylus))))
        v.onTouchEvent(ev(1000, 1130, MotionEvent.ACTION_UP, listOf(P(400f, 500f, finger))))
        val s = v.page!!.strokes.single()
        assertTrue("the pen's stroke, not the finger's", s.y(0) > 800f / v.viewScale)
    }

    @Test fun `on a dark note a finger's stroke is drawn black on white and the view shows it inverted`() {
        Design.setDark(true)
        val v = canvas(fingerDraws = true)
        stroke(v, finger, 0.5f)
        assertEquals(1, v.page!!.strokeCount)
        // the view's own drawing is the page as saved, black ink on white; its layer (the inverting filter) is what
        // a dark note shows, white ink on black (TypedTextDarkTest looks at that through the whole window)
        assertEquals(View.LAYER_TYPE_HARDWARE, v.layerType)
        val px = IntArray(1264 * 1500).also { shot(v).getPixels(it, 0, 1264, 0, 0, 1264, 1500) }
        assertTrue(px.count { (it and 0xFF) > 200 } > px.size / 2)
        assertTrue(px.count { (it and 0xFF) < 50 } > 300)
        // and the saved page exports light
        val out = Bitmap.createBitmap(632, 750, Bitmap.Config.ARGB_8888)
        com.bookedos.inknotes.data.PageExport.draw(Canvas(out), v.page!!, 632, 750, withTemplate = false)
        val ex = IntArray(632 * 750).also { out.getPixels(it, 0, 632, 0, 0, 632, 750) }
        assertTrue(ex.count { (it and 0xFF) > 200 } > ex.size / 2)
        assertNotEquals(0, ex.count { (it and 0xFF) < 100 })
        assertFalse(v.page!!.strokes.isEmpty())
    }

    /** What the canvas asks the panel for, counted. */
    private class Panel : com.bookedos.inknotes.epd.DeviceBackend {
        val asked = ArrayList<Pair<android.graphics.Rect, com.bookedos.inknotes.epd.UpdateQuality>>()
        override val fastPathAvailable = true; override val fastPathConfirmed = true; override val describe = "test"
        override fun claimWritingSurface(screenRect: android.graphics.Rect, nibPx: Int, pressure: Boolean, toneLo: Int, toneHi: Int, whiteInk: Boolean) {}
        override fun releaseWritingSurface() {}
        override fun requestUpdate(rect: android.graphics.Rect, quality: com.bookedos.inknotes.epd.UpdateQuality) { asked += android.graphics.Rect(rect) to quality }
    }

    /** 2026-12-28: every sample of an erase that hit something drew the whole page again and wrote the daemon a picture. */
    @Test fun `an erase asks the panel once an event, for everything its samples took`() {
        val v = canvas(fingerDraws = true); val panel = Panel(); v.backend = panel
        val p = v.page!!
        for (n in 0 until 6) {   // six short lines side by side, 40 apart
            val b = com.bookedos.inknotes.ink.StrokeBuilder(); b.begin(com.bookedos.inknotes.ink.Tool.PEN, 3f, 0L)
            for (i in 0..10) b.add(300f + n * 40f, 500f + i * 10f, 0.5f, i * 10L)
            p.add(b.build(p.newStrokeId())!!)
        }
        v.redrawPage(); shot(v)
        v.mode = NoteCanvasView.Mode.ERASE
        val z = v.viewScale
        v.onTouchEvent(ev(1000, 1000, MotionEvent.ACTION_DOWN, listOf(P(200f * z, 550f * z, stylus))))
        assertEquals("nothing under the pen yet", 0, panel.asked.size)
        // one frame's event with a sample on each line
        val e = ev(1000, 1010, MotionEvent.ACTION_MOVE, listOf(P(300f * z, 550f * z, stylus)))
        for (n in 1 until 6) e.addBatch(1010L + n, arrayOf(MotionEvent.PointerCoords().apply { x = (300f + n * 40f) * z; y = 550f * z; pressure = 0.5f }), 0)
        v.onTouchEvent(e)
        assertEquals("all six are gone", 0, p.strokeCount)
        val (box, q) = panel.asked.single()
        assertEquals(com.bookedos.inknotes.epd.UpdateQuality.SCRUB, q)
        assertTrue("the box covers the first line and the last: $box", box.left <= 300f * z && box.right >= 500f * z)
        v.onTouchEvent(ev(1000, 1030, MotionEvent.ACTION_UP, listOf(P(520f * z, 550f * z, stylus))))
        assertEquals("nothing more at the lift", 1, panel.asked.size)
        val blank = canvas(fingerDraws = true)
        assertArrayEquals("the page is blank again", IntArray(1264 * 1500).also { shot(blank).getPixels(it, 0, 1264, 0, 0, 1264, 1500) }, IntArray(1264 * 1500).also { shot(v).getPixels(it, 0, 1264, 0, 0, 1264, 1500) })
    }

    @Test fun `what the lift's own samples erase is shown too`() {
        val v = canvas(fingerDraws = true); val panel = Panel(); v.backend = panel; val p = v.page!!
        val b = com.bookedos.inknotes.ink.StrokeBuilder(); b.begin(com.bookedos.inknotes.ink.Tool.PEN, 3f, 0L)
        for (i in 0..10) b.add(300f, 500f + i * 10f, 0.5f, i * 10L)
        p.add(b.build(p.newStrokeId())!!); v.redrawPage(); shot(v); v.mode = NoteCanvasView.Mode.ERASE
        val z = v.viewScale
        v.onTouchEvent(ev(1000, 1000, MotionEvent.ACTION_DOWN, listOf(P(200f * z, 550f * z, stylus))))
        v.onTouchEvent(ev(1000, 1010, MotionEvent.ACTION_UP, listOf(P(300f * z, 550f * z, stylus))))
        assertEquals(0, p.strokeCount); assertEquals(1, panel.asked.size)
    }
}
