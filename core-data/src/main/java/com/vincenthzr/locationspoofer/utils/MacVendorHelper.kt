package com.vincenthzr.locationspoofer.utils

object MacVendorHelper {
    private val legacyVendorMap = mapOf(
        "00:14:22" to "Dell",
        "cc:2d:e0" to "Routerboard",
        "44:a8:42" to "Cisco Meraki",
        "00:25:9c" to "Cisco-Linksys",
        "60:e3:27" to "TP-Link",
        "b0:95:75" to "TP-Link",
        "10:41:7f" to "TP-Link",
        "88:25:93" to "Tenda",
        "c8:3a:35" to "Tenda",
        "48:7d:2e" to "Huawei",
        "e0:19:1d" to "Huawei",
        "34:12:f9" to "Huawei",
        "28:d1:27" to "ZTE",
        "64:13:6c" to "ZTE",
        "78:11:dc" to "Xiaomi",
        "50:64:2b" to "Xiaomi",
        "74:da:88" to "Edimax",
        "c0:25:e9" to "Netgear",
        "20:76:93" to "ASUS",
        "b4:fb:e4" to "D-Link",
        "fc:d7:33" to "H3C",
        "3c:37:86" to "Ruijie",
        "00:00:0c" to "Cisco",
        "00:03:0f" to "Digital Equipment Corporation",
        "00:05:5d" to "D-Link"
    )

    fun getVendor(bssid: String?): String {
        if (bssid.isNullOrEmpty()) return "Unknown"
        val cleanBssid = bssid.trim().lowercase()
        if (cleanBssid.length < 8) return "Unknown"
        val oui = cleanBssid.substring(0, 8)
        val resolved = OuiWifiHeuristicEnricher.lookupVendor(cleanBssid)
        if (resolved != OuiVendor.UNKNOWN) return resolved.displayName
        return legacyVendorMap[oui] ?: "Unknown"
    }

    fun frequencyToChannel(freq: Int): Int {
        return WifiMetadataCodec.frequencyToChannel(freq) ?: 0
    }
}
