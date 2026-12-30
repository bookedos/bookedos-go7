// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.ui

import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.widget.ScrollView

/**
 * The app's scrolling page, made for the panel (2026-09-24: "Scrolling in items such as web catalogs has a lot of
 * ghosting. Enhance the scrolling refresh and logic for those to work significantly better").
 *
 * Measured on the Go 7 the same night, a flick through a catalog in the dark palette: Android animated the fling for about
 * two seconds, the daemon painted one partial of the list a second into it (its never-settles paint, with the fling's
 * frames still landing), then its settle, and nothing ever cleaned the list: this app owns its cleans, so the daemon's
 * periodic one stands aside (selfclean_pkgs in epdbridge.c), and no screen asked for one on a scroll. Every scroll left the
 * rows before it on the glass, worst with white text on black.
 *
 * About opts into continuous touch scrolling for long descriptions and reviews. It leaves
 * refresh scheduling to the OS and keeps explicit page turns for the hardware keys.
 *
 * Other lists use the original paged behavior:
 *  - a flick is a page: the list jumps a screenful less a tenth (the row on the edge shows again at the other), from where
 *    the gesture started, in one frame and no animation. A flick after a drag of more than a page goes on to the next
 *    whole page.
 *  - a drag follows the finger as ever, and a pause on the glass gets the daemon's partial, so the list can be placed; let
 *    go slower than a flick ([FLICK_DP_S]) it stays where the finger left it, with no glide after (Android glides after
 *    anything over 50 dp a second, which on the panel is a page jumped for a drag that was placing the list).
 *  - once the finger lifts from a gesture that moved the list, one clean of just the list's box ([PanelClean.scrolled]):
 *    the header over it does not flash. It is asked once the list's last picture is up ([cleanWhenShown]), not before.
 *  - nothing animates by itself: no stretch at the ends, no smooth scroll, no scroll bar that fades (a fade is a run of
 *    repaints on the panel).
 *
 * Not the side buttons: their PAGE_DOWN reaches a list only from the second press on (measured on the Go 7), since Android
 * spends the first key after a touch on leaving touch mode and focusing the header's Back. Paging with them would mean the
 * lists taking the focus in touch mode on every screen, the search and sign-in fields' included.
 */
class InkScroll(ctx: Context, private val continuous: Boolean = false) : ScrollView(ctx) {

    /** Where the list was as the finger went down: a flick's page is from there. */
    private var startY = 0
    /** A finger is on the list. */
    private var touching = false
    /** This gesture's flick has jumped, and asked its clean. */
    private var paged = false
    /**
     * This gesture's finger has moved the list, whether or not it ends where it started. Not where the list ends up: a
     * tap on a field half out of sight scrolls it into view as the finger lifts, which is no drag and asks no clean (it
     * would flash as the keyboard comes up), and a drag down and back to the start painted its rows all the same.
     */
    private var dragged = false
    /** A move of the finger is being handed down: a scroll now is the drag's. */
    private var moving = false
    /** Cleans asked for: one still waiting gives way to a later gesture's ([cleanWhenShown]). */
    private var cleans = 0

    init {
        overScrollMode = OVER_SCROLL_NEVER
        isSmoothScrollingEnabled = false
        isVerticalScrollBarEnabled = false
    }

    /**
     * Paged as a book's page (a dialog's text with its [ScrollRail], 2026-10-16): each move goes to the panel as a page
     * turn of [turnArea]'s box ([UpdateQuality.TURN]) instead of the list's clean.
     */
    var turns = false
    /** What a turn repaints: the list with its rail. Null, the list's own box. */
    var turnArea: View? = null
    /** Told of every move and every new layout (the rail's marker and arrows follow the list). */
    var onMoved: (() -> Unit)? = null

    /** [turnArea]'s box on the screen, or null for the list's own. */
    internal fun turnBox(): android.graphics.Rect? = turnArea?.let { PanelClean.screenBox(it) }

    /** A page on ([dir] 1) or back (-1), from where the list is: the rail's arrows and the side buttons. False at an end. */
    fun pageBy(dir: Int): Boolean {
        if (!turns) return jumpTo(scrollY + dir * page())
        val to = (scrollY + dir * page()).coerceIn(0, range())
        if (to == scrollY) return false
        // no finger's frames on their way here: the turn is announced and asked with the jump, before its frame, as a
        // book's page is, and the daemon paints the frame that lands as that one request (no settle of its own first)
        cleans++
        PanelClean.turnStarting(this)
        scrollTo(scrollX, to)
        PanelClean.scrolled(this)
        return true
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        onMoved?.invoke()
    }

