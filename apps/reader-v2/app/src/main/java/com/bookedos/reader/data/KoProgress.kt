// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

internal data class KoSave(
    val fraction: Double,
    val complete: Boolean,
    val wholeEnd: Boolean,
    val path: String,
    val checksum: String,
)

/** Read the small set of scalar fields emitted by KOReader's serializer. Never evaluate Lua. */
internal object KoMetadata {
    const val LIMIT = 2 * 1024 * 1024
    private val field = Regex("""^    \["([a-z_0-9]+)"\] = (.+),$""")
    private val status = Regex("""^        \["status"\] = "([a-z]+)",$""")

    fun parse(text: String): KoSave? {
        if (text.length > LIMIT || !text.trimEnd().endsWith("\n}")) return null
        var summary = false
        var started = false
        var done = false
        val fields = mutableMapOf<String, String>()
        for (raw in text.lineSequence()) {
            if (raw == "return {") {
                started = true
                continue
            }
            if (!started) continue
            if (raw == "    [\"summary\"] = {") {
                summary = true
                continue
            }
            if (raw == "    },") {
                summary = false
                continue
            }
            if (summary) {
                status.matchEntire(raw)?.let { done = it.groupValues[1] == "complete" }
                continue
            }
            if (raw.length > 4096) continue
            val (key, value) = field.matchEntire(raw)?.destructured ?: continue
            if (key in keys && fields.put(key, value) != null) return null
        }
        val percent =
            fields["percent_finished"]?.toDoubleOrNull()?.takeIf { it in 0.0..1.0 } ?: return null
        val path = fields["doc_path"]?.removeSurrounding("\"") ?: return null
        val checksum = fields["partial_md5_checksum"]?.removeSurrounding("\"").orEmpty()
        val flows =
            fields["handmade_flows_enabled"] == "true" || fields["hide_nonlinear_flows"] == "true"
        return KoSave(percent, done, percent == 1.0 && !flows, path, checksum)
    }

    private val keys =
        setOf(
            "doc_path",
            "partial_md5_checksum",
            "percent_finished",
            "handmade_flows_enabled",
            "hide_nonlinear_flows",
        )

