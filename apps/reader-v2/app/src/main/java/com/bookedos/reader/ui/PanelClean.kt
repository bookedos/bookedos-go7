// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import android.widget.Toast
import com.bookedos.reader.epd.EpdBridgeBackend
import com.bookedos.reader.epd.InFront
import com.bookedos.reader.epd.UpdateQuality
import java.util.WeakHashMap

/**
 * Full-mode cleans for the residue no page turn will clear: a dialog's window going, a toast fading
 * (2026-09-23, the same fix as BookedNotes 23j).
 *
 * A dialog is a window of its own, and the system takes it away some frames after its dismiss
 * callback; a keyboard it raised goes after that. What was under it reaches the panel as the
 * daemon's settled partial, and a partial only drives the pixels the driver thinks changed, so the
 * card's black border and buttons stayed behind as a ghost. The reading screen asked for a repaint
 * when the note card closed, but a whole-page TEXT is not posted at all (EpdBridgeBackend.wouldFlash),
 * so both of its requests were no-ops. The other screens (library, settings, catalogs, dictionaries)
 * had no channel to the daemon to ask for anything. And the daemon's own periodic clean stands aside
 * for this package (selfclean_pkgs in epdbridge.c), because the reader schedules its own; so a ghost
 * on those screens had nothing that would ever clear it.
 *
 * A toast is the other one. The system fades it out a frame at a time, the daemon paints the fade in
 * the fast two-tone waveform, and its settle afterwards drives nothing ("0 frames: nothing to drive",
 * measured in BookedNotes), so the pill and its words stay.
 *
 * So: one clean of the whole screen once a dialog has gone, and one of the bottom band once a toast
 * has. Dialogs that lead into one another (a menu, then its confirmation) collapse into a single clean
 * after the last, since a clean with a dialog still up would only flash the dialog. The same one clean
 * once a keyboard raised by the screen's own field has gone (the shelf's search), which no dialog marks.
 *
 * A clean is only ever for the screen that is still in front when it is due. A dialog that opens
 * another screen (the book menu's Open, "Added to your library", Open) left its clean waiting, and it
 * went out over the new screen as that opened: a second whole-screen flash after the reader's own.
 *
 * Every screen in the app shares the one ring file with the reading screen; the daemon reads it for
 * whichever package is in front. Each backend reads the ring's head from the file before writing, and
 * all of them write from the main thread, so a second writer is safe.
 */
object PanelClean {

    /** Past a dialog's dismiss callback: its window, and a keyboard it raised, go some frames later. */
    const val AFTER_DIALOG_MS = 450L
    /**
     * Past the frame of a screen that has taken another's place ([screenChanged]): the compositor shows a committed frame
     * a vsync or two later (32 ms on this panel), and the request must find it there.
     */
    const val AFTER_FRAME_MS = 70L
    /** How often a clean that goes with its screen's first frame looks again for the window's focus ([early]). */
    const val FOCUS_POLL_MS = 16L
    /**
     * How long, from the moment a screen took another's place, its clean may hold the panel: the latest the clean is
     * asked ([AFTER_DIALOG_MS]), the daemon's wait for the app's frame before it sends (0.3 s), and the 1.5 s after the
     * send in which the daemon takes any change on the screen for part of that update and paints nothing for it. A
     * change the app makes outside its own window (the quiet's icon in the status bar, [Quiet.LINGER_MS]) keeps clear of
     * it, or it is not put on the glass.
     */
    const val HOLDS_PANEL_MS = AFTER_DIALOG_MS + 300L + 1_500L
    /** Past onToastHidden: the fade's last frames still land a few hundred ms after it (measured on the panel). */
    const val AFTER_TOAST_MS = 800L
    /** The bottom of the screen a system toast can occupy, pill, shadow and margin (measured at 1486..1580 of 1680). */
    const val TOAST_BAND_DP = 160f

    private val main = Handler(Looper.getMainLooper())
    private var backend: EpdBridgeBackend? = null
    private val open = WeakHashMap<Dialog, Boolean>()
    private var pending: Runnable? = null
    /**
     * The screen [pending] is for. Only that screen's own changes stand aside for it: a clean that some other screen left
     * waiting (Settings' dialog, then Back to the shelf and a tab tapped at once) posts nothing once its screen has left
     * the front, and the change would have gone unasked for (review 2, S7).
     */
    private var pendingFor: java.lang.ref.WeakReference<Activity>? = null
    /** A whole-screen clean of [a]'s is on its way. */
    private fun cleanComing(a: Activity) = pending != null && pendingFor?.get() === a
    /**
     * The popup on screen (the shelf's sort menu), if any: no clean until it has gone, whichever order things close in.
     * Held weakly and asked whether it is still showing and attached, as the dialogs are: a popup taken off the screen
     * with its activity (a rotation) gets no dismiss callback, and must not hold every later clean back.
     */
    private var popup: java.lang.ref.WeakReference<android.widget.PopupWindow>? = null
    /** [a]'s own popup is up. Only [a]'s: a library left stopped behind the reading screen must not hold its cleans. */
    private fun popupUp(a: Activity): Boolean =
        popup?.get()?.let { it.isShowing && it.contentView?.isAttachedToWindow == true && activityOf(it.contentView.context) === a } == true