    /** The height the list is seen in. */
    private fun viewport() = height - paddingTop - paddingBottom

    /** How far the list can scroll: ScrollView's own measure (its getScrollRange is private). */
    fun range(): Int = if (childCount == 0) 0 else (getChildAt(0).height - viewport()).coerceAtLeast(0)

    /** A page: the viewport less a tenth, so the row cut by one edge is whole at the other. */
    fun page(): Int = (viewport() - viewport() / 10).coerceAtLeast(1)

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (continuous) {
            // Even a drag beginning on a child button should receive movement without batching.
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) requestUnbufferedDispatch(ev)
            return super.dispatchTouchEvent(ev)
        }
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) { startY = scrollY; touching = true; paged = false; dragged = false }
        moving = ev.actionMasked == MotionEvent.ACTION_MOVE
        val r = try { super.dispatchTouchEvent(ev) } finally { moving = false }
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            touching = false
            // a drag not flicked into a page: its clean, once its last frame is up
            if (dragged && !paged) cleanWhenShown()
        }
        return r
    }

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        if (moving) dragged = true
        onMoved?.invoke()
    }

    /** Pixels a second a finger let go at is a flick. */
    private val flick = Design.dp(ctx, FLICK_DP_S)

    /**
     * Android's glide after a finger let go while moving ([velocityY] > 0 goes down the list): a flick is a page from where
     * the gesture started, at once; slower, the list stays where it was left. A flick back against the drag is a page
     * from where the list is: from the start it would jump past the rows the drag had just left.
     */
    override fun fling(velocityY: Int) {
        if (continuous) {
            // A short, interruptible coast retains context without jumping a page on release.
            val limit = Design.dp(context, 900f)
            super.fling(velocityY.coerceIn(-limit, limit))
            return
        }
        if (kotlin.math.abs(velocityY) < flick) return
        val dir = if (velocityY > 0) 1 else -1
        val from = if (touching) startY else scrollY
        val moved = (scrollY - from) * dir
        val to = if (moved < 0) scrollY + dir * page() else from + dir * maxOf(1, (moved + page() - 1) / page()) * page()
        // already there (a drag of exactly whole pages, an end): no jump, and the lift asks the drag's clean
        paged = jumpTo(to)
    }

    /** To [y] in one frame, then its clean. False when the list is already there (at an end), and nothing is asked. */
    private fun jumpTo(y: Int): Boolean {
        val to = y.coerceIn(0, range())
        if (to == scrollY) return false
        if (turns) PanelClean.turnStarting(this)
        scrollTo(scrollX, to)
        cleanWhenShown()
        return true
    }

    /**
     * The list's clean, once what it shows now is up: [SHOWN_FRAMES] frames on, then asked with a frame drawn after it.
     *
     * Not asked before the frame, as [PanelClean.changed] asks a page's: a scroll has frames of the drag still on their
     * way, and the daemon counts any frame it sees in the pass that reads the request as that request's (pen_pump drains
     * the ring just before the frame is marked, epdbridge.c). The clean went out over a picture from before the jump, and
     * the jump's own frame came after it as the settle's partial, the very thing that ghosted (review, 2026-09-24 night).
     * Asked once the jump's frame and every one before it have been put up, whatever frame the daemon then paints is the
     * list as it stays, and the frame drawn after the request lets it go at once rather than after the daemon's 0.3 s.
     * A later gesture's clean takes the place of one still waiting.
     */
    private fun cleanWhenShown() {
        if (turns) PanelClean.turnStarting(this)
        val n = ++cleans
        fun hop(left: Int) {
            postOnAnimation {
                if (n != cleans) return@postOnAnimation
                if (left > 1) hop(left - 1) else { PanelClean.scrolled(this); invalidate() }
            }
        }
        hop(SHOWN_FRAMES)
    }

    companion object {
        /**
         * The speed at which a finger let go is a flick, in dp a second: a list being placed moves at about 600 (10 cm a
         * second) and slows as it is let go, a flick leaves at 2000 and more.
         */
        const val FLICK_DP_S = 800f
        /**
         * Frames from a jump to its clean: the jump is drawn in the first, queued at its end, taken up by the compositor in
         * the second and on the glass by the third, about 50 ms.
         */
        const val SHOWN_FRAMES = 3
    }
}
