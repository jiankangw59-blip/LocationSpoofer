package com.vincenthzr.locationspoofer.viewmodel

import androidx.lifecycle.viewModelScope
import com.vincenthzr.locationspoofer.utils.capturedCellDbmForStorage
import com.vincenthzr.locationspoofer.data.db.LocationRecord
import com.vincenthzr.locationspoofer.data.db.LocationWifi
import com.vincenthzr.locationspoofer.data.db.WifiDevice
import com.vincenthzr.locationspoofer.data.model.ImportExportCounts
import com.vincenthzr.locationspoofer.data.model.ImportExportSelection
import com.vincenthzr.locationspoofer.data.model.RoutePoint
import com.vincenthzr.locationspoofer.data.model.SavedLocation
import com.vincenthzr.locationspoofer.data.model.AppMapType
import com.vincenthzr.locationspoofer.data.model.MapEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString

// MainViewModel 的环境数据序列化、导出与导入相关扩展函数

internal fun MainViewModel.parseRoutePoints(json: String): List<RoutePoint> {
    return try {
        val arr = org.json.JSONArray(json)
        (0 until arr.length()).map { i ->
            val obj = arr.getJSONObject(i)
            RoutePoint(obj.getDouble("lat"), obj.getDouble("lng"))
        }
    } catch (e: Exception) {
        emptyList()
    }
}

