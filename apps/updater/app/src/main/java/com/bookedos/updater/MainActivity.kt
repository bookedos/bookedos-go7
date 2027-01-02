// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater

import android.app.Activity
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.bookedos.ui.DaemonRegion
import com.bookedos.ui.HeaderView
import com.bookedos.ui.Palette
import com.bookedos.ui.Ui

/**
 * Settings > System > System update, in the BookedOS house style:
 * a header with the system pages' back arrow, then one of three pages: System update, Update history, and a past
 * release's notes. The arrow and the back gesture take the same path: notes to history, history to System update,
 * System update back to where it was opened from (Settings or the Quick Panel). Going back never touches the update:
 * the work belongs to [Work], not to this page.
 *
 * Ink on paper, no motion, nothing shown for a moment and taken away again (no dialogs, no toasts).
 */
class MainActivity : Activity() {
    enum class Page { MAIN, HISTORY, NOTES }

    private lateinit var updates: Updates
    private lateinit var header: HeaderView
    private lateinit var frame: FrameLayout
    lateinit var main: MainPage; private set
    lateinit var history: HistoryPage; private set
    lateinit var notesPage: NotesPage; private set
    private lateinit var region: DaemonRegion
    var page = Page.MAIN; private set
    private var notesOf: HistoryLine? = null
    private var shown = false
    private var lastHeading: String? = null
    private var lastLines: List<String>? = null
    private val listener: () -> Unit = { if (shown) render() }
    private val back = OnBackInvokedCallback { navigateBack() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Palette.apply(this)
        updates = Work.init(this)
        header = HeaderView(this)
        frame = FrameLayout(this).apply { layoutParams = Ui.fill() }
        main = MainPage(this, onAction = ::act, onHistory = { open(Page.HISTORY) }, onFeed = { Work.selectFeed(it) })
        history = HistoryPage(this) { h -> notesOf = h; open(Page.NOTES) }
        notesPage = NotesPage(this)
        for (v in listOf(main, history, notesPage)) frame.addView(v, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val root = Ui.vertical(this).apply {
            setBackgroundColor(Palette.PAPER)
            addView(header)
            addView(frame)
        }
        Ui.insetForSystemBars(root)
        setContentView(root)
        region = DaemonRegion(this) { shown }
        region.attach()
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
        // where the person was, after a change of font size or Dark theme
        savedInstanceState?.let { s ->
            val h = s.getString("notes_name")
            val wanted = runCatching { Page.valueOf(s.getString("page") ?: "MAIN") }.getOrDefault(Page.MAIN)
            page = wanted
            if (wanted == Page.NOTES) notesOf = PageState.history(updates.status(), java.util.Locale.getDefault()).firstOrNull { it.name == h && it.notes != null }
            if (page == Page.NOTES && notesOf == null) page = Page.HISTORY
        }
        CheckJob.schedule(this)
        show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("page", page.name)
        outState.putString("notes_name", notesOf?.name)
    }

    override fun onResume() {
        super.onResume()
        shown = true
        Notices.clear(this)
        Work.listen(listener)
        Work.refresh()
    }

    override fun onPause() {
        super.onPause()
        shown = false
        Work.unlisten(listener)
    }

    override fun onDestroy() {
        onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back)
        super.onDestroy()
    }

    // ------------------------------------------------------------------ pages

    private fun open(p: Page) { page = p; show() }

    /** The arrow and the back gesture: one path, and never a request to the engine. */
    fun navigateBack() {
        when (page) {
            Page.NOTES -> open(Page.HISTORY)
            Page.HISTORY -> open(Page.MAIN)
            Page.MAIN -> finish()
        }
    }

    private fun show() {
        main.visibility = if (page == Page.MAIN) View.VISIBLE else View.GONE
        history.visibility = if (page == Page.HISTORY) View.VISIBLE else View.GONE
        notesPage.visibility = if (page == Page.NOTES) View.VISIBLE else View.GONE
        when (page) {
            Page.MAIN -> { header.setTitle("System update"); header.setNavigation("Back") { navigateBack() } }
            Page.HISTORY -> { header.setTitle("Update history"); header.setNavigation("Back to System update") { navigateBack() } }
            Page.NOTES -> { header.setTitle("Release notes"); header.setNavigation("Back to Update history") { navigateBack() } }
        }
        notesOf?.let { if (page == Page.NOTES) notesPage.bind(it) }
        render()
    }

    // ------------------------------------------------------------------ the state

    fun state(): PageState {
        val status = updates.status()
        Work.seen(status)
        val version = updates.version(status)
        val channel = updates.channel(status)
        val offered = Work.offered
        return PageState.of(PageState.Companion.Input(
            status = status,
            installedName = version?.name, installedBuild = version?.build,
            channelSet = channel != null,
            testChannel = channel?.takeIf { it.dev }?.url,
            offeredName = offered?.name, offeredSize = offered?.size ?: 0, offeredNotes = offered?.notes,
            phase = Work.phase, percent = Work.percent, workingOn = Work.workingOn,
            message = Work.message, checkedAt = updates.checkedAt,
            feeds = channel?.feeds ?: emptyList(), feed = updates.feed(channel), minutesLeft = Work.minutesLeft,
        ))
    }

    private fun render() {
        val s = state()
        main.bind(s)
        history.bind(s.history)
        // the percent and the time left change by themselves: ask the daemon for those lines' boxes (no flash, no full refresh)
        val busy = Work.busy
        // the screen stays on while the page shows an update going in; the power button and the cover still turn it off
        if (busy) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (busy && lastHeading != null && lastHeading != s.heading) main.heading.post { region.region(main.heading) }
        if (busy && lastLines != null && lastLines != s.lines) main.lines.post { region.region(main.lines) }
        lastHeading = s.heading; lastLines = s.lines
        if ((updates.status()?.get("state") as? String) == "confirming") Work.askAgainLater { shown }
    }

    private fun act(a: MainAction) {
        when (a) {
            MainAction.CHECK -> Work.check()
            MainAction.INSTALL -> Work.offered?.let { Work.install(it) }
            MainAction.RESTART -> Work.restart()
            MainAction.ACK -> Work.acknowledge()
        }
    }

    /** The device's page buttons turn the visible page's pager; volume keys are not ours. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_PAGE_DOWN) {
            val used = when (page) {
                Page.MAIN -> main.notes.onPageKey(keyCode)
                Page.HISTORY -> history.list.onPageKey(keyCode)
                Page.NOTES -> notesPage.notes.onPageKey(keyCode)
            }
            if (used) return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
