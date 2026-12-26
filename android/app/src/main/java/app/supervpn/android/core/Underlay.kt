package app.supervpn.android.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.system.Os
import android.system.OsConstants
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface

/** Pure values only. The same snapshot is passed to both libbox callbacks. */
internal data class Underlay(
    val handle: Long,
    val name: String,
    val index: Int,
    val transport: Transport,
    val validated: Boolean,
    val metered: Boolean,
    val constrained: Boolean,
    val usableIpv6: Boolean,
    val prefixes: List<String>,
    val dnsServers: List<String>,
    val mtu: Int,
    val flags: Int,
) {
    enum class Transport { Ethernet, Wifi, Cellular, Other }
}

internal fun isPhysicalInternet(name: String, internet: Boolean, notVpn: Boolean, vpn: Boolean): Boolean {
    if (!internet || !notVpn || vpn || name.isBlank()) return false
    // Some OEMs expose the Wi-Fi/cell transport of the VPN on the tunnel itself.
    return !name.startsWith("tun", true) && !name.startsWith("utun", true) &&
        !name.startsWith("vpn", true) && !name.startsWith("tap", true) && name != "lo"
}

internal fun supportsPublicIpv6(addresses: List<InetAddress>, hasDefaultRoute: Boolean): Boolean =
    hasDefaultRoute && addresses.any { address ->
        // Link-local, ULA, loopback and multicast addresses do not prove an Internet path.
        address is Inet6Address && (address.address[0].toInt() and 0xe0) == 0x20
    }

/** When Android reports a VPN as active, choose a validated physical fallback. */
internal fun selectUnderlays(
    candidates: List<Underlay>,
    active: Long?,
    unavailable: Set<Long> = emptySet(),
): List<Underlay> = candidates
    .filter { it.index > 0 && it.handle !in unavailable }
    .sortedWith(
        compareByDescending<Underlay> { it.handle == active }
            .thenByDescending { it.validated }
            .thenBy { it.metered }
            .thenBy { it.transport.ordinal }
            .thenBy { it.handle },
    )
    .distinctBy { it.index }

private fun InetAddress.plainAddress() = hostAddress?.substringBefore('%')

@Suppress("DEPRECATION")
internal fun ConnectivityManager.physicalNetworks(unavailable: Set<Long> = emptySet()): List<Underlay> {
    val active = runCatching { activeNetwork }.getOrNull()
    val networks = runCatching { allNetworks.toList() }.getOrDefault(emptyList())
    val candidates = (listOfNotNull(active) + networks).distinct().mapNotNull { network ->
        if (network.networkHandle in unavailable) return@mapNotNull null
        // During a handover a Network or its Linux interface can disappear between calls.
        runCatching {
            val caps = getNetworkCapabilities(network) ?: return@runCatching null
            val link = getLinkProperties(network) ?: return@runCatching null
            val name = link.interfaceName ?: return@runCatching null
            if (!isPhysicalInternet(
                    name, caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                ) || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
            ) return@runCatching null
            // Some ROMs restrict NetworkInterface enumeration. LinkProperties supplies
            // the addresses, so the kernel's interface index is enough in that case.
            val local = runCatching { NetworkInterface.getByName(name) }.getOrNull()
            val index = local?.index?.takeIf { it > 0 } ?: Os.if_nametoindex(name)
            if (index <= 0 || runCatching { local?.isUp == false || local?.isLoopback == true }.getOrDefault(false)) {
                return@runCatching null
            }
            val routes = link.routes.filter { it.isDefaultRoute }
            if (routes.isEmpty()) return@runCatching null
            val invalidFlags = OsConstants.IFA_F_DADFAILED or OsConstants.IFA_F_TENTATIVE or OsConstants.IFA_F_DEPRECATED
            val addresses = link.linkAddresses.filter { it.flags and invalidFlags == 0 }
            if (addresses.isEmpty()) return@runCatching null
            val transport = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Underlay.Transport.Wifi
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Underlay.Transport.Cellular
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Underlay.Transport.Ethernet
                else -> Underlay.Transport.Other
            }
            var flags = OsConstants.IFF_UP or OsConstants.IFF_RUNNING
            if (runCatching { local?.isPointToPoint == true }.getOrDefault(false)) flags = flags or OsConstants.IFF_POINTOPOINT
            if (runCatching { local?.supportsMulticast() == true }.getOrDefault(false)) flags = flags or OsConstants.IFF_MULTICAST
            Underlay(
                handle = network.networkHandle, name = name, index = index, transport = transport,
                validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                constrained = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_CONGESTED),
                usableIpv6 = supportsPublicIpv6(
                    addresses.map { it.address }, routes.any { it.destination.address is Inet6Address },
                ),
                prefixes = addresses.mapNotNull { addr ->
                    addr.address.plainAddress()?.let { "$it/${addr.prefixLength}" }
                },
                dnsServers = link.dnsServers.mapNotNull { it.plainAddress() },
                mtu = runCatching { local?.mtu?.takeIf { it > 0 } ?: 1500 }.getOrDefault(1500),
                flags = flags,
            )
        }.getOrNull()
    }
    return selectUnderlays(candidates, active?.networkHandle, unavailable)
}

/** Do not borrow IPv6 from an idle SIM when the selected Wi-Fi path is IPv4-only. */
fun usableIpv6Underlay(context: Context): Boolean {
    val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
    return manager.physicalNetworks().firstOrNull()?.usableIpv6 == true
}
