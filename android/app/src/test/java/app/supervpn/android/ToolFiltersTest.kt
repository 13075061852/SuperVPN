package app.supervpn.android

import app.supervpn.android.data.LogEntry
import app.supervpn.android.data.WebsiteRule
import app.supervpn.android.ui.InstalledAppItem
import app.supervpn.android.ui.filterApps
import app.supervpn.android.ui.filterLogs
import app.supervpn.android.ui.searchRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ToolFiltersTest {
    private val rules = listOf(
        WebsiteRule("1", "example.org", "proxy"),
        WebsiteRule("2", "www.example.org", "reject"),
        WebsiteRule("3", "dev.www.example.org", "direct", false),
        WebsiteRule("4", "anotherexample.org", "direct"),
    )

    @Test
    fun previewsMostSpecificEnabledSuffixRegardlessOfFilter() {
        val result = searchRules(rules, "https://DEV.WWW.Example.org/path", "disabled")
        assertEquals("dev.www.example.org", result.domain)
        assertEquals("2", result.match?.id)
        assertEquals(listOf("3"), result.rows.map { it.id })
        assertEquals("1", searchRules(rules, "test.example.org", "all").match?.id)
        assertNull(searchRules(rules, "noexample.org", "all").match)
    }

    @Test
    fun plainSearchDoesNotSuggestAnInvalidRoute() {
        val partial = searchRules(rules, "  WWW  ", "reject")
        assertEquals(1, partial.rows.size)
        assertNull(partial.domain)
        assertNull(partial.match)
        assertNull(searchRules(rules, "192.168.1.1", "all").domain)
        assertEquals(rules, searchRules(rules, " ", "all").rows)
    }

    @Test
    fun selectedSystemAndUnavailableAppsStayManageable() {
        val apps = listOf(
            InstalledAppItem("org.user.one", "浏览器", false),
            InstalledAppItem("org.sys.one", "系统应用", true),
            InstalledAppItem("org.sys.two", "系统服务", true),
        )
        val selected = setOf("org.sys.one", "org.old")
        val shown = filterApps(apps, selected, "", showSystem = false, onlySelected = true)
        assertEquals(selected, shown.map { it.packageName }.toSet())
        assertFalse(shown.single { it.packageName == "org.old" }.available)
        assertEquals(1, filterApps(apps, selected, " SYS ", false, false).size)
        assertEquals(2, filterApps(apps, selected, "系统", true, false).size)
        assertEquals(1, filterApps(apps, selected, "浏览", false, false).size)
    }

    @Test
    fun logFiltersCombineKeywordAndLevelAndFreezeTheResult() {
        val logs = mutableListOf(
            LogEntry(1L, "info", "VPN enabled"),
            LogEntry(2L, "warn", "VPN warning"),
            LogEntry(3L, "error", "DNS error"),
            LogEntry(4L, "error", "VPN stopped"),
        )
        val frozen = filterLogs(logs, " vpn ", "issues")
        assertEquals(listOf(4L, 2L), frozen.map { it.time })
        assertEquals(listOf(4L, 3L), filterLogs(logs, "", "error").map { it.time })
        assertEquals(4, filterLogs(logs, "", "all").size)
        logs.clear()
        assertEquals(2, frozen.size)
    }
}
