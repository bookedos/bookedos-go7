// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The root engine end to end on a folder that stands for the device: the release tool's own signed fixture goes in,
 * the real boot guard script is armed and run as the "restarts", and the tree is compared file by file.
 */
class EngineTest {
    private val script = File(System.getProperty("updater.dir"), "system/bookedos-bootguard.sh")
    private val work = T.tempDir("engine")
    private val roots = ReleaseFixtureTest.roots
    private val channel = ReleaseFixtureTest.channel
    private val identity = ReleaseFixtureTest.version
    private val build = ReleaseFixtureTest.BUILD

    private inner class Device(name: String, version: Version = identity) {
        val root = File(work, "$name-root")
        val state = File(work, "$name-engine")
        val guardDir = File(work, "$name-metadata")
        val rebooted = File(work, "$name-rebooted")
        val downloads = File(work, "$name-app").apply { mkdirs() }
        val keys = File(downloads, "keys.json").apply { writeBytes(ReleaseFixtureTest.keys) }
        val feed = File(downloads, "feed.json").apply { writeBytes(ReleaseFixtureTest.feed) }
        val bundle = File(downloads, "bundle.zip").apply { writeBytes(ReleaseFixtureTest.bundle) }
        val env = mapOf(
            "BOOTGUARD_DIR" to guardDir.path, "BOOTGUARD_ROOT" to root.path, "BOOTGUARD_REBOOT" to "touch ${rebooted.path}",
            "BOOTGUARD_REMOUNT_RW" to "true", "BOOTGUARD_REMOUNT_RO" to "true",
        )
        val guard = ScriptGuard(listOf("sh", script.path), env)
        var writable = 0

        init {
            T.write(root, "/system/bin/sample-tool", "old")
            T.write(root, "/system/app/Retired/Retired.apk", "retired")
            T.write(root, Version.PATH, Kit.versionText(version))
            File(root, "vendor").mkdirs()
        }

        fun engine(fs: FsOps = DirFsOps(root, confine = "/system"), r: List<java.security.PublicKey> = roots, ch: Channel? = channel, free: Long = Long.MAX_VALUE, now: Long = Kit.NOW) =
            Engine(fs, state, guard, r, ch, { "2026-11-21T12:00:00Z" }, { rw -> writable += if (rw) 1 else -1 }, { free }, nowMs = { now })

        /** What init does at every start: the guard's check. */
        fun start() {
            val pb = ProcessBuilder("sh", script.path, "check").redirectErrorStream(true)
            pb.environment().putAll(env)
            val p = pb.start(); p.inputStream.readBytes(); p.waitFor()
        }

        fun install(e: Engine = engine()) = e.install(keys, feed, bundle)
        fun clean(): Boolean = guard.pending() == null && PatchApplier(DirFsOps(root)).state() == PatchApplier.State.NONE && !File(state, "pending.json").exists() && !File(state, "work").exists()
    }

    @Test
    fun installsRestartsAndConfirms() {
        val d = Device("good")
        val e = d.engine()
        assertEquals("idle", e.status()["state"])
        d.install(e)
        assertEquals("sample\n", T.read(d.root, "/system/bin/sample-tool").substringAfter("echo "))
        assertFalse(File(d.root, "system/app/Retired/Retired.apk").exists())
        assertEquals(0, d.writable)                                                // /system was put back as it was
        var s = e.status("r1")
        assertEquals("restart", s["state"]); assertEquals("r1", s["handled"])
        assertEquals("1.0.1", (s["installed"] as Map<*, *>)["name"])                // still running the old version
        assertEquals("1.0.2", (s["pending"] as Map<*, *>)["name"])
        assertEquals(mapOf("keys" to 1L, "feeds" to mapOf("go7/lineage/go7-lineage-stable" to 2L)), s["floors"])
        assertEquals(Guard.Pending("patch", build, 0), d.guard.pending())
        assertThrows(Refused::class.java) { d.install(e) }                          // one at a time

        d.start()
        s = d.engine().status()
        assertEquals("confirming", s["state"]); assertEquals("1.0.2", (s["installed"] as Map<*, *>)["name"])
        val boot = d.engine().boot({ true })
        assertEquals(Engine.After.NOTHING, boot.after); assertEquals(listOf("com.bookedos.sample"), boot.compile)
        assertTrue(d.clean()); assertFalse(d.rebooted.exists()); assertEquals(0, d.writable)
        assertFalse(File(d.root, "system/.bookedos").exists())
        s = d.engine().status()
        assertEquals("idle", s["state"]); assertNull(s["pending"]); assertNull(s["rolled_back"])
        assertEquals(build, (s["installed"] as Map<*, *>)["build"])
        val h = (s["history"] as List<*>).single() as Map<*, *>
        assertEquals("installed", h["result"]); assertEquals("1.0.2", h["name"]); assertEquals("1.0.1", h["from_name"])
        // the identity after the restart: only name and build moved
        assertEquals(identity.copy(name = "1.0.2", build = build), d.engine().version())
        assertTrue((h["notes"] as String).startsWith("Test release."))
        // the text the app reads parses back
        assertEquals(s, Json.parse(Json.write(s)))
        // later starts change nothing, and the same release is not offered again
        d.start(); assertEquals(Engine.After.NOTHING, d.engine().boot({ throw AssertionError("not asked") }).after)
        assertEquals("This device is up to date", assertThrows(Refused::class.java) { d.install() }.message)
    }

