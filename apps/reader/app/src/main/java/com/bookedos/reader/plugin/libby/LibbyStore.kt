// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.reader.plugin.libby

import android.content.Context

/**
 * What the Libby plugin keeps, in its own settings file ("plugin_libby"), apart from the reader's. It holds the account's
 * identity, a pass to the account, so the file is left out of backups (res/xml/backup_rules.xml and
 * data_extraction_rules.xml) and never goes into Export settings.
 */
class LibbyStore(ctx: Context) {
    private val app = ctx.applicationContext
    private val p = app.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Shown as a tab on the shelf. Off until switched on in Settings. */
    var enabled: Boolean
        get() = p.getBoolean("enabled", false)
        set(v) = p.edit().putBoolean("enabled", v).apply()

    /** The linked device's identity (a JWT, sent as the bearer token), or "" when not linked. */
    var identity: String
        get() = p.getString("identity", "") ?: ""
        set(v) { synchronized(LOCK) { p.edit().putString("identity", v).remove("lost").apply(); LibbyKeepLinked.follow(app, v.isNotEmpty()) } }

    /**
     * [next] kept as the identity only while [was] is still the one kept: a renewal (the tab's worker renewing an identity
     * near its end, a lost chip renewed) must not write an account back over a link made meanwhile (Import from another
     * device, over a link). Returns whether it was kept.
     */
    fun swapIdentity(was: String, next: String): Boolean = synchronized(LOCK) {
        if (identity != was) return false
        p.edit().putString("identity", next).remove("lost").apply()
        if (was.isEmpty()) LibbyKeepLinked.follow(app, next.isNotEmpty())
        true
    }

    val linked: Boolean get() = identity.isNotEmpty()

    /**
     * The link has run out: an identity lasts about a week and is renewed while it is used; one past its end cannot be
     * renewed, and the reader has to be linked again.
     */
    val expired: Boolean get() {
        if (lost) return true
        val exp = LibbyApi.claims(identity)?.optLong("exp", 0L) ?: 0L
        return linked && exp > 0 && exp * 1000 < LibbyPlugin.now()      // the plugin's one clock, as the countdown's
    }

    /**
     * Libby no longer knows [which], the identity kept: a renewal came back naming another chip. The link is as good as
     * run out ([expired]), so every screen offers the two ways in again, and a card is signed in afresh; kept as linked,
     * Find your library signed in with the same broken identity and failed the same way (review 2, S13). Linking again
     * clears it.
     */
    fun lose(which: String) = synchronized(LOCK) { if (which.isNotEmpty() && identity == which) p.edit().putBoolean("lost", true).apply() }
    /** [lose] was said of the identity kept. */
    val lost: Boolean get() = linked && p.getBoolean("lost", false)

    /** Libby asked this reader to slow down ("whoa"): nothing is asked of it by itself until then. */
    var slowUntil: Long
        get() = p.getLong("slowUntil", 0L)
        set(v) = p.edit().putLong("slowUntil", v).apply()

    /** The last sync as Libby sent it: the tab shows it straight away, and offline. */
    var shelfJson: String
        get() = p.getString("shelf", "") ?: ""
        set(v) = p.edit().putString("shelf", v).putLong("shelfAt", System.currentTimeMillis()).apply()

    /**
     * [body] kept as the shelf only while the identity kept is still on [chip], the one it was asked with: checked and
     * written under the lock, so a link made in between (Import from another device) cannot get the old account's shelf
     * written after its own identity (review 2, S11). Returns whether it was kept.
     */
    fun putShelfIf(chip: String?, body: String): Boolean = synchronized(LOCK) {
        if (LibbyApi.shortChip(identity) != chip) return false
        shelfJson = body
        true
    }

    val shelfAt: Long get() = p.getLong("shelfAt", 0L)

    fun shelf(): Shelf = shelfJson.takeIf { it.isNotBlank() }?.let { try { LibbyJson.shelf(it) } catch (_: Exception) { null } } ?: Shelf.EMPTY

