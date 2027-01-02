// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * One release, two payloads (tools/release/small_update.py): the full system as build N for everybody, and the small
 * update as N + 1, with the old version's base, for devices on exactly that version.
 */
class SmallUpdateTest {
    private val full = Release(Kind.SYSTEM, "1.1.16", 16, "base-16", "releases/16/a.zst", 800, "0".repeat(64), "2027-01-01", "x", compression = "zstd", unpackedSize = 2700, unpackedSha256 = "1".repeat(64))
    private val small = Release(Kind.PATCH, "1.1.16", 17, "base-15", "releases/17/a.zip", 1, "2".repeat(64), "2027-01-01", "x")
    private val feed = Feed(Kit.STABLE, "go7", "lineage", 1, "2027-01-01T00:00:00Z", "2027-02-01T00:00:00Z", listOf(full, small))

    private fun pick(build: Long, base: String, spare: Boolean = true) = Selector.pick(Installed(build, base, "Go7", hasSpare = spare), feed)

    @Test
    fun eachDeviceGetsTheOneThatFits() {
        assertEquals("on the old version: the small one", small, pick(15, "base-15"))
        assertEquals("older: the full one", full, pick(14, "base-14"))
        assertNull("the full one is in: done, never the small one after it", pick(16, "base-16"))
        assertNull("the small one is in: done, never the full one after it", pick(17, "base-15"))
    }

    @Test
    fun theNextReleaseReachesBoth() {
        val next = full.copy(name = "1.1.17", build = 20, base = "base-20")
        val nextSmall = small.copy(name = "1.1.17", build = 21, base = "base-16")
        val f = feed.copy(releases = listOf(full, small, next, nextSmall))
        assertEquals(nextSmall, Selector.pick(Installed(16, "base-16", "Go7", hasSpare = true), f))
        assertEquals("a device that took the small one goes by the full one", next, Selector.pick(Installed(17, "base-15", "Go7", hasSpare = true), f))
    }

    /** A finished small update against the files it replaces, through the device's own code. Skipped without one. */
    @Test
    fun aRealOneGoesInAndComesOut() {
        val dir = System.getenv("BOOKEDOS_SMALL_UPDATE")
        assumeTrue("no small update given", dir != null)
        val root = File(dir, "root")
        val before = T.tree(root)
        PatchBundle.open(File(dir, "bundle.zip")).use { b ->
            val meta = HashMap<String, String>()
            val a = PatchApplier(DirFsOps(root) { f, mode, uid, gid, label -> meta[f.name.removeSuffix(PatchApplier.STAGED)] = "${Integer.toOctalString(mode)} $uid:$gid $label" })
            a.apply(b)
            for (f in b.files) assertEquals(f.path, f.sha256, Bytes.sha256Hex(File(root, f.path.removePrefix("/")).readBytes()))
            println("applied ${b.files.size} files, build ${b.build} on ${b.base}: $meta")
            a.undo()
            assertEquals("undone to the last byte", before, T.tree(root))
            a.apply(b); a.commit()
            assertEquals(PatchApplier.State.NONE, a.state())
        }
    }
}
