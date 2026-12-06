package com.vincenthzr.locationspoofer.utils

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class BleObservationTest {
    @Test fun emptyCompletionDiffersFromPlatformFailureAndOffOrDenied() = runBlocking {
        val empty = collectBleWindow<Int>(1, start = { _, _ -> }, stop = {})
        assertEquals(emptyList<Int>(), empty)
        assertEquals(BleScanStatus.EMPTY, BleObservation.completed("[]", 0).status)
        val failed = collectBleWindow<Int>(10000, start = { receive, fail -> receive(1); fail(); receive(2) }, stop = {})
        assertNull(failed)
        for (state in listOf(BleScanStatus.FAILED, BleScanStatus.ADAPTER_OFF, BleScanStatus.PERMISSION_DENIED, BleScanStatus.UNAVAILABLE)) {
            val result = BleObservation(state)
            assertNotEquals(BleScanStatus.EMPTY, result.status)
            assertEquals(0, result.count); assertEquals("[]", result.recordsJson)
        }
    }

    @Test fun stopAlwaysRunsAndLateCallbacksDoNotChangeCompletedWindow() = runBlocking {
        lateinit var late: (Int) -> Unit
        var stops = 0
        val received = collectBleWindow<Int>(1, start = { receive, _ -> late = receive; receive(1) }, stop = { stops++ })
        late(2)
        assertEquals(listOf(1), received)
        assertEquals(BleScanStatus.OBSERVED, BleObservation.completed("[{}]", 1).status)
        assertEquals(1, stops)
    }

    @Test fun cancellationCleansUpAndIsNotReportedAsAZeroObservation() = runBlocking {
        var stopped = 0
        val task = async(start = CoroutineStart.UNDISPATCHED) {
            collectBleWindow<Int>(10000, start = { _, _ -> }, stop = { stopped++ })
        }
        task.cancelAndJoin()
        assertTrue(task.isCancelled)
        assertEquals(1, stopped)
    }

    @Test fun aggregatesMultiPacketBleWindowPreferringScanRecordNameRicherPayloadAndMedianRssi() {
        val shortAdv = byteArrayOf(0x02, 0x01, 0x06, 0x00, 0x00, 0x00, 0x00, 0x00)
        val fullAdv = byteArrayOf(0x02, 0x01, 0x06, 0x05, 0x09, 'B'.code.toByte(), 'E'.code.toByte(), 'A'.code.toByte(), 'C'.code.toByte(), 0x00, 0x00)
        val aggregated = aggregateBleObservations(listOf(
            RawBleSample("aa:bb:cc:dd:ee:01", null, null, -95, shortAdv),
            RawBleSample("AA:BB:CC:DD:EE:01", "LegacyName", "BEAC", -62, fullAdv),
            RawBleSample("AA:BB:CC:DD:EE:01", null, null, -60, shortAdv),
            RawBleSample("aa:bb:cc:dd:ee:02", "DeviceOnly", null, -70, null)
        ))
        assertEquals(2, aggregated.size)
        val first = aggregated[0]
        assertEquals("AA:BB:CC:DD:EE:01", first.address)
        assertEquals("BEAC", first.name)
        assertEquals(-62, first.rssi)
        assertEquals("0201060509424541430000", first.scanRecordHex)
        val second = aggregated[1]
        assertEquals("AA:BB:CC:DD:EE:02", second.address)
        assertEquals("DeviceOnly", second.name)
        assertEquals(-70, second.rssi)
        assertEquals("", second.scanRecordHex)
    }

    @Test fun mergeBluetoothMetadataPreservesNonEmptyNameAndRicherPayload() {
        val (name1, hex1) = mergeBluetoothMetadata("DingTalk-Beacon", "0201060509424541430000", "", "0201060000")
        assertEquals("DingTalk-Beacon", name1)
        assertEquals("0201060509424541430000", hex1)

        val (name2, hex2) = mergeBluetoothMetadata("", "0201060000", "NewBeacon", "0201060509424541430000")
        assertEquals("NewBeacon", name2)
        assertEquals("0201060509424541430000", hex2)
    }
}
