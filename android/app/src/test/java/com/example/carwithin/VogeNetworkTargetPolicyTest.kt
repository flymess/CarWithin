package com.example.carwithin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v12: when mDNS is absent and there is no saved/manual target, do not blindly probe gateway.
 * Manual IP remains highest priority; gateway fallback only with prior evidence.
 */
class VogeNetworkTargetPolicyTest {

    @Test
    fun gatewayFallbackRequiresPriorEvidence() {
        assertFalse(VogeNetwork.shouldFallbackGateway(hasSavedAddress = false, hasManualIp = false))
        assertTrue(VogeNetwork.shouldFallbackGateway(hasSavedAddress = true, hasManualIp = false))
        assertTrue(VogeNetwork.shouldFallbackGateway(hasSavedAddress = false, hasManualIp = true))
        assertTrue(VogeNetwork.shouldFallbackGateway(hasSavedAddress = true, hasManualIp = true))
    }

    @Test
    fun noTargetHintDetailIsActionable() {
        val detail = VogeNetwork.noTargetHintDetail()
        assertTrue(detail.contains("手机热点"))
        assertTrue(detail.contains("手机互联/投屏页"))
        assertTrue(detail.contains("手动填写仪表 IP"))
    }

    @Test
    fun gatewayFromBuildsSameSubnetHost1() {
        assertEquals("192.168.43.1", VogeNetwork.gatewayFrom("192.168.43.20"))
        assertEquals(null, VogeNetwork.gatewayFrom(""))
        assertEquals(null, VogeNetwork.gatewayFrom(null))
    }
}
