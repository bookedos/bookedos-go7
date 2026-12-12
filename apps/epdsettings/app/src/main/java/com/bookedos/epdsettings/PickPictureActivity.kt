// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.epdsettings

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log

/**
 * Answers "pick a picture from the gallery" (ACTION_PICK for pictures or videos) with Android's own photo picker.
 *
 * BookedOS carries no gallery app, so nothing answered that request and an app that asked without checking stopped:
 * Wallpaper & style > Wallpapers > "Choose a photo" (2026-12-09, a user's report: "Wallpapers & style keeps
 * stopping"; ActivityNotFoundException for PICK image, reproduced on a Go 7 with 1.1.9). This opens the photo picker
 * for the same kind of file and hands the chosen one back with read access, which Android lets the holder of a
 * picked file pass on (proven that day with a throwaway app: the picker's preview opened and the picture was set).
 * Never shown itself: a see-through step between the asking app and the picker.
 */
class PickPictureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return          // brought back while the picker is open: its answer still comes
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(MediaStore.ACTION_PICK_IMAGES).setType(PickKind.pickerType(intent?.type, intent?.data?.toString())), 1)
        } catch (e: Exception) {
            Log.w("EpdPick", "no photo picker: $e")
            setResult(RESULT_CANCELED)
            finish()
        }
    }

    @Deprecated("the platform callback: this activity has no androidx base")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data
        if (resultCode == RESULT_OK && uri != null) {
            val type = try { contentResolver.getType(uri) } catch (_: Exception) { null }
            setResult(RESULT_OK, Intent().setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } else setResult(RESULT_CANCELED)
        finish()
    }
}

/** Which files the photo picker offers for a request, from the request's type or its address. Kept apart for its test. */
object PickKind {
    fun pickerType(type: String?, data: String?): String {
        val t = (type ?: "").lowercase()
        val d = (data ?: "").lowercase()
        return when {
            t.startsWith("video/") || t == "vnd.android.cursor.dir/video" -> "video/*"
            t.startsWith("image/") || t == "vnd.android.cursor.dir/image" -> "image/*"
            "/video/" in d -> "video/*"
            else -> "image/*"
        }
    }
}
