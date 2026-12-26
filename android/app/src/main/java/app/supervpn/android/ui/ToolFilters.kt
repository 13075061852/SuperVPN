package app.supervpn.android.ui

import app.supervpn.android.data.DefaultWebsiteRules
import app.supervpn.android.data.LogEntry
import app.supervpn.android.data.WebsiteRule

internal data class RuleSearchResult(
    val rows: List<WebsiteRule>,
    val domain: String?,
    val match: WebsiteRule?,
)

/** Preview saved website rules only, using the same longest-suffix priority as ConfigBuilder. */
internal fun searchRules(rules: List<WebsiteRule>, query: String, filter: String): RuleSearchResult {
    val text = query.trim()
    val domain = if (text.contains('.')) runCatching { DefaultWebsiteRules.normalizeDomain(text) }.getOrNull() else null
    var match: WebsiteRule? = null
    val rows = rules.filter { rule ->
        val suffix = domain != null && (domain == rule.domain || domain.endsWith(".${rule.domain}"))
        if (suffix && rule.enabled && rule.domain.length > (match?.domain?.length ?: 0)) {
            match = rule
        }
        val actionMatches = when (filter) {
            "all" -> true
            "disabled" -> !rule.enabled
            else -> rule.action == filter
        }
        actionMatches && (suffix || rule.domain.contains(domain ?: text, ignoreCase = true))
    }
    return RuleSearchResult(rows, domain, match)
}

internal data class InstalledAppItem(
    val packageName: String,
    val label: String,
    val isSystem: Boolean,
    val available: Boolean = true,
)

internal fun filterApps(
    apps: List<InstalledAppItem>,
    selected: Set<String>,
    query: String,
    showSystem: Boolean,
    onlySelected: Boolean,
): List<InstalledAppItem> {
    val text = query.trim()
    val missing = selected - apps.map { it.packageName }.toSet()
    val unlisted = missing.map { InstalledAppItem(it, "未列出的应用", isSystem = false, available = false) }
    return (unlisted + apps).filter { app ->
        val checked = app.packageName in selected
        (!onlySelected || checked) && (showSystem || !app.isSystem || checked) &&
            (app.label.contains(text, ignoreCase = true) || app.packageName.contains(text, ignoreCase = true))
    }
}

internal fun filterLogs(logs: List<LogEntry>, query: String, level: String): List<LogEntry> {
    val text = query.trim()
    return logs.asReversed().filter { log ->
        val accepted = when (level) {
            "all" -> true
            "issues" -> log.level == "warn" || log.level == "error"
            else -> level == log.level
        }
        accepted && log.message.contains(text, ignoreCase = true)
    }
}
