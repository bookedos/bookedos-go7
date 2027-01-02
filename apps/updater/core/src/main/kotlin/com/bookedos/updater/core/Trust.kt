// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater.core

import java.security.PublicKey
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Base64

/** One release key named in a key list: [id] such as release-1, its fingerprint and the key. */
data class ReleaseKey(val id: String, val fingerprint: String, val key: PublicKey)

/**
 * The key list (https://ota.bookedos.dev/v2/keys.json), signed by a root key: which release keys may sign feeds now,
 * and which are retired. Two roles (docs/specs/UPDATES.md, "Keys"): the offline root key signs only this list; release
 * keys sign feeds. The image bakes the root public key and a first list; a device fetches the list before every feed
 * check and keeps its serial floor as root, so a reset tablet still recovers from a lost release key by fetching.
 *
 * {"schema":1, "kind":"keys", "serial":N, "issued":"<UTC>", "expires":"<UTC>" (optional),
 *  "release_keys":[{"id":"release-1", "key":"<base64 SubjectPublicKeyInfo DER>"}], "retired":["<fingerprint>"]}
 */
data class KeyDoc(val serial: Long, val issued: String, val expires: String?, val active: List<ReleaseKey>, val retired: Set<String>) {
    /** The keys a feed may be signed by. */
    fun feedVerifier(): Verifier = Verifier(active.map { it.key })

    companion object {
        const val SCHEMA = 1L
        private val ID = Regex("[a-z0-9][a-z0-9._-]{0,39}")

        fun parse(bytes: ByteArray): KeyDoc {
            val f = Fields.of(Json.parse(String(bytes, Charsets.UTF_8)), "key list")
            if (f.long("schema") != SCHEMA) throw JsonException("key list: schema ${f.long("schema")} is not understood")
            if (f.string("kind") != "keys") throw JsonException("key list: kind must be keys")
            val serial = f.long("serial")
            if (serial < 1) throw JsonException("key list: serial must be 1 or more")
            val issued = Feed.time(f, "issued", "key list")
            val expires = if (f.has("expires")) Feed.time(f, "expires", "key list") else null
            val retired = f.listOr("retired").map { (it as? String)?.takeIf { s -> Bytes.isSha256Hex(s) } ?: throw JsonException("key list: a retired entry is not a fingerprint") }.toSet()
            val keys = f.list("release_keys").mapIndexed { n, v ->
                val k = Fields.of(v, "release key $n")
                val id = k.string("id")
                if (!ID.matches(id)) throw JsonException("release key $n: bad id")
                val der = try { Base64.getDecoder().decode(k.string("key")) } catch (_: IllegalArgumentException) { throw JsonException("release key $n: key is not base64") }
                val pk = try { Verifier.publicKey(der) } catch (_: Exception) { throw JsonException("release key $n: not an EC public key") }
                val fp = Verifier.fingerprint(pk)
                // a fingerprint written beside the key, when there is one, must be the key's own
                k.stringOrNull("fingerprint")?.let { if (it != fp) throw JsonException("release key $n: fingerprint does not match the key") }
                ReleaseKey(id, fp, pk)
            }
            if (keys.map { it.fingerprint }.toSet().size != keys.size || keys.map { it.id }.toSet().size != keys.size) throw JsonException("key list: a key is listed twice")
            if (keys.any { it.fingerprint in retired }) throw JsonException("key list: a key is both active and retired")
            if (keys.isEmpty()) throw JsonException("key list: no active release key")
            return KeyDoc(serial, issued, expires, keys, retired)
        }
    }
}

/** The serial floors the engine keeps as root: the key list's, and each feed's, scoped by device, variant and feed. */
data class Floors(val keys: Long = 0, val feeds: Map<String, Long> = emptyMap()) {
    fun feed(scope: String): Long = feeds[scope] ?: 0

    fun map(): Map<String, Any?> = linkedMapOf("keys" to keys, "feeds" to LinkedHashMap(feeds))

    companion object {
        /** go7/lineage/go7-lineage-stable; a development override's floors are kept apart under dev/. */
        fun scope(v: Version, feed: String, dev: Boolean): String = (if (dev) "dev/" else "") + "${v.deviceId}/${v.variant}/$feed"

        @Suppress("UNCHECKED_CAST")
        fun of(m: Map<String, Any?>?): Floors {
            if (m == null) return Floors()
            val feeds = (m["feeds"] as? Map<String, Any?>)?.mapNotNull { (k, v) -> (v as? Long)?.let { k to it } }?.toMap() ?: emptyMap()
            return Floors(m["keys"] as? Long ?: 0, feeds)
        }
    }
}

/** A check that failed; the message is for the person holding the device. */
class Untrusted(message: String) : Exception(message)

