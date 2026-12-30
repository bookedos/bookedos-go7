// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.inknotes.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import com.bookedos.inknotes.data.Page
import com.bookedos.inknotes.data.Template
import com.bookedos.inknotes.epd.DeviceBackend
import com.bookedos.inknotes.epd.Metrics
import com.bookedos.inknotes.epd.UpdateQuality
import com.bookedos.inknotes.ink.Selection
import com.bookedos.inknotes.ink.Stroke
import com.bookedos.inknotes.ink.StrokeBuilder
import com.bookedos.inknotes.ink.StrokeRenderer
import com.bookedos.inknotes.ink.Tool


/**
 * The writing surface.
 *
 * The important thing about this class is what it does NOT do while the pen is down.
 *
 * On this device the root daemon reads the digitizer itself and paints the wet stroke straight
 * onto the panel, roughly 100 ms from pen to visible ink, with neither this process nor the
 * compositor in the path. So while a stroke is in progress the app records samples and draws
 * nothing at all: drawing would put a second copy of the same ink on screen, and worse, any
 * invalidate hands the compositor a frame that does not contain the daemon's ink and wipes it.
 * Doing nothing is not laziness here, it is the feature.
 *
 * When the pen lifts, the stroke is rendered into the page bitmap properly, with pressure width
 * and curve smoothing, and the daemon's own settled repaint replaces the fast ink with it.
 *
 * Where there is no daemon, [DeviceBackend.fastPathAvailable] is false and the same code draws the
 * live stroke itself in the ordinary way. Every path below has to work both ways.
 */
class NoteCanvasView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {

    lateinit var backend: DeviceBackend
    var page: Page? = null
        set(v) { field = v; pageBitmapDirty = true; firstStrokeOnPage = true; invalidate() }

    /** What a pen stroke on the page means right now. */
    enum class Mode { WRITE, ERASE, LASSO, TEXT }

    var tool: Tool = Tool.PEN
        set(v) { if (field != v) { field = v; republishSurface() } }

    /**
     * Settings > Draw with finger: a finger or a passive stylus (the touchscreen's TOOL_TYPE_FINGER) writes and erases
     * through the pen's own path (startStroke, the builder, finishStroke: the same smoothing, saving, undo and dark
     * handling). The daemon plots only the active pen, so this view paints the wet line itself (selfDraws) and the dry
     * stroke goes to the panel with its picture, as a brush's does. A second finger, or the pen landing, ends it unsaved.
     */
    var fingerDraws = false
    /** The rail's zoom toggle. Off, fingers never move the page; on, two zoom and one pans. */
    var pinchEnabled = false
        set(v) { if (field != v) { field = v; if (!v && !atFit()) { fitPage(); pageBitmapDirty = true; invalidate(); settleView() } } }
    private var pinching = false
    private var pinchStartDist = 0f
    private var pinchStartZoom = 1f
    private var pinchDocX = 0f; private var pinchDocY = 0f
    private var panning = false
    private var gestureMoved = false   /* the page actually moved or scaled: only then is a settle owed */
    private var panPointer = -1
    private var panLastX = 0f; private var panLastY = 0f
    private var strokeIsFinger = false

    /**
     * Whether this view paints the wet stroke itself. The daemon paints the pen and, since the
     * afternoon of 2026-09-26, the highlighter too (as dots at its darkness, the daemon's wet_tone,
     * at pen latency); a finger (never claimed) is drawn here even while the fast path is confirmed,
     * or it would leave no mark until it lifted.
     */
    private fun selfDraws() = !fast() || strokeIsFinger
    /** [selfDraws] as it stood when the stroke began: the tail and the finish must agree on who painted the wet line. */
    private var wetSelfDrawn = false
    /** The nib, in document pixels. The daemon plots the wet line at this width, so it is told on every change. */
    var penWidth: Float = 3f
        set(v) { if (field != v) { field = v; republishSurface() } }
    var eraserRadius: Float = 14f

    var mode: Mode = Mode.WRITE
        set(v) {
            if (field == v) return
            field = v
            if (v != Mode.LASSO && !selection.isEmpty) {
                // the box and its handles are about to vanish; the panel has to be told, since the
                // page rectangle only ever gets the updates this view asks for
                selection.clear(); onSelectionChanged?.invoke(0); invalidate()
                // Not while a card or sheet is up: whatever paused the ink cleans the page when it
                // goes. Converting switches back to the pen with the card still showing, and this
                // whole-page request was upgraded to a full flash of the page with the card on it.
                if (channelOpen() && !inkSuspended) backend.requestUpdate(toScreen(Rect(0, 0, width, height)), UpdateQuality.TEXT)
            }
            // The daemon inks anything inside the claimed rectangle, so the claim has to come and
            // go with the mode. Leaving it up while lassoing would draw a black line along the
            // loop, and leaving it up while dragging a selection would draw one across the page.
            republishSurface()
            invalidate()
        }

    val selection = Selection()
    /** Told how many strokes are selected, so the toolbar can appear and disappear. */
    var onSelectionChanged: ((Int) -> Unit)? = null

    /** Told when the page changed, so the UI can update undo state and schedule recognition. */
    var onPageChanged: (() -> Unit)? = null

    /**
     * A tap in TEXT mode: either on an existing box (its id) or on empty paper (null), at a point
     * in document units. The activity owns the editor because it owns the keyboard and the sheet.
     */
    var onTextTap: ((id: Long?, docX: Float, docY: Float) -> Unit)? = null
    private var textDownX = 0f; private var textDownY = 0f; private var textDownAt = 0L
    /** Told when a stroke finished, with its document bounds. Recognition and indexing hang off this. */

    private val renderer = StrokeRenderer()
    private val builder = StrokeBuilder()

    /** Dry content: the template plus every finished stroke, in view pixels. */
    private var pageBmp: Bitmap? = null
    /** Each channel to 255 minus itself, alpha kept: dark notes (the layer, and the dry picture to match it). */
    private val invertFilter = android.graphics.ColorMatrixColorFilter(floatArrayOf(-1f, 0f, 0f, 0f, 255f, 0f, -1f, 0f, 0f, 255f, 0f, 0f, -1f, 0f, 255f, 0f, 0f, 0f, 1f, 0f))
    private var pageCanvas: Canvas? = null
    private var pageBitmapDirty = true
    private var pageRevisionDrawn = -1

    // ---- the viewport: document coordinates to view coordinates, and back
    private val viewport = Matrix()
    private val inverse = Matrix()
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f

    // ---- the stroke in progress
    private var activePointerId = -1
    private var drawing = false
    private val tmp = FloatArray(2)

    // ---- palm rejection
    /** When a stylus was last seen, hovering or down (event time, uptime ms). While that is recent, fingers cannot draw. */
    private var lastStylusAt = 0L

