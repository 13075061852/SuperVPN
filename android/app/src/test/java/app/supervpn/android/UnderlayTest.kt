package app.supervpn.android

import app.supervpn.android.core.Underlay
import app.supervpn.android.core.isPhysicalInternet
import app.supervpn.android.core.selectUnderlays
import app.supervpn.android.core.supportsPublicIpv6
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class UnderlayTest {
    private val wifi = Underlay(
        handle = 10L, name = "wlan0", index = 4, transport = Underlay.Transport.Wifi,
        validated = true, metered = false, constrained = false, usableIpv6 = false,
        prefixes = listOf("192.0.2.1/24"), dnsServers = emptyList(), mtu = 1500, flags = 0,
    )
    private val cellular = wifi.copy(
        handle = 11L, name = "rmnet0", index = 5, transport = Underlay.Transport.Cellular,
        metered = true, usableIpv6 = true,
    )

    @Test fun rejectsVpnEvenIfTheSystemLabelsItAsWifiOrOmitsTransport() {
        assertTrue(isPhysicalInternet("wlan0", true, true, false))
        assertFalse(isPhysicalInternet("wlan0", true, true, true))
        assertFalse(isPhysicalInternet("wlan0", true, false, false))
        assertFalse(isPhysicalInternet("rmnet0", false, true, false))
        for (name in listOf("tun0", "tun12", "utun2", "vpn0", "tap1", "lo", "")) {
            assertFalse(isPhysicalInternet(name, true, true, false))
        }
    }

    @Test fun defaultPhysicalNetworkWinsAndDoesNotBorrowIpv6FromIdleCellular() {
        val candidates = listOf(cellular, wifi)
        assertEquals(cellular, selectUnderlays(candidates, cellular.handle).first())
        assertFalse(selectUnderlays(candidates, wifi.handle).first().usableIpv6)
        // Unknown active handle represents the just-established VPN.
        assertEquals(wifi, selectUnderlays(candidates, 99L).first())
        assertEquals(cellular, selectUnderlays(listOf(wifi.copy(validated = false), cellular), 99L).first())
    }

    @Test fun lostOrInvalidInterfacesCannotBeReportedEvenIfStillListedByAndroid() {
        val candidates = listOf(wifi, cellular, wifi.copy(index = -1, handle = 22L))
        assertEquals(listOf(cellular), selectUnderlays(candidates, wifi.handle, setOf(wifi.handle)))
        assertTrue(selectUnderlays(candidates, 22L, setOf(wifi.handle, cellular.handle)).isEmpty())
        assertEquals(wifi, selectUnderlays(candidates, wifi.handle).first())
        val duplicate = wifi.copy(handle = 12L)
        assertEquals(listOf(duplicate), selectUnderlays(listOf(wifi, duplicate), duplicate.handle))
    }

    @Test fun ipv6RequiresBothGlobalUnicastAddressAndDefaultRoute() {
        val local = listOf("127.0.0.1", "::1", "::", "fe80::1234", "fd00::1", "ff02::1").map(InetAddress::getByName)
        assertFalse(supportsPublicIpv6(local, true))
        val global = local + InetAddress.getByName("2606:4700:4700::1001")
        assertFalse(supportsPublicIpv6(global, false))
        assertTrue(supportsPublicIpv6(global, true))
    }
}
