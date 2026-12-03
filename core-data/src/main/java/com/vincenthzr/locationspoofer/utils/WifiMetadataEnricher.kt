package com.vincenthzr.locationspoofer.utils

import com.vincenthzr.locationspoofer.data.model.*
import com.vincenthzr.locationspoofer.utils.CoordinateUtils.LatLng
import kotlinx.coroutines.CancellationException
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** One bounded area request per lookup, never one request per BSSID. No credential is written to a cache or error message. */
class WifiMetadataEnricher(
    private val tokenProvider: () -> String,
    client: OkHttpClient = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS).callTimeout(12, TimeUnit.SECONDS).build(),
    private val clock: () -> Long = System::currentTimeMillis,
    proxyProvider: RequestProxyLeaseProvider? = null,
    private val transport: WigleTransport = WigleTransport(client, proxyProvider, clock),
    private val autoEnrichEnabled: () -> Boolean = { true },
    private val metadataCache: WigleMetadataCache? = null,
    private val guard: WigleRequestGuard? = null,
    private val healthChecker: WigleAccountHealthChecker? = null
) {
    private var rejectedFingerprint: String? = null
    private var retryAfter = 0L
    private var rejectedStatus: Int? = null

    suspend fun enrich(
        snapshot: RemoteWifiSnapshot,
        cached: RemoteWifiSnapshot? = null,
        forceNetwork: Boolean = false
    ): RemoteWifiSnapshot {
        val now = clock()
        val prior = cached?.takeIf {
            GeoMath.distance(LatLng(snapshot.latitude, snapshot.longitude), LatLng(it.latitude, it.longitude)) <= 2.0
        }?.points?.associateBy { it.bssid }.orEmpty()
        val persistent = metadataCache?.lookupBssids(snapshot.points.map { it.bssid }, now).orEmpty()
        val points = snapshot.points.map { point ->
            val metadata = point.metadata?.takeIf { now - it.fetchedAt in 0..86_400_000L }
                ?: prior[point.bssid]?.metadata?.takeIf { now - it.fetchedAt in 0..86_400_000L }
                ?: persistent[point.bssid]
            point.copy(metadata = metadata)
        }
        val base = snapshot.copy(points = points)
        val hasCachedMeta = points.any { it.metadata != null }
        val allHaveMeta = points.isNotEmpty() && points.all { it.metadata != null }
        if (!forceNetwork && !autoEnrichEnabled()) {
            return base.copy(
                metadataStatus = if (hasCachedMeta) RemoteWifiMetadataStatus.MATCHED else RemoteWifiMetadataStatus.NOT_REQUESTED
            )
        }
        if (!forceNetwork && (allHaveMeta || metadataCache?.isAreaFresh(snapshot.latitude, snapshot.longitude, now) == true)) {
            return base.copy(
                metadataStatus = if (hasCachedMeta) RemoteWifiMetadataStatus.MATCHED else RemoteWifiMetadataStatus.NO_MATCH
            )
        }
        val token = tokenProvider().trim()
        if (token.isEmpty()) return base.copy(metadataStatus = RemoteWifiMetadataStatus.NOT_CONFIGURED)
        guard?.status(token)?.let { guardStatus ->
            if (guardStatus.authBlockedStatus != null) {
                return base.copy(metadataStatus = RemoteWifiMetadataStatus.UNAVAILABLE, metadataHttpStatus = guardStatus.authBlockedStatus)
            }
            if (guardStatus.rateLimitedUntilMillis != null) {
                return base.copy(metadataStatus = RemoteWifiMetadataStatus.UNAVAILABLE, metadataHttpStatus = 429)
            }
        }
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
        if (fingerprint == rejectedFingerprint && now < retryAfter) {
            return base.copy(metadataStatus = RemoteWifiMetadataStatus.UNAVAILABLE, metadataHttpStatus = rejectedStatus)
        }
        try {
            val latMin = snapshot.points.minOf { it.latitude }
            val latMax = snapshot.points.maxOf { it.latitude }
            val lngMin = snapshot.points.minOf { it.longitude }
            val lngMax = snapshot.points.maxOf { it.longitude }
            require(lngMax - lngMin < 1.0 && latMax - latMin < 1.0)
            val url = "https://api.wigle.net/api/v2/network/search".toHttpUrl().newBuilder()
                .addQueryParameter("latrange1", (latMin - 0.00001).coerceAtLeast(-90.0).toString())
                .addQueryParameter("latrange2", (latMax + 0.00001).coerceAtMost(90.0).toString())
                .addQueryParameter("longrange1", (lngMin - 0.00001).coerceAtLeast(-180.0).toString())
                .addQueryParameter("longrange2", (lngMax + 0.00001).coerceAtMost(180.0).toString())
                .addQueryParameter("resultsPerPage", "50").build()
            val request = Request.Builder().url(url).header("Authorization", "Basic $token")
                .header("Accept", "application/json").build()
            val responseJson = JSONObject(transport.fetch(request).toString(Charsets.UTF_8))
            val metadata = WifiMetadataCodec.decode(responseJson, snapshot, now)
            if (WigleAccountHealthChecker.looksLikePassiveDecoy(responseJson, metadata.size)) {
                healthChecker?.recordPassiveSuspicion(
                    returnedRows = responseJson.optJSONArray("results")?.length() ?: 0,
                    totalResults = responseJson.optLong("totalResults", 0L),
                    sampleSsids = WigleAccountHealthChecker.extractSampleSsids(responseJson)
                )
            }
            metadataCache?.recordLookup(snapshot.latitude, snapshot.longitude, metadata, now)
            rejectedFingerprint = null; rejectedStatus = null; retryAfter = 0L
            val merged = points.map { point -> point.copy(metadata = metadata[point.bssid] ?: point.metadata) }
            return base.copy(
                points = merged,
                metadataStatus = if (metadata.isEmpty() && !hasCachedMeta) RemoteWifiMetadataStatus.NO_MATCH else RemoteWifiMetadataStatus.MATCHED
            )
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            val status = (error as? RemoteWifiQueryException)?.httpStatus
            if (status in listOf(401, 403, 429)) {
                rejectedFingerprint = fingerprint; rejectedStatus = status
                retryAfter = if (status == 429) WigleRequestGuard.nextPacificResetMillis(now) else Long.MAX_VALUE
            }
            return base.copy(metadataStatus = RemoteWifiMetadataStatus.UNAVAILABLE, metadataHttpStatus = status)
        }
    }

}
