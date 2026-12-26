package app.supervpn.android.data

/** Keep just the inputs the running tunnel can use. Labels, versions, UI preferences,
 * disabled rules and the remembered package list for "all" do not affect traffic. */
internal data class TunnelConfig(
    val nodeId: String,
    private val proxy: String,
    private val ipv6: Boolean,
    private val appMode: String,
    private val packages: Set<String>,
    private val bypassLan: Boolean,
    private val nodeDns: Boolean,
    private val fallback: String,
    private val rules: Map<String, String>,
) {
    // Compare both sides in the target mode. Edits made in Global/Direct must still
    // be noticed before a live switch back to Rule.
    fun forMode(mode: String): TunnelConfig = when (mode) {
        "direct" -> copy(proxy = "", bypassLan = false, nodeDns = false, fallback = "", rules = emptyMap())
        "global" -> copy(fallback = "", rules = emptyMap())
        else -> this
    }

    fun withNetwork(settings: Settings): TunnelConfig {
        val targets = if (settings.perAppMode == "all") emptySet() else settings.perAppPackages.routablePackages().toSet()
        val scope = if (settings.perAppMode == "bypass" && targets.isEmpty()) "all" else settings.perAppMode
        return copy(ipv6 = settings.ipv6Enabled, appMode = scope, packages = targets)
    }

    override fun toString() = "TunnelConfig(redacted)"
}

internal fun AppData.tunnelConfig(node: Node): TunnelConfig = TunnelConfig(
    nodeId = node.id,
    proxy = ConfigBuilder.proxyOutbound(node, settings).toString(),
    ipv6 = settings.ipv6Enabled,
    appMode = "all",
    packages = emptySet(),
    bypassLan = settings.bypassLan,
    nodeDns = settings.nodeDns,
    fallback = settings.defaultAction,
    rules = buildMap {
        for (rule in websiteRules) {
            if (rule.enabled && rule.domain.isNotBlank()) put(rule.domain.trim().lowercase().removeSuffix("."), rule.action)
        }
    },
).withNetwork(settings)