internal suspend fun MainViewModel.saveEnvironmentData(
    lat: Double,
    lng: Double,
    wifiJson: String,
    cellJson: String,
    bluetoothJson: String,
    mergeNearby: Boolean = false,
    collectionRouteId: Long? = null,
    collectionTimestampMs: Long = System.currentTimeMillis(),
    onCellSaved: ((Int, String) -> Unit)? = null
): Long {
    val existingLocation = if (mergeNearby) null else environmentDao.findLocationByCoordinates(lat, lng)
    val locId = if (mergeNearby) {
        environmentDao.findOrCreateCollectionLocation(lat, lng, collectionRouteId, collectionTimestampMs)
    } else if (existingLocation != null) {
        // REPLACE 会删除父记录并级联清空已有设备关联，复用点位只更新时间。
        environmentDao.updateCollectionTimestamp(existingLocation.id, System.currentTimeMillis())
        existingLocation.id
    } else {
        environmentDao.insertLocation(
            com.vincenthzr.locationspoofer.data.db.LocationRecord(
                lat = lat,
                lng = lng
            )
        )
    }

    try {
        val wifiObj = org.json.JSONObject(wifiJson)
        val isConnected = wifiObj.optBoolean("isConnected", false)
        val nearbyArr = wifiObj.optJSONArray("nearbyWifi")
        val prior = if (isConnected || nearbyArr != null) environmentDao.getCompleteLocationById(locId) else null
        if (isConnected && wifiObj.has("connectedWifi")) {
            val conn = wifiObj.getJSONObject("connectedWifi")
            val bssid = conn.optString("bssid")
            val stored = prior?.connectedWifi?.takeIf { it.bssid.equals(bssid, ignoreCase = true) }
            val connWifi = com.vincenthzr.locationspoofer.data.db.LocationConnectedWifi(
                locationId = locId,
                bssid = bssid,
                ssid = conn.optString("ssid").ifBlank { stored?.ssid.orEmpty() },
                vendor = conn.optString("vendor").ifBlank { stored?.vendor.orEmpty() },
                macAddress = conn.optString("macAddress"),
                frequency = conn.optInt("frequency").takeIf { it > 0 } ?: stored?.frequency ?: 0,
                linkSpeed = conn.optInt("linkSpeed"),
                level = conn.optInt("level"),
                capabilities = conn.optString("capabilities").ifBlank { stored?.capabilities.orEmpty() },
                networkId = conn.optInt("networkId"),
                wifiStandard = conn.optInt("wifiStandard")
            )
            environmentDao.insertConnectedWifi(connWifi)
        }

        if (nearbyArr != null) {
            val observations = (0 until nearbyArr.length()).map { nearbyArr.getJSONObject(it) }
                .mapNotNull { item -> item.optString("bssid").trim().takeIf(String::isNotEmpty)?.let { it to item } }
                .associateBy { (bssid, _) -> bssid.lowercase() }
            val known = observations.keys.chunked(200).flatMap { environmentDao.getWifiDevicesIgnoringCase(it) }
                .groupBy { it.bssid.lowercase() }
            val linked = prior?.wifis.orEmpty().groupBy { it.device.bssid.lowercase() }
            for ((canonical, observation) in observations) {
                val (bssid, obj) = observation
                val localLinks = linked[canonical].orEmpty()
                val priorLink = localLinks.firstOrNull { it.locationWifi.remoteSource == null } ?: localLinks.firstOrNull()
                val candidates = known[canonical].orEmpty()
                val withFrequency = candidates.firstOrNull { it.frequency > 0 }
                val stored = priorLink?.device ?: withFrequency ?: candidates.firstOrNull()
                val storageBssid = stored?.bssid ?: bssid
                val frequency = obj.optInt("frequency", 0).takeIf { it > 0 }
                    ?: stored?.frequency?.takeIf { it > 0 } ?: withFrequency?.frequency ?: 0
                environmentDao.insertWifiDevice(
                    WifiDevice(
                        bssid = storageBssid,
                        ssid = obj.optString("ssid").ifBlank { stored?.ssid.orEmpty() },
                        frequency = frequency,
                        capabilities = obj.optString("capabilities").ifBlank { stored?.capabilities.orEmpty() },
                        vendor = obj.optString("vendor").ifBlank { stored?.vendor.orEmpty() }
                    )
                )
                environmentDao.insertLocationWifi(
                    LocationWifi(
                        locationId = locId,
                        bssid = storageBssid,
                        level = obj.optInt("level", 0)
                    )
                )
            }
        }
    } catch (e: org.json.JSONException) {
        e.printStackTrace()
    }

    try {
        val cellArr = org.json.JSONArray(cellJson)
        for (i in 0 until cellArr.length()) {
            val obj = cellArr.getJSONObject(i)
            val type =
                normalizeCellType(obj.optString("type", obj.optString("radio", "UNKNOWN")))
            val area = cellArea(obj)
            val identity = cellIdentity(obj)
            val tac = when (type) {
                "LTE", "NR" -> area
                else -> positiveCellInt(obj, "tac", default = 0)
            }
            val lac = when (type) {
                "GSM", "WCDMA" -> area
                else -> positiveCellInt(obj, "lac", default = 0)
            }
            val ci = when (type) {
                "LTE" -> identity
                else -> positiveCellInt(obj, "ci", default = 0)
            }
            val cid = when (type) {
                "GSM", "WCDMA" -> identity
                else -> positiveCellInt(obj, "cid", default = 0)
            }
            val nci = if (type == "NR") {
                obj.optLong("nci", identity.toLong()).takeIf { it > 0L } ?: identity.toLong()
            } else {
                obj.optLong("nci", 0L)
            }
            val basestationId = if (type == "CDMA") {
                positiveCellInt(obj, "basestationId", "cellid", "cell", default = 0)
            } else {
                positiveCellInt(obj, "basestationId", default = 0)
            }
            if (area <= 0 && identity <= 0 && basestationId <= 0 && nci <= 0) continue
            val cellKey = "${type}_${positiveCellInt(obj, "mcc", default = 460)}_${
                positiveCellInt(
                    obj,
                    "mnc",
                    "net",
                    default = 0
                )
            }_${tac}_${ci}_${cid}_${basestationId}_${nci}"
            val device = com.vincenthzr.locationspoofer.data.db.CellDevice(
                cellKey = cellKey, type = type,
                mcc = positiveCellInt(obj, "mcc", default = 460),
                mnc = positiveCellInt(obj, "mnc", "net", default = 0),
                tac = tac, ci = ci,
                pci = obj.optInt("pci", Int.MAX_VALUE).takeIf { it in 0..if (type == "NR") 1007 else 503 } ?: Int.MAX_VALUE,
                lac = lac, cid = cid,
                psc = positiveCellInt(obj, "psc", default = 0),
                nci = nci,
                networkId = positiveCellInt(obj, "networkId", default = 0),
                systemId = positiveCellInt(obj, "systemId", default = 0),
                basestationId = basestationId
            )
            environmentDao.insertCellDevice(device)
            environmentDao.insertLocationCell(
                com.vincenthzr.locationspoofer.data.db.LocationCell(
                    locId,
                    cellKey,
                    capturedCellDbmForStorage(obj) { cellSignalDbm(obj, i) },
                    obj.optBoolean("isRegistered", false)
                )
            )
            onCellSaved?.invoke(i, cellKey)
        }
    } catch (e: org.json.JSONException) {
    }

    try {
        val btArr = org.json.JSONArray(bluetoothJson)
        for (i in 0 until btArr.length()) {
            val obj = btArr.getJSONObject(i)
            val address = obj.optString("address").trim().uppercase(java.util.Locale.ROOT)
            if (address.isEmpty()) continue
            val existing = environmentDao.getBluetoothDevice(address)
            val (mergedName, mergedHex) = com.vincenthzr.locationspoofer.utils.mergeBluetoothMetadata(
                existingName = existing?.name,
                existingHex = existing?.scanRecordHex,
                newName = obj.optString("name", ""),
                newHex = obj.optString("scanRecordHex", "")
            )
            environmentDao.insertBluetoothDevice(
                com.vincenthzr.locationspoofer.data.db.BluetoothDevice(
                    address,
                    mergedName,
                    mergedHex
                )
            )
            environmentDao.insertLocationBluetooth(
                com.vincenthzr.locationspoofer.data.db.LocationBluetooth(
                    locId,
                    address,
                    obj.optInt("rssi", -60)
                )
            )
        }
    } catch (e: org.json.JSONException) {
    }
    return locId
}

