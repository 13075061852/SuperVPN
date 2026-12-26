package app.supervpn.android.data

import org.json.JSONArray
import org.json.JSONObject

/** Builds the sing-box configuration consumed by libbox (gVisor TUN + local mixed inbound). */
object ConfigBuilder {
    const val LOCAL_MIXED_PORT = 17890
    const val CLASH_API_PORT = 19090

    /** Resolve DNS from applications separately from lookups made by the core itself.
     * FakeIP is an in-memory mapping. The actual proxy receives the original domain,
     * just as it does when an HTTP client connects to the local mixed inbound. */
    private fun dnsConfig(settings: Settings, websites: List<WebsiteRule>): JSONObject {
        val servers = JSONArray()
            .put(JSONObject().put("type", "udp").put("tag", "bootstrap").put("server", "223.5.5.5"))
            .put(JSONObject().put("type", "https").put("tag", "remote").put("server", "1.1.1.1")
                .put("path", "/dns-query").put("detour", "proxy"))
        if (settings.nodeDns) {
            servers.put(JSONObject().put("type", "fakeip").put("tag", "node-dns")
                .put("inet4_range", "198.18.0.0/15").put("inet6_range", "fc00::/18"))
        }
        val rules = JSONArray()
        fun add(mode: String, action: String, domains: List<String>? = null) {
            fun match() = JSONObject().put("clash_mode", mode).apply {
                if (domains != null) put("domain_suffix", JSONArray(domains))
            }
            when (action) {
                "direct" -> rules.put(match().put("server", "bootstrap"))
                "reject" -> rules.put(match().put("action", "reject"))
                else -> {
                    if (settings.nodeDns) {
                        rules.put(match().put("query_type", JSONArray().put("A").put("AAAA"))
                            .put("server", "node-dns").put("rewrite_ttl", 5))
                        // A browser can use real address hints from HTTPS/SVCB instead of the
                        // mapping, or wait on a broken DoH server before trying the address.
                        rules.put(match().put("query_type", JSONArray().put("HTTPS").put("SVCB"))
                            .put("action", "predefined").put("rcode", "NOERROR"))
                    }
                    // A more specific proxy rule must not fall through to a direct parent.
                    if (domains != null) rules.put(match().put("server", "remote"))
                }
            }
        }
        add("Direct", "direct")
        add("Global", "proxy")
        // Match the exact same longest-suffix precedence as the traffic rules.
        var start = 0
        while (start < websites.size) {
            val action = websites[start].action
            var end = start + 1
            while (end < websites.size && websites[end].action == action) end++
            add("Rule", action, websites.subList(start, end).map { it.domain.trim().lowercase().removeSuffix(".") })
            start = end
        }
        add("Rule", settings.defaultAction)
        return JSONObject().put("servers", servers).put("rules", rules)
            .put("final", "remote")
            .put("strategy", if (settings.ipv6Enabled) "prefer_ipv4" else "ipv4_only")
    }

    internal fun proxyOutbound(node: Node, settings: Settings): JSONObject {
        val outbound = JSONObject(node.outbound.toString())
        outbound.put("tag", "proxy")
        outbound.optJSONObject("tls")?.let { tls ->
            if (node.insecureRequested && settings.allowInsecureNodes) tls.put("insecure", true)
            else tls.remove("insecure")
        }
        return outbound
    }

    fun build(data: AppData, node: Node): String {
        val settings = data.settings
        val outbound = proxyOutbound(node, settings)
        val rules = JSONArray()
        // The Android resolver must never hit the LAN bypass for the TUN's own DNS address.
        rules.put(JSONObject().put("inbound", "tun-in").put("port", 53).put("action", "hijack-dns"))
        rules.put(JSONObject().put("action", "sniff"))
        rules.put(JSONObject().put("protocol", "dns").put("action", "hijack-dns"))
        if (settings.bypassLan) {
            rules.put(JSONObject().put("ip_is_private", true).put("action", "route").put("outbound", "direct"))
        }
        rules.put(JSONObject().put("clash_mode", "Direct").put("action", "route").put("outbound", "direct"))
        rules.put(JSONObject().put("clash_mode", "Global").put("action", "route").put("outbound", "proxy"))

        // Website routing rules apply in Rule mode; longer/more-specific domains come first
        val enabledWebsiteRules = data.websiteRules
            .filter { it.enabled && it.domain.isNotBlank() }
            .sortedWith(compareByDescending<WebsiteRule> { it.domain.length }.thenBy { it.domain.lowercase() })

        for (rule in enabledWebsiteRules) {
            val domain = rule.domain.trim().lowercase().removeSuffix(".")
            val entry = JSONObject().put("domain_suffix", JSONArray().put(domain))
            when (rule.action) {
                "reject" -> entry.put("action", "reject")
                "direct" -> entry.put("action", "route").put("outbound", "direct")
                else -> entry.put("action", "route").put("outbound", "proxy")
            }
            rules.put(entry)
        }

        val clashMode = when (settings.outboundMode) {
            "global" -> "Global"
            "direct" -> "Direct"
            else -> "Rule"
        }

        rules.put(JSONObject().put("clash_mode", "Rule").put("action", "route")
            .put("outbound", if (settings.defaultAction == "direct") "direct" else "proxy"))

        val tunAddress = JSONArray().put("172.19.0.1/30")
        if (settings.ipv6Enabled) {
            tunAddress.put("fdfe:dcba:9876::1/126")
        }

        val root = JSONObject()
        root.put("log", JSONObject().put("level", "info").put("timestamp", true))
        root.put("dns", dnsConfig(settings, enabledWebsiteRules))
        root.put(
            "inbounds",
            JSONArray()
                .put(
                    JSONObject()
                        .put("type", "tun")
                        .put("tag", "tun-in")
                        .put("address", tunAddress)
                        .put("mtu", 1500)
                        .put("auto_route", true)
                        .put("strict_route", true)
                        .put("stack", "gvisor")
                )
                .put(
                    JSONObject()
                        .put("type", "mixed")
                        .put("tag", "mixed-in")
                        .put("listen", "127.0.0.1")
                        .put("listen_port", LOCAL_MIXED_PORT)
                )
        )
        root.put(
            "outbounds",
            JSONArray()
                .put(outbound)
                .put(JSONObject().put("type", "direct").put("tag", "direct"))
                .put(JSONObject().put("type", "block").put("tag", "block"))
        )
        root.put(
            "route",
            JSONObject()
                .put("rules", rules)
                .put("final", if (settings.defaultAction == "direct") "direct" else "proxy")
                .put("auto_detect_interface", true)
                .put("default_domain_resolver", "bootstrap")
        )
        root.put(
            "experimental",
            JSONObject().put(
                "clash_api",
                JSONObject().put("external_controller", "127.0.0.1:$CLASH_API_PORT").put("default_mode", clashMode)
            )
        )
        return root.toString()
    }
}
