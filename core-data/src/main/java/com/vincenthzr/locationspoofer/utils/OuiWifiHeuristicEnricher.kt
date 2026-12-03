package com.vincenthzr.locationspoofer.utils

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

enum class OuiDeviceCategory {
    CONSUMER_ROUTER,
    ISP_ONT,
    ENTERPRISE_AP,
    MOBILE_HOTSPOT,
    UNKNOWN
}

enum class OuiVendor(
    val displayName: String,
    val category: OuiDeviceCategory
) {
    TPLINK("TP-Link", OuiDeviceCategory.CONSUMER_ROUTER),
    MERCURY("Mercury", OuiDeviceCategory.CONSUMER_ROUTER),
    FAST("FAST", OuiDeviceCategory.CONSUMER_ROUTER),
    TENDA("Tenda", OuiDeviceCategory.CONSUMER_ROUTER),
    HUAWEI("Huawei", OuiDeviceCategory.CONSUMER_ROUTER),
    HONOR("Honor", OuiDeviceCategory.CONSUMER_ROUTER),
    XIAOMI("Xiaomi", OuiDeviceCategory.CONSUMER_ROUTER),
    ASUS("ASUS", OuiDeviceCategory.CONSUMER_ROUTER),
    NETGEAR("Netgear", OuiDeviceCategory.CONSUMER_ROUTER),
    DLINK("D-Link", OuiDeviceCategory.CONSUMER_ROUTER),
    LINKSYS("Linksys", OuiDeviceCategory.CONSUMER_ROUTER),
    TOTOLINK("TOTOLINK", OuiDeviceCategory.CONSUMER_ROUTER),
    EDIMAX("Edimax", OuiDeviceCategory.CONSUMER_ROUTER),
    MIKROTIK("MikroTik", OuiDeviceCategory.CONSUMER_ROUTER),
    ZTE("ZTE", OuiDeviceCategory.ISP_ONT),
    FIBERHOME("FiberHome", OuiDeviceCategory.ISP_ONT),
    CMCC("China Mobile", OuiDeviceCategory.ISP_ONT),
    CHINANET("China Telecom", OuiDeviceCategory.ISP_ONT),
    UNICOM("China Unicom", OuiDeviceCategory.ISP_ONT),
    RAISECOM("Raisecom", OuiDeviceCategory.ISP_ONT),
    H3C("H3C", OuiDeviceCategory.ENTERPRISE_AP),
    RUIJIE("Ruijie", OuiDeviceCategory.ENTERPRISE_AP),
    SUNDRAY("Sundray", OuiDeviceCategory.ENTERPRISE_AP),
    ARUBA("Aruba", OuiDeviceCategory.ENTERPRISE_AP),
    CISCO("Cisco", OuiDeviceCategory.ENTERPRISE_AP),
    UBIQUITI("Ubiquiti", OuiDeviceCategory.ENTERPRISE_AP),
    RUCKUS("Ruckus", OuiDeviceCategory.ENTERPRISE_AP),
    APPLE("Apple", OuiDeviceCategory.MOBILE_HOTSPOT),
    OPPO("OPPO", OuiDeviceCategory.MOBILE_HOTSPOT),
    VIVO("vivo", OuiDeviceCategory.MOBILE_HOTSPOT),
    ONEPLUS("OnePlus", OuiDeviceCategory.MOBILE_HOTSPOT),
    SAMSUNG("Samsung", OuiDeviceCategory.MOBILE_HOTSPOT),
    UNKNOWN("Unknown", OuiDeviceCategory.UNKNOWN)
}

/**
 * Pure-JVM IEEE OUI vendor lookup + deterministic local heuristic enrichment for Wi-Fi scan projection.
 *
 * Strictly projection-only:
 * - Never overwrites real observed / WiGLE-matched SSID, frequency, or capabilities.
 * - Never writes heuristic guesses into Room DB, WiGLE cache, or WiGLE upload queues.
 * - Deterministic per normalized BSSID so consecutive scans remain stable.
 */
object OuiWifiHeuristicEnricher {
    private const val RESOURCE_PATH = "/oui_wifi_vendors.tsv"

