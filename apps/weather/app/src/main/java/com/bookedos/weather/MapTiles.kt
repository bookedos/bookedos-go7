// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.weather

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import com.bookedos.weather.core.map.Mvt
import java.io.File
import java.util.concurrent.Executors

/**
 * The map's data: OpenStreetMap vector tiles from OpenFreeMap (openfreemap.org: free, no key, no account), fetched only
 * while the Add a place map is on screen, kept on disk for 30 days and read into memory once. The tile address comes
 * from OpenFreeMap's index (its data version changes weekly), with the last known one as the fallback.
 */
object MapTiles {
    private const val INDEX = "https://tiles.openfreemap.org/planet"
    private const val FALLBACK = "https://tiles.openfreemap.org/planet/20261115_080022_pt/{z}/{x}/{y}.pbf"
    private const val KEEP_MS = 30L * 24 * 3600 * 1000
    const val MAX_ZOOM = 14

    @Volatile private var template: String? = null
    /** Where tile bytes come from; the tests put a refusal here so they never reach the internet. */
    @Volatile var fetch: (String) -> ByteArray = { Http.bytes(it, "application/vnd.mapbox-vector-tile") }
    private val pool = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())
    private val mem = LruCache<String, Map<String, Mvt.Layer>>(24)
    /** Tiles on their way, each with everyone waiting for it (a page redrawn mid-fetch waits on the same fetch). */
    private val pending = HashMap<String, MutableList<() -> Unit>>()
    /** Tiles that could not be had, each with everyone to tell when it may be asked for again. */
    private val failed = HashMap<String, MutableList<() -> Unit>>()
    const val RETRY_MS = 60_000L

    /**
     * A tile already in memory, or null; when null it is fetched (or read from disk) and [ready] runs on arrival. A tile
     * that fails is left alone for a minute, then [ready] runs all the same: a map still on the screen draws again and so
     * asks again. Until 2026-12-28 nobody was told, and the spot stayed blank until the map was moved.
     */
    fun get(ctx: Context, z: Int, x: Int, y: Int, ready: () -> Unit): Map<String, Mvt.Layer>? {
        val key = "$z-$x-$y"
        mem.get(key)?.let { return it }
        synchronized(pending) {
            pending[key]?.let { it += ready; return null }
            failed[key]?.let { if (ready !in it) it += ready; return null }
            pending[key] = mutableListOf(ready)
        }
        val dir = File(ctx.cacheDir, "maptiles")
        pool.execute {
            val layers = runCatching {
                val f = File(dir, "$key.pbf")
                val bytes = if (f.exists() && System.currentTimeMillis() - f.lastModified() < KEEP_MS) f.readBytes() else {
                    val b = fetch(url(z, x, y))
                    // kept for next time when there is room: on a full storage the map is drawn from what came all the same
                    val tmp = File(dir, "$key.tmp")
                    runCatching { dir.mkdirs(); tmp.writeBytes(b); tmp.renameTo(f); trim(dir) }.onFailure { tmp.delete() }
                    b
                }
                Mvt.read(bytes)
            }.getOrNull()
            if (layers != null) mem.put(key, layers)
            val waiting = synchronized(pending) { pending.remove(key).orEmpty().also { if (layers == null) failed[key] = it.distinct().toMutableList() } }
            if (layers != null) main.post { waiting.forEach { it() } }
            else main.postDelayed({ synchronized(pending) { failed.remove(key) }?.forEach { it() } }, RETRY_MS)
        }
        return null
    }

    private fun url(z: Int, x: Int, y: Int): String {
        val t = template ?: runCatching {
            val j = org.json.JSONObject(String(fetch(INDEX), Charsets.UTF_8))
            j.getJSONArray("tiles").getString(0).takeIf { it.startsWith("https://tiles.openfreemap.org/") }
        }.getOrNull()?.also { template = it } ?: FALLBACK
        return t.replace("{z}", "$z").replace("{x}", "$x").replace("{y}", "$y")
    }

    /** Old tiles go; the folder stays under about 40 MB. */
    private fun trim(dir: File) {
        val files = dir.listFiles()?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        val now = System.currentTimeMillis()
        for (f in files) {
            if (now - f.lastModified() > KEEP_MS || total > 40L * 1024 * 1024) { total -= f.length(); f.delete() } else break
        }
    }
}
