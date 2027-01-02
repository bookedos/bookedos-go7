// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater.engine

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.bookedos.updater.core.Awake
import com.bookedos.updater.core.Channel
import com.bookedos.updater.core.DevSwitch
import com.bookedos.updater.core.DirFsOps
import com.bookedos.updater.core.Engine
import com.bookedos.updater.core.Health
import com.bookedos.updater.core.InstallCheck
import com.bookedos.updater.core.Json
import com.bookedos.updater.core.MetaSetter
import com.bookedos.updater.core.Progress
import com.bookedos.updater.core.Refused
import com.bookedos.updater.core.Running
import com.bookedos.updater.core.ScriptGuard
import com.bookedos.updater.core.Staging
import com.bookedos.updater.core.SystemSwap
import com.bookedos.updater.core.Verifier
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.security.PublicKey
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.system.exitProcess

/**
 * The update engine's entry point on the device. init starts it as root (the su domain) through app_process with this
 * APK as the class path (system/bookedos-engine.sh). Nothing here is reachable from the app's own process: the app
 * leaves a request file and reads the status this publishes, and every check is made again here (core/Engine).
 *
 *   boot       once the system is up: confirm or undo an update that is waiting, then publish the status
 *   requests   the app left requests in its requests folder: handle them, publish the status after each
 *              ("observe": a key list and feed the app checked, so the floors move up; "install": the downloaded
 *              update; "install-staged": the update a computer put in the USB staging folder; "daily" is the app's
 *              once-a-day job asking for the upkeep that boot also does)
 *   status     publish the status only
 */
object EngineMain {
    private const val PKG = "com.bookedos.updater"
    private const val ETC = "/system/etc/bookedos"
    private const val GUARD = "/system/bin/bookedos-bootguard.sh"
    private const val HOME = "/data/user_de/0/$PKG"
    // Under /data/misc so it takes that folder's encryption policy by itself. Never a folder of its own made by init straight
    // under /data: when init cannot set a policy on one (it exists and is not empty), it asks for a factory reset.
    private val STATE = File("/data/misc/bookedos")
    private val DEV = File(STATE, "dev")
    private const val MISC = "/dev/block/by-name/misc"
    private val ID = Regex("[0-9A-Za-z-]{1,40}")
    private val ACTIONS = setOf("observe", "install", "install-staged", "restart", "ack", "status", "daily")
    private const val GMS = "com.google.android.gms"
    private val COMPONENT = Regex("[A-Za-z0-9_.$]{1,120}")
    /** How long the system must stay up, unchanged, before an update counts as started well. */
    private const val SETTLE_MS = 30_000L
    private const val EXEC_MS = 60_000L
    private const val COMPILE_MS = 20 * 60_000L          // compiling one app after an update

    @JvmStatic
    fun main(args: Array<String>) {
        var code = 0
        try {
            STATE.mkdirs()
            Os.chmod(STATE.path, 448)                                             // 0700
            RandomAccessFile(File(STATE, "lock"), "rw").use { lock ->
                lock.channel.lock().use { run(args.firstOrNull() ?: "status") }
            }
        } catch (t: Throwable) {
            log("failed: " + android.util.Log.getStackTraceString(t))
            code = 1
        }
        exitProcess(code)
    }

