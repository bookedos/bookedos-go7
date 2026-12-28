// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater.core

import java.io.File
import java.io.FileOutputStream
import java.security.PublicKey

/** The engine will not do this; the message is for the person holding the device. */
class Refused(message: String) : Exception(message)

/**
 * The part of the updater that runs as root. It trusts nothing it is handed: the key list and the feed (Trust: root
 * and release key roles, identity, serial floors, expiry), the release the device may take, the payload's size and
 * SHA-256 and every file's own SHA-256 are all checked here again, on copies only root can change, before one system
 * file is touched. Every feed it checks moves that feed's floor up, also an empty one ([observe]): a cached offer
 * withdrawn by a later feed is then refused, after a restart too.
 *
 * A patch goes in as: copy and check -> prepare (stage, system files untouched) -> arm the boot guard -> switch ->
 * the device restarts -> boot() reports a good start to the guard and drops the kept files, or the guard undoes it.
 * A whole system goes in as: the .zst copied and checked -> unpacked into the spare, bounded by the signed size, and
 * checked against the signed raw hash -> read back from the device ->
 * the table in force saved -> arm the guard -> the table rewritten with the two names traded -> restart -> boot()
 * confirms, or the guard writes the saved table back (two failed starts) and the old system starts again.
 *
 * [dir] is the engine's own folder (root only): state.json (the serial floors), history.json, pending.json and work/
 * (the checked copies).
 */
