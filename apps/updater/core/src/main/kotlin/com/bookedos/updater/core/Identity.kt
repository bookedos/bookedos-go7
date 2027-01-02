// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.updater.core

/**
 * /system/etc/bookedos/version.json: what is installed, written by the image recipe and carried forward by every patch.
 *
 * Schema 2 (the v2 identity contract, docs/specs/UPDATES.md): name, build, base, device, plus device_id, variant and
 * channel_family. The app and the root engine read the same file; a feed is only ever taken when its device_id and
 * variant are this device's, and a feed's name must start with the channel family. A patch changes only name and
 * build: base stays the image's, since patches are cumulative since the base image and picked by exact base equality.
 * A file without the v2 fields (images before 1.0.1) still parses, so the page can show the version, but it takes no
 * update.
 */
data class Version(
    val name: String,
    val build: Long,
    val base: String,
    val device: String,
    val deviceId: String? = null,
    val variant: String? = null,
    val channelFamily: String? = null,
) {
    /** True when the file carries the whole v2 identity. */
    val v2: Boolean get() = deviceId != null && variant != null && channelFamily != null

    fun installed(hasSpare: Boolean = false) = Installed(build, base, device, hasSpare = hasSpare)

    fun map(): Map<String, Any?> {
        val m = linkedMapOf<String, Any?>()
        if (v2) m["schema"] = SCHEMA
        m["name"] = name; m["build"] = build; m["base"] = base; m["device"] = device
        if (v2) { m["device_id"] = deviceId; m["variant"] = variant; m["channel_family"] = channelFamily }
        return m
    }

    companion object {
        const val PATH = "/system/etc/bookedos/version.json"
        const val SCHEMA = 2L
        /** device_id, variant and channel_family: lower case words joined by "-". */
        val ID = Regex("[a-z0-9][a-z0-9-]{0,31}")

        fun parse(text: String): Version {
            val f = Fields.of(Json.parse(text), "version")
            val name = f.string("name"); val build = f.long("build"); val base = f.string("base"); val device = f.string("device")
            val schema = f.longOr("schema", 1)
            if (schema < SCHEMA) return Version(name, build, base, device)
            // a newer schema keeps the v2 fields: what is not understood is left alone, what is needed must be right
            val deviceId = f.string("device_id"); val variant = f.string("variant"); val family = f.string("channel_family")
            for ((k, v) in listOf("device_id" to deviceId, "variant" to variant, "channel_family" to family))
                if (!ID.matches(v)) throw JsonException("version: bad $k")
            return Version(name, build, base, device, deviceId, variant, family)
        }
    }
}

/**
 * Where this device gets its updates. The image bakes [url] (https://ota.bookedos.dev/v2), the feeds it may follow
 * ([feeds]) and the one it does ([defaultFeed]). Since 2027-01-02 the image bakes one, and nobody is asked to pick.
 * [dev] marks the development override (any address, a test root [key]), which only root can write and the engine honours only while rooted debugging is on (DevSwitch).
 *
 * Layout: <url>/keys.json, <url>/<device_id>/<variant>/<feed>.json, payloads relative to the feed's folder.
 */
data class Channel(
    val url: String,
    val feeds: List<String>,
    val defaultFeed: String,
    val dev: Boolean = false,
    /** The development override's root key (PEM); null for the image's own channel. */
    val key: String? = null,
) {
    private val base get() = url.trimEnd('/')

    fun keysUrl() = "$base/keys.json"
    fun feedDir(v: Version) = "$base/${v.deviceId}/${v.variant}"
    fun feedUrl(v: Version, feed: String) = "${feedDir(v)}/$feed.json"
    fun payloadUrl(v: Version, r: Release) = "${feedDir(v)}/${r.payload}"

    /** The feed the person picked, when it is one of this channel's; else the default. */
    fun pick(selected: String?): String = selected?.takeIf { it in feeds } ?: defaultFeed

    /** Every feed name must belong to the device's channel family ("go7-lineage-stable" for "go7-lineage"). */
    fun fits(v: Version): Boolean = v.v2 && feeds.all { it.startsWith(v.channelFamily + "-") }

    fun map(): Map<String, Any?> = linkedMapOf("url" to url, "feeds" to feeds, "default" to defaultFeed, "dev" to dev, "key" to key)

    companion object {
        const val PATH = "/system/etc/bookedos/channel.json"
        const val SCHEMA = 2L
        private val FEED = Regex("[a-z0-9][a-z0-9-]{0,63}")

        /**
         * The baked channel.json ({"schema":2,"url","feeds","default"}) or, with [dev], the override
         * ({"schema":2,"url","key", "feeds"?, "default"?}; without feeds it follows the baked ones, [fallback]).
         * Null when it is not a usable schema 2 file. Fields not understood are left alone.
         */
        @Suppress("UNCHECKED_CAST")
        fun parse(m: Map<String, Any?>?, dev: Boolean = false, fallback: Channel? = null): Channel? = try {
            if (m == null || (m["schema"] as? Long ?: 0) < SCHEMA) null else {
                val url = m["url"] as String
                if (!Fetch.allowed(url)) null else {
                    val feeds = (m["feeds"] as? List<Any?>)?.map { it as String } ?: fallback?.feeds ?: emptyList()
                    val default = m["default"] as? String ?: fallback?.defaultFeed?.takeIf { it in feeds } ?: feeds.firstOrNull()
                    val key = if (dev) m["key"] as String else null
                    if (feeds.isEmpty() || default == null || default !in feeds || feeds.any { !FEED.matches(it) } || feeds.toSet().size != feeds.size) null
                    else Channel(url, feeds, default, dev, key)
                }
            }
        } catch (_: Exception) { null }

        /** The channel as the engine's status gives it ([map]). */
        @Suppress("UNCHECKED_CAST")
        fun fromStatus(m: Map<String, Any?>?): Channel? = try {
            if (m == null) null else Channel(m["url"] as String, (m["feeds"] as List<Any?>).map { it as String }, m["default"] as String, m["dev"] == true, m["key"] as? String)
        } catch (_: Exception) { null }
    }
}

/**
 * The persistent "rooted debugging" setting (E-Ink Settings' toggle, adb_root=1 in its epd.conf). The development
 * override is honoured only while it is on, whether or not adbd runs as root at that moment: the adb reverse
 * rehearsal needs adbd unrooted (tools/updates-test-channel.sh adds adb_root=-1 to epd.override for that, which is not
 * the persistent setting and is not read here). Fail closed: no file, no key, or any value but 1 means off. The
 * display daemon itself treats a missing key as on; a release image seeds adb_root=0.
 */
object DevSwitch {
    /**
     * The settings app's file first, then the adb-editable fallback, the order the display daemon reads them in. The
     * app's folder is the one under its BookedOS package id (the rename of the public release plan, section 2, which
     * lands before the image this updater ships in); on an older image the override simply stays off.
     */
    val CONF = listOf("/data/user_de/0/com.bookedos.epdsettings/files/epd.conf", "/data/local/onyx/epd.conf")

    fun rootedDebuggingOn(confText: String?): Boolean {
        if (confText == null) return false
        var on = false
        for (line in confText.lines()) {
            val t = line.trim()
            if (t.startsWith("adb_root=")) on = t.removePrefix("adb_root=").trim() == "1"
        }
        return on
    }
}
