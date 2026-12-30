package app.supervpn.android

import app.supervpn.android.data.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NativeStateTest {
    private fun library(): AppData {
        val sample = listOf(
            "vless://11111111-2222-3333-4444-555555555555@test.invalid:443?security=reality&type=ws&path=%2Fws&pbk=demo&sid=abc&sni=test.invalid",
            "trojan://sample@test.invalid:443?type=grpc&serviceName=test&allowInsecure=1",
            "hy2://sample@test.invalid:443?obfs=salamander&obfs-password=test",
            "socks5://test.invalid:1080", "https://test.invalid:8443",
            "ss://YWVzLTEyOC1nY206c2VjcmV0@test.invalid:8388", "anytls://sample@test.invalid:443",
        )
        val nodes = List(126) { index ->
            LinkParser.parse(sample[index % sample.size]).copy(
                id = "node-$index", name = "测试\u0000𠮷\"\\\n$index",
                subscriptionId = "source", favorite = index % 2 == 0,
                originalName = if (index == 0) "旧名" else null,
            )
        }
        return AppData(
            nodes, listOf(Subscription("source", "https://example.invalid/list", "示例", nodes.size, 12,
                SubscriptionUsage(total = 5_000_000_000L, upload = 0, download = 100), "pin")),
            listOf(WebsiteRule("1", "example.net", "direct")),
            Settings(selectedNodeId = nodes[2].id, perAppMode = "only", perAppPackages = listOf("org.example.app")),
        )
    }

    @Test fun oldAndNewSnapshotsKeepAllProtocolOptions() {
        val data = library()
        // Construct the previous format using the small-library writer.
        val legacy = JSONObject(data.copy(nodes = emptyList()).toJson()).put("nodes", JSONArray().apply {
            for (node in data.nodes) {
                put(JSONObject(data.copy(nodes = listOf(node)).toJson()).getJSONArray("nodes").getJSONObject(0))
            }
        }).toString()
        if (java.lang.Boolean.getBoolean("supervpn.requireNative") || NativeState.available) {
            assertTrue("host JNI library did not load", NativeState.available)
            assertNotNull(NativeState.encode(data.nodes))
            assertNotNull(NativeState.decode(legacy))
            assertNotNull(NativeState.decode(data.toJson()))
        }
        val current = AppData.fromJson(legacy)
        val encoded = current.toJson()
        assertTrue(JSONObject(legacy).similar(JSONObject(encoded)))
        val again = AppData.fromJson(encoded)
        assertEquals(data.subscriptions, again.subscriptions)
        assertEquals(data.websiteRules, again.websiteRules)
        assertEquals(data.settings, again.settings)
        assertEquals(data.nodes.size, again.nodes.size)
        for ((index, before) in data.nodes.withIndex()) {
            val after = again.nodes[index]
            assertTrue(before.hasSameConnection(after))
            assertEquals(before.rawLink, after.rawLink)
            assertEquals(before.originalName, after.originalName)
            assertEquals(before.favorite, after.favorite)
            assertTrue(JSONObject(ConfigBuilder.build(data, before)).similar(JSONObject(ConfigBuilder.build(again, after))))
        }
    }

    @Test fun unsupportedVersionsAndInvalidDataDoNotSilentlyClearNodes() {
        val json = JSONObject(library().toJson()).put("version", 1)
        assertNull(NativeState.decode(json.toString()))
        assertEquals(126, AppData.fromJson(json.toString()).nodes.size)
        json.put("version", 2).getJSONArray("nodes").getJSONObject(10).put("outbound", false)
        assertNull(NativeState.decode(json.toString()))
        assertTrue(runCatching { AppData.fromJson(json.toString()) }.isFailure)
    }

    @Test fun generatingConfigsNeverChangesCachedCredentialsOrTlsPolicy() {
        val data = library()
        val node = data.nodes[1].copy(insecureRequested = true)
        val original = node.outbound.toString()
        assertEquals(original, node.encodedOutbound)
        for (allow in listOf(false, true, false)) {
            val copy = ConfigBuilder.proxyOutbound(node, data.settings.copy(allowInsecureNodes = allow))
            assertEquals(allow, copy.getJSONObject("tls").optBoolean("insecure"))
            copy.put("password", "changed-in-copy")
            assertEquals(original, node.outbound.toString())
            assertEquals(original, node.encodedOutbound)
        }
        val rotated = node.copy(outbound = JSONObject(original).put("password", "rotated"))
        assertFalse(node.hasSameConnection(rotated))
    }
}
