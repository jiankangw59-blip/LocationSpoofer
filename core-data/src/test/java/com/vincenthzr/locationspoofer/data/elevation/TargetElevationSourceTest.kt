package com.vincenthzr.locationspoofer.data.elevation

import com.vincenthzr.locationspoofer.utils.RequestProxyLease
import com.vincenthzr.locationspoofer.utils.RequestProxyLeaseProvider
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class TargetElevationSourceTest {
    @Test fun keysQuantizeTheSentPointAndHandlePolesDateLineAndSignedZero() {
        assertEquals("52.5200,13.4100", TargetElevationSource.key(52.519999, 13.410004))
        assertEquals("0.0000,0.0000", TargetElevationSource.key(-0.00001, -0.0))
        assertEquals("90.0000,-180.0000", TargetElevationSource.key(90.0, 180.0))
        assertEquals(TargetElevationSource.key(-90.0, -180.0), TargetElevationSource.key(-90.0, 179.99999))
        for (lat in listOf(-90.1, 90.1, Double.NaN, Double.POSITIVE_INFINITY)) assertNull(TargetElevationSource.key(lat, 0.0))
        for (lon in listOf(-180.1,180.1,Double.NaN)) assertNull(TargetElevationSource.key(0.0,lon))
    }

    @Test fun acceptsNumericSeaSurfaceAndBelowSeaLevelTerrain() {
        assertEquals(38.0, TargetElevationSource.parseSurface("""{"elevation":[38.0]}""")!!, 0.0)
        assertEquals(-427.0, TargetElevationSource.parseSurface("""{"elevation":[-427.0]}""")!!, 0.0)
        assertEquals(0.0, TargetElevationSource.parseSurface("""{"elevation":[0]}""")!!, 0.0)
    }

    @Test fun missingBadOrBatchSamplesNeverBecomeSeaLevel() {
        for (data in listOf("{}", "[]", "null", "garbage", """{"error":true,"elevation":[1]}"""))
            assertNull(data, TargetElevationSource.parseSurface(data))
        for (values in listOf("null", "[]", "[null]", "[nan]", "[NaN]", "[1e999]", "[1,2]", "[{}]", """["0"]""", "[-999]", "[-32768]"))
            assertNull(values, TargetElevationSource.parseSurface("""{"elevation":$values}"""))
    }

    @Test fun inverseProjectionUsesTheCorrectSignForPositiveAndNegativeGeoidSeparation() {
        assertEquals(TargetElevation(38.0, 82.0), TargetElevationSource.convert(38.0, -44.0))
        assertEquals(TargetElevation(-427.0, -445.0), TargetElevationSource.convert(-427.0, 18.0))
        assertEquals(TargetElevation(0.0,-30.0), TargetElevationSource.convert(0.0,30.0))
        assertEquals(TargetElevation(0.0,0.0), TargetElevationSource.convert(0.0,0.0))
        assertNull(TargetElevationSource.convert(Double.NaN,0.0))
        assertNull(TargetElevationSource.convert(0.0, -999.0))
        assertNull(TargetElevationSource.convert(0.0,Double.NaN))
    }

    @Test fun retriesDirectAutomaticallyOnTransientTimeout() {
        TargetElevationSource.resetRoutingHint()
        val attempts = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (attempts.incrementAndGet() == 1) throw SocketTimeoutException("first attempt timed out")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"elevation":[12.5]}""".toResponseBody()).build()
        }.build()
        try {
            val result = runBlocking { TargetElevationSource.readSurface("30.3100,120.3200", client, proxyProvider = null) }
            assertEquals(12.5, result!!, 0.0)
            assertEquals(2, attempts.get())
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test fun fallsBackToProxyLeaseAndReleasesItWhenDirectFails() {
        TargetElevationSource.resetRoutingHint()
        val held = AtomicBoolean(false)
        val acquisitions = AtomicInteger()
        val releases = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (!held.get()) throw SocketTimeoutException("direct blocked")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"elevation":[8.0]}""".toResponseBody()).build()
        }.build()
        val proxyProvider = RequestProxyLeaseProvider {
            acquisitions.incrementAndGet()
            held.set(true)
            object : RequestProxyLease {
                override val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 18765))
                override suspend fun release() {
                    releases.incrementAndGet()
                    held.set(false)
                }
            }
        }
        try {
            val result = runBlocking { TargetElevationSource.readSurface("30.3100,120.3200", client, proxyProvider = proxyProvider, clock = { 1000L }) }
            assertEquals(8.0, result!!, 0.0)
            assertEquals(1, acquisitions.get())
            assertEquals(1, releases.get())
            assertFalse(held.get())
        } finally {
            TargetElevationSource.resetRoutingHint()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }
}
