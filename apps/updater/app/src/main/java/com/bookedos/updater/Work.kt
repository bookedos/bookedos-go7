// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.bookedos.updater.core.Release

/**
 * The page's work, owned by the process and not by the activity (agreed design, points 6 and 7): leaving the page with
 * the arrow or the back gesture never cancels, acknowledges or re-sends anything. A check and a download run on a
 * thread while the process lives; an install and a restart are noted in pending.json first ([Pending]) so a process
 * that dies and comes back still knows one is out.
 *
 * Everything here runs on the main thread except the network work, which posts back to it.
 */
object Work {
    private const val TAG = "BookedUpdater"
    const val STEP = 5
    private val main = Handler(Looper.getMainLooper())

    private lateinit var updates: Updates
    private var app: Context? = null
    var phase = Phase.IDLE; private set
    var percent = 0; private set
    /** Minutes left of the download or install, once that can be said. */
    var minutesLeft: Int? = null; private set
    var message: String? = null; private set
    var offered: Release? = null; private set
    private var marker: Marker? = null
    private var polling = false
    private val listeners = LinkedHashSet<() -> Unit>()

    fun init(context: Context): Updates {
        if (!::updates.isInitialized) {
            updates = Updates(context)
            app = context.applicationContext
            offered = updates.offered()
            marker = Pending.read(updates.pendingFile)
        }
        return updates
    }

    fun listen(l: () -> Unit) { listeners += l }
    fun unlisten(l: () -> Unit) { listeners -= l }
    private fun changed() { app?.let { KeepGoing.follow(it, busy) }; for (l in listeners.toList()) l() }

    /** An update is on its way in: the device stays awake and the page stays lit until this is over. */
    val busy: Boolean get() = phase == Phase.DOWNLOADING || phase == Phase.INSTALLING

    private var lastSeen: String? = null

    /**
     * An error belongs to the state it was said in: when the engine's state moves on (an update is ready, undone,
     * confirmed), the old message goes (agreed design: errors stay until a retry, an OK or a state that resolves them).
     */
    fun seen(status: Map<String, Any?>?) {
        val now = listOf(status?.get("state"), (status?.get("pending") as? Map<*, *>)?.get("name"), status?.get("rolled_back") != null).joinToString("|")
        if (lastSeen != null && now != lastSeen && marker == null) message = null
        lastSeen = now
    }

    /** The name an install or restart in flight is for, when the offer is not known (after the process came back). */
    val workingOn: String? get() = marker?.name

    /** The page opened (or came back): look again at the offer, and at the engine. */
    fun refresh() {
        if (phase == Phase.IDLE || phase == Phase.INSTALLING || phase == Phase.RESTARTING) offered = updates.offered()
        val m = marker
        if (m != null) {
            phase = if (m.action == Marker.INSTALL) Phase.INSTALLING else Phase.RESTARTING
            changed(); poll()
            return
        }
        changed()
        // ask the engine for its state as it is now; the page shows the last one meanwhile
        if (phase == Phase.IDLE) ask("status", 8_000, quiet = true) { offered = updates.offered(); changed() }
    }

    // ------------------------------------------------------------------ the steps

    fun check() {
        if (phase != Phase.IDLE || marker != null) return
        phase = Phase.CHECKING; message = null; changed()
        Thread {
            var found: Release? = null
            var problem: String? = null
            try { found = updates.check() } catch (e: Exception) { Log.w(TAG, "check failed", e); problem = e.message ?: "The check did not work" }
            main.post { offered = found ?: if (problem != null) offered else null; message = problem; phase = Phase.IDLE; changed() }
        }.start()
    }

    fun install(release: Release) {
        if (phase != Phase.IDLE || marker != null) return
        // the power rule is asked at the tap, never kept from an earlier look
        if (!updates.enoughPower()) { message = "Charge to 30% or plug in, then install."; changed(); return }
        phase = Phase.DOWNLOADING; percent = 0; minutesLeft = null; message = null; changed()
        Thread {
            var problem: String? = null
            try {
                var from = -1L; var since = 0L                 // a download carried on starts part way: the pace is this run's
                updates.download(release) { have ->
                    // or starts over, when the server sends the whole file again
                    if (from < 0 || have < from) { from = have; since = SystemClock.elapsedRealtime() }
                    val p = (have * 100 / maxOf(1L, release.size)).toInt().coerceIn(0, 100)
                    val ms = SystemClock.elapsedRealtime() - since
                    val left = if (ms < 5_000 || have <= from) null else (((release.size - have) * ms / (have - from) + 59_999) / 60_000).toInt()
                    // a step of ten: every repaint of the panel costs a flash
                    main.post { if (phase == Phase.DOWNLOADING && p / 10 != percent / 10) { percent = p; minutesLeft = left; changed() } }
                }
            } catch (e: Exception) { Log.w(TAG, "download failed", e); problem = e.message ?: "The download did not work" }
            main.post {
                if (problem != null) { message = problem; phase = Phase.IDLE; changed(); return@post }
                send(Marker.INSTALL, release.name)
            }
        }.start()
    }