    /**
     * The clean for residue a partial cannot reach: what a window over the screen (a dialog, a popup, the keyboard) or a
     * toast's fade left on pixels the daemon has already repainted, so the driver holds them as right and no partial
     * drives them. The palette's clean: the flash in the light, the daemon's dark clean on dark pages (every background
     * pixel pushed to black again, nothing bright; EpdBridgeBackend.waveFor, 2026-09-26).
     */
    private fun residue() = UpdateQuality.CLEAN

    /**
     * When a whole-screen flash was last asked for (uptime): a dialog's clean going out (a held one released, a popup's,
     * a dialog's), or a reading screen's Flash the screen ([flashAsked]). A clean of the page asked no later than that
     * stands aside ([standsAside]): the flash paints its change too, and the two together were a whole-page pass stacked
     * on the flash as the driver started it (review 2026-09-24).
     */
    @Volatile var flashAskedAt = -1L
        private set

    /** A reading screen has asked for a whole-screen flash (Clean the screen). */
    fun flashAsked() { flashAskedAt = android.os.SystemClock.uptimeMillis() }

    /**
     * A clean of [a]'s own, asked at [since] (uptime) and due now, is not sent: a flash asked for since, or a
     * whole-screen clean of [a]'s on its way or held for a page, paints the change; one of [a]'s dialogs or popups, or the
     * keyboard, is up (a pass now would paint it coming up, and its own clean as it goes covers the page). The reading
     * screens' check, as [changed] makes its own.
     */
    fun standsAside(a: Activity, since: Long): Boolean =
        flashAskedAt >= since || cleanComing(a) || held.containsKey(a) || anyDialogUp(a) || popupUp(a) || imeUp(a)

    /** Where the requests go. The daemon's ring on the device; a recorder in the tests. */
    @JvmStatic var sink: ((Activity, Rect, UpdateQuality) -> Unit)? = null

    // ------------------------------------------------------------------ dialogs

    /** A dialog of this app is on screen. A clean now would only flash it, so one that was waiting stops. */
    fun dialogShown(d: Dialog) {
        open[d] = true
        pending?.let { main.removeCallbacks(it) }; pending = null; pendingFor = null
        // dark pages: the dialog coming is announced as a turn, so the daemon paints it in the page-turn table rather than
        // its clean table (2026-10-16 late: the clean table's reset swing left the dialog in the glass, past a restart)
        if (sink == null && EpdBridgeBackend.darkPages) activityOf(d.context)?.let { a -> if (a is LibraryActivity && InFront.resumed(a)) backendFor(a)?.turnHint() }
    }

    /** A dialog has gone: one clean of the whole screen once its window has, unless another dialog is up by then. */
    fun dialogGone(d: Dialog, ctx: Context) {
        open.remove(d)
        val a = activityOf(ctx) ?: return
        // Dark pages (2026-10-16 late: "still residue after closing the libby modal", even after the app was
        // restarted; rotating cleared it): the screen under the dialog goes to the panel as a book's page turn, one
        // update in the page-turn table asked now, before its frame. The clean table (request 7) that the dark clean
        // used left the dialog's text and border in the black; with the page-turn table it did not (tested on the Go 7
        // with every clean switched: no residue after a close, but book pages then left residue going home, so only
        // a dialog's going is moved). The light palette keeps its clean.
        // The library only: a reading screen's dialog often answers with a page, whose clean waits for it (held).
        if (a is LibraryActivity && EpdBridgeBackend.darkPages && !held.containsKey(a) && !anyDialogUp(a) && InFront.resumed(a)) {
            pending?.let { main.removeCallbacks(it) }; pending = null; pendingFor = null
            if (sink == null) backendFor(a)?.turnHint()
            screenOf(a)?.let { post(a, it, UpdateQuality.TURN) }
            return
        }
        cleanSoon(a)
    }