    private fun run(command: String) {
        val channel = channel()
        var wasReadOnly = false
        val engine = Engine(
            fs = DirFsOps(File("/"), confine = "/system", syncer = { exec("/system/bin/sync") }, meta = MetaSetter { f, mode, uid, gid, label ->
                Os.chown(f.path, uid, gid)
                Os.chmod(f.path, mode)
                Os.setxattr(f.path, "security.selinux", (label + "\u0000").toByteArray(), 0)
            }),
            dir = STATE,
            guard = ScriptGuard(listOf("/system/bin/sh", GUARD)),
            roots = roots(channel),
            channel = channel,
            now = { Instant.now().truncatedTo(ChronoUnit.SECONDS).toString() },
            writable = { rw ->
                if (rw) {
                    if (rootIsReadOnly()) {
                        wasReadOnly = true
                        exec("/system/bin/mount", "-o", "remount,rw", "/")
                        if (rootIsReadOnly()) throw Refused("The system partition cannot be made writable")
                    }
                } else if (wasReadOnly) {
                    wasReadOnly = false
                    exec("/system/bin/mount", "-o", "remount,ro", "/")
                }
            },
            freeBytes = { File("/system").usableSpace },
            // the M3 layout's spare; the read-back after writing it must come from the medium, not the page cache
            system = SystemSwap(SystemSwap.SUPER, File("/metadata/bookedos"), dropCaches = {
                exec("/system/bin/sync")
                try { File("/proc/sys/vm/drop_caches").writeText("3\n") } catch (e: Exception) { log("drop_caches: ${e.message}") }
            }, suffix = exec("/system/bin/getprop", "ro.boot.slot_suffix").second),
            // the image's own first key list; never under the development override, which has its own root
            bakedKeys = if (channel?.dev == true) null else try { File("$ETC/keys.json").readBytes() } catch (_: Exception) { null },
            dataFree = { STATE.usableSpace },
            progress = { tellProgress(it) },
        )
        when (command) {
            "boot" -> boot(engine)
            "requests" -> requests(engine)
            "status" -> publish(engine)
            else -> throw IllegalArgumentException("unknown command $command")
        }
    }

    private fun boot(engine: Engine) {
        // the status on disk is from before the restart ("restart to finish") and the check below takes a while: say
        // "confirming" first, so nothing shows the old word meanwhile (core Engine.status, 2027-01-02)
        publish(engine)
        val result = engine.boot({ healthy() }, hold = File(DEV, "hold-ok").exists())
        log("boot: ${result.after}, state ${engine.status()["state"]}, version ${engine.version()?.name}, last ${engine.history().lastOrNull()?.let { "${it["result"]} ${it["name"]}" }}")
        // an install a restart cut off is answered here, and its last percent goes: its request file is long gone
        val cut = running.cutOff()
        val cutWords = if (cut != null) "The installation was interrupted before it finished. Try again." else null
        if (cut != null) { log("install $cut was interrupted"); dropProgress() }
        if (result.after == Engine.After.RESTART) { publish(engine, cut, cutWords); restart(); return }
        answerInstallCheck(engine)
        publish(engine, cut, cutWords)
        // tell the app, so it can say what happened without being opened
        exec("/system/bin/cmd", "activity", "broadcast", "--user", "0", "-n", "$PKG/.EngineReceiver", "-a", "$PKG.ENGINE_STATUS")
        for (p in result.compile) log("compile $p: " + execFor(COMPILE_MS, "/system/bin/cmd", "package", "compile", "-m", "speed", "-f", p).second.lines().lastOrNull())
        googleUpdaterOff()
    }

    /**
     * The installer's first-start check (core InstallCheck): when the computer left a challenge in misc that this
     * device has not answered, answer it once with this start's build, slot and health, and keep the 6-digit code for
     * the app to show. Anything unreadable leaves misc as it is.
     */
    private fun answerInstallCheck(engine: Engine) {
        try {
            RandomAccessFile(MISC, "rw").use { d ->
                val region = ByteArray(InstallCheck.REGION)
                d.seek(InstallCheck.CHALLENGE_AT); d.readFully(region)
                val c = InstallCheck.parse(region) ?: return
                val done = InstallCheck.answered(region, c)
                if (done != null) { keepInstallCode(done.code, done.healthy); return }
                val build = engine.version()?.build?.toString() ?: ""
                val suffix = exec("/system/bin/getprop", "ro.boot.slot_suffix").second
                val well = healthy(firstStart = true)
                val block = InstallCheck.answer(c, build, suffix, if (well) 1 else Health.code(unwell ?: ""))
                d.seek(InstallCheck.CHALLENGE_AT + InstallCheck.ANSWER_OFFSET); d.write(block); d.fd.sync()
                val back = ByteArray(InstallCheck.REGION)
                d.seek(InstallCheck.CHALLENGE_AT); d.readFully(back)
                val a = InstallCheck.answered(back, c)
                log("install check: build $build on $suffix (installed ${c.build} on ${c.suffix}), healthy $well${if (well) "" else " (reason ${Health.code(unwell ?: "")})"}, answer ${if (a != null) "written" else "did not read back"}")
                if (a != null) keepInstallCode(a.code, a.healthy)
            }
        } catch (e: Exception) { log("install check: ${e.message}") }
    }

