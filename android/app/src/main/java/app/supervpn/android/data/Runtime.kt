package app.supervpn.android.data

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LogEntry(
    val time: Long,
    val level: String, // "info" | "warn" | "error"
    val message: String,
) {
    fun formattedTime(): String = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(time))
}

/** Observable UI state shared between the Compose UI and the VPN service. */
object Runtime {
    private val mainHandler by lazy {
        runCatching { Looper.getMainLooper()?.let { Handler(it) } }.getOrNull()
    }

    var data by mutableStateOf(AppData())
        private set
    var connected by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var status by mutableStateOf("未连接")
    var lastError by mutableStateOf<String?>(null)
    var connectedNodeId by mutableStateOf<String?>(null)
    var connectedNodeName by mutableStateOf<String?>(null)
    var connectedSince by mutableLongStateOf(0L)
    private data class Reconnect(val session: Long, val mode: String, val config: TunnelConfig)
    private const val INVALID_UPDATE = "新配置未通过内核校验，已保留当前连接。请检查节点或订阅"
    private val pending = MutableStateFlow<Reconnect?>(null)
    private var startedConfig: TunnelConfig? = null
    private var appliedMode by mutableStateOf("rule")
    private var tunnelSettings by mutableStateOf<Settings?>(null)
    val effectiveSettings: Settings get() = tunnelSettings ?: data.settings
    private val appScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    var modeBusy by mutableStateOf(false)
        private set
    var session by mutableLongStateOf(0L)
        private set
    val effectiveMode: String get() = if (connected) appliedMode else data.settings.outboundMode
    internal val reconnectRequired: Boolean get() = pending.value != null
    var saveError by mutableStateOf<String?>(null)
    private var startup: LibraryStartup? = null
    internal val loading get() = startup?.state == LibraryStartup.State.Loading
    internal val startupReady get() = startup?.state == LibraryStartup.State.Ready
    internal suspend fun awaitStartup(): Boolean = startup?.awaitReady() == true

    // Real-time traffic telemetry from Clash API
    var telemetryAvailable by mutableStateOf(false)
        private set
    var upSpeed by mutableLongStateOf(0L)
    var downSpeed by mutableLongStateOf(0L)
    var totalUp by mutableLongStateOf(0L)
    var totalDown by mutableLongStateOf(0L)
    val speedHistory = mutableStateListOf<TrafficSample>()

    // Latency measurements in memory (keyed by node id)
    val latencies = mutableStateMapOf<String, LatencyResult>()
    var testingAll by mutableStateOf(false)

    // Latest real bandwidth speed test result
    var lastSpeedTest by mutableStateOf<SpeedTestResult?>(null)

    val logs = mutableStateListOf<LogEntry>()

    private var store: Store? = null

    private fun onMain(block: () -> Unit) {
        val handler = mainHandler
        if (handler == null || Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            handler.post(block)
        }
    }

    internal fun attach(source: Lazy<Store>) {
        if (startup != null) return
        startup = LibraryStartup(
            scope = appScope,
            read = { source.value.load() },
            publish = { initial ->
                initializeHistory()
                store = source.value
                data = initial
            },
            onFailure = { lastError = "无法读取本机配置，已暂停写入。请解锁设备后重新打开应用" },
        )
    }

    private fun initializeHistory() {
        if (speedHistory.isEmpty()) {
            repeat(30) { speedHistory.add(TrafficSample()) }
        }
        if (logs.isEmpty()) {
            appendLog("SuperVPN 已启动，节点与订阅保存在本机加密存储中")
        }
    }

    fun appendLog(message: String, level: String? = null) {
        val cleaned = safeMessage(message.trim()).take(400)
        if (cleaned.isEmpty()) return
        val resolvedLevel = level ?: when {
            cleaned.contains("失败") || cleaned.contains("error", ignoreCase = true) || cleaned.contains("fatal", ignoreCase = true) -> "error"
            cleaned.contains("warn", ignoreCase = true) || cleaned.contains("撤销") -> "warn"
            else -> "info"
        }
        onMain {
            logs.add(LogEntry(System.currentTimeMillis(), resolvedLevel, cleaned))
            if (logs.size > 300) logs.removeRange(0, logs.size - 300)
        }
    }

    fun clearLogs() {
        onMain { logs.clear() }
    }

