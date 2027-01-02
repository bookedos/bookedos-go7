// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater.core

import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.PublicKey

/**
 * The app's side of an update: fetch the key list and the feed, check them, pick what this device can take,
 * download the payload. Plain java.net, no account and no device id: every request is a GET of a static file.
 * The engine checks all of it again as root before anything is installed, so this side decides nothing.
 */
object Fetch {
    class Failed(message: String, cause: Throwable? = null) : Exception(message, cause)

    /** https everywhere; plain http only to this device itself (the test channel through adb reverse). */
    fun allowed(url: String): Boolean {
        val u = try { URL(url) } catch (_: Exception) { return false }
        return when (u.protocol) {
            "https" -> u.host.isNotEmpty()
            "http" -> u.host == "127.0.0.1" || u.host == "localhost"
            else -> false
        }
    }

    private fun open(url: String, range: Long = 0): HttpURLConnection {
        if (!allowed(url)) throw Failed("The update address is not allowed")
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 30000
        c.useCaches = false
        c.instanceFollowRedirects = true
        c.setRequestProperty("Accept-Encoding", "identity")
        if (range > 0) c.setRequestProperty("Range", "bytes=$range-")
        return c
    }

    /** A small file, whole. Fails when it is larger than [max]. */
    fun bytes(url: String, max: Int): ByteArray {
        val c = open(url)
        try {
            val code = c.responseCode
            if (code != 200) throw Failed("The update server answered $code")
            c.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > max) throw Failed("The update list is too large")
                }
                return out.toByteArray()
            }
        } catch (e: java.io.IOException) {
            throw Failed("The update server could not be reached", e)
        } finally {
            c.disconnect()
        }
    }

    /**
     * A large file into [dst]. What an earlier, interrupted download left in [dst].part is kept and continued.
     * The result is only moved to [dst] when its size and SHA-256 are the ones the signed feed names.
     */
    fun file(url: String, dst: File, size: Long, sha256: String, progress: (Long) -> Unit = {}, cancelled: () -> Boolean = { false }) {
        if (dst.isFile && dst.length() == size && Bytes.sha256Hex(dst) == sha256) return
        dst.delete()
        val part = File(dst.path + ".part")
        if (part.length() > size) part.delete()
        var have = if (part.isFile) part.length() else 0
        if (have < size) {
            val c = open(url, have)
            try {
                val code = c.responseCode
                if (code == 200) have = 0                       // the server sent the whole file again
                else if (code != 206) throw Failed("The update server answered $code")
                c.inputStream.use { input ->
                    FileOutputStream(part, have > 0).use { out ->
                        val buf = ByteArray(1 shl 16)
                        while (true) {
                            if (cancelled()) throw Failed("Stopped")
                            val n = input.read(buf)
                            if (n < 0) break
                            if (have + n > size) throw Failed("The update is larger than the update list says")
                            out.write(buf, 0, n)
                            have += n
                            progress(have)
                        }
                        out.fd.sync()
                    }
                }
            } catch (e: java.io.IOException) {
                throw Failed("The download stopped; it will go on from where it was", e)
            } finally {
                c.disconnect()
            }
        }
        if (have != size) throw Failed("The download stopped; it will go on from where it was")
        if (Bytes.sha256Hex(part) != sha256) {
            part.delete()
            throw Failed("The downloaded update does not match the update list")
        }
        if (!part.renameTo(dst)) throw Failed("The update could not be saved")
    }

    private const val STOPPED = "The download stopped"
    private const val ROOM_MIN = 8L shl 20

    /**
     * [file], kept going: a connection that drops part way (it happened at 82% of 940 MB on Wi-Fi, 2026-12-05) is
     * opened again from the byte it reached, without a tap. Gives up after [tries] attempts in a row that brought
     * nothing new; an attempt that brought bytes starts the count again. Every other failure is passed on at once.
     */
    fun fileKeptGoing(url: String, dst: File, size: Long, sha256: String, progress: (Long) -> Unit = {}, cancelled: () -> Boolean = { false },
                      tries: Int = 6, pause: (Long) -> Unit = { Thread.sleep(it) }) {
        val part = File(dst.path + ".part")
        var left = tries
        var best = if (part.isFile && part.length() <= size) part.length() else 0      // the furthest any attempt got: only passing it counts as new
        while (true) {
            try { file(url, dst, size, sha256, progress, cancelled); return } catch (e: Failed) {
                if (e.message?.startsWith(STOPPED) != true) throw e
                val have = if (part.isFile) part.length() else 0
                // a full disk looks like a dropped connection from here; trying again cannot help
                val room = (dst.parentFile ?: File(".")).usableSpace
                if (room < minOf(size - have, ROOM_MIN)) throw Failed("Not enough free space to download the update", e)
                if (have > best) { best = have; left = tries } else left--
                if (left <= 0 || cancelled()) throw e
                pause(minOf(30_000L, 2_000L * (tries - left + 1)))
            }
        }
    }
}

/**
 * One check, as the app does it: the key list, then the feed the person picked (Stable or Beta), both checked
 * (Trust), then the newest release this device can take. The bytes are kept for the engine, which checks them again.
 */
class UpdateCheck(
    private val channel: Channel,
    private val roots: List<PublicKey>,
    /** The image's own first key list (/system/etc/bookedos/keys.json), or null. */
    private val bakedKeys: ByteArray? = null,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    class Found(val verified: Verified, val offer: Release?) {
        val keysBytes: ByteArray get() = verified.keysBytes
        val feedBytes: ByteArray get() = verified.feedBytes
        val feed: Feed get() = verified.feed
    }

    fun payloadUrl(v: Version, r: Release) = channel.payloadUrl(v, r)

    fun run(version: Version, hasSpare: Boolean, feed: String, floors: Floors): Found {
        if (roots.isEmpty()) throw Fetch.Failed("No update key is on this device")
        if (!version.v2) throw Fetch.Failed("This device's version file has no update identity")
        if (feed !in channel.feeds) throw Fetch.Failed("The update list is not the one for this device")
        val keys = Fetch.bytes(channel.keysUrl(), Envelope.MAX.toInt())
        val feedBytes = Fetch.bytes(channel.feedUrl(version, feed), Envelope.MAX.toInt())
        val v = try { Trust.check(keys, feedBytes, roots, version, channel, floors, nowMs(), feed, bakedKeys) }
            catch (u: Untrusted) { throw Fetch.Failed(u.message ?: "The update list cannot be trusted") }
        return Found(v, Selector.pick(version.installed(hasSpare), v.feed))
    }
}
