package app.supervpn.android.data

import org.json.JSONArray
import org.json.JSONObject

data class Node(
    val id: String,
    val name: String,
    val protocol: String,
    val host: String,
    val port: Int,
    val outbound: JSONObject,
    val subscriptionId: String? = null,
    val insecureRequested: Boolean = false,
    val rawLink: String? = null,
    val favorite: Boolean = false,
    val originalName: String? = null,
) {
    // Node snapshots are immutable. ConfigBuilder always edits a detached copy.
    internal val encodedOutbound: String by lazy { outbound.toString() }
}

data class SubscriptionUsage(
    val upload: Long? = null,
    val download: Long? = null,
    val total: Long? = null,
    val expire: Long? = null,
    val remainingText: String? = null,
    val expiryText: String? = null,
    val resetText: String? = null,
    val cachedTraffic: Boolean = false,
    val cachedExpiry: Boolean = false,
    val cachedReset: Boolean = false,
) {
    val used: Long? get() = if (upload != null && download != null && Long.MAX_VALUE - upload >= download) upload + download else null
    val hasQuota: Boolean get() = used != null && total != null && total > 0
    val hasTraffic: Boolean get() = upload != null || download != null || (total ?: 0) > 0 || remainingText != null
    val hasExpiry: Boolean get() = expire != null || expiryText != null
    val remaining: Long? get() {
        val limit = total?.takeIf { it > 0L } ?: return null
        return used?.let { (limit - it).coerceAtLeast(0L) }
    }
    val percent: Float get() {
        val limit = total?.takeIf { it > 0L } ?: return 0f
        val consumed = used ?: return 0f
        return (consumed.toDouble() / limit * 100.0).toFloat().coerceIn(0f, 100f)
    }

    fun toJson(): JSONObject = JSONObject().apply {
        upload?.let { put("upload", it) }
        download?.let { put("download", it) }
        total?.let { put("total", it) }
        expire?.let { put("expire", it) }
        remainingText?.let { put("remainingText", it) }
        expiryText?.let { put("expiryText", it) }
        resetText?.let { put("resetText", it) }
        if (cachedTraffic) put("cachedTraffic", true)
        if (cachedExpiry) put("cachedExpiry", true)
        if (cachedReset) put("cachedReset", true)
    }

    companion object {
        fun fromJson(obj: JSONObject?): SubscriptionUsage? {
            if (obj == null) return null
            fun number(key: String) = obj.optLong(key, -1L).takeIf { it >= 0L }
            fun text(key: String) = obj.optString(key).takeIf { it.isNotBlank() && it.length <= 64 }
            return SubscriptionUsage(
                upload = number("upload"), download = number("download"), total = number("total"),
                expire = normalizeExpiry(number("expire")),
                remainingText = text("remainingText"), expiryText = text("expiryText"), resetText = text("resetText"),
                cachedTraffic = obj.optBoolean("cachedTraffic"), cachedExpiry = obj.optBoolean("cachedExpiry"),
                cachedReset = obj.optBoolean("cachedReset"),
            ).takeIf { it.hasTraffic || it.hasExpiry || it.resetText != null }
        }
    }
}

data class Subscription(
    val id: String,
    val url: String,
    val name: String,
    val count: Int,
    val updatedAt: Long,
    val usage: SubscriptionUsage? = null,
    val tlsFingerprint: String? = null,
)

data class WebsiteRule(
    val id: String,
    val domain: String,
    val action: String, // "proxy" | "direct" | "reject"
    val enabled: Boolean = true,
)

data class Settings(
    val selectedNodeId: String? = null,
    val outboundMode: String = "rule",
    val defaultAction: String = "proxy",
    val bypassLan: Boolean = true,
    val allowInsecureNodes: Boolean = false,
    val ipv6Enabled: Boolean = true,
    val nodeDns: Boolean = true,
    val perAppMode: String = "all", // "all" | "bypass" | "only"
    val perAppPackages: List<String> = emptyList(),
    val domesticRulesVersion: Int = 0,
    val themeMode: String = "system", // "system" | "dark" | "light"
    val sortNodesByLatency: Boolean = true,
    val hideUnavailableNodes: Boolean = true,
)