    /**
     * Where a search or a list looks, when there is more than one card: every card's library ([ALL], the default), or
     * one card's, by its id. A card no longer on the shelf reads as [ALL]. (It replaced "searchCard", which is not read.)
     */
    var searchIn: String
        get() = p.getString("searchIn", ALL) ?: ALL
        set(v) = p.edit().putString("searchIn", v).apply()

    /**
     * The next search's filters and order, as the filter panel shows them. The "openOnly" setting that kept searches to
     * books this reader could download is gone (2026-09-24): it is no longer read, and dropped when these are kept.
     */
    var filters: SearchFilters
        get() = SearchFilters(p.getBoolean("availableOnly", false), p.getString("sortBy", null)?.takeIf { it in SearchFilters.SORTS } ?: SearchFilters.RELEVANCE)
        set(v) = p.edit().remove("openOnly").putBoolean("availableOnly", v.availableOnly).putString("sortBy", v.sort).apply()

    /**
     * Libby's loans and holds brought up to date quietly by the shelf, as the app opens and whenever the shelf is in front
     * again once they are five minutes old (2026-09-24: "Same with Libby, have option to auto refresh on opening").
     * On unless switched off, as the shelf always did; off, the shelf shows what Libby last sent until Refresh on the Libby
     * screen, or the screen itself, asks again. Kept with the account's other choices, not forgotten when it is unlinked.
     */
    var refreshOnOpen: Boolean
        get() = p.getBoolean("refreshOnOpen", true)
        set(v) = p.edit().putBoolean("refreshOnOpen", v).apply()

    /**
     * When a loan was last opened from this reader in Libby's reader, by title id (0: never): the shelf's "Recently opened"
     * order takes Libby's loans in with the books (2026-09-24: one shelf for every book).
     */
    fun openedAt(titleId: String): Long = p.getLong("opened.$titleId", 0L)
    fun markOpened(titleId: String, at: Long = System.currentTimeMillis()) { if (titleId.isNotBlank()) p.edit().putLong("opened.$titleId", at).apply() }

    /**
     * How far a loan has been read in Libby's reader here, in percent, as its place last read there (-1: not known, never
     * read on this reader): the shelf's chip on its cover. Kept only when it changes.
     */
    fun readPercent(titleId: String): Int = p.getInt("read.$titleId", -1)
    fun setReadPercent(titleId: String, percent: Int) {
        val v = percent.coerceIn(0, 100)
        if (titleId.isNotBlank() && readPercent(titleId) != v) p.edit().putInt("read.$titleId", v).apply()
    }

    /**
     * Cards their library would not confirm the last time one was used (a borrow or a hold turned down with
     * "PatronCardFailedAuthentication"): Libraries says each needs signing in again, until it has been, or has gone.
     */
    val refused: Set<String> get() = p.getStringSet("refusedCards", emptySet())?.toSet() ?: emptySet()
    fun refuse(cardId: String) { if (cardId.isNotBlank()) p.edit().putStringSet("refusedCards", refused + cardId).apply() }
    /** [cardId] was just signed in again (or taken off the account): no longer said to need it. */
    fun confirmed(cardId: String) { if (cardId in refused) p.edit().putStringSet("refusedCards", refused - cardId).apply() }