    private fun keepInstallCode(code: String, healthy: Boolean) {
        try { File(STATE, "install-check.json").writeText(Json.write(mapOf("code" to code, "healthy" to healthy))) } catch (_: Exception) {}
    }

    private fun unwellNote(): Map<String, Any?>? = try {
        @Suppress("UNCHECKED_CAST")
        File(STATE, "unwell.json").takeIf { it.isFile }?.let { Json.parse(it.readText()) as? Map<String, Any?> }
    } catch (_: Exception) { null }

    private fun installCheck(): Map<String, Any?>? = try {
        @Suppress("UNCHECKED_CAST")
        File(STATE, "install-check.json").takeIf { it.isFile }?.let { Json.parse(it.readText()) as? Map<String, Any?> }
    } catch (_: Exception) { null }

    /**
     * Google Play services carries an operating-system updater of its own (made for Pixel phones). BookedOS updates
     * come from this engine, so that one stays off: its components ($ETC/google-os-updater.list) are disabled again at
     * every start and once a day, because Play services turns some back on when it updates itself (2026-11-04: its
     * System update screen and the summary beside it). Disabling what is already off changes nothing: no write, no
     * restart of Play services (measured 2026-11-05). Google Play system updates belong to the Play Store and are not
     * touched; nor is anything else of Play services.
     */
    private fun googleUpdaterOff() {
        val names = try {
            File("$ETC/google-os-updater.list").readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") && COMPONENT.matches(it) }
        } catch (_: Exception) { return }
        for (name in names) exec("/system/bin/cmd", "package", "disable", "--user", "0", "$GMS/$GMS.$name")
        // Developer options > Automatic system updates: off, so nothing of that updater downloads by itself either
        exec("/system/bin/cmd", "settings", "put", "global", "ota_disable_automatic_update", "1")
    }

