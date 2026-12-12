package com.azadlink.vpn.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PsiphonConnectionPolicyTest {
    @Test
    fun masqueChainTriesHttp2AfterHttp3Failure() {
        assertEquals("h2", PsiphonAutoConnector.nextChainTransport("h3", false))
    }

    @Test
    fun masqueChainDoesNotLoopAfterHttp2Fallback() {
        assertNull(PsiphonAutoConnector.nextChainTransport("h2", true))
    }

    @Test
    fun masqueChainUsesConnectIpAuthorityAsSni() {
        assertEquals("cloudflareaccess.com", PsiphonAutoConnector.MASQUE_CONNECT_SNI)
    }

    @Test
    fun fastInitialChainScanGetsBroaderHttp2Fallback() {
        assertEquals("turbo", PsiphonAutoConnector.chainScanModeFor("h3"))
        assertEquals("balanced", PsiphonAutoConnector.chainScanModeFor("h2"))
    }
}
