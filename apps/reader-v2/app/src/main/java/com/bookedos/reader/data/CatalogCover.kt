// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import javax.net.ssl.HttpsURLConnection

/** Treat provider URLs and image dimensions as untrusted. Never follow arbitrary redirects. */
internal object CatalogCover {
    private const val MAX_BYTES = 2 * 1024 * 1024
    private val appleHost = Regex("""is[0-9]+(-ssl)?\.mzstatic\.com""")

    fun apple(raw: String): String {
        val uri = runCatching { URI(raw) }.getOrNull() ?: return ""
        if (!appleHost.matches(uri.host.orEmpty()) || !allowed(uri)) return ""
        return raw.replace(Regex("""/100x100bb(?=[.-])"""), "/400x400bb")
    }

    private fun allowed(uri: URI): Boolean =
        uri.scheme == "https" &&
            uri.port == -1 &&
            uri.userInfo == null &&
            (appleHost.matches(uri.host.orEmpty()) || uri.host == "covers.openlibrary.org")

    // Covers API redirects through the Internet Archive to a specific image server.
    internal fun archiveRedirect(uri: URI) =
        uri.scheme == "https" &&
            uri.port == -1 &&
            uri.userInfo == null &&
            ((uri.host == "archive.org" && uri.path.startsWith("/download/")) ||
                (Regex("""ia[0-9]+[.]us[.]archive[.]org""").matches(uri.host.orEmpty()) &&
                    uri.path == "/view_archive.php"))

    fun download(address: String): ByteArray {
        val uri = URI(address)
        require(allowed(uri))
        return read(uri, if (uri.host == "covers.openlibrary.org") 2 else 0)
    }

    private fun read(uri: URI, remaining: Int): ByteArray {
        val connection = uri.toURL().openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 3500
            connection.readTimeout = 5000
            connection.setRequestProperty("User-Agent", "BookedReader/1.0 (Android; book covers)")
            if (remaining > 0 && connection.responseCode in listOf(301, 302, 307, 308)) {
                val next = URI(connection.getHeaderField("Location"))
                require(archiveRedirect(next))
                return read(next, remaining - 1)
            }
            if (connection.responseCode != 200 || connection.contentLengthLong > MAX_BYTES)
                throw IOException("Cover unavailable")
            return connection.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > MAX_BYTES) throw IOException("Cover too large")
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } finally {
            connection.disconnect()
        }
    }

    /** Re-encode a bounded thumbnail in the destination directory before atomic publication. */
    fun prepare(bytes: ByteArray, destination: File): File {
        require(bytes.size in 1..MAX_BYTES)
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        require(options.outWidth in 64..2048 && options.outHeight in 80..3072)
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (
            options.outWidth / options.inSampleSize > 600 ||
                options.outHeight / options.inSampleSize > 900
        ) options.inSampleSize *= 2
        val bitmap =
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                ?: throw IOException("Invalid cover")
        try {
            val tmp = File.createTempFile("art-", ".tmp", destination.parentFile)
            try {
                check(
                    tmp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                )
                return tmp
            } catch (e: Exception) {
                tmp.delete()
                throw e
            }
        } finally {
            bitmap.recycle()
        }
    }
}