    /**
     * [a]'s whole screen has changed in place, with no dialog to mark it (the Libby code screen giving way to the linked
     * one): the same one clean as after a dialog, once the new views are drawn.
     */
    /**
     * [a] has taken another screen of this app's place, on dark pages ([ScreenCleans]): the daemon is told a page turn is
     * under way, so the new screen it finds is painted once in the page-turn table and not cleaned. Nothing else is asked;
     * a clean already waiting for the screen left goes.
     */
    fun screenTurned(a: Activity) {
        pending?.let { main.removeCallbacks(it) }; pending = null; pendingFor = null; framed = null
        if (sink == null && InFront.resumed(a)) backendFor(a)?.turnHint()
    }

    fun screenChanged(a: Activity) = cleanSoon(a, withFrame = true)

    /**
     * [a]'s whole screen redrawn on dark pages, asked as a screen's return is ([flash] with its page): one update of the
     * dark table that paints and cleans, at once. For a redraw that comes on the heels of a return (the shelf's Libby
     * check answering 0.7 s after the shelf came back): its partial went out on the fast table over the covers and left
     * their greys on the glass (2026-11-14: "residue ... only on the book thumbnails"). A clean already on its
     * way paints it too.
     */
    fun repainted(a: Activity) {
        if (cleanComing(a) || held.containsKey(a)) return
        if (!inFront(a) || anyDialogUp(a) || popupUp(a) || imeUp(a)) return
        // the dark clean with its page, not the return's flash: the return has just cleaned the covers, which this redraw
        // leaves as they are, and a second flash 0.7 s after the first is only a flash
        val box = screenOf(a) ?: return
        post(a, box, residue()); post(a, box, UpdateQuality.TEXT)
    }

    /**
     * [a] has come to the front from outside the app on light pages (launched from the home screen, back from another
     * app): one clean of the whole screen [LAUNCH_CLEAN_MS] on, once its first frame is up, if [a] is still in front.
     * Not [cleanSoon]'s waiting clean: that one makes every request asked meanwhile stand aside, and a screen's own first
     * requests (its list, its page) must still go. The tests see it through [launchSink].
     */
    fun launched(a: Activity) {
        if (sink != null) { launchSink?.invoke(a); return }
        main.postDelayed({ if (!a.isDestroyed && !a.isFinishing && InFront.resumed(a) && !anyDialogUp(a)) screenOf(a)?.let { post(a, it, UpdateQuality.RESET) } }, LAUNCH_CLEAN_MS)
    }
    /** For the tests: told of each [launched] while [sink] is set. */
    @JvmStatic var launchSink: ((Activity) -> Unit)? = null
    const val LAUNCH_CLEAN_MS = 300L   /* in either palette: on dark pages the clean is the dark clean, which follows the settle */

    /**
     * The keyboard of a field in [a]'s own window has gone (the shelf's search field; Eink.insetForStatusBar sees it
     * go). It covered half the screen, and the daemon's own clean after a keyboard only follows two-tone painting,
     * which this app's quality updates never are, so its outline stayed until some dialog or toast came along.
     */
    fun keyboardGone(a: Activity) = cleanSoon(a)

    /**
     * One clean of [a]'s whole screen once a window over it has had time to go: only if [a] is still the screen in front
     * by then (not finishing, its window focused), since the clean is for its page and would only flash another; and
     * not while one of its dialogs or its popup is up.
     */
    private fun cleanSoon(a: Activity, withFrame: Boolean = false) {
        // a screen already left (the shelf's keyboard going as Settings opens over it) asks nothing, and does not take the
        // place of the clean the screen now in front has waiting (review, S7)
        if (!InFront.resumed(a)) return
        pending?.let { main.removeCallbacks(it) }
        val r = Runnable {
            pending = null; pendingFor = null
            // the page a dialog's answer asked for is still on its way: the clean goes when it lands (release)
            held[a]?.let { it.due = true; return@Runnable }
            if (inFront(a) && !anyDialogUp(a) && !popupUp(a)) flash(a, withPage = withFrame)
        }
        pending = r; pendingFor = java.lang.ref.WeakReference(a)
        main.postDelayed(r, AFTER_DIALOG_MS)
        if (!withFrame) return
        // A screen in another's place has no window that needs time to go: its clean goes with its own first frame,
        // [AFTER_FRAME_MS] after that frame is committed, and the fixed wait above is only for a screen that draws nothing
        // new. The fixed wait alone lost a race once the app was no longer a debuggable build (2026-10-01): the shelf then
        // drew its frame 0.1 s after coming back, the daemon's own settle painted it 0.2 s later as a partial, and the
        // clean, asked 0.45 s after the return, flashed over a shelf already on the glass another 1.5 s on (two updates
        // where there had been one; traces open-trace-20261001-2229 and -2235). Asked with the frame, the request is in
        // the daemon's hands before its settle is due, which stands aside for it.
        framed = r
        val root = a.window?.decorView ?: return
        if (!root.isAttachedToWindow) return
        root.viewTreeObserver.registerFrameCommitCallback { main.post { screenFrame(a) } }
    }