    fun updateConnectionState(
        isConnected: Boolean,
        isBusy: Boolean = false,
        statusText: String,
        error: String? = null,
        nodeId: String? = null,
        nodeName: String? = null,
        mode: String = data.settings.outboundMode,
        appliedSettings: Settings = data.settings,
        startedWith: AppData = data,
    ) {
        onMain {
            session++
            modeBusy = false
            connected = isConnected
            busy = isBusy
            status = statusText
            tunnelSettings = when {
                !isConnected -> null
                appliedSettings.perAppMode == "bypass" && appliedSettings.perAppPackages.isEmpty() ->
                    appliedSettings.copy(perAppMode = "all")
                else -> appliedSettings
            }
            startedConfig = if (isConnected) {
                startedWith.nodes.firstOrNull { it.id == nodeId }?.let { startedWith.tunnelConfig(it) }
            } else null
            lastError = error?.let(::safeMessage)
            if (isConnected) {
                connectedNodeId = nodeId
                connectedNodeName = nodeName
                connectedSince = System.currentTimeMillis()
                appliedMode = mode
            } else {
                connectedNodeId = null
                connectedNodeName = null
                connectedSince = 0L
                telemetryAvailable = false
                upSpeed = 0L
                downSpeed = 0L
                totalUp = 0L
                totalDown = 0L
                speedHistory.clear()
                repeat(30) { speedHistory.add(TrafficSample()) }
            }
            // A save during native startup may already be newer than the acknowledged snapshot.
            refreshReconnect()
        }
    }

    private fun refreshReconnect() {
        val baseline = startedConfig
        val node = selectedNode()
        val mode = data.settings.outboundMode
        val request = if (!connected || busy || modeBusy || baseline == null || node == null) null else {
            val target = data.tunnelConfig(node).forMode(mode)
            if (mode == appliedMode && target == baseline.forMode(mode)) null
            else Reconnect(session, mode, target)
        }
        if (pending.value != request && lastError == INVALID_UPDATE) lastError = null
        pending.value = request
    }

    /** Collected only by the live service. A revert, stop or newer session cancels even
     * a suspended preflight. Equal projections never reset the debounce timer. */
    internal suspend fun observeReconnects(
        debounceMillis: Long = 750L,
        preflight: suspend (Settings) -> Settings = { it },
        validate: suspend (AppData, Node) -> Boolean = { _, _ -> true },
        apply: () -> Unit,
    ) {
        pending.collectLatest { request ->
            if (request == null) return@collectLatest
            delay(if (request.config.nodeId != connectedNodeId) minOf(100L, debounceMillis) else debounceMillis)
            if (pending.value != request) return@collectLatest
            val available = preflight(data.settings)
            if (pending.value != request || session != request.session || !connected || busy || modeBusy) return@collectLatest
            if (available.needsAppSelection { true }) {
                needsAppSelection = true
                return@collectLatest
            }
            if (!needsRestartAfterPreflight(available)) return@collectLatest
            val node = selectedNode() ?: return@collectLatest
            val valid = validate(data.copy(settings = available), node)
            if (pending.value != request || session != request.session || !connected || busy || modeBusy) return@collectLatest
            if (!valid) {
                lastError = INVALID_UPDATE
                appendLog(INVALID_UPDATE, "error")
                return@collectLatest
            }
            apply()
        }
    }

    /** An unavailable address family or a removed package may leave the actual scope unchanged. */
    private fun needsRestartAfterPreflight(available: Settings): Boolean {
        val change = pending.value ?: return false
        val baseline = startedConfig ?: return false
        if (change.mode != appliedMode ||
            baseline.withNetwork(effectiveSettings).forMode(appliedMode) != change.config.withNetwork(available)
        ) return true
        // Acknowledge only the network inputs. Do not absorb deferred Rule-mode edits.
        startedConfig = baseline.withNetwork(data.settings)
        refreshReconnect()
        return false
    }

    fun recordTrafficSample(sample: TrafficSample, stillActive: () -> Boolean = { true }) {
        onMain {
            if (!connected || !stillActive()) return@onMain
            telemetryAvailable = true
            upSpeed = sample.upBytesPerSec
            downSpeed = sample.downBytesPerSec
            totalUp += sample.upBytesPerSec
            totalDown += sample.downBytesPerSec
            speedHistory.add(sample)
            if (speedHistory.size > 30) speedHistory.removeAt(0)
        }
    }

    fun pauseTelemetry(stillActive: () -> Boolean) {
        onMain {
            if (connected && stillActive()) {
                telemetryAvailable = false
                upSpeed = 0L
                downSpeed = 0L
                speedHistory.clear()
            }
        }
    }

    private fun canSave(): Boolean {
        saveError = when (startup?.state) {
            LibraryStartup.State.Loading -> "正在读取本机配置，请稍候"
            LibraryStartup.State.Failed -> "本机配置读取失败，已暂停写入以保护原数据"
            else -> return true
        }
        return false
    }

