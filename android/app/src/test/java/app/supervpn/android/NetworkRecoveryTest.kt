package app.supervpn.android

import app.supervpn.android.data.AppData
import app.supervpn.android.data.ConfigBuilder
import app.supervpn.android.data.Node
import app.supervpn.android.data.Settings
import app.supervpn.android.data.appScope
import app.supervpn.android.data.forUnderlay
import app.supervpn.android.data.safeMessage
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkRecoveryTest {
    private val node = Node("n", "Test", "VLESS", "test.invalid", 443, JSONObject().put("type", "vless"))
    private fun config(settings: Settings) = JSONObject(ConfigBuilder.build(AppData(settings = settings), node))
    private fun JSONArray.items() = (0 until length()).map { getJSONObject(it) }

    @Test fun oldSettingsUseNodeResolutionAndKeepAppScope() {
        val old = AppData.fromJson("""{"settings":{"dualStackTun":true,"perAppMode":"only","perAppPackages":["test.app"]}}""")
        assertTrue(old.settings.nodeDns)
        assertEquals("仅 1 个应用", old.settings.appScope())
        val dns = config(old.settings).getJSONObject("dns")
        val mapping = dns.getJSONArray("servers").items().single { it.getString("tag") == "node-dns" }
        assertEquals("fakeip", mapping.getString("type"))
        assertEquals("198.18.0.0/15", mapping.getString("inet4_range"))
        val rules = dns.getJSONArray("rules").items()
        for (mode in listOf("Rule", "Global")) {
            val address = rules.single { it.optString("clash_mode") == mode && it.optString("server") == "node-dns" }
            assertEquals("""["A","AAAA"]""", address.getJSONArray("query_type").toString())
            assertEquals(5, address.getInt("rewrite_ttl"))
            val hints = rules.single { it.optString("clash_mode") == mode && it.optString("action") == "predefined" }
            assertEquals("""["HTTPS","SVCB"]""", hints.getJSONArray("query_type").toString())
            assertEquals("NOERROR", hints.getString("rcode"))
        }
        assertEquals("bootstrap", rules.single { it.optString("clash_mode") == "Direct" }.getString("server"))
    }

    @Test fun disablingNodeResolutionRestoresProxiedDoh() {
        val stored = AppData(settings = Settings(nodeDns = false)).toJson()
        val settings = AppData.fromJson(stored).settings
        assertFalse(settings.nodeDns)
        val dns = config(settings).getJSONObject("dns")
        assertFalse(dns.toString().contains("node-dns"))
        assertFalse(dns.toString().contains("predefined"))
        assertEquals("remote", dns.getString("final"))
        val remote = dns.getJSONArray("servers").items().single { it.getString("tag") == "remote" }
        assertEquals("https", remote.getString("type"))
        assertEquals("proxy", remote.getString("detour"))
    }

    @Test fun vpnDnsIsInterceptedBeforeLanBypassAndAllModesAreRegistered() {
        val route = config(Settings()).getJSONObject("route")
        val rules = route.getJSONArray("rules").items()
        assertEquals("hijack-dns", rules.first().getString("action"))
        assertEquals("tun-in", rules.first().getString("inbound"))
        assertEquals(53, rules.first().getInt("port"))
        assertTrue(rules.indexOfFirst { it.optBoolean("ip_is_private") } > 0)
        assertEquals(setOf("Direct", "Global", "Rule"), rules.filter { it.has("clash_mode") }.map { it.getString("clash_mode") }.toSet())
        assertEquals("bootstrap", route.getString("default_domain_resolver"))
    }

    @Test fun missingIpv6RouteChangesOnlyCurrentSession() {
        val saved = Settings(ipv6Enabled = true)
        val v4 = config(saved.forUnderlay(false))
        assertEquals("ipv4_only", v4.getJSONObject("dns").getString("strategy"))
        assertEquals(1, v4.getJSONArray("inbounds").getJSONObject(0).getJSONArray("address").length())
        assertTrue(saved.forUnderlay(true).ipv6Enabled)
        assertFalse(Settings(ipv6Enabled = false).forUnderlay(true).ipv6Enabled)
    }

    @Test fun nativeColorsAreRemovedBeforeRedactionWithoutChangingIpv6OrOutboundTags() {
        val detail = "[0000] [2093656637 2ms] outbound/direct[direct]: dial [2402:4e00::13]:80"
        val raw = "[31mERROR[0m[0000] [\u001B[38;5;77m2093656637\u001B[0m 2ms] outbound/direct[direct]: dial [2402:4e00::13]:80"
        assertEquals("ERROR$detail", safeMessage(raw))
        assertEquals("WARN [凭据已隐藏]", safeMessage("\u009B33mWARN\u009B0m to[31mken=hidden"))
    }
}
