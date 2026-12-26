package app.supervpn.android.data

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URL
import java.util.UUID

const val MAX_IMPORT_BYTES = 2 * 1024 * 1024

fun readImportFile(input: InputStream): String {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        require(output.size() + count <= MAX_IMPORT_BYTES) { "文件不能超过 2 MB" }
        output.write(buffer, 0, count)
    }
    val content = output.toString("UTF-8").removePrefix("\uFEFF").trim()
    require(content.isNotEmpty() && !content.contains('\u0000')) { "请选择非空的 UTF-8 文本文件" }
    return content
}

data class ImportPlan(val subscription: Subscription?, val nodes: List<Node>, val skipped: Int)

/** Match the HTTPS request target without resolving names or normalizing opaque tokens. */
internal fun AppData.findSubscription(text: String): Subscription? {
    if (subscriptions.isEmpty() || !text.startsWith("https://", ignoreCase = true)) return null
    subscriptions.firstOrNull { it.url == text }?.let { return it }
    val target = runCatching { URL(text) }.getOrNull() ?: return null
    if (target.userInfo != null || target.host.isBlank()) return null
    fun URL.httpsPort() = if (port == -1) 443 else port
    return subscriptions.firstOrNull {
        val known = runCatching { URL(it.url) }.getOrNull() ?: return@firstOrNull false
        known.protocol == "https" && known.userInfo == null &&
            known.host.equals(target.host, ignoreCase = true) && known.httpsPort() == target.httpsPort() &&
            known.path.ifEmpty { "/" } == target.path.ifEmpty { "/" } && known.query == target.query
    }
}

/** Only a single HTTPS address entered explicitly is treated as a network subscription. */
fun AppData.planImport(
    input: String,
    name: String,
    fromFile: Boolean,
    fetch: ((String) -> SubscriptionFetchPayload)? = null,
): ImportPlan {
    val text = input.trim()
    val remote = !fromFile && SubscriptionFetcher.looksLikeSubscriptionUrl(text)
    val previous = if (remote) findSubscription(text) else null
    val payload = if (remote) {
        fetch?.invoke(text) ?: SubscriptionFetcher.fetchWithMetadata(
            text, previous?.tlsFingerprint, firstImport = previous == null,
        )
    } else null
    val parsed = SubscriptionFetcher.parse(payload?.body ?: text)
    if (payload == null) {
        val manual = uniqueManualNodes(parsed.nodes)
        require(manual.isNotEmpty()) { "这些节点已在手动列表中" }
        val named = if (manual.size == 1 && name.isNotBlank()) listOf(manual.first().copy(name = name.take(120))) else manual
        return ImportPlan(null, named, parsed.total - named.size)
    }
    val source = Subscription(
        id = previous?.id ?: UUID.randomUUID().toString(),
        url = text,
        name = name.ifBlank { previous?.name ?: payload.suggestedName ?: URL(text).host }.take(80),
        updatedAt = System.currentTimeMillis(),
        count = parsed.nodes.size,
        tlsFingerprint = previous?.tlsFingerprint ?: payload.tlsFingerprint,
        usage = payload.usage.withFallback(parsed.usage).retainMissing(previous?.usage),
    )
    return ImportPlan(source, parsed.nodes, parsed.skipped)
}