    // China legal channels: weighted toward non-overlapping 2.4 GHz (1/6/11) and common 5 GHz (UNII-1 & UNII-3).
    private val FREQ_24GHZ = intArrayOf(2412, 2437, 2462, 2412, 2437, 2462, 2422, 2452)
    private val FREQ_5GHZ = intArrayOf(5180, 5200, 5220, 5240, 5745, 5765, 5785, 5805)

    private val CONSUMER_CAPABILITIES = arrayOf(
        "[WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS]",
        "[WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS]",
        "[WPA2-PSK+SAE-CCMP][RSN-PSK+SAE-CCMP][ESS]",
        "[WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS][WPS]",
        "[WPA-PSK-CCMP+TKIP][WPA2-PSK-CCMP+TKIP][RSN-PSK-CCMP+TKIP][ESS]"
    )

    private val ENTERPRISE_CAPABILITIES = arrayOf(
        "[WPA2-EAP-CCMP][RSN-EAP-CCMP][ESS]",
        "[WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS]",
        "[WPA2-EAP-CCMP][RSN-EAP-CCMP][ESS]",
        "[WPA2-PSK+SAE-CCMP][RSN-PSK+SAE-CCMP][ESS]"
    )

    private val LOWER_ALNUM = "abcdefghjkmnpqrstuvwxyz23456789"
    private val UPPER_ALNUM = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private val UPPER_HEX = "0123456789ABCDEF"

    private val ouiMap: Map<String, OuiVendor> by lazy { loadOuiTable() }