internal fun MainViewModel.locationToJson(
    records: List<com.vincenthzr.locationspoofer.data.db.CompleteLocation>,
    targetLat: Double,
    targetLng: Double
): Triple<String, String, String> {
    if (records.isEmpty()) return Triple("{}", "[]", "[]")

    val weights = records.mapIndexed { i, it ->
        if (i == 0 && (it.location.id == pinnedLocationRecordId || it.location.selectedWifiBssid != null)) {
            1000.0
        } else {
            val rLat = Math.toRadians(it.location.lat - targetLat)
            val rLng = Math.toRadians(it.location.lng - targetLng)
            val rA = kotlin.math.sin(rLat / 2).let { v -> v * v } + kotlin.math.cos(
                Math.toRadians(targetLat)
            ) * kotlin.math.cos(Math.toRadians(it.location.lat)) * kotlin.math.sin(rLng / 2)
                .let { v -> v * v }
            val dist =
                2 * 6378137.0 * kotlin.math.atan2(kotlin.math.sqrt(rA), kotlin.math.sqrt(1 - rA))
            val safeDist = kotlin.math.max(dist, 1.0)
            1.0 / (safeDist * safeDist)
        }
    }

    val closestRecord = records.firstOrNull()
    val explicitWifiBssid = closestRecord?.location?.selectedWifiBssid
    val explicitWifi =
        if (explicitWifiBssid != null && explicitWifiBssid != "__NONE__") {
            closestRecord.wifis.find { it.device.bssid.equals(explicitWifiBssid, ignoreCase = true) }
        } else null

    val closestConnectedWifi = closestRecord?.connectedWifi
    val connectedObj = if (explicitWifiBssid == "__NONE__") {
        null
    } else if (explicitWifi != null) {
        val frequency = explicitWifi.effectiveFrequencyMHz
        org.json.JSONObject().apply {
            put("ssid", explicitWifi.device.ssid)
            put("bssid", explicitWifi.device.bssid)
            put("vendor", explicitWifi.device.vendor)
            put("macAddress", explicitWifi.device.bssid)
            put("frequency", frequency)
            put(
                "channel",
                com.vincenthzr.locationspoofer.utils.MacVendorHelper.frequencyToChannel(
                    frequency
                )
            )
            put("linkSpeed", 65)
            put("level", explicitWifi.locationWifi.level)
            put("capabilities", explicitWifi.device.capabilities)
            put("networkId", 1)
            put("wifiStandard", 6)
        }
    } else if (closestConnectedWifi != null && (explicitWifiBssid == null || explicitWifiBssid.equals(closestConnectedWifi.bssid, ignoreCase = true))) {
        val cw = closestConnectedWifi
        org.json.JSONObject().apply {
            put("ssid", cw.ssid)
            put("bssid", cw.bssid)
            put("vendor", cw.vendor)
            put("macAddress", cw.macAddress)
            put("frequency", cw.frequency)
            put(
                "channel",
                com.vincenthzr.locationspoofer.utils.MacVendorHelper.frequencyToChannel(cw.frequency)
            )
            put("linkSpeed", cw.linkSpeed)
            put("level", cw.level)
            put("capabilities", cw.capabilities)
            put("networkId", cw.networkId)
            put("wifiStandard", cw.wifiStandard)
        }
    } else {
        null
    }

    // 2. 插值附近的 Wi-Fi
    val wifiMap = mutableMapOf<String, com.vincenthzr.locationspoofer.data.db.LocationWithWifi>()
    val wifiLevels = mutableMapOf<String, Double>()
    val wifiWeights = mutableMapOf<String, Double>()

    records.forEachIndexed { i, rec ->
        rec.wifis.forEach { rw ->
            val bssid = rw.device.bssid.lowercase()
            if (!wifiMap.containsKey(bssid)) wifiMap[bssid] = rw
            wifiLevels[bssid] = (wifiLevels[bssid] ?: 0.0) + rw.locationWifi.level * weights[i]
            wifiWeights[bssid] = (wifiWeights[bssid] ?: 0.0) + weights[i]
        }
    }

    val nearbyArr = org.json.JSONArray()
    wifiMap.forEach { (bssid, rw) ->
        val w = wifiWeights[bssid]!!
        val interpolatedLevel = (wifiLevels[bssid]!! / w).toInt()
        val frequency = rw.effectiveFrequencyMHz
        val obj = org.json.JSONObject().apply {
            put("bssid", rw.device.bssid)
            put("ssid", rw.device.ssid)
            put("vendor", rw.device.vendor)
            put("frequency", frequency)
            put(
                "channel",
                com.vincenthzr.locationspoofer.utils.MacVendorHelper.frequencyToChannel(frequency)
            )
            put("capabilities", rw.device.capabilities)
            put("level", interpolatedLevel)
        }
        nearbyArr.put(obj)
    }

    val hasConnected = connectedObj != null
    val wifiResultObj = org.json.JSONObject().apply {
        put("isConnected", hasConnected)
        put("connectedWifi", connectedObj ?: org.json.JSONObject.NULL)
        put("nearbyWifi", nearbyArr)
    }
    if (settingsRepository.ouiHeuristicEnrich) {
        val nearbyPois = nearbyPoiProvider.peekCached(targetLat, targetLng)
        com.vincenthzr.locationspoofer.utils.OuiWifiHeuristicEnricher.enrichWifiJson(wifiResultObj, nearbyPois)
    }
    val wifiArr = wifiResultObj // 根据需要赋值以匹配其余的方法变量，或者直接返回 wifiResultObj.toString()


    val cellMap = mutableMapOf<String, com.vincenthzr.locationspoofer.data.db.LocationWithCell>()
    val cellDbms = mutableMapOf<String, Double>()
    val cellWeights = mutableMapOf<String, Double>()

    records.forEachIndexed { i, rec ->
        rec.cells.forEach { rc ->
            val cellKey = rc.device.cellKey
            if (!cellMap.containsKey(cellKey)) cellMap[cellKey] = rc
            cellDbms[cellKey] = (cellDbms[cellKey] ?: 0.0) + rc.locationCell.dbm * weights[i]
            cellWeights[cellKey] = (cellWeights[cellKey] ?: 0.0) + weights[i]
        }
    }

    val explicitCellKey = closestRecord?.location?.selectedCellKey
    val towerPositions = remoteCellRepository.peekLatest()?.points.orEmpty().associateBy { point ->
        val identity = point.identity
        "${identity.radio}/${identity.mcc}/${identity.mnc}/${identity.tac}/${identity.id}"
    }
    val targetWgs84 = com.vincenthzr.locationspoofer.utils.CoordinateUtils.gcj02ToWgs84(targetLat, targetLng)
    val cellArr = org.json.JSONArray()
    val cellList = mutableListOf<org.json.JSONObject>()
    cellMap.forEach { (cellKey, rc) ->
        val w = cellWeights[cellKey]!!
        val interpolatedDbm = (cellDbms[cellKey]!! / w).toInt()
        val obj = org.json.JSONObject()
        obj.put("type", rc.device.type)
        obj.put("mcc", rc.device.mcc)
        obj.put("mnc", rc.device.mnc)
        obj.put("tac", rc.device.tac)
        obj.put("ci", rc.device.ci)
        obj.put("pci", rc.device.pci)
        obj.put("lac", rc.device.lac)
        obj.put("cid", rc.device.cid)
        obj.put("psc", rc.device.psc)
        obj.put("nci", rc.device.nci)
        obj.put("networkId", rc.device.networkId)
        obj.put("systemId", rc.device.systemId)
        obj.put("basestationId", rc.device.basestationId)
        obj.put("dbm", interpolatedDbm)
        val towerKey = "${rc.device.type}/${rc.device.mcc}/${rc.device.mnc}/${rc.device.tac}/" +
            if (rc.device.type == "NR") rc.device.nci else rc.device.ci
        towerPositions[towerKey]?.let { point ->
            obj.put("distance_m", com.vincenthzr.locationspoofer.utils.GeoMath.distance(targetWgs84,
                com.vincenthzr.locationspoofer.utils.CoordinateUtils.LatLng(point.latitude, point.longitude)))
        }
        val isReg =
            if (explicitCellKey != null) cellKey.equals(explicitCellKey, ignoreCase = true) else rc.locationCell.isRegistered
        obj.put("isRegistered", isReg)
        if (isReg) {
            cellList.add(0, obj)
        } else {
            cellList.add(obj)
        }
    }
    // Filter the simulation output to a single coherent carrier & radio matching the handset's
    // active SIM operator(s), while leaving the stored multi-carrier source records untouched.
    val simOperators = readActiveSimOperators(context)
    val realisticIndices = com.vincenthzr.locationspoofer.utils.VisibleCells.filterRealisticIndices(
        cellList.map { cell ->
            com.vincenthzr.locationspoofer.utils.VisibleCells.CellScopeMeta(
                radio = cell.optString("type", "LTE"),
                mcc = cell.optInt("mcc", 0),
                mnc = cell.optInt("mnc", 0),
                registered = cell.optBoolean("isRegistered", false),
                dbm = cell.optInt("dbm", -140)
            )
        },
        simOperators = simOperators,
        hasExplicitServing = explicitCellKey != null
    )
    val scopedCellList = if (realisticIndices.isNotEmpty()) realisticIndices.map { cellList[it] }.toMutableList() else cellList
    // Remote databases contain tower identities, not this handset's attachment state.
    // Choose a serving cell in the simulation output only; keep the source records intact.
    if (scopedCellList.isNotEmpty() && scopedCellList.none { it.optBoolean("isRegistered") }) {
        val serving = scopedCellList.maxByOrNull { it.optInt("dbm", -140) }!!
        serving.put("isRegistered", true)
        scopedCellList.remove(serving)
        scopedCellList.add(0, serving)
    }
    val selectedCells = com.vincenthzr.locationspoofer.utils.VisibleCells.select(scopedCellList.map { cell ->
        val radio = cell.optString("type").uppercase(java.util.Locale.ROOT)
        val area = if (radio in setOf("GSM", "WCDMA", "UMTS")) cell.optInt("lac") else cell.optInt("tac")
        val identity = when (radio) {
            "NR" -> cell.optLong("nci").toString()
            "GSM", "WCDMA", "UMTS" -> cell.optLong("cid").toString()
            "CDMA" -> "${cell.optInt("networkId")}/${cell.optInt("systemId")}/${cell.optInt("basestationId")}"
            else -> cell.optLong("ci").toString()
        }
        com.vincenthzr.locationspoofer.utils.VisibleCells.Candidate(
            "$radio/${cell.optInt("mcc")}/${cell.optInt("mnc")}/$area/$identity",
            cell.optInt("dbm", -100), cell.optBoolean("isRegistered"),
            cell.optDouble("distance_m", Double.NaN).takeIf { it.isFinite() && it >= 0 })
    })
    selectedCells.forEachIndexed { index, source -> cellArr.put(scopedCellList[source].put("isRegistered", index == 0)) }

    val btMap =
        mutableMapOf<String, com.vincenthzr.locationspoofer.data.db.LocationWithBluetooth>()
    val btRssis = mutableMapOf<String, Double>()
    val btWeights = mutableMapOf<String, Double>()

    records.forEachIndexed { i, rec ->
        rec.bluetooths.forEach { rb ->
            val address = rb.device.address
            if (!btMap.containsKey(address)) btMap[address] = rb
            btRssis[address] =
                (btRssis[address] ?: 0.0) + rb.locationBluetooth.rssi * weights[i]
            btWeights[address] = (btWeights[address] ?: 0.0) + weights[i]
        }
    }

    val explicitBtAddress = closestRecord?.location?.selectedBluetoothAddress
    val btArr = org.json.JSONArray()
    val btList = mutableListOf<org.json.JSONObject>()
    btMap.forEach { (address, rb) ->
        val w = btWeights[address]!!
        val interpolatedRssi = (btRssis[address]!! / w).toInt()
        val obj = org.json.JSONObject()
        obj.put("address", address)
        obj.put("name", rb.device.name)
        obj.put("scanRecordHex", rb.device.scanRecordHex)
        obj.put("rssi", interpolatedRssi)
        val isSelectedBt = explicitBtAddress != null && explicitBtAddress.equals(address, ignoreCase = true)
        if (isSelectedBt) {
            obj.put("isConnected", true)
            btList.add(0, obj)
        } else {
            btList.add(obj)
        }
    }
    btList.forEach { btArr.put(it) }

    return Triple(wifiArr.toString(), cellArr.toString(), btArr.toString())
}