data class AppData(
    val nodes: List<Node> = emptyList(),
    val subscriptions: List<Subscription> = emptyList(),
    val websiteRules: List<WebsiteRule> = emptyList(),
    val settings: Settings = Settings(),
) {
    fun toJson(): String {
        val root = JSONObject()
        root.put("version", 2)
        val nativeRows = NativeState.encode(nodes)
        if (nativeRows == null) root.put("nodes", JSONArray().apply {
            nodes.forEach { node ->
                put(JSONObject().apply {
                    put("id", node.id)
                    put("name", node.name)
                    put("protocol", node.protocol)
                    put("host", node.host)
                    put("port", node.port)
                    put("outbound", node.outbound)
                    node.subscriptionId?.let { put("subscriptionId", it) }
                    put("insecureRequested", node.insecureRequested)
                    put("favorite", node.favorite)
                    node.originalName?.let { put("originalName", it) }
                    node.rawLink?.let { put("rawLink", it) }
                })
            }
        })
        root.put("subscriptions", JSONArray().apply {
            subscriptions.forEach { sub ->
                put(JSONObject().apply {
                    put("id", sub.id)
                    put("url", sub.url)
                    put("name", sub.name)
                    put("count", sub.count)
                    put("updatedAt", sub.updatedAt)
                    sub.usage?.let { put("usage", it.toJson()) }
                    sub.tlsFingerprint?.let { put("tlsFingerprint", it) }
                })
            }
        })
        root.put("websiteRules", JSONArray().apply {
            websiteRules.forEach { rule ->
                put(JSONObject().apply {
                    put("id", rule.id)
                    put("domain", rule.domain)
                    put("action", rule.action)
                    put("enabled", rule.enabled)
                })
            }
        })
        root.put("settings", JSONObject().apply {
            settings.selectedNodeId?.let { put("selectedNodeId", it) }
            put("outboundMode", settings.outboundMode)
            put("defaultAction", settings.defaultAction)
            put("bypassLan", settings.bypassLan)
            put("honorImportedInsecure", settings.allowInsecureNodes)
            put("dualStackTun", settings.ipv6Enabled)
            put("nodeDns", settings.nodeDns)
            put("perAppMode", settings.perAppMode)
            put("perAppPackages", JSONArray().apply {
                settings.perAppPackages.forEach { put(it) }
            })
            put("domesticRulesVersion", settings.domesticRulesVersion)
            put("themeMode", settings.themeMode)
            put("sortNodesByLatency", settings.sortNodesByLatency)
            put("hideUnavailableNodes", settings.hideUnavailableNodes)
        })
        if (nativeRows == null) return root.toString()
        val metadata = root.toString()
        return buildString(metadata.length + nativeRows.length + 9) {
            append(metadata, 0, metadata.length - 1)
            append(",\"nodes\":").append(nativeRows).append('}')
        }
    }

    companion object {
        private fun readNodes(root: JSONObject): List<Node> {
            val nodes = mutableListOf<Node>()
            root.optJSONArray("nodes")?.let { array ->
                for (i in 0 until array.length()) {
                    val item = array.getJSONObject(i)
                    nodes += Node(
                        id = item.getString("id"),
                        name = item.getString("name"),
                        protocol = item.getString("protocol"),
                        host = item.getString("host"),
                        port = item.getInt("port"),
                        outbound = item.getJSONObject("outbound"),
                        subscriptionId = item.optString("subscriptionId").takeIf { it.isNotEmpty() },
                        insecureRequested = item.optBoolean("insecureRequested", false),
                        favorite = item.optBoolean("favorite", false),
                        originalName = item.optString("originalName").takeIf { it.isNotBlank() },
                        rawLink = item.optString("rawLink").takeIf { it.isNotEmpty() },
                    )
                }
            }
            return nodes
        }

        fun fromJson(text: String): AppData {
            val decoded = NativeState.decode(text)
            val root = decoded?.first ?: JSONObject(text)
            val nodes = decoded?.second ?: readNodes(root)
            val subscriptions = mutableListOf<Subscription>()
            root.optJSONArray("subscriptions")?.let { array ->
                for (i in 0 until array.length()) {
                    val item = array.getJSONObject(i)
                    subscriptions += Subscription(
                        id = item.getString("id"),
                        url = item.getString("url"),
                        name = item.getString("name"),
                        count = item.optInt("count", 0),
                        updatedAt = item.optLong("updatedAt", 0L),
                        usage = SubscriptionUsage.fromJson(item.optJSONObject("usage")),
                        tlsFingerprint = item.optString("tlsFingerprint").takeIf { it.isNotBlank() },
                    )
                }
            }
            val websiteRules = mutableListOf<WebsiteRule>()
            root.optJSONArray("websiteRules")?.let { array ->
                for (i in 0 until array.length()) {
                    val item = array.getJSONObject(i)
                    val domain = item.optString("domain").trim().lowercase()
                    val action = item.optString("action", "direct")
                    if (domain.isNotEmpty() && action in setOf("proxy", "direct", "reject")) {
                        websiteRules += WebsiteRule(
                            id = item.optString("id").ifEmpty { "rule-$i" },
                            domain = domain,
                            action = action,
                            enabled = item.optBoolean("enabled", true),
                        )
                    }
                }
            }
            val settingsJson = root.optJSONObject("settings") ?: JSONObject()
            val perAppPackages = mutableListOf<String>()
            settingsJson.optJSONArray("perAppPackages")?.let { array ->
                for (i in 0 until array.length()) {
                    val pkg = array.optString(i).trim()
                    if (pkg.isNotEmpty()) perAppPackages += pkg
                }
            }
            val perAppMode = settingsJson.optString("perAppMode", "all").takeIf {
                it in setOf("all", "bypass", "only")
            } ?: "all"
            val settings = Settings(
                selectedNodeId = settingsJson.optString("selectedNodeId").takeIf { it.isNotEmpty() },
                outboundMode = settingsJson.optString("outboundMode", "rule").takeIf {
                    it in setOf("rule", "global", "direct")
                } ?: "rule",
                defaultAction = settingsJson.optString("defaultAction", "proxy").takeIf {
                    it in setOf("proxy", "direct")
                } ?: "proxy",
                bypassLan = settingsJson.optBoolean("bypassLan", true),
                allowInsecureNodes = if (settingsJson.has("honorImportedInsecure")) {
                    settingsJson.optBoolean("honorImportedInsecure", true)
                } else {
                    true
                },
                ipv6Enabled = if (settingsJson.has("dualStackTun")) {
                    settingsJson.optBoolean("dualStackTun", true)
                } else {
                    true
                },
                perAppMode = perAppMode,
                nodeDns = settingsJson.optBoolean("nodeDns", true),
                perAppPackages = perAppPackages.distinct(),
                domesticRulesVersion = settingsJson.optInt("domesticRulesVersion", 0),
                themeMode = settingsJson.optString("themeMode", "system").takeIf {
                    it in setOf("system", "dark", "light")
                } ?: "system",
                sortNodesByLatency = settingsJson.optBoolean("sortNodesByLatency", true),
                hideUnavailableNodes = settingsJson.optBoolean("hideUnavailableNodes", true),
            )
            return AppData(nodes, subscriptions, websiteRules, settings).restoreSubscriptionMetadata()
        }
    }
}
