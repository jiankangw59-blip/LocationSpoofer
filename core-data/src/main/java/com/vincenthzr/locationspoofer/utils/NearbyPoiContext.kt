package com.vincenthzr.locationspoofer.utils

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import kotlin.math.round

/** Compact nearby venue context used to fuse real local business/building context with OUI heuristics. */
data class NearbyPoiHint(
    val title: String,
    val typeDes: String = "",
    val typeCode: String = "",
    val distanceMeters: Int = 0
)

/**
 * Pure-JVM atomic file + memory cache for nearby POI hints keyed by ~110m GCJ-02 grid.
 * Prevents repeated map SDK POI queries when toggling or fine-tuning nearby coordinates.
 */
class NearbyPoiCache(
    private val file: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val emptyTtlMillis: Long = DEFAULT_EMPTY_TTL_MILLIS,
    private val maxGrids: Int = DEFAULT_MAX_GRIDS
) {
    private data class Entry(val fetchedAt: Long, val pois: List<NearbyPoiHint>)

    private val lock = Any()
    private var loaded = false
    private val entries = LinkedHashMap<String, Entry>()

    fun peek(lat: Double, lng: Double, now: Long = clock()): List<NearbyPoiHint>? {
        val key = gridKey(lat, lng) ?: return null
        synchronized(lock) {
            ensureLoadedLocked()
            val entry = entries[key] ?: return null
            val effectiveTtl = if (entry.pois.isEmpty()) emptyTtlMillis else ttlMillis
            val age = now - entry.fetchedAt
            if (age < 0L || age > effectiveTtl) {
                entries.remove(key)
                return null
            }
            return entry.pois
        }
    }

    fun put(lat: Double, lng: Double, pois: List<NearbyPoiHint>, now: Long = clock()) {
        val key = gridKey(lat, lng) ?: return
        val sanitized = pois.mapNotNull { poi ->
            val title = poi.title.trim()
            if (title.isEmpty()) null else poi.copy(
                title = title.take(64),
                typeDes = poi.typeDes.trim().take(64),
                typeCode = poi.typeCode.trim().take(16),
                distanceMeters = poi.distanceMeters.coerceAtLeast(0)
            )
        }.take(24)
        synchronized(lock) {
            ensureLoadedLocked()
            entries.remove(key)
            entries[key] = Entry(now, sanitized)
            pruneLocked(now)
            persistLocked()
        }
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        if (!file.isFile) return
        runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            if (root.optInt("version", 0) != 1) return
            val map = root.optJSONObject("grids") ?: return
            val keys = map.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val obj = map.optJSONObject(key) ?: continue
                val fetchedAt = obj.optLong("fetched_at", 0L)
                if (fetchedAt <= 0L) continue
                val arr = obj.optJSONArray("pois") ?: JSONArray()
                val list = ArrayList<NearbyPoiHint>(arr.length())
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val title = item.optString("t", "").trim()
                    if (title.isEmpty()) continue
                    list.add(
                        NearbyPoiHint(
                            title = title,
                            typeDes = item.optString("d", ""),
                            typeCode = item.optString("c", ""),
                            distanceMeters = item.optInt("m", 0)
                        )
                    )
                }
                entries[key] = Entry(fetchedAt, list)
            }
        }
    }

    private fun pruneLocked(now: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val e = iterator.next().value
            val limit = if (e.pois.isEmpty()) emptyTtlMillis else ttlMillis
            if (now - e.fetchedAt > limit || now < e.fetchedAt) {
                iterator.remove()
            }
        }
        while (entries.size > maxGrids) {
            val oldest = entries.keys.firstOrNull() ?: break
            entries.remove(oldest)
        }
    }

    private fun persistLocked() {
        runCatching {
            val grids = JSONObject()
            for ((key, entry) in entries) {
                val arr = JSONArray()
                for (poi in entry.pois) {
                    arr.put(
                        JSONObject()
                            .put("t", poi.title)
                            .put("d", poi.typeDes)
                            .put("c", poi.typeCode)
                            .put("m", poi.distanceMeters)
                    )
                }
                grids.put(key, JSONObject().put("fetched_at", entry.fetchedAt).put("pois", arr))
            }
            val payload = JSONObject().put("version", 1).put("grids", grids).toString()
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(payload, Charsets.UTF_8)
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    companion object {
        const val DEFAULT_TTL_MILLIS = 7L * 24 * 60 * 60_000L
        const val DEFAULT_EMPTY_TTL_MILLIS = 6L * 60 * 60_000L
        const val DEFAULT_MAX_GRIDS = 400

        fun gridKey(lat: Double, lng: Double): String? {
            if (!lat.isFinite() || !lng.isFinite() || lat !in -90.0..90.0 || lng !in -180.0..180.0) return null
            val qLat = round(lat * 1_000.0) / 1_000.0
            val qLng = round(lng * 1_000.0) / 1_000.0
            return String.format(Locale.US, "%.3f,%.3f", qLat, qLng)
        }
    }
}
