package com.vincenthzr.locationspoofer.utils

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

data class WigleCsvDeviceInfo(
    val appRelease: String = "3.0.0",
    val model: String = "Android",
    val osRelease: String = "14",
    val device: String = "generic",
    val display: String = "unknown",
    val board: String = "unknown",
    val brand: String = "Android"
)

data class WigleScanObservation(
    val bssid: String,
    val ssid: String,
    val capabilities: String,
    val observedAtMillis: Long,
    val channel: Int,
    val frequencyMhz: Int,
    val rssi: Int,
    val latitudeWgs84: Double,
    val longitudeWgs84: Double,
    val altitudeMeters: Int = 0,
    val accuracyMeters: Double = 15.0
)

/**
 * Formats genuine local Wi-Fi scan observations into official WiGLE Wireless CSV v1.6.
 * Specification: https://api.wigle.net/csvFormat.html
 */
object WigleCsv16Formatter {
    private const val PLACEHOLDER_BSSID = "02:00:00:00:00:00"
    private const val MIN_VALID_TIMESTAMP_MS = 1_577_836_800_000L // 2020-01-01T00:00:00Z
    private val UTC_TIME_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT).withZone(ZoneOffset.UTC)

    fun validate(observation: WigleScanObservation): WigleScanObservation? {
        val bssid = WifiBssid.normalize(observation.bssid) ?: return null
        if (bssid == PLACEHOLDER_BSSID) return null
        if (!observation.latitudeWgs84.isFinite() || !observation.longitudeWgs84.isFinite()) return null
        if (observation.latitudeWgs84 !in -90.0..90.0 || observation.longitudeWgs84 !in -180.0..180.0) return null
        if (observation.latitudeWgs84 == 0.0 && observation.longitudeWgs84 == 0.0) return null
        if (observation.rssi !in -120..-1) return null
        val channel = WifiMetadataCodec.frequencyToChannel(observation.frequencyMhz) ?: return null
        if (!observation.accuracyMeters.isFinite() || observation.accuracyMeters !in 0.0..100.0) return null
        if (observation.observedAtMillis < MIN_VALID_TIMESTAMP_MS) return null
        val safeSsid = observation.ssid.replace("\r", "").replace("\n", "")
        if (safeSsid.toByteArray(Charsets.UTF_8).size > 32) return null
        val safeCaps = observation.capabilities.replace("\r", "").replace("\n", "").take(128)
        return observation.copy(
            bssid = bssid,
            ssid = safeSsid,
            capabilities = safeCaps,
            channel = channel
        )
    }

    fun format(observations: List<WigleScanObservation>, deviceInfo: WigleCsvDeviceInfo): String {
        val valid = observations.mapNotNull(::validate)
        val sb = StringBuilder(256 + valid.size * 128)
        // Official WiGLE CSV 1.6 pre-header (Earth = star=Sol,body=3,subBody=0)
        sb.append(
            listOf(
                "WigleWifi-1.6",
                "appRelease=${sanitizeMeta(deviceInfo.appRelease)}",
                "model=${sanitizeMeta(deviceInfo.model)}",
                "release=${sanitizeMeta(deviceInfo.osRelease)}",
                "device=${sanitizeMeta(deviceInfo.device)}",
                "display=${sanitizeMeta(deviceInfo.display)}",
                "board=${sanitizeMeta(deviceInfo.board)}",
                "brand=${sanitizeMeta(deviceInfo.brand)}",
                "star=Sol",
                "body=3",
                "subBody=0"
            ).joinToString(",", transform = ::escapeCsv)
        ).append("\r\n")
        sb.append("MAC,SSID,AuthMode,FirstSeen,Channel,Frequency,RSSI,CurrentLatitude,CurrentLongitude,AltitudeMeters,AccuracyMeters,RCOIs,MfgrId,Type\r\n")
        for (obs in valid) {
            val firstSeen = UTC_TIME_FORMATTER.format(Instant.ofEpochMilli(obs.observedAtMillis))
            val fields = listOf(
                obs.bssid,
                obs.ssid,
                obs.capabilities,
                firstSeen,
                obs.channel.toString(),
                obs.frequencyMhz.toString(),
                obs.rssi.toString(),
                String.format(Locale.US, "%.8f", obs.latitudeWgs84),
                String.format(Locale.US, "%.8f", obs.longitudeWgs84),
                obs.altitudeMeters.toString(),
                String.format(Locale.US, "%.2f", obs.accuracyMeters),
                "",
                "",
                "WIFI"
            )
            sb.append(fields.joinToString(",", transform = ::escapeCsv)).append("\r\n")
        }
        return sb.toString()
    }

    private fun sanitizeMeta(raw: String): String =
        raw.replace("\r", " ").replace("\n", " ").trim().ifEmpty { "unknown" }

    internal fun escapeCsv(value: String): String {
        if (value.none { it == ',' || it == '"' || it == '\r' || it == '\n' }) return value
        return "\"" + value.replace("\"", "\"\"") + "\""
    }
}