    private fun persist(next: AppData, prepared: ByteArray? = null): Boolean {
        if (!canSave()) return false
        if (data == next) return true
        try {
            store?.let { it.save(prepared ?: it.prepare(next)) }
        } catch (_: Exception) {
            saveError = "保存失败，原配置已保留。请检查设备存储空间"
            return false
        }
        if (data.nodes !== next.nodes && latencies.isNotEmpty()) {
            val nextById = next.nodes.associateBy { it.id }
            data.nodes.forEach { old ->
                val updated = nextById[old.id]
                if (old !== updated && !old.hasSameConnection(updated)) latencies.remove(old.id)
            }
        }
        data = next
        refreshReconnect()
        return true
    }

    fun selectNode(id: String): Boolean {
        if (busy || modeBusy || data.nodes.none { it.id == id }) return false
        return persist(data.copy(settings = data.settings.copy(selectedNodeId = id)))
    }

    fun toggleFavorite(id: String): Boolean {
        val updated = data.nodes.map { if (it.id == id) it.copy(favorite = !it.favorite) else it }
        return persist(data.copy(nodes = updated))
    }

    private fun switchLive(mode: String, acknowledge: (Boolean) -> Unit) {
        // Leaving the dashboard must not interrupt a live mode change.
        appScope.launch {
            acknowledge(withContext(Dispatchers.IO) { ClashApiClient.patchMode(mode) })
        }
    }

    internal fun setOutboundMode(
        mode: String,
        switch: (String, (Boolean) -> Unit) -> Unit = ::switchLive,
    ): Boolean {
        if (busy || modeBusy || mode !in listOf("rule", "direct", "global")) return false
        if (!persist(data.copy(settings = data.settings.copy(outboundMode = mode)))) return false
        if (!connected || mode == appliedMode) return true

        // The live API can only change mode. Rebuild once if the destination mode
        // needs rules or other settings the live core has never received.
        if (pending.value?.config != startedConfig?.forMode(mode)) return true

        val started = session
        modeBusy = true
        refreshReconnect()
        switch(mode) { ok ->
            if (session != started) return@switch
            if (ok) appliedMode = mode
            modeBusy = false
            refreshReconnect()
            appendLog(if (ok) "已切换出站模式" else "出站模式切换未获确认，将自动重连", if (ok) "info" else "warn")
        }
        return true
    }

    fun setDefaultAction(action: String): Boolean {
        return persist(data.copy(settings = data.settings.copy(defaultAction = action)))
    }

    fun setBypassLan(enabled: Boolean): Boolean {
        return persist(data.copy(settings = data.settings.copy(bypassLan = enabled)))
    }

    fun setAllowInsecureNodes(allowed: Boolean): Boolean {
        return persist(data.copy(settings = data.settings.copy(allowInsecureNodes = allowed)))
    }

    fun setIpv6Enabled(enabled: Boolean): Boolean {
        return persist(data.copy(settings = data.settings.copy(ipv6Enabled = enabled)))
    }

    fun setNodeDns(enabled: Boolean): Boolean =
        persist(data.copy(settings = data.settings.copy(nodeDns = enabled)))

    fun setThemeMode(mode: String): Boolean {
        val valid = mode.takeIf { it in setOf("system", "dark", "light") } ?: "system"
        return persist(data.copy(settings = data.settings.copy(themeMode = valid)))
    }

    fun setSortNodesByLatency(enabled: Boolean): Boolean {
        return persist(data.copy(settings = data.settings.copy(sortNodesByLatency = enabled)))
    }

    fun setHideUnavailableNodes(enabled: Boolean): Boolean {
        return persist(data.copy(settings = data.settings.copy(hideUnavailableNodes = enabled)))
    }

    var needsAppSelection by mutableStateOf(false)

    fun setPerAppConfig(mode: String, packages: List<String>): Boolean {
        val targets = packages.routablePackages().sorted()
        if (mode !in listOf("all", "bypass", "only") || (mode == "only" && targets.isEmpty())) return false
        val saved = persist(
            data.copy(settings = data.settings.copy(perAppMode = mode, perAppPackages = targets)),
        )
        if (saved) needsAppSelection = false
        return saved
    }

    fun addNode(node: Node): Boolean {
        val selected = if (connected || busy) data.settings.selectedNodeId ?: node.id else node.id
        return persist(data.copy(nodes = data.nodes + node, settings = data.settings.copy(selectedNodeId = selected)))
    }

    fun addNodes(nodes: List<Node>): Boolean {
        if (nodes.isEmpty()) return false
        val nextSelected = data.settings.selectedNodeId ?: nodes.first().id
        return persist(data.copy(nodes = data.nodes + nodes, settings = data.settings.copy(selectedNodeId = nextSelected)))
    }