    @Test
    fun aStartThatIsNotWellIsUndoneOnTheNextOne() {
        val d = Device("unwell")
        val before = T.tree(d.root)
        d.install()
        d.start()
        assertEquals(Engine.After.RESTART, d.engine().boot({ false }).after)
        assertFalse(d.rebooted.exists())
        d.start()                                                                  // the guard undoes it and restarts
        assertTrue(d.rebooted.exists()); assertEquals(before, T.tree(d.root))
        d.start()
        assertEquals(Engine.After.NOTHING, d.engine().boot({ throw AssertionError("not asked") }).after)
        assertTrue(d.clean())
        val s = d.engine().status()
        assertEquals("idle", s["state"]); assertEquals("1.0.1", (s["installed"] as Map<*, *>)["name"])
        val r = s["rolled_back"] as Map<*, *>
        assertEquals(build, r["build"]); assertEquals("health", r["reason"]); assertEquals("1.0.2", r["name"])
        assertEquals("undone", ((s["history"] as List<*>).single() as Map<*, *>)["result"])
        d.engine().acknowledge()
        assertNull(d.engine().status()["rolled_back"])
        // and it can be installed again
        d.install(); assertEquals("restart", d.engine().status()["state"])
    }

    @Test
    fun leftUnconfirmedItIsUndoneOnTheThirdStart() {
        val d = Device("held")
        val before = T.tree(d.root)
        d.install()
        for (n in 1..2) {
            d.start()
            assertEquals(Engine.After.NOTHING, d.engine().boot({ throw AssertionError("not asked while held") }, hold = true).after)
            assertEquals(n, d.guard.pending()!!.starts); assertFalse(d.rebooted.exists())
        }
        d.start()
        assertTrue(d.rebooted.exists()); assertEquals(before, T.tree(d.root))
        d.engine().boot({ true }, hold = true)
        val h = d.engine().history().single()
        assertEquals("undone", h["result"]); assertEquals("starts", h["reason"])
        assertTrue(d.clean())
    }

    /** The power goes at every single change of the install. After the next start the device is whole: old or new. */
    @Test
    fun aPowerCutAnywhereLeavesTheOldOrTheNewSystem() {
        var finished = false
        var cut = 0
        val seen = HashSet<String>()
        while (!finished) {
            cut++
            for (after in listOf(false, true)) {
                val d = Device("cut-$cut-$after")
                val before = T.tree(d.root)
                try {
                    d.install(d.engine(CrashingFs(DirFsOps(d.root, confine = "/system"), cut, after)))
                    finished = true
                } catch (_: PowerCut) {} catch (_: Refused) {}
                d.start()
                val boot = d.engine().boot({ true })
                if (boot.after == Engine.After.RESTART) { d.start(); d.engine().boot({ true }) }
                val now = T.tree(d.root)
                val result = d.engine().history().lastOrNull()?.get("result") as String?
                if (now == before) {
                    assertTrue("cut $cut after=$after: $result", result == null || result == "interrupted")
                } else {
                    assertEquals("cut $cut after=$after", "installed", result)
                    assertEquals("1.0.2", d.engine().version()!!.name)
                    assertFalse(File(d.root, "system/app/Retired/Retired.apk").exists())
                    assertFalse(now.keys.any { it.contains(".bookedos") })
                }
                assertTrue("cut $cut after=$after left something behind", d.clean())
                seen.add(result ?: "nothing")
                if (finished) break
            }
            assertTrue("the install never finishes", cut < 400)
        }
        assertTrue("only $seen was seen over $cut cuts", seen.containsAll(listOf("nothing", "interrupted", "installed")))
    }