    /**
     * A loan kept for reading offline (2026-10-02: "libby allows you to download books not needing a wifi
     * connection ... Add the option for it to be downloaded"). The copy itself is Libby's reader's own, inside the web
     * view's storage on this device, as Libby's app keeps a downloaded title, and it goes with the loan; what is kept here
     * is only the person's choice ([wanted]), whether Libby's reader said its copy was complete ([stored]), and the
     * reader's address the loan was last opened at ([url], with the pass of that opening, good until [expires]): the way
     * back into the reader without the network. Dropped with the loan ([dropOfflineExcept]) and when the switch goes off.
     */
    class Offline(val cardId: String, val wanted: Boolean, val stored: Boolean, val url: String, val expires: Long, val at: Long) {
        fun toJson(): String = org.json.JSONObject().put("card", cardId).put("wanted", wanted).put("stored", stored).put("url", url).put("expires", expires).put("at", at).toString()
        fun copy(cardId: String = this.cardId, wanted: Boolean = this.wanted, stored: Boolean = this.stored, url: String = this.url, expires: Long = this.expires, at: Long = this.at) =
            Offline(cardId, wanted, stored, url, expires, at)
        companion object {
            fun fromJson(s: String): Offline? = try {
                val o = org.json.JSONObject(s)
                Offline(o.optString("card"), o.optBoolean("wanted"), o.optBoolean("stored"), o.optString("url"), o.optLong("expires"), o.optLong("at"))
            } catch (_: Exception) { null }
        }
    }
    fun offline(titleId: String): Offline? = p.getString("offline.$titleId", null)?.let { Offline.fromJson(it) }
    fun setOffline(titleId: String, o: Offline?) {
        if (titleId.isBlank()) return
        if (o == null) p.edit().remove("offline.$titleId").apply() else p.edit().putString("offline.$titleId", o.toJson()).apply()
    }
    /** Every loan kept for offline, by title id. */
    fun offlineTitles(): Set<String> = p.all.keys.filter { it.startsWith("offline.") }.map { it.removePrefix("offline.") }.toSet()
    /**
     * The records of loans no longer on the shelf (returned, run out) go: the reader's copy goes with the loan. A loan
     * missing from a partial sync may still be there, so only a record whose card is [complete] (all its loans came, or
     * the card itself has gone) is dropped, as a due date is kept for the same reason (audit of 2026-10-09).
     */
    fun dropOfflineExcept(titleIds: Set<String>, complete: (cardId: String) -> Boolean = { true }) {
        for (t in offlineTitles() - titleIds) if (offline(t)?.cardId?.let(complete) != false) setOffline(t, null)
    }
    /** Some loan is kept for reading offline: the web engine's cache, which holds the reader's copies, stays. */
    fun anyOfflineWanted(): Boolean = offlineTitles().any { offline(it)?.wanted == true }

    /** A loan's own typography in the reading window (JSON, [com.bookedos.reader.data.Typography]); "" = the default. */
    fun typography(titleId: String): String = p.getString("typo.$titleId", "") ?: ""
    fun setTypography(titleId: String, json: String) { p.edit().putString("typo.$titleId", json).apply() }

    /** Forget the account on this reader (Libby keeps it; the phone is untouched), with the results searched for it. */
    fun unlink() {
        // under the lock: a renewal landing at the same moment (swapIdentity) must not write the account back (review R10)
        synchronized(LOCK) { p.edit().remove("identity").remove("lost").remove("shelf").remove("shelfAt").remove("searchCard").remove("searchIn").remove("refusedCards").apply(); LibbyKeepLinked.follow(app, linked = false) }
        LibbyPlugin.forget()
    }

    /** The account's shelf and what goes with it (where to search, the cards to sign in again), as they are now. */
    class Saved(val shelf: String, val shelfAt: Long, val searchIn: String, val refused: Set<String>)
    fun saved() = Saved(shelfJson, shelfAt, searchIn, refused)
    /** [s] put back as it was, its fetch time too: a shelf put back is not one fetched just now. */
    fun restore(s: Saved) {
        p.edit().putString("shelf", s.shelf).putLong("shelfAt", s.shelfAt).putString("searchIn", s.searchIn).putStringSet("refusedCards", s.refused).apply()
    }
    /**
     * The shelf and what goes with it forgotten, the link kept: another account's link has just taken this one's place
     * (Import from another device, a card signed in over a link that ran out), and nothing of the old account may show
     * under it (review R7). What the tab holds in memory ([LibbyPlugin.forget]) is the caller's to drop once the new link
     * is kept: an import that brings no cards puts the old one back as it was, its results and refused renewals too
     * (review 2, S10).
     */
    fun dropShelf() { p.edit().remove("shelf").remove("shelfAt").remove("searchIn").remove("refusedCards").apply() }

    companion object {
        const val FILE = "plugin_libby"
        /** One lock for every LibbyStore: they share the one settings file. */
        private val LOCK = Any()
        /** [searchIn]: every card's library. */
        const val ALL = "all"
    }
}