    /** The clean of a screen in another's place that still waits for that screen's first frame ([cleanSoon]). */
    private var framed: Runnable? = null

    /**
     * [a]'s first frame since it took another screen's place has been committed: its clean goes [AFTER_FRAME_MS] from
     * now, if it is still the one waiting. A clean that waits for a window to go (a dialog's, the keyboard's) is not
     * this one and keeps its own time.
     */
    internal fun screenFrame(a: Activity) {
        val r = framed ?: return
        if (pending !== r) { framed = null; return }   // that clean has gone already, or another has taken its place
        if (pendingFor?.get() !== a) return            // a frame of the screen just left: the clean waits for its own screen's
        framed = null
        main.postDelayed({ early(a, r) }, AFTER_FRAME_MS)
    }

    /**
     * [a]'s clean [r], gone with its first frame rather than at the fixed wait, once [a] is the screen on the glass. A
     * screen that comes back is resumed and draws before its window has the focus, some tens of ms later on a busy
     * device; run then, the clean found the screen "not in front" ([inFront] wants the focus), asked nothing and was
     * spent, and the shelf came back from a book as the daemon's settled partial with no clean at all (2026-10-02 on the
     * Go 7: 3 returns of 9 while a screenshot was being taken; the fixed wait, which was all there was until 10-01n,
     * never ran that early). So while [a] is resumed and only the focus is missing, it looks again every
     * [FOCUS_POLL_MS]; the fixed wait's run still stands behind it and ends the looking, with the answer it always gave.
     */
    private fun early(a: Activity, r: Runnable) {
        if (pending !== r) return                      // gone at the fixed wait, or another clean has taken its place
        if (!a.hasWindowFocus() && !a.isDestroyed && !a.isFinishing && InFront.resumed(a)) { main.postDelayed({ early(a, r) }, FOCUS_POLL_MS); return }
        main.removeCallbacks(r); r.run()
    }

    /** [a]'s whole screen, cleaned for residue ([residue]); a page clean asked before it stands aside ([flashAskedAt]). */
    private fun flash(a: Activity, withPage: Boolean = false) {
        val box = screenOf(a) ?: return
        flashAskedAt = android.os.SystemClock.uptimeMillis()
        post(a, box, residue())
        // A screen back in another's place on dark pages (the shelf after a book): the page asked for with the clean, so
        // the daemon sends the two as one update of the dark table at once ("sent as the clean itself"), which clears the
        // book's page and the text. The shelf's covers get their own deep pass after it (LibraryActivity.coversClean).
        // The flash before it (a deep pass and the daemon's GC16 over the whole screen) was two more flashes for nothing
        // the dark update and the covers' pass did not already do (2026-11-14: "way too many flashes")
        if (withPage && com.bookedos.reader.epd.EpdBridgeBackend.darkPages) post(a, box, UpdateQuality.TEXT)
    }


    /**
     * The last pass of a screen's clean on dark pages: its whole page in one update of the dark table (a clean with its
     * page: "sent as the clean itself"), [DARK_FINISH_MS] on, once the full pass before it is on the glass. Also after the
     * app opens from the home screen, whose full pass is the daemon's own (ScreenCleans). Only if [a] is still in front,
     * with nothing over it.
     */
    fun darkFinish(a: Activity) {
        if (sink != null || !com.bookedos.reader.epd.EpdBridgeBackend.darkPages) return
        main.postDelayed({
            if (!inFront(a) || anyDialogUp(a) || popupUp(a) || imeUp(a)) return@postDelayed
            val box = screenOf(a) ?: return@postDelayed
            post(a, box, residue()); post(a, box, UpdateQuality.TEXT)
        }, DARK_FINISH_MS)
    }
    /**
     * A deep clean of one box of pictures on [a]'s screen (a row of covers on the shelf), on dark pages, after the page's
     * own clean has ended on the dark table: that table renders a picture's greys a little off, and a faint residue stayed
     * on the covers (2026-11-14: "a very deep clean on only the images"). The box holds pictures and the black
     * between them, no text, so the light table it ends on leaves no white text ghost. Only if [a] is in front with nothing
     * over it.
     */
    fun picturesClean(a: Activity, box: Rect) {
        if (sink != null || !com.bookedos.reader.epd.EpdBridgeBackend.darkPages) return
        if (cleanComing(a) || held.containsKey(a) || !inFront(a) || anyDialogUp(a) || popupUp(a) || imeUp(a)) return
        // the flash, marked steady: the covers are on the glass already, so the daemon sends it when the panel is free
        // instead of holding it 1.5 s for a frame that is not coming, and sends the deep pass alone, without its GC16
        // (epdbridge.c, flag bit 6: "tighten the timing", then "way too many flashes")
        val b = backendFor(a) ?: return
        if (b.fastPathAvailable) b.requestWave(box, com.bookedos.reader.epd.EpdBridgeBackend.WAVE_GC16,
            com.bookedos.reader.epd.EpdBridgeBackend.FLAG_FLASH or com.bookedos.reader.epd.EpdBridgeBackend.FLAG_STEADY)
    }