/** 供导出对话框展示"当前设备上每个分类各有多少条" */

internal fun MainViewModel.collectExportCounts(onResult: (ImportExportCounts) -> Unit) {
    viewModelScope.launch(Dispatchers.IO) {
        val counts = try {
            ImportExportCounts(
                locations = environmentDao.getAllCompleteLocations().count { it.location.collectionRouteId == null } + environmentDao.getCollectionRoutes().size,
                savedLocations = settingsRepository.getSavedLocations().size,
                savedRoutes = locationRepository.getAllSavedRoutesList().size,
                appCoordinateSystems = settingsRepository.getAppCoordinateSystems().size,
                settings = 1,
                apiKeys = listOf(
                    settingsRepository.getAmapApiKey(),
                    settingsRepository.getBaiduApiKey(),
                    settingsRepository.getGoogleApiKey(),
                    settingsRepository.getWigleApiToken(),
                    settingsRepository.getOpencellidApiToken()
                ).count { it.isNotBlank() }
            )
        } catch (e: Exception) {
            e.printStackTrace()
            ImportExportCounts()
        }
        launch(Dispatchers.Main) { onResult(counts) }
    }
}

internal fun MainViewModel.exportEnvironmentData(
    uri: android.net.Uri,
    selection: ImportExportSelection = ImportExportSelection(),
    onResult: (Boolean) -> Unit = {}
) {
    viewModelScope.launch(Dispatchers.IO) {
        try {
            // 未勾选的分类直接留空/留 null，不写进文件
            val locations = if (selection.locations) environmentDao.getAllCompleteLocations().filter { it.location.collectionRouteId == null } else emptyList()
            val collectionRoutes = if (selection.locations) environmentDao.getCollectionRoutes() else emptyList()
            val savedLocations = if (selection.savedLocations) settingsRepository.getSavedLocations() else emptyList()
            val savedRoutes = if (selection.savedRoutes) locationRepository.getAllSavedRoutesList() else emptyList()
            val appCoordinateSystems =
                if (selection.appCoordinateSystems) settingsRepository.getAppCoordinateSystems() else emptyMap()
            val settings = if (selection.settings) {
                com.vincenthzr.locationspoofer.data.db.ExportedSettings(
                    mockWifi = settingsRepository.mockWifi,
                    mockCell = settingsRepository.mockCell,
                    mockBluetooth = settingsRepository.mockBluetooth,
                    enableJitter = settingsRepository.enableJitter,
                    pointHeightAutomatic = settingsRepository.pointHeightAutomatic,
                    altitude = settingsRepository.altitude,
                    altitudeVariationM = settingsRepository.altitudeVariationM,
                    satelliteCount = settingsRepository.satelliteCount,
                    mapType = settingsRepository.getMapType(),
                    mapEngine = settingsRepository.getMapEngine()
                )
            } else null
            val apiKeys = if (selection.apiKeys) {
                com.vincenthzr.locationspoofer.data.db.ExportedApiKeys(
                    amapApiKey = settingsRepository.getAmapApiKey(),
                    baiduApiKey = settingsRepository.getBaiduApiKey(),
                    googleApiKey = settingsRepository.getGoogleApiKey(),
                    wigleApiToken = settingsRepository.getWigleApiToken(),
                    opencellidApiToken = settingsRepository.getOpencellidApiToken()
                )
            } else null

            val dataPackage = com.vincenthzr.locationspoofer.data.db.LocationSpooferDataPackage(
                version = 4,
                exportTimestamp = System.currentTimeMillis(),
                appVersion = "2.0.0",
                locations = locations,
                collectionRoutes = collectionRoutes,
                savedLocations = savedLocations,
                savedRoutes = savedRoutes,
                appCoordinateSystems = appCoordinateSystems,
                settings = settings,
                apiKeys = apiKeys
            )

            val json = kotlinx.serialization.json.Json {
                prettyPrint = true
                encodeDefaults = true
                ignoreUnknownKeys = true
            }
            val jsonStr = json.encodeToString(dataPackage)

            // 优先用 "wt"（write + truncate）而不是默认的 "w"：
            // SAF 的 "w" 对多数 DocumentsProvider 不会截断原文件，当新内容比旧内容短时，
            // 旧文件的尾巴会残留在后面，导出的 JSON 直接损坏。
            // 但少数 OEM 的 DocumentsProvider 不认 "t" 标志会直接抛异常，
            // 所以失败时降级回 "w"，保证导出至少能成功而不是彻底不可用。
            val bytes = jsonStr.toByteArray(Charsets.UTF_8)
            val written = try {
                context.contentResolver.openOutputStream(uri, "wt")
            } catch (e: Exception) {
                e.printStackTrace()
                context.contentResolver.openOutputStream(uri)
            }?.use { outputStream ->
                outputStream.write(bytes)
                outputStream.flush()
                true
            } ?: false

            launch(Dispatchers.Main) { onResult(written) }
        } catch (e: Exception) {
            e.printStackTrace()
            launch(Dispatchers.Main) { onResult(false) }
        }
    }
}

