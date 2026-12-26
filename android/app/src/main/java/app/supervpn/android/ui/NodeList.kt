package app.supervpn.android.ui

import app.supervpn.android.data.LatencyResult
import app.supervpn.android.data.LatencyTester
import app.supervpn.android.data.Node
import app.supervpn.android.data.NodePresentation
import app.supervpn.android.data.Runtime

internal const val ALL_NODES = "all"
internal const val FAVORITE_NODES = "favorites"
internal const val MANUAL_NODES = "manual"

/** Include hidden failures in the test set so a recovered node can become visible again. */
internal fun matchingNodes(nodes: List<Node>, group: String, query: String): List<Node> {
    val words = query.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
    return nodes.filter { node ->
        val inGroup = when (group) {
            ALL_NODES -> true
            FAVORITE_NODES -> node.favorite
            MANUAL_NODES -> node.subscriptionId == null
            else -> node.subscriptionId == group
        }
        inGroup && words.all { term ->
            node.name.contains(term, ignoreCase = true) ||
                node.protocol.contains(term, ignoreCase = true) ||
                node.host.contains(term, ignoreCase = true) ||
                (term.length == 2 && NodePresentation.regionCode(node.name).equals(term, ignoreCase = true))
        }
    }
}

internal fun visibleNodes(
    matches: List<Node>,
    latencies: Map<String, LatencyResult>,
    sortByLatency: Boolean,
    hideUnavailable: Boolean,
    selectedId: String?,
    activeId: String?,
): List<Node> {
    // A failed check must not make the current route impossible to find or inspect.
    val visible = if (!hideUnavailable) matches else matches.filter {
        it.id == selectedId || it.id == activeId || latencies[it.id]?.status != "failed"
    }
    if (!sortByLatency) return visible
    return visible.sortedBy { node ->
        val result = latencies[node.id]
        when (result?.status) {
            "ok" -> result.delayMs ?: Int.MAX_VALUE - 1
            "failed" -> Int.MAX_VALUE
            else -> Int.MAX_VALUE - 1
        }
    }
}

/**
 * Shared between the node list and the speed test page. Call from the main thread.
 * The tester dispatches just socket I/O to its worker pool. Don't leave a row stuck
 * on "testing" if the screen disappears or the user cancels between two callbacks.
 */
internal suspend fun measureNodeLatencies(nodes: List<Node>, onProgress: (Int) -> Unit = {}) {
    if (nodes.isEmpty() || Runtime.testingAll) return
    val pending = mutableMapOf<String, LatencyResult?>()
    var completed = 0
    Runtime.testingAll = true
    try {
        LatencyTester.measureBatch(
            nodes,
            onStart = { id ->
                pending[id] = Runtime.latencies[id]
                Runtime.latencies[id] = LatencyResult("testing")
            },
            onResult = { id, result ->
                if (Runtime.latencies[id]?.status == "testing") Runtime.latencies[id] = result
                pending.remove(id)
                onProgress(++completed)
            },
        )
    } finally {
        for ((id, previous) in pending) {
            if (Runtime.latencies[id]?.status != "testing") continue
            if (previous == null) Runtime.latencies.remove(id) else Runtime.latencies[id] = previous
        }
        Runtime.testingAll = false
    }
}