    fun renameNode(id: String, newName: String): Boolean {
        val trimmed = newName.trim().take(120)
        if (trimmed.isEmpty()) return false
        val updated = data.nodes.map { if (it.id == id) it.copy(name = trimmed, originalName = it.originalName ?: it.name) else it }
        return persist(data.copy(nodes = updated))
    }

    fun removeNode(id: String): Boolean = persist(data.withoutNode(id))

    /** Bulk merges and Keystore work can be expensive. Commit only to the same library snapshot. */
    suspend fun saveImport(plan: ImportPlan): Boolean {
        if (!canSave()) return false
        val before = data
        val keepSelection = connected || busy
        val (next, prepared) = try {
            withContext(Dispatchers.IO) {
                val source = plan.subscription
                val merged = if (source != null) before.refreshSource(source, plan.nodes) else {
                    val selected = if (plan.nodes.size == 1 && !keepSelection) plan.nodes.first().id
                        else before.settings.selectedNodeId ?: plan.nodes.first().id
                    before.copy(nodes = before.nodes + plan.nodes, settings = before.settings.copy(selectedNodeId = selected))
                }
                merged to store?.prepare(merged)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            saveError = "无法保存本机配置，请稍后重试"
            return false
        }
        if (before !== data) {
            saveError = "本机配置已变更，请重新导入"
            return false
        }
        return persist(next, prepared = prepared)
    }

    fun applySubscription(subscription: Subscription, nodes: List<Node>): Boolean {
        if (nodes.isEmpty()) return false
        return persist(data.refreshSource(subscription, nodes))
    }

    fun renameSubscription(id: String, newName: String): Boolean {
        val trimmed = newName.trim().take(80)
        if (trimmed.isEmpty()) return false
        val updated = data.subscriptions.map { if (it.id == id) it.copy(name = trimmed) else it }
        return persist(data.copy(subscriptions = updated))
    }

    fun forgetSubscriptionCertificate(source: Subscription): Boolean {
        if (source.tlsFingerprint == null || data.subscriptions.none { it == source }) return false
        val updated = data.subscriptions.map { if (it == source) it.copy(tlsFingerprint = null) else it }
        return persist(data.copy(subscriptions = updated))
    }

    fun removeSubscription(id: String): Boolean {
        val remaining = data.nodes.filterNot { it.subscriptionId == id }
        val selected = data.settings.selectedNodeId?.takeIf { value -> remaining.any { it.id == value } }
            ?: remaining.firstOrNull()?.id
        return persist(
            data.copy(
                nodes = remaining,
                subscriptions = data.subscriptions.filterNot { it.id == id },
                settings = data.settings.copy(selectedNodeId = selected),
            )
        )
    }

    fun addWebsiteRule(domainInput: String, action: String): String? {
        val domain = try {
            DefaultWebsiteRules.normalizeDomain(domainInput)
        } catch (e: Exception) {
            return e.message ?: "域名无效"
        }
        if (data.websiteRules.any { it.domain.equals(domain, ignoreCase = true) }) {
            return "该域名规则已存在"
        }
        if (data.websiteRules.size >= 1000) return "最多支持 1000 条网站规则"
        val rule = WebsiteRule(
            id = "custom:${System.currentTimeMillis()}:$domain",
            domain = domain,
            action = action.takeIf { it in setOf("proxy", "direct", "reject") } ?: "direct",
            enabled = true,
        )
        return if (persist(data.copy(websiteRules = listOf(rule) + data.websiteRules))) null else saveError
    }

    fun updateWebsiteRule(id: String, action: String? = null, enabled: Boolean? = null): Boolean {
        val updated = data.websiteRules.map { rule ->
            if (rule.id != id) rule
            else rule.copy(
                action = action ?: rule.action,
                enabled = enabled ?: rule.enabled,
            )
        }
        return persist(data.copy(websiteRules = updated))
    }

    fun removeWebsiteRule(id: String): Boolean {
        return persist(data.copy(websiteRules = data.websiteRules.filterNot { it.id == id }))
    }

    fun restoreDomesticPresets(): Boolean {
        val restored = DefaultWebsiteRules.seedIfNeeded(data, force = true)
        return persist(restored)
    }

    fun selectedNode(): Node? = data.nodes.firstOrNull { it.id == data.settings.selectedNodeId } ?: data.nodes.firstOrNull()

    fun activeNode(): Node? =
        if (connected) data.nodes.firstOrNull { it.id == connectedNodeId }
        else selectedNode()
}
