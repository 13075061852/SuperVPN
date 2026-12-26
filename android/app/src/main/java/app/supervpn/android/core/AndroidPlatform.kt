package app.supervpn.android.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import app.supervpn.android.data.Runtime
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NetworkInterface
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.StringBox
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import java.net.InetSocketAddress
import java.security.KeyStore
import java.util.Base64
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Bridges libbox to Android system APIs.
 * Every callback invoked across gomobile JNI guards against unchecked exceptions
 * so missing optional permissions never abort the native process.
 */
abstract class AndroidPlatform(private val context: Context) : PlatformInterface {
    private val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    @Volatile private var activeMonitor: UnderlayMonitor? = null

    /** Implemented by the VPN service: establishes the tunnel and returns its fd. */
    abstract fun openTunnel(options: TunOptions): Int

    /** Implemented by the VPN service: protects an outbound socket fd from VPN loop. */
    abstract fun protectSocket(fd: Int): Boolean

    override fun localDNSTransport(): LocalDNSTransport? = null

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun autoDetectInterfaceControl(fd: Int) {
        protectSocket(fd)
    }

    override fun openTun(options: TunOptions): Int = openTunnel(options)

    override fun writeLog(message: String) {
        runCatching { Runtime.appendLog(message) }
    }

    override fun useProcFS(): Boolean = false

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int,
    ): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1
        return try {
            val uid = connectivity.getConnectionOwnerUid(
                ipProtocol,
                InetSocketAddress(sourceAddress, sourcePort),
                InetSocketAddress(destinationAddress, destinationPort),
            )
            if (uid == Process.INVALID_UID) -1 else uid
        } catch (_: Throwable) {
            -1
        }
    }

    override fun packageNameByUid(uid: Int): String = runCatching {
        context.packageManager.getPackagesForUid(uid)?.firstOrNull() ?: ""
    }.getOrDefault("")

    override fun uidByPackageName(packageName: String): Int = runCatching {
        context.packageManager.getApplicationInfo(packageName, 0).uid
    }.getOrDefault(-1)

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        stopMonitor()
        val monitor = UnderlayMonitor(listener)
        activeMonitor = monitor
        monitor.start()
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) = stopMonitor()

    private fun stopMonitor() {
        val monitor = activeMonitor ?: return
        activeMonitor = null
        monitor.stop()
    }

    private inner class UnderlayMonitor(private val listener: InterfaceUpdateListener) {
        private val thread = HandlerThread("supervpn-underlay").apply { start() }
        private val handler = Handler(thread.looper)
        private val unavailable = mutableSetOf<Long>()
        private var lastNetworkHadIpv6 = false
        @Volatile var snapshot: List<Underlay>? = null
            private set

        private val refresh = Runnable {
            if (activeMonitor === this) publish(connectivity.physicalNetworks(unavailable))
        }

        // Avoid synchronous ConnectivityManager queries inside Android's network callbacks.
        // Read a fresh snapshot after the burst of link, capability and default-route events.
        private fun schedule() {
            handler.removeCallbacks(refresh)
            handler.post(refresh)
        }

        private val physical = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                unavailable.remove(network.networkHandle)
                schedule()
            }
            override fun onLost(network: Network) {
                unavailable.add(network.networkHandle)
                schedule()
            }
            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                if (blocked) unavailable.add(network.networkHandle) else unavailable.remove(network.networkHandle)
                schedule()
            }
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = schedule()
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = schedule()
        }

        // Losing default status does not mean a physical network has disappeared.
        private val defaults = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = schedule()
            override fun onLost(network: Network) = schedule()
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = schedule()
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = schedule()
        }

        fun start() {
            publish(connectivity.physicalNetworks())
            runCatching {
                val request = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build()
                connectivity.registerNetworkCallback(request, physical, handler)
            }
            runCatching { connectivity.registerDefaultNetworkCallback(defaults, handler) }
            handler.post(refresh)
        }

        private fun publish(networks: List<Underlay>) {
            if (activeMonitor !== this || networks == snapshot) return
            // updateDefaultInterface calls back into getInterfaces via a different Go thread.
            // Publish first and never hold a JVM lock across the native call.
            snapshot = networks
            val selected = networks.firstOrNull()
            if (selected == null) {
                Runtime.appendLog("暂时没有可用的上网网卡，正在等待 Wi-Fi 或移动网络恢复", "warn")
            } else {
                if (lastNetworkHadIpv6 && !selected.usableIpv6 && Runtime.effectiveSettings.ipv6Enabled) {
                    Runtime.appendLog("当前网络缺少 IPv6 路由，若访问异常，请重新连接以使用 IPv4", "warn")
                }
                lastNetworkHadIpv6 = selected.usableIpv6
            }
            runCatching {
                if (selected == null) listener.updateDefaultInterface("", -1, false, false)
                else listener.updateDefaultInterface(selected.name, selected.index, selected.metered, selected.constrained)
            }.onFailure {
                snapshot = null
                Runtime.appendLog("系统网络接口更新失败", "warn")
            }
        }

        fun stop() {
            runCatching { connectivity.unregisterNetworkCallback(physical) }
            runCatching { connectivity.unregisterNetworkCallback(defaults) }
            handler.removeCallbacksAndMessages(null)
            thread.quitSafely()
        }
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val networks = activeMonitor?.snapshot ?: connectivity.physicalNetworks()
        return InterfaceArray(networks.map { network ->
            NetworkInterface().apply {
                setName(network.name)
                setIndex(network.index)
                setMTU(network.mtu)
                setAddresses(StringArray(network.prefixes))
                setDNSServer(StringArray(network.dnsServers))
                setType(
                    when (network.transport) {
                        Underlay.Transport.Wifi -> Libbox.InterfaceTypeWIFI
                        Underlay.Transport.Cellular -> Libbox.InterfaceTypeCellular
                        Underlay.Transport.Ethernet -> Libbox.InterfaceTypeEthernet
                        Underlay.Transport.Other -> Libbox.InterfaceTypeOther
                    },
                )
                setFlags(network.flags)
                setMetered(network.metered)
            }
        })
    }

    override fun underNetworkExtension(): Boolean = false

    override fun includeAllNetworks(): Boolean = false

    override fun clearDNSCache() = Unit

    override fun readWIFIState(): WIFIState? = runCatching {
        val manager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return@runCatching null
        @Suppress("DEPRECATION")
        val info = manager.connectionInfo ?: return@runCatching null
        var ssid = info.ssid ?: return@runCatching null
        if (ssid == "<unknown ssid>") return@runCatching WIFIState("", "")
        if (ssid.startsWith("\"") && ssid.endsWith("\"") && ssid.length >= 2) {
            ssid = ssid.substring(1, ssid.length - 1)
        }
        WIFIState(ssid, info.bssid ?: "")
    }.getOrNull()

    override fun systemCertificates(): StringIterator {
        // Use Android's trusted roots for the core's TLS and DNS-over-HTTPS clients.
        // An empty iterator retains libbox's own system-store fallback.
        val certificates = runCatching {
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as KeyStore?)
            val encoder = Base64.getMimeEncoder(64, byteArrayOf(10))
            factory.trustManagers.filterIsInstance<X509TrustManager>()
                .flatMap { it.acceptedIssuers.toList() }.distinct()
                .map { "-----BEGIN CERTIFICATE-----\n${encoder.encodeToString(it.encoded)}\n-----END CERTIFICATE-----\n" }
        }.getOrDefault(emptyList())
        return StringArray(certificates)
    }

    override fun sendNotification(notification: Notification?): Unit = Unit

    fun dnsServerAddress(options: TunOptions): String? = runCatching {
        val box: StringBox? = options.getDNSServerAddress()
        box?.value
    }.getOrNull()
}
