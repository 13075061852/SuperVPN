package app.supervpn.android.data

import java.io.BufferedInputStream
import java.net.URL
import java.security.MessageDigest
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

data class SubscriptionResult(
    val nodes: List<Node>,
    val total: Int,
    val skipped: Int,
    val failures: Map<String, Int>,
    val usage: SubscriptionUsage? = null,
)

data class SubscriptionFetchPayload(
    val body: String,
    val usage: SubscriptionUsage?,
    val suggestedName: String? = null,
    val tlsFingerprint: String? = null,
)

open class SubscriptionException(message: String) : Exception(message)

object SubscriptionFetcher {
    private const val MAX_BYTES = MAX_IMPORT_BYTES

    fun fetch(url: String): String = fetchWithMetadata(url).body

    fun fetchWithMetadata(
        url: String,
        tlsFingerprint: String? = null,
        firstImport: Boolean = false,
    ): SubscriptionFetchPayload {
        val origin = try { URL(url.trim()) } catch (_: Exception) { throw SubscriptionException("订阅地址无效") }
        try {
            val first = try {
                request(origin, tlsFingerprint, metadataOnly = false)
            } catch (error: SSLHandshakeException) {
                // Learn a self-signed leaf only on explicit first import. A refresh of an
                // existing source must never replace a pin or downgrade system trust.
                if (!firstImport || tlsFingerprint != null) throw error
                val learned = SubscriptionTls.firstUseFingerprint(origin)
                request(origin, learned, metadataOnly = false).copy(tlsFingerprint = learned)
            }
            if (first.usage?.hasQuota == true && first.usage.expire != null) return first
            // Some providers expose plan details only to Clash clients. The optional
            // response must never change the downloaded nodes or break a valid import.
            val extra = try {
                request(origin, first.tlsFingerprint ?: tlsFingerprint, metadataOnly = true)
            } catch (_: Exception) { return first }
            return first.copy(
                usage = first.usage.withFallback(extra.usage),
                suggestedName = first.suggestedName ?: extra.suggestedName,
            )
        } catch (e: SubscriptionException) {
            throw e
        } catch (_: SSLHandshakeException) {
            throw SubscriptionException("订阅服务器证书验证失败，请检查证书有效期和地址")
        } catch (_: SSLPeerUnverifiedException) {
            throw SubscriptionException("订阅服务器证书验证失败，请核对域名或 IP")
        } catch (_: Exception) {
            throw SubscriptionException("订阅下载失败，请检查网络和订阅地址")
        }
    }

