// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile

/**
 * The M3 system swap on a stand-in for super: super-head-m3.bin is the first 405,504 bytes of
 * downloads/gsi/flash-m3/super-m3.img (scripts/gsi/build-super.py --m3, 2026-11-11: system_a and system_x of 2700 MiB,
 * vendor_a, odm_a, two 4 MiB placeholders) in a sparse file of the device's size. The real boot guard script does the
 * undo, with dd, on the same file.
 */
class SystemSwapTest {
    private val script = File(System.getProperty("updater.dir"), "system/bookedos-bootguard.sh")
    private val work = T.tempDir("swap")

    private fun superImage(name: String): File {
        val f = File(work, name)
        val head = javaClass.getResourceAsStream("/super-head-m3.bin")!!.use { it.readBytes() }
        RandomAccessFile(f, "rw").use { it.setLength(LpTableTest.SUPER_SIZE); it.seek(0); it.write(head) }
        return f
    }

    private fun image(size: Int, seed: Int) = ByteArray(size) { ((it * 31 + seed) and 0xff).toByte() }

    private inner class Setup(name: String) {
        val sup = superImage("$name-super.img")
        val meta = File(work, "$name-metadata").apply { mkdirs() }
        val rebooted = File(work, "$name-rebooted")
        val env = mapOf("BOOTGUARD_DIR" to meta.path, "BOOTGUARD_REBOOT" to "touch ${rebooted.path}")
        val guard = ScriptGuard(listOf("sh", script.path), env)
        val swap = SystemSwap(sup.path, meta)
        fun start() {
            val pb = ProcessBuilder("sh", script.path, "check").redirectErrorStream(true)
            pb.environment().putAll(env)
            val p = pb.start(); p.inputStream.readBytes(); p.waitFor()
        }
        fun names(): Map<String, Long> = swap.table().partitions.associate { it.name to it.extents.first().start }
    }

    @Test
    fun readsTheM3Table() {
        val s = Setup("read")
        assertTrue(s.swap.hasSpare())
        assertEquals(2700L * 1048576, s.swap.spareBytes())
        assertEquals(listOf("system_a", "system_x", "vendor_a", "odm_a", "product_a", "system_ext_a"), s.swap.table().partitions.map { it.name })
        assertFalse(SystemSwap(LpTableTest.superImage(File(work, "old.img")).path, s.meta).hasSpare())   // the api35o layout has none
    }

    @Test
    fun writesTheSpareOnlyAndReadsItBack() {
        val s = Setup("write")
        val before = s.names()
        val img = image(3 shl 20, 7)
        val sha = s.swap.write(ByteArrayInputStream(img), img.size.toLong())
        assertEquals(Bytes.sha256Hex(img), sha)
        assertEquals(sha, s.swap.readBack(img.size.toLong()))
        RandomAccessFile(s.sup, "r").use { f ->
            val got = ByteArray(img.size); f.seek(before.getValue("system_x") * 512); f.readFully(got)
            assertArrayEquals(img, got)
            val running = ByteArray(4096); f.seek(before.getValue("system_a") * 512); f.readFully(running)
            assertTrue(running.all { it == 0.toByte() })                                     // the running system untouched
        }
        assertEquals(before, s.names())                                                     // the table untouched
        assertThrows(Refused::class.java) { s.swap.write(ByteArrayInputStream(img), img.size + 512L) }      // shorter than said
        assertThrows(Refused::class.java) { s.swap.write(ByteArrayInputStream(img), 1000) }                  // not whole sectors
        assertThrows(Refused::class.java) { s.swap.write(ByteArrayInputStream(ByteArray(0)), 2701L * 1048576) }  // too large
    }

    @Test
    fun swapsTheNamesAndTheGuardPutsTheOldTableBack() {
        val s = Setup("undo")
        val before = s.names()
        val original = RandomAccessFile(s.sup, "r").use { d -> LpIo.readSlotRaw(d, LpIo.readGeometry(d), 0) }
        s.swap.saveTable()
        s.guard.armSystem(2026111201)
        s.swap.swap()
        val after = s.names()
        assertEquals(before.getValue("system_x"), after.getValue("system_a"))                // the new system is system_a now
        assertEquals(before.getValue("system_a"), after.getValue("system_x"))
        assertEquals(before.getValue("vendor_a"), after.getValue("vendor_a"))
        RandomAccessFile(s.sup, "r").use { d ->                                              // both copies hold the new table
            val g = LpIo.readGeometry(d)
            assertArrayEquals(LpIo.readSlotRaw(d, g, 0), LpIo.readSlotRaw(d, g, 0, backup = true))
        }
        // the new system does not start: two counted starts, the third puts the saved table back and restarts
        s.start(); s.start()
        assertFalse(s.rebooted.exists())
        assertEquals(after, s.names())
        s.start()
        assertTrue(s.rebooted.exists())
        assertEquals(before, s.names())
        RandomAccessFile(s.sup, "r").use { d ->
            val g = LpIo.readGeometry(d)
            assertArrayEquals(original, LpIo.readSlotRaw(d, g, 0)); assertArrayEquals(original, LpIo.readSlotRaw(d, g, 0, backup = true))
        }
        assertNull(s.guard.pending())
        assertEquals("system", s.guard.rolledBack()!!.kind)
    }