/**
 * 兼容入口：解析并全量导入（API 密钥除外，避免静默覆盖掉用户自己的密钥）。
 * 需要按分类选择时走 parseImportPackage + applyImportPackage。
 */

internal fun MainViewModel.importEnvironmentData(uri: android.net.Uri, onComplete: () -> Unit) {
    parseImportPackage(uri) { pkg ->
        if (pkg == null) onComplete()
        else applyImportPackage(pkg, ImportExportSelection(), onComplete)
    }
}

/** 只解析不落库：先让用户看清文件里有什么，再决定导入哪些分类 */

internal fun MainViewModel.parseImportPackage(
    uri: android.net.Uri,
    onParsed: (com.vincenthzr.locationspoofer.data.db.LocationSpooferDataPackage?) -> Unit
) {
    viewModelScope.launch(Dispatchers.IO) {
        val parsed = try {
            parseImportPackageInternal(uri)
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
        launch(Dispatchers.Main) { onParsed(parsed) }
    }
}

private fun MainViewModel.parseImportPackageInternal(
    uri: android.net.Uri
): com.vincenthzr.locationspoofer.data.db.LocationSpooferDataPackage? {
    val jsonStr = context.contentResolver.openInputStream(uri)?.use { inputStream ->
        inputStream.bufferedReader().use { it.readText() }
    } ?: return null

    val json = kotlinx.serialization.json.Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        encodeDefaults = true
    }

    // 1. 优先按标准数据包格式解析（version 2 的文件没有 settings/apiKeys 字段，会落到默认 null）
    val pkg = try {
        json.decodeFromString<com.vincenthzr.locationspoofer.data.db.LocationSpooferDataPackage>(jsonStr)
    } catch (e: Exception) {
        null
    }
    val pkgHasContent = pkg != null && (
            pkg.locations.isNotEmpty() || pkg.collectionRoutes.isNotEmpty() || pkg.savedLocations.isNotEmpty() ||
                    pkg.savedRoutes.isNotEmpty() || pkg.appCoordinateSystems.isNotEmpty() ||
                    pkg.settings != null || pkg.apiKeys != null
            )
    if (pkgHasContent) return pkg

    // 2. 兼容旧版本历史 JSON 导出格式 (List<CompleteLocation> 或 List<SavedLocation>)
    try {
        val legacyLocations =
            json.decodeFromString<List<com.vincenthzr.locationspoofer.data.db.CompleteLocation>>(jsonStr)
        if (legacyLocations.isNotEmpty()) {
            return com.vincenthzr.locationspoofer.data.db.LocationSpooferDataPackage(locations = legacyLocations)
        }
    } catch (e: Exception) {
        try {
            val legacySaved = json.decodeFromString<List<SavedLocation>>(jsonStr)
            if (legacySaved.isNotEmpty()) {
                return com.vincenthzr.locationspoofer.data.db.LocationSpooferDataPackage(savedLocations = legacySaved)
            }
        } catch (e2: Exception) {
            e2.printStackTrace()
        }
    }

    return pkg
}

