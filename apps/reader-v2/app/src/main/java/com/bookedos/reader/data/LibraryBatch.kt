// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.data

/** Apply changes by stable local ID. Undo restores only the values this transaction changed. */
internal class LibraryBatch(private val db: Db) {
    private val store = LibraryMetadata(db)

    private fun <T> transaction(action: () -> T): T {
        val w = db.writableDatabase
        w.beginTransactionNonExclusive()
        try {
            val result = action()
            w.setTransactionSuccessful()
            return result
        } finally {
            w.endTransaction()
        }
    }

    fun categorize(ids: Set<Long>, category: String): () -> Unit {
        require(category in Categories.names)
        val replacement = setOf(category)
        val before = transaction {
            ids.associateWith { id ->
                requireNotNull(db.book(id))
                val old = store.chosen(id)
                store.choose(id, replacement)
                old
            }
        }
        return {
            transaction {
                for ((id, previous) in before) {
                    if (store.chosen(id) == replacement) store.choose(id, previous)
                }
            }
        }
    }

    fun collect(ids: Set<Long>, collection: Long): () -> Unit {
        val added = transaction {
            require(db.collections().any { it.id == collection })
            ids.filter { id ->
                requireNotNull(db.book(id))
                (collection !in db.collectionsOf(id)).also {
                    if (it) db.setInCollection(collection, id, true)
                }
            }
        }
        return { transaction { added.forEach { db.setInCollection(collection, it, false) } } }
    }
}
