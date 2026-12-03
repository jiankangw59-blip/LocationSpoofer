package com.vincenthzr.locationspoofer.utils

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.floor

data class WigleUploadStatus(
    val pendingCount: Int = 0,
    val totalUploadedCount: Long = 0L,
    val lastUploadAtMillis: Long = 0L,
    val lastTransId: String = "",
    val lastError: String = ""
)

sealed interface WigleUploadResult {
    data class Uploaded(val uploadedCount: Int, val transId: String) : WigleUploadResult
    data class Skipped(val reason: String) : WigleUploadResult
    data class Failed(val httpStatus: Int?, val message: String) : WigleUploadResult
}

/**
 * Buffers genuine (non-spoofed) local Wi-Fi scan observations in WGS-84 and uploads
 * deduplicated batches to WiGLE (/api/v2/file/upload) in official CSV v1.6 format.
 */
class WigleScanUploader(
    private val queueFile: File,
    private val transport: WigleTransport,
    private val tokenProvider: () -> String,
    private val autoUploadEnabled: () -> Boolean,
    private val isSpoofingActive: () -> Boolean,
    private val donateEnabled: () -> Boolean = { false },
    private val guard: WigleRequestGuard? = null,
    private val stateStore: WigleGuardStore = InMemoryWigleGuardStore(),
    private val deviceInfo: WigleCsvDeviceInfo = WigleCsvDeviceInfo(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val minBatchSize: Int = DEFAULT_MIN_BATCH_SIZE,
    private val finishBatchSize: Int = DEFAULT_FINISH_BATCH_SIZE,
    private val minUploadIntervalMs: Long = DEFAULT_MIN_UPLOAD_INTERVAL_MS,
    private val maxQueueSize: Int = DEFAULT_MAX_QUEUE_SIZE
) {
    private val queueLock = Any()
    private val uploadMutex = Mutex()
    private var loaded = false
    private val queue = mutableListOf<WigleScanObservation>()
    private val dedupeKeys = linkedSetOf<String>()

    fun status(): WigleUploadStatus = synchronized(queueLock) {
        ensureLoaded()
        WigleUploadStatus(
            pendingCount = queue.size,
            totalUploadedCount = stateStore.getLong(KEY_TOTAL_UPLOADED, 0L),
            lastUploadAtMillis = stateStore.getLong(KEY_LAST_UPLOAD_AT, 0L),
            lastTransId = stateStore.getString(KEY_LAST_TRANS_ID).orEmpty(),
            lastError = stateStore.getString(KEY_LAST_ERROR).orEmpty()
        )
    }

    /**
     * Records a genuine local scan result (GCJ-02 coordinates from local scanner are converted to WGS-84).
     * Strictly refuses to enqueue anything while spoofing is active.
     */
    fun recordLocalWifiScanGcj02(
        gcjLat: Double,
        gcjLng: Double,
        wifiJson: String,
        altitudeMeters: Int = 0,
        accuracyMeters: Double = 15.0,
        observedAtMillis: Long = clock()
    ): Int {
        if (isSpoofingActive()) return 0
        val wgs84 = CoordinateUtils.gcj02ToWgs84(gcjLat, gcjLng)
        return recordLocalWifiScanWgs84(
            wgsLat = wgs84.lat,
            wgsLng = wgs84.lng,
            wifiJson = wifiJson,
            altitudeMeters = altitudeMeters,
            accuracyMeters = accuracyMeters,
            observedAtMillis = observedAtMillis
        )
    }

    fun recordLocalWifiScanWgs84(
        wgsLat: Double,
        wgsLng: Double,
        wifiJson: String,
        altitudeMeters: Int = 0,
        accuracyMeters: Double = 15.0,
        observedAtMillis: Long = clock()
    ): Int {
        if (isSpoofingActive()) return 0
        val parsed = parseWifiScanJson(
            wifiJson = wifiJson,
            wgsLat = wgsLat,
            wgsLng = wgsLng,
            altitudeMeters = altitudeMeters,
            accuracyMeters = accuracyMeters,
            observedAtMillis = observedAtMillis
        )
        if (parsed.isEmpty()) return 0
        return enqueueObservations(parsed)
    }

    fun enqueueObservations(observations: List<WigleScanObservation>): Int {
        if (isSpoofingActive()) return 0
        var added = 0
        synchronized(queueLock) {
            ensureLoaded()
            for (raw in observations) {
                val valid = WigleCsv16Formatter.validate(raw) ?: continue
                val key = dedupeKey(valid)
                if (!dedupeKeys.add(key)) continue
                queue.add(valid)
                added++
            }
            if (added > 0) {
                if (queue.size > maxQueueSize) {
                    val dropCount = queue.size - maxQueueSize
                    val dropped = queue.subList(0, dropCount).toList()
                    dropped.forEach { dedupeKeys.remove(dedupeKey(it)) }
                    queue.subList(0, dropCount).clear()
                }
                persistQueueLocked()
            }
        }
        return added
    }

    suspend fun uploadIfReady(force: Boolean = false, onScanFinished: Boolean = false): WigleUploadResult =
        uploadMutex.withLock {
            if (isSpoofingActive()) return@withLock WigleUploadResult.Skipped("SPOOFING_ACTIVE")
            if (!force && !autoUploadEnabled()) return@withLock WigleUploadResult.Skipped("AUTO_UPLOAD_DISABLED")
            val token = tokenProvider().trim()
            if (token.isEmpty()) return@withLock WigleUploadResult.Skipped("NO_TOKEN")
            guard?.status(token)?.let { st ->
                if (st.authBlockedStatus != null) {
                    val msg = "HTTP ${st.authBlockedStatus}"
                    stateStore.putString(KEY_LAST_ERROR, msg)
                    return@withLock WigleUploadResult.Failed(st.authBlockedStatus, msg)
                }
                if (st.rateLimitedUntilMillis != null) {
                    stateStore.putString(KEY_LAST_ERROR, "HTTP 429")
                    return@withLock WigleUploadResult.Failed(429, "HTTP 429")
                }
            }

            val batch = synchronized(queueLock) {
                ensureLoaded()
                if (queue.isEmpty()) return@synchronized emptyList()
                val threshold = when {
                    force -> 1
                    onScanFinished -> finishBatchSize
                    else -> minBatchSize
                }
                if (queue.size < threshold) return@synchronized emptyList()
                queue.toList()
            }
            if (batch.isEmpty()) return@withLock WigleUploadResult.Skipped("BELOW_THRESHOLD")

            val now = clock()
            val lastUpload = stateStore.getLong(KEY_LAST_UPLOAD_AT, 0L)
            if (!force && lastUpload > 0L && now - lastUpload in 0 until minUploadIntervalMs) {
                return@withLock WigleUploadResult.Skipped("COOLDOWN")
            }

            val csvContent = WigleCsv16Formatter.format(batch, deviceInfo)
            val fileName = "locationspoofer_${FILENAME_FORMATTER.format(Instant.ofEpochMilli(now))}.csv"
            val bodyBuilder = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart(
                    "file",
                    fileName,
                    csvContent.toByteArray(Charsets.UTF_8).toRequestBody("text/csv; charset=utf-8".toMediaType())
                )
            if (donateEnabled()) {
                bodyBuilder.addFormDataPart("donate", "on")
            }
            val request = Request.Builder()
                .url(UPLOAD_URL)
                .header("Authorization", "Basic $token")
                .header("Accept", "application/json")
                .post(bodyBuilder.build())
                .build()

            try {
                val responseBytes = transport.fetch(request)
                val json = JSONObject(responseBytes.toString(Charsets.UTF_8))
                if (!json.optBoolean("success", false)) {
                    val msg = json.optString("message", "Upload rejected").ifBlank { "Upload rejected" }
                    stateStore.putString(KEY_LAST_ERROR, msg)
                    return@withLock WigleUploadResult.Failed(null, msg)
                }
                val transId = json.optJSONObject("results")?.optString("transid").orEmpty()
                synchronized(queueLock) {
                    ensureLoaded()
                    val removeCount = minOf(batch.size, queue.size)
                    repeat(removeCount) {
                        val removed = queue.removeAt(0)
                        dedupeKeys.remove(dedupeKey(removed))
                    }
                    persistQueueLocked()
                }
                stateStore.putLong(KEY_LAST_UPLOAD_AT, now)
                stateStore.putLong(KEY_TOTAL_UPLOADED, stateStore.getLong(KEY_TOTAL_UPLOADED, 0L) + batch.size)
                stateStore.putString(KEY_LAST_TRANS_ID, transId)
                stateStore.putString(KEY_LAST_ERROR, "")
                WigleUploadResult.Uploaded(batch.size, transId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: RemoteWifiQueryException) {
                val msg = "HTTP ${error.httpStatus}"
                stateStore.putString(KEY_LAST_ERROR, msg)
                WigleUploadResult.Failed(error.httpStatus, msg)
            } catch (error: Exception) {
                val msg = error.message ?: error.javaClass.simpleName
                stateStore.putString(KEY_LAST_ERROR, msg)
                WigleUploadResult.Failed(null, msg)
            }
        }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        if (!queueFile.exists()) return
        runCatching {
            require(queueFile.length() <= 4 * 1024 * 1024)
            val raw = queueFile.readText(Charsets.UTF_8)
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val obs = WigleScanObservation(
                    bssid = item.optString("bssid"),
                    ssid = item.optString("ssid"),
                    capabilities = item.optString("capabilities"),
                    observedAtMillis = item.optLong("observed_at", 0L),
                    channel = item.optInt("channel", 0),
                    frequencyMhz = item.optInt("frequency", 0),
                    rssi = item.optInt("rssi", 0),
                    latitudeWgs84 = item.optDouble("lat", Double.NaN),
                    longitudeWgs84 = item.optDouble("lng", Double.NaN),
                    altitudeMeters = item.optInt("alt", 0),
                    accuracyMeters = item.optDouble("acc", 15.0)
                )
                val valid = WigleCsv16Formatter.validate(obs) ?: continue
                if (dedupeKeys.add(dedupeKey(valid))) {
                    queue.add(valid)
                }
            }
        }
    }

    private fun persistQueueLocked() {
        runCatching {
            val array = JSONArray()
            queue.forEach { obs ->
                array.put(JSONObject().apply {
                    put("bssid", obs.bssid)
                    put("ssid", obs.ssid)
                    put("capabilities", obs.capabilities)
                    put("observed_at", obs.observedAtMillis)
                    put("channel", obs.channel)
                    put("frequency", obs.frequencyMhz)
                    put("rssi", obs.rssi)
                    put("lat", obs.latitudeWgs84)
                    put("lng", obs.longitudeWgs84)
                    put("alt", obs.altitudeMeters)
                    put("acc", obs.accuracyMeters)
                })
            }
            queueFile.parentFile?.mkdirs()
            val temp = File(queueFile.parentFile, "${queueFile.name}.tmp")
            temp.writeBytes(array.toString().toByteArray(Charsets.UTF_8))
            try {
                Files.move(temp.toPath(), queueFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(temp.toPath(), queueFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    companion object {
        const val UPLOAD_URL = "https://api.wigle.net/api/v2/file/upload"
        const val DEFAULT_MIN_BATCH_SIZE = 20
        const val DEFAULT_FINISH_BATCH_SIZE = 5
        const val DEFAULT_MIN_UPLOAD_INTERVAL_MS = 15L * 60_000L
        const val DEFAULT_MAX_QUEUE_SIZE = 5_000

        private const val KEY_TOTAL_UPLOADED = "wigle_upload_total"
        private const val KEY_LAST_UPLOAD_AT = "wigle_upload_last_at"
        private const val KEY_LAST_TRANS_ID = "wigle_upload_last_transid"
        private const val KEY_LAST_ERROR = "wigle_upload_last_error"

        private val FILENAME_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.ROOT).withZone(ZoneOffset.UTC)

        /** Deduplicate same BSSID within ~15m grid and 10-minute window so stationary scans do not spam duplicates. */
        internal fun dedupeKey(obs: WigleScanObservation): String {
            val latBucket = floor(obs.latitudeWgs84 / 0.00015).toLong()
            val lonBucket = floor(obs.longitudeWgs84 / 0.00015).toLong()
            val timeBucket = obs.observedAtMillis / (10L * 60_000L)
            return "${obs.bssid}|$latBucket|$lonBucket|$timeBucket"
        }

        internal fun parseWifiScanJson(
            wifiJson: String,
            wgsLat: Double,
            wgsLng: Double,
            altitudeMeters: Int,
            accuracyMeters: Double,
            observedAtMillis: Long
        ): List<WigleScanObservation> {
            val root = runCatching { JSONObject(wifiJson) }.getOrNull() ?: return emptyList()
            val output = mutableListOf<WigleScanObservation>()
            fun collect(obj: JSONObject?) {
                if (obj == null) return
                val freq = obj.optInt("frequency", 0)
                val channel = obj.optInt("channel", WifiMetadataCodec.frequencyToChannel(freq) ?: 0)
                val raw = WigleScanObservation(
                    bssid = obj.optString("bssid"),
                    ssid = obj.optString("ssid"),
                    capabilities = obj.optString("capabilities"),
                    observedAtMillis = observedAtMillis,
                    channel = channel,
                    frequencyMhz = freq,
                    rssi = obj.optInt("level", 0),
                    latitudeWgs84 = wgsLat,
                    longitudeWgs84 = wgsLng,
                    altitudeMeters = altitudeMeters,
                    accuracyMeters = accuracyMeters
                )
                WigleCsv16Formatter.validate(raw)?.let(output::add)
            }
            if (root.has("connectedWifi") && !root.isNull("connectedWifi")) {
                collect(root.optJSONObject("connectedWifi"))
            }
            val nearby = root.optJSONArray("nearbyWifi")
            if (nearby != null) {
                for (i in 0 until nearby.length()) {
                    collect(nearby.optJSONObject(i))
                }
            }
            return output
        }
    }
}
