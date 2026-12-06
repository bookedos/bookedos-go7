// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater.core

import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress

/** The app's side against a small local server holding the release tool's fixture site. */
class FetchTest {
    private fun res(name: String): ByteArray = ReleaseFixtureTest.res(name)

    private val work = T.tempDir("fetch")
    private val ranges = ArrayList<String?>()
    private var cutAfter = -1
    private var cutAlways = -1
    private val override = HashMap<String, ByteArray>()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { x ->
            val path = x.requestURI.path.removePrefix("/")
            val body = override[path] ?: try { res(path) } catch (_: Exception) { null }
            val range = x.requestHeaders.getFirst("Range")
            synchronized(ranges) { ranges.add(range) }
            if (body == null) { x.sendResponseHeaders(404, -1); x.close(); return@createContext }
            val from = range?.removePrefix("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
            var part = body.copyOfRange(from, body.size)
            if (cutAfter >= 0) { part = part.copyOf(minOf(cutAfter, part.size)); cutAfter = -1 }
            if (cutAlways >= 0) part = part.copyOf(minOf(cutAlways, part.size))
            if (range != null) x.responseHeaders.add("Content-Range", "bytes $from-${body.size - 1}/${body.size}")
            x.sendResponseHeaders(if (range != null) 206 else 200, part.size.toLong())
            x.responseBody.use { it.write(part) }
        }
        start()
    }
    private val url = "http://127.0.0.1:${server.address.port}"
    private val channel = Channel("$url/v2", listOf(Kit.STABLE, Kit.BETA), Kit.STABLE, dev = true)
    private val version = ReleaseFixtureTest.version
    private val roots = ReleaseFixtureTest.roots
    private fun check() = UpdateCheck(channel, roots, nowMs = { Kit.NOW })

    @After
    fun stop() = server.stop(0)

    @Test
    fun checksPicksAndDownloads() {
        val found = check().run(version, false, Kit.STABLE, Floors())
        assertArrayEquals(res("v2/keys.json"), found.keysBytes); assertArrayEquals(res("v2/go7/lineage/go7-lineage-stable.json"), found.feedBytes)
        val r = found.offer!!
        assertEquals("1.0.2", r.name)
        assertEquals("$url/v2/go7/lineage/releases/2026112001/go7-bookedos-1.0.2-patch.zip", check().payloadUrl(version, r))
        val dst = File(work, "bundle.zip")
        var last = 0L
        Fetch.file(check().payloadUrl(version, r), dst, r.size, r.sha256, { last = it })
        assertArrayEquals(ReleaseFixtureTest.bundle, dst.readBytes()); assertEquals(r.size, last)
        assertFalse(File(dst.path + ".part").exists())
        val n = ranges.size
        Fetch.file(check().payloadUrl(version, r), dst, r.size, r.sha256)                       // already there and right: no request
        assertEquals(n, ranges.size)
        assertNull(check().run(version.copy(build = 2026112001), false, Kit.STABLE, Floors()).offer)
        assertTrue(assertThrows(Fetch.Failed::class.java) { check().run(version, false, Kit.STABLE, Floors(feeds = mapOf("dev/go7/lineage/${Kit.STABLE}" to 9L))) }.message!!.contains("older"))
        // the reply the USB handoff gives for it
        val reply = Offer.reply(channel, version, found.feed, r)
        assertEquals("v2/go7/lineage/releases/2026112001/go7-bookedos-1.0.2-patch.zip", reply["payload_path"])
        assertEquals("v2/go7/lineage/releases/2026112001/notes.md", reply["notes_path"])
        assertEquals("v2/keys.json", reply["keys_path"]); assertEquals(1L, reply["chunks"])
    }

    @Test
    fun aDownloadGoesOnFromWhereItStopped() {
        val bundle = ReleaseFixtureTest.bundle
        val sha = Bytes.sha256Hex(bundle)
        val dst = File(work, "resume.zip")
        val path = "$url/v2/go7/lineage/releases/2026112001/go7-bookedos-1.0.2-patch.zip"
        cutAfter = 200
        assertThrows(Fetch.Failed::class.java) { Fetch.file(path, dst, bundle.size.toLong(), sha) }
        assertEquals(200L, File(dst.path + ".part").length()); assertFalse(dst.exists())
        Fetch.file(path, dst, bundle.size.toLong(), sha)
        assertEquals("bytes=200-", ranges.last())
        assertArrayEquals(bundle, dst.readBytes())
    }

