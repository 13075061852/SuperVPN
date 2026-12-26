package app.supervpn.android

import app.supervpn.android.data.*
import app.supervpn.android.data.Runtime
import java.io.ByteArrayInputStream
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MobileWorkflowTest {
    private val sub = Subscription("weekday", "https://one.invalid/lines", "日常", 2, 1000L)
    private fun entry(id: String, port: Int, name: String = id): Node =
        LinkParser.parse("socks5://sample.invalid:$port").copy(id = id, name = name, subscriptionId = sub.id)

    @Test fun httpsReimportMatchesOnlyTheSameRequestTargetAndKeepsThePin() {
        val original = sub.copy(url = "https://one.invalid?line=Ab%2B", tlsFingerprint = "A".repeat(64))
        val data = AppData(subscriptions = listOf(original))
        val alias = "https://ONE.invalid:443/?line=Ab%2B#备注"
        val plan = data.planImport(alias, "", false) { SubscriptionFetchPayload("socks5://sample.invalid:1080", null) }
        assertEquals(original.id, plan.subscription?.id)
        assertEquals(original.tlsFingerprint, plan.subscription?.tlsFingerprint)
        for (other in listOf(":444/?line=Ab%2B", "/a?line=Ab%2B", "/?line=ab%2B", "/?line=Ab+")) {
            assertNull(data.findSubscription("https://one.invalid$other"))
        }
    }

    @Test fun refreshKeepsSelectedFavoriteAndAliasEvenWhenReordered() {
        val original = entry("a", 8001, "办公").copy(originalName = "A", favorite = true)
        val unrelated = entry("b", 8001, "其他").copy(subscriptionId = null)
        val data = AppData(
            nodes = listOf(unrelated, original, entry("c", 8002, "C")),
            settings = Settings(selectedNodeId = "a"), subscriptions = listOf(sub),
        )
        val restored = AppData.fromJson(data.toJson())
        val after = restored.refreshSource(sub, listOf(entry("d", 8002, "C"), entry("e", 8001, "A1")))
        assertEquals(listOf("b", "c", "a"), after.nodes.map { it.id })
        assertEquals("a", after.settings.selectedNodeId)
        assertEquals("办公", after.nodes.last().name)
        assertEquals("A1", after.nodes.last().originalName)
        assertTrue(after.nodes.last().favorite)
        assertFalse(after.nodes.first().favorite)
    }

    @Test fun identicalEndpointsWithSwappedLabelsMatchByConnection() {
        val a = entry("a", 8080, "A").copy(favorite = true)
        val b = entry("b", 8080, "B").copy(insecureRequested = true)
        val data = AppData(nodes = listOf(a, b), settings = Settings(selectedNodeId = "a"))
        val after = data.refreshSource(sub, listOf(b.copy(id = "b1", name = "A"), a.copy(id = "a1", name = "B")))
        assertEquals("a", after.nodes.last().id)
        assertTrue(after.nodes.last().favorite)
        assertFalse(after.nodes.first().favorite)
        assertEquals("a", after.settings.selectedNodeId)
        assertEquals(2, AppData().uniqueManualNodes(listOf(a, b, a)).size)
    }

    @Test fun removedSelectionFallsBackWithinSameSourceAndDoesNotCopyFavorites() {
        val data = AppData(
            nodes = listOf(entry("outside", 8002).copy(subscriptionId = null), entry("gone", 8003).copy(favorite = true)),
            settings = Settings(selectedNodeId = "gone"),
        )
        val after = data.refreshSource(sub, listOf(entry("fresh", 8004)))
        assertEquals("fresh", after.settings.selectedNodeId)
        assertFalse(after.nodes.last().favorite)
        assertEquals(1, after.subscriptions.single().count)
        assertThrows(IllegalArgumentException::class.java) { after.refreshSource(sub, emptyList()) }
    }

    @Test fun migrationCorrectsCountsAndRemovalKeepsCountsInSync() {
        val data = AppData(
            nodes = listOf(entry("a", 8001), entry("b", 8002)), subscriptions = listOf(sub.copy(count = 99)),
            settings = Settings(selectedNodeId = "a", allowInsecureNodes = true),
        )
        val persisted = JSONObject(data.toJson())
        persisted.getJSONArray("nodes").getJSONObject(0).remove("favorite")
        val restored = AppData.fromJson(persisted.toString())
        assertTrue(restored.settings.allowInsecureNodes)
        assertFalse(Settings().allowInsecureNodes)
        assertFalse(restored.nodes.first().favorite)
        assertEquals(2, restored.subscriptions.single().count)
        val reduced = restored.withoutNode("a")
        assertEquals(1, reduced.subscriptions.single().count)
        assertEquals("b", reduced.settings.selectedNodeId)
        assertEquals(0, reduced.withoutNode("b").subscriptions.single().count)
    }

    @Test fun localImportAcceptsBomAndBase64AndDeduplicatesWithoutFetching() {
        val text = "socks5://example.invalid:9000#A\nsocks5://example.invalid:9000#B\nbroken"
        val base64 = Base64.getEncoder().encodeToString(text.toByteArray())
        val input = readImportFile(ByteArrayInputStream(("\uFEFF" + base64).toByteArray()))
        val plan = AppData().planImport(input, "本地", fromFile = true) { error("意外联网") }
        assertEquals("本地", plan.nodes.single().name)
        assertEquals(2, plan.skipped)
        assertNull(plan.subscription)
        val saved = AppData(nodes = plan.nodes)
        assertThrows(IllegalArgumentException::class.java) { saved.planImport(text, "", false) }
        assertThrows(SubscriptionException::class.java) {
            AppData().planImport(sub.url, "", true) { error("意外联网") }
        }
    }

    @Test fun importsClashSocksAndHttpWithoutDowngradingUnsupportedTls() {
        val file = """
            proxies:
              - {name: demo-yaml, type: socks5, server: lab.invalid, port: 1080}
              - {name: web, type: http, server: web.invalid, port: 8080, tls: true, sni: service.invalid}
              - {name: extra, type: socks5, server: test.invalid, port: 1080, tls: true}
              - {name: malformed, type: http, server: test.invalid, port: 443, tls: unsupported}
        """.trimIndent()
        val plan = AppData().planImport(file, "", true) { error("意外联网") }
        assertEquals(2, plan.skipped)
        assertEquals(listOf("SOCKS5", "HTTPS"), plan.nodes.map { it.protocol })
        assertEquals("5", plan.nodes.first().outbound.getString("version"))
        assertEquals("service.invalid", plan.nodes.last().outbound.getJSONObject("tls").getString("server_name"))
    }

    @Test fun rejectsEmptyBinaryAndOversizeFiles() {
        for (bytes in listOf(ByteArray(0), byteArrayOf(0, 1, 0), ByteArray(MAX_IMPORT_BYTES + 1) { 32 })) {
            assertThrows(IllegalArgumentException::class.java) { readImportFile(ByteArrayInputStream(bytes)) }
        }
    }

    @Test fun importingSameSubscriptionUpdatesItsOldIdAndPreservesCustomName() {
        val data = AppData(subscriptions = listOf(sub))
        val plan = data.planImport(sub.url, "", false) { url ->
            assertEquals(sub.url, url)
            SubscriptionFetchPayload("socks5://test.invalid:8080", null, "建议名称")
        }
        val source = requireNotNull(plan.subscription)
        assertEquals(sub.id, source.id)
        assertEquals(sub.name, source.name)
        assertEquals(1, data.refreshSource(source, plan.nodes).subscriptions.size)
    }

    @Test fun logsHideLinksAndIdentifiers() {
        val text = safeMessage("错误 https://example.invalid/not-for-logs\npassword: dummy\n00000000-1111-2222-3333-444444444444")
        assertFalse(text.contains("not-for-logs"))
        assertFalse(text.contains("dummy"))
        assertFalse(text.contains("444444444444"))
        assertTrue(text.contains("错误"))
    }

    @Test fun speedTestRejectsShortReadsAndPortalResponses() {
        val ten = 10L * 1024 * 1024
        val target = 25L * 1024 * 1024
        assertEquals(1, SpeedTester.downloadEndpoints(target).size)
        assertEquals(2, SpeedTester.downloadEndpoints(ten).size)
        assertFalse(SpeedTester.completeDownload(ten, target, "application/octet-stream"))
        assertFalse(SpeedTester.completeDownload(ten, ten, "text/html; charset=utf-8"))
        assertTrue(SpeedTester.completeDownload(target, target, "application/octet-stream"))
    }

    @Test fun staleSamplesCannotReviveDisconnectedOrReplacedSessions() {
        val runtime = Runtime
        try {
            runtime.updateConnectionState(true, statusText = "已连接", nodeId = "unknown", mode = "rule")
            assertNull(runtime.activeNode())
            runtime.recordTrafficSample(TrafficSample(100, 200))
            runtime.recordTrafficSample(TrafficSample(200, 300)) { false }
            assertEquals(200L, runtime.downSpeed)
            runtime.pauseTelemetry { true }
            assertFalse(runtime.telemetryAvailable)
            assertEquals(0L, runtime.downSpeed)
            assertEquals(200L, runtime.totalDown)
            runtime.updateConnectionState(false, true, "正在连接")
            assertFalse(runtime.setOutboundMode("direct"))
            runtime.updateConnectionState(false, statusText = "未连接", error = "测试错误")
            runtime.recordTrafficSample(TrafficSample(100, 200))
            assertEquals(0L, runtime.totalDown)
            assertEquals("测试错误", runtime.lastError)
        } finally {
            runtime.updateConnectionState(false, statusText = "未连接")
        }
    }

    @Test fun refreshSchedulesReconnectOnlyWhenActiveOutboundActuallyChanges() = runBlocking {
        val runtime = Runtime
        try {
            val node = entry("test-active", 8090)
            assertTrue(runtime.saveImport(ImportPlan(sub, listOf(node), 0)))
            runtime.updateConnectionState(true, statusText = "已连接", nodeId = node.id)
            assertTrue(runtime.toggleFavorite(node.id))
            assertFalse(runtime.reconnectRequired)
            assertTrue(runtime.saveImport(ImportPlan(sub, listOf(node.copy(id = "rotated", insecureRequested = true)), 0)))
            assertFalse(runtime.reconnectRequired) // SOCKS without TLS ignores this preference.
            val rotated = node.copy(id = "updated", outbound = JSONObject(node.outbound.toString()).put("username", "sample"))
            assertTrue(runtime.saveImport(ImportPlan(sub, listOf(rotated), 0)))
            assertTrue(runtime.reconnectRequired)
            assertEquals(node.id, runtime.connectedNodeId)
            assertTrue(runtime.activeNode()!!.favorite)
        } finally {
            runtime.updateConnectionState(false, statusText = "未连接")
            runtime.removeSubscription(sub.id)
        }
    }
}
