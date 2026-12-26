package app.supervpn.android

import app.supervpn.android.data.AppData
import app.supervpn.android.data.LinkParser
import app.supervpn.android.data.Runtime
import app.supervpn.android.data.Settings
import app.supervpn.android.data.forUnderlay
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class AutoReconnectTest {
    private val first = LinkParser.parse("socks5://first.invalid:8080").copy(id = "one")
    private val second = LinkParser.parse("socks5://second.invalid:8080").copy(id = "two")

    private fun acknowledge(snapshot: AppData = Runtime.data, applied: Settings = snapshot.settings) {
        Runtime.updateConnectionState(true, statusText = "已连接", nodeId = snapshot.settings.selectedNodeId,
            mode = snapshot.settings.outboundMode, appliedSettings = applied, startedWith = snapshot)
    }

    private fun connected(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        val original = Runtime.data
        try {
            Runtime.addNodes(listOf(first, second))
            Runtime.selectNode(first.id)
            Runtime.setOutboundMode("rule")
            Runtime.setPerAppConfig("all", emptyList())
            acknowledge()
            withTimeout(3000, block)
        } finally {
            Runtime.updateConnectionState(false, statusText = "未连接")
            Runtime.removeNode(first.id)
            Runtime.removeNode(second.id)
            Runtime.data.websiteRules.filterNot { it in original.websiteRules }.forEach { Runtime.removeWebsiteRule(it.id) }
            with(original.settings) {
                Runtime.setOutboundMode(outboundMode)
                Runtime.setDefaultAction(defaultAction)
                Runtime.setPerAppConfig(perAppMode, perAppPackages)
                Runtime.setNodeDns(nodeDns)
                Runtime.setIpv6Enabled(ipv6Enabled)
                Runtime.setBypassLan(bypassLan)
                Runtime.setThemeMode(themeMode)
                Runtime.setAllowInsecureNodes(allowInsecureNodes)
                Runtime.setSortNodesByLatency(sortNodesByLatency)
                Runtime.setHideUnavailableNodes(hideUnavailableNodes)
                selectedNodeId?.let { Runtime.selectNode(it) }
            }
        }
    }

    @Test fun cosmeticAndInactiveChangesDoNotInterruptTraffic() = connected {
        Runtime.toggleFavorite(first.id)
        Runtime.renameNode(first.id, "工作")
        Runtime.removeNode(second.id)
        Runtime.setThemeMode("dark")
        Runtime.setSortNodesByLatency(false)
        Runtime.setHideUnavailableNodes(false)
        Runtime.setAllowInsecureNodes(true) // current node has no TLS
        Runtime.setPerAppConfig("all", listOf("example.unused"))
        Runtime.setPerAppConfig("bypass", emptyList())
        assertFalse(Runtime.reconnectRequired)
        Runtime.setPerAppConfig("only", listOf("example.a", "example.b"))
        assertTrue(Runtime.reconnectRequired)
        acknowledge()
        Runtime.setPerAppConfig("only", listOf("example.b", "example.a", "example.a"))
        assertFalse(Runtime.reconnectRequired)
    }

    @Test fun rapidSavesApplyLatestOnceAndRevertCancels() = connected {
        var count = 0
        val ready = CompletableDeferred<Unit>()
        val watcher = launch {
            Runtime.observeReconnects(35) {
                count++
                assertFalse(Runtime.data.settings.nodeDns)
                assertFalse(Runtime.data.settings.bypassLan)
                acknowledge()
                ready.complete(Unit)
            }
        }
        Runtime.setNodeDns(false)
        yield()
        Runtime.setBypassLan(false)
        Runtime.toggleFavorite(first.id)
        ready.await()
        Runtime.setNodeDns(true)
        yield()
        Runtime.setNodeDns(false)
        delay(80)
        assertEquals(1, count)
        assertFalse(Runtime.reconnectRequired)
        watcher.cancelAndJoin()
    }

    @Test fun stopCancelsEvenAnInFlightPreflight() = connected {
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val watcher = launch {
            Runtime.observeReconnects(0, preflight = {
                entered.complete(Unit)
                resume.await()
                it
            }) { fail("stopped tunnel must not restart") }
        }
        Runtime.selectNode(second.id)
        entered.await()
        Runtime.updateConnectionState(false, true, "正在断开")
        resume.complete(Unit)
        Runtime.updateConnectionState(false, statusText = "未连接")
        Runtime.setNodeDns(false)
        delay(30)
        assertFalse(Runtime.reconnectRequired)
        watcher.cancelAndJoin()
    }

    @Test fun savesDuringStartupCompareWithActualSnapshotAndFailuresDoNotLoop() = connected {
        val snapshot = Runtime.data
        Runtime.updateConnectionState(false, true, "正在连接")
        Runtime.setNodeDns(!snapshot.settings.nodeDns)
        assertFalse(Runtime.reconnectRequired)
        acknowledge(snapshot)
        assertTrue(Runtime.reconnectRequired)
        Runtime.updateConnectionState(false, statusText = "未连接", error = "连接失败")
        assertFalse(Runtime.reconnectRequired)
        assertFalse(Runtime.connected)
    }

    @Test fun inactiveRulesWaitForRuleModeAndDisabledRulesAreIgnored() = connected {
        Runtime.setOutboundMode("global") { _, done -> done(true) }
        assertNull(Runtime.addWebsiteRule("rule.example", "direct"))
        val id = Runtime.data.websiteRules.first().id
        Runtime.setDefaultAction("direct")
        assertFalse(Runtime.reconnectRequired)
        Runtime.setOutboundMode("rule") { _, _ -> fail("must rebuild stale rules before using them") }
        assertTrue(Runtime.reconnectRequired)
        acknowledge()
        Runtime.updateWebsiteRule(id, enabled = false)
        assertTrue(Runtime.reconnectRequired)
        acknowledge()
        Runtime.updateWebsiteRule(id, action = "reject")
        Runtime.removeWebsiteRule(id)
        assertFalse(Runtime.reconnectRequired)
    }

    @Test fun modeAcknowledgementAvoidsRestartAndUnconfirmedModeFallsBackOnce() = connected {
        Runtime.setOutboundMode("direct") { _, done -> done(true) }
        assertEquals("direct", Runtime.effectiveMode)
        Runtime.setNodeDns(false)
        Runtime.setBypassLan(false)
        assertFalse(Runtime.reconnectRequired)
        Runtime.setNodeDns(true)
        Runtime.setBypassLan(true)
        Runtime.setOutboundMode("global") { _, done -> done(false) }
        assertEquals("direct", Runtime.effectiveMode)
        assertTrue(Runtime.reconnectRequired)
        acknowledge()
        assertEquals("global", Runtime.effectiveMode)
        assertFalse(Runtime.reconnectRequired)
    }

    @Test fun lateModeResponseCannotReviveStoppedSession() = connected {
        lateinit var reply: (Boolean) -> Unit
        Runtime.setOutboundMode("global") { _, done -> reply = done }
        assertTrue(Runtime.modeBusy)
        assertFalse(Runtime.reconnectRequired)
        Runtime.updateConnectionState(false, statusText = "已断开")
        reply(true)
        assertFalse(Runtime.modeBusy)
        assertFalse(Runtime.reconnectRequired)
        assertFalse(Runtime.connected)
    }

    @Test fun unavailableIpv6AndMissingAppsKeepWorkingTunnel() = connected {
        acknowledge(applied = Runtime.data.settings.forUnderlay(false))
        val watcher = launch {
            Runtime.observeReconnects(0, preflight = { it.forUnderlay(false).copy(perAppPackages = emptyList()) }) {
                fail("device cannot apply this change")
            }
        }
        Runtime.setIpv6Enabled(false)
        while (Runtime.reconnectRequired) yield()
        Runtime.setIpv6Enabled(true)
        while (Runtime.reconnectRequired) yield()
        Runtime.setPerAppConfig("only", listOf("example.missing"))
        while (!Runtime.needsAppSelection) yield()
        assertTrue(Runtime.connected)
        assertEquals("all", Runtime.effectiveSettings.perAppMode)
        Runtime.setPerAppConfig("all", emptyList())
        assertFalse(Runtime.reconnectRequired)
        watcher.cancelAndJoin()
    }

    @Test fun deletingLastNodeDoesNotStartAnEmptyTunnel() = connected {
        Runtime.removeNode(second.id)
        Runtime.removeNode(first.id)
        assertFalse(Runtime.reconnectRequired)
        assertTrue(Runtime.connected)
        assertNull(Runtime.activeNode())
    }

    @Test fun invalidReplacementKeepsTheOldSessionAndCanBeReverted() = connected {
        val session = Runtime.session
        val watcher = launch {
            Runtime.observeReconnects(0, validate = { _, node ->
                assertEquals(second.id, node.id)
                false
            }) { fail("invalid configuration should not replace working tunnel") }
        }
        Runtime.selectNode(second.id)
        while (Runtime.lastError == null) yield()
        assertEquals(session, Runtime.session)
        assertEquals(first.id, Runtime.connectedNodeId)
        Runtime.selectNode(first.id)
        assertNull(Runtime.lastError)
        assertFalse(Runtime.reconnectRequired)
        watcher.cancelAndJoin()
    }

    @Test fun revertingDuringValidationDoesNotApplyAnObsoleteConfig() = connected {
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val watcher = launch {
            Runtime.observeReconnects(0, validate = { _, _ ->
                entered.complete(Unit)
                resume.await()
                true
            }) { fail("user reverted change during validation") }
        }
        Runtime.selectNode(second.id)
        entered.await()
        Runtime.selectNode(first.id)
        resume.complete(Unit)
        delay(30)
        assertFalse(Runtime.reconnectRequired)
        watcher.cancelAndJoin()
    }

    @Test fun emptyBypassIsActuallyAllApps() = connected {
        Runtime.setPerAppConfig("bypass", emptyList())
        acknowledge()
        assertEquals("all", Runtime.effectiveSettings.perAppMode)
        Runtime.setPerAppConfig("all", emptyList())
        assertFalse(Runtime.reconnectRequired)
    }

    @Test fun tlsPreferenceOnlyChangesAnOutboundThatRequestsIt() = connected {
        val tls = LinkParser.parse("trojan://demo@tls.invalid:443").copy(id = "tls", insecureRequested = true)
        try {
            Runtime.addNode(tls)
            Runtime.setAllowInsecureNodes(true)
            assertFalse(Runtime.reconnectRequired)
            Runtime.selectNode(tls.id)
            assertTrue(Runtime.reconnectRequired)
            acknowledge()
            Runtime.setAllowInsecureNodes(false)
            assertTrue(Runtime.reconnectRequired)
            Runtime.setAllowInsecureNodes(true)
            assertFalse(Runtime.reconnectRequired)
        } finally {
            Runtime.removeNode(tls.id)
        }
    }
}
