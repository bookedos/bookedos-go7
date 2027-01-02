// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * The checks every feed passes on the device (Trust), as the rehearsals in docs/specs/UPDATES.md list them:
 * Stable, Beta, Stable; a wrong feed; a reset; an expired feed; an unset clock; key rotation after a lost release key
 * with an offline and a reset tablet; a feed signed by a retired key.
 */
class TrustTest {
    private val k = Kit.Keys()
    private val id = Kit.IDENTITY
    private val ch = Kit.CHANNEL
    private val p1 = Kit.patch(2026112001, "1.0.2", "one".toByteArray())
    private val p2 = Kit.patch(2026112101, "1.0.3", "two".toByteArray())

    private fun check(keys: ByteArray, feed: ByteArray, floors: Floors = Floors(), now: Long = Kit.NOW, expected: String? = null, v: Version = id, c: Channel = ch) =
        Trust.check(keys, feed, k.roots, v, c, floors, now, expected, baked = k.first)

    /** What the engine keeps after a check: the floors moved up. */
    private fun after(f: Floors, v: Verified) = Floors(maxOf(f.keys, v.keyDoc.serial), f.feeds + (v.scope to maxOf(f.feed(v.scope), v.feed.serial)))

    private fun refused(message: String, f: () -> Unit) = assertTrue(message, assertThrows(Untrusted::class.java) { f() }.message!!.contains(message))

    @Test
    fun stableThenBetaThenStable() {
        val stable5 = Kit.envelope(Kit.feed(Kit.STABLE, 5, listOf(p1)), k.rel1)
        val beta20 = Kit.envelope(Kit.feed(Kit.BETA, 20, listOf(p1, p2)), k.rel1)
        val stable6 = Kit.envelope(Kit.feed(Kit.STABLE, 6, listOf(p1)), k.rel1)
        var floors = Floors()
        floors = after(floors, check(k.first, stable5, floors, expected = Kit.STABLE))
        val beta = check(k.first, beta20, floors, expected = Kit.BETA)
        assertEquals(2026112101L, Selector.pick(id.installed(), beta.feed)?.build)
        floors = after(floors, beta)
        // back to Stable: its own floor (5), not Beta's (20)
        val back = check(k.first, stable6, floors, expected = Kit.STABLE)
        assertEquals(6, back.feed.serial)
        floors = after(floors, back)
        assertEquals(mapOf("go7/lineage/${Kit.STABLE}" to 6L, "go7/lineage/${Kit.BETA}" to 20L), floors.feeds)
        refused("older") { check(k.first, stable5, floors) }                    // the replay of Stable 5
    }

    @Test
    fun aWrongFeedVariantOrChannelIsRefused() {
        val beta = Kit.envelope(Kit.feed(Kit.BETA, 1, listOf(p1)), k.rel1)
        refused("not the one for this device") { check(k.first, beta, expected = Kit.STABLE) }                      // asked for Stable, got Beta
        refused("not the one for this device") { check(k.first, Kit.envelope(Kit.feed("go7-lineage-nightly", 1, listOf(p1)), k.rel1)) }
        // a correctly signed feed for the other Go 7 variant
        refused("another device") { check(k.first, Kit.envelope(Kit.feed(Kit.STABLE, 1, listOf(p1), variant = "google"), k.rel1)) }
        refused("another device") { check(k.first, Kit.envelope(Kit.feed(Kit.STABLE, 1, listOf(p1), deviceId = "palma"), k.rel1)) }
        refused("no update identity") { check(k.first, beta, v = id.copy(deviceId = null)) }
        refused("is not for this device") { check(k.first, beta, v = id.copy(channelFamily = "go7-google")) }
    }

    @Test
    fun aResetShowsAnyUnexpiredFeedButNeverABuildAtOrBelowItsOwn() {
        val old = Kit.envelope(Kit.feed(Kit.STABLE, 3, listOf(p1)), k.rel1)
        val now = Kit.envelope(Kit.feed(Kit.STABLE, 9, listOf(p1, p2)), k.rel1)
        val floors = after(Floors(), check(k.first, now))
        refused("older") { check(k.first, old, floors) }
        // the floors are in /data: a reset loses them and the old feed passes again, but offers nothing below the device
        val reset = check(k.first, old, Floors())
        val on = Version("1.0.3", 2026112101, Kit.BASE, "Go7", "go7", "lineage", "go7-lineage")
        assertNull(Selector.pick(on.installed(), reset.feed))
    }