    @Test
    fun aDroppedConnectionIsOpenedAgainWithoutATap() {
        val bundle = ReleaseFixtureTest.bundle
        val dst = File(work, "kept.zip")
        val path = "$url/v2/go7/lineage/releases/2026112001/go7-bookedos-1.0.2-patch.zip"
        cutAfter = 200
        val waits = ArrayList<Long>()
        Fetch.fileKeptGoing(path, dst, bundle.size.toLong(), Bytes.sha256Hex(bundle), pause = { waits.add(it) })
        assertEquals("bytes=200-", ranges.last()); assertEquals(1, waits.size)
        assertArrayEquals(bundle, dst.readBytes())
        // a server that never sends anything new is given up on, with the same words as before
        val none = File(work, "none.zip"); waits.clear()
        val e = assertThrows(Fetch.Failed::class.java) { Fetch.fileKeptGoing(path, none, bundle.size + 5L, "0".repeat(64), tries = 3, pause = { waits.add(it) }) }
        assertTrue(e.message!!.startsWith("The download stopped")); assertEquals(3, waits.size)
    }

    @Test
    fun aServerThatKeepsStartingOverIsGivenUpOn() {
        // every answer is the whole file again, cut at the same place: the part file never passes its furthest point
        val bundle = ReleaseFixtureTest.bundle
        val dst = File(work, "loop.zip")
        val path = "$url/v2/go7/lineage/releases/2026112001/go7-bookedos-1.0.2-patch.zip"
        File(dst.path + ".part").writeBytes(ByteArray(bundle.size + 1))        // too long: dropped, so each try starts at 0
        var waits = 0
        cutAlways = 300
        try {
            assertThrows(Fetch.Failed::class.java) { Fetch.fileKeptGoing(path, dst, bundle.size.toLong(), Bytes.sha256Hex(bundle), tries = 4,
                pause = { waits++; File(dst.path + ".part").writeBytes(ByteArray(bundle.size + 1)) }) }
        } finally { cutAlways = -1 }
        assertEquals(4, waits)
    }

    @Test
    fun refusesWhatDoesNotMatch() {
        val bundle = ReleaseFixtureTest.bundle
        val dst = File(work, "wrong.zip")
        val path = "$url/v2/go7/lineage/releases/2026112001/go7-bookedos-1.0.2-patch.zip"
        assertTrue(assertThrows(Fetch.Failed::class.java) { Fetch.file(path, dst, bundle.size.toLong(), "0".repeat(64)) }.message!!.contains("does not match"))
        assertFalse(dst.exists()); assertFalse(File(dst.path + ".part").exists())
        assertThrows(Fetch.Failed::class.java) { Fetch.file(path, dst, bundle.size - 10L, Bytes.sha256Hex(bundle)) }
        assertThrows(Fetch.Failed::class.java) { Fetch.bytes("$url/nothing.json", 1000) }
        assertThrows(Fetch.Failed::class.java) { Fetch.bytes("$url/v2/keys.json", 10) }
        assertTrue(assertThrows(Fetch.Failed::class.java) { UpdateCheck(channel, listOf(Kit.pair().public), nowMs = { Kit.NOW }).run(version, false, Kit.STABLE, Floors()) }.message!!.contains("not signed"))
        assertThrows(Fetch.Failed::class.java) { UpdateCheck(channel, emptyList()).run(version, false, Kit.STABLE, Floors()) }
        assertThrows(Fetch.Failed::class.java) { check().run(version.copy(variant = null), false, Kit.STABLE, Floors()) }
        assertThrows(Fetch.Failed::class.java) { check().run(version, false, "go7-lineage-nightly", Floors()) }
        // the Beta feed is not on this server: a missing feed is a failed check, never an empty one
        assertThrows(Fetch.Failed::class.java) { check().run(version, false, Kit.BETA, Floors()) }
        // a feed for the other variant, correctly signed, put where this device's feed is: refused by the app
        val k = Kit.Keys()
        override["v2/keys.json"] = k.first
        override["v2/go7/lineage/go7-lineage-stable.json"] = Kit.envelope(Kit.feed(Kit.STABLE, 3, listOf(Kit.patch(2026112001, "1.0.2", bundle)), variant = "google"), k.rel1)
        assertTrue(assertThrows(Fetch.Failed::class.java) { UpdateCheck(channel, k.roots, nowMs = { Kit.NOW }).run(version, false, Kit.STABLE, Floors()) }.message!!.contains("another device"))
    }

    @Test
    fun onlyHttpsOrThisDevice() {
        assertTrue(Fetch.allowed("https://ota.bookedos.dev/v2/keys.json"))
        assertTrue(Fetch.allowed("http://127.0.0.1:8765/v2/keys.json")); assertTrue(Fetch.allowed("http://localhost:8765/v2/keys.json"))
        assertFalse(Fetch.allowed("http://ota.bookedos.dev/v2/keys.json")); assertFalse(Fetch.allowed("http://127.0.0.1.example.com/x"))
        assertFalse(Fetch.allowed("ftp://127.0.0.1/x")); assertFalse(Fetch.allowed("file:///system/etc/hosts")); assertFalse(Fetch.allowed("not a url"))
        assertThrows(Fetch.Failed::class.java) { Fetch.bytes("http://example.com/x", 10) }
    }
}
