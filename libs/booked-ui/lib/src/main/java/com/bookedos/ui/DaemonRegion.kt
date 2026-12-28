// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.ui

import android.app.Activity
import android.graphics.Rect
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.View
import android.widget.TextView
import java.io.File
import java.io.RandomAccessFile
import java.lang.invoke.VarHandle
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.ceil

/**
 * An app's own region requests to the e-ink display daemon (epdbridge), for something on a page that changes by itself
 * (a ticking time), modelled on BookedClock's Panel.kt. Taps need none of this: the daemon paints an app's changes on
 * its own. Use it only where the daemon would otherwise miss an update.
 *
 * No-op safe: nothing is opened until [attach], and without the daemon (another device, the tests, a failed open)
 * every call does nothing and the page draws as any app does. The channel is a 256-slot ring in a file in the app's
 * device-protected directory, created by the app (never by the root daemon, whose SELinux label the app could not open).
 *
 * Requests are Regal (waveform 5), partial: no flash, or GC16 (2) through [wave]. Never DU or A2 (the pen's tile path)
 * and never flag bit 0 (a flash-clean).
 */
class DaemonRegion(private val activity: Activity, private val inFront: () -> Boolean = { true }) {

    private var ring: ByteBuffer? = null
    private var seq = 0
    private var attached = false

    /** Open the ring now, with the page, so the daemon (which looks once a second) finds it before the first request. */
    fun attach() {
        if (attached) return
        attached = true
        if (!File(DAEMON).exists()) return
        try {
            val dir = activity.createDeviceProtectedStorageContext().filesDir.also { it.mkdirs() }
            val f = RandomAccessFile(File(dir, "epd_ring"), "rw")
            f.setLength(RING_BYTES.toLong())
            val buf = f.channel.map(FileChannel.MapMode.READ_WRITE, 0, RING_BYTES.toLong()).order(ByteOrder.LITTLE_ENDIAN)
            // Stamped only when it is not a ring yet: zeroing one a daemon is still attached to would replay old slots.
            if (buf.getInt(OFF_MAGIC) != MAGIC) {
                for (i in 0 until RING_BYTES) buf.put(i, 0)
                buf.putInt(OFF_MAGIC, MAGIC); buf.putInt(OFF_VERSION, 1)
            }
            seq = buf.getInt(OFF_HEAD)
            ring = buf
        } catch (e: Exception) {
            Log.w(TAG, "no update ring, the daemon paints on its own: ${e.message}")
        }
    }

    val active: Boolean get() = ring != null || sink != null

    private val panel: Pair<Int, Int> by lazy {
        val b = try { activity.windowManager.maximumWindowMetrics.bounds } catch (_: Exception) { null }
        val (w, h) = if (b != null && !b.isEmpty) b.width() to b.height()
            else activity.resources.displayMetrics.let { it.widthPixels to it.heightPixels }
        minOf(w, h) to maxOf(w, h)
    }
    private val display: Display? by lazy { try { activity.display } catch (_: Exception) { null } }

    private fun onGlass(v: View) = v.isLaidOut && v.isShown && v.hasWindowFocus() && inFront()

    /**
     * Put [s] in [v] (a line of digits centred in its view) and ask for that box to be painted now. Nothing is asked
     * when the text is unchanged, or while the view is not really on the glass (under a sheet, under the shade).
     */
    fun digits(v: TextView, s: String) {
        val old = v.text.toString()
        if (old == s) return
        val box = if (active && onGlass(v)) textBox(v, old, s) else null
        v.text = s
        if (box != null) request(box)
    }

    /** Ask for [v]'s whole box to be painted now (after its content changed by itself). */
    fun region(v: View) {
        if (!active || !onGlass(v)) return
        val xy = IntArray(2); v.getLocationOnScreen(xy)
        request(Rect(xy[0] - PAD, xy[1] - PAD, xy[0] + v.width + PAD, xy[1] + v.height + PAD))
    }

    /**
     * Name [v] as the live picture's box (the Palma camera's finder, 2026-12-02): the daemon paints that box whole in its
     * fast waveform and everything else in greys. Exact bounds, no padding. Sent again on resume and every few seconds by
     * the caller, since the daemon forgets it when the screen leaves the front or the daemon restarts.
     */
    fun liveBox(v: View, say: Int = 0) {
        if (!active || !onGlass(v) || v.width == 0) return
        val xy = IntArray(2); v.getLocationOnScreen(xy)
        request(Rect(xy[0], xy[1], xy[0] + v.width, xy[1] + v.height), FLAG_LIVE_BOX or say)
    }

    /**
     * A whole-view pass in another waveform (Feeds' article pages, 2026-12-02: a GC16 quality pass over the page every few
     * turns, the Feeds design, finding 3). Partial: still never a flash. Exact bounds.
     */
    fun wave(v: View, wave: Int) {
        if (!active || !onGlass(v) || v.width == 0) return
        val xy = IntArray(2); v.getLocationOnScreen(xy)
        request(Rect(xy[0], xy[1], xy[0] + v.width, xy[1] + v.height), 0, wave)
    }