    /** The full pass (the deep pass and its GC16, about 1.1 s) is on the glass by then. */
    const val DARK_FINISH_MS = 1300L


    // ------------------------------------------------------------------ a screen redrawn in place by the app

    /**
     * [a] is drawing something new in place, with no window coming or going to mark it: ask the panel for it now, [q] over
     * [area] (the whole screen when null). Asked as the change is made, before its frame, as the reading screen asks for
     * a turned page: the daemon holds an app's request until the app's next frame lands (qreq_frame, epdbridge.c
     * ering_quality_tick), or 0.3 s at most, and paints that frame. Without it the shelf relied on the daemon's settle
     * noticing a lone frame after a still moment, which on the Go 7 it did not for 5 of 20 tab switches tapped with a
     * finger (2026-09-24): the glass kept the tab left behind. Requests made together are one box to the daemon, the
     * cleaner quality winning. Any change stands aside for a whole-screen clean of [a]'s already on its way (a dialog, a
     * popup or the keyboard going); nothing is asked while one of [a]'s dialogs or popups is up, or when [a] is not in
     * front. While the keyboard is up, its own clean as it goes covers the page ([keyboardGone]).
     */
    fun changed(a: Activity, q: UpdateQuality, area: Rect? = null, redo: (() -> Rect?)? = null) {
        // a whole-screen clean already on its way (a dialog, a popup or the keyboard going) paints this too; asking as
        // well would be a second flash (review R3)
        if (cleanComing(a) || held.containsKey(a)) return
        if (!inFront(a) || anyDialogUp(a) || popupUp(a)) return
        if (imeUp(a)) {
            // While the keyboard is up, the shelf changes with every letter that narrows it, and the keyboard's clean when
            // it goes covers them. A page swapped under it (the search key on an empty field going back to Browse, a tab
            // tapped while typing) is not cleaned now as well: that flash had the keyboard still on the glass and a second
            // came as it went (review 2, S2). It gets a partial of what shows above the keyboard, and that one clean.
            if (q != UpdateQuality.CLEAN) return
            aboveIme(a, redo?.invoke() ?: area ?: screenOf(a))?.let { post(a, it, UpdateQuality.TEXT) }
            return
        }
        val box = area ?: screenOf(a) ?: return
        // the same path in either palette since 2026-09-26 (a clean on dark pages is the daemon's dark clean, which waits
        // for its own settle of the frame)
        post(a, box, q)
        val root = a.window?.decorView ?: return
        if (!root.isAttachedToWindow) return
        val at = android.os.SystemClock.uptimeMillis()
        root.viewTreeObserver.registerFrameCommitCallback {
            val took = android.os.SystemClock.uptimeMillis() - at
            main.post { lateFrame(a, q, box, redo, took) }
        }
    }

    /**
     * The frame of a change asked for in [changed] ([q] over [box]) committed [tookMs] after the request. A frame that
     * takes longer than the daemon waits for it (a slow render) lands after the box has gone out with the old picture, so
     * one that came late ([reask]) is asked for again, over the area as laid out by then ([redo], else the same box), and
     * only ever as a partial: a second whole-screen clean would be a second flash, the first of it over the old picture
     * (review R1). A whole-screen clean with no [redo] is not asked again. Nothing while a clean of [a]'s is on its way,
     * the keyboard, a dialog or a popup is up, or [a] is not in front.
     */
    internal fun lateFrame(a: Activity, q: UpdateQuality, box: Rect, redo: (() -> Rect?)?, tookMs: Long) {
        if (!reask(tookMs)) return
        if (cleanComing(a) || held.containsKey(a) || !inFront(a) || anyDialogUp(a) || popupUp(a) || imeUp(a)) return
        val again = redo?.invoke() ?: if (q == UpdateQuality.CLEAN) null else box
        if (again != null) post(a, again, UpdateQuality.TEXT)
    }

