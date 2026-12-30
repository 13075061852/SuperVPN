package app.supervpn.android.data

import java.net.URLDecoder
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** Accept epoch seconds and the millisecond timestamps returned by some providers. */
internal fun normalizeExpiry(value: Long?): Long? = when {
    value == null || value <= 0 -> null
    value <= 253_402_300_799L -> value
    value <= 253_402_300_799_999L -> value / 1000L
    else -> null
}

/** Two representations from the same refresh. Keep a complete quota ahead of partial hints. */
fun SubscriptionUsage?.withFallback(other: SubscriptionUsage?): SubscriptionUsage? {
    if (this == null) return other
    if (other == null) return this
    val traffic = if (hasQuota || !other.hasQuota) this else other
    val secondary = if (traffic === this) other else this
    return traffic.copy(
        upload = traffic.upload ?: secondary.upload,
        download = traffic.download ?: secondary.download,
        total = traffic.total ?: secondary.total,
        remainingText = remainingText ?: other.remainingText,
        expire = expire ?: other.expire,
        expiryText = expiryText ?: other.expiryText,
        resetText = resetText ?: other.resetText,
    )
}

/** Do not combine counters from different snapshots into a fabricated usage percentage. */
fun SubscriptionUsage?.retainMissing(previous: SubscriptionUsage?): SubscriptionUsage? {
    if (previous == null) return this
    val current = this ?: SubscriptionUsage()
    val traffic = if (current.hasTraffic) current else previous
    val expiry = if (current.hasExpiry) current else previous
    return traffic.copy(
        expire = expiry.expire,
        expiryText = expiry.expiryText,
        resetText = current.resetText ?: previous.resetText,
        cachedTraffic = !current.hasTraffic && previous.hasTraffic,
        cachedExpiry = !current.hasExpiry && previous.hasExpiry,
        cachedReset = current.resetText == null && previous.resetText != null,
    )
}

// Some providers encode plan details as proxy names, even on placeholder entries
// using unsupported protocols or invalid proxy addresses. Read only known labels.
private val infoName = Regex(
    """^[^\p{L}\p{N}]{0,12}(剩余流量|流量剩余|距离下次重置剩余|流量重置|下次重置|套餐到期|到期时间|到期日期|过期时间|过期日期)\s*[：:]\s*(.{1,64})$"""
)
private val trafficValue = Regex(
    """(?:\d{1,16}(?:\.\d{1,8})?\s*(?:[KMGTP]i?B?|B|字节)|不限(?:量)?|无限(?:制)?|用尽|已用完|0)""", RegexOption.IGNORE_CASE
)
private val timeValue = Regex(
    """(?:(?:\d{1,6}\s*(?:天|日|小时|时|分钟|分|秒)\s*){1,4}|长期有效|永久(?:有效)?|永不过期|不限(?:时)?|已到期|已过期|不重置)"""
)
private val planDate = Regex("""(\d{4})[-./年](\d{1,2})[-./月](\d{1,2})日?(?:[ T](\d{1,2}):(\d{2})(?::(\d{2}))?)?""")

private fun displayDate(value: String): LocalDate? {
    val fields = planDate.matchEntire(value)?.groupValues ?: return null
    return runCatching {
        if (fields[4].isNotEmpty()) LocalTime.of(fields[4].toInt(), fields[5].toInt(), fields[6].toIntOrNull() ?: 0)
        LocalDate.of(fields[1].toInt(), fields[2].toInt(), fields[3].toInt())
    }.getOrNull()
}

internal fun usageFromName(name: String): SubscriptionUsage? {
    if (name.length !in 4..100 || (':' !in name && '：' !in name)) return null
    val (label, raw) = infoName.matchEntire(name.trim())?.destructured ?: return null
    val value = raw.trim()
    val isTime = timeValue.matches(value) || displayDate(value) != null
    return when (label) {
        "剩余流量", "流量剩余" -> if (trafficValue.matches(value)) SubscriptionUsage(remainingText = value) else null
        "距离下次重置剩余", "流量重置", "下次重置" -> if (isTime) SubscriptionUsage(resetText = value) else null
        else -> if (isTime) SubscriptionUsage(expiryText = value) else null
    }
}

internal fun usageFromLine(line: String): SubscriptionUsage? {
    val name = if (line.contains("://")) {
        val fragment = line.substringAfter('#', "")
        if (fragment.isBlank() || fragment.length > 1024) return null
        runCatching { URLDecoder.decode(fragment, "UTF-8") }.getOrNull() ?: return null
    } else line
    return usageFromName(name)
}

/** A date-only body hint can participate in sorting without pretending to have an exact expiry time. */
fun SubscriptionUsage.expirySortKey(): Long? {
    expire?.let { return it }
    return expiryText?.let(::displayDate)?.atStartOfDay(ZoneId.systemDefault())?.toEpochSecond()
}

/** Versions through 0.3.0 stored subscription information entries alongside selectable nodes. */
internal fun AppData.restoreSubscriptionMetadata(): AppData {
    val knownIds = subscriptions.mapTo(hashSetOf()) { it.id }
    val hints = mutableMapOf<String, SubscriptionUsage?>()
    var selectedInfoSource: String? = null
    val real = nodes.filterNot { node ->
        val id = node.subscriptionId ?: return@filterNot false
        if (id !in knownIds) return@filterNot false
        val hint = usageFromName(node.originalName ?: node.name) ?: return@filterNot false
        hints[id] = hints[id].withFallback(hint)
        if (node.id == settings.selectedNodeId) selectedInfoSource = id
        true
    }
    val counts = real.groupingBy { it.subscriptionId }.eachCount()
    val corrected = subscriptions.map { source ->
        source.copy(count = counts[source.id] ?: 0, usage = source.usage.withFallback(hints[source.id]))
    }
    val selected = if (selectedInfoSource == null) settings.selectedNodeId
        else real.firstOrNull { it.subscriptionId == selectedInfoSource }?.id
    return copy(nodes = real, subscriptions = corrected, settings = settings.copy(selectedNodeId = selected))
}