    private fun requests(engine: Engine) {
        val requests = appDir("files", "requests") ?: return
        var restart = false
        try {
            for (name in (File(path(requests)).list() ?: emptyArray()).filter { it.endsWith(".json") }.sorted()) {
                @Suppress("UNCHECKED_CAST")
                val request = try {
                    val src = source(requests, name)
                    if (src.size in 0..4095) Json.parse(src.open().use { String(it.readBytes()) }) as? Map<String, Any?> else null
                } catch (_: Exception) { null }
                File(path(requests), name).delete()
                val id = (request?.get("id") as? String)?.takeIf { ID.matches(it) } ?: continue
                val action = request["action"] as? String
                var error: String? = null
                installing = id; installingSince = System.nanoTime()
                if (action == "install" || action == "install-staged") running.start(id)
                when (action) {
                    "observe" -> error = try {
                        val updates = appDir("files", "updates") ?: throw Refused("The update list is missing")
                        updates.use { engine.observe(source(it, "keys.json"), source(it, "feed.json")) }
                        null
                    } catch (e: Refused) { e.message } catch (t: Throwable) {
                        log("observe failed: " + android.util.Log.getStackTraceString(t))
                        "The update list could not be checked"
                    }
                    "install" -> error = try {
                        val updates = appDir("files", "updates") ?: throw Refused("The downloaded update is missing")
                        Awake().during { updates.use { engine.install(source(it, "keys.json"), source(it, "feed.json"), source(it, "payload")) } }
                        null
                    } catch (e: Refused) { e.message } catch (t: Throwable) {
                        log("install failed: " + android.util.Log.getStackTraceString(t))
                        "The update could not be installed"
                    }
                    "install-staged" -> error = try {
                        val sid = (request["staging"] as? String)?.takeIf { Staging.ID.matches(it) } ?: throw Refused("Unknown staging folder")
                        val dir = stagingDir(sid) ?: throw Refused("Nothing is staged for this update")
                        var done = false
                        dir.use { d ->
                            Awake().during { engine.install(source(d, Staging.KEYS), source(d, Staging.FEED)) { r -> Staging.payload(r, { name -> source(d, name) }) } }
                            done = true
                            clearStaging(d)
                        }
                        if (done) try { Os.remove("${Staging.ROOT}/$sid") } catch (_: Exception) {}      // the empty folder
                        null
                    } catch (e: Refused) { e.message } catch (t: Throwable) {
                        log("staged install failed: " + android.util.Log.getStackTraceString(t))
                        "The update could not be installed"
                    }
                    "restart" -> if (engine.status()["state"] == "restart") restart = true else error = "Nothing is waiting for a restart"
                    "ack" -> engine.acknowledge()
                    "status" -> {}
                    "daily" -> googleUpdaterOff()
                    else -> error = "Unknown request"
                }
                // the action is the app's text: only a known word goes into the log
                log("request ${action?.takeIf { it in ACTIONS } ?: "unknown"}: ${error ?: "ok"}")
                publish(engine, id, error)
                installing = null
                running.end(); dropProgress()
            }
        } finally {
            requests.close()
        }
        if (restart) restart()
    }

    private const val PROGRESS = "progress.json"
    /** The request being handled, named in progress.json so the page never shows another install's numbers. */
    private var installing: String? = null
    private var installingSince = 0L

    /** The same, in the engine's own folder, so the next start knows of an install that was cut off. */
    private val running = Running(File(STATE, "installing"))
    private fun dropProgress() { appDir("files")?.use { try { Os.remove(path(it) + "/$PROGRESS") } catch (_: Exception) {} } }

    /** How far the install is, for the page: its request, the percent, and the minutes left once that can be said. */
    private fun tellProgress(percent: Int) {
        val id = installing ?: return
        try {
            val left = Progress.minutesLeft(percent, (System.nanoTime() - installingSince) / 1_000_000)
            putForApp(PROGRESS, Json.write(linkedMapOf("id" to id, "percent" to percent.toLong(), "minutes_left" to left?.toLong())).toByteArray(), sync = false)
        } catch (e: Exception) { log("progress: ${e.message}") }
    }

    private fun publish(engine: Engine, handled: String? = null, error: String? = null) {
        val status = LinkedHashMap(engine.status(handled, error))
        installCheck()?.let { status["install_check"] = it }
        unwellNote()?.let { status["unwell"] = it }
        putForApp("status.json", Json.write(status).toByteArray())
    }

    /**
     * Writes a file where the app reads it, as the app's own file. The file is made new in the app's folder
     * (O_EXCL: a link or anything else already under that name makes the open fail, it is never followed), given its
     * owner and label through the open file, and renamed into place. It cannot be made in the engine's own folder and
     * moved over: the two folders are encrypted with different keys, and the kernel refuses that move (EXDEV).
     */
    private fun putForApp(name: String, bytes: ByteArray, sync: Boolean = true) {
        val home = appDir() ?: return
        val files = appDir("files")
        try {
            if (files == null) return
            val tmp = path(files) + "/$name.tmp"
            try { Os.remove(tmp) } catch (_: Exception) {}
            val fd = Os.open(tmp, OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 384)
            try {
                val owner = Os.fstat(home.fileDescriptor)
                Os.fchown(fd, owner.st_uid, owner.st_gid)
                Os.fchmod(fd, 384)                                                // 0600
                ParcelFileDescriptor.dup(fd).use { Os.setxattr(path(it), "security.selinux", Os.getxattr(path(home), "security.selinux"), 0) }
                var at = 0
                while (at < bytes.size) at += Os.write(fd, bytes, at, bytes.size - at)
                if (sync) Os.fsync(fd)
            } finally {
                Os.close(fd)
            }
            Os.rename(tmp, path(files) + "/$name")
        } finally {
            files?.close(); home.close()
        }
    }

