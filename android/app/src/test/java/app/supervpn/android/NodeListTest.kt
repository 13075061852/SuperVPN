package app.supervpn.android

import app.supervpn.android.data.LatencyResult
import app.supervpn.android.data.Node
import app.supervpn.android.ui.ALL_NODES
import app.supervpn.android.ui.FAVORITE_NODES
import app.supervpn.android.ui.MANUAL_NODES
import app.supervpn.android.ui.matchingNodes
import app.supervpn.android.ui.visibleNodes
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class NodeListTest {
    private val first = Node(
        id = "1",
        name = "香港 一号线",
        protocol = "Trojan",
        host = "alpha.example",
        port = 443,
        outbound = JSONObject(),
        subscriptionId = "office",
        favorite = true,
    )
    private val second = first.copy(id = "2", name = "东京", host = "beta.example", favorite = false)
    private val third = first.copy(id = "3", name = "香港 二号线", protocol = "VLESS", subscriptionId = null)
    private val fourth = second.copy(id = "4", name = "东京 备用")
    private val nodes = listOf(first, second, third, fourth)

    @Test
    fun combinesSourceWithMultipleSearchTermsAcrossFields() {
        assertEquals(listOf(first), matchingNodes(nodes, "office", "  hk   TROJAN Alpha  "))
        assertEquals(listOf(third), matchingNodes(nodes, MANUAL_NODES, "香港"))
        assertEquals(listOf(first, third), matchingNodes(nodes, FAVORITE_NODES, "号线"))
        assertEquals(emptyList<Node>(), matchingNodes(nodes, FAVORITE_NODES, "东京"))
        assertEquals(nodes, matchingNodes(nodes, ALL_NODES, "\n\t "))
    }

    @Test
    fun keepsFailedRoutesForRetestAndNeverHidesTheActiveOrSelectedNode() {
        val failed = nodes.associate { it.id to LatencyResult("failed") }
        val matches = matchingNodes(nodes, ALL_NODES, "")
        val visible = visibleNodes(matches, failed, true, true, third.id, first.id)
        assertEquals(listOf(first, third), visible)
        assertEquals(nodes, matches)
        assertEquals(nodes, visibleNodes(matches, failed, true, false, null, null))
    }

    @Test
    fun sortsMeasurementsBeforeUntestedAndFailedNodesAndRetainsEqualDelayOrder() {
        val delays = mapOf(
            first.id to LatencyResult("failed"),
            second.id to LatencyResult("ok", 42),
            fourth.id to LatencyResult("ok", 42),
        )
        assertEquals(
            listOf(second, fourth, third, first),
            visibleNodes(nodes, delays, true, false, null, null),
        )
        assertEquals(
            listOf(fourth, second, third, first),
            visibleNodes(nodes, delays + (fourth.id to LatencyResult("ok", 24)), true, false, null, null),
        )
        assertEquals(
            listOf(second, third, fourth),
            visibleNodes(nodes, delays, false, true, null, null),
        )
    }
}