    private fun request(origin: URL, pin: String?, metadataOnly: Boolean): SubscriptionFetchPayload {
        var parsed = origin
        val started = System.nanoTime()
        val timeout = if (metadataOnly) 5500 else 20000
        repeat(5) { hop ->
            if (parsed.protocol != "https" || parsed.host.isBlank() || parsed.userInfo != null) {
                throw SubscriptionException("订阅仅支持无用户信息的 HTTPS 地址")
            }
            val sameOrigin = parsed.host.equals(origin.host, ignoreCase = true) &&
                parsed.portOrDefault() == origin.portOrDefault()
            val remaining = (timeout - (System.nanoTime() - started) / 1_000_000L).toInt()
            if (remaining <= 0) throw SubscriptionException("订阅下载超时")
            val connection = (parsed.openConnection() as HttpsURLConnection).apply {
                connectTimeout = remaining
                readTimeout = remaining
                useCaches = false
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", if (metadataOnly) "ClashMetaForAndroid/2.11.5" else "SuperVPN-Android/0.3")
                setRequestProperty("Accept", "text/plain, */*")
                if (pin != null && sameOrigin) sslSocketFactory = SubscriptionTls.pinnedFactory(pin)
            }
            try {
                val code = connection.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val location = connection.getHeaderField("Location")?.takeIf { it.isNotBlank() }
                        ?: throw SubscriptionException("订阅重定向无效")
                    parsed = URL(parsed, location)
                    return@repeat
                }
                if (code !in 200..299) throw SubscriptionException("订阅服务器返回 HTTP $code")
                val headers = connection.headerFields
                    .filterKeys { it?.equals("Subscription-Userinfo", ignoreCase = true) == true }
                    .values.flatten().distinct().joinToString(";")
                val usage = parseSubscriptionUsage(headers)
                val title = parseProfileTitle(connection.getHeaderField("Profile-Title"))
                if (metadataOnly && usage?.hasQuota == true && usage.hasExpiry) {
                    return SubscriptionFetchPayload("", usage, title)
                }
                fun readBody() = BufferedInputStream(connection.inputStream).use { input ->
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(16384)
                    while (true) {
                        if ((System.nanoTime() - started) / 1_000_000L >= timeout) throw SubscriptionException("订阅下载超时")
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (output.size() + read > MAX_BYTES) throw SubscriptionException("订阅内容超过 2 MB")
                        output.write(buffer, 0, read)
                    }
                    output.toString("UTF-8")
                }
                if (metadataOnly) {
                    val hints = try { bodyHints(readBody()) } catch (_: Exception) { null }
                    return SubscriptionFetchPayload("", usage.withFallback(hints), title)
                }
                return SubscriptionFetchPayload(readBody(), usage, title)
            } catch (error: SSLHandshakeException) {
                // Only the original handshake may initiate the first-use probe.
                if (hop == 0 && pin == null && !metadataOnly) throw error
                if (pin != null && sameOrigin) {
                    throw SubscriptionException("订阅服务器证书验证失败。如已更换为系统可信证书，请在订阅菜单清除证书信任后重试")
                }
                throw SubscriptionException("订阅服务器证书验证失败，请检查证书有效期和地址")
            } finally {
                connection.disconnect()
            }
        }
        throw SubscriptionException("订阅重定向过多")
    }

    private fun URL.portOrDefault() = if (port < 0) defaultPort else port

    fun parseSubscriptionUsage(header: String?): SubscriptionUsage? {
        if (header.isNullOrBlank() || header.length > 4096) return null
        val values = mutableMapOf<String, Long>()
        val pattern = Regex("""(upload|download|total|expire)\s*=\s*(.*)""", RegexOption.IGNORE_CASE)
        for (piece in header.split(';', ',', '；')) {
            val match = pattern.matchEntire(piece.trim()) ?: continue
            val key = match.groupValues[1].lowercase()
            if (values.containsKey(key)) return null
            val num = match.groupValues[2].toLongOrNull()
            if (num == null || num < 0L) {
                if (key == "expire") continue
                return null
            }
            values[key] = num
        }
        val upload = values["upload"]
        val download = values["download"]
        if (upload != null && download != null && Long.MAX_VALUE - upload < download) return null
        return SubscriptionUsage(upload, download, values["total"], normalizeExpiry(values["expire"]))
            .takeIf { it.hasTraffic || it.hasExpiry }
    }

    private fun parseProfileTitle(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val trimmed = header.trim()
        if (trimmed.startsWith("base64:", ignoreCase = true)) {
            return runCatching {
                val encoded = trimmed.substring(7).trim()
                Base64.getDecoder().decode(encoded).toString(Charsets.UTF_8).trim().take(80).ifEmpty { null }
            }.getOrNull()
        }
        return trimmed.take(80).ifEmpty { null }
    }

    private fun decodeBody(text: String): String {
        if (text.length > MAX_BYTES || text.toByteArray().size > MAX_BYTES) throw SubscriptionException("订阅内容过大")
        var body = text.removePrefix("\uFEFF").trim()
        if (!body.contains("://") && !ClashParser.isClashYaml(body) && Regex("^[A-Za-z0-9+/=_\\-\\s]+$").matches(body)) {
            body = try {
                val normalized = body.replace(Regex("\\s"), "").replace('-', '+').replace('_', '/')
                val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
                Base64.getDecoder().decode(padded).toString(Charsets.UTF_8)
            } catch (_: Exception) {
                throw SubscriptionException("订阅 Base64 编码无效")
            }
        }
        return body
    }

    private fun commentUsage(body: String): SubscriptionUsage? {
        var usage: SubscriptionUsage? = null
        for (comment in body.lineSequence().take(32).map { it.trim() }.filter { it.startsWith("#") }) {
            val value = comment.drop(1).trim()
            val hint = if (value.startsWith("subscription-userinfo:", ignoreCase = true))
                parseSubscriptionUsage(value.substringAfter(':')) else usageFromName(value)
            usage = usage.withFallback(hint)
        }
        return usage
    }

    private fun bodyHints(text: String): SubscriptionUsage? {
        val body = decodeBody(text)
        var usage = commentUsage(body)
        if (ClashParser.isClashYaml(body)) return usage.withFallback(ClashParser.metadata(body))
        body.lineSequence().take(2000).forEach { usage = usage.withFallback(usageFromLine(it.trim())) }
        return usage
    }

    fun parse(text: String): SubscriptionResult {
        val body = decodeBody(text)
        var usage = commentUsage(body)
        if (ClashParser.isClashYaml(body)) {
            val parsed = ClashParser.parse(body)
            return parsed.copy(usage = usage.withFallback(parsed.usage))
        }
        if (Regex("^\\s*(\\{|\\[|<!doctype|<html)", RegexOption.IGNORE_CASE).containsMatchIn(body)) {
            throw SubscriptionException("暂不支持 JSON 或网页订阅")
        }
        val lines = body.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toList()
        if (lines.isEmpty() || lines.size > 2000) throw SubscriptionException("订阅为空或超过 2000 个节点")
        val nodes = mutableListOf<Node>()
        val failures = mutableMapOf<String, Int>()
        for (line in lines) {
            val hint = usageFromLine(line)
            if (hint != null) {
                usage = usage.withFallback(hint)
                continue
            }
            try {
                nodes += LinkParser.parse(line)
            } catch (e: Exception) {
                val protocol = line.substringBefore("://", "").takeIf { it.matches(Regex("[a-zA-Z0-9+.-]{1,16}")) }?.uppercase() ?: "未知格式"
                val key = "$protocol：链接无效或参数不兼容"
                failures[key] = (failures[key] ?: 0) + 1
            }
        }
        if (nodes.isEmpty()) throw SubscriptionException("订阅中没有可用节点：" + failures.keys.joinToString("；"))
        val skipped = failures.values.sum()
        return SubscriptionResult(nodes, nodes.size + skipped, skipped, failures, usage)
    }

    fun looksLikeSubscriptionUrl(input: String): Boolean {
        val trimmed = input.trim()
        if (trimmed.contains('\n') || trimmed.contains('\r')) return false
        if (!trimmed.startsWith("https://", ignoreCase = true)) return false
        val uri = runCatching { URL(trimmed) }.getOrNull() ?: return false
        val hasPathOrQuery = (uri.path.isNotEmpty() && uri.path != "/") || !uri.query.isNullOrEmpty()
        val hasUserInfo = !uri.userInfo.isNullOrEmpty()
        return hasPathOrQuery || !hasUserInfo
    }

    fun digestFor(url: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
        return bytes.take(8).joinToString("") { "%02x".format(it) }
    }
}
