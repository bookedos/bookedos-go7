// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.feeds.sync.accounts

import android.content.Context
import com.bookedos.feeds.core.sync.FeedbinClient
import com.bookedos.feeds.core.sync.Http
import com.bookedos.feeds.core.sync.MinifluxClient
import com.bookedos.feeds.core.sync.NewsBlurClient
import com.bookedos.feeds.core.sync.ReaderClient
import com.bookedos.feeds.core.sync.SyncClient
import com.bookedos.feeds.core.sync.Web
import com.bookedos.feeds.data.AccountStore
import com.bookedos.feeds.data.Db
import com.bookedos.feeds.sync.Accounts
import com.bookedos.feeds.sync.Background

/**
 * A sync service as Settings shows it, with the sign-in its API needs. What the person types is kept in the app's
 * private preferences "accounts" (credential-protected storage, keys "<kind>.<field>"), never logged. Saving a
 * complete sign-in makes the account's row in the database; signing out removes the row and everything in it.
 */
sealed class Service(
    /** the account row's kind */
    val kind: String,
    val title: String,
    /** one line under the title while signed out */
    val blurb: String,
    /** field key to label, in the order Settings shows them */
    val fields: List<Pair<String, String>>,
) {
    /** Whether the values are enough to sign in. */
    protected abstract fun complete(v: (String) -> String): Boolean

    /** The protocol client for these values and a saved session ("" when none). */
    abstract fun client(http: Http, v: (String) -> String, session: String): SyncClient

    /** The server the account lives on, for its row (the fixed one for hosted-only services). */
    open fun server(v: (String) -> String): String = Web.base(v("server"))

    fun value(ctx: Context, key: String): String = prefs(ctx).getString("$kind.$key", "")!!
    fun session(ctx: Context): String = value(ctx, SESSION)
    internal fun setSession(ctx: Context, s: String) { prefs(ctx).edit().putString("$kind.$SESSION", s).apply() }

    fun isSignedIn(ctx: Context): Boolean = complete { value(ctx, it) }

    /**
     * Keeps the typed values (a blank field keeps what was there), forgets any saved session, and when the sign-in is
     * complete makes the account (a new one, and the old one removed, when the server or user changed) and starts a
     * sync. The check of the password happens in that sync; a refusal shows as the account's error.
     */
    fun save(ctx: Context, values: Map<String, String>) {
        val e = prefs(ctx).edit()
        for ((k, v) in values) if (v.isNotBlank() && fields.any { it.first == k }) e.putString("$kind.$k", v.trim())
        e.remove("$kind.$SESSION").commit()
        if (!isSignedIn(ctx)) return
        val v: (String) -> String = { value(ctx, it) }
        AccountStore(Db.get(ctx).writableDatabase).ensureAccount(kind, title, server(v), v("user"), System.currentTimeMillis())
        Background.follow(ctx)
        Accounts.afterSave(ctx)
    }

    /** Forgets the sign-in and removes the account with its feeds, folders and articles. */
    fun signOut(ctx: Context) {
        val e = prefs(ctx).edit()
        (fields.map { it.first } + SESSION).forEach { e.remove("$kind.$it") }
        e.commit()
        val accounts = AccountStore(Db.get(ctx).writableDatabase)
        accounts.account(kind)?.let { accounts.deleteAccount(it.id) }
        Background.follow(ctx)
    }

    /** Feedbin (feedbin.com): the account's email and password. */
    object Feedbin : Service("feedbin", "Feedbin", "Sync with a Feedbin account", listOf("user" to "Email", "password" to "Password")) {
        override fun complete(v: (String) -> String) = v("user").isNotEmpty() && v("password").isNotEmpty()
        override fun server(v: (String) -> String) = FeedbinClient.DEFAULT_SERVER
        override fun client(http: Http, v: (String) -> String, session: String): SyncClient = FeedbinClient(http, v("user"), v("password"))
    }

    /** The Google Reader API: FreshRSS (its API password), Inoreader, BazQux, The Old Reader. */
    object GoogleReader : Service("greader", "Google Reader API", "FreshRSS, Inoreader, BazQux, The Old Reader",
        listOf("server" to "Server address", "user" to "Username or email", "password" to "Password (FreshRSS: API password)")) {
        override fun complete(v: (String) -> String) = v("server").isNotEmpty() && v("user").isNotEmpty() && v("password").isNotEmpty()
        override fun client(http: Http, v: (String) -> String, session: String): SyncClient = ReaderClient(http, v("server"), v("user"), v("password"), session)
    }

    /** Miniflux on the person's server: an API key, or the username and password. */
    object Miniflux : Service("miniflux", "Miniflux", "Sync with a Miniflux server",
        listOf("server" to "Server address", "token" to "API key", "user" to "Username (without an API key)", "password" to "Password (without an API key)")) {
        override fun complete(v: (String) -> String) = v("server").isNotEmpty() && (v("token").isNotEmpty() || (v("user").isNotEmpty() && v("password").isNotEmpty()))
        override fun client(http: Http, v: (String) -> String, session: String): SyncClient = MinifluxClient(http, v("server"), v("token"), v("user"), v("password"))
    }

    /** NewsBlur (newsblur.com): the username and password. */
    object NewsBlur : Service("newsblur", "NewsBlur", "Sync with a NewsBlur account", listOf("user" to "Username", "password" to "Password")) {
        override fun complete(v: (String) -> String) = v("user").isNotEmpty() && v("password").isNotEmpty()
        override fun server(v: (String) -> String) = NewsBlurClient.DEFAULT_SERVER
        override fun client(http: Http, v: (String) -> String, session: String): SyncClient = NewsBlurClient(http, v("user"), v("password"), session)
    }

    internal fun prefs(ctx: Context) = ctx.getSharedPreferences("accounts", Context.MODE_PRIVATE)

    companion object {
        private const val SESSION = "session"
    }
}
