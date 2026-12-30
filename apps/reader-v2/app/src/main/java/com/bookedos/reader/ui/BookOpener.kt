// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.ui

import android.app.Activity
import android.content.*
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import com.bookedos.reader.data.Db
import com.bookedos.reader.data.KoProgress
import com.bookedos.reader.data.Prefs
import java.io.File
import java.io.FileNotFoundException

/** A grant names one private, unprotected book. Never accept paths supplied by a caller. */
class ReadingProvider : ContentProvider() {
    override fun onCreate() = true

    private fun document(uri: Uri): File {
        val ctx = requireNotNull(context)
        val id = uri.pathSegments.firstOrNull()?.toLongOrNull() ?: throw FileNotFoundException()
        val file = eligible(ctx, id) ?: throw FileNotFoundException()
        if (uri != address(ctx, id, file)) throw FileNotFoundException()
        return file
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException()
        return ParcelFileDescriptor.open(document(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri) = runCatching { mime[document(uri).extension] }.getOrNull()

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        args: Array<out String>?,
        sort: String?,
    ): MatrixCursor {
        val file = document(uri)
        val values =
            mapOf(
                OpenableColumns.DISPLAY_NAME to uri.lastPathSegment,
                OpenableColumns.SIZE to file.length(),
            )
        val columns = projection?.filter { it in values } ?: values.keys.toList()
        return MatrixCursor(columns.toTypedArray()).apply { addRow(columns.map { values[it] }) }
    }

    override fun insert(uri: Uri, values: ContentValues?) = throw UnsupportedOperationException()

    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) =
        throw UnsupportedOperationException()

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        args: Array<out String>?,
    ) = throw UnsupportedOperationException()

    companion object {
        val mime =
            mapOf(
                "epub" to "application/epub+zip",
                "pdf" to "application/pdf",
                "html" to "text/html",
                "mobi" to "application/x-mobipocket-ebook",
                "fb2" to "application/x-fictionbook+xml",
                "cbz" to "application/vnd.comicbook+zip",
            )

        fun eligible(ctx: Context, id: Long): File? {
            val db = Db.of(ctx)
            val book = db.book(id) ?: return null
            if (book.uri.startsWith("libby:") || db.pluginRef(id) != null) return null
            val file = File(book.path)
            return file.takeIf {
                it.extension in mime &&
                    it.isFile &&
                    it.canonicalFile ==
                        File(ctx.filesDir.canonicalFile, "books/$id.${it.extension}").absoluteFile
            }
        }

        fun address(ctx: Context, id: Long, file: File): Uri =
            Uri.Builder()
                .scheme("content")
                .authority(ctx.packageName + ".reading")
                .appendPath(id.toString())
                // KOReader uses the display name for its local copy. Avoid collisions across app
                // IDs.
                .appendPath(KoProgress(ctx).handoffName(id, file))
                .build()
    }
}

internal object BookOpener {
    private val packages =
        listOf(
            "org.koreader.launcher",
            "org.koreader.launcher.fdroid",
            "org.koreader.launcher.debug",
        )

    fun open(a: Activity, id: Long) {
        val db = Db.of(a)
        val book = db.book(id) ?: return
        val ends = db.pluginEnd(id)
        val loan = ends != null || book.uri.startsWith("libby:")
        open(a, ShelfItem.Book(book, if (loan) Source.LIBBY else Source.LOCAL, ends ?: 0L))
    }

    private fun targets(a: Activity, id: Long): Sequence<Intent> {
        val file =
            runCatching { ReadingProvider.eligible(a, id) }.getOrNull() ?: return emptySequence()
        val uri = ReadingProvider.address(a, id, file)
        return packages
            .asSequence()
            .map { pkg ->
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, ReadingProvider.mime[file.extension])
                    .setPackage(pkg)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            .filter { it.resolveActivity(a.packageManager) != null }
    }

    fun label(a: Activity, item: ShelfItem.Book): String {
        val prefs = Prefs(a)
        if (item.source != Source.LIBBY) {
            when (prefs.readerChoice) {
                "KOReader" ->
                    return if (targets(a, item.book.id).any()) "Open in KOReader"
                    else "Reader options"
                "Ask each time" -> return "Choose reader"
            }
        }
        return if (
            item.current &&
                (!prefs.openedExternally(item.book) ||
                    item.book.page > 0 ||
                    item.book.progress > 0f)
        )
            "Resume in BookedReader"
        else "Read in BookedReader"
    }

    fun open(a: Activity, item: ShelfItem.Book) {
        val id = item.book.id
        if (item.loanEnded) {
            PanelClean.toast(a, "Loan ended. Check your loans in Libby.")
            return
        }
        fun internal() = ReaderActivity.open(a, id)
        val choice = Prefs(a).readerChoice
        if (choice == "BookedReader" || item.source == Source.LIBBY) return internal()
        fun external() {
            val ko = KoProgress(a)
            ko.prepare(id)
            for (intent in targets(a, id)) {
                try {
                    a.startActivity(intent)
                } catch (_: ActivityNotFoundException) {
                    continue
                } catch (_: SecurityException) {
                    break
                }
                // Android accepted the directed handoff. KOReader owns its own position.
                Prefs(a).externalOpen(id, Db.of(a).recordOpen(id))
                ko.opened(id, requireNotNull(intent.`package`))
                return
            }
            Design.dialog(a)
                .setTitle("KOReader unavailable")
                .setMessage(
                    "Install KOReader or use BookedReader for this file. Each reader saves a separate position."
                )
                .setPositiveButton("BookedReader") { _, _ -> internal() }
                .setNegativeButton("Cancel", null)
                .show()
        }
        if (choice == "KOReader") external()
        else
            Design.dialog(a)
                .setTitle("Open this book with")
                .setItems(arrayOf("BookedReader", "KOReader")) { _, i ->
                    if (i == 0) internal() else external()
                }
                .setNegativeButton("Cancel", null)
                .show()
    }
}