    // The app owns everything below its storage folder and could put a link where a folder or a file is expected.
    // So each step is opened by itself with O_NOFOLLOW, and the next is reached through the open folder, never by
    // walking the names again.

    /** A folder below the app's storage, or null when it is missing or not a plain folder. */
    private fun appDir(vararg below: String): ParcelFileDescriptor? {
        var dir = openDir(HOME) ?: return null
        for (name in below) {
            val next = openDir(path(dir) + "/" + name)
            dir.close()
            dir = next ?: return null
        }
        return dir
    }

    // O_NONBLOCK: a pipe left under one of these names would otherwise hold the open, and the engine, forever.
    private val OPEN = OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC

    private fun openDir(path: String): ParcelFileDescriptor? = try {
        val fd = Os.open(path, OPEN, 0)
        try { if (OsConstants.S_ISDIR(Os.fstat(fd).st_mode)) ParcelFileDescriptor.dup(fd) else null } finally { Os.close(fd) }
    } catch (_: Exception) { null }

    private fun path(dir: ParcelFileDescriptor) = "/proc/self/fd/${dir.fd}"

    /** A plain file in an open folder of the app's, as something the engine can copy from. */
    private fun source(dir: ParcelFileDescriptor, name: String): Engine.Source = try {
        val fd = Os.open(path(dir) + "/" + name, OPEN, 0)
        val st = Os.fstat(fd)
        if (OsConstants.S_ISREG(st.st_mode)) Engine.Source(st.st_size) { FileInputStream(fd) }
        else { Os.close(fd); Engine.Source(-1) { throw java.io.FileNotFoundException(name) } }
    } catch (_: Exception) { Engine.Source(-1) { throw java.io.FileNotFoundException(name) } }

    /**
     * The USB staging folder /data/local/tmp/bookedos-staging/<id> (Staging), opened step by step without following
     * a link: the shell user owns it and could put one anywhere. Null when it is missing or not a plain folder.
     */
    private fun stagingDir(id: String): ParcelFileDescriptor? {
        var dir = openDir(Staging.ROOT.substringBeforeLast('/')) ?: return null
        for (name in listOf(Staging.ROOT.substringAfterLast('/'), id)) {
            val next = openDir(path(dir) + "/" + name)
            dir.close()
            dir = next ?: return null
        }
        return dir
    }

    /** After a staged update went in: its files are no longer needed (removed through the open folder, never by walking names). */
    private fun clearStaging(dir: ParcelFileDescriptor) {
        for (name in File(path(dir)).list() ?: emptyArray()) {
            if (name == Staging.KEYS || name == Staging.FEED || name.startsWith("chunk-")) try { Os.remove(path(dir) + "/" + name) } catch (_: Exception) {}
        }
    }

    /** Whether the system that just started is one to keep: core Health, asked with this device's own commands. */
    private fun healthy(firstStart: Boolean = false): Boolean {
        // a development device: a test of the undo marks the start as not well, in the engine's own folder
        if (File(DEV, "unwell").exists()) return verdict("marked not well for a test")
        val why = Health({ exec("/system/bin/getprop", it).second }, { exec("/system/bin/pidof", it).second },
            { c -> exec(*c.toTypedArray()).let { (code, out) -> if (code == 0) out else null } }, { Thread.sleep(it) }, SETTLE_MS, firstStart = firstStart).problem()
        return why == null || verdict(why)
    }

