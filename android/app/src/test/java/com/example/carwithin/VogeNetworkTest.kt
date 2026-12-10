package com.example.carwithin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VogeNetworkTest {
    private fun candidate(name: String, ip: String) = VogeNetwork.AddressCandidate(name, ip)

    @Test fun skipsVpnTunnelCellularAndLoopbackInterfaces() {
        val candidates = listOf(
            candidate("tun0", "172.19.0.1"),
            candidate("wg0", "10.8.0.2"),
            candidate("ppp0", "10.64.64.1"),
            candidate("rmnet_data0", "10.174.82.223"),
            candidate("ccmni0", "10.174.82.224"),
            candidate("pdp0", "10.174.82.225"),
            candidate("v4-rmnet0", "10.174.82.226"),
            candidate("lo", "10.0.0.9"),
        )
        for (candidate in candidates) {
            assertTrue(candidate.interfaceName, VogeNetwork.isExcludedInterface(candidate.interfaceName))
        }
        assertNull(VogeNetwork.selectLocalIpv4(candidates))
    }

    @Test fun prefersHotspotWifiInterfaceOverEarlierUnknownOrVpnCandidates() {
        val candidates = listOf(
            candidate("tun0", "172.19.0.1"),
            candidate("rmnet_data0", "10.174.82.223"),
            candidate("eth0", "10.20.30.40"),
            candidate("wlan0", "192.168.43.1"),
        )
        assertEquals("192.168.43.1", VogeNetwork.selectLocalIpv4(candidates))
    }

    @Test fun acceptsHotspotInterfaceNamesAndRanksPreferredOnesFirst() {
        for (name in listOf("wlan0", "swlan0", "softap0", "ap0", "wifi0")) {
            assertTrue(name, VogeNetwork.isPreferredInterface(name))
            assertEquals(
                "192.168.43.1",
                VogeNetwork.selectLocalIpv4(
                    listOf(
                        candidate("rmnet0", "10.0.0.2"),
                        candidate(name, "192.168.43.1"),
                    ),
                ),
            )
        }
        assertEquals(
            "192.168.43.1",
            VogeNetwork.selectLocalIpv4(
                listOf(
                    candidate("ap0", "192.168.43.2"),
                    candidate("rmnet0", "10.0.0.2"),
                    candidate("wlan0", "192.168.43.1"),
                ),
            ),
        )
    }

    @Test fun ignoresNonPrivateAddressesAndFallsBackToUsablePrivateInterface() {
        assertNull(
            VogeNetwork.selectLocalIpv4(
                listOf(
                    candidate("wlan0", "8.8.8.8"),
                    candidate("wlan1", "169.254.1.1"),
                    candidate("wlan2", "127.0.0.1"),
                ),
            ),
        )
        assertEquals(
            "10.0.0.5",
            VogeNetwork.selectLocalIpv4(
                listOf(
                    candidate("tun0", "172.19.0.1"),
                    candidate("eth0", "10.0.0.5"),
                ),
            ),
        )
    }
}
