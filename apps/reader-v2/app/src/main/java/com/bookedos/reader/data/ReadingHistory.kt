// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.core.database.sqlite.transaction
import java.io.File
import java.security.MessageDigest

/** Completion belongs to the book. Only BookedReader owns books.page, anchor and token. */
internal data class ReadingHistory(
    val koFraction: Double? = null,
    val koActive: Boolean = false,
    val rereading: Boolean = false,
    val reset: Boolean = false,
    val koTime: Long = 0,
) {
    companion object {
        fun create(w: SQLiteDatabase) {
            w.execSQL(
                """CREATE TABLE IF NOT EXISTS reading_history (
                book INTEGER PRIMARY KEY, stars INTEGER CHECK(stars BETWEEN 1 AND 5),
                ko_fraction REAL, ko_time INTEGER NOT NULL DEFAULT 0,
                ko_complete INTEGER NOT NULL DEFAULT 0, internal_time INTEGER NOT NULL DEFAULT 0,
                rereading INTEGER NOT NULL DEFAULT 0, reset INTEGER NOT NULL DEFAULT 0,
                decision_time INTEGER NOT NULL DEFAULT 0)"""
            )
            w.execSQL(
                """CREATE TRIGGER IF NOT EXISTS remove_history AFTER DELETE ON books
                BEGIN DELETE FROM reading_history WHERE book=OLD.id; END"""
            )
            w.execSQL(
                """CREATE TABLE IF NOT EXISTS removed_history (
                fingerprint TEXT PRIMARY KEY, finished INTEGER NOT NULL, stars INTEGER)"""
            )
        }

        fun upgrade(w: SQLiteDatabase) {
            create(w)
            w.execSQL(
                """INSERT OR IGNORE INTO reading_history(book,stars)
                SELECT book,stars FROM library_review WHERE source='' AND writer='' AND stars BETWEEN 1 AND 5"""
            )
            w.execSQL(
                """UPDATE books SET finished=1 WHERE opened>0 AND
                (progress=1 OR (page_count>1 AND page=page_count-1))"""
            )
        }

        private fun ensure(w: SQLiteDatabase, id: Long) {
            w.execSQL(
                "INSERT OR IGNORE INTO reading_history(book) SELECT id FROM books WHERE id=?",
                arrayOf(id),
            )
        }

        fun rate(db: Db, id: Long, stars: Int?) {
            require(stars == null || stars in 1..5)
            db.writableDatabase.transaction {
                ensure(this, id)
                check(
                    update(
                        "reading_history",
                        ContentValues().apply { put("stars", stars) },
                        "book=?",
                        arrayOf(id.toString()),
                    ) == 1
                )
            }
        }

        fun decide(w: SQLiteDatabase, id: Long, done: Boolean) {
            ensure(w, id)
            w.execSQL("UPDATE books SET finished=? WHERE id=?", arrayOf(if (done) 1 else 0, id))
            w.execSQL(
                "UPDATE reading_history SET rereading=0,reset=?,decision_time=? WHERE book=?",
                arrayOf(if (done) 0 else 1, System.currentTimeMillis(), id),
            )
        }

        fun internal(w: SQLiteDatabase, id: Long, arrived: Boolean, moved: Boolean) {
            if (!moved && !arrived) return
            ensure(w, id)
            if (arrived) w.execSQL("UPDATE books SET finished=1 WHERE id=?", arrayOf(id))
            w.execSQL(
                """UPDATE reading_history SET internal_time=?,reset=0,
                rereading=CASE WHEN ?=1 THEN 0 ELSE (SELECT finished FROM books WHERE id=?) END WHERE book=?""",
                arrayOf(System.currentTimeMillis(), if (arrived) 1 else 0, id, id),
            )
        }

        /** Ignore older saves. A retained "complete" flag is not a new completion on every page. */
        fun accept(db: Db, id: Long, save: KoSave, modified: Long): Boolean =
            db.writableDatabase.transaction {
                val book = db.book(id) ?: return@transaction false
                ensure(this, id)
                rawQuery(
                        "SELECT ko_time,ko_fraction,ko_complete,internal_time,decision_time FROM reading_history WHERE book=?",
                        arrayOf(id.toString()),
                    )
                    .use { c ->
                        if (!c.moveToFirst() || modified <= 0 || modified < c.getLong(0))
                            return@transaction false
                        val old = if (c.isNull(1)) null else c.getDouble(1)
                        val wasComplete = c.getInt(2) == 1
                        val changed = save.fraction != old
                        if (!changed && wasComplete == save.complete && c.getLong(0) != 0L)
                            return@transaction false
                        val end = save.wholeEnd
                        val fresh = modified > c.getLong(4)
                        val finish =
                            fresh && ((save.complete && !wasComplete) || (end && old != 1.0))
                        if (finish) execSQL("UPDATE books SET finished=1 WHERE id=?", arrayOf(id))
                        val values =
                            ContentValues().apply {
                                put("ko_time", modified)
                                put("ko_fraction", save.fraction)
                                put("ko_complete", save.complete)
                                if (finish) put("reset", false)
                                if (fresh && modified >= c.getLong(3)) {
                                    if (changed) put("reset", false)
                                    if (finish || changed)
                                        put(
                                            "rereading",
                                            book.finished && !finish && !end && changed,
                                        )
                                }
                            }
                        update("reading_history", values, "book=?", arrayOf(id.toString()))
                        true
                    }
            }

        private fun fingerprint(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buf = ByteArray(65536)
                while (true) {
                    val count = input.read(buf)
                    if (count < 0) break
                    digest.update(buf, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        /** Only used for explicit removal, never during page rendering. */
        fun remember(db: Db, id: Long, file: File) {
            val key = fingerprint(file)
            db.writableDatabase.execSQL(
                """INSERT OR REPLACE INTO removed_history
               SELECT ?,b.finished,h.stars FROM books b LEFT JOIN reading_history h ON h.book=b.id
               WHERE b.id=? AND (b.finished=1 OR h.stars IS NOT NULL)""",
                arrayOf<Any>(key, id),
            )
        }

        fun restore(db: Db, id: Long, file: File) {
            val w = db.writableDatabase
            if (!w.rawQuery("SELECT 1 FROM removed_history LIMIT 1", null).use { it.moveToFirst() })
                return
            val key = fingerprint(file)
            w.transaction {
                rawQuery(
                        "SELECT finished,stars FROM removed_history WHERE fingerprint=?",
                        arrayOf(key),
                    )
                    .use {
                        if (!it.moveToFirst()) return@transaction
                        if (it.getInt(0) != 0) decide(this, id, true)
                        if (!it.isNull(1)) rate(db, id, it.getInt(1))
                        delete("removed_history", "fingerprint=?", arrayOf(key))
                    }
            }
        }
    }
}