    /** Why the last health check of this run said no. */
    private var unwell: String? = null

    /** Kept for the Updates page too: after an update is undone it says what the start was missing. */
    private fun verdict(why: String): Boolean {
        log("not well: $why")
        unwell = why
        try { File(STATE, "unwell.json").writeText(Json.write(mapOf("why" to why))) } catch (_: Exception) {}
        return false
    }

    private fun restart() {
        log("restarting")
        exec("/system/bin/sync")
        exec("/system/bin/svc", "power", "reboot")
        Thread.sleep(20_000)
        exec("/system/bin/setprop", "sys.powerctl", "reboot")                      // the framework did not: init does
    }

    /**
     * The image's channel (channel.json: the one update list). The development override (dev/channel.json, which
     * only root can write: any address, a test root key) comes first, but only while the persistent rooted debugging
     * setting is on (DevSwitch), whether or not adbd runs as root at that moment; with it off the override is ignored.
     */
    private fun channel(): Channel? {
        val baked = Channel.parse(readMap(File("$ETC/channel.json")))
        val devFile = readMap(File(DEV, "channel.json")) ?: return baked
        val conf = DevSwitch.CONF.map { File(it) }.firstOrNull { it.isFile }
        if (!DevSwitch.rootedDebuggingOn(try { conf?.readText() } catch (_: Exception) { null })) {
            log("the development channel is ignored: rooted debugging is off")
            return baked
        }
        return Channel.parse(devFile, dev = true, fallback = baked) ?: run { log("the development channel cannot be read"); baked }
    }

    /** The root keys: the image's (keys/root*.pem), or under the development override its test key only. */
    private fun roots(channel: Channel?): List<PublicKey> {
        if (channel?.dev == true) return listOfNotNull(channel.key?.let { try { Verifier.publicKey(it.toByteArray()) } catch (e: Exception) { log("the development key cannot be read"); null } })
        val out = ArrayList<PublicKey>()
        File("$ETC/keys").listFiles { f -> f.name.startsWith("root") && f.name.endsWith(".pem") }?.sortedBy { it.name }?.forEach { f ->
            try { out.add(Verifier.publicKey(f.readBytes())) } catch (e: Exception) { log("key ${f.name} cannot be read") }
        }
        return out
    }

    @Suppress("UNCHECKED_CAST")
    private fun readMap(f: File): Map<String, Any?>? = try {
        if (f.isFile) Json.parse(f.readText()) as? Map<String, Any?> else null
    } catch (_: Exception) { null }

    private fun rootIsReadOnly(): Boolean =
        File("/proc/mounts").readLines().map { it.split(' ') }.lastOrNull { it.size > 3 && it[1] == "/" }?.get(3)?.split(',')?.contains("ro") ?: false

    private fun exec(vararg command: String): Pair<Int, String> = execFor(EXEC_MS, *command)

    private fun execFor(limitMs: Long, vararg command: String): Pair<Int, String> = try {
        // a command that never ends (a hung package service) must not hold the engine and its lock for ever
        val p = ProcessBuilder(*command).redirectErrorStream(true).start()
        var out = ""
        val reader = Thread { out = try { p.inputStream.bufferedReader().readText().trim() } catch (_: Exception) { "" } }.apply { isDaemon = true; start() }
        if (p.waitFor(limitMs, java.util.concurrent.TimeUnit.MILLISECONDS)) { reader.join(2000); p.exitValue() to out }
        else { p.destroyForcibly(); log("no answer in time: ${command.joinToString(" ")}"); -1 to "" }
    } catch (e: Exception) { -1 to "" }

    private fun log(line: String) {
        try {
            val f = File(STATE, "engine.log")
            if (f.length() > 262144) f.writeText("")
            f.appendText("${Instant.now().truncatedTo(ChronoUnit.SECONDS)} $line\n")
        } catch (_: Exception) {}
        System.err.println("bookedos-engine: $line")
    }
}