/** 按用户勾选的分类落库，各分类的合并语义与此前保持一致 */

internal fun MainViewModel.applyImportPackage(
    pkg: com.vincenthzr.locationspoofer.data.db.LocationSpooferDataPackage,
    selection: ImportExportSelection,
    onComplete: () -> Unit
) {
    viewModelScope.launch(Dispatchers.IO) {
        try {
            // 安全导入环境定位点 (通过 copy(id = 0) 消除主键冲突，并正确绑定关联设备外键)
            if (selection.locations) {
                pkg.locations.forEach { environmentDao.insertCompleteLocationData(it) }
                pkg.collectionRoutes.forEach { environmentDao.insertCompleteCollectionRoute(it) }
            }

            // 合并收藏点位 (避免重复点位)
            if (selection.savedLocations && pkg.savedLocations.isNotEmpty()) {
                val currentSaved = settingsRepository.getSavedLocations().toMutableList()
                pkg.savedLocations.forEach { loc ->
                    if (currentSaved.none { it.name == loc.name && it.lat == loc.lat && it.lng == loc.lng }) {
                        currentSaved.add(loc)
                    }
                }
                settingsRepository.setSavedLocations(currentSaved)
            }

            // 合并保存的路线
            if (selection.savedRoutes && pkg.savedRoutes.isNotEmpty()) {
                pkg.savedRoutes.forEach { route ->
                    locationRepository.insertSavedRouteEntity(route.copy(id = 0))
                }
            }

            // 合并应用坐标系配置
            if (selection.appCoordinateSystems && pkg.appCoordinateSystems.isNotEmpty()) {
                val currentCoords = settingsRepository.getAppCoordinateSystems().toMutableMap()
                currentCoords.putAll(pkg.appCoordinateSystems)
                settingsRepository.setAppCoordinateSystems(currentCoords)
            }

            // 软件设置与 API 密钥都是标量配置，没有合并语义，导入即覆盖
            if (selection.settings) {
                pkg.settings?.let { s ->
                    settingsRepository.mockWifi = s.mockWifi
                    settingsRepository.mockCell = s.mockCell
                    settingsRepository.mockBluetooth = s.mockBluetooth
                    settingsRepository.enableJitter = s.enableJitter
                    if (s.altitude.isNotBlank()) settingsRepository.altitude = s.altitude
                    s.pointHeightAutomatic?.let { settingsRepository.pointHeightAutomatic = it }
                    s.altitudeVariationM?.let { settingsRepository.altitudeVariationM = it }
                    if (s.satelliteCount.isNotBlank()) settingsRepository.satelliteCount = s.satelliteCount
                    if (s.mapType.isNotBlank()) settingsRepository.setMapType(s.mapType)
                    if (s.mapEngine.isNotBlank()) settingsRepository.setMapEngine(s.mapEngine)
                }
            }
            if (selection.apiKeys) {
                pkg.apiKeys?.let { k ->
                    if (k.amapApiKey.isNotBlank()) settingsRepository.setAmapApiKey(k.amapApiKey)
                    if (k.baiduApiKey.isNotBlank()) settingsRepository.setBaiduApiKey(k.baiduApiKey)
                    if (k.googleApiKey.isNotBlank()) settingsRepository.setGoogleApiKey(k.googleApiKey)
                    if (k.wigleApiToken.isNotBlank()) settingsRepository.setWigleApiToken(k.wigleApiToken)
                    if (k.opencellidApiToken.isNotBlank()) {
                        settingsRepository.setOpencellidApiToken(k.opencellidApiToken)
                    }
                }
            }

            val updatedSaved = settingsRepository.getSavedLocations()
            val updatedCoords = settingsRepository.getAppCoordinateSystems()

            _uiState.update {
                it.copy(
                    savedLocations = updatedSaved,
                    appCoordinateSystems = updatedCoords,
                    mockWifi = settingsRepository.mockWifi,
                    mockCell = settingsRepository.mockCell,
                    mockBluetooth = settingsRepository.mockBluetooth,
                    enableJitter = settingsRepository.enableJitter,
                    pointHeightAutomatic = settingsRepository.pointHeightAutomatic,
                    pointHeight = com.vincenthzr.locationspoofer.data.model.PointHeightUi.Idle,
                    pointHeightKey = null,
                    altitudeInput = settingsRepository.altitude.ifBlank { it.altitudeInput },
                    altitudeVariationM = settingsRepository.altitudeVariationM,
                    satelliteCountInput = settingsRepository.satelliteCount.ifBlank { it.satelliteCountInput },
                    amapApiKey = settingsRepository.getAmapApiKey(),
                    baiduApiKey = settingsRepository.getBaiduApiKey(),
                    googleApiKey = settingsRepository.getGoogleApiKey(),
                    mapType = try {
                        AppMapType.valueOf(settingsRepository.getMapType())
                    } catch (e: Exception) {
                        it.mapType
                    },
                    mapEngine = try {
                        MapEngine.valueOf(settingsRepository.getMapEngine())
                    } catch (e: Exception) {
                        it.mapEngine
                    }
                )
            }

            launch(Dispatchers.Main) {
                onComplete()
            }
        } catch (e: Exception) {
            e.printStackTrace()
            launch(Dispatchers.Main) { onComplete() }
        }
    }
}