class Engine(
    private val fs: FsOps,
    private val dir: File,
    private val guard: Guard,
    /** The root keys: the image's (or, under the development override, its test key). They sign only key lists. */
    private val roots: List<PublicKey>,
    private val channel: Channel?,
    private val now: () -> String,
    /** Makes /system writable (true) and puts it back as it was (false). */
    private val writable: (Boolean) -> Unit = {},
    /** Free bytes on the system partition. */
    private val freeBytes: () -> Long = { Long.MAX_VALUE },
    /** The M3 layout's system swap; null where super has no spare (an Android-version update is then refused). */
    private val system: SystemSwap? = null,
    /** The image's own first key list (/system/etc/bookedos/keys.json), or null. */
    private val bakedKeys: ByteArray? = null,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    /** Free bytes in the engine's own folder (a system payload is copied there before it is unpacked). */
    private val dataFree: () -> Long = { Long.MAX_VALUE },
    /** How far a whole-system install is, in percent; told once for each new number. Never a reason to fail. */
    private val progress: (Int) -> Unit = {},
) {
    enum class After { NOTHING, RESTART }

    /**
     * A file the app handed over: its size (below 0: not there) and its bytes, read once. On the device the engine
     * opens these without following links, since the app owns the folder they are in.
     */
    class Source(val size: Long, val open: () -> java.io.InputStream) {
        companion object {
            fun of(f: File) = Source(if (f.isFile) f.length() else -1) { f.inputStream() }
        }
    }
    data class Boot(val after: After, val compile: List<String> = emptyList())

    private val applier = PatchApplier(fs)
    private val work = File(dir, "work")
    private val stateFile = File(dir, "state.json")
    private val historyFile = File(dir, "history.json")
    private val pendingFile = File(dir, "pending.json")

    fun version(): Version? = try {
        fs.readLines(Version.PATH)?.let { Version.parse(it.joinToString("\n")) }
    } catch (_: JsonException) { null }

    /** The serial floors (root only): the key list's and each feed's. Survive restarts, not a reset of /data. */
    fun floors(): Floors = Floors.of(readMap(stateFile)?.takeIf { it["schema"] == STATE_SCHEMA })

    /** The update waiting for a restart (or being confirmed), as install() recorded it. */
    fun pending(): Map<String, Any?>? = readMap(pendingFile)

    @Suppress("UNCHECKED_CAST")
    fun history(): List<Map<String, Any?>> = try {
        if (historyFile.isFile) (Json.parse(historyFile.readText()) as? List<Any?>)?.filterIsInstance<Map<String, Any?>>() ?: emptyList() else emptyList()
    } catch (_: JsonException) { emptyList() }

    /**
     * Checks a key list and a feed the app fetched and moves the floors up to them: done after every successful check,
     * also when the feed offers nothing (a withdrawal). Returns what passed.
     */
    fun observe(keysSrc: Source, feedSrc: Source): Verified {
        val was = version() ?: throw Refused("This device has no version file, so it cannot tell which updates fit")
        val v = verify(keysSrc, feedSrc, was)
        saveFloors(v)
        return v
    }

    /**
     * Installs the newest release this device can take from the key list and feed the app downloaded (or that were
     * staged over USB) and the payload [payloadFor] gives for it. Everything is copied into the engine's folder first,
     * so nothing anyone else can still change is trusted after it was checked.
     */
    fun install(keysSrc: Source, feedSrc: Source, payloadFor: (Release) -> Source) {
        try {
            installChecked(keysSrc, feedSrc, payloadFor)
        } catch (t: Throwable) {
            if (!pendingFile.isFile) work.deleteRecursively()       // nothing is waiting: the copies are not needed
            throw t
        }
    }

    fun install(keysSrc: File, feedSrc: File, payloadSrc: File) = install(Source.of(keysSrc), Source.of(feedSrc)) { Source.of(payloadSrc) }

    fun install(keysSrc: Source, feedSrc: Source, payloadSrc: Source) = install(keysSrc, feedSrc) { payloadSrc }

    private fun verify(keysSrc: Source, feedSrc: Source, was: Version): Verified {
        val ch = channel ?: throw Refused("No update channel is set on this device")
        if (roots.isEmpty()) throw Refused("No update key is on this device")
        val keys = bounded(keysSrc, Envelope.MAX, "key list")
        val feed = bounded(feedSrc, Envelope.MAX, "update list")
        return try { Trust.check(keys, feed, roots, was, ch, floors(), nowMs(), baked = bakedKeys) } catch (u: Untrusted) { throw Refused(u.message ?: "The update list cannot be trusted") }
    }

    private fun installChecked(keysSrc: Source, feedSrc: Source, payloadFor: (Release) -> Source) {
        val was = version() ?: throw Refused("This device has no version file, so it cannot tell which updates fit")
        if (pendingFile.isFile || guard.pending() != null || applier.state() != PatchApplier.State.NONE) throw Refused("An update is already waiting for a restart")

        work.deleteRecursively()
        if (!work.mkdirs()) throw Refused("The engine's folder cannot be written")
        val verified = verify(keysSrc, feedSrc, was)
        saveFloors(verified)
        val release = Selector.pick(was.installed(hasSpare()), verified.feed) ?: throw Refused("This device is up to date")
        val bundleSrc = payloadFor(release)
        if (release.size > BUNDLE_MAX) throw Refused("The update is too large")
        if (release.kind == Kind.SYSTEM) return installSystem(release, bundleSrc, was)
        if (release.kind != Kind.PATCH) throw Refused("This device cannot take this kind of update yet")

        val bundleFile = File(work, "bundle.zip")
        val sha = copyExactly(bundleSrc, bundleFile, release.size)
        if (sha != release.sha256) throw Refused("The downloaded update does not match the update list")
        val bundle = try { PatchBundle.open(bundleFile) } catch (e: Exception) { throw Refused("The update cannot be read (${e.message})") }
        bundle.use { b ->
            if (b.build != release.build || b.base != was.base) throw Refused("The update's contents do not match its description")
            if (b.files.sumOf { it.size } + ROOM_MARGIN > freeBytes()) throw Refused("Not enough room on the system partition")
            writable(true)
            try {
                try {
                    applier.prepare(b)
                    put(pendingFile, Json.write(linkedMapOf(
                        "kind" to release.kind.word, "name" to release.name, "build" to release.build, "date" to release.date,
                        "notes" to release.notes, "from_name" to was.name, "from_build" to was.build, "compile" to b.compile, "at" to now(),
                    )))
                    guard.armPatch(b.build, ROLLBACK_DIR)
                } catch (t: Throwable) {
                    // no system file has changed yet: remove what was staged
                    undoQuietly()
                    pendingFile.delete()
                    throw problem(t)
                }
                try { applier.switch(b) } catch (t: Throwable) {
                    // back to the old files while they are still at hand; if that fails too, the armed guard does it at the next start
                    undoQuietly()
                    if (applier.state() == PatchApplier.State.NONE) { guard.ok(); pendingFile.delete() }
                    throw problem(t)
                }
            } finally {
                try { writable(false) } catch (_: Exception) {}
            }
        }
    }

    fun hasSpare(): Boolean = system?.hasSpare() == true

    /**
     * A whole system: the .zst is copied into the engine's folder and checked against the signed size and hash first,
     * then unpacked from that copy straight into the spare (bounded: Unpack), the bytes written checked against the
     * signed unpacked_sha256, read back from the device and checked again, and only then is the boot guard armed.
     */
    private fun installSystem(release: Release, src: Source, was: Version) {
        val sw = system ?: throw Refused("This device has no spare system partition")
        if (!release.supported) throw Refused("This device cannot take this kind of update yet")
        if (src.size < 0) throw Refused("The downloaded update is missing")
        if (src.size != release.size) throw Refused("The downloaded update does not match the update list")
        if (release.unpackedSize > sw.spareBytes()) throw Refused("The new system is larger than the spare partition")
        if (release.size + ROOM_MARGIN > dataFree()) throw Refused("Not enough free space to check the update")
        val packed = File(work, "system.img.zst")
        var told = -1
        fun tell(p: Int) { if (p > told) { told = p; try { progress(p) } catch (_: Exception) {} } }
        tell(0)
        if (copyExactly(src, packed, release.size) != release.sha256) throw Refused("The downloaded update does not match the update list")
        // the spare is not in use: whatever lands there before the checks pass changes nothing that runs
        tell(Progress.COPIED)
        val counted = { Progress.Counted(packed.inputStream()) { tell(Progress.part(Progress.COPIED, Progress.UNPACKED, it, release.size)) } }
        val written = try { counted().buffered(1 shl 20).use { z -> Unpack.zstd(z, release.unpackedSize).use { sw.write(it, release.unpackedSize) } } }
            catch (t: Throwable) { throw problem(t) }
        packed.delete()
        if (written != release.unpackedSha256) throw Refused("The new system does not match the update list")
        val back = sw.readBack(release.unpackedSize) { tell(Progress.part(Progress.UNPACKED, 100, it, release.unpackedSize)) }
        if (back != release.unpackedSha256) throw Refused("The new system did not read back correctly from the device")
        put(pendingFile, Json.write(linkedMapOf(
            "kind" to release.kind.word, "name" to release.name, "build" to release.build, "date" to release.date,
            "notes" to release.notes, "from_name" to was.name, "from_build" to was.build, "compile" to emptyList<String>(), "at" to now(),
        )))
        try {
            sw.saveTable()
            guard.armSystem(release.build)
        } catch (t: Throwable) {
            pendingFile.delete()
            throw problem(t)
        }
        try { sw.swap() } catch (t: Throwable) {
            // put the saved table back now; if that fails too, the armed guard does it at the next starts
            try { sw.restoreSavedTable(); guard.ok(); pendingFile.delete() } catch (_: Throwable) {}
            throw problem(t)
        }
        work.deleteRecursively()
    }

    /**
     * Once the system is up after a restart. [healthy] is asked only when an update is waiting to be confirmed.
     * [hold] leaves it unconfirmed on purpose (a test of the guard on a development device).
     */
    fun boot(healthy: () -> Boolean, hold: Boolean = false): Boot {
        var pending = pending()
        val rolled = guard.rolledBack()
        if (rolled != null && pending != null && rolled.build == pending["build"]) {
            // the guard put the old state back at early boot
            record(pending, if (rolled.reason == "interrupted") "interrupted" else "undone", rolled.reason)
            clearPending()
            pending = null
        }
        val armed = guard.pending()
        val state = applier.state()
        if (armed != null && armed.kind == "system") return when {
            hold -> Boot(After.NOTHING)
            healthy() -> {
                guard.ok()
                if (pending != null) record(pending, "installed", "")
                clearPending()
                Boot(After.NOTHING)
            }
            else -> { guard.fail("health"); Boot(After.RESTART) }
        }
        if (armed != null && armed.kind != "patch") return Boot(After.NOTHING)
        return when {
            armed != null && state == PatchApplier.State.DONE -> when {
                hold -> Boot(After.NOTHING)
                healthy() -> {
                    guard.ok()
                    writable(true)
                    try { applier.commit() } finally { try { writable(false) } catch (_: Exception) {} }
                    val compile = (pending?.get("compile") as? List<*>)?.filterIsInstance<String>() ?: emptyList()
                    if (pending != null) record(pending, "installed", "")
                    clearPending()
                    Boot(After.NOTHING, compile)
                }
                else -> { guard.fail("health"); Boot(After.RESTART) }
            }
            armed != null -> {
                // armed, but the switch never finished and the guard did not undo it at early boot: do it now
                writable(true)
                try { applier.undo() } finally { try { writable(false) } catch (_: Exception) {} }
                guard.ok()
                if (pending != null) record(pending, "interrupted", "interrupted")
                clearPending()
                Boot(After.RESTART)
            }
            state == PatchApplier.State.DONE -> {
                // confirmed already; only the kept files were left
                writable(true)
                try { applier.commit() } finally { try { writable(false) } catch (_: Exception) {} }
                if (pending != null) { record(pending, "installed", ""); clearPending() }
                Boot(After.NOTHING)
            }
            state != PatchApplier.State.NONE -> {
                // the power went before the switch began: only staged files to remove, no system file had changed
                writable(true)
                try { applier.undo() } finally { try { writable(false) } catch (_: Exception) {} }
                if (pending != null) record(pending, "interrupted", "interrupted")
                clearPending()
                Boot(After.NOTHING)
            }
            else -> {
                if (pending != null && rolled == null) clearPending()      // a record with nothing behind it
                if (fs.exists(PatchBundle.OWN_DIR)) {
                    // the power went while an install was only being planned: an empty folder or a list to remove
                    writable(true)
                    try { applier.undo() } finally { try { writable(false) } catch (_: Exception) {} }
                }
                Boot(After.NOTHING)
            }
        }
    }

    /** The person has seen that an update was undone. */
    fun acknowledge() = guard.ack()

    /** Everything the app shows. [handled] is the request this answers; [error] is why that request failed. */
    fun status(handled: String? = null, error: String? = null): Map<String, Any?> {
        val pending = pending()
        val armed = guard.pending()
        val v = version()
        // switched and not yet restarted: the device still runs the version it had
        val waiting = pending != null && armed != null && armed.starts == 0
        val running = if (waiting && v != null)
            v.copy(name = pending!!["from_name"] as? String ?: v.name, build = pending["from_build"] as? Long ?: v.build) else v
        val rolled = guard.rolledBack()
        val history = history()
        return linkedMapOf(
            "schema" to 2L,
            "at" to now(),
            "installed" to running?.map(),
            "channel" to channel?.map(),
            "floors" to floors().map(),
            "has_spare" to hasSpare(),
            // restart: the new files are in place and wait for a restart. confirming: restarted, the start is being checked.
            "state" to when { waiting -> "restart"; pending != null && armed != null -> "confirming"; else -> "idle" },
            "pending" to if (pending != null && armed != null) linkedMapOf("name" to pending["name"], "build" to pending["build"], "notes" to pending["notes"]) else null,
            "rolled_back" to rolled?.let { r ->
                linkedMapOf("build" to r.build, "reason" to r.reason, "name" to history.lastOrNull { it["build"] == r.build }?.get("name"))
            },
            "history" to history,
            "handled" to handled,
            "error" to error,
        )
    }

    private fun problem(t: Throwable): Refused = when (t) {
        is Refused -> t
        is SecurityException -> Refused("The update's files do not match its file list")
        else -> Refused("The update could not be written (${t.message ?: t.javaClass.simpleName})")
    }

    private fun undoQuietly() {
        try { applier.undo() } catch (_: Exception) {}
    }

    private fun record(pending: Map<String, Any?>, result: String, reason: String) {
        val entry = linkedMapOf(
            "at" to now(), "result" to result, "reason" to reason, "kind" to pending["kind"], "name" to pending["name"],
            "build" to pending["build"], "date" to pending["date"], "notes" to pending["notes"], "from_name" to pending["from_name"],
        )
        put(historyFile, Json.write((history() + entry).takeLast(HISTORY_MAX)))
    }

    private fun clearPending() {
        pendingFile.delete()
        work.deleteRecursively()
    }

    /** Moves the key list's floor and this feed's floor up to what just passed (never down). */
    private fun saveFloors(v: Verified) {
        val f = floors()
        val keys = maxOf(f.keys, v.keyDoc.serial)
        val feeds = LinkedHashMap(f.feeds).apply { put(v.scope, maxOf(f.feed(v.scope), v.feed.serial)) }
        if (keys == f.keys && feeds == f.feeds) return
        put(stateFile, Json.write(linkedMapOf("schema" to STATE_SCHEMA, "keys" to keys, "feeds" to feeds)))
    }

    @Suppress("UNCHECKED_CAST")
    private fun readMap(f: File): Map<String, Any?>? = try {
        if (f.isFile) Json.parse(f.readText()) as? Map<String, Any?> else null
    } catch (_: JsonException) { null }

    private fun put(f: File, text: String) {
        f.parentFile.mkdirs()
        val tmp = File(f.path + ".tmp")
        FileOutputStream(tmp).use { it.write(text.toByteArray()); it.fd.sync() }
        if (!tmp.renameTo(f)) throw IllegalStateException("cannot write ${f.path}")
    }

    private fun bounded(src: Source, max: Long, what: String): ByteArray {
        if (src.size < 0) throw Refused("The $what is missing")
        if (src.size > max) throw Refused("The $what is too large")
        val bytes = src.open().use { it.readNBytesCompat(max.toInt() + 1) }
        if (bytes.size > max) throw Refused("The $what is too large")
        return bytes
    }

    /** Copies exactly [size] bytes into the engine's folder, flushed. Returns the copy's SHA-256. */
    private fun copyExactly(src: Source, dst: File, size: Long): String {
        if (src.size < 0) throw Refused("The downloaded update is missing")
        if (src.size != size) throw Refused("The downloaded update does not match the update list")
        val md = java.security.MessageDigest.getInstance("SHA-256")
        var left = size
        src.open().use { input ->
            FileOutputStream(dst).use { out ->
                val buf = ByteArray(1 shl 16)
                while (left > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) break
                    out.write(buf, 0, n); md.update(buf, 0, n); left -= n
                }
                if (left != 0L || input.read() >= 0) throw Refused("The downloaded update changed while it was copied")
                out.fd.sync()
            }
        }
        return Bytes.hex(md.digest())
    }

    private fun java.io.InputStream.readNBytesCompat(n: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (out.size() < n) {
            val r = read(buf, 0, minOf(buf.size, n - out.size()))
            if (r < 0) break
            out.write(buf, 0, r)
        }
        return out.toByteArray()
    }

    companion object {
        const val ROLLBACK_DIR = "${PatchBundle.OWN_DIR}/rollback"
        const val STATE_SCHEMA = 2L
        const val BUNDLE_MAX = 3L shl 30
        /** Room kept free on the system partition beyond the new files themselves. */
        const val ROOM_MARGIN = 16L shl 20
        const val HISTORY_MAX = 40
    }
}
