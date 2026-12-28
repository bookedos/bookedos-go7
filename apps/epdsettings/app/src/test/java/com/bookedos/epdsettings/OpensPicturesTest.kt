// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.epdsettings

import org.junit.Assert.assertEquals
import org.junit.Test

class OpensPicturesTest {
    @Test fun wallpaperRequestsOpenPictures() {
        assertEquals(true, opensPictures("android.intent.action.SET_WALLPAPER", "com.bookedos.epdsettings.WallpaperActivity"))
        assertEquals(true, opensPictures(null, "com.bookedos.epdsettings.WallpaperActivity"))   // Settings: by name, no action
    }
    @Test fun everythingElseOpensTheFirstPage() {
        assertEquals(false, opensPictures("android.intent.action.MAIN", "com.bookedos.epdsettings.MainActivity"))
        assertEquals(false, opensPictures("android.intent.action.VIEW", null))
        assertEquals(false, opensPictures(null, null))
    }
}
