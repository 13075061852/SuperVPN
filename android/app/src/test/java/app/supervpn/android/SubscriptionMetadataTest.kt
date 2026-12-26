package app.supervpn.android

import app.supervpn.android.data.*
import java.net.URLEncoder
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class SubscriptionMetadataTest {
    private val url = "https://feed.invalid/list"
    private val line = "socks5://sample.invalid:1080#日本线路"
    private val source = Subscription("a", url, "订阅", 1, 1L)
    private fun original(id: String, name: String): Node = LinkParser.parse(line).copy(
        id = id, name = name, subscriptionId = source.id,
    )

    @Test fun dateLabelsUseValidCalendarDatesAndSortConsistently() {
        val expected = SubscriptionUsage(expiryText = "2028-01-02").expirySortKey()
        assertNotNull(expected)
        for (date in listOf("2028-1-2", "2028/1/2", "2028年1月2日", "2028.01.02 12:00")) {
            assertEquals(expected, usageFromName("套餐到期：$date")?.expirySortKey())
        }
        assertNull(usageFromName("套餐到期：2027-02-29"))
        assertNull(usageFromName("套餐到期：2027-10-01 24:00"))
    }

    @Test fun partialHeadersPreserveKnownValuesWithoutGuessingMissingCounters() {
        val expiryOnly = SubscriptionFetcher.parseSubscriptionUsage("Expire = 1893456000000")!!
        assertEquals(1893456000L, expiryOnly.expire)
        assertNull(expiryOnly.used)
        assertNull(expiryOnly.remaining)
        assertFalse(expiryOnly.hasTraffic)
        val traffic = SubscriptionFetcher.parseSubscriptionUsage("Download=100, TOTAL=1000")!!
        assertEquals(100L, traffic.download)
        assertNull(traffic.used)
        assertFalse(traffic.hasQuota)
        assertNull(traffic.remaining)
        val full = traffic.withFallback(SubscriptionFetcher.parseSubscriptionUsage("upload=10；download=100;total=1000"))!!
        assertEquals(890L, full.remaining)
        assertEquals(1893456000L, full.withFallback(expiryOnly)?.expire)
        assertNull(SubscriptionFetcher.parseSubscriptionUsage("upload=1;Upload=2;download=0;total=10"))
        assertNull(SubscriptionFetcher.parseSubscriptionUsage("upload=9223372036854775807;download=1;total=10"))
        assertNull(SubscriptionFetcher.parseSubscriptionUsage("upload=bad;download=1;total=10"))
        assertNull(SubscriptionFetcher.parseSubscriptionUsage("unknown=42"))
    }

    @Test fun base64InfoLinksAreNotSelectableEvenWithUnsupportedPlaceholderProtocols() {
        val hint = URLEncoder.encode("剩余流量：430.53 GB", "UTF-8")
        val body = listOf(
            "other://unsupported.invalid:0#$hint",
            "socks5://placeholder.invalid:1#距离下次重置剩余：7 天",
            "socks5://placeholder.invalid:1#套餐到期:2027-07-05",
            line,
        ).joinToString("\n")
        val parsed = SubscriptionFetcher.parse(Base64.getEncoder().encodeToString(body.toByteArray()))
        assertEquals("日本线路", parsed.nodes.single().name)
        assertEquals(0, parsed.skipped)
        assertEquals(1, parsed.total)
        val usage = requireNotNull(parsed.usage)
        assertEquals("430.53 GB", usage.remainingText)
        assertEquals("7 天", usage.resetText)
        assertEquals("2027-07-05", usage.expiryText)
        assertNotNull(usage.expirySortKey())
        assertNull(usage.total)
        assertNull(usage.used)
        assertEquals(usage, SubscriptionUsage.fromJson(usage.toJson()))
    }

    @Test fun clashAndCommentsSupplementHeadersWithoutConvertingPseudoNodes() {
        val yaml = """
            # subscription-userinfo: upload=1; download=2; total=100
            proxies:
              - {name: "剩余流量：430 GB", type: unknown}
              - {name: "到期时间：2028-08-01 12:30:00", type: socks5, server: info.invalid, port: 1080}
              - {name: "流量重置: 12 天", type: other}
              - {name: "香港", type: socks5, server: s.invalid, port: 1080}
        """.trimIndent()
        val parsed = SubscriptionFetcher.parse(yaml)
        assertEquals(0, parsed.skipped)
        assertEquals(1, parsed.total)
        assertEquals("香港", parsed.nodes.single().name)
        assertEquals(97L, parsed.usage?.remaining)
        assertEquals("12 天", parsed.usage?.resetText)
        assertEquals("2028-08-01 12:30:00", parsed.usage?.expiryText)
    }

    @Test fun missingFieldsAreRetainedOnlyForSameSourceAndMarkedUntilTheyReturn() {
        val previous = SubscriptionUsage(10L, 20L, 100L, 1893456000L, resetText = "3 天")
        val original = AppData(subscriptions = listOf(source.copy(usage = previous)))
        val first = original.planImport(url, "", false) { SubscriptionFetchPayload(line, null) }.subscription!!
        val cached = first.usage!!
        assertTrue(cached.cachedTraffic && cached.cachedExpiry && cached.cachedReset)
        assertEquals(70L, cached.remaining)
        assertEquals(cached, SubscriptionUsage.fromJson(cached.toJson()))
        val second = original.planImport(url, "", false) {
            SubscriptionFetchPayload("剩余流量：2.5 GB\n$line", null)
        }.subscription!!.usage!!
        assertFalse(second.cachedTraffic)
        assertEquals("2.5 GB", second.remainingText)
        assertNull(second.total)
        assertTrue(second.cachedExpiry)
        assertEquals(previous.expire, second.expire)
        val third = SubscriptionUsage(expire = 1893456001L).retainMissing(second)!!
        assertFalse(third.cachedExpiry)
        assertEquals(1893456001L, third.expire)
        assertTrue(third.cachedTraffic)
        assertEquals("2.5 GB", third.remainingText)
        assertNull(original.planImport("$url/new", "", false) { SubscriptionFetchPayload(line, null) }.subscription!!.usage)
    }

    @Test fun upgradeExtractsLegacyMetadataAndKeepsRealSelectionAndAliases() {
        val original = AppData(
            subscriptions = listOf(source.copy(count = 7)),
            nodes = listOf(
                original("manual", "剩余流量：1 GB").copy(subscriptionId = null),
                original("info", "剩余流量：45.09 GB"),
                original("date", "套餐到期：2027-07-05"),
                original("condensed", "香港"),
                original("selected", "剩余流量：8 GB").copy(originalName = "日本", favorite = true),
            ),
            settings = Settings(selectedNodeId = "selected"),
        )
        val restored = AppData.fromJson(original.toJson())
        assertEquals("selected", restored.settings.selectedNodeId)
        assertTrue(restored.nodes.last().favorite)
        assertEquals(listOf("manual", "condensed", "selected"), restored.nodes.map { it.id })
        val upgraded = restored.subscriptions.single()
        assertEquals(2, upgraded.count)
        assertEquals("45.09 GB", upgraded.usage?.remainingText)
        assertEquals("2027-07-05", upgraded.usage?.expiryText)
        assertEquals(upgraded, AppData.fromJson(restored.toJson()).subscriptions.single())
        val infoSelected = original.copy(settings = Settings(selectedNodeId = "info"))
        assertEquals("condensed", AppData.fromJson(infoSelected.toJson()).settings.selectedNodeId)
    }

    @Test fun onlyInfoLinksCannotReplaceRealNodesAndNormalNamesAreNotConsumed() {
        assertThrows(SubscriptionException::class.java) {
            SubscriptionFetcher.parse("socks5://demo.invalid:1080#剩余流量：0 GB")
        }
        val parsed = SubscriptionFetcher.parse("socks5://demo.invalid:1080#今日剩余流量：10 GB\n$line")
        assertEquals(2, parsed.total)
        assertNull(parsed.usage)
    }
}