    /**
     * Whether a change's frame committed [tookMs] after its request came too late for the daemon's wait (so it is asked
     * for again), and not so late that it is some other frame (with nothing to draw, the callback waits for whatever
     * frame comes next, maybe much later and for something else).
     */
    fun reask(tookMs: Long): Boolean = tookMs in (LATE_FRAME_MS + 1)..LATE_FRAME_LIMIT_MS

    /** Under the daemon's 0.3 s wait for an app's frame (qreq_frame, epdbridge.c), less its loop's lap and the drain. */
    const val LATE_FRAME_MS = 220L
    /** A frame committed later than this after a [changed] is not that change's. */
    const val LATE_FRAME_LIMIT_MS = 1500L

    /** The keyboard is up over [a]. */
    private fun imeUp(a: Activity): Boolean =
        try { a.window?.decorView?.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == true } catch (_: Exception) { false }

    /** What of [box] shows above the keyboard over [a], under nine tenths of the screen's height (a partial that tall is not sent). */
    private fun aboveIme(a: Activity, box: Rect?): Rect? {
        val screen = screenOf(a) ?: return null
        val r = Rect(box ?: return null)
        if (!r.intersect(screen)) return null
        val ime = try { a.window?.decorView?.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.ime())?.bottom ?: 0 } catch (_: Exception) { 0 }
        r.bottom = minOf(r.bottom, screen.bottom - ime, r.top + screen.height() * 9 / 10 - 1)
        return if (r.isEmpty) null else r
    }

    /**
     * [v]'s part of the screen, as far as it shows, cut to just under nine tenths of the screen's height: a partial
     * ([UpdateQuality.TEXT]) that tall or taller both ways is not sent at all (EpdBridgeBackend.wouldFlash, the daemon
     * would flash it), and a page under a header is just about that tall (1512 of 1680 on the Go 7). Null when [v] is
     * not on screen.
     */
    fun partialArea(a: Activity, v: android.view.View): Rect? {
        val r = Rect()
        if (!v.isShown || !v.getGlobalVisibleRect(r) || r.isEmpty) return null
        val screen = screenOf(a) ?: return r
        val most = screen.height() * 9 / 10 - 1
        if (r.height() > most) r.bottom = r.top + most
        return r
    }

    /**
     * [p], a popup of [a], has changed what it shows while open (the Libby filter panel's choices): a partial of just its
     * box. Its window is over the page, so nothing else is asked while it is up ([changed]); this is its own paint.
     */
    fun popupChanged(a: Activity, p: android.widget.PopupWindow) {
        val v = p.contentView ?: return
        // not inFront(a): a focusable popup takes the focus from [a]'s window while it is up
        fun up() = p.isShowing && v.isAttachedToWindow && !a.isDestroyed && !a.isFinishing && InFront.resumed(a) && !anyDialogUp(a)
        fun ask() { val xy = IntArray(2).also { v.getLocationOnScreen(it) }; post(a, Rect(xy[0], xy[1], xy[0] + v.width, xy[1] + v.height), UpdateQuality.TEXT) }
        if (up()) ask()
    }

    /**
     * [v], a scrolling list ([InkScroll]), has come to rest somewhere new and its picture is up: one clean of just its box,
     * the header over it left alone. A scroll replaces nearly every row on the glass, and the daemon's settle after it is
     * a partial, which in the dark palette left the rows before it showing through (2026-09-24). Through [changed]
     * on the screen itself, with its manners (a dialog, a popup or the keyboard up, a clean of the whole screen on its
     * way). A list in a window of its own over the screen (the Libby filter's libraries in a popup, the Subjects in a
     * dialog) is that window's own paint, as [dialogChanged] is: its box, while its screen is resumed.
     */
    fun scrolled(v: android.view.View) {
        val a = activityOf(v.context) ?: return
        // a paged list ([InkScroll.turns], a dialog's with its rail): the box turned as a page, no clean (2026-10-16)
        val q = if ((v as? InkScroll)?.turns == true) UpdateQuality.TURN else UpdateQuality.CLEAN
        val box = (if (v is InkScroll) v.turnBox() else null) ?: screenBox(v) ?: return
        if (v.rootView === a.window?.decorView) changed(a, q, box)
        else if (!a.isDestroyed && !a.isFinishing && InFront.resumed(a)) post(a, box, q)
    }

    /**
     * [v], a paged list ([InkScroll.turns]), is about to turn: on dark pages the daemon is told a page turn is under way
     * (EpdBridgeBackend.turnHint, the reader's own), so the change it then finds is painted as a turn and not cleaned as
     * a dark page change (2026-10-16: without it a dialog's paging got a whole-screen dark clean after its update).
     */
    fun turnStarting(v: android.view.View) {
        if (sink != null || !EpdBridgeBackend.darkPages) return
        val a = activityOf(v.context) ?: return
        if (!a.isDestroyed && !a.isFinishing && InFront.resumed(a)) backendFor(a)?.turnHint()
    }

    /** What of [v] shows, on the screen: its window's visible part of it, moved by where the window is (a popup's is not at 0,0). */
    internal fun screenBox(v: android.view.View): Rect? {
        val r = Rect()
        if (!v.isShown || !v.isAttachedToWindow || !v.getGlobalVisibleRect(r) || r.isEmpty) return null
        val onScreen = IntArray(2).also { v.getLocationOnScreen(it) }; val inWindow = IntArray(2).also { v.getLocationInWindow(it) }
        r.offset(onScreen[0] - inWindow[0], onScreen[1] - inWindow[1])
        return r
    }

    /**
     * [v], inside one of [a]'s dialogs, is about to change while the dialog is up (a switch in it flipped): a partial of
     * just its box, the dialog's own paint. Asked with the change, before its frame.
     */
    fun dialogChanged(a: Activity, v: android.view.View) {
        fun up() = v.isAttachedToWindow && v.width > 0 && !a.isDestroyed && !a.isFinishing && InFront.resumed(a)
        fun ask() { val xy = IntArray(2).also { v.getLocationOnScreen(it) }; post(a, Rect(xy[0], xy[1], xy[0] + v.width, xy[1] + v.height), UpdateQuality.TEXT) }
        if (up()) ask()
    }

    // ------------------------------------------------------------------ a dialog's answer that moves the page

    /** A screen's dialog clean waiting for a page: [due] once the dialog's window has gone (AFTER_DIALOG_MS). */
    private class Held { var due = false }
    private val held = WeakHashMap<Activity, Held>()

    /**
     * [a]'s answer in a dialog has set a page going (Go to page, a search's Find), and the dialog's one clean is for that
     * page: it waits until [release]. The clean used to go out AFTER_DIALOG_MS after the dismiss whatever had happened, so
     * a search hit found later than that (a page more than about 40 screens away) or a slow render had its flash over the
     * page being left, and the page it jumped to none (R2-1). Held, the clean goes out once both have happened: the
     * dialog's window and keyboard gone, and the page landed.
     */
    fun hold(a: Activity) { held[a] = Held() }

    /**
     * The page [a] held its dialog clean for has landed, or will not come (nothing found, the search stopped). The clean
     * goes now if the dialog's window has already gone, else at its usual time; one clean either way. Not [clean]: [a]
     * has taken the clean over (a sheet it opened meanwhile is cleaned with when it closes), and true comes back when
     * the dialog's window had gone already, so what [a] owes is the dialog's clean (a clean not yet due still goes at
     * its usual time). The clean is the palette's ([residue]); a clean the page asked just before stands aside for it
     * ([standsAside]).
     */
    fun release(a: Activity, clean: Boolean = true): Boolean {
        val h = held.remove(a) ?: return false
        if (!clean) return h.due
        if (!h.due || !inFront(a) || anyDialogUp(a) || popupUp(a)) return false
        flash(a)
        return false
    }

    /**
     * [a] is the screen on the glass: not closing, resumed (a screen that has started another is paused at once, before
     * the new window takes the focus), and its window has the focus (no other screen or the shade over it).
     */
    private fun inFront(a: Activity) = !a.isDestroyed && !a.isFinishing && InFront.resumed(a) && a.hasWindowFocus()

    /** A popup is up: a clean still waiting from a dialog would only flash it; the popup's own clean covers both. */
    fun popupShown(p: android.widget.PopupWindow) { popup = java.lang.ref.WeakReference(p); pending?.let { main.removeCallbacks(it) }; pending = null; pendingFor = null }

    /**
     * A popup of [a] has gone (the shelf's sort menu, a small panel under its button rather than a dialog): the same one
     * clean of the whole screen once its window has, unless a dialog is up by then. Its outline would otherwise stay
     * behind as the dialogs' did.
     */
    fun popupGone(a: Activity) {
        popup = null
        pending?.let { main.removeCallbacks(it) }
        val r = Runnable {
            pending = null; pendingFor = null
            if (inFront(a) && !anyDialogUp(a)) flash(a)
        }
        pending = r; pendingFor = java.lang.ref.WeakReference(a)
        main.postDelayed(r, AFTER_DIALOG_MS)
    }

    /**
     * A dialog of [a] is up: showing and attached. Only [a]'s own count: a dialog on a screen further back must
     * not stop the one in front from cleaning. Attached, because a dialog left open when its activity was
     * destroyed (a rotation) is taken off the screen without a dismiss callback, and would otherwise block
     * every clean after it.
     */
    private fun anyDialogUp(a: Activity): Boolean =
        open.keys.any { activityOf(it.context) === a && it.isShowing && it.window?.decorView?.isAttachedToWindow == true }

    /** Forget every dialog and any clean waiting. For the tests, which share this object across activities. */
    fun reset() { open.clear(); held.clear(); popup = null; pending?.let { main.removeCallbacks(it) }; pending = null; pendingFor = null; framed = null; flashAskedAt = -1L }

    // ------------------------------------------------------------------ toasts

    /** A toast, and a clean of the band it sat in once it has gone. */
    fun toast(a: Activity, text: CharSequence, long: Boolean = false): Toast {
        val t = Toast.makeText(a, text, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT)
        // Measured, and the backend made, now: a toast shown just before finish() is hidden after the
        // activity is gone, and a backend cannot be made from a destroyed activity.
        val band = screenOf(a)?.let { toastBand(it, Design.dp(a, TOAST_BAND_DP)) }
        backendFor(a)
        if (band != null) t.addCallback(object : Toast.Callback() {
            override fun onToastHidden() { main.postDelayed({ post(a, band, residue()) }, AFTER_TOAST_MS) }
        })
        t.show()
        return t
    }

    /** The bottom [bandPx] of [screen], where a system toast sits. */
    fun toastBand(screen: Rect, bandPx: Int): Rect =
        Rect(screen.left, (screen.bottom - bandPx).coerceAtLeast(screen.top), screen.right, screen.bottom)

    // ------------------------------------------------------------------ a line that changes by itself

    /** Pixels around a line's text: the glyphs' anti-aliasing and the tabular digits' side bearings (BookedClock's). */
    const val TEXT_PAD = 12

    /**
     * Show [s] in [v], one centred line that changes by itself (the Libby code's countdown), and ask the panel to paint
     * just that line now, in Regal ([UpdateQuality.TICK]): no flash, and at once rather than whenever the daemon notices
     * a one-character change. The box is the wider of the old text and the new, so a character the line loses is cleared
     * (BookedClock's Panel.digits, the same way).
     *
     * Nothing is asked when the text is unchanged, nor while the line is not really on the glass: [inFront] false (the
     * screen paused), or the window without focus (under the notification shade or a dialog), where a request each second
     * would paint the box over whatever covers it. The text still changes; the screen's next repaint shows it.
     */
    fun text(a: Activity, v: TextView, s: String, inFront: Boolean) {
        val old = v.text.toString()
        if (old == s) return
        val box = if (inFront && v.isLaidOut && v.isShown && v.hasWindowFocus()) textBox(v, old, s) else null
        v.text = s
        if (box != null) post(a, box, UpdateQuality.TICK)
    }

    /** [v]'s line on the screen, as wide as the wider of [a] and [b], centred as the view centres it, padded. */
    private fun textBox(v: TextView, a: String, b: String): Rect {
        val xy = IntArray(2); v.getLocationOnScreen(xy)
        val w = kotlin.math.ceil(maxOf(v.paint.measureText(a), v.paint.measureText(b))).toInt()
        val cx = xy[0] + v.paddingLeft + (v.width - v.paddingLeft - v.paddingRight) / 2
        return Rect(cx - (w + 1) / 2 - TEXT_PAD, xy[1] - TEXT_PAD, cx + (w + 1) / 2 + TEXT_PAD, xy[1] + v.height + TEXT_PAD)
    }

    // ------------------------------------------------------------------ the request

    private fun post(a: Activity, r: Rect, q: UpdateQuality = UpdateQuality.CLEAN) {
        sink?.let { it(a, r, q); return }
        val b = backendFor(a)
        if (b != null && b.fastPathAvailable) b.requestUpdate(r, q)
    }

    private fun backendFor(a: Activity): EpdBridgeBackend? {
        if (sink != null) return null
        return backend ?: try { EpdBridgeBackend(a).also { backend = it } } catch (_: Exception) { null }
    }

    private fun screenOf(a: Activity): Rect? = try { Rect(a.windowManager.currentWindowMetrics.bounds) } catch (_: Exception) { null }

    fun activityOf(ctx: Context): Activity? {
        var c: Context? = ctx
        while (c is ContextWrapper) { if (c is Activity) return c; c = c.baseContext }
        return null
    }
}