    @Test
    fun expiryAndTheUnsetClock() {
        val expired = Kit.envelope(Kit.feed(Kit.STABLE, 4, listOf(p1), issued = "2026-09-01T00:00:00Z", expires = "2026-10-16T00:00:00Z"), k.rel1)
        refused("expired") { check(k.first, expired) }
        // a clock that reads before the installed build's own date is not set: only the expiry is skipped
        val unset = Instant.parse("1970-01-02T00:00:00Z").toEpochMilli()
        assertFalse(Trust.clockSet(unset, id.build))
        assertFalse(Trust.clockSet(Instant.parse("2026-11-18T00:00:00Z").toEpochMilli(), id.build))
        assertTrue(Trust.clockSet(Kit.NOW, id.build))
        assertEquals(4, check(k.first, expired, now = unset).feed.serial)
        // never the signature, never the serial
        refused("not signed") { check(k.first, Kit.envelope(Kit.feed(Kit.STABLE, 5, listOf(p1)), Kit.pair()), now = unset) }
        refused("older") { check(k.first, expired, Floors(feeds = mapOf("go7/lineage/${Kit.STABLE}" to 5L)), now = unset) }
        // a key list that says it expires is held to it too
        val keysExpired = Kit.envelope(Kit.keyDoc(2, listOf("release-1" to k.rel1), expires = "2026-11-01T00:00:00Z"), k.root)
        val feed = Kit.envelope(Kit.feed(Kit.STABLE, 1, listOf(p1)), k.rel1)
        assertEquals(1L, check(keysExpired, feed).keyDoc.serial)                     // the expired list is passed over for the baked one
        assertEquals(2L, check(keysExpired, feed, now = unset).keyDoc.serial)
    }

    @Test
    fun onlyTheRootSignsKeyListsAndOnlyActiveReleaseKeysSignFeeds() {
        val feed = Kit.envelope(Kit.feed(Kit.STABLE, 1, listOf(p1)), k.rel1)
        // a key list signed by a release key: refused; the baked one is used
        val forged = Kit.envelope(Kit.keyDoc(9, listOf("release-1" to k.rel1, "evil" to Kit.pair())), k.rel1)
        assertEquals(1L, check(forged, feed).keyDoc.serial)
        refused("not signed") { Trust.check(forged, feed, k.roots, id, ch, Floors(), Kit.NOW) }
        // a feed signed by the root: not a release key
        refused("not signed") { check(k.first, Kit.envelope(Kit.feed(Kit.STABLE, 1, listOf(p1)), k.root)) }
        // the key list's own floor
        val second = Kit.envelope(Kit.keyDoc(2, listOf("release-1" to k.rel1)), k.root)
        val floors = after(Floors(), check(second, feed))
        assertEquals(2, floors.keys)
        refused("key list is older") { Trust.check(k.first, feed, k.roots, id, ch, floors, Kit.NOW) }
    }

    @Test
    fun lostReleaseKeyRotationWithAnOfflineAndAResetTablet() {
        // release-1 signed the live feeds; then its private key is lost (never used again below)
        val stableOld = Kit.envelope(Kit.feed(Kit.STABLE, 7, listOf(p1)), k.rel1)
        val betaOld = Kit.envelope(Kit.feed(Kit.BETA, 3, listOf(p1)), k.rel1)
        var offline = Floors()
        offline = after(offline, check(k.first, stableOld, offline))
        offline = after(offline, check(k.first, betaOld, offline))

        fun readable(keys: ByteArray, stable: ByteArray, beta: ByteArray) {
            for (floors in listOf(offline, Floors())) {                               // the offline tablet comes back; a reset one
                check(keys, stable, floors, expected = Kit.STABLE); check(keys, beta, floors, expected = Kit.BETA)
            }
        }
        // step 1: root signs a list with release-1 and release-2 active; the feeds are unchanged
        val keys2 = Kit.envelope(Kit.keyDoc(2, listOf("release-1" to k.rel1, "release-2" to k.rel2)), k.root)
        readable(keys2, stableOld, betaOld)
        // step 2: every feed re-signed with release-2
        val stableNew = Kit.envelope(Kit.feed(Kit.STABLE, 8, listOf(p1)), k.rel2)
        val betaNew = Kit.envelope(Kit.feed(Kit.BETA, 4, listOf(p1)), k.rel2)
        readable(keys2, stableNew, betaNew)
        readable(keys2, stableNew, betaOld)                                            // stopped half way through step 2
        // step 3: root retires release-1
        val keys3 = Kit.envelope(Kit.keyDoc(3, listOf("release-2" to k.rel2), retired = listOf(k.rel1)), k.root)
        readable(keys3, stableNew, betaNew)
        // a feed signed by the retired key is refused, by the offline tablet and the reset one
        for (floors in listOf(offline, Floors())) refused("not signed") { check(keys3, stableOld, floors) }
        refused("not signed") { check(keys3, Kit.envelope(Kit.feed(Kit.STABLE, 99, listOf(p1, p2)), k.rel1)) }
        // the baked first list (release-1 active) is older than the fetched one and is passed over
        assertEquals(3L, check(keys3, stableNew).keyDoc.serial)
    }

    @Test
    fun aNearLimitFeedWhoseReleaseCarriesMostOfTheNotes() {
        val notes = "- A line of notes for the near-limit test.\n".repeat(15_000)               // 660 KB of text
        val feed = Kit.envelope(Kit.feed(Kit.STABLE, 1, listOf(p1 + ("notes" to notes))), k.rel1)
        assertTrue("${feed.size}", feed.size in (800 shl 10)..(1 shl 20))
        val v = check(k.first, feed)
        val r = Selector.pick(id.installed(), v.feed)!!
        val preview = Offer.preview(r.notes)
        assertTrue(preview.text.toByteArray().size <= Offer.PREVIEW_BYTES)
        assertTrue(preview.cut)
        assertEquals("releases/2026112001/notes.md", r.notesPath)
        assertEquals("é".repeat(10), Offer.preview("é".repeat(10)).text)
        assertTrue(Offer.preview("é".repeat(5000)).text.all { it == 'é' })                 // never half a character
    }
}
