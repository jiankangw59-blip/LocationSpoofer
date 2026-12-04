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
 * Pure-JVM IEEE OUI vendor lookup + deterministic local heuristic enrichment for Wi-Fi scan projection,
 * optionally fused with real nearby POI venue context (chain brands, malls, hotels, offices, shops).
 *
 * Strictly projection-only:
 * - Never overwrites real observed / WiGLE-matched SSID, frequency, or capabilities.
 * - Never writes heuristic guesses into Room DB, WiGLE cache, or WiGLE upload queues.
 * - Deterministic per normalized BSSID so consecutive scans remain stable.
 */
object OuiWifiHeuristicEnricher {
    private const val RESOURCE_PATH = "/oui_wifi_vendors.tsv"
    private const val MAX_SSID_UTF8_BYTES = 32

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

    private data class ChainBrandRule(
        val keywords: List<String>,
        val baseSsid: String,
        val enterprisePriority: Boolean
    )

    // Authentic real-world SSID patterns for ubiquitous China chains/venues.
    private val CHAIN_BRAND_RULES = listOf(
        // Coffee & Tea
        ChainBrandRule(listOf("星巴克", "starbucks"), "Starbucks", true),
        ChainBrandRule(listOf("瑞幸", "luckin"), "luckincoffee", false),
        ChainBrandRule(listOf("喜茶", "heytea"), "HEYTEA", false),
        ChainBrandRule(listOf("奈雪", "nayuki"), "NAYUKI", false),
        ChainBrandRule(listOf("霸王茶姬", "chagee"), "CHAGEE", false),
        ChainBrandRule(listOf("蜜雪冰城", "mixue"), "MIXUE", false),
        ChainBrandRule(listOf("库迪", "cotti"), "COTTI", false),
        ChainBrandRule(listOf("沪上阿姨"), "AUNTEA_JENNY", false),
        ChainBrandRule(listOf("茶百道"), "ChaPanda", false),
        ChainBrandRule(listOf("古茗"), "GoodMe", false),
        ChainBrandRule(listOf("manner"), "MannerCoffee", false),
        ChainBrandRule(listOf("costa"), "COSTA_WIFI", true),
        // Dining
        ChainBrandRule(listOf("麦当劳", "mcdonald"), "McDonalds_Free", true),
        ChainBrandRule(listOf("肯德基", "kfc"), "KFC", true),
        ChainBrandRule(listOf("必胜客", "pizzahut"), "PizzaHut", true),
        ChainBrandRule(listOf("海底捞", "haidilao"), "Haidilao_Free", true),
        ChainBrandRule(listOf("汉堡王", "burger king"), "BurgerKing", false),
        ChainBrandRule(listOf("萨莉亚"), "Saizeriya", false),
        ChainBrandRule(listOf("外婆家"), "GrandmasHome", false),
        ChainBrandRule(listOf("绿茶餐厅"), "GreenTea", false),
        ChainBrandRule(listOf("西贝"), "Xibei", false),
        // Hotels
        ChainBrandRule(listOf("亚朵", "atour"), "Atour_Guest", true),
        ChainBrandRule(listOf("全季"), "JI_Hotel", true),
        ChainBrandRule(listOf("汉庭", "hanting"), "Hanting", true),
        ChainBrandRule(listOf("如家", "homeinn"), "HomeInn", true),
        ChainBrandRule(listOf("桔子酒店", "桔子水晶"), "OrangeHotel", true),
        ChainBrandRule(listOf("锦江之星"), "JinjiangInn", true),
        ChainBrandRule(listOf("维也纳酒店", "维也纳国际"), "Vienna_Hotel", true),
        ChainBrandRule(listOf("希尔顿", "hilton"), "Hilton_Honors", true),
        ChainBrandRule(listOf("万豪", "marriott"), "Marriott_GUEST", true),
        ChainBrandRule(listOf("洲际", "假日酒店", "皇冠假日"), "IHG_Connect", true),
        ChainBrandRule(listOf("凯悦", "君悦", "hyatt"), "Hyatt_WiFi", true),
        ChainBrandRule(listOf("香格里拉"), "Shangri-La", true),
        ChainBrandRule(listOf("7天酒店", "七天酒店"), "7DaysInn", true),
        ChainBrandRule(listOf("格林豪泰"), "GreenTreeInn", true),
        // Malls & Retail
        ChainBrandRule(listOf("万达广场"), "WandaPlaza_Free", true),
        ChainBrandRule(listOf("银泰"), "Intime_Free", true),
        ChainBrandRule(listOf("大悦城"), "JoyCity_Free", true),
        ChainBrandRule(listOf("万象城", "万象汇"), "MixC_Free", true),
        ChainBrandRule(listOf("印象城"), "InCity_Free", true),
        ChainBrandRule(listOf("龙湖天街"), "Longfor_Free", true),
        ChainBrandRule(listOf("盒马"), "Freshippo", true),
        ChainBrandRule(listOf("山姆会员"), "SamsClub_WiFi", true),
        ChainBrandRule(listOf("宜家", "ikea"), "IKEA_Free", true),
        ChainBrandRule(listOf("apple store", "苹果零售"), "Apple Store", true),
        ChainBrandRule(listOf("华为授权", "华为智能生活", "华为体验"), "HUAWEI_Store", true),
        ChainBrandRule(listOf("小米之家"), "MiHome_Free", true),
        ChainBrandRule(listOf("迪卡侬", "decathlon"), "Decathlon_WiFi", true),
        ChainBrandRule(listOf("无印良品", "muji"), "MUJI_WiFi", false),
        ChainBrandRule(listOf("优衣库", "uniqlo"), "UNIQLO_WiFi", false),
        ChainBrandRule(listOf("全家便利", "familymart"), "FamilyMart", false),
        ChainBrandRule(listOf("罗森", "lawson"), "LAWSON", false),
        ChainBrandRule(listOf("7-eleven", "7-11"), "7-ELEVEN", false),
        // Banks & Fitness
        ChainBrandRule(listOf("工商银行"), "ICBC_WiFi", true),
        ChainBrandRule(listOf("建设银行"), "CCB_WiFi", true),
        ChainBrandRule(listOf("招商银行"), "CMB_WiFi", true),
        ChainBrandRule(listOf("农业银行"), "ABC_WiFi", true),
        ChainBrandRule(listOf("中国银行"), "BOC_WiFi", true),
        ChainBrandRule(listOf("乐刻运动"), "Lefit_WiFi", false)
    )

