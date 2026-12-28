// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader

import android.app.Application

class ReaderApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // the bundled reading fonts, where the engine can read them (data/BookedFonts.kt)
        com.bookedos.reader.data.BookedFonts.install(this)
        // which screens are in front, so no panel request is posted while none is (epd/InFront.kt)
        com.bookedos.reader.epd.InFront.install(this)
        // one clean each time one of the app's screens takes another's place, opening or going back (ui/ScreenCleans.kt)
        com.bookedos.reader.ui.ScreenCleans.install(this)
        // each time the app is opened, for what the shelf does then: its folders looked through, Libby asked (ui/AppOpens.kt)
        com.bookedos.reader.ui.AppOpens.install(this)
        // "Quiet while reading" left on by a process that died with a book in front: off again (ui/Quiet.kt). An update or
        // a reboot starts the process for this (QuietReceiver), so it does not wait for the app to be opened.
        com.bookedos.reader.ui.Quiet.appStarted(this)
        // while Libby is linked, the link looked at once a day in the background, so a week away does not sign it out
        com.bookedos.reader.plugin.libby.LibbyKeepLinked.follow(this)
        // the launcher icon follows the theme while the app runs (IconTheme.kt)
        IconTheme.install(this)
    }
}
