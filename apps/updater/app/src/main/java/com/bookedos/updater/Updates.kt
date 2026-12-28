// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater

import android.content.Context
import android.os.BatteryManager
import com.bookedos.updater.core.Channel
import com.bookedos.updater.core.Feed
import com.bookedos.updater.core.Fetch
import com.bookedos.updater.core.Floors
import com.bookedos.updater.core.Json
import com.bookedos.updater.core.Notice
import com.bookedos.updater.core.Offer
import com.bookedos.updater.core.Release
import com.bookedos.updater.core.Selector
import com.bookedos.updater.core.Trust
import com.bookedos.updater.core.UpdateCheck
import com.bookedos.updater.core.Verifier
import com.bookedos.updater.core.Version
import java.io.File
import java.io.FileOutputStream
import java.security.PublicKey
import java.util.UUID

/**
 * The app's side of updates: what the engine last said (status.json), what the picked feed offers, the download.
 * Everything lives in device-protected storage, where the engine (root) reads the downloads and writes the status.
 * This side only shows and fetches; the engine checks every byte again before it installs. After every check that
 * passed, the key list and the feed are handed to the engine ("observe") so its root-owned floors move up, also when
 * the feed offers nothing.
 */
class Updates(context: Context) {
    private val store = context.applicationContext.createDeviceProtectedStorageContext()
    private val files: File = store.filesDir
    private val downloads = File(files, "updates")
    private val prefs = store.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val battery = context.applicationContext.getSystemService(BatteryManager::class.java)

    init {
        // The app makes its own folders: the engine never creates or changes anything in here but status.json.
        File(files, "requests").mkdirs()
        downloads.mkdirs()
    }

    /** What the engine last published, or null when it has not yet. */
    @Suppress("UNCHECKED_CAST")
    fun status(): Map<String, Any?>? = try {
        File(files, "status.json").takeIf { it.isFile }?.let { Json.parse(it.readText()) as? Map<String, Any?> }
    } catch (_: Exception) { null }

    /** Leaves a request for the engine. Returns its id; the engine's next status names it in "handled". */
    fun request(action: String, id: String = newId(), extra: Map<String, Any?> = emptyMap()): String {
        val dir = File(files, "requests")
        // written beside the folder and moved in: the engine wakes on a file arriving, and never sees half of one
        val tmp = File(files, "request-$id.tmp")
        FileOutputStream(tmp).use { it.write(Json.write(linkedMapOf<String, Any?>("id" to id, "action" to action) + extra).toByteArray()); it.fd.sync() }
        if (!dir.isDirectory || !tmp.renameTo(File(dir, "$id.json"))) { tmp.delete(); throw Fetch.Failed("The update service is not running yet. Restart the device, then try again.") }
        return id
    }

    /** A request id, made before the request when the app must note it first (Pending). */
    fun newId(): String = UUID.randomUUID().toString()

    /** pending.json: the install or restart in flight (Pending). */
    val pendingFile: File get() = File(files, "pending.json")

    /** What the engine says of the install asked for as [id]: the percent, and the minutes left when it can tell. */
    @Suppress("UNCHECKED_CAST")
    fun progress(id: String): Pair<Int, Int?>? = try {
        val m = Json.parse(File(files, "progress.json").readText()) as Map<String, Any?>
        if (m["id"] != id) null else (m["percent"] as Long).toInt().coerceIn(0, 99) to (m["minutes_left"] as? Long)?.toInt()
    } catch (_: Exception) { null }

    @Suppress("UNCHECKED_CAST")
    private fun map(status: Map<String, Any?>?, key: String): Map<String, Any?>? = status?.get(key) as? Map<String, Any?>

    /** The running version: the engine's word when there is one, else the version file itself. */
    fun version(status: Map<String, Any?>? = status()): Version? {
        map(status, "installed")?.let { m -> try { return Version.parse(Json.write(m)) } catch (_: Exception) {} }
        return try { Version.parse(File(Version.PATH).readText()) } catch (_: Exception) { null }
    }

    /** The engine's channel (it knows whether the development override is honoured), else the image's own. */
    fun channel(status: Map<String, Any?>? = status()): Channel? =
        Channel.fromStatus(map(status, "channel")) ?: try { @Suppress("UNCHECKED_CAST") Channel.parse(Json.parse(File(Channel.PATH).readText()) as? Map<String, Any?>) } catch (_: Exception) { null }

    /** The root keys: the image's, or the development override's test key. */
    private fun roots(channel: Channel): List<PublicKey> {
        if (channel.dev) return listOfNotNull(channel.key?.let { try { Verifier.publicKey(it.toByteArray()) } catch (_: Exception) { null } })
        val out = ArrayList<PublicKey>()
        File("$ETC/keys").listFiles { f -> f.name.startsWith("root") && f.name.endsWith(".pem") }?.sortedBy { it.name }?.forEach { f -> try { out.add(Verifier.publicKey(f.readBytes())) } catch (_: Exception) {} }
        return out
    }