    private fun loadOuiTable(): Map<String, OuiVendor> {
        val stream = OuiWifiHeuristicEnricher::class.java.getResourceAsStream(RESOURCE_PATH)
            ?: return emptyMap()
        val result = HashMap<String, OuiVendor>(10_000)
        stream.bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { raw ->
                val tab = raw.indexOf('\t')
                if (tab == 6 && raw.length > 7) {
                    val hex = raw.substring(0, 6)
                    val code = raw.substring(7).trim()
                    val vendor = runCatching { OuiVendor.valueOf(code) }.getOrNull()
                    if (vendor != null) result[hex] = vendor
                }
            }
        }
        return result
    }

    fun loadedOuiCount(): Int = ouiMap.size

    fun lookupVendor(bssid: String?): OuiVendor {
        val bytes = parseBssidBytes(bssid) ?: return OuiVendor.UNKNOWN
        val exact = String.format(Locale.US, "%02x%02x%02x", bytes[0], bytes[1], bytes[2])
        ouiMap[exact]?.let { return it }
        // Many consumer/enterprise routers flip the LAA bit (0x02) on secondary/5GHz virtual BSSIDs.
        if ((bytes[0] and 0x02) != 0) {
            val universal = String.format(Locale.US, "%02x%02x%02x", bytes[0] and 0xFD, bytes[1], bytes[2])
            ouiMap[universal]?.let { return it }
        }
        return OuiVendor.UNKNOWN
    }

    data class ProjectionEntry(
        val bssid: String,
        val ssid: String,
        val vendor: String,
        val frequency: Int,
        val capabilities: String,
        val heuristicEnriched: Boolean = false
    )

    /**
     * Enriches a batch of Wi-Fi entries for spoof projection.
     * Preserves all non-blank real SSIDs, positive frequencies, and non-blank capabilities.
     */
    fun enrichBatch(entries: List<ProjectionEntry>): List<ProjectionEntry> {
        if (entries.isEmpty()) return emptyList()

        // Group same-chassis / dual-band multi-BSSIDs deterministically.
        data class Indexed(val index: Int, val entry: ProjectionEntry, val normBssid: String, val clusterKey: String, val vendor: OuiVendor)

        val indexed = entries.mapIndexed { idx, entry ->
            val norm = normalizeBssid(entry.bssid) ?: entry.bssid.trim().lowercase(Locale.ROOT)
            val vendor = lookupVendor(norm)
            val cluster = clusterKey(norm)
            Indexed(idx, entry, norm, cluster, vendor)
        }

        val clusters = indexed.groupBy { it.clusterKey }
        val resolved = arrayOfNulls<ProjectionEntry>(entries.size)

        for ((clusterKey, membersRaw) in clusters) {
            // Group identical BSSIDs together (e.g. connectedWifi also listed in nearbyWifi) so they get identical output.
            val byBssid = membersRaw.groupBy { it.normBssid }
            val uniqueBssids = byBssid.keys.sorted()
            val representative = uniqueBssids.map { bssidKey ->
                val group = byBssid.getValue(bssidKey)
                val mergedSsid = group.firstOrNull { isRealSsid(it.entry.ssid) }?.entry?.ssid ?: ""
                val mergedFreq = group.firstOrNull { it.entry.frequency > 0 }?.entry?.frequency ?: 0
                val mergedCaps = group.firstOrNull { it.entry.capabilities.isNotBlank() }?.entry?.capabilities ?: ""
                val mergedVendor = group.firstOrNull {
                    it.entry.vendor.isNotBlank() && !it.entry.vendor.equals("Unknown", ignoreCase = true)
                }?.entry?.vendor ?: ""
                val first = group.first()
                first.copy(
                    entry = first.entry.copy(
                        ssid = mergedSsid,
                        vendor = mergedVendor,
                        frequency = mergedFreq,
                        capabilities = mergedCaps
                    )
                )
            }
            val clusterVendor = representative.firstOrNull { it.vendor != OuiVendor.UNKNOWN }?.vendor ?: OuiVendor.UNKNOWN

            // Step 1: Resolve frequencies (respecting existing real/WLOC frequencies and clustering dual-band siblings).
            val freqs = IntArray(representative.size) { i -> representative[i].entry.frequency.takeIf { it > 0 } ?: 0 }
            val hasReal24 = freqs.any { it in 2400..2500 }
            val hasReal5 = freqs.any { it in 5000..5950 }

            var assigned24Count = freqs.count { it in 2400..2500 }
            var assigned5Count = freqs.count { it in 5000..5950 }

            for (i in representative.indices) {
                if (freqs[i] > 0) continue
                val seed = sha256("${representative[i].normBssid}|freq")
                val prefer5Ghz = when {
                    representative.size >= 2 && (hasReal24 || assigned24Count > assigned5Count) -> true
                    representative.size >= 2 && (hasReal5 || assigned5Count > assigned24Count) -> false
                    else -> pickSingleBandIs5Ghz(clusterVendor.category, seed)
                }
                val chosen = if (prefer5Ghz) {
                    assigned5Count++
                    FREQ_5GHZ[uInt(seed, 4) % FREQ_5GHZ.size]
                } else {
                    assigned24Count++
                    FREQ_24GHZ[uInt(seed, 4) % FREQ_24GHZ.size]
                }
                freqs[i] = chosen
            }

            // Step 2: Anchor base SSID from any real sibling SSID if present, else deterministic cluster template.
            val realAnchor = representative.firstOrNull { isRealSsid(it.entry.ssid) }?.entry?.ssid?.trim()
            val baseSsid = if (realAnchor != null) {
                strip5gSuffix(realAnchor)
            } else {
                generateBaseSsid(clusterKey, representative.first().normBssid, clusterVendor)
            }

            // Step 3: Populate missing fields per unique BSSID and apply to every duplicate occurrence.
            for (i in representative.indices) {
                val rep = representative[i]
                val finalFreq = freqs[i]
                val is5Ghz = finalFreq >= 5000
                val fallbackSsid = formatBandSsid(baseSsid, clusterVendor, is5Ghz, siblingOrdinal = i)
                val fallbackCaps = deterministicCapabilities(rep.normBssid, clusterVendor.category)

                for (item in byBssid.getValue(rep.normBssid)) {
                    val original = item.entry
                    val hasRealSsid = isRealSsid(original.ssid)
                    val hasRealFreq = original.frequency > 0
                    val hasRealCaps = original.capabilities.isNotBlank()
                    val hasRealVendor = original.vendor.isNotBlank() && !original.vendor.equals("Unknown", ignoreCase = true)

                    val finalSsid = if (hasRealSsid) original.ssid else (rep.entry.ssid.takeIf { isRealSsid(it) } ?: fallbackSsid)
                    val finalCaps = if (hasRealCaps) original.capabilities else (rep.entry.capabilities.ifBlank { fallbackCaps })
                    val finalVendor = if (hasRealVendor) original.vendor else item.vendor.displayName

                    val changed = !hasRealSsid || !hasRealFreq || !hasRealCaps
                    resolved[item.index] = ProjectionEntry(
                        bssid = original.bssid,
                        ssid = finalSsid,
                        vendor = finalVendor,
                        frequency = finalFreq,
                        capabilities = finalCaps,
                        heuristicEnriched = original.heuristicEnriched || changed
                    )
                }
            }
        }

        return resolved.mapIndexed { idx, entry -> entry ?: entries[idx] }
    }

    /**
     * Convenience helper that enriches a projected `wifi_json` object in place
     * (`nearbyWifi` array + `connectedWifi` object if present).
     */
    fun enrichWifiJson(wifiObj: JSONObject) {
        val nearbyArr = wifiObj.optJSONArray("nearbyWifi") ?: JSONArray()
        val entries = ArrayList<ProjectionEntry>(nearbyArr.length() + 1)
        val nearbyObjects = ArrayList<JSONObject>(nearbyArr.length())

        for (i in 0 until nearbyArr.length()) {
            val obj = nearbyArr.optJSONObject(i) ?: continue
            nearbyObjects.add(obj)
            entries.add(
                ProjectionEntry(
                    bssid = obj.optString("bssid", ""),
                    ssid = obj.optString("ssid", ""),
                    vendor = obj.optString("vendor", ""),
                    frequency = obj.optInt("frequency", 0),
                    capabilities = obj.optString("capabilities", "")
                )
            )
        }

        val connectedObj = wifiObj.optJSONObject("connectedWifi")
        val connectedIndex = if (connectedObj != null) {
            val idx = entries.size
            entries.add(
                ProjectionEntry(
                    bssid = connectedObj.optString("bssid", ""),
                    ssid = connectedObj.optString("ssid", ""),
                    vendor = connectedObj.optString("vendor", ""),
                    frequency = connectedObj.optInt("frequency", 0),
                    capabilities = connectedObj.optString("capabilities", "")
                )
            )
            idx
        } else {
            -1
        }

        if (entries.isEmpty()) return
        val enriched = enrichBatch(entries)

        for (i in nearbyObjects.indices) {
            applyEnriched(nearbyObjects[i], enriched[i])
        }
        if (connectedObj != null && connectedIndex in enriched.indices) {
            applyEnriched(connectedObj, enriched[connectedIndex])
        }
    }

    private fun applyEnriched(target: JSONObject, entry: ProjectionEntry) {
        target.put("ssid", entry.ssid)
        target.put("vendor", entry.vendor)
        target.put("frequency", entry.frequency)
        target.put("channel", MacVendorHelper.frequencyToChannel(entry.frequency))
        target.put("capabilities", entry.capabilities)
        if (entry.heuristicEnriched) {
            target.put("heuristic_enriched", true)
        }
    }

    private fun isRealSsid(ssid: String?): Boolean {
        val trimmed = ssid?.trim().orEmpty()
        return trimmed.isNotEmpty() && trimmed != "<unknown ssid>"
    }

    private fun strip5gSuffix(ssid: String): String {
        val patterns = listOf("_5G", "-5G", "_5g", "-5g", " 5G", "_5GHz", "-5GHz")
        for (suffix in patterns) {
            if (ssid.endsWith(suffix) && ssid.length > suffix.length + 2) {
                return ssid.removeSuffix(suffix)
            }
        }
        return ssid
    }

    private fun pickSingleBandIs5Ghz(category: OuiDeviceCategory, seed: ByteArray): Boolean {
        val bucket = uInt(seed, 0) % 100
        return when (category) {
            OuiDeviceCategory.ENTERPRISE_AP -> bucket < 50
            OuiDeviceCategory.CONSUMER_ROUTER -> bucket < 35
            OuiDeviceCategory.ISP_ONT -> bucket < 25
            OuiDeviceCategory.MOBILE_HOTSPOT -> bucket < 20
            OuiDeviceCategory.UNKNOWN -> bucket < 30
        }
    }

    private fun generateBaseSsid(clusterKey: String, sampleBssid: String, vendor: OuiVendor): String {
        val seed = sha256("$clusterKey|ssid|${vendor.name}")
        val suffixHex4 = extractHexSuffix(sampleBssid, 4, seed)
        val suffixHex6 = extractHexSuffix(sampleBssid, 6, seed)
        val alnum4Lower = randomChars(seed, 4, 4, LOWER_ALNUM)
        val alnum6Upper = randomChars(seed, 8, 6, UPPER_ALNUM)
        val digits2 = String.format(Locale.US, "%02d", uInt(seed, 12) % 100)

        return when (vendor) {
            OuiVendor.TPLINK -> "TP-LINK_$suffixHex4"
            OuiVendor.MERCURY -> "MERCURY_$suffixHex4"
            OuiVendor.FAST -> "FAST_$suffixHex4"
            OuiVendor.TENDA -> "Tenda_$suffixHex6"
            OuiVendor.HUAWEI -> "HUAWEI-$alnum6Upper"
            OuiVendor.HONOR -> "Honor-$alnum6Upper"
            OuiVendor.XIAOMI -> if (uInt(seed, 0) % 4 == 0) "Redmi_$suffixHex4" else "Xiaomi_$suffixHex4"
            OuiVendor.CMCC -> "CMCC-$alnum4Lower"
            OuiVendor.CHINANET -> "ChinaNet-$alnum4Lower"
            OuiVendor.UNICOM -> "CU_$alnum4Lower"
            OuiVendor.ZTE, OuiVendor.FIBERHOME, OuiVendor.RAISECOM -> when (uInt(seed, 0) % 3) {
                0 -> "ChinaNet-$alnum4Lower"
                1 -> "CMCC-$alnum4Lower"
                else -> "CU_$alnum4Lower"
            }
            OuiVendor.H3C -> "H3C_$suffixHex6"
            OuiVendor.RUIJIE -> "Ruijie-$suffixHex4"
            OuiVendor.SUNDRAY -> "Sundray-$suffixHex4"
            OuiVendor.ARUBA -> "Aruba-$suffixHex4"
            OuiVendor.CISCO -> "Cisco-$suffixHex4"
            OuiVendor.UBIQUITI -> "UniFi-$suffixHex4"
            OuiVendor.RUCKUS -> "Ruckus-$suffixHex4"
            OuiVendor.ASUS -> "ASUS_${suffixHex4.take(2)}"
            OuiVendor.NETGEAR -> "NETGEAR$digits2"
            OuiVendor.DLINK -> "dlink-$suffixHex4"
            OuiVendor.LINKSYS -> "Linksys$digits2${suffixHex4.take(3)}"
            OuiVendor.TOTOLINK -> "TOTOLINK_$suffixHex4"
            OuiVendor.EDIMAX -> "edimax_$suffixHex4"
            OuiVendor.MIKROTIK -> "MikroTik-$suffixHex6"
            OuiVendor.APPLE -> "iPhone_$suffixHex4"
            OuiVendor.OPPO -> "OPPO_$suffixHex4"
            OuiVendor.VIVO -> "vivo_$suffixHex4"
            OuiVendor.ONEPLUS -> "OnePlus_$suffixHex4"
            OuiVendor.SAMSUNG -> "Galaxy_$suffixHex4"
            OuiVendor.UNKNOWN -> when (uInt(seed, 0) % 6) {
                0 -> "ChinaNet-$alnum4Lower"
                1 -> "CMCC-$alnum4Lower"
                2 -> "TP-LINK_$suffixHex4"
                3 -> "HUAWEI-$alnum6Upper"
                4 -> "Xiaomi_$suffixHex4"
                else -> "Tenda_$suffixHex6"
            }
        }
    }

    private fun formatBandSsid(base: String, vendor: OuiVendor, is5Ghz: Boolean, siblingOrdinal: Int): String {
        val candidate = if (!is5Ghz) {
            base
        } else {
            when {
                base.startsWith("TP-LINK_") && !base.startsWith("TP-LINK_5G_") ->
                    "TP-LINK_5G_${base.removePrefix("TP-LINK_")}"
                base.startsWith("MERCURY_") && !base.startsWith("MERCURY_5G_") ->
                    "MERCURY_5G_${base.removePrefix("MERCURY_")}"
                base.startsWith("FAST_") && !base.startsWith("FAST_5G_") ->
                    "FAST_5G_${base.removePrefix("FAST_")}"
                base.startsWith("ChinaNet-") || base.startsWith("CMCC-") || vendor == OuiVendor.NETGEAR ->
                    "$base-5G"
                vendor == OuiVendor.DLINK -> "$base-5GHz"
                else -> "${base}_5G"
            }
        }
        val withGuest = if (siblingOrdinal >= 2 && candidate.length <= 26) {
            "${base}_Guest"
        } else {
            candidate
        }
        return withGuest.take(32)
    }

    fun deterministicCapabilities(bssid: String, category: OuiDeviceCategory = OuiDeviceCategory.UNKNOWN): String {
        val seed = sha256("${bssid.trim().lowercase(Locale.ROOT)}|caps")
        val pool = if (category == OuiDeviceCategory.ENTERPRISE_AP) ENTERPRISE_CAPABILITIES else CONSUMER_CAPABILITIES
        return pool[uInt(seed, 0) % pool.size]
    }

    private fun clusterKey(normalizedBssid: String): String {
        val bytes = parseBssidBytes(normalizedBssid) ?: return normalizedBssid
        // Same OUI (ignoring LAA/multicast bits) + bytes 3-4 + upper nibble of byte 5 (16-MAC AP block).
        return String.format(
            Locale.US,
            "%02x:%02x:%02x:%02x:%02x:%01x",
            bytes[0] and 0xFC,
            bytes[1],
            bytes[2],
            bytes[3],
            bytes[4],
            (bytes[5] ushr 4) and 0x0F
        )
    }

    private fun extractHexSuffix(normalizedBssid: String, length: Int, fallbackSeed: ByteArray): String {
        val hex = normalizedBssid.replace(":", "").uppercase(Locale.US)
        if (hex.length == 12 && hex.all { it in UPPER_HEX }) {
            return hex.takeLast(length)
        }
        return randomChars(fallbackSeed, 0, length, UPPER_HEX)
    }

    private fun randomChars(seed: ByteArray, offset: Int, count: Int, alphabet: String): String {
        val sb = StringBuilder(count)
        for (i in 0 until count) {
            val idx = (seed[(offset + i) % seed.size].toInt() and 0xFF) % alphabet.length
            sb.append(alphabet[idx])
        }
        return sb.toString()
    }

    private fun normalizeBssid(value: String?): String? {
        val bytes = parseBssidBytes(value) ?: return null
        return bytes.joinToString(":") { String.format(Locale.US, "%02x", it) }
    }

    private fun parseBssidBytes(value: String?): IntArray? {
        if (value.isNullOrBlank()) return null
        val cleaned = value.trim().lowercase(Locale.ROOT).replace('-', ':')
        val hexOnly = cleaned.replace(":", "")
        if (hexOnly.length != 12) return null
        val bytes = IntArray(6)
        for (i in 0 until 6) {
            val parsed = hexOnly.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: return null
            bytes[i] = parsed
        }
        return bytes
    }

    private fun sha256(input: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))

    private fun uInt(bytes: ByteArray, offset: Int): Int {
        val i = offset % (bytes.size - 3)
        return ((bytes[i].toInt() and 0x7F) shl 24) or
            ((bytes[i + 1].toInt() and 0xFF) shl 16) or
            ((bytes[i + 2].toInt() and 0xFF) shl 8) or
            (bytes[i + 3].toInt() and 0xFF)
    }
}