    private val EXCLUDED_POI_KEYWORDS = listOf(
        "停车场", "停车位", "充电桩", "充电站", "公交站", "地铁站", "出入口", "入口", "出口",
        "公厕", "公共厕所", "洗手间", "卫生间", "atm", "自动取款机", "收费站", "路口", "交叉口",
        "人行天桥", "地下通道", "加油站", "加气站", "丰巢", "菜鸟驿站", "快递柜", "保安亭", "门卫"
    )

    private val ENTERPRISE_POI_KEYWORDS = listOf(
        "大厦", "中心", "广场", "酒店", "宾馆", "商场", "百货", "购物", "医院", "门诊",
        "银行", "大学", "学院", "中学", "小学", "图书馆", "博物馆", "科技园", "产业园", "写字楼", "政务"
    )

    private data class PoiSsidCandidate(
        val baseSsid: String,
        val enterprisePriority: Boolean
    )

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
     * When [nearbyPois] are provided, enterprise APs and a realistic subset of consumer APs
     * deterministically bind to real nearby venues without repeating the same venue across unrelated APs.
     */
    fun enrichBatch(
        entries: List<ProjectionEntry>,
        nearbyPois: List<NearbyPoiHint> = emptyList()
    ): List<ProjectionEntry> {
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
        val sortedClusterKeys = clusters.keys.sorted()

        // Pre-extract unique nearby POI SSID candidates and deterministically assign them across clusters.
        val poiCandidates = extractPoiCandidates(nearbyPois)
        val clusterMeta = sortedClusterKeys.associateWith { key ->
            val members = clusters.getValue(key)
            val category = (members.firstOrNull { it.vendor != OuiVendor.UNKNOWN }?.vendor ?: OuiVendor.UNKNOWN).category
            val hasRealSsid = members.any { isRealSsid(it.entry.ssid) }
            category to hasRealSsid
        }
        val clusterPoiAssignment = assignPoisToClusters(sortedClusterKeys, clusterMeta, poiCandidates)

        val resolved = arrayOfNulls<ProjectionEntry>(entries.size)

        for (clusterKey in sortedClusterKeys) {
            val membersRaw = clusters.getValue(clusterKey)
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

            // Step 2: Anchor base SSID from real sibling SSID > assigned nearby POI > deterministic vendor template.
            val realAnchor = representative.firstOrNull { isRealSsid(it.entry.ssid) }?.entry?.ssid?.trim()
            val assignedPoi = clusterPoiAssignment[clusterKey]
            val baseSsid = when {
                realAnchor != null -> strip5gSuffix(realAnchor)
                assignedPoi != null -> assignedPoi
                else -> generateBaseSsid(clusterKey, representative.first().normBssid, clusterVendor)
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
    fun enrichWifiJson(wifiObj: JSONObject, nearbyPois: List<NearbyPoiHint> = emptyList()) {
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
        val enriched = enrichBatch(entries, nearbyPois)

        for (i in nearbyObjects.indices) {
            applyEnriched(nearbyObjects[i], enriched[i])
        }
        if (connectedObj != null && connectedIndex in enriched.indices) {
            applyEnriched(connectedObj, enriched[connectedIndex])
        }
    }

    internal fun extractPoiSsidCandidate(poi: NearbyPoiHint): String? =
        extractPoiCandidateInternal(poi)?.baseSsid

    private fun extractPoiCandidates(pois: List<NearbyPoiHint>): List<PoiSsidCandidate> {
        if (pois.isEmpty()) return emptyList()
        val seen = HashSet<String>()
        val result = ArrayList<PoiSsidCandidate>(pois.size)
        for (poi in pois.sortedBy { it.distanceMeters }) {
            val candidate = extractPoiCandidateInternal(poi) ?: continue
            val dedupKey = candidate.baseSsid.lowercase(Locale.ROOT)
            if (seen.add(dedupKey)) {
                result.add(candidate)
            }
        }
        return result
    }

    private fun extractPoiCandidateInternal(poi: NearbyPoiHint): PoiSsidCandidate? {
        val rawTitle = poi.title.trim()
        if (rawTitle.length < 2) return null
        val lowerCombined = "${rawTitle.lowercase(Locale.ROOT)} ${poi.typeDes.lowercase(Locale.ROOT)}"
        if (EXCLUDED_POI_KEYWORDS.any { lowerCombined.contains(it) }) return null

        // 1. Check known China chain brands first for highest real-world authenticity.
        for (rule in CHAIN_BRAND_RULES) {
            if (rule.keywords.any { lowerCombined.contains(it) }) {
                return PoiSsidCandidate(
                    baseSsid = truncateUtf8Bytes(rule.baseSsid, 26),
                    enterprisePriority = rule.enterprisePriority
                )
            }
        }

        // 2. Clean generic venue / shop / building title (strip parenthetical branch names & decorative noise).
        val cleaned = rawTitle
            .replace(Regex("[（(][^）)]*[）)]"), "")
            .replace(Regex("[·•].*$"), "")
            .replace(Regex("[-—_](?:[A-Za-z0-9]{1,3}座|旗舰店|分店|总店|直营店|专卖店).*$"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trim('-', '_', '·', ' ')

        if (cleaned.length < 2) return null
        // Avoid overly long administrative phrases or pure digits.
        if (cleaned.all { it.isDigit() }) return null

        val isEnterpriseVenue = ENTERPRISE_POI_KEYWORDS.any { lowerCombined.contains(it) } ||
            poi.typeCode.startsWith("10") || // Hotels
            poi.typeCode.startsWith("12") || // Commercial buildings
            poi.typeCode.startsWith("09") || // Hospitals
            poi.typeCode.startsWith("14") || // Schools/culture
            poi.typeCode.startsWith("16")    // Finance/banks

        val suffix = when {
            isEnterpriseVenue && cleaned.toByteArray(Charsets.UTF_8).size <= 20 -> "-WiFi"
            else -> ""
        }
        val base = truncateUtf8Bytes(cleaned, 26 - suffix.toByteArray(Charsets.UTF_8).size) + suffix
        if (base.isBlank()) return null
        return PoiSsidCandidate(baseSsid = base, enterprisePriority = isEnterpriseVenue)
    }

    private fun assignPoisToClusters(
        sortedClusterKeys: List<String>,
        clusterMeta: Map<String, Pair<OuiDeviceCategory, Boolean>>,
        candidates: List<PoiSsidCandidate>
    ): Map<String, String> {
        if (candidates.isEmpty() || sortedClusterKeys.isEmpty()) return emptyMap()

        val enterprisePool = ArrayDeque(candidates.filter { it.enterprisePriority })
        val generalPool = ArrayDeque(candidates.filter { !it.enterprisePriority })
        val assigned = LinkedHashMap<String, String>()

        fun takeEnterpriseOrAny(): String? =
            enterprisePool.removeFirstOrNull()?.baseSsid ?: generalPool.removeFirstOrNull()?.baseSsid

        fun takeGeneralOrAny(): String? =
            generalPool.removeFirstOrNull()?.baseSsid ?: enterprisePool.removeFirstOrNull()?.baseSsid

        // Pass 1: Enterprise APs without real SSID get priority access to real nearby venues.
        for (clusterKey in sortedClusterKeys) {
            val (category, hasRealSsid) = clusterMeta[clusterKey] ?: continue
            if (hasRealSsid || category != OuiDeviceCategory.ENTERPRISE_AP) continue
            val ssid = takeEnterpriseOrAny() ?: break
            assigned[clusterKey] = ssid
        }

        // Pass 2: A realistic subset (~30%, capped at 5) of consumer/unknown routers in commercial areas
        // adopt unused nearby shop/restaurant POIs, while ISP ONTs and most home routers keep vendor defaults.
        val eligibleConsumerClusters = sortedClusterKeys.filter { key ->
            val (category, hasRealSsid) = clusterMeta[key] ?: return@filter false
            !hasRealSsid && (category == OuiDeviceCategory.CONSUMER_ROUTER || category == OuiDeviceCategory.UNKNOWN)
        }
        val consumerCap = minOf(5, (eligibleConsumerClusters.size + 2) / 3)
        var consumerAssigned = 0
        for (clusterKey in eligibleConsumerClusters) {
            if (consumerAssigned >= consumerCap) break
            val seed = sha256("$clusterKey|poi_adopt")
            // If only a few clusters exist or hash falls in adoption bucket, bind one unused shop POI.
            val adopt = eligibleConsumerClusters.size <= 3 || (uInt(seed, 0) % 100) < 40
            if (!adopt) continue
            val ssid = takeGeneralOrAny() ?: break
            assigned[clusterKey] = ssid
            consumerAssigned++
        }

        return assigned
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
        val withGuest = if (siblingOrdinal >= 2) {
            val guestCandidate = "${truncateUtf8Bytes(base, MAX_SSID_UTF8_BYTES - 6)}_Guest"
            guestCandidate
        } else {
            candidate
        }
        return truncateUtf8Bytes(withGuest, MAX_SSID_UTF8_BYTES)
    }

    internal fun truncateUtf8Bytes(value: String, maxBytes: Int): String {
        if (maxBytes <= 0 || value.isEmpty()) return ""
        if (value.toByteArray(Charsets.UTF_8).size <= maxBytes) return value
        val sb = StringBuilder()
        var used = 0
        var i = 0
        while (i < value.length) {
            val cp = value.codePointAt(i)
            val charLen = Character.charCount(cp)
            val chunk = value.substring(i, i + charLen)
            val chunkBytes = chunk.toByteArray(Charsets.UTF_8).size
            if (used + chunkBytes > maxBytes) break
            sb.append(chunk)
            used += chunkBytes
            i += charLen
        }
        return sb.toString().trimEnd('-', '_', ' ')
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