    /** Stable or Beta, picked on the page. Not while a check, download or install is under way. */
    fun selectFeed(name: String) {
        if (phase != Phase.IDLE || marker != null) return
        updates.selectFeed(name)
        offered = null; message = null; changed()
    }

    fun restart() {
        if (marker != null) return
        val pending = updates.status()?.get("pending") as? Map<*, *>
        send(Marker.RESTART, pending?.get("name") as? String)
    }

    fun acknowledge() {
        if (marker != null) return
        ask("ack", 8_000) { changed() }
    }

    /** An install or restart: noted in pending.json before the request is left, then followed until it is over. */
    private fun send(action: String, name: String?) {
        val id = updates.newId()
        val m = Marker(id, action, System.currentTimeMillis(), name)
        try {
            Pending.write(updates.pendingFile, m)
            updates.request(action, id)
        } catch (e: Exception) {
            updates.pendingFile.delete()
            message = e.message ?: "The update service is not running. Restart the device, then try again."
            phase = Phase.IDLE; changed(); return
        }
        marker = m
        phase = if (action == Marker.INSTALL) Phase.INSTALLING else Phase.RESTARTING
        percent = 0; minutesLeft = null; message = null; changed(); poll()
    }

    /** Reads the status every half second while a marker is out; no requests of our own meanwhile. */
    private fun poll() {
        if (polling) return
        polling = true
        main.postDelayed(object : Runnable {
            override fun run() {
                val m = marker
                if (m == null) { polling = false; return }
                when (val o = Pending.reconcile(m, updates.status(), System.currentTimeMillis())) {
                    Outcome.Keep -> {
                        // a step of five: every repaint of the panel costs a flash
                        val p = if (m.action == Marker.INSTALL) updates.progress(m.id) else null
                        if (p != null && (p.first / STEP != percent / STEP || (minutesLeft == null && p.second != null))) {
                            percent = p.first; minutesLeft = p.second; changed()
                        }
                        main.postDelayed(this, 500); return
                    }
                    is Outcome.Done -> { if (o.error != null) message = o.error }
                    is Outcome.Expired -> message = o.message
                }
                marker = null; updates.pendingFile.delete(); polling = false
                phase = Phase.IDLE
                offered = updates.offered()
                changed()
            }
        }, 300)
    }

    /** Leaves a request and waits for the status that answers it. [done] gets null when no answer came. */
    private fun ask(action: String, timeoutMs: Long, quiet: Boolean = false, done: (Map<String, Any?>?) -> Unit) {
        val id = try { updates.request(action) } catch (e: Exception) {
            if (!quiet) { message = e.message; changed() }
            done(null); return
        }
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        main.postDelayed(object : Runnable {
            override fun run() {
                val s = updates.status()
                when {
                    s?.get("handled") == id -> done(s)
                    SystemClock.uptimeMillis() > deadline -> {
                        if (!quiet) { message = "The update service did not answer. Restart the device, then try again."; changed() }
                        done(null)
                    }
                    else -> main.postDelayed(this, 300)
                }
            }
        }, 200)
    }

    /** While the engine checks a new start ("confirming"), the page asks again every six seconds while it is open. */
    fun askAgainLater(open: () -> Boolean) {
        if (later) return
        later = true
        main.postDelayed({ later = false; if (open() && phase == Phase.IDLE && marker == null) ask("status", 8_000, quiet = true) { changed() } }, 6_000)
    }
    private var later = false

    /** For the tests: start from nothing. */
    internal fun resetForTest() {
        main.removeCallbacksAndMessages(null)
        phase = Phase.IDLE; percent = 0; minutesLeft = null; message = null; offered = null; marker = null; polling = false; later = false; lastSeen = null; listeners.clear()
    }

    /** For the screenshot tests: put the page in a phase without network or engine. */
    internal fun setForTest(phase: Phase, percent: Int = 0, message: String? = null, offered: Release? = null, minutesLeft: Int? = null) {
        this.phase = phase; this.percent = percent; this.minutesLeft = minutesLeft; this.message = message; this.offered = offered
        changed()
    }

    internal fun initForTest(u: Updates, context: Context? = null) { updates = u; app = context; offered = null; marker = Pending.read(u.pendingFile) }
}
