// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.epdsettings

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class PickKindTest {
    @Test fun picturesByType() {
        assertEquals("image/*", PickKind.pickerType("image/*", null))
        assertEquals("image/*", PickKind.pickerType("image/png", null))
        assertEquals("image/*", PickKind.pickerType("vnd.android.cursor.dir/image", "content://media/external/images/media"))
    }

    @Test fun videosByTypeOrAddress() {
        assertEquals("video/*", PickKind.pickerType("video/*", null))
        assertEquals("video/*", PickKind.pickerType("vnd.android.cursor.dir/video", null))
        assertEquals("video/*", PickKind.pickerType(null, "content://media/external/video/media"))
    }

    @Test fun nothingSaidMeansPictures() = assertEquals("image/*", PickKind.pickerType(null, null))

    /** The report this came from: a gallery pick of pictures must have an answer in the manifest. */
    @Test fun manifestAnswersGalleryPicks() {
        val m = sequenceOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml").map(::File).first { it.isFile }.readText()
        val block = m.substringAfter("android:name=\".PickPictureActivity\"").substringBefore("</activity>")
        for (want in listOf("android.intent.action.PICK", "android.intent.category.DEFAULT", "image/*", "video/*",
            "vnd.android.cursor.dir/image", "vnd.android.cursor.dir/video", "android:exported=\"true\""))
            assert(want in block) { "PickPictureActivity is missing $want" }
    }
}