    // Same file identifier as KOReader's util.partialMD5. Also check the handoff path.
    fun identifier(file: File): String {
        val digest = MessageDigest.getInstance("MD5")
        RandomAccessFile(file, "r").use { f ->
            val block = ByteArray(1024)
            for (i in -1..10) {
                val offset = if (i < 0) 0L else 1024L shl (2 * i)
                if (offset >= f.length()) break
                f.seek(offset)
                val count = minOf(1024L, f.length() - offset).toInt()
                f.readFully(block, 0, count)
                digest.update(block, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

/** One persisted read-only grant to KOReader metadata, independent of the book import folders. */
internal class KoProgress(context: Context) {
    private val app = context.applicationContext
    private val settings = app.getSharedPreferences("ko-progress", 0)
    private val resolver = app.contentResolver
    private val root
        get() = settings.getString("folder", null)?.let(Uri::parse)

    val connected
        get() = root != null

    val authorized
        get() =
            root?.let { tree ->
                resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }
            } == true

    val lastSync
        get() = settings.getLong("last", 0)

    private val access = Intent.FLAG_GRANT_READ_URI_PERMISSION

    fun connect(tree: Uri) {
        require(tree.authority == "com.android.externalstorage.documents")
        val id = DocumentsContract.getTreeDocumentId(tree)
        require(id.endsWith(":koreader/docsettings") || id.endsWith(":koreader/hashdocsettings"))
        val old = root
        val existing =
            resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }
        resolver.takePersistableUriPermission(tree, access)
        if (old != tree) {
            release()
            settings.edit().putBoolean("ownGrant", !existing).apply()
        }
        settings
            .edit()
            .apply {
                settings.all.keys.filter { it.startsWith("seen:") }.forEach { remove(it) }
                putString("folder", tree.toString())
                putBoolean("index", true)
                remove("last")
            }
            .apply()
    }

    private fun release() {
        if (settings.getBoolean("ownGrant", false))
            root?.let { runCatching { resolver.releasePersistableUriPermission(it, access) } }
    }

    fun disconnect() {
        release()
        settings.edit().remove("folder").remove("last").remove("ownGrant").remove("index").apply()
    }

    // KOReader can carry the previous book's checksum into a new PDF sidecar.
    // Give new imports a stable, unique handoff name. Keep old names to retain saved places.
    fun handoffName(id: Long, file: File): String {
        val tag = settings.getString("identity:$id", null)
        return if (tag == null) "${app.packageName}-${file.name}"
        else "${app.packageName}-$id-$tag.${file.extension}"
    }

    fun prepare(id: Long) {
        if (
            settings.contains("identity:$id") ||
                app.getSharedPreferences("reader", 0).contains("externalOpen:$id")
        )
            return
        settings
            .edit()
            .putString("identity:$id", java.util.UUID.randomUUID().toString().take(16))
            .apply()
    }

    fun opened(id: Long, pkg: String) {
        val old = settings.getLong("pending", -1)
        settings
            .edit()
            .apply {
                if (old != id) putLong("previous", old)
                putLong("pending", id)
                putString("package:$id", pkg)
            }
            .apply()
    }

    /**
     * Resolve just the current handoff on resume. Only first connection backfills other handoffs.
     */
    fun sync(db: Db, backfill: Boolean = false, active: () -> Boolean = { true }): Boolean {
        val tree = root ?: return false
        if (!authorized) return false
        val pending = settings.getLong("pending", -1)
        // Android may have paused the library before the external reader finished saving.
        // Keep the preceding handoff too, in case the reader switched books immediately.
        val previous = settings.getLong("previous", -1)
        var changed = false
        fun checkBook(id: Long) {
            if (!active() || tree != root) return
            val book = db.book(id) ?: return
            val pkg = settings.getString("package:$id", "org.koreader.launcher")!!
            runCatching {
                val (save, time) = read(tree, book, pkg) ?: return
                if (tree != root || !active()) return
                if (ReadingHistory.accept(db, id, save, time)) changed = true
                settings
                    .edit()
                    .putLong("last", System.currentTimeMillis())
                    .putLong("seen:$id", time)
                    .apply()
            }
        }
        if (pending > 0) checkBook(pending)
        if (previous > 0 && backfill) checkBook(previous)
        if (backfill && settings.getBoolean("index", false)) {
            val ids =
                app.getSharedPreferences("reader", 0)
                    .all
                    .keys
                    .filter { it.startsWith("externalOpen:") }
                    .mapNotNull { it.substringAfter(":").toLongOrNull() }
            for (id in ids) {
                if (!active() || root != tree) return changed
                if (id != pending && id != previous) checkBook(id)
            }
            settings.edit().putBoolean("index", false).apply()
        }
        return changed
    }

    @Suppress("DEPRECATION")
    private fun read(tree: Uri, book: Db.Book, pkg: String): Pair<KoSave, Long>? {
        val file = File(book.path)
        if (
            !file.isFile ||
                file.name != "${book.id}.${file.extension}" ||
                book.uri.startsWith("libby:")
        )
            return null
        val id = DocumentsContract.getTreeDocumentId(tree)
        val key by lazy { KoMetadata.identifier(file) }
        val name = handoffName(book.id, file)
        val legacy = !settings.contains("identity:${book.id}")
        val home = Environment.getExternalStorageDirectory().absolutePath
        val basePaths = listOf("$home/Android/data/$pkg/files", "$home/koreader/imported")
        val paths = basePaths.map { "$it/$name" }
        val folders =
            if (id.endsWith("/hashdocsettings")) listOf("/${key.take(2)}/$key.sdr")
            else paths.map { it.substringBeforeLast('.') + ".sdr" }
        return folders.firstNotNullOfOrNull { folder ->
            val doc =
                DocumentsContract.buildDocumentUriUsingTree(
                    tree,
                    "$id$folder/metadata.${file.extension}.lua",
                )
            runCatching {
                    val modified =
                        resolver
                            .query(
                                doc,
                                arrayOf(Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SIZE),
                                null,
                                null,
                                null,
                            )
                            ?.use {
                                if (
                                    !it.moveToFirst() ||
                                        it.getLong(1) !in 1..KoMetadata.LIMIT.toLong()
                                )
                                    return@firstNotNullOfOrNull null
                                it.getLong(0)
                            } ?: return@firstNotNullOfOrNull null
                    if (settings.getLong("seen:${book.id}", -1L) == modified) return null
                    val text =
                        resolver.openInputStream(doc)?.bufferedReader()?.use { reader ->
                            val out = StringBuilder()
                            val buf = CharArray(8192)
                            while (true) {
                                val n = reader.read(buf)
                                if (n < 0) break
                                if (out.length + n > KoMetadata.LIMIT)
                                    return@firstNotNullOfOrNull null
                                out.append(buf, 0, n)
                            }
                            out.toString()
                        } ?: return@firstNotNullOfOrNull null
                    val save = KoMetadata.parse(text) ?: return@firstNotNullOfOrNull null
                    if (save.path !in paths || (legacy && save.checksum != key))
                        return@firstNotNullOfOrNull null
                    save to modified
                }
                .getOrNull()
        }
    }
}
