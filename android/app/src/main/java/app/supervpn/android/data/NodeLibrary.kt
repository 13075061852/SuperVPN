package app.supervpn.android.data

private data class Endpoint(val protocol: String, val host: String, val port: Int)
private fun Node.connectionKey() = encodedOutbound to insecureRequested
private fun Node.endpoint() = Endpoint(protocol.lowercase(), host.lowercase(), port)

/** Refresh only one source. Prefer exact identities, then names, then an unambiguous endpoint. */
fun AppData.refreshSource(source: Subscription, incoming: List<Node>): AppData {
    require(incoming.isNotEmpty()) { "订阅中没有可用节点" }
    val previous = nodes.filter { it.subscriptionId == source.id }
    val remaining = previous.associateBy { it.id }.toMutableMap()
    val matches = mutableMapOf<Int, Node>()

    fun <K> matchUnique(key: (Node) -> K) {
        if (remaining.isEmpty() || matches.size == incoming.size) return
        val candidates = remaining.values.groupBy(key)
        val pending = incoming.indices.filterNot { it in matches }.groupBy { key(incoming[it]) }
        for ((identity, indices) in pending) {
            val index = indices.singleOrNull() ?: continue
            val old = candidates[identity]?.singleOrNull() ?: continue
            matches[index] = old
            remaining.remove(old.id)
        }
    }

    matchUnique { it.connectionKey() to (it.originalName ?: it.name) }
    matchUnique { it.connectionKey() }
    matchUnique { it.endpoint() to (it.originalName ?: it.name) }
    matchUnique { it.endpoint() }

    val replacements = incoming.mapIndexed { index, fresh ->
        val old = matches[index]
        val renamed = old?.originalName != null
        fresh.copy(
            id = old?.id ?: fresh.id,
            subscriptionId = source.id,
            favorite = old?.favorite ?: false,
            name = if (renamed) old.name else fresh.name,
            originalName = if (renamed) fresh.name else null,
        )
    }
    val kept = nodes.filterNot { it.subscriptionId == source.id }
    val start = nodes.indexOfFirst { it.subscriptionId == source.id }.takeIf { it >= 0 } ?: kept.size
    val updated = kept.toMutableList().apply { addAll(start, replacements) }
    val entry = source.copy(count = replacements.size)
    val sources = if (subscriptions.any { it.id == source.id }) {
        subscriptions.map { if (it.id == entry.id) entry else it }
    } else subscriptions + entry
    val selected = settings.selectedNodeId?.takeIf { id -> updated.any { it.id == id } }
        ?: if (settings.selectedNodeId in remaining) replacements.first().id else updated.first().id
    return copy(nodes = updated, subscriptions = sources, settings = settings.copy(selectedNodeId = selected))
}

fun AppData.uniqueManualNodes(incoming: List<Node>): List<Node> {
    val seen = nodes.filter { it.subscriptionId == null }.mapTo(hashSetOf()) { it.connectionKey() }
    return incoming.filter { seen.add(it.connectionKey()) }
}

fun Node.hasSameConnection(other: Node?): Boolean = id == other?.id &&
    insecureRequested == other.insecureRequested && encodedOutbound == other.encodedOutbound

fun AppData.withoutNode(id: String): AppData {
    val target = nodes.firstOrNull { it.id == id } ?: return this
    val rest = nodes.filterNot { it.id == id }
    val selected = if (settings.selectedNodeId == id) rest.firstOrNull()?.id else settings.selectedNodeId
    val sources = if (target.subscriptionId == null) subscriptions else subscriptions.map { source ->
        if (source.id == target.subscriptionId) source.copy(count = rest.count { it.subscriptionId == source.id }) else source
    }
    return copy(nodes = rest, subscriptions = sources, settings = settings.copy(selectedNodeId = selected))
}