    private fun bakedKeys(channel: Channel): ByteArray? = if (channel.dev) null else try { File("$ETC/keys.json").readBytes() } catch (_: Exception) { null }

    private fun floors(status: Map<String, Any?>?): Floors = Floors.of(map(status, "floors"))

    /** The feed the person picked (Stable or Beta), one of the image's; the default until they pick. */
    fun feed(channel: Channel?): String? = channel?.pick(prefs.getString("feed", null))

    /** Picks another of the channel's feeds. What the old one offered is dropped; the next check asks the new one. */
    fun selectFeed(name: String) {
        val channel = channel() ?: return
        if (name !in channel.feeds || name == feed(channel)) return
        prefs.edit().putString("feed", name).putLong("checked_at", 0).apply()
        for (f in listOf("keys.json", "feed.json", "payload", "payload.part")) File(downloads, f).delete()
    }

    /** Asks the picked feed. The key list and feed are kept for the engine. Returns the release to offer, or null. */
    fun check(): Release? {
        val status = status()
        val channel = channel(status) ?: throw Fetch.Failed("No update channel is set on this device")
        val version = version(status) ?: throw Fetch.Failed("This device has no version file")
        val found = UpdateCheck(channel, roots(channel), bakedKeys(channel)).run(version, hasSpare(status), feed(channel)!!, floors(status))
        downloads.mkdirs()
        put(File(downloads, "keys.json"), found.keysBytes)
        put(File(downloads, "feed.json"), found.feedBytes)
        prefs.edit().putLong("checked_at", System.currentTimeMillis()).apply()
        if (found.offer == null) { File(downloads, "payload").delete(); File(downloads, "payload.part").delete() }
        // the root engine checks the same bytes and moves its floors up (a withdrawal counts too)
        try { request("observe") } catch (_: Exception) {}
        return found.offer
    }

    /** The feed the last check kept, checked again (no network), and the release it offers. Null when there is none. */
    private fun kept(): Pair<Feed, Release?>? = try {
        val status = status()
        val channel = channel(status)
        val version = version(status)
        val k = File(downloads, "keys.json"); val f = File(downloads, "feed.json")
        if (channel == null || version == null || !k.isFile || !f.isFile) null
        else Trust.check(k.readBytes(), f.readBytes(), roots(channel), version, channel, floors(status), System.currentTimeMillis(), feed(channel), bakedKeys(channel))
            .let { it.feed to Selector.pick(version.installed(hasSpare(status)), it.feed) }
    } catch (_: Exception) { null }

    /** The release the last check found, from the kept feed, checked again; no network. */
    fun offered(): Release? = kept()?.second

    /** The USB handoff's answer about the kept offer (Offer.reply); null when no check has been kept. */
    fun offerReply(): Map<String, Any?>? {
        val status = status()
        val channel = channel(status) ?: return null
        val version = version(status) ?: return null
        val (feed, release) = kept() ?: return null
        return Offer.reply(channel, version, feed, release)
    }

    /** Whether super has the spare system partition (the engine reads the table as root and says so in its status). */
    private fun hasSpare(status: Map<String, Any?>?): Boolean = status?.get("has_spare") == true

    /** The one line worth telling while the page is closed (the Quick Panel's row), or null. */
    fun notice(): String? {
        val status = status()
        return Notice.line(status, if (status?.get("rolled_back") == null && status?.get("state") != "restart") offered()?.name else null)
    }

    fun download(release: Release, progress: (Long) -> Unit) {
        val status = status()
        val channel = channel(status) ?: throw Fetch.Failed("No update channel is set on this device")
        val version = version(status) ?: throw Fetch.Failed("This device has no version file")
        downloads.mkdirs()
        Fetch.fileKeptGoing(channel.payloadUrl(version, release), File(downloads, "payload"), release.size, release.sha256, progress)
    }

    /** An install wants 30% of battery or a charger, so the device does not go dark half way through. */
    fun enoughPower(): Boolean {
        val level = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100
        return level >= 30 || battery?.isCharging == true
    }

    val checkedAt: Long get() = prefs.getLong("checked_at", 0)

    /** The build the person was last told is available, so one release is announced once. */
    var announcedBuild: Long
        get() = prefs.getLong("announced_build", 0)
        set(v) { prefs.edit().putLong("announced_build", v).apply() }

    /** The time stamp of the last history entry the person was told about. */
    var toldHistoryAt: String
        get() = prefs.getString("told_history_at", "") ?: ""
        set(v) { prefs.edit().putString("told_history_at", v).apply() }

    private fun put(f: File, bytes: ByteArray) {
        val tmp = File(f.path + ".tmp")
        FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
        tmp.renameTo(f)
    }

    companion object {
        private const val ETC = "/system/etc/bookedos"
    }
}