    /**
     * [v] painted with a flash-clean, taking away what fast frames left behind (the camera's finder held still, 2026-12-26).
     * Exact bounds. Asked just before the picture is drawn: the daemon then paints nothing else there until it has landed.
     */
    fun clean(v: View) {
        if (!active || !onGlass(v) || v.width == 0) return
        val xy = IntArray(2); v.getLocationOnScreen(xy)
        request(Rect(xy[0], xy[1], xy[0] + v.width, xy[1] + v.height), FLAG_CLEAN, WAVE_GC16)
    }

    private fun textBox(v: TextView, a: String, b: String): Rect {
        val xy = IntArray(2); v.getLocationOnScreen(xy)
        val w = ceil(maxOf(v.paint.measureText(a), v.paint.measureText(b))).toInt()
        val cx = xy[0] + v.paddingLeft + (v.width - v.paddingLeft - v.paddingRight) / 2
        return box(cx, w, xy[1], xy[1] + v.height, PAD)
    }

    private fun request(screen: Rect, flags: Int = 0, wave: Int = WAVE_REGAL) {
        sink?.let { if (flags == 0) it(screen, wave); return }
        val buf = ring ?: return
        val rotation = try { display?.rotation ?: Surface.ROTATION_0 } catch (_: Exception) { Surface.ROTATION_0 }
        val r = toPanel(screen, rotation, panel.first, panel.second)
        if (!r.intersect(0, 0, panel.first, panel.second) || r.isEmpty) return
        try {
            val head = buf.getInt(OFF_HEAD)             // this app is the only writer of head
            put(buf, head, r, wave, ++seq, flags)
            VarHandle.releaseFence()                     // the slot is whole before the head moves past it
            buf.putInt(OFF_HEAD, head + 1)
        } catch (e: Exception) {
            Log.w(TAG, "update request dropped: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "BookedUi/region"
        private const val DAEMON = "/system/bin/epdbridge"
        /** Where requests go instead of the ring, in tests. */
        @JvmStatic var sink: ((Rect, Int) -> Unit)? = null

        const val WAVE_REGAL = 5
        /** GC16: the full grey pass (a partial of it cleans without flashing the rest of the screen) */
        const val WAVE_GC16 = 2
        const val PAD = 12
        const val FLAG_LIVE_BOX = 128
        /** With the live box: it is about to move; it holds a still picture, not to be painted as a live frame. */
        const val LIVE_MOVES = 1
        const val LIVE_STILL = 2
        const val FLAG_CLEAN = 1

        // struct ering { u32 magic, version; volatile u32 head; u32 tail_seen;
        //                struct { u16 x,y,w,h; u8 wave,flags; u16 seq; } slot[256]; }   (epdbridge.c)
        private const val MAGIC = 0x52445045       // 'E','P','D','R' little endian
        private const val RING_SLOTS = 256
        private const val SLOT_BYTES = 12
        private const val OFF_MAGIC = 0
        private const val OFF_VERSION = 4
        const val OFF_HEAD = 8
        const val OFF_SLOTS = 16
        const val RING_BYTES = OFF_SLOTS + RING_SLOTS * SLOT_BYTES   // 3088

        fun box(cx: Int, w: Int, top: Int, bottom: Int, pad: Int): Rect =
            Rect(cx - (w + 1) / 2 - pad, top - pad, cx + (w + 1) / 2 + pad, bottom + pad)

        fun put(buf: ByteBuffer, head: Int, r: Rect, wave: Int, seq: Int, flags: Int = 0) {
            val slot = OFF_SLOTS + (head and (RING_SLOTS - 1)) * SLOT_BYTES
            buf.putShort(slot + 0, r.left.coerceIn(0, 0xFFFF).toShort())
            buf.putShort(slot + 2, r.top.coerceIn(0, 0xFFFF).toShort())
            buf.putShort(slot + 4, r.width().coerceIn(1, 0xFFFF).toShort())
            buf.putShort(slot + 6, r.height().coerceIn(1, 0xFFFF).toShort())
            buf.put(slot + 8, wave.toByte())
            buf.put(slot + 9, flags.toByte())           // flags: 0 a plain partial; bit 0 would be a flash-clean; 128 the live box
            buf.putShort(slot + 10, seq.toShort())
        }

        /** [r] in screen pixels at display [rotation] to the panel's natural (portrait) pixels. */
        fun toPanel(r: Rect, rotation: Int, panelW: Int, panelH: Int): Rect = when (rotation) {
            Surface.ROTATION_90 -> Rect(panelW - r.bottom, r.left, panelW - r.top, r.right)
            Surface.ROTATION_180 -> Rect(panelW - r.right, panelH - r.bottom, panelW - r.left, panelH - r.top)
            Surface.ROTATION_270 -> Rect(r.top, panelH - r.right, r.bottom, panelH - r.left)
            else -> Rect(r)
        }
    }
}
