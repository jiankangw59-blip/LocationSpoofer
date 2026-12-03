package com.vincenthzr.locationspoofer.utils

import com.vincenthzr.locationspoofer.data.model.RemoteWifiMetadata
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import kotlin.math.floor

/**
 * Persistent local cache of WiGLE BSSID metadata and recently queried ~150m grid cells,
 * preventing redundant area queries when the user clicks nearby map points.
 */
class WigleMetadataCache(
    private val cacheFile: File,
    private val bssidTtlMs: Long = 7L * 86_400_000L,
    private val areaTtlMs: Long = 24L * 3_600_000L,
    private val maxBssids: Int = 4_000,
    private val maxAreas: Int = 200
) {
    private val lock = Any()
    private var loaded = false
    private val bssids = linkedMapOf<String, RemoteWifiMetadata>()
    private val areas = linkedMapOf<String, Long>()

    fun lookupBssids(addresses: Collection<String>, nowMillis: Long): Map<String, RemoteWifiMetadata> = synchronized(lock) {
        ensureLoaded(nowMillis)
        val result = linkedMapOf<String, RemoteWifiMetadata>()
        for (address in addresses) {
            val normalized = WifiBssid.normalize(address) ?: continue
            val entry = bssids[normalized] ?: continue
            if (nowMillis - entry.fetchedAt in 0..bssidTtlMs) {
                result[normalized] = entry
            }
        }
        result
    }

    fun isAreaFresh(latitude: Double, longitude: Double, nowMillis: Long): Boolean = synchronized(lock) {
        ensureLoaded(nowMillis)
        val key = areaKey(latitude, longitude)
        val fetchedAt = areas[key] ?: return@synchronized false
        nowMillis - fetchedAt in 0..areaTtlMs
    }

    fun recordLookup(
        latitude: Double,
        longitude: Double,
        metadata: Map<String, RemoteWifiMetadata>,
        nowMillis: Long
    ) = synchronized(lock) {
        ensureLoaded(nowMillis)
        areas[areaKey(latitude, longitude)] = nowMillis
        metadata.forEach { (bssid, value) ->
            WifiBssid.normalize(bssid)?.let { normalized -> bssids[normalized] = value }
        }
        prune(nowMillis)
        persist()
    }

    private fun ensureLoaded(nowMillis: Long) {
        if (loaded) return
        loaded = true
        if (!cacheFile.exists()) return
        runCatching {
            require(cacheFile.length() <= 2 * 1024 * 1024)
            val raw = cacheFile.readText(Charsets.UTF_8)
            val root = JSONObject(raw)
            if (root.optInt("version", 0) != 1) return@runCatching
            root.optJSONObject("areas")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val ts = obj.optLong(key, 0L)
                    if (ts > 0L && nowMillis - ts in 0..areaTtlMs) areas[key] = ts
                }
            }
            root.optJSONObject("bssids")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val normalized = WifiBssid.normalize(key) ?: continue
                    val item = obj.optJSONObject(key) ?: continue
                    val fetchedAt = item.optLong("fetched_at", 0L)
                    if (fetchedAt <= 0L || nowMillis - fetchedAt !in 0..bssidTtlMs) continue
                    val ssid = item.optString("ssid").takeIf { item.has("ssid") && !item.isNull("ssid") }
                    val freq = item.optInt("frequency_mhz", 0).takeIf { item.has("frequency_mhz") && WifiMetadataCodec.frequencyToChannel(it) != null }
                    val channel = item.optInt("channel", 0).takeIf { item.has("channel") && it in 1..233 }
                    val encryption = item.optString("encryption").takeIf { item.has("encryption") && it.isNotEmpty() && it.length <= 64 }
                    val observedAt = item.optLong("observed_at", 0L).takeIf { it > 0L }
                    bssids[normalized] = RemoteWifiMetadata(ssid, freq, channel, encryption, fetchedAt, observedAt)
                }
            }
        }
    }

    private fun prune(nowMillis: Long) {
        areas.entries.removeIf { nowMillis - it.value !in 0..areaTtlMs }
        bssids.entries.removeIf { nowMillis - it.value.fetchedAt !in 0..bssidTtlMs }
        if (areas.size > maxAreas) {
            val keep = areas.entries.sortedByDescending { it.value }.take(maxAreas)
            areas.clear(); keep.forEach { areas[it.key] = it.value }
        }
        if (bssids.size > maxBssids) {
            val keep = bssids.entries.sortedByDescending { it.value.fetchedAt }.take(maxBssids)
            bssids.clear(); keep.forEach { bssids[it.key] = it.value }
        }
    }

    private fun persist() {
        runCatching {
            val areasJson = JSONObject()
            areas.forEach { (k, v) -> areasJson.put(k, v) }
            val bssidsJson = JSONObject()
            bssids.forEach { (k, meta) ->
                bssidsJson.put(k, JSONObject().apply {
                    putOpt("ssid", meta.ssid)
                    putOpt("frequency_mhz", meta.frequencyMHz)
                    putOpt("channel", meta.channel)
                    putOpt("encryption", meta.encryption)
                    put("fetched_at", meta.fetchedAt)
                    putOpt("observed_at", meta.observedAt)
                })
            }
            val payload = JSONObject().put("version", 1).put("areas", areasJson).put("bssids", bssidsJson)
            cacheFile.parentFile?.mkdirs()
            val temp = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
            temp.writeBytes(payload.toString().toByteArray(Charsets.UTF_8))
            try {
                Files.move(temp.toPath(), cacheFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(temp.toPath(), cacheFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    companion object {
        /** ~150m latitude/longitude bucket (~0.0015 deg). */
        internal fun areaKey(latitude: Double, longitude: Double): String {
            val latBucket = floor(latitude / 0.0015).toLong()
            val lonBucket = floor(longitude / 0.0015).toLong()
            return String.format(Locale.US, "%d:%d", latBucket, lonBucket)
        }
    }
}
