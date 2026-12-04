package com.vincenthzr.locationspoofer.utils

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class OuiWifiHeuristicEnricherTest {

    @Test
    fun ouiTableLoadsThousandsOfOfficialPrefixesAndHandlesLaaBit() {
        assertTrue(
            "Expected > 8000 IEEE OUI prefixes loaded, got ${OuiWifiHeuristicEnricher.loadedOuiCount()}",
            OuiWifiHeuristicEnricher.loadedOuiCount() > 8000
        )

        // Real IEEE OUI prefixes verified from official Wireshark/IEEE manuf registry
        assertEquals(OuiVendor.TPLINK, OuiWifiHeuristicEnricher.lookupVendor("60:e3:27:12:34:56"))
        assertEquals(OuiVendor.HUAWEI, OuiWifiHeuristicEnricher.lookupVendor("00:18:82:aa:bb:cc"))
        assertEquals(OuiVendor.XIAOMI, OuiWifiHeuristicEnricher.lookupVendor("78:11:dc:11:22:33"))
        assertEquals(OuiVendor.ZTE, OuiWifiHeuristicEnricher.lookupVendor("00:15:eb:44:55:66"))
        assertEquals(OuiVendor.H3C, OuiWifiHeuristicEnricher.lookupVendor("00:0f:e2:01:02:03"))
        assertEquals(OuiVendor.RUIJIE, OuiWifiHeuristicEnricher.lookupVendor("00:11:ad:0a:0b:0c"))
        assertEquals("TP-Link", MacVendorHelper.getVendor("60:e3:27:12:34:56"))

        // Secondary virtual BSSID with LAA bit (0x02) flipped: 0x60 | 0x02 = 0x62
        assertEquals(OuiVendor.TPLINK, OuiWifiHeuristicEnricher.lookupVendor("62:e3:27:12:34:57"))
    }

    @Test
    fun enrichmentIsDeterministicRegardlessOfInputOrder() {
        val a = OuiWifiHeuristicEnricher.ProjectionEntry("60:e3:27:aa:bb:c0", "", "", 0, "")
        val b = OuiWifiHeuristicEnricher.ProjectionEntry("48:7d:2e:11:22:33", "", "", 0, "")
        val c = OuiWifiHeuristicEnricher.ProjectionEntry("28:d1:27:77:88:99", "", "", 0, "")

        val run1 = OuiWifiHeuristicEnricher.enrichBatch(listOf(a, b, c)).associateBy { it.bssid }
        val run2 = OuiWifiHeuristicEnricher.enrichBatch(listOf(c, a, b)).associateBy { it.bssid }

        for (bssid in listOf(a.bssid, b.bssid, c.bssid)) {
            assertEquals(run1[bssid], run2[bssid])
            val item = run1.getValue(bssid)
            assertTrue("SSID must not be blank", item.ssid.isNotBlank())
            assertFalse("Should not generate generic WIFI_XXXX placeholder", item.ssid.startsWith("WIFI_"))
            assertTrue("Frequency must be valid Wi-Fi frequency", WifiMetadataCodec.frequencyToChannel(item.frequency) != null)
            assertTrue("Capabilities must not be blank", item.capabilities.isNotBlank())
            assertTrue(item.heuristicEnriched)
        }
    }

    @Test
    fun realMetadataIsNeverOverwritten() {
        val real = OuiWifiHeuristicEnricher.ProjectionEntry(
            bssid = "60:e3:27:12:34:50",
            ssid = "Company-Real-WiFi",
            vendor = "TP-Link",
            frequency = 5180,
            capabilities = "[WPA2-EAP-CCMP][ESS]"
        )
        val wlocOnly = OuiWifiHeuristicEnricher.ProjectionEntry(
            bssid = "00:18:82:55:66:77",
            ssid = "",
            vendor = "",
            frequency = 2437, // e.g., Apple WLOC channel 6
            capabilities = ""
        )

        val enriched = OuiWifiHeuristicEnricher.enrichBatch(listOf(real, wlocOnly))
        assertEquals("Company-Real-WiFi", enriched[0].ssid)
        assertEquals(5180, enriched[0].frequency)
        assertEquals("[WPA2-EAP-CCMP][ESS]", enriched[0].capabilities)
        assertFalse(enriched[0].heuristicEnriched)

        // WLOC frequency must be preserved while missing SSID/caps/vendor are filled
        assertEquals(2437, enriched[1].frequency)
        assertEquals("Huawei", enriched[1].vendor)
        assertTrue(enriched[1].ssid.startsWith("HUAWEI-"))
        assertTrue(enriched[1].capabilities.isNotBlank())
        assertTrue(enriched[1].heuristicEnriched)
    }

    @Test
    fun dualBandSiblingsShareCoherentClusterAndBands() {
        val radio24 = OuiWifiHeuristicEnricher.ProjectionEntry(
            bssid = "60:e3:27:ab:cd:10",
            ssid = "",
            vendor = "",
            frequency = 2462,
            capabilities = ""
        )
        val radio5 = OuiWifiHeuristicEnricher.ProjectionEntry(
            bssid = "60:e3:27:ab:cd:11",
            ssid = "",
            vendor = "",
            frequency = 0,
            capabilities = ""
        )

        val enriched = OuiWifiHeuristicEnricher.enrichBatch(listOf(radio24, radio5))
        assertEquals(2462, enriched[0].frequency)
        assertTrue("Dual-band sibling should receive 5 GHz frequency, got ${enriched[1].frequency}", enriched[1].frequency >= 5000)
        assertTrue(enriched[0].ssid.startsWith("TP-LINK_"))
        assertTrue(enriched[1].ssid.startsWith("TP-LINK_5G_"))
        assertEquals(
            enriched[0].ssid.removePrefix("TP-LINK_"),
            enriched[1].ssid.removePrefix("TP-LINK_5G_")
        )

        // Sibling anchoring: if one sibling has a real SSID, the other derives a coherent 5G sibling name
        val anchored24 = radio24.copy(ssid = "StudioLab")
        val anchored = OuiWifiHeuristicEnricher.enrichBatch(listOf(anchored24, radio5))
        assertEquals("StudioLab", anchored[0].ssid)
        assertEquals("StudioLab_5G", anchored[1].ssid)
    }

    @Test
    fun enrichWifiJsonUpdatesNearbyAndConnectedConsistentWithChannel() {
        val wifiJson = JSONObject().apply {
            put("isConnected", true)
            put(
                "connectedWifi",
                JSONObject().apply {
                    put("bssid", "78:11:dc:aa:bb:10")
                    put("ssid", "")
                    put("vendor", "")
                    put("frequency", 0)
                    put("channel", 0)
                    put("capabilities", "")
                }
            )
            put(
                "nearbyWifi",
                JSONArray().put(
                    JSONObject().apply {
                        put("bssid", "78:11:dc:aa:bb:10")
                        put("ssid", "")
                        put("vendor", "")
                        put("frequency", 0)
                        put("channel", 0)
                        put("capabilities", "")
                    }
                ).put(
                    JSONObject().apply {
                        put("bssid", "00:0f:e2:10:20:30")
                        put("ssid", "")
                        put("vendor", "")
                        put("frequency", 0)
                        put("channel", 0)
                        put("capabilities", "")
                    }
                )
            )
        }

        OuiWifiHeuristicEnricher.enrichWifiJson(wifiJson)

        val connected = wifiJson.getJSONObject("connectedWifi")
        val nearby0 = wifiJson.getJSONArray("nearbyWifi").getJSONObject(0)
        val nearby1 = wifiJson.getJSONArray("nearbyWifi").getJSONObject(1)

        assertTrue(nearby0.getString("ssid").isNotBlank())
        assertEquals("Xiaomi", nearby0.getString("vendor"))
        assertTrue(nearby0.getInt("channel") > 0)
        assertEquals(
            WifiMetadataCodec.frequencyToChannel(nearby0.getInt("frequency")),
            nearby0.getInt("channel")
        )
        assertEquals("H3C", nearby1.getString("vendor"))
        assertTrue(nearby1.getString("ssid").startsWith("H3C_"))
        assertNotEquals(nearby0.getString("ssid"), nearby1.getString("ssid"))
        assertEquals("Xiaomi", connected.getString("vendor"))
        assertEquals(nearby0.getString("ssid"), connected.getString("ssid"))
        assertEquals(nearby0.getInt("frequency"), connected.getInt("frequency"))
        assertEquals(nearby0.getString("capabilities"), connected.getString("capabilities"))
    }

    @Test
    fun poiExtractionMapsChainsFiltersNonApsAndRespectsUtf832ByteLimit() {
        assertEquals("Starbucks", OuiWifiHeuristicEnricher.extractPoiSsidCandidate(NearbyPoiHint("星巴克(湖滨银泰店)", "餐饮服务;咖啡厅")))
        assertEquals("Atour_Guest", OuiWifiHeuristicEnricher.extractPoiSsidCandidate(NearbyPoiHint("杭州西湖亚朵酒店", "住宿服务;宾馆酒店", "100100")))
        assertEquals("luckincoffee", OuiWifiHeuristicEnricher.extractPoiSsidCandidate(NearbyPoiHint("瑞幸咖啡(延安路店)", "餐饮服务;咖啡厅")))

        assertNull(OuiWifiHeuristicEnricher.extractPoiSsidCandidate(NearbyPoiHint("公共厕所", "生活服务;公共厕所")))
        assertNull(OuiWifiHeuristicEnricher.extractPoiSsidCandidate(NearbyPoiHint("银泰停车场出口", "交通设施;停车场")))
        assertNull(OuiWifiHeuristicEnricher.extractPoiSsidCandidate(NearbyPoiHint("工商银行ATM", "金融保险;ATM")))

        val longVenue = OuiWifiHeuristicEnricher.extractPoiSsidCandidate(
            NearbyPoiHint("杭州西湖湖滨国际高端商业科技文化综合广场大楼", "商务住宅;楼宇", "120201")
        )
        assertTrue(longVenue != null && longVenue.isNotBlank())
        assertTrue(
            "Base SSID must stay well within 32 UTF-8 bytes for _5G suffix, got ${longVenue!!.toByteArray(Charsets.UTF_8).size}",
            longVenue.toByteArray(Charsets.UTF_8).size <= 26
        )
    }

    @Test
    fun poiFusionPrioritizesEnterpriseApsProtectsIspOntsAndAvoidsDuplicates() {
        val pois = listOf(
            NearbyPoiHint("星巴克(湖滨店)", "餐饮服务;咖啡厅", "050500", 25),
            NearbyPoiHint("亚朵酒店(西湖店)", "住宿服务;酒店", "100100", 40),
            NearbyPoiHint("湖滨停车场入口", "交通设施;停车场", "150900", 15),
            NearbyPoiHint("瑞幸咖啡(龙翔桥店)", "餐饮服务;咖啡厅", "050500", 60)
        )
        val h3c24 = OuiWifiHeuristicEnricher.ProjectionEntry("00:0f:e2:10:20:30", "", "", 2437, "")
        val h3c5 = OuiWifiHeuristicEnricher.ProjectionEntry("00:0f:e2:10:20:31", "", "", 0, "")
        val ruijie = OuiWifiHeuristicEnricher.ProjectionEntry("00:11:ad:22:33:44", "", "", 2412, "")
        val zteOnt = OuiWifiHeuristicEnricher.ProjectionEntry("00:15:eb:55:66:77", "", "", 2462, "")

        val enriched = OuiWifiHeuristicEnricher.enrichBatch(listOf(h3c24, h3c5, ruijie, zteOnt), pois)

        // Enterprise dual-band cluster gets a chain venue + coherent _5G sibling
        assertEquals("Starbucks", enriched[0].ssid)
        assertEquals("Starbucks_5G", enriched[1].ssid)
        // Second unrelated enterprise AP gets the next distinct venue (no duplicate Starbucks)
        assertEquals("Atour_Guest", enriched[2].ssid)
        // ISP ONT never adopts a commercial POI shop name
        assertTrue(
            "ISP ONT should keep carrier naming, got ${enriched[3].ssid}",
            enriched[3].ssid.startsWith("ChinaNet-") || enriched[3].ssid.startsWith("CMCC-") || enriched[3].ssid.startsWith("CU_")
        )
        // Every generated SSID strictly respects 32-byte UTF-8 Wi-Fi limit
        for (item in enriched) {
            assertTrue(item.ssid.toByteArray(Charsets.UTF_8).size <= 32)
        }
    }

    @Test
    fun nearbyPoiCachePersistsAcrossReloadsAndExpiresByTtl() {
        val dir = Files.createTempDirectory("nearby_poi_cache_test").toFile()
        try {
            val file = File(dir, "nearby_poi_cache.json")
            var now = 1_700_000_000_000L
            val writer = NearbyPoiCache(file, clock = { now })
            val pois = listOf(NearbyPoiHint("星巴克(西湖店)", "咖啡厅", "050500", 30))
            writer.put(30.2512, 120.1631, pois)

            // Reload from disk with nearby coordinate in same ~110m grid (30.251, 120.163)
            val reader = NearbyPoiCache(file, clock = { now })
            val hit = reader.peek(30.2514, 120.1634)
            assertEquals(1, hit?.size)
            assertEquals("星巴克(西湖店)", hit?.first()?.title)

            // After 8 days TTL expires
            now += 8L * 24 * 60 * 60_000L
            assertNull(reader.peek(30.2512, 120.1631))
        } finally {
            dir.deleteRecursively()
        }
    }
}
