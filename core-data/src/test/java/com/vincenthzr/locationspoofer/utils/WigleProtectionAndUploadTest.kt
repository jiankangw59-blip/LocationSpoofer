package com.vincenthzr.locationspoofer.utils

import com.vincenthzr.locationspoofer.data.model.RemoteWifiMetadataStatus
import com.vincenthzr.locationspoofer.data.model.RemoteWifiPoint
import com.vincenthzr.locationspoofer.data.model.RemoteWifiRegion
import com.vincenthzr.locationspoofer.data.model.RemoteWifiSnapshot
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class WigleProtectionAndUploadTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun guardBlocksAuthFailureUntilTokenChangesAndRateLimitUntilPacificReset() {
        var now = 1_796_263_122_000L
        val guard = WigleRequestGuard(InMemoryWigleGuardStore(), clock = { now }, minRequestIntervalMs = 0L)
        guard.recordHttpFailure("tok-a", 401)

        val authError = assertThrows(RemoteWifiQueryException::class.java) { guard.checkAllowed("tok-a") }
        assertEquals(401, authError.httpStatus)
        assertEquals(401, guard.status("tok-a").authBlockedStatus)

        // Switching to a new token clears the auth lockout
        guard.onTokenUpdated("tok-b")
        guard.checkAllowed("tok-b")
        assertNull(guard.status("tok-b").authBlockedStatus)

        // 429 blocks until next 00:05 America/Los_Angeles
        guard.recordHttpFailure("tok-b", 429)
        val expectedReset = WigleRequestGuard.nextPacificResetMillis(now)
        assertTrue(expectedReset > now)
        assertEquals(expectedReset, guard.status("tok-b").rateLimitedUntilMillis)
        val rateError = assertThrows(RemoteWifiQueryException::class.java) { guard.checkAllowed("tok-b") }
        assertEquals(429, rateError.httpStatus)

        now = expectedReset + 1_000L
        guard.checkAllowed("tok-b")
        assertNull(guard.status("tok-b").rateLimitedUntilMillis)
    }

    @Test
    fun transportEnforcesGuardUserAgentAndStopsAfter401() {
        val calls = AtomicInteger()
        var lastUserAgent: String? = null
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            lastUserAgent = chain.request().header("User-Agent")
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(401)
                .message("Unauthorized")
                .body("Not Authorized (WiGLE.net)".toResponseBody())
                .build()
        }.build()
        try {
            val guard = WigleRequestGuard(InMemoryWigleGuardStore(), clock = { 1_796_263_122_000L }, minRequestIntervalMs = 0L)
            val transport = WigleTransport(client = http, clock = { 1_796_263_122_000L }, guard = guard)
            val request = Request.Builder()
                .url("https://api.wigle.net/api/v2/profile/user")
                .header("Authorization", "Basic dGVzdDp0b2tlbg==")
                .build()

            val first = assertThrows(RemoteWifiQueryException::class.java) { runBlocking { transport.fetch(request) } }
            assertEquals(401, first.httpStatus)
            assertEquals(1, calls.get())
            assertEquals(WigleTransport.DEFAULT_USER_AGENT, lastUserAgent)

            // Second call is blocked locally by WigleRequestGuard without hitting the network
            val second = assertThrows(RemoteWifiQueryException::class.java) { runBlocking { transport.fetch(request) } }
            assertEquals(401, second.httpStatus)
            assertEquals(1, calls.get())
        } finally {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    @Test
    fun enricherRespectsAutoEnrichToggleAndPersistentCache() {
        val calls = AtomicInteger()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            assertEquals("50", chain.request().url.queryParameter("resultsPerPage"))
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(
                    """{"success":true,"results":[{"netid":"aa:bb:cc:dd:ee:01","trilat":30.312,"trilong":120.332,"ssid":"OfficeWiFi","frequency":5180,"channel":36,"encryption":"WPA2"}]}"""
                        .toResponseBody()
                )
                .build()
        }.build()
        try {
            val now = 1_796_263_122_000L
            val cache = WigleMetadataCache(File(tempFolder.root, "meta_cache.json"))
            val guard = WigleRequestGuard(InMemoryWigleGuardStore(), clock = { now }, minRequestIntervalMs = 0L)
            val transport = WigleTransport(client = http, clock = { now }, guard = guard)
            var autoEnabled = false
            val enricher = WifiMetadataEnricher(
                tokenProvider = { "valid-token" },
                clock = { now },
                transport = transport,
                autoEnrichEnabled = { autoEnabled },
                metadataCache = cache,
                guard = guard
            )
            val snapshot = RemoteWifiSnapshot(
                latitude = 30.312,
                longitude = 120.332,
                region = RemoteWifiRegion.MAINLAND_CHINA,
                tileKey = 1L,
                fetchedAt = now,
                points = listOf(RemoteWifiPoint("aa:bb:cc:dd:ee:01", 30.312, 120.332, 0.0))
            )

            // Auto-enrich OFF: makes zero requests
            val skipped = runBlocking { enricher.enrich(snapshot) }
            assertEquals(RemoteWifiMetadataStatus.NOT_REQUESTED, skipped.metadataStatus)
            assertEquals(0, calls.get())

            // Auto-enrich ON: first call queries WiGLE and caches BSSID + area
            autoEnabled = true
            val enriched = runBlocking { enricher.enrich(snapshot) }
            assertEquals(RemoteWifiMetadataStatus.MATCHED, enriched.metadataStatus)
            assertEquals("OfficeWiFi", enriched.points.single().metadata?.ssid)
            assertEquals(1, calls.get())

            // Second lookup at nearby point (~15m away, outside 2m snapshot cache) hits persistent cache with 0 network calls
            val nearby = snapshot.copy(latitude = 30.3121, longitude = 120.3321)
            val fromCache = runBlocking { enricher.enrich(nearby) }
            assertEquals(RemoteWifiMetadataStatus.MATCHED, fromCache.metadataStatus)
            assertEquals("OfficeWiFi", fromCache.points.single().metadata?.ssid)
            assertEquals(1, calls.get())
        } finally {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    @Test
    fun csv16FormatterFollowsOfficialSpecAndFiltersInvalidRows() {
        val valid = WigleScanObservation(
            bssid = "AA:BB:CC:DD:EE:FF",
            ssid = "Cafe, \"Guest\"",
            capabilities = "[WPA2-PSK-CCMP][ESS]",
            observedAtMillis = 1_796_263_122_000L,
            channel = 36,
            frequencyMhz = 5180,
            rssi = -58,
            latitudeWgs84 = 30.31270335,
            longitudeWgs84 = 120.33228703,
            altitudeMeters = 24,
            accuracyMeters = 8.5
        )
        val placeholder = valid.copy(bssid = "02:00:00:00:00:00")
        val multicast = valid.copy(bssid = "01:00:5e:00:00:01")
        val badRssi = valid.copy(rssi = 0)
        val badCoords = valid.copy(latitudeWgs84 = 0.0, longitudeWgs84 = 0.0)

        val csv = WigleCsv16Formatter.format(
            listOf(valid, placeholder, multicast, badRssi, badCoords),
            WigleCsvDeviceInfo(appRelease = "3.0.0", model = "PLQ110", osRelease = "16", device = "OP6113L1", brand = "OnePlus")
        )
        val lines = csv.trim().split("\r\n")
        assertEquals(3, lines.size)
        assertTrue(lines[0].startsWith("WigleWifi-1.6,appRelease=3.0.0,model=PLQ110,release=16,device=OP6113L1,"))
        assertTrue(lines[0].endsWith(",star=Sol,body=3,subBody=0"))
        assertEquals(
            "MAC,SSID,AuthMode,FirstSeen,Channel,Frequency,RSSI,CurrentLatitude,CurrentLongitude,AltitudeMeters,AccuracyMeters,RCOIs,MfgrId,Type",
            lines[1]
        )
        assertTrue(lines[2].startsWith("aa:bb:cc:dd:ee:ff,\"Cafe, \"\"Guest\"\"\",[WPA2-PSK-CCMP][ESS],"))
        assertTrue(lines[2].contains(",36,5180,-58,30.31270335,120.33228703,24,8.50,,,WIFI"))
    }

    @Test
    fun scanUploaderRefusesSpoofingDeduplicatesAndUploadsCsvMultipart() {
        var now = 1_796_263_122_000L
        var spoofing = true
        var lastBody = ""
        val uploads = AtomicInteger()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            uploads.incrementAndGet()
            val req = chain.request()
            assertEquals("https://api.wigle.net/api/v2/file/upload", req.url.toString())
            assertEquals("Basic dGVzdDp0b2tlbg==", req.header("Authorization"))
            val buf = Buffer()
            req.body!!.writeTo(buf)
            lastBody = buf.readUtf8()
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("""{"success":true,"results":{"transid":"20261203-00001"}}""".toResponseBody())
                .build()
        }.build()
        try {
            val guard = WigleRequestGuard(InMemoryWigleGuardStore(), clock = { now }, minRequestIntervalMs = 0L)
            val transport = WigleTransport(client = http, clock = { now }, guard = guard)
            val uploader = WigleScanUploader(
                queueFile = File(tempFolder.root, "upload_queue.json"),
                transport = transport,
                tokenProvider = { "dGVzdDp0b2tlbg==" },
                autoUploadEnabled = { true },
                isSpoofingActive = { spoofing },
                donateEnabled = { true },
                guard = guard,
                stateStore = InMemoryWigleGuardStore(),
                clock = { now },
                minBatchSize = 2,
                finishBatchSize = 1,
                minUploadIntervalMs = 60_000L
            )
            val wifiJson = """
                {
                  "isConnected": true,
                  "connectedWifi": {"bssid":"aa:bb:cc:dd:ee:11","ssid":"Home5G","level":-52,"frequency":5180,"channel":36,"capabilities":"[WPA2-PSK-CCMP][ESS]"},
                  "nearbyWifi": [
                    {"bssid":"aa:bb:cc:dd:ee:22","ssid":"Neighbor","level":-74,"frequency":2437,"channel":6,"capabilities":"[WPA2-PSK-CCMP][ESS]"}
                  ]
                }
            """.trimIndent()

            // Spoofing active -> strictly refused
            assertEquals(0, uploader.recordLocalWifiScanGcj02(30.3127, 120.3322, wifiJson, observedAtMillis = now))
            assertEquals(0, uploader.status().pendingCount)

            // Spoofing OFF -> queued & deduplicated
            spoofing = false
            assertEquals(2, uploader.recordLocalWifiScanGcj02(30.3127, 120.3322, wifiJson, observedAtMillis = now))
            assertEquals(0, uploader.recordLocalWifiScanGcj02(30.3127, 120.3322, wifiJson, observedAtMillis = now + 10_000L))
            assertEquals(2, uploader.status().pendingCount)

            // Auto upload triggers because pendingCount (2) >= minBatchSize (2)
            val result = runBlocking { uploader.uploadIfReady(force = false) }
            assertTrue(result is WigleUploadResult.Uploaded)
            val uploaded = result as WigleUploadResult.Uploaded
            assertEquals(2, uploaded.uploadedCount)
            assertEquals("20261203-00001", uploaded.transId)
            assertEquals(1, uploads.get())
            assertEquals(0, uploader.status().pendingCount)
            assertEquals(2L, uploader.status().totalUploadedCount)
            assertEquals("20261203-00001", uploader.status().lastTransId)
            assertTrue(lastBody.contains("WigleWifi-1.6"))
            assertTrue(lastBody.contains("name=\"donate\""))
            assertTrue(lastBody.contains("aa:bb:cc:dd:ee:11"))
        } finally {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    @Test
    fun healthCheckerDistinguishesHealthyAccountFromSilentDowngradeDecoy() {
        val now = 1_796_286_000_000L
        var decoyMode = false
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            val body = when {
                url.encodedPath.endsWith("/profile/user") ->
                    """{"userid":"demo","emailVerified":true,"joindate":"2026-12-03T06:41:09.000Z","success":"true"}"""
                url.encodedPath.endsWith("/network/search") && !decoyMode ->
                    """{"success":true,"totalResults":0,"resultCount":0,"results":[]}"""
                else ->
                    """{"success":true,"totalResults":44870,"resultCount":6,"results":[
                        {"netid":"9a:9d:5d:19:e9:71","ssid":"Silverado","lastupdt":"2026-01-07T14:00:00.000Z"},
                        {"netid":"00:3a:98:e9:3c:fe","ssid":"SpectrumSetup-D3","lastupdt":"2022-05-03T22:00:00.000Z"},
                        {"netid":"cc:2d:21:0c:d3:92","ssid":"MarriottBonvoy","lastupdt":"2025-11-18T03:00:00.000Z"}
                    ]}"""
            }
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody())
                .build()
        }.build()
        try {
            val guard = WigleRequestGuard(InMemoryWigleGuardStore(), clock = { now }, minRequestIntervalMs = 0L)
            val transport = WigleTransport(client = http, clock = { now }, guard = guard)
            val checker = WigleAccountHealthChecker(transport, guard, InMemoryWigleGuardStore(), clock = { now })

            val healthy = runBlocking { checker.check("dGVzdDp0b2tlbg==") }
            assertEquals(WigleHealthVerdict.HEALTHY, healthy.verdict)
            assertEquals("demo", healthy.userid)
            assertEquals(0, healthy.probeReturnedRows)

            decoyMode = true
            val downgraded = runBlocking { checker.check("dGVzdDp0b2tlbg==") }
            assertEquals(WigleHealthVerdict.SILENT_DOWNGRADE, downgraded.verdict)
            assertEquals(3, downgraded.probeViolations)
            assertEquals(44870L, downgraded.probeTotalResults)
            assertEquals(listOf("Silverado", "SpectrumSetup-D3", "MarriottBonvoy"), downgraded.sampleSsids)
            assertEquals(WigleHealthVerdict.SILENT_DOWNGRADE, checker.lastReport().verdict)
        } finally {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }
}
