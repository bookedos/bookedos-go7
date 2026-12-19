// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.data

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File

/**
 * The grants this app keeps on documents outside it: a folder it was given (Add books > Folder) and each file picked
 * by hand. Read and write where the provider allows both, so the shelf's Delete can delete the file itself; read
 * alone otherwise. A grant is let go when the book it was for leaves the shelf.
 */
object Grants {
    private const val RW = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    /** Keeps the grant on [uri] past this screen: read and write, else read; quietly nothing when the provider gave none. */
    fun keep(cr: ContentResolver, uri: Uri) {
        try { cr.takePersistableUriPermission(uri, RW); return } catch (_: Exception) {}
        try { cr.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
    }

    /** Lets go of a grant kept on the one document [uri] (never a folder's: other books may come from it). */
    fun release(cr: ContentResolver, uri: Uri) {
        if (uri.scheme != "content" || DocumentsContract.isTreeUri(uri)) return
        for (p in cr.persistedUriPermissions.toList()) if (p.uri == uri) {
            var flags = 0
            if (p.isReadPermission) flags = flags or Intent.FLAG_GRANT_READ_URI_PERMISSION
            if (p.isWritePermission) flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            try { cr.releasePersistableUriPermission(uri, flags) } catch (_: Exception) {}
        }
    }

    /** A folder import stores a canonical document URI, but its permission names the tree. */
    internal fun openOriginal(cr: ContentResolver, doc: Uri): java.io.InputStream? {
        fun open(uri: Uri) = try { cr.openInputStream(uri) } catch (_: Exception) { null }
        open(doc)?.let { return it }
        val id = try { DocumentsContract.getDocumentId(doc) } catch (_: Exception) { return null }
        for (p in cr.persistedUriPermissions) {
            val tree = p.uri
            if (tree.authority != doc.authority || !p.isReadPermission || !DocumentsContract.isTreeUri(tree)) continue
            open(DocumentsContract.buildDocumentUriUsingTree(tree, id))?.let { return it }
        }
        return null
    }

    /**
     * Deletes the document [doc], the file of a book read in at [size] bytes: by its path when Android's own providers
     * say where the file is, this app has All files access ([canManage]) and the file there is the book's ([isTheBook]);
     * else through its provider, by its own grant first, then under each folder this app holds with write, for one that
     * came from a folder. True when it is gone, false when nothing reaches it.
     *
     * A path with no file at it is not taken as the book's file gone: it says nothing sure (a card not in, a row out of
     * date), and counting it as deleted left the book's own file where it was, with the reader told nothing.
     */
    fun delete(cr: ContentResolver, doc: Uri, size: Long, canManage: () -> Boolean = { Environment.isExternalStorageManager() }): Boolean {
        val f = pathOf(cr, doc)
        if (f != null && canManage() && f.isFile && isTheBook(cr, doc, f, size) && f.delete()) return true
        fun tryDelete(u: Uri): Boolean = try { DocumentsContract.deleteDocument(cr, u) } catch (_: Exception) { false }
        if (tryDelete(doc)) return true
        val id = try { DocumentsContract.getDocumentId(doc) } catch (_: Exception) { return false }
        for (p in cr.persistedUriPermissions) {
            val tree = p.uri
            if (tree.authority != doc.authority || !p.isWritePermission || !DocumentsContract.isTreeUri(tree)) continue
            if (tryDelete(DocumentsContract.buildDocumentUriUsingTree(tree, id))) return true
        }
        return false
    }

    /**
     * The file behind a document of Android's own providers: the external storage provider names the volume and the
     * path in its id (`primary:Books/x.epub`); the Downloads and media providers name a media store row (`msf:61`,
     * `document:169`) or a raw path (`raw:/storage/...`). Null for any other provider, and for a media row the store
     * does not name a path for.
     */
    fun pathOf(cr: ContentResolver, uri: Uri): File? {
        if (uri.scheme == "file") return uri.path?.let { File(it) }
        if (uri.scheme != "content") return null
        val id = try { DocumentsContract.getDocumentId(uri) } catch (_: Exception) { return null }
        return when (uri.authority) {
            "com.android.externalstorage.documents" -> {
                val volume = id.substringBefore(':'); val rel = id.substringAfter(':', "")
                if (rel.isEmpty()) null else if (volume == "primary") File(Environment.getExternalStorageDirectory(), rel) else File("/storage/$volume", rel)
            }
            "com.android.providers.downloads.documents", "com.android.providers.media.documents" ->
                if (id.startsWith("raw:")) File(id.removePrefix("raw:")) else mediaUri(uri)?.let { mediaPath(cr, it) }
            else -> null
        }
    }

    /**
     * The media store row a Downloads or media provider document stands for, or null. Only two kinds of id name one: the
     * Downloads provider's `msf:61`, and the media provider's image, video, audio or document with its row (`document:169`).
     * A bare number is an entry of Android's download list, not a row: it was read as row 61, some other file, which
     * Delete then deleted. `raw:` names a path, and the media provider's folders, albums and artists are not files.
     */
    fun mediaUri(uri: Uri): Uri? {
        if (uri.scheme != "content") return null
        val id = try { DocumentsContract.getDocumentId(uri) } catch (_: Exception) { return null }
        val kind = id.substringBefore(':', "")
        val row = id.substringAfter(':', "").toLongOrNull() ?: return null
        val names = when (uri.authority) {
            "com.android.providers.downloads.documents" -> kind == "msf"
            "com.android.providers.media.documents" -> kind in MEDIA_KINDS
            else -> false
        }
        return if (names) ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), row) else null
    }
    private val MEDIA_KINDS = setOf("image", "video", "audio", "document")

    /**
     * Whether [f], the file [doc]'s id led to, is the book's own: of the book's [size] as it was read in, or named as the
     * document's provider still names it (while a grant reaches it). Any other file there is not deleted by its path.
     */
    private fun isTheBook(cr: ContentResolver, doc: Uri, f: File, size: Long): Boolean =
        (size > 0 && f.length() == size) || displayName(cr, doc)?.let { it == f.name } == true

    /** The name [doc]'s provider gives it, or null when it gives none (no grant reaches it any more). */
    private fun displayName(cr: ContentResolver, doc: Uri): String? = try {
        cr.query(doc, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    } catch (_: Exception) { null }

    private fun mediaPath(cr: ContentResolver, row: Uri): File? = try {
        cr.query(row, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotEmpty() }?.let { File(it) } else null }
    } catch (_: Exception) { null }
}
