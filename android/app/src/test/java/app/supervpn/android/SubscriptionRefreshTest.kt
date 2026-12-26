package app.supervpn.android

import app.supervpn.android.data.AppData
import app.supervpn.android.data.LinkParser
import app.supervpn.android.data.Settings
import app.supervpn.android.data.Subscription
import app.supervpn.android.data.SubscriptionFetchPayload
import app.supervpn.android.data.SubscriptionUsage
import app.supervpn.android.data.refreshSource
import app.supervpn.android.data.refreshSubscriptions
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class SubscriptionRefreshTest {
    private fun source(id: String) = Subscription(
        id, "https://$id.invalid/list", id, 1, 10L,
        usage = SubscriptionUsage(expire = 1_900_000_000L),
    )

    private fun library(sources: List<Subscription>) = AppData(
        subscriptions = sources,
        nodes = sources.map { source ->
            LinkParser.parse("socks5://${source.id}.invalid:1080#old").copy(
                id = source.id, subscriptionId = source.id, favorite = true,
            )
        },
        settings = Settings(selectedNodeId = sources.first().id),
    )

    private fun payload(source: Subscription) = SubscriptionFetchPayload(
        "socks5://${source.id}.invalid:1080#new-${source.id}",
        SubscriptionUsage(upload = 2L, download = 3L, total = 100L),
    )

    @Test fun overlapsDownloadsAndSerializesSuspendingSavesOnCaller() = runBlocking {
        withTimeout(10_000L) {
            val sources = listOf(source("one"), source("two"), source("three"))
            var data = library(sources)
            val caller = Thread.currentThread()
            val started = CountDownLatch(sources.size)
            val saving = AtomicBoolean()
            val completed = mutableListOf<String>()
            refreshSubscriptions(
                sources + sources.first(), // A repeated source ID must not produce a second write.
                fetch = {
                    assertNotSame(caller, Thread.currentThread())
                    started.countDown()
                    assertTrue("Downloads must overlap", started.await(5, TimeUnit.SECONDS))
                    payload(it)
                },
                save = { original, plan ->
                    assertSame(caller, Thread.currentThread())
                    assertTrue("Overlapping writes", saving.compareAndSet(false, true))
                    val before = data
                    yield()
                    assertSame(before, data)
                    val updated = requireNotNull(plan.subscription)
                    assertEquals(original.id, updated.id)
                    data = before.refreshSource(updated, plan.nodes)
                    saving.set(false)
                    true
                },
                onResult = { source, error ->
                    assertNull(error)
                    completed += source.id
                },
            )
            assertEquals(sources.map { it.id }.sorted(), completed.sorted())
            assertEquals("one", data.settings.selectedNodeId)
            assertEquals(sources.map { "new-${it.id}" }, data.nodes.map { it.name })
            assertTrue(data.nodes.all { it.favorite })
            assertTrue(data.subscriptions.all { it.usage?.remaining == 95L && it.usage?.cachedExpiry == true })
        }
    }

    @Test fun oneBadDownloadInvalidPayloadOrFailedWriteDoesNotDiscardOtherUpdates() = runBlocking {
        withTimeout(10_000L) {
            val sources = listOf("broken", "empty", "write", "good").map(::source)
            val before = library(sources)
            var data = before
            val results = mutableMapOf<String, String?>()
            val attempted = mutableListOf<String>()
            refreshSubscriptions(
                sources,
                fetch = {
                    when (it.id) {
                        "broken" -> throw IOException("https://example.invalid/private-test-marker")
                        "empty" -> SubscriptionFetchPayload("", null)
                        else -> payload(it)
                    }
                },
                save = { source, plan ->
                    attempted += source.id
                    if (source.id == "write") false else {
                        data = data.refreshSource(requireNotNull(plan.subscription), plan.nodes)
                        true
                    }
                },
                onResult = { source, error ->
                    assertFalse(results.containsKey(source.id))
                    results[source.id] = error
                },
            )
            assertEquals(listOf("good", "write"), attempted.sorted())
            assertEquals(sources.map { it.id }.toSet(), results.keys)
            assertNull(results["good"])
            for (source in sources.dropLast(1)) {
                val error = results[source.id].orEmpty()
                assertTrue(error.isNotBlank())
                assertFalse(error.contains("private-test-marker"))
                assertTrue(source in data.subscriptions)
                assertSame(before.nodes.single { it.id == source.id }, data.nodes.single { it.id == source.id })
            }
            assertEquals("new-good", data.nodes.single { it.id == "good" }.name)
        }
    }

    @Test fun cancellationDiscardsLateDownloadsEvenWhenBlockingCallCompletes() = runBlocking {
        withTimeout(10_000L) {
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val saves = AtomicInteger()
            val results = AtomicInteger()
            val job = launch {
                refreshSubscriptions(
                    listOf(source("late")),
                    fetch = {
                        entered.complete(Unit)
                        try {
                            assertTrue(release.await(5, TimeUnit.SECONDS))
                        } catch (_: InterruptedException) {
                            // A blocking transport may still return a response after cancellation.
                        }
                        payload(it)
                    },
                    save = { _, _ ->
                        saves.incrementAndGet()
                        true
                    },
                    onResult = { _, _ -> results.incrementAndGet() },
                )
            }
            try {
                entered.await()
                job.cancel()
            } finally {
                release.countDown()
            }
            job.join()
            assertTrue(job.isCancelled)
            assertEquals(0, saves.get())
            assertEquals(0, results.get())
        }
    }
}