    /**
     * A tablet Onyx updated to 4.3 runs from slot B: super-head-431b.bin is the first 405,504 bytes of the installer's
     * 4.3.1/_b assembly (2026-12-01: system_b, system_x, vendor_b, odm_b, product_b, system_ext_b in metadata slot 1,
     * empty tables in slots 0 and 2). The swap and the guard's undo touch slot 1 only.
     */
    @Test
    fun slotBSwapsSlotOneOnlyAndTheGuardUndoesIt() {
        val sup = File(work, "b-super.img")
        val head = javaClass.getResourceAsStream("/super-head-431b.bin")!!.use { it.readBytes() }
        RandomAccessFile(sup, "rw").use { it.setLength(LpTableTest.SUPER_SIZE); it.seek(0); it.write(head) }
        val meta = File(work, "b-metadata").apply { mkdirs() }
        val rebooted = File(work, "b-rebooted")
        val env = mapOf("BOOTGUARD_DIR" to meta.path, "BOOTGUARD_REBOOT" to "touch ${rebooted.path}")
        val guard = ScriptGuard(listOf("sh", script.path), env)
        fun start() {
            val pb = ProcessBuilder("sh", script.path, "check").redirectErrorStream(true)
            pb.environment().putAll(env)
            val p = pb.start(); p.inputStream.readBytes(); p.waitFor()
        }
        val swap = SystemSwap(sup.path, meta, suffix = "_b")
        assertFalse(SystemSwap(sup.path, meta).hasSpare())                                 // read as slot A: no table
        assertFalse(SystemSwap(sup.path, meta, suffix = "_c").hasSpare())
        assertTrue(swap.hasSpare())
        assertEquals("system_b", swap.running)
        fun names() = swap.table().partitions.associate { it.name to it.extents.first().start }
        val before = names()
        assertEquals(listOf("system_b", "system_x", "vendor_b", "odm_b", "product_b", "system_ext_b"), swap.table().partitions.map { it.name })
        fun regions() = RandomAccessFile(sup, "r").use { d ->
            val g = LpIo.readGeometry(d); (0 until g.slotCount).map { listOf(LpIo.readSlotRaw(d, g, it), LpIo.readSlotRaw(d, g, it, backup = true)) }
        }
        val original = regions()
        swap.saveTable()
        guard.armSystem(2026120101)
        swap.swap()
        val after = names()
        assertEquals(before.getValue("system_x"), after.getValue("system_b"))
        assertEquals(before.getValue("system_b"), after.getValue("system_x"))
        val swapped = regions()
        for (slot in listOf(0, 2)) for (c in 0..1) assertArrayEquals(original[slot][c], swapped[slot][c])   // other slots untouched
        assertArrayEquals(swapped[1][0], swapped[1][1])
        start(); start(); start()
        assertTrue(rebooted.exists())
        assertEquals(before, names())
        val undone = regions()
        for (slot in 0..2) for (c in 0..1) assertArrayEquals(original[slot][c], undone[slot][c])
    }

    @Test
    fun aTornPrimaryLeavesTheOldTable() {
        val s = Setup("torn")
        val before = s.names()
        RandomAccessFile(s.sup, "rw").use { d ->
            val g = LpIo.readGeometry(d)
            val next = LpIo.readSlot(d, g, 0).swapNames("system_a", "system_x").toBytes().copyOf(g.metadataMaxSize)
            d.seek(g.primaryOffset(0)); d.write(next, 0, 200)          // the power went mid-write: new header, old entries
        }
        assertEquals(before, s.names())                                                    // the reader takes the backup
    }

