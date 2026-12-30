package app.supervpn.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import app.supervpn.android.MainActivity
import app.supervpn.android.R
import app.supervpn.android.core.AndroidPlatform
import app.supervpn.android.core.usableIpv6Underlay
import app.supervpn.android.data.AppData
import app.supervpn.android.data.ConfigBuilder
import app.supervpn.android.data.Node
import app.supervpn.android.data.forUnderlay
import app.supervpn.android.data.ClashApiClient
import app.supervpn.android.data.CrashGuard
import app.supervpn.android.data.Runtime
import app.supervpn.android.data.Settings
import app.supervpn.android.data.applyAllowList
import app.supervpn.android.data.safeMessage
import go.Seq
import io.nekohasekai.libbox.BoxService
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.RoutePrefixIterator
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.TunOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.InetAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Foreground VpnService that hosts the sing-box core through libbox.
 * A connection is only reported after the core started successfully; failures
 * stop the tunnel and surface the real error instead of a fake success.
 */
class SuperVpnService : VpnService() {
    private var service: BoxService? = null
    private var tunnel: ParcelFileDescriptor? = null
    private val locker = Any()
    private val main = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "supervpn-core") }
    private val coreDispatcher = worker.asCoroutineDispatcher()
    @Volatile private var generation = 0L

    override fun onCreate() {
        super.onCreate()
        runCatching { startForegroundNotification("正在准备 VPN 服务") }
            .onFailure { err -> CrashGuard.record(this, "SuperVpnService.onCreate", err) }
        serviceScope.launch {
            Runtime.observeReconnects(preflight = ::availableSettings, validate = ::validateReplacement) {
                val node = Runtime.selectedNode()
                if (node != null && !worker.isShutdown) connect(Runtime.data, node)
            }
        }
    }

    // Check subscription changes while the previous tunnel is still usable. Serialize
    // native calls with teardown, and never expose the parser's raw (possibly secret) input.
    private suspend fun validateReplacement(snapshot: AppData, node: Node): Boolean = withContext(coreDispatcher) {
        runCatching { Libbox.checkConfig(ConfigBuilder.build(snapshot, node)) }.isSuccess
    }

    // Resolve the actual device scope before closing the working tunnel. Builder
    // remains authoritative if an app disappears between this check and establish().
    private suspend fun availableSettings(settings: Settings): Settings = withContext(Dispatchers.IO) {
        val network = settings.forUnderlay(usableIpv6Underlay(this@SuperVpnService))
        if (network.perAppMode == "all") return@withContext network
        network.copy(perAppPackages = network.perAppPackages.filter { pkg ->
            runCatching {
                @Suppress("DEPRECATION")
                val app = packageManager.getApplicationInfo(pkg, 0)
                network.perAppMode == "bypass" || app.enabled
            }.getOrDefault(false)
        })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            disconnect("已断开连接")
            return START_NOT_STICKY
        }
        val nodeId = intent?.getStringExtra(EXTRA_NODE_ID)
        if (nodeId == null || intent?.action != ACTION_START) {
            disconnect("缺少连接配置")
            return START_NOT_STICKY
        }
        // A queued start may outlive the process which requested it. A later stop,
        // revocation or start must invalidate this waiter before it can open a tunnel.
        if (!Runtime.startupReady) {
            val request = ++generation
            serviceScope.launch {
                val ready = Runtime.awaitStartup()
                if (request != generation) return@launch
                if (ready) startRequestedNode(nodeId) else stopSelfSafely()
            }
            return START_STICKY
        }
        return startRequestedNode(nodeId)
    }

    private fun startRequestedNode(nodeId: String): Int {
        val snapshot = Runtime.data
        val node = snapshot.nodes.firstOrNull { it.id == nodeId }
        if (node == null) {
            disconnect("缺少连接配置")
            return START_NOT_STICKY
        }
        connect(snapshot, node)
        return START_STICKY
    }

    // Keep native start and teardown off the UI thread and in order. A revoked or
    // superseded start can never publish a connected state or restart monitoring.
    private fun connect(snapshot: AppData, node: Node) {
        val request = ++generation
        val status = if (Runtime.connected) "正在重连" else "正在连接"
        Runtime.updateConnectionState(false, isBusy = true, statusText = status)
        runCatching { startForegroundNotification("$status ${node.name}") }

        worker.execute {
            closeCore()
            if (request != generation) return@execute
            // The native bridge can wrap exceptions thrown from openTunnel.
            val missingApps = AtomicBoolean(false)
            try {
                // The core and Android's VPN builder must agree on the same network and address families.
                val settings = snapshot.settings.forUnderlay(usableIpv6Underlay(this))
                val applied = AtomicReference(settings)
                val config = ConfigBuilder.build(snapshot.copy(settings = settings), node)
                setupLibbox()
                val platform = object : AndroidPlatform(this@SuperVpnService) {
                    override fun openTunnel(options: TunOptions): Int {
                        check(request == generation)
                        return establishTunnel(options, settings, applied) { missingApps.set(true) }
                    }
                    override fun protectSocket(fd: Int): Boolean = protect(fd)
                }
                Libbox.checkConfig(config)
                val created = Libbox.newService(config, platform)
                service = created
                created.start()
                main.post {
                    if (generation != request) return@post
                    Runtime.updateConnectionState(
                        isConnected = true, statusText = "隧道已连接", nodeId = node.id, nodeName = node.name,
                        mode = settings.outboundMode, appliedSettings = applied.get(), startedWith = snapshot,
                    )
                    if (snapshot.settings.ipv6Enabled && !settings.ipv6Enabled) {
                        Runtime.appendLog("底层网络没有可用的 IPv6 默认路由，本次连接使用 IPv4")
                    }
                    Runtime.appendLog("隧道已连接 · ${if (settings.nodeDns) "节点解析" else "加密 DNS"}")
                    runCatching { startForegroundNotification("隧道已连接 · ${node.name}") }
                    startTrafficMonitor(request)
                }
            } catch (e: Throwable) {
                closeCore()
                main.post {
                    if (generation != request) return@post
                    val repair = missingApps.get() && Runtime.data.settings.perAppMode == "only"
                    val message = if (missingApps.get()) "系统未能接管已选应用，请检查应用分流"
                    else safeMessage(e.message ?: e.javaClass.simpleName).take(240)
                    Runtime.appendLog("连接失败：$message", level = "error")
                    Runtime.updateConnectionState(false, statusText = "未连接", error = message.takeUnless { repair })
                    Runtime.needsAppSelection = repair
                    stopSelfSafely()
                }
            }
        }
    }

    private fun startTrafficMonitor(request: Long) {
        thread(name = "supervpn-traffic", isDaemon = true) {
            try {
                Thread.sleep(400)
                while (request == generation) {
                    ClashApiClient.streamTraffic(
                        onSample = { sample -> Runtime.recordTrafficSample(sample) { request == generation } },
                        isActive = { request == generation },
                    )
                    Runtime.pauseTelemetry { request == generation }
                    if (request == generation) Thread.sleep(1000)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun closeCore() {
        runCatching { service?.close() }
        service = null
        closeTunnel()
    }

    private fun disconnect(reason: String) {
        if (worker.isShutdown) return
        val request = ++generation
        Runtime.updateConnectionState(false, isBusy = true, statusText = "正在断开")
        worker.execute {
            closeCore()
            main.post {
                if (request != generation) return@post
                Runtime.updateConnectionState(false, statusText = "未连接")
                Runtime.appendLog(reason)
                stopSelfSafely()
            }
        }
    }

    private fun stopSelfSafely() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun setupLibbox() {
        Seq.setContext(applicationContext)
        val baseDir = filesDir
        val workingDir = File(baseDir, "working").apply { mkdirs() }
        val tempDir = File(baseDir, "temp").apply { mkdirs() }
        if (libboxInitialized.compareAndSet(false, true)) {
            val options = SetupOptions()
            options.setBasePath(baseDir.absolutePath)
            options.setWorkingPath(workingDir.absolutePath)
            options.setTempPath(tempDir.absolutePath)
            options.setFixAndroidStack(true)
            try {
                Libbox.setup(options)
            } catch (e: Throwable) {
                libboxInitialized.set(false)
                throw e
            }
        }
    }

    private fun establishTunnel(
        options: TunOptions,
        settings: Settings,
        applied: AtomicReference<Settings>,
        missingApps: () -> Unit,
    ): Int {
        if (prepare(this) != null) {
            throw IllegalStateException("缺少系统 VPN 授权，请重新点击连接并允许")
        }

        val builder = Builder()
            .setSession("SuperVPN")
            .setMtu(options.getMTU().coerceIn(1280, 9000))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }
        runCatching { builder.setUnderlyingNetworks(null) }

        var hasInet4Address = false
        options.getInet4Address()?.let { iter ->
            while (iter.hasNext()) {
                val p = iter.next()
                val addr = p.address()
                if (!addr.isNullOrEmpty()) {
                    builder.addAddress(addr, p.prefix())
                    hasInet4Address = true
                }
            }
        }
        var hasInet6Address = false
        options.getInet6Address()?.let { iter ->
            while (iter.hasNext()) {
                val p = iter.next()
                val addr = p.address()
                if (!addr.isNullOrEmpty()) {
                    builder.addAddress(addr, p.prefix())
                    hasInet6Address = true
                }
            }
        }

        val dns = runCatching { options.getDNSServerAddress()?.value }.getOrNull()?.takeIf { it.isNotBlank() } ?: "172.19.0.2"
        check(hasInet4Address && options.getAutoRoute()) { "VPN 缺少 IPv4 地址或默认路由" }
        builder.addDnsServer(dns)

        if (options.getAutoRoute()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val v4Routes = options.getInet4RouteAddress()
                if (v4Routes != null && v4Routes.hasNext()) {
                    addPrefixes({ addr, prefix -> builder.addRoute(IpPrefix(InetAddress.getByName(addr), prefix)) }, v4Routes)
                } else if (hasInet4Address) {
                    builder.addRoute("0.0.0.0", 0)
                }

                val v6Routes = options.getInet6RouteAddress()
                if (v6Routes != null && v6Routes.hasNext()) {
                    addPrefixes({ addr, prefix -> builder.addRoute(IpPrefix(InetAddress.getByName(addr), prefix)) }, v6Routes)
                } else if (hasInet6Address) {
                    builder.addRoute("::", 0)
                }

                addPrefixes(
                    { addr, prefix -> builder.excludeRoute(IpPrefix(InetAddress.getByName(addr), prefix)) },
                    options.getInet4RouteExcludeAddress(),
                )
                addPrefixes(
                    { addr, prefix -> builder.excludeRoute(IpPrefix(InetAddress.getByName(addr), prefix)) },
                    options.getInet6RouteExcludeAddress(),
                )
            } else {
                val v4Range = options.getInet4RouteRange()
                if (v4Range != null && v4Range.hasNext()) {
                    addPrefixes(builder::addRoute, v4Range)
                } else if (hasInet4Address) {
                    builder.addRoute("0.0.0.0", 0)
                }

                val v6Range = options.getInet6RouteRange()
                if (v6Range != null && v6Range.hasNext()) {
                    addPrefixes(builder::addRoute, v6Range)
                } else if (hasInet6Address) {
                    builder.addRoute("::", 0)
                }
            }
        }

        // Per-app split tunneling
        val accepted = mutableListOf<String>()
        when (settings.perAppMode) {
            "only" -> {
                val hasAllowedApp = settings.applyAllowList { pkg ->
                    runCatching {
                        @Suppress("DEPRECATION")
                        val enabled = packageManager.getApplicationInfo(pkg, 0).enabled
                        if (enabled) {
                            builder.addAllowedApplication(pkg)
                            accepted += pkg
                        }
                        enabled
                    }.getOrDefault(false)
                }
                if (!hasAllowedApp) {
                    missingApps()
                    error("系统未能接管已选应用，请检查应用分流")
                }
            }
            "bypass" -> {
                builder.addDisallowedApplication(packageName)
                settings.perAppPackages.forEach { pkg ->
                    if (pkg != packageName) {
                        try {
                            builder.addDisallowedApplication(pkg)
                            accepted += pkg
                        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                            Runtime.appendLog("已忽略未安装的绕过应用", "warn")
                        }
                    }
                }
            }
            else -> {
                builder.addDisallowedApplication(packageName)
            }
        }

        val established = builder.establish() ?: throw IllegalStateException("系统拒绝建立 VPN 隧道")
        applied.set(settings.copy(perAppPackages = accepted.distinct()))
        synchronized(locker) {
            runCatching { tunnel?.close() }
            tunnel = established
        }
        return established.fd
    }

    private fun addPrefixes(
        target: (String, Int) -> Unit,
        iterator: RoutePrefixIterator?,
    ) {
        if (iterator == null) return
        while (iterator.hasNext()) {
            val prefix = iterator.next()
            val address = prefix.address()
            if (address.isNullOrEmpty()) continue
            target(address, prefix.prefix())
        }
    }

    private fun closeTunnel() {
        synchronized(locker) {
            runCatching { tunnel?.close() }
            tunnel = null
        }
    }

    override fun onRevoke() {
        main.post { disconnect("VPN 授权已被系统撤销") }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        generation++
        worker.execute { closeCore() }
        worker.shutdown()
        if (Runtime.connected || Runtime.busy) {
            Runtime.updateConnectionState(false, statusText = "未连接", error = Runtime.lastError)
        }
        super.onDestroy()
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL_ID, "VPN 状态", NotificationManager.IMPORTANCE_LOW)
        channel.setShowBadge(false)
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        ensureChannel()
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, SuperVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("SuperVPN")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "断开", stop).build())
        return builder.build()
    }

    private fun startForegroundNotification(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val ACTION_START = "app.supervpn.android.action.START"
        const val ACTION_STOP = "app.supervpn.android.action.STOP"
        const val EXTRA_NODE_ID = "node_id"
        private const val CHANNEL_ID = "supervpn-status"
        private const val NOTIFICATION_ID = 1001
        private val libboxInitialized = AtomicBoolean(false)
    }
}