    @Test
    fun refusesWhatItCannotTrust() {
        fun refused(name: String, change: (Device) -> Engine): String {
            val d = Device(name)
            val e = change(d)
            val before = T.tree(d.root)
            val message = assertThrows(Refused::class.java) { d.install(e) }.message!!
            assertEquals(name, before, T.tree(d.root))
            assertTrue(name, d.clean()); assertEquals(name, 0, d.writable)
            return message
        }
        fun version(v: Version) = { d: Device -> T.write(d.root, Version.PATH, Kit.versionText(v)); d.engine() }
        assertTrue(refused("root") { it.engine(r = listOf(Kit.pair().public)) }.contains("not signed"))
        assertTrue(refused("noroot") { it.engine(r = emptyList()) }.contains("No update key"))
        assertTrue(refused("nochannel") { it.engine(ch = null) }.contains("not set up"))
        assertTrue(refused("channel") { it.engine(ch = Kit.CHANNEL.copy(feeds = listOf(Kit.BETA), defaultFeed = Kit.BETA)) }.contains("not the one for this device"))
        assertTrue(refused("feed") { it.feed.writeText(it.feed.readText().replace("\"sig\": \"", "\"sig\": \"AAAA")); it.engine() }.let { m -> m.contains("not signed") || m.contains("cannot be read") })
        assertTrue(refused("keys-as-feed") { it.feed.writeBytes(it.keys.readBytes()); it.engine() }.contains("not signed"))
        assertTrue(refused("bundle") { it.bundle.writeBytes(it.bundle.readBytes().also { b -> b[b.size / 2] = (b[b.size / 2] + 1).toByte() }); it.engine() }.contains("does not match"))
        assertTrue(refused("short") { it.bundle.writeBytes(it.bundle.readBytes().copyOf(100)); it.engine() }.contains("does not match"))
        assertTrue(refused("missing") { it.bundle.delete(); it.engine() }.contains("missing"))
        assertTrue(refused("room") { it.engine(free = 1000) }.contains("room"))
        assertTrue(refused("base", version(identity.copy(base = "another-image"))).contains("up to date"))
        assertTrue(refused("newer", version(identity.copy(name = "1.1.0", build = 2026120101))).contains("up to date"))
        assertTrue(refused("variant", version(identity.copy(variant = "google", channelFamily = "go7-google"))).let { it.contains("is not for this device") || it.contains("another device") })
        assertTrue(refused("v1") { T.write(it.root, Version.PATH, "{\"name\":\"1.0.0\",\"build\":2026111802,\"base\":\"lineage-1.0.1\",\"device\":\"Go7\"}"); it.engine() }.contains("no update identity"))
        assertTrue(refused("noversion") { File(it.root, Version.PATH.substring(1)).delete(); it.engine() }.contains("version file"))
        assertTrue(refused("replay") { File(it.state, "state.json").apply { parentFile.mkdirs() }.writeText("{\"schema\":2,\"keys\":1,\"feeds\":{\"go7/lineage/go7-lineage-stable\":7}}"); it.engine() }.contains("older"))
        assertTrue(refused("expired") { it.engine(now = java.time.Instant.parse("2027-02-01T00:00:00Z").toEpochMilli()) }.contains("expired"))
    }