    /**
     * A whole system through the engine: the .zst checked, unpacked into the spare bounded by the signed size, the
     * unpacked bytes and the read-back checked against unpacked_sha256, and only then the guard armed and the table
     * swapped. Every refusal leaves the guard unarmed and the table as it was.
     */
    @Test
    fun aZstdSystemIsUnpackedIntoTheSpareAndCheckedBeforeTheGuardIsArmed() {
        val zst = javaClass.getResourceAsStream("/zstd/sample.img.zst")!!.use { it.readBytes() }
        val rawSize = 3208704L
        val rawSha = "b481a9eeb95635e921b54fc938d71e40491f4337961284e5f61ebb6c75763c07"
        val k = Kit.Keys()
        val told = ArrayList<Int>()

        fun attempt(name: String, release: Map<String, Any?>, payload: ByteArray = zst): Pair<Setup, Throwable?> {
            val s = Setup(name)
            val root = File(work, "$name-root"); T.write(root, Version.PATH, Kit.versionText(Kit.IDENTITY))
            val dl = File(work, "$name-app").apply { mkdirs() }
            File(dl, "keys.json").writeBytes(k.first)
            File(dl, "feed.json").writeBytes(Kit.envelope(Kit.feed(Kit.STABLE, 2, listOf(release)), k.rel1))
            File(dl, "system.img.zst").writeBytes(payload)
            val e = Engine(DirFsOps(root, confine = "/system"), File(work, "$name-engine"), s.guard, k.roots, Kit.CHANNEL, { "t" }, system = s.swap, nowMs = { Kit.NOW },
                progress = { told += it; throw IllegalStateException("the page could not be told") })     // never a reason to fail
            val before = s.names()
            val problem = try { e.install(File(dl, "keys.json"), File(dl, "feed.json"), File(dl, "system.img.zst")); null } catch (t: Throwable) { t }
            if (problem != null) {
                assertNull(name, s.guard.pending()); assertEquals(name, before, s.names())
                assertFalse(name, File(work, "$name-engine/work").exists())
            }
            return s to problem
        }

        val (ok, problem) = attempt("zst-good", Kit.system(2026120101, "1.1.0", zst, rawSize, rawSha))
        assertNull(problem)
        assertEquals("only ever up, each number once", told.distinct().sorted(), told)
        assertEquals(0, told.first()); assertEquals(Progress.MOST, told.last())
        assertTrue("$told", Progress.COPIED in told && Progress.UNPACKED in told)       // this sample is read in one piece: ProgressTest has the steps
        assertEquals("system", ok.guard.pending()!!.kind)
        // the new system is system_a now, and holds exactly the raw image
        RandomAccessFile(ok.sup, "r").use { f ->
            val p = ok.swap.table().partition("system_a")!!
            val got = ByteArray(rawSize.toInt()); f.seek(p.extents.first().start * 512); f.readFully(got)
            assertEquals(rawSha, Bytes.sha256Hex(got))
        }
        fun refused(name: String, release: Map<String, Any?>, payload: ByteArray = zst, says: String) {
            val (_, t) = attempt(name, release, payload)
            assertTrue("$name: $t", t is Refused && t.message!!.contains(says))
        }
        refused("zst-larger", Kit.system(2026120101, "1.1.0", zst, rawSize - 512, rawSha), says = "larger")
        refused("zst-smaller", Kit.system(2026120101, "1.1.0", zst, rawSize + 512, rawSha), says = "ended early")
        refused("zst-hash", Kit.system(2026120101, "1.1.0", zst, rawSize, "0".repeat(64)), says = "does not match")
        refused("zst-packed", Kit.system(2026120101, "1.1.0", zst, rawSize, rawSha), zst.copyOf(zst.size - 1), says = "does not match")
        refused("zst-spare", Kit.system(2026120101, "1.1.0", zst, 2701L * 1048576, rawSha), says = "larger than the spare")
        val big = javaClass.getResourceAsStream("/zstd/bigwindow.img.zst")!!.use { it.readBytes() }
        refused("zst-window", Kit.system(2026120101, "1.1.0", big, 300032, rawSha), big, says = "cannot be unpacked")
        val damaged = zst.clone().also { it[zst.size / 2] = (it[zst.size / 2].toInt() xor 0x5a).toByte() }
        val (_, t) = attempt("zst-damaged", Kit.system(2026120101, "1.1.0", damaged, rawSize, rawSha), damaged)      // signed, but broken inside
        assertTrue("$t", t is Refused)
    }

    @Test
    fun aGoodStartIsConfirmed() {
        val s = Setup("confirm")
        val state = File(work, "confirm-engine").apply { mkdirs() }
        File(state, "pending.json").writeText(Json.write(linkedMapOf("kind" to "system", "name" to "17.1.0", "build" to 2026111201L,
            "date" to "2026-11-12", "notes" to "", "from_name" to "17.0.5", "from_build" to 2026111100L, "at" to "x")))
        s.swap.saveTable(); s.guard.armSystem(2026111201); s.swap.swap()
        s.start()
        val e = Engine(DirFsOps(File(work, "confirm-root"), confine = "/system"), state, s.guard, emptyList(), null, { "t" }, system = s.swap)
        assertEquals(Engine.After.NOTHING, e.boot({ true }).after)
        assertNull(s.guard.pending())
        assertFalse(File(s.meta, LpIo.ROLLBACK_BIN).exists())                             // the old table is no longer kept
        assertEquals("installed", e.history().last()["result"])
        assertNotNull(e.status()["has_spare"])
    }

    @Test
    fun anUnwellStartIsUndoneOnTheNextStart() {
        val s = Setup("unwell")
        val before = s.names()
        val state = File(work, "unwell-engine").apply { mkdirs() }
        File(state, "pending.json").writeText(Json.write(linkedMapOf("kind" to "system", "name" to "17.1.0", "build" to 2026111201L,
            "date" to "", "notes" to "", "from_name" to "17.0.5", "from_build" to 2026111100L, "at" to "x")))
        s.swap.saveTable(); s.guard.armSystem(2026111201); s.swap.swap()
        s.start()
        val e = Engine(DirFsOps(File(work, "unwell-root"), confine = "/system"), state, s.guard, emptyList(), null, { "t" }, system = s.swap)
        assertEquals(Engine.After.RESTART, e.boot({ false }).after)
        s.start()
        assertEquals(before, s.names())
        e.boot({ true })
        assertEquals("undone", e.history().last()["result"])
    }
}