private fun parsePlmn(raw: String?): Pair<Int, Int>? {
    val digits = raw?.trim()?.takeIf { it.length in 5..6 && it.all(Char::isDigit) } ?: return null
    val mcc = digits.substring(0, 3).toIntOrNull() ?: return null
    val mnc = digits.substring(3).toIntOrNull() ?: return null
    return if (mcc in 1..999 && mnc in 0..999) mcc to mnc else null
}

private fun readActiveSimOperators(context: android.content.Context): List<Pair<Int, Int>> {
    val result = linkedSetOf<Pair<Int, Int>>()
    val tm = runCatching {
        context.getSystemService(android.content.Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
    }.getOrNull()
    val dataSubId = runCatching { android.telephony.SubscriptionManager.getDefaultDataSubscriptionId() }
        .getOrDefault(android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID)
    if (tm != null && dataSubId != android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
        runCatching {
            val dataTm = tm.createForSubscriptionId(dataSubId)
            parsePlmn(dataTm.simOperator)?.let { result += it }
            parsePlmn(dataTm.networkOperator)?.let { result += it }
        }
    }
    if (tm != null) {
        runCatching {
            parsePlmn(tm.simOperator)?.let { result += it }
            parsePlmn(tm.networkOperator)?.let { result += it }
        }
    }
    runCatching {
        val sm = context.getSystemService(android.content.Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? android.telephony.SubscriptionManager
        sm?.activeSubscriptionInfoList?.sortedWith(
            compareBy<android.telephony.SubscriptionInfo> { if (it.subscriptionId == dataSubId) 0 else 1 }
                .thenBy { it.simSlotIndex }
        )?.forEach { info ->
            val mcc = info.mccString?.toIntOrNull()
            val mnc = info.mncString?.toIntOrNull()
            if (mcc != null && mnc != null && mcc in 1..999 && mnc in 0..999) {
                result += (mcc to mnc)
            }
        }
    }
    return result.toList()
}
