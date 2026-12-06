package com.vincenthzr.locationspoofer.utils

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

enum class BleScanStatus { OBSERVED, EMPTY, ADAPTER_OFF, PERMISSION_DENIED, UNAVAILABLE, FAILED }

data class BleObservation(val status: BleScanStatus, val recordsJson: String = "[]", val count: Int = 0) {
    companion object {
        fun completed(json: String, count: Int) =
            BleObservation(if (count == 0) BleScanStatus.EMPTY else BleScanStatus.OBSERVED, json, count)
    }
}

internal class RawBleSample(
    val address: String,
    val deviceName: String?,
    val scanRecordName: String?,
    val rssi: Int,
    val scanRecordBytes: ByteArray?
)

internal data class AggregatedBleRecord(
    val address: String,
    val name: String,
    val rssi: Int,
    val scanRecordHex: String
)

/**
 * Counts payload length excluding trailing zero padding bytes appended by Android's 62-byte
 * legacy ScanRecord buffer, so a packet carrying ADV+SCAN_RSP beats a bare header packet.
 */
internal fun meaningfulBlePayloadLength(bytes: ByteArray?): Int {
    if (bytes == null || bytes.isEmpty()) return 0
    var end = bytes.size
    while (end > 0 && bytes[end - 1].toInt() == 0) end--
    return end
}

internal fun meaningfulBleHexLength(hex: String?): Int {
    val clean = hex?.trim().orEmpty()
    if (clean.length < 2) return 0
    var end = clean.length - (clean.length % 2)
    while (end >= 2 && clean[end - 2] == '0' && clean[end - 1] == '0') end -= 2
    return end / 2
}

/**
 * Merges multiple BLE scan callbacks observed for the same MAC within a capture window:
 * - prefers non-blank ScanRecord device name, then BluetoothDevice name;
 * - keeps the richest non-zero advertising payload (tie-breaking on latest);
 * - computes median RSSI to dampen single-packet RF fading spikes.
 */
internal fun aggregateBleObservations(samples: List<RawBleSample>): List<AggregatedBleRecord> {
    val grouped = LinkedHashMap<String, MutableList<RawBleSample>>()
    for (sample in samples) {
        val address = sample.address.trim().uppercase(Locale.ROOT)
        if (address.isEmpty()) continue
        grouped.getOrPut(address) { ArrayList() }.add(sample)
    }
    return grouped.map { (address, items) ->
        val bestName = items.firstNotNullOfOrNull { it.scanRecordName?.trim()?.takeIf(String::isNotEmpty) }
            ?: items.firstNotNullOfOrNull { it.deviceName?.trim()?.takeIf(String::isNotEmpty) }
            ?: ""
        var bestBytes: ByteArray? = null
        var bestLen = -1
        for (item in items) {
            val bytes = item.scanRecordBytes ?: continue
            val len = meaningfulBlePayloadLength(bytes)
            if (len >= bestLen && bytes.isNotEmpty()) {
                bestLen = len
                bestBytes = bytes
            }
        }
        val sortedRssi = items.map { it.rssi.coerceIn(-127, 20) }.sorted()
        val medianRssi = sortedRssi[sortedRssi.size / 2]
        val hex = bestBytes?.joinToString("") { "%02X".format(it) }.orEmpty()
        AggregatedBleRecord(address, bestName, medianRssi, hex)
    }
}

/** Preserves previously captured non-empty BLE name and richer AD payload across merge rounds. */
fun mergeBluetoothMetadata(
    existingName: String?,
    existingHex: String?,
    newName: String,
    newHex: String
): Pair<String, String> {
    val mergedName = newName.trim().ifEmpty { existingName?.trim().orEmpty() }
    val cleanOldHex = existingHex?.trim().orEmpty()
    val cleanNewHex = newHex.trim()
    val mergedHex = when {
        cleanNewHex.isEmpty() -> cleanOldHex
        cleanOldHex.isEmpty() -> cleanNewHex
        meaningfulBleHexLength(cleanNewHex) >= meaningfulBleHexLength(cleanOldHex) -> cleanNewHex
        else -> cleanOldHex
    }
    return mergedName to mergedHex
}

/** null means the platform reported failure, unlike a completed window with zero reports. */
internal suspend fun <T> collectBleWindow(
    durationMs: Long, start: (offer: (T) -> Unit, fail: () -> Unit) -> Unit, stop: () -> Unit
): List<T>? {
    val reports = ArrayList<T>()
    val failed = CompletableDeferred<Unit>()
    var closed = false
    try {
        start({ report -> synchronized(reports) { if (!closed && !failed.isCompleted) reports.add(report) } },
              { synchronized(reports) { if (!closed) failed.complete(Unit) }; Unit })
        withTimeoutOrNull(durationMs) { failed.await() }
        return synchronized(reports) {
            closed = true
            if (failed.isCompleted) null else reports.toList()
        }
    } finally {
        synchronized(reports) { closed = true }
        try { stop() } catch (_: SecurityException) {
            // The permission can be revoked during the scan.
        } catch (_: IllegalStateException) {
            // The adapter can be turned off during the scan.
        }
    }
}