/** A key list and a feed that passed every check, with the bytes they came in and who signed the feed. */
class Verified(val keyDoc: KeyDoc, val keysBytes: ByteArray, val feed: Feed, val feedBytes: ByteArray, val signer: String, val scope: String)

/**
 * The checks the app and the root engine both make, in this order, before a feed is believed:
 *  1. the key list's envelope is signed by a root key; its serial is at least the floor; unexpired (when it says);
 *     the newest valid list wins (the one fetched, or the one baked into the image);
 *  2. the feed's envelope is signed by an active release key of that list (never a retired one);
 *  3. the feed is for this device_id and variant, and is one of the channel's feeds (the one asked for, when given);
 *  4. its serial is at least this feed's floor;
 *  5. it has not expired. An unset clock (before the installed build's own date) skips only this step, never the
 *     signature or the serial: after a reset a device can be shown any unexpired feed, never one offering a build at
 *     or below its own (Selector never goes down).
 */
object Trust {
    /** No clock that reads before this is set. */
    private val CLOCK_FLOOR_MS = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()

    /** True when the clock reads at least the installed build's date (builds are YYYYMMDDnn) and 2026-01-01. */
    fun clockSet(nowMs: Long, installedBuild: Long): Boolean {
        val s = installedBuild.toString()
        val built = try {
            if (s.length == 10) LocalDate.of(s.substring(0, 4).toInt(), s.substring(4, 6).toInt(), s.substring(6, 8).toInt()).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli() else 0
        } catch (_: Exception) { 0 }
        return nowMs >= maxOf(CLOCK_FLOOR_MS, built)
    }

    private fun envelope(bytes: ByteArray, what: String): Envelope = try { Envelope.parse(bytes) } catch (_: JsonException) { throw Untrusted("The $what cannot be read") }

    /** One key list, checked against the root keys and the floor. */
    fun keyDoc(bytes: ByteArray, roots: Verifier, floor: Long, nowMs: Long, clockSet: Boolean): KeyDoc {
        val e = envelope(bytes, "key list")
        try { roots.open(e) } catch (_: SecurityException) { throw Untrusted("The key list is not signed by a key this device trusts") }
        val doc = try { KeyDoc.parse(e.signed) } catch (_: JsonException) { throw Untrusted("The key list cannot be read") }
        if (doc.serial < floor) throw Untrusted("The key list is older than the last one this device accepted")
        if (clockSet && doc.expires != null && nowMs >= Instant.parse(doc.expires).toEpochMilli()) throw Untrusted("The key list has expired")
        return doc
    }

    /**
     * The full check. [keysBytes] is the key list as fetched (or handed over), [baked] the image's own first list.
     * [expectedFeed]: the feed the app asked for (the engine passes null and accepts any of the channel's feeds).
     */
    fun check(
        keysBytes: ByteArray, feedBytes: ByteArray, roots: List<PublicKey>, identity: Version, channel: Channel,
        floors: Floors, nowMs: Long, expectedFeed: String? = null, baked: ByteArray? = null,
    ): Verified {
        if (!identity.v2) throw Untrusted("This device's version file has no update identity")
        if (!channel.fits(identity)) throw Untrusted("The update address is not for this device")
        if (roots.isEmpty()) throw Untrusted("No update key is on this device")
        val rootVerifier = Verifier(roots)
        val clock = clockSet(nowMs, identity.build)
        // the newest valid key list: the fetched one, or the image's own when that is newer
        var problem: Untrusted? = null
        var best: Pair<KeyDoc, ByteArray>? = null
        for (b in listOfNotNull(keysBytes, baked)) {
            try {
                val d = keyDoc(b, rootVerifier, floors.keys, nowMs, clock)
                if (best == null || d.serial > best.first.serial) best = d to b
            } catch (u: Untrusted) { if (problem == null) problem = u }
        }
        val (doc, docBytes) = best ?: throw problem!!

        val e = envelope(feedBytes, "update list")
        val signer = try { doc.feedVerifier().open(e) } catch (_: SecurityException) { throw Untrusted("The update list is not signed by a key this device trusts") }
        val feed = try { Feed.parse(e.signed) } catch (_: JsonException) { throw Untrusted("The update list cannot be read") }
        if (feed.deviceId != identity.deviceId || feed.variant != identity.variant) throw Untrusted("The update list is for another device")
        if (feed.feed !in channel.feeds || (expectedFeed != null && feed.feed != expectedFeed)) throw Untrusted("The update list is not the one for this device")
        val scope = Floors.scope(identity, feed.feed, channel.dev)
        if (feed.serial < floors.feed(scope)) throw Untrusted("The update list is older than the last one this device accepted")
        if (clock && nowMs >= feed.expiresMs) throw Untrusted("The update list has expired")
        return Verified(doc, docBytes, feed, feedBytes, signer, scope)
    }
}