    private val bg = Paint().apply { color = Color.WHITE }
    private val rule = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(70, 0, 0, 0); style = Paint.Style.STROKE; strokeWidth = 1f
    }
    private val livePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    /** The highlighter's live trail: black dots at the darkness of 0xA5, what alpha-90 black reads as on white,
     *  transparent between them so the ink under it stays. The fast waveform can draw black dots on white; the
     *  0xA5 grey this used to be never showed until the lift (see LiveDither). Not anti-aliased: an edge shade is
     *  a grey the waveform cannot draw either. */
    private val hiLivePaint = Paint().apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        isAntiAlias = false
        // the shader is the renderer's (StrokeRenderer.panelDotShader), set at each tail: the same dots, on the same
        // screen grid, as the dry stroke, so the lift changes nothing
    }

    init {
        setBackgroundColor(Color.WHITE)
        // Dark notes (Design.dark): the page is drawn black on white, as it is saved and exported, and shown inverted as
        // a whole, the selection and the app-drawn wet tail with it; the daemon plots its wet line white (claim field 9)
        if (Design.dark) setLayerType(LAYER_TYPE_HARDWARE, Paint().apply { colorFilter = invertFilter })
        isFocusable = true
        // the daemon plots from raw input, so this view must never be told to batch or delay
        isHapticFeedbackEnabled = false
    }

    // ================================================================= the writing surface claim

    /**
     * Tell the daemon where the page is, in SCREEN coordinates, derived from the actual layout
     * rather than from any assumption about the size of the display.
     *
     * Rotation matters: the daemon's coordinates are panel coordinates and those only equal screen
     * coordinates in the natural orientation, so in any other rotation the claim is dropped and the
     * app draws for itself.
     */
    /**
     * Set while a sheet is covering the paper.
     *
     * A sheet is a window over the writing rectangle, and the daemon paints from the digitizer
     * without knowing anything is on top. Withdrawing the claim is the only thing that stops it,
     * and the header says "Ink paused" for exactly as long as this is set.
     */
    private var inkSuspended = false

    /**
     * [clean]: flash the page now that the thing that paused the ink is gone. Right for a sheet,
     * which is a view in this window, so the very next frame is the page without it. Wrong for a
     * card, which is a dialog in a window of its own: the system takes that window away some frames
     * after the dismiss callback, so a clean asked for here went out with the card still on the
     * screen, and the card's disappearance reached the panel as a partial, leaving its black border
     * and buttons as a ghost (2026-09-23: "after converting to text there is ghosting").
     * Worse, this early clean took the 800 ms one-flash window, so the late clean the card path
     * asks for was dropped as a duplicate. A card passes false and relies on that late clean.
     */
    fun setFastPathEnabled(enabled: Boolean, clean: Boolean = true) {
        if (inkSuspended == !enabled) return
        inkSuspended = !enabled
        republishSurface()
        // A sheet just left. It was painted as a partial over the page, and a partial on the way
        // back only drives what changed, so its grays (the brush picker's grained samples, a
        // chip's fill) stayed as a shadow on the paper. One flash clears them.
        if (enabled && clean) requestFullUpdate(UpdateQuality.CLEAN)
    }

    /** The surface is gone for real (screen left, view detached): the next claim is fresh and flashes once. */
    fun forgetClaim() { claimedRect = null }

    fun republishSurface() {
        if (!isAttachedToWindow || !::backend.isInitialized) { android.util.Log.d("InkNotes/claim", "no: attached=$isAttachedToWindow backend=${::backend.isInitialized}"); return }
        if (inkSuspended) { android.util.Log.d("InkNotes/claim", "no: suspended"); backend.releaseWritingSurface(); return }   /* the claim comes back to the same rect: no flash for a sheet */
        if (width <= 0 || height <= 0) { android.util.Log.d("InkNotes/claim", "no: size $width x $height"); backend.releaseWritingSurface(); return }
        val rotation = (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
            .defaultDisplay.rotation
        if (rotation != Surface.ROTATION_0) { android.util.Log.d("InkNotes/claim", "no: rotation $rotation"); backend.releaseWritingSurface(); return }
        // Only writing wants the daemon painting raw input. Erasing and lassoing are gestures, and
        // a gesture painted as ink is the bug that shipped on 2026-09-17 in another form.
        //
        // The lasso was the exception from 2026-09-20: the daemon inked the loop so it landed at pen
        // latency. Its plotter draws one thing, a solid line in the two-tone waveform, and the
        // partial pass after the lift cannot clear two-tone ink, so an outline of every loop stayed
        // on the glass. A delete's clean covered the selection, never the loop drawn around it
        // (2026-09-23: "erroneous marks", "the screen clean isn't executing"; the ring
        // showed a loop inked over 175..1264 and the delete cleaning 280..1107). The loop is this
        // view's again, dashed as the design has it, and its lift is cleaned in full mode.
        if (mode != Mode.WRITE) { android.util.Log.d("InkNotes/claim", "no: mode $mode"); backend.releaseWritingSurface(); return }
        // The highlighter is claimed like the brushes: the daemon plots its wet line as black dots at the band's
        // darkness (StrokeRenderer.wetTone, the daemon's wet_tone), so it shows under the pen at pen latency. Its
        // app-drawn trail (LiveDither, the same dots sent as fast tiles) ran about 110 ms behind the pen and its band
        // landed 0.5 to 0.85 s after the lift (2026-09-26: "the highlighter is quite delayed").
        val loc = IntArray(2); getLocationOnScreen(loc)
        val rect = Rect(loc[0], loc[1], loc[0] + width, loc[1] + height)
        // the highlighter's dots on the panel are keyed to the screen grid, as the daemon's are (StrokeRenderer.panelDots)
        renderer.panelDots = true; renderer.panelOriginX = loc[0]; renderer.panelOriginY = loc[1]
        // a move of the page by other than a multiple of 8 px changes which screen cells its dots fall on: draw them again
        val phase = (loc[0] and 7) or ((loc[1] and 7) shl 3)
        if (phase != lastDotPhase) { lastDotPhase = phase; pageBitmapDirty = true; invalidate() }
        val fresh = rect != claimedRect
        // said once per new rectangle: a note opening republishes four times within a millisecond,
        // and four identical lines only buried the one that mattered (2026-09-26)
        if (fresh) android.util.Log.d("InkNotes/claim", "claim $width x $height")
        // The page moved under a live claim: on a return from another app the first layout can land
        // before the status bar is back (top 235) and a second one 51 px lower once it is (top 286),
        // sometimes more than the delay below apart. The clean for the first geometry has then
        // already gone out, and the 800 ms dedupe swallowed the one for the geometry that stays on
        // screen, so the daemon's partial repaint of the shift was all the panel got (2026-09-20,
        // seen in the ring: a 0,235 clean followed by nothing). A moved page always gets its clean.
        val moved = fresh && claimedRect != null
        claimedRect = rect
        // The wet line the daemon plots should be the brush's own width, not a fixed 3 px pen that
        // fattens when the dry stroke lands: the marker and the thick nibs looked slow for that.
        val (nib, press) = com.bookedos.inknotes.ink.StrokeRenderer.wetNib(tool, penWidth * zoom)
        val (toneLo, toneHi) = com.bookedos.inknotes.ink.StrokeRenderer.wetTone(tool)
        backend.claimWritingSurface(rect, nib, press, toneLo, toneHi, whiteInk = Design.dark)
        if (moved) lastCleanAt = 0L
        // A new claim means the page has just landed where something else was drawn (the library,
        // the launcher, the previous rotation). Its residue is under the paper; flash it out once.
        // The whole panel, not just the page: the header and rail strip was replaced too, and a
        // page-only clean left the launcher's residue there on every return (the same package
        // stays in front only on a page turn; on a resume the daemon's switch settle paints the
        // frame as a partial, which is what leaves the shadow). Shares the 800 ms dedupe with the
        // page-open clean, so a page open still flashes once. 500 ms gives a late inset pass time
        // to land first, so the usual case stays one flash.
        if (fresh) postDelayed({ if (rect == claimedRect) requestScreenClean() }, 500)
    }
    private var claimedRect: Rect? = null
    /** the dot grid's phase where the page last sat on the screen (StrokeRenderer.panelDots) */
    private var lastDotPhase = -1

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        post { republishSurface() }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); post { republishSurface() } }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        // the instant it leaves the screen, or every finger scroll that starts inside this
        // rectangle is inked as a stroke, in whatever app is in front
        if (::backend.isInitialized) backend.releaseWritingSurface()
        claimedRect = null
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (!::backend.isInitialized) return
        if (visibility == VISIBLE) post { republishSurface() } else { backend.releaseWritingSurface(); claimedRect = null }
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        if (w <= 0 || h <= 0) return
        pageBmp?.recycle()
        pageBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        pageCanvas = Canvas(pageBmp!!)
        fitPage()
        pageBitmapDirty = true
        invalidate()
    }

    /** Start with the page width filling the view, which is what writing wants. */
    private fun fitPage() {
        val p = page ?: return
        if (width <= 0) return
        zoom = width / p.width
        panX = 0f; panY = 0f
        rebuildViewport()
    }

    private fun rebuildViewport() {
        viewport.reset()
        viewport.postScale(zoom, zoom)
        viewport.postTranslate(-panX, -panY)
        if (!viewport.invert(inverse)) inverse.reset()
    }

    private fun toDoc(vx: Float, vy: Float): FloatArray {
        tmp[0] = vx; tmp[1] = vy
        inverse.mapPoints(tmp)
        return tmp
    }

    // ================================================================= input

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        // hovering counts: a palm usually lands just before the nib arrives, and knowing the pen is
        // near is what lets the palm be rejected without making the pen wait to prove itself
        if (e.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS ||
            e.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER) lastStylusAt = e.eventTime
        return super.onGenericMotionEvent(e)
    }

    /** When the pen (or a finger) last went down on the page: a scheduled clean pass is dropped if this moved after it was scheduled. */
    @Volatile var lastDownAt = 0L
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) lastDownAt = System.currentTimeMillis()
        // hold the gesture or a scrolling parent steals the stroke halfway through a word
        parent?.requestDisallowInterceptTouchEvent(true)
        clearHighlight()
        val p = page ?: return false

        if (pinchEnabled && fingerGesture(e)) return true

        if (mode == Mode.LASSO) return lassoTouch(e)
        if (mode == Mode.TEXT) return textTouch(e)

        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = e.actionIndex
                if (drawing && strokeIsFinger) {
                    // a second finger is a gesture, not ink; the pen landing says the finger was a hand. Either way the
                    // finger's stroke goes unsaved, and only the pen goes on to write.
                    abandonStroke()
                    if (e.getToolType(idx) == MotionEvent.TOOL_TYPE_FINGER) return true
                }
                if (!accepts(e, idx)) return true
                if (drawing) return true                    // one stroke at a time, first wins
                activePointerId = e.getPointerId(idx)
                startStroke(e, idx)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!drawing) return true
                val idx = e.findPointerIndex(activePointerId)
                if (idx < 0) return true
                addHistorical(e, idx)
                addSample(e.getX(idx), e.getY(idx), e.getPressure(idx), e.eventTime)
                if (erasingStroke) showErased() else if (wetSelfDrawn) drawLiveTail()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val idx = e.actionIndex
                if (!drawing || e.getPointerId(idx) != activePointerId) return true
                addHistorical(e, idx)
                addSample(e.getX(idx), e.getY(idx), e.getPressure(idx), e.eventTime)
                if (erasingStroke) showErased()   // before the lift is told: the daemon cleans the erase's box after it
                finishStroke()
            }
            MotionEvent.ACTION_CANCEL -> {
                // the gesture was taken away from us: the samples so far are not a stroke the user
                // meant to make, so they are dropped rather than committed
                abandonStroke()
            }
        }
        return true
    }

    // ------------------------------------------------------------------ pinch zoom, finger pan

    private fun fingerCount(e: MotionEvent): Int =
        (0 until e.pointerCount).count { e.getToolType(it) == MotionEvent.TOOL_TYPE_FINGER }

    /** Gesture gains: zoom grows as the finger spread to this power, a pan moves this fraction of the drag. */
    private val ZOOM_DAMPING = 0.5f
    private val PAN_GAIN = 0.55f

    private fun fitZoom(): Float = page?.let { width / it.width } ?: 1f
    private fun atFit(): Boolean = kotlin.math.abs(zoom - fitZoom()) < 0.001f && panX == 0f && panY == 0f

    private fun clampPan() {
        val p = page ?: return
        val maxX = (p.width * zoom - width).coerceAtLeast(0f)
        val maxY = (p.height * zoom - height).coerceAtLeast(0f)
        panX = panX.coerceIn(0f, maxX)
        panY = panY.coerceIn(0f, maxY)
    }

    /**
     * A frame mid-gesture. Left to the daemon these went out two-tone, and ink sliding across a
     * two-tone update leaves a trail the pale rules never do. Ask for GC16 partials instead, no
     * more often than the panel can finish one; the settle pass clears what is left.
     */
    private var gestureFrameAt = 0L
    private fun gestureFrame() {
        val now = System.currentTimeMillis()
        if (now - gestureFrameAt < GESTURE_FRAME_MS) return
        gestureFrameAt = now
        if (channelOpen()) backend.requestUpdate(toScreen(Rect(0, 0, width, height)), UpdateQuality.TEXT)
    }
    /** A whole-page GC16 partial measures about 335 ms; asking faster than that only queues. */
    private val GESTURE_FRAME_MS = 350L

    /**
     * One flash-clean once the fingers lift. A zoom or pan redraws every pixel of the page, and a
     * partial update only drives the ones that changed: the ones that stayed white keep whatever
     * residue they had, which is how the wallpaper showed through after zooming. Only owed when
     * the page actually moved: a tap with the zoom toggle on used to flash the whole page.
     */
    private fun settleView() {
        if (!gestureMoved) return
        gestureMoved = false
        republishSurface()   // the zoom changed the nib's size on the panel
        requestFullUpdate(UpdateQuality.CLEAN)
    }

    /**
     * Two fingers zoom about their midpoint, one finger pans. Handled before any mode, so it works
     * over writing, erasing and selecting alike, and only ever for fingers: the pen is never a
     * gesture. Returns true when the event was a gesture and must not reach the tools. A finger
     * that is allowed to draw (palm rejection off) still draws; the zoom toggle does not take that
     * away, only the second finger does.
     */
    private fun fingerGesture(e: MotionEvent): Boolean {
        val p = page ?: return false
        val fingers = fingerCount(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (e.getToolType(0) != MotionEvent.TOOL_TYPE_FINGER || fingerDraws) return false
                panning = true; panPointer = e.getPointerId(0); panLastX = e.x; panLastY = e.y
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (fingers < 2) return pinching || panning
                // a stroke a finger had started is abandoned: two fingers is a gesture, not ink
                if (drawing && strokeIsFinger) abandonStroke()
                if (drawing) return false                       // the pen is down: leave it alone
                val (ax, ay, bx, by) = twoFingers(e) ?: return false
                pinching = true; panning = false
                pinchStartDist = kotlin.math.hypot(bx - ax, by - ay).coerceAtLeast(1f)
                pinchStartZoom = zoom
                val fx = (ax + bx) / 2f; val fy = (ay + by) / 2f
                pinchDocX = (fx + panX) / zoom; pinchDocY = (fy + panY) / zoom
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (pinching) {
                    val (ax, ay, bx, by) = twoFingers(e) ?: return true
                    val dist = kotlin.math.hypot(bx - ax, by - ay).coerceAtLeast(1f)
                    val fit = fitZoom()
                    // damped: the fingers have to travel about twice as far as the page grows, so a
                    // pinch lands where it was aimed instead of overshooting on the first try
                    val ratio = Math.pow((dist / pinchStartDist).toDouble(), ZOOM_DAMPING.toDouble()).toFloat()
                    val oz = zoom; val ox = panX; val oy = panY
                    zoom = (pinchStartZoom * ratio).coerceIn(fit, fit * 4f)
                    val fx = (ax + bx) / 2f; val fy = (ay + by) / 2f
                    // the document point that was under the fingers stays under them
                    panX = pinchDocX * zoom - fx; panY = pinchDocY * zoom - fy
                    clampPan()
                    if (zoom != oz || panX != ox || panY != oy) { gestureMoved = true; rebuildViewport(); redrawPage(); gestureFrame() }
                    return true
                }
                if (panning) {
                    val idx = e.findPointerIndex(panPointer); if (idx < 0) return true
                    val ox = panX; val oy = panY
                    panX -= (e.getX(idx) - panLastX) * PAN_GAIN; panY -= (e.getY(idx) - panLastY) * PAN_GAIN
                    panLastX = e.getX(idx); panLastY = e.getY(idx)
                    clampPan()
                    if (panX != ox || panY != oy) { gestureMoved = true; rebuildViewport(); redrawPage(); gestureFrame() }
                    return true
                }
                return false
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (!pinching) {
                    // the panning finger lifting while the pen is still down: the pen is its own again
                    if (panning && e.getPointerId(e.actionIndex) == panPointer) { panning = false; panPointer = -1; settleView() }
                    return panning
                }
                if (fingers - 1 < 2) { pinching = false; settleView() }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!pinching && !panning) return false
                pinching = false; panning = false; panPointer = -1
                settleView()
                return true
            }
        }
        return pinching || panning
    }

    /** The first two finger contacts, as (x1, y1, x2, y2), or null if there are not two. */
    private fun twoFingers(e: MotionEvent): List<Float>? {
        val idx = (0 until e.pointerCount).filter { e.getToolType(it) == MotionEvent.TOOL_TYPE_FINGER }
        if (idx.size < 2) return null
        return listOf(e.getX(idx[0]), e.getY(idx[0]), e.getX(idx[1]), e.getY(idx[1]))
    }

    /**
     * Lassoing, moving and resizing. None of this goes through the stroke builder: a lasso is not
     * ink and must never end up on the page.
     */
    private fun lassoTouch(e: MotionEvent): Boolean {
        val p = page ?: return true
        val d = toDoc(e.x, e.y)
        val x = d[0]; val y = d[1]
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val grip = selection.gripAt(x, y, HANDLE_REACH_PX / zoom)
                if (grip != Selection.Grip.NONE) { selection.beginDrag(grip, x, y); beginDragLayer() }
                else {
                    // the old selection's box and handles go now: the lift's clean covers them too
                    if (!selection.isEmpty) lassoClear.set(viewRectOf(selection.displayBounds()).also { it.inset(-HANDLE_PX.toInt() - 8, -HANDLE_PX.toInt() - 8) })
                    else lassoClear.setEmpty()
                    selection.clear(); onSelectionChanged?.invoke(0); selection.beginLasso(x, y)
                    // the loop's first dot in the fast waveform, as its moves are, before its frame lands: the daemon then
                    // leaves this pen-down's frames to the app (app_live) instead of painting the first one in the slow
                    // quality waveform the lift's clean had to wait behind (2026-11-14)
                    if (channelOpen()) {
                        val dot = Rect((e.x - 12).toInt(), (e.y - 12).toInt(), (e.x + 12).toInt(), (e.y + 12).toInt())
                        if (!lassoClear.isEmpty) dot.union(lassoClear)
                        backend.requestUpdate(toScreen(dot), UpdateQuality.FAST)
                    }
                }
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                // What was on screen before this move, so the fast update covers the old place too.
                val before = if (selection.dragging) viewRectOf(selection.displayBounds()).also { it.inset(-HANDLE_PX.toInt() - 8, -HANDLE_PX.toInt() - 8) }
                             else lassoTail()
                if (selection.dragging) selection.dragTo(x, y) else selection.extendLasso(x, y)
                invalidate()
                // A lasso and a drag are app frames, and the daemon paints those in the quality
                // waveform gated to about two a second: the loop crawled a beat behind the pen.
                // Ask for the fast waveform over exactly what moved, the same path the ink takes.
                if (channelOpen()) {
                    val after = if (selection.dragging) viewRectOf(selection.displayBounds()).also { it.inset(-HANDLE_PX.toInt() - 8, -HANDLE_PX.toInt() - 8) }
                                else lassoTail()
                    before.union(after)
                    if (!before.isEmpty) backend.requestUpdate(toScreen(before), UpdateQuality.FAST)
                }
            }
            MotionEvent.ACTION_UP -> {
                if (selection.dragging) {
                    val was = viewRectOf(selection.displayBounds()).also { it.inset(-HANDLE_PX.toInt() - 8, -HANDLE_PX.toInt() - 8) }
                    selection.endDrag()?.let { m ->
                        p.transform(selection.ids, m)
                        redrawPage()
                        // the moved ink and the residue where it was, in quality
                        val now = viewRectOf(selection.displayBounds()).also { it.inset(-HANDLE_PX.toInt() - 8, -HANDLE_PX.toInt() - 8) }
                        was.union(now)
                        if (channelOpen()) backend.requestUpdate(toScreen(was), UpdateQuality.TEXT)
                        onPageChanged?.invoke()
                    }
                    endDragLayer()   // a drag that moved nothing still needs the page drawn whole again
                } else {
                    val loop = viewRectOf(selection.lassoBounds()).also { it.inset(-HANDLE_PX.toInt() - 8, -HANDLE_PX.toInt() - 8) }
                    val n = selection.endLasso(p.strokes, p.texts)
                    selection.clearLasso()
                    onSelectionChanged?.invoke(n)
                    if (n > 0) loop.union(viewRectOf(selection.displayBounds()).also { it.inset(-HANDLE_PX.toInt() - 8, -HANDLE_PX.toInt() - 8) })
                    if (!lassoClear.isEmpty) { loop.union(lassoClear); lassoClear.setEmpty() }
                    // The loop goes, the selection box and handles come. The loop was painted in the
                    // fast two-tone waveform as it grew, and a partial pass over two-tone ink leaves
                    // its outline: full mode over the whole loop, so no trace of it stays.
                    // with the screen's own picture of the box (page, selection box and handles), so the clean goes at once
                    // instead of waiting for the frame (review 2026-11-14)
                    if (channelOpen() && !loop.isEmpty) backend.requestUpdate(toScreen(loop), UpdateQuality.SCRUB, selectionPicture(loop))
                    republishSurface()
                }
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                if (selection.dragging) { selection.cancelDrag(); endDragLayer() }
                selection.clearLasso(); invalidate()
            }
        }
        return true
    }

    /** The selection that a new lasso cleared at pen-down, in view pixels: joined into the lift's clean. */
    private val lassoClear = Rect()

    /** The last stretch of the lasso being drawn, in view pixels, padded for the dashed line. */
    private fun lassoTail(): Rect {
        val r = selection.lassoTailBounds() ?: return Rect()
        return viewRectOf(r).also { it.inset(-6, -6) }
    }

    /** Delete what is selected. */
    fun deleteSelection() {
        val p = page ?: return
        if (selection.isEmpty) return
        /* Deleting needs the clean wave, not the writing one (2026-09-22): TEXT leaves the
           ink it just removed on the glass as a ghost. The box grows to cover the dashed marquee and
           its corner handles too, which are drawn outside the ink's own bounds. */
        val area = viewRectOf(selection.displayBounds())
        val pad = Design.dp(context, 14f)
        area.set((area.left - pad).coerceAtLeast(0), (area.top - pad).coerceAtLeast(0),
                 (area.right + pad).coerceAtMost(width), (area.bottom + pad).coerceAtMost(height))
        p.remove(selection.ids)
        selection.clear()
        onSelectionChanged?.invoke(0)
        redrawPage()
        // with the page's picture (the selection is gone, so the page is what the screen shows): the daemon paints it and
        // cleans at once, on a dark page too, instead of waiting for the frame (2026-11-14: the same quick flash)
        if (channelOpen()) backend.requestUpdate(toScreen(area), UpdateQuality.SCRUB, pictureNow(area, overlayFree = true))
        onPageChanged?.invoke()
        republishSurface()
    }

    /** The selected strokes themselves, for conversion to text or for the clipboard. */
    fun selectedStrokes(): List<Stroke> {
        val p = page ?: return emptyList()
        return p.strokes.filter { it.id in selection.ids }
    }

    /**
     * Palm rejection: the pen writes, the hand does not.
     *
     * This used to let a finger draw whenever no stylus had been seen for a second or so, which
     * sounds like palm rejection and is not. The hand lands on the page BEFORE the pen comes down,
     * so at that moment no stylus has been seen and the palm is exactly the input that gets
     * through. On a page written with an active pen there is no reading of a finger contact that
     * is worth the marks it leaves.
     *
     * Only drawing is affected. LASSO returns before this, so selection by finger still works.
     */
    private fun accepts(e: MotionEvent, idx: Int): Boolean {
        return when (e.getToolType(idx)) {
            MotionEvent.TOOL_TYPE_STYLUS, MotionEvent.TOOL_TYPE_ERASER -> {
                lastStylusAt = e.eventTime; true
            }
            // Draw with finger on: still not while the active pen is near (hovering or just lifted). That is when the
            // hand lands, and someone writing with the pen meant the pen.
            MotionEvent.TOOL_TYPE_FINGER -> fingerDraws && (lastStylusAt == 0L || e.eventTime - lastStylusAt > FINGER_LOCKOUT_MS)
            else -> true   // an unknown tool type is treated as the pen rather than dropped
        }
    }

    /**
     * May the app skip drawing the wet stroke?
     *
     * Only once the daemon has answered. Until then the app draws for itself, so a daemon that is
     * installed but not running costs a briefly doubled first stroke rather than a pen that
     * appears to write in invisible ink.
     */
    private fun fast() = ::backend.isInitialized && backend.fastPathConfirmed

    /** Is it worth claiming a surface and posting update requests at all? */
    private fun channelOpen() = ::backend.isInitialized && backend.fastPathAvailable

    // ------------------------------------------------------------------ typed text

    /**
     * A tap places or opens a box; a drag does nothing, so a hand resting on the page in text mode
     * cannot scatter boxes. Only the pen or a finger tap counts, and only if it stayed put.
     */
    private fun textTouch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { textDownX = e.x; textDownY = e.y; textDownAt = e.eventTime }
            MotionEvent.ACTION_UP -> {
                val moved = kotlin.math.hypot(e.x - textDownX, e.y - textDownY) > TAP_SLOP_PX
                if (moved || e.eventTime - textDownAt > 600) return true
                val d = toDoc(e.x, e.y)
                val hit = page?.texts?.lastOrNull { it.bounds().contains(d[0], d[1]) }
                onTextTap?.invoke(hit?.id, d[0], d[1])
            }
        }
        return true
    }

    /**
     * Put words on the page. A new box, or new words in an existing one; empty words delete it.
     * The panel is asked for a text-quality repaint of exactly the area that changed, old bounds
     * and new, so shortening a paragraph does not leave its tail on the glass.
     */
    fun commitText(id: Long?, docX: Float, docY: Float, width: Float, text: String,
                   size: Float = com.bookedos.inknotes.ink.TextBox.DEFAULT_SIZE, font: Int = 0, bold: Boolean = false) {
        val p = page ?: return
        val before = id?.let { p.text(it)?.bounds() }
        val boxId: Long
        if (id != null && p.text(id) != null) { boxId = id; p.updateText(id, text, size, font, bold) }
        else {
            if (text.isBlank()) return
            boxId = p.newStrokeId()
            p.addText(com.bookedos.inknotes.ink.TextBox(boxId, docX, docY, width, text, size, font, bold))
        }
        val after = p.text(boxId)?.bounds()
        val area = RectF().also { r ->
            before?.let { r.set(it) }
            after?.let { if (r.isEmpty) r.set(it) else r.union(it) }
        }
        redrawPage()
        if (!area.isEmpty && channelOpen()) backend.requestUpdate(toScreen(viewRectOf(area)), UpdateQuality.TEXT)
        onPageChanged?.invoke()
    }

    /**
     * The box being edited in place, drawn by the editor over this view and therefore not by this
     * view, or the words would be on the page twice.
     */
    var editingId: Long? = null
        set(v) { if (field != v) { field = v; redrawPage() } }

    /** A document rectangle in this view's pixels, for placing the in-place editor. */
    fun docToView(r: RectF): RectF = RectF(r).also { viewport.mapRect(it) }
    fun docToView(x: Float, y: Float): FloatArray = floatArrayOf(x, y).also { viewport.mapPoints(it) }
    val viewScale: Float get() = zoom
    /** How far the page is scrolled, in view pixels. The editor moves it out from under the keyboard. */
    var scrollY: Float
        get() = panY
        set(v) {
            val nv = v.coerceAtLeast(0f)
            if (nv == panY) return
            panY = nv; rebuildViewport(); redrawPage()
            if (channelOpen()) backend.requestUpdate(toScreen(Rect(0, 0, width, height)), UpdateQuality.TEXT)
        }

    /** Where the right edge of the paper is, in document units, from a document x. Boxes stop there. */
    fun textWidthFrom(docX: Float): Float = ((page?.width ?: Page.DEFAULT_W) - docX - 40f)
        .coerceAtLeast(com.bookedos.inknotes.ink.TextBox.MIN_WIDTH)

    /**
     * True for the whole of the current stroke. Set at pen down from the toolbar setting, the
     * eraser end of the stylus, or the barrel button, so a stroke that began as an erase stays one
     * even if something changes underneath it.
     */
    private var erasingStroke = false

    private fun startStroke(e: MotionEvent, idx: Int) {
        strokeIsFinger = e.getToolType(idx) == MotionEvent.TOOL_TYPE_FINGER
        tailBox.setEmpty()
        drawing = true
        erasingStroke = mode == Mode.ERASE ||
            e.getToolType(idx) == MotionEvent.TOOL_TYPE_ERASER ||
            (e.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0
        if (erasingStroke) { wetSelfDrawn = false; eraseAt(e.getX(idx), e.getY(idx)); showErased(); return }
        wetSelfDrawn = selfDraws()
        builder.begin(tool, penWidth, e.eventTime)
        addSample(e.getX(idx), e.getY(idx), e.getPressure(idx), e.eventTime)
    }

    /**
     * Every sample the digitizer batched into this event, not only the newest. Skipping these turns
     * fast handwriting into a row of straight chords and is the single most common way a note app
     * looks worse than the hardware it is running on.
     */
    private fun addHistorical(e: MotionEvent, idx: Int) {
        for (h in 0 until e.historySize) {
            addSample(
                e.getHistoricalX(idx, h), e.getHistoricalY(idx, h),
                e.getHistoricalPressure(idx, h), e.getHistoricalEventTime(h),
            )
            if (wetSelfDrawn) drawLiveTail()
        }
    }

    private fun addSample(vx: Float, vy: Float, pressure: Float, timeMs: Long) {
        if (erasingStroke) { eraseAt(vx, vy); return }
        val d = toDoc(vx, vy)
        // a touchscreen's "pressure" is the contact's size, not a press: a finger writes at the middle of the pen's band
        builder.add(d[0], d[1], if (strokeIsFinger) FINGER_PRESSURE else pressure, timeMs)
    }

    /** What the wet tail this view drew covers, in view pixels: the dry pass and an abandoned stroke clean all of it. */
    private val tailBox = Rect()

    /**
     * The stroke in progress is dropped unsaved (the gesture was taken away, a second finger landed, the pen came down
     * over a finger's stroke). A tail this view drew is in the page bitmap, so the page is drawn again without it, and
     * the panel, which showed it in the fast two-tone wave, gets a clean of that box with the page's picture.
     */
    private fun abandonStroke() {
        if (!drawing) return
        val tail = wetSelfDrawn && !erasingStroke
        drawing = false; erasingStroke = false; activePointerId = -1
        if (!tail) { invalidate(); return }
        redrawPage()
        val r = Rect(tailBox)
        if (channelOpen() && !r.isEmpty && r.intersect(0, 0, width, height))
            backend.requestUpdate(toScreen(r), UpdateQuality.SCRUB, pictureNow(r))
    }

    // ---- the ordinary path: we draw the wet stroke ourselves

    private val v2 = FloatArray(2)

    /**
     * The wet stroke when this view paints it: no daemon, or a highlighter, a finger, a rotated
     * page. Draws the newest segment into the page bitmap and invalidates just that segment. With
     * the daemon present the segment is also posted as a FAST update, the way a lasso is, or the
     * ink would not reach the glass until the pen lifted.
     */
    private fun drawLiveTail() {
        val c = pageCanvas ?: return
        if (builder.pointCount < 2) return
        v2[0] = builder.prevX(); v2[1] = builder.prevY(); viewport.mapPoints(v2)
        val x0 = v2[0]; val y0 = v2[1]
        v2[0] = builder.lastX(); v2[1] = builder.lastY(); viewport.mapPoints(v2)
        val x1 = v2[0]; val y1 = v2[1]
        // The tail goes straight into the page bitmap. A highlighter's tail is black dots in a fixed
        // pattern (hiLivePaint): overlapping segments land on the same dots, so they never double-darken,
        // and the gaps are transparent, so the ink under the highlighter stays. finishStroke re-renders
        // the page for a highlighter, so no dot survives under the translucent dry stroke.
        val hi = tool == Tool.HIGHLIGHTER
        val p = if (hi) hiLivePaint else livePaint
        if (hi) hiLivePaint.shader = renderer.panelDotShader()
        p.strokeWidth = if (hi) com.bookedos.inknotes.ink.StrokeRenderer.panelHighlighterWidth(penWidth * zoom)
                        else (penWidth * zoom * (0.55f + builder.lastPressure() * 1.25f)).coerceAtLeast(0.7f)
        c.drawLine(x0, y0, x1, y1, p)
        val pad = p.strokeWidth + 2f
        val l = (minOf(x0, x1) - pad).toInt(); val t = (minOf(y0, y1) - pad).toInt()
        val r = (maxOf(x0, x1) + pad).toInt() + 1; val b = (maxOf(y0, y1) + pad).toInt() + 1
        tailBox.union(l, t, r, b)
        invalidate(l, t, r, b)
        if (channelOpen()) backend.requestUpdate(toScreen(Rect(l, t, r, b)), UpdateQuality.FAST)
    }

    // ---- finishing

    /** Cleared on page open, so the first stroke on a fresh page can be timed separately. */
    private var firstStrokeOnPage = true

    private fun finishStroke() {
        drawing = false
        activePointerId = -1
        if (erasingStroke) { erasingStroke = false; onPageChanged?.invoke(); return }
        val p = page ?: return
        val t0 = System.nanoTime()
        val s = builder.build(p.newStrokeId())
        if (s == null || s.pointCount == 0) return
        p.add(s)
        val r = viewRectOf(s.inkedBounds())
        val c = pageCanvas
        if (wetSelfDrawn && !tailBox.isEmpty && c != null && !pageBitmapDirty) {
            // A tail this view drew (a finger, no daemon) is a plain line under the pen, not the stroke: the box it and
            // the stroke cover is drawn again from the page, so what is left is exactly what a pen's lift leaves
            r.union(tailBox)
            c.save(); c.clipRect(r); renderPageNow(); c.restore()
        } else {
            // draw the real stroke, with pressure width and smoothing, over whatever the fast path left behind
            // On the panel the highlighter's dry stroke is the same dots as its wet tail (StrokeRenderer.panelDots), so
            // it is drawn over the tail like any other stroke; the translucent band only exists in exports.
            c?.let { renderer.draw(it, s, viewport, zoom) }
        }
        // The bitmap now matches the page, so record that. Without this, onDraw sees a revision it
        // has not drawn and rebuilds every stroke on the page from scratch, on every pen lift: the
        // one thing a page full of writing cannot afford.
        if (!pageBitmapDirty) pageRevisionDrawn = p.revision
        invalidate(r.left, r.top, r.right, r.bottom)
        // A brush whose dry stroke looks nothing like the daemon's wet line (grain, blur, a nib's
        // shape, a wash) asks for that box now. The daemon's own cleanup otherwise waits for a real
        // pause in writing, 1.2 s and more while the pen hovers, which read as the brush being slow.
        // A finger's stroke always does: the daemon never saw it (no wet box of its own), and its dry pass paints the
        // app's picture of the box, in the dark table on a dark page, as it does for the pen.
        if (fast() && channelOpen() && (strokeIsFinger || com.bookedos.inknotes.ink.StrokeRenderer.dryDiffers(s.tool))) {
            if (strokeIsFinger) r.intersect(0, 0, width, height)
            backend.requestDry(toScreen(r), dryPicture(r))
        }
        val ms = (System.nanoTime() - t0) / 1_000_000.0
        Metrics.strokeCommit.add(ms)
        if (firstStrokeOnPage) { Metrics.firstStroke.add(ms); firstStrokeOnPage = false }
        onPageChanged?.invoke()
        // no requestUpdate here: the daemon runs its own settled repaint after the pen lifts, and
        // asking as well would only buy a second panel update for the same ink
    }

    private val eraseHit = ArrayList<Long>(8)
    private val eraseDirty = RectF()
    private val eraseProbe = RectF()
    /** What the samples of this event have erased so far, in document units, not yet drawn ([showErased]). */
    private val eraseOwed = RectF()
    /** Takes what lies under one sample off the page. Drawn by [showErased], once for all the samples of an event. */
    private fun eraseAt(vx: Float, vy: Float) {
        val p = page ?: return
        val d = toDoc(vx, vy)
        val rDoc = eraserRadius / zoom
        val hit = eraseHit; hit.clear()
        val dirty = eraseDirty; dirty.setEmpty()
        val probe = eraseProbe; probe.set(d[0] - rDoc, d[1] - rDoc, d[0] + rDoc, d[1] + rDoc)
        for (s in p.strokes) {
            // asked without making a rectangle: this runs for every stroke on the page at every sample of the erase,
            // and a rectangle each was a few hundred thousand allocations a second on a full page
            if (!s.inkedIntersects(probe)) continue
            if (!touches(s, d[0], d[1], rDoc)) continue
            hit.add(s.id)
            val b = s.inkedBounds()
            if (dirty.isEmpty) dirty.set(b) else dirty.union(b)
        }
        // A text box is one thing: touching any part of it with the eraser takes the whole box,
        // the same way the rest of the app treats it as one object.
        for (t in p.texts) {
            val b = t.bounds()
            if (!RectF.intersects(b, probe)) continue
            hit.add(t.id)
            if (dirty.isEmpty) dirty.set(b) else dirty.union(b)
        }
        if (hit.isEmpty()) return
        p.remove(ArrayList(hit))
        if (eraseOwed.isEmpty) eraseOwed.set(dirty) else eraseOwed.union(dirty)
    }

    /**
     * Draws the page without what this event's samples erased, and asks the panel for that box. Once an event, which is
     * once a frame: a quick erase brings many samples in one event, and until 2026-12-28 every sample that hit something
     * drew all the ink on the page again and wrote the daemon a picture.
     */
    private fun showErased() {
        if (eraseOwed.isEmpty) return
        val r = viewRectOf(eraseOwed); eraseOwed.setEmpty()
        redrawPage()
        // no pen was lifted here, so the daemon has no reason to repaint of its own accord. CLEAN, not TEXT: a partial
        // repaint leaves the erased ink's outline on the glass (2026-09-26: the eraser, the pen's eraser end and
        // a lasso delete all left the screen "not fully clean"). The daemon gathers every hit of one erase into one box
        // and cleans it once, after the pen lifts, the way deleteSelection already asks. SCRUB, not CLEAN: the daemon
        // follows only these cleans with a full-mode pass over what the clean missed (the plane can lag the frame);
        // given to every clean it ran a 42-frame pass over the whole page right after every page open (2026-09-26).
        if (channelOpen()) backend.requestUpdate(toScreen(r), UpdateQuality.SCRUB, pictureNow(r))
    }

    private fun touches(s: Stroke, x: Float, y: Float, r: Float): Boolean {
        val r2 = r * r
        for (i in 0 until s.pointCount) {
            val dx = s.x(i) - x; val dy = s.y(i) - y
            if (dx * dx + dy * dy <= r2) return true
        }
        return false
    }

    // ================================================================= drawing

    fun redrawPage() { pageBitmapDirty = true; invalidate() }

    /** The selected things alone, in view pixels, drawn once when a drag starts and moved as a bitmap. */
    private var dragBmp: Bitmap? = null
    private val dragMatrix = Matrix()
    private val dragPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private fun beginDragLayer() {
        val p = page ?: return
        if (width <= 0 || height <= 0) return
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        for (s in p.strokes) if (s.id in selection.ids) renderer.draw(c, s, viewport, zoom)
        for (t in p.texts) if (t.id in selection.ids && t.id != editingId) com.bookedos.inknotes.ink.TextRenderer.draw(c, t, viewport)
        dragBmp?.recycle(); dragBmp = bmp
        renderPageNow(selection.ids)   // the page without them, once
    }
    private fun endDragLayer() { dragBmp?.recycle(); dragBmp = null; redrawPage() }

    private fun renderPage() = Metrics.time(Metrics.fullPageRender) { renderPageNow() }

    private fun renderPageNow(skip: Set<Long> = emptySet()) {
        val c = pageCanvas ?: return
        val p = page ?: return
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bg)
        drawTemplate(c, p)
        for (s in p.strokes) if (s.id !in skip) renderer.draw(c, s, viewport, zoom)
        for (t in p.texts) if (t.id != editingId && t.id !in skip) com.bookedos.inknotes.ink.TextRenderer.draw(c, t, viewport)
        pageBitmapDirty = false
        pageRevisionDrawn = p.revision
    }

    private fun drawTemplate(c: Canvas, p: Page) {
        if (p.template == Template.BLANK) return
        val step = RULE_SPACING_DOC * zoom
        if (step < 6f) return                       // too dense to read: leave it off
        when (p.template) {
            Template.RULED -> {
                var y = -panY % step
                while (y < height) { c.drawLine(0f, y, width.toFloat(), y, rule); y += step }
            }
            Template.GRID -> {
                var y = -panY % step
                while (y < height) { c.drawLine(0f, y, width.toFloat(), y, rule); y += step }
                var x = -panX % step
                while (x < width) { c.drawLine(x, 0f, x, height.toFloat(), rule); x += step }
            }
            Template.DOTTED -> {
                val saved = rule.strokeWidth
                rule.strokeWidth = 2.5f
                var y = -panY % step
                while (y < height) {
                    var x = -panX % step
                    while (x < width) { c.drawPoint(x, y, rule); x += step }
                    y += step
                }
                rule.strokeWidth = saved
            }
            Template.BLANK -> {}
        }
    }

    private val overlayPath = Path()
    private val lassoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 3.5f
        pathEffect = DashPathEffect(floatArrayOf(14f, 9f), 0f)
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; style = Paint.Style.FILL
    }
    private val handleHole = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; style = Paint.Style.FILL
    }
    private val overlayRect = RectF()

    /** Where a search match is, in document coordinates. Cleared as soon as the page is touched. */
    private var highlightRect: RectF? = null
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 3f
    }

    /** Mark a region, for arriving at a search result. */
    fun highlight(docRect: RectF) {
        highlightRect = RectF(docRect)
        invalidate()
        if (channelOpen()) backend.requestUpdate(toScreen(Rect(0, 0, width, height)), UpdateQuality.TEXT)
    }

    private fun clearHighlight() {
        val r = highlightRect ?: return
        highlightRect = null
        invalidate()
        val v = viewRectOf(r); v.inset(-8, -8)
        if (channelOpen()) backend.requestUpdate(toScreen(v), UpdateQuality.TEXT)
    }

    override fun onDraw(canvas: Canvas) {
        val p = page
        if (p != null && (pageBitmapDirty || p.revision != pageRevisionDrawn)) renderPage()
        pageBmp?.let { canvas.drawBitmap(it, 0f, 0f, null) }
        // A move or resize in progress: the selected ink rides on its own layer through the pending
        // transform, so it visibly leaves its place and follows the pen, instead of only the box
        // moving while the ink waits at the old place until the lift.
        dragBmp?.let { if (selection.dragging) {
            dragMatrix.set(inverse); dragMatrix.postConcat(selection.pending); dragMatrix.postConcat(viewport)
            canvas.drawBitmap(it, dragMatrix, dragPaint)
        } }

        highlightRect?.let { hr ->
            overlayRect.set(hr); viewport.mapRect(overlayRect); overlayRect.inset(-8f, -8f)
            canvas.drawRect(overlayRect, highlightPaint)
        }

        if (mode != Mode.LASSO) return
        drawSelectionOverlay(canvas)
    }

    /** The lasso and the selection's box and handles, over the page (onDraw, and the lasso lift's picture). */
    private fun drawSelectionOverlay(canvas: Canvas) {
        // The selection is drawn OVER the page bitmap and never into it, so it cannot be mistaken
        // for ink, cannot be saved, and disappears the moment the mode changes.
        if (selection.hasLasso()) canvas.drawPath(selection.lassoPath(viewport, overlayPath), lassoPaint)
        if (selection.isEmpty) return

        overlayRect.set(selection.displayBounds())
        viewport.mapRect(overlayRect)
        overlayRect.inset(-6f, -6f)
        canvas.drawRect(overlayRect, lassoPaint)
        // Handles are a filled square with a white center: on a panel with no color that reads as
        // a control at any size, where a tinted or shaded one would not.
        for (hx in floatArrayOf(overlayRect.left, overlayRect.right))
            for (hy in floatArrayOf(overlayRect.top, overlayRect.bottom)) {
                canvas.drawRect(hx - HANDLE_PX, hy - HANDLE_PX, hx + HANDLE_PX, hy + HANDLE_PX, handlePaint)
                canvas.drawRect(hx - HANDLE_PX / 2.5f, hy - HANDLE_PX / 2.5f,
                                hx + HANDLE_PX / 2.5f, hy + HANDLE_PX / 2.5f, handleHole)
            }
    }

    // ================================================================= helpers

    private val rectTmp = RectF()
    private fun viewRectOf(docRect: RectF): Rect {
        rectTmp.set(docRect)
        viewport.mapRect(rectTmp)
        return Rect(
            (rectTmp.left - 2).toInt(), (rectTmp.top - 2).toInt(),
            (rectTmp.right + 2).toInt() + 1, (rectTmp.bottom + 2).toInt() + 1,
        )
    }

    /** A rectangle in this view turned into PANEL coordinates, which is what the daemon speaks. */
    /**
     * Exactly what this view shows over [r] (view pixels) once the finished stroke is drawn: the page bitmap there,
     * inverted on dark notes as the layer shows it. For the daemon's dry pass (DeviceBackend.requestDry), so it paints
     * the finished stroke at once instead of waiting for the frame. Null when it cannot be had as the screen has it (the
     * box leaves the view, a selection or a search mark is drawn over the page, the view is not where the panel is).
     */
    /** [dryPicture] of a change just made (an undo, an erase): the page bitmap brought up to date first, as onDraw would. */
    /** [overlayFree]: the caller knows nothing is drawn over the page (no selection, no loop), even in lasso mode. */
    private fun pictureNow(r: Rect, overlayFree: Boolean = false): Bitmap? {
        val p = page ?: return null
        if (pageBitmapDirty || p.revision != pageRevisionDrawn) { renderPage(); pageBitmapDirty = false; pageRevisionDrawn = p.revision }
        return dryPicture(r, overlayFree)
    }

    /** The page with the selection overlay drawn on it, as the screen shows it in lasso mode. */
    private fun selectionPicture(r: Rect): Bitmap? {
        val p = page ?: return null
        if (pageBitmapDirty || p.revision != pageRevisionDrawn) { renderPage(); pageBitmapDirty = false; pageRevisionDrawn = p.revision }
        return dryPicture(r, overlayFree = true, overlay = true)
    }

    private fun dryPicture(r: Rect, overlayFree: Boolean = false, overlay: Boolean = false): Bitmap? {
        val bm = pageBmp ?: return null
        if (r.isEmpty || r.left < 0 || r.top < 0 || r.right > bm.width || r.bottom > bm.height) return null
        if ((mode == Mode.LASSO && !overlay && !(overlayFree && selection.isEmpty)) || highlightRect != null || dragBmp != null) return null
        // the picture is in the view's own orientation: only the panel's when the display is not rotated (a 180 degree turn
        // keeps the size, so the size check below does not catch it; review 2026-11-14)
        if ((display?.rotation ?: android.view.Surface.ROTATION_0) != android.view.Surface.ROTATION_0) return null
        val screen = toScreen(r)
        if (screen.width() != r.width() || screen.height() != r.height()) return null   /* rotated: not the panel's frame */
        return try {
            val crop = if (!overlay) Bitmap.createBitmap(bm, r.left, r.top, r.width(), r.height())
                       else Bitmap.createBitmap(r.width(), r.height(), Bitmap.Config.ARGB_8888).also { out ->
                           val c = Canvas(out); c.translate(-r.left.toFloat(), -r.top.toFloat()); c.drawBitmap(bm, 0f, 0f, null); drawSelectionOverlay(c)
                       }
            if (!Design.dark) crop.copy(Bitmap.Config.ARGB_8888, false).also { if (it !== crop) crop.recycle() }
            else Bitmap.createBitmap(r.width(), r.height(), Bitmap.Config.ARGB_8888).also { out ->
                Canvas(out).drawBitmap(crop, 0f, 0f, Paint().apply { colorFilter = invertFilter }); crop.recycle()
            }
        } catch (_: Exception) { null }
    }

    private fun toScreen(r: Rect): Rect {
        val loc = IntArray(2); getLocationOnScreen(loc)
        return toPanel(Rect(r.left + loc[0], r.top + loc[1], r.right + loc[0], r.bottom + loc[1]))
    }

    /**
     * Screen (rotated, logical) coordinates to the panel's natural frame. The daemon clamps whatever it
     * is given to the panel, so in landscape an unrotated whole-page request (0,286 1680x978) became a
     * 1264x978 band across the middle of the panel and the ends of the page kept the previous screen's
     * residue (2026-09-20). ROTATION_90 is 90 degrees counter-clockwise from natural.
     */
    private fun toPanel(r: Rect): Rect {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val m = android.util.DisplayMetrics(); @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(m)
        @Suppress("DEPRECATION") val rot = wm.defaultDisplay.rotation
        val lw = m.widthPixels; val lh = m.heightPixels   /* logical size in this rotation */
        return when (rot) {
            Surface.ROTATION_90 -> Rect(lh - r.bottom, r.left, lh - r.top, r.right)
            Surface.ROTATION_270 -> Rect(r.top, lw - r.right, r.bottom, lw - r.left)
            Surface.ROTATION_180 -> Rect(lw - r.right, lh - r.bottom, lw - r.left, lh - r.top)
            else -> r
        }
    }

    /**
     * One flash over the whole panel, header and rails included. A note opened from the library lands
     * where the library (and its New notebook dialog) was drawn, and the page-only clean left that
     * residue in the header strip; the same package stays in front, so the daemon's own switch clean
     * never runs. Shares the 800 ms dedupe with the page clean.
     */
    fun requestScreenClean() {
        if (!channelOpen()) return
        val now = System.currentTimeMillis()
        if (now - lastCleanAt < 800) return; lastCleanAt = now
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val m = android.util.DisplayMetrics(); @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(m)
        val pw = minOf(m.widthPixels, m.heightPixels); val ph = maxOf(m.widthPixels, m.heightPixels)
        backend.requestUpdate(Rect(0, 0, pw, ph), UpdateQuality.CLEAN)
    }

    /** A full-mode clean of the bottom [heightPx] of this view: the band a system toast sat in. */
    fun requestCleanOfBottom(heightPx: Int) {
        if (!channelOpen() || height <= 0) return
        backend.requestUpdate(toScreen(Rect(0, (height - heightPx).coerceAtLeast(0), width, height)), UpdateQuality.CLEAN)
    }

    /** Ask for the whole visible page on the panel. Page turns, template changes, undo of a lot. */
    fun requestFullUpdate(quality: UpdateQuality = UpdateQuality.CLEAN) {
        if (!channelOpen()) return
        // a page open asks once for the page and once for the fresh claim: one flash is enough
        val now = System.currentTimeMillis()
        if (quality == UpdateQuality.CLEAN) { if (now - lastCleanAt < 800) return; lastCleanAt = now }
        backend.requestUpdate(toScreen(Rect(0, 0, width, height)), quality)
    }
    private var lastCleanAt = 0L

    fun undo() {
        val p = page ?: return
        val area = p.undo() ?: return
        redrawPage()
        val r = viewRectOf(area)
        // dark: the dark clean (the flash confined to the box), as a delete gets; light keeps its partial (2026-11-14)
        if (channelOpen()) backend.requestUpdate(toScreen(r), if (Design.dark) UpdateQuality.SCRUB else UpdateQuality.TEXT, pictureNow(r))
        onPageChanged?.invoke()
    }

    fun redo() {
        val p = page ?: return
        val area = p.redo() ?: return
        redrawPage()
        val r = viewRectOf(area)
        // dark: the dark clean (the flash confined to the box), as a delete gets; light keeps its partial (2026-11-14)
        if (channelOpen()) backend.requestUpdate(toScreen(r), if (Design.dark) UpdateQuality.SCRUB else UpdateQuality.TEXT, pictureNow(r))
        onPageChanged?.invoke()
    }

    companion object {
        /** A tap that travelled further than this was a drag, whatever the tool. */
        const val TAP_SLOP_PX = 12f
        /** How long a finger stays locked out after the pen was last seen (Draw with finger on). */
        const val FINGER_LOCKOUT_MS = 1000L
        /** A finger's or passive stylus's pressure: the middle of the pen's real band (StrokeRenderer PRESSURE_LOW..HIGH). */
        const val FINGER_PRESSURE = (StrokeRenderer.PRESSURE_LOW + StrokeRenderer.PRESSURE_HIGH) / 2f
        private const val RULE_SPACING_DOC = 64f
        /** Half the side of a selection handle, in view pixels. */
        private const val HANDLE_PX = 11f
        /** How close a touch has to be to a handle to take hold of it, in view pixels. */
        private const val HANDLE_REACH_PX = 34f
    }
}
