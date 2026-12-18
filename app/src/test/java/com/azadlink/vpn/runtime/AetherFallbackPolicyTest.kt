package com.azadlink.vpn.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

class AetherFallbackPolicyTest {
    @Test
    fun balancedScanFallsBackToThoroughFullSubnetScan() {
        assertEquals("thorough", AetherAutoConnector.fallbackScanModeFor("balanced", "balanced"))
    }

    @Test
    fun turboScanFallsBackToBalancedScan() {
        assertEquals("balanced", AetherAutoConnector.fallbackScanModeFor("turbo", "turbo"))
    }

    @Test
    fun explicitThoroughModeIsPreservedAfterItsTurboFirstAttempt() {
        assertEquals("thorough", AetherAutoConnector.fallbackScanModeFor("thorough", "turbo"))
    }

    @Test
    fun automaticTransportStartsOnHttp2AndReusesLastWorkingTransport() {
        assertEquals("h2", ConnectionPolicy.preferredTransport(null))
        assertEquals("h2", ConnectionPolicy.preferredTransport("unknown"))
        assertEquals("h3", ConnectionPolicy.preferredTransport("H3"))
        assertEquals("h3", ConnectionPolicy.transportFallback("h2"))
        assertEquals("h2", ConnectionPolicy.transportFallback("h3"))
    }

    @Test
    fun automaticIpStartsOnIpv4AndWidensOnFallback() {
        assertEquals("v4", ConnectionPolicy.autoIpVersion(false))
        assertEquals("both", ConnectionPolicy.autoIpVersion(true))
    }

    @Test
    fun capableDevicesGetABoostedPerformanceProfile() {
        assertEquals("high", ConnectionPolicy.recommendedPerfProfile(8, 8_192L))
        assertEquals("medium", ConnectionPolicy.recommendedPerfProfile(4, 1_536L))
        assertEquals(null, ConnectionPolicy.recommendedPerfProfile(2, 4_096L))
        assertEquals(null, ConnectionPolicy.recommendedPerfProfile(8, 512L))
    }

    @Test
    fun socksPollingIsFastFirstThenSlower() {
        assertEquals(200L, ConnectionPolicy.socksPollDelayMillis(0L))
        assertEquals(500L, ConnectionPolicy.socksPollDelayMillis(5_000L))
        assertEquals(1_000L, ConnectionPolicy.socksPollDelayMillis(20_000L))
    }
}