    /** Every check moves the floor up; a withdrawn offer kept by the app is refused by root, also after a restart. */
    @Test
    fun aCachedOfferWithdrawnByALaterFeedIsRefusedAfterARestart() {
        val k = Kit.Keys()
        val d = Device("withdrawn")
        val bundle = d.bundle.readBytes()
        fun engine() = d.engine(r = k.roots, ch = Kit.CHANNEL)
        val offer = Kit.envelope(Kit.feed(Kit.STABLE, 5, listOf(Kit.patch(build, "1.0.2", bundle, notes = "A bad build."))), k.rel1)
        val withdrawn = Kit.envelope(Kit.feed(Kit.STABLE, 6, emptyList()), k.rel1)
        val keys = File(d.downloads, "keys.json").apply { writeBytes(k.first) }
        val cached = File(d.downloads, "cached-feed.json").apply { writeBytes(offer) }
        assertEquals(5L, engine().observe(Engine.Source.of(keys), Engine.Source.of(cached)).feed.serial)
        val later = File(d.downloads, "later-feed.json").apply { writeBytes(withdrawn) }
        assertEquals(null, Selector.pick(identity.installed(), engine().observe(Engine.Source.of(keys), Engine.Source.of(later)).feed))
        assertEquals(6L, engine().floors().feed("go7/lineage/${Kit.STABLE}"))
        // the engine starts again (a restart): the floor is on disk, the cached offer is refused
        val before = T.tree(d.root)
        assertTrue(assertThrows(Refused::class.java) { engine().install(keys, cached, d.bundle) }.message!!.contains("older"))
        assertEquals(before, T.tree(d.root)); assertTrue(d.clean())
        // Beta's floor is its own
        val beta = File(d.downloads, "beta.json").apply { writeBytes(Kit.envelope(Kit.feed(Kit.BETA, 2, emptyList()), k.rel1)) }
        engine().observe(Engine.Source.of(keys), Engine.Source.of(beta))
        assertEquals(mapOf("go7/lineage/${Kit.STABLE}" to 6L, "go7/lineage/${Kit.BETA}" to 2L), engine().floors().feeds)
        // a floor never moves down
        assertThrows(Refused::class.java) { engine().observe(Engine.Source.of(keys), Engine.Source.of(cached)) }
        assertEquals(6L, engine().floors().feed("go7/lineage/${Kit.STABLE}"))
    }

    /** 1.0.1, patch 1, patch 2 with restarts; and 1.0.1 straight to patch 2. The identity is checked after each. */
    @Test
    fun twoPatchesInARowAndStraightToTheSecond() {
        val k = Kit.Keys()
        val v2 = identity.copy(name = "1.0.2", build = 2026112001)
        val v3 = identity.copy(name = "1.0.3", build = 2026112101)
        val b1 = Kit.bundle(File(work, "p1.zip"), v2, "patch one")
        val b2 = Kit.bundle(File(work, "p2.zip"), v3, "patch two")
        fun feedWith(serial: Long, vararg r: Map<String, Any?>) = Kit.envelope(Kit.feed(Kit.STABLE, serial, r.toList()), k.rel1)

        fun step(d: Device, feed: ByteArray, payload: File, expect: Version) {
            File(d.downloads, "keys.json").writeBytes(k.first)
            File(d.downloads, "feed.json").writeBytes(feed)
            val e = d.engine(r = k.roots, ch = Kit.CHANNEL)
            e.install(File(d.downloads, "keys.json"), File(d.downloads, "feed.json"), payload)
            d.start()
            assertEquals(Engine.After.NOTHING, d.engine(r = k.roots, ch = Kit.CHANNEL).boot({ true }).after)
            assertTrue(d.clean())
            assertEquals(expect, d.engine().version())
            assertEquals(Kit.BASE, d.engine().version()!!.base)
        }
        val a = Device("two-patches")
        step(a, feedWith(2, Kit.patch(2026112001, "1.0.2", b1)), File(work, "p1.zip"), v2)
        step(a, feedWith(3, Kit.patch(2026112001, "1.0.2", b1), Kit.patch(2026112101, "1.0.3", b2)), File(work, "p2.zip"), v3)
        assertEquals("patch two", T.read(a.root, "/system/bin/sample-tool"))
        // a device still on 1.0.1 is offered patch 2 straight away (cumulative, same base)
        val b = Device("straight")
        step(b, feedWith(3, Kit.patch(2026112001, "1.0.2", b1), Kit.patch(2026112101, "1.0.3", b2)), File(work, "p2.zip"), v3)
        assertEquals(T.tree(a.root).filterKeys { !it.contains(".bookedos") }, T.tree(b.root).filterKeys { !it.contains(".bookedos") })
    }

    /** A correctly signed release for the other Go 7 variant is refused by the engine (the app: FetchTest). */
    @Test
    fun aReleaseForAnotherVariantIsRefusedByTheEngine() {
        val k = Kit.Keys()
        val d = Device("variant")
        File(d.downloads, "keys.json").writeBytes(k.first)
        File(d.downloads, "feed.json").writeBytes(Kit.envelope(Kit.feed(Kit.STABLE, 2, listOf(Kit.patch(build, "1.0.2", d.bundle.readBytes())), variant = "google"), k.rel1))
        val before = T.tree(d.root)
        assertTrue(assertThrows(Refused::class.java) { d.engine(r = k.roots, ch = Kit.CHANNEL).install(File(d.downloads, "keys.json"), File(d.downloads, "feed.json"), d.bundle) }.message!!.contains("another device"))
        assertEquals(before, T.tree(d.root)); assertTrue(d.clean())
    }

    /** The USB handoff: the payload as chunk files in the staging folder, checked against the signed size and hash. */
    @Test
    fun installsFromTheStagingFolder() {
        val d = Device("staged")
        val staging = File(work, "staging-${Staging.id(Feed.parse(Envelope.parse(d.feed.readBytes()).signed).releases.single())}").apply { mkdirs() }
        File(staging, Staging.KEYS).writeBytes(d.keys.readBytes())
        File(staging, Staging.FEED).writeBytes(d.feed.readBytes())
        val bundle = d.bundle.readBytes()
        fun install() = d.engine().install(Engine.Source.of(File(staging, Staging.KEYS)), Engine.Source.of(File(staging, Staging.FEED))) { r ->
            Staging.payload(r, { name -> Engine.Source.of(File(staging, name)) }, chunk = 256)
        }
        // nothing staged yet; then a tampered chunk (the browser is never trusted)
        assertTrue(assertThrows(Refused::class.java) { install() }.message!!.contains("not arrived"))
        val plan = Staging.sizes(bundle.size.toLong(), 256)
        var at = 0
        for ((n, s) in plan.withIndex()) { File(staging, Staging.chunkName(n)).writeBytes(bundle.copyOfRange(at, at + s.toInt())); at += s.toInt() }
        val good = File(staging, Staging.chunkName(1)).readBytes()
        File(staging, Staging.chunkName(1)).writeBytes(good.clone().also { it[3] = (it[3] + 1).toByte() })
        val before = T.tree(d.root)
        assertTrue(assertThrows(Refused::class.java) { install() }.message!!.contains("does not match"))
        assertEquals(before, T.tree(d.root)); assertTrue(d.clean())
        File(staging, Staging.chunkName(1)).writeBytes(good)
        install()
        assertEquals("restart", d.engine().status()["state"])
        assertEquals("sample\n", T.read(d.root, "/system/bin/sample-tool").substringAfter("echo "))
    }

    /** /system/vendor is a link to another partition on the device: a patch never follows it. */
    @Test
    fun aPatchNeverLeavesSystemThroughALink() {
        val root = File(work, "link-root")
        T.write(root, "/system/bin/tool", "old")
        File(root, "vendor/bin").mkdirs()
        java.nio.file.Files.createSymbolicLink(File(root, "system/vendor").toPath(), File(root, "vendor").toPath())
        val before = T.tree(root)
        val entries = listOf(T.Entry("/system/vendor/bin/evil", "add", "x".toByteArray()))
        PatchBundle.open(T.bundle(File(work, "link.zip"), 9, "a17-1", entries)).use { b ->
            assertThrows(SecurityException::class.java) { PatchApplier(DirFsOps(root, confine = "/system")).apply(b) }
        }
        assertFalse(File(root, "vendor/bin/evil").exists())
        assertEquals(before.filterKeys { !it.contains(".bookedos") }, T.tree(root).filterKeys { !it.contains(".bookedos") })
        // the real root as the folder: paths resolve, and nothing above the fence is reachable
        val real = DirFsOps(File("/"), confine = work.path)
        assertFalse(real.exists(File(work, "nothing-here").path))
        assertThrows(SecurityException::class.java) { real.exists("/etc/hosts") }
        assertNotNull(DirFsOps(File("/")).exists("/etc/hosts"))
    }
}
