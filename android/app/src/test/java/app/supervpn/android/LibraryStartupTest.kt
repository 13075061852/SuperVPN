package app.supervpn.android

import app.supervpn.android.data.AppData
import app.supervpn.android.data.LibraryStartup
import app.supervpn.android.data.Settings
import app.supervpn.android.data.WebsiteRule
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class LibraryStartupTest {
    @Test fun sharedReadRunsOffMainAndPublishesBeforeReleasingWaiters() = runBlocking {
        val caller = Thread.currentThread()
        val reading = CompletableDeferred<Thread>()
        val resume = CountDownLatch(1)
        val custom = WebsiteRule("custom", "example.invalid", "reject")
        val original = AppData(websiteRules = listOf(custom), settings = Settings(themeMode = "dark"))
        var published: AppData? = null
        var reads = 0
        val startup = LibraryStartup(
            scope = this,
            read = {
                reads++
                reading.complete(Thread.currentThread())
                check(resume.await(10, TimeUnit.SECONDS))
                original
            },
            publish = { loaded ->
                assertSame(caller, Thread.currentThread())
                published = loaded
            },
            onFailure = { fail("load failed") },
        )
        val activity = async { startup.awaitReady() }
        val service = async { startup.awaitReady() && published != null }
        try {
            assertNotSame(caller, withTimeout(5_000) { reading.await() })
            assertEquals(LibraryStartup.State.Loading, startup.state)
            assertNull(published)
            assertFalse(service.isCompleted)
            activity.cancelAndJoin()
        } finally {
            resume.countDown()
        }
        assertTrue(service.await())
        assertTrue(startup.awaitReady())
        assertEquals(LibraryStartup.State.Ready, startup.state)
        assertEquals(1, reads)
        val loaded = requireNotNull(published)
        assertEquals("dark", loaded.settings.themeMode)
        assertTrue(custom in loaded.websiteRules)
        assertTrue(loaded.websiteRules.size > 1)
    }

    @Test fun inaccessibleProfileUnblocksWaitersWithoutPublishingDefaults() = runBlocking {
        var failures = 0
        val startup = LibraryStartup(
            scope = this,
            read = { error("locked") },
            publish = { fail("unexpected empty profile") },
            onFailure = { failures++ },
        )
        assertFalse(startup.awaitReady())
        assertFalse(startup.awaitReady())
        assertEquals(LibraryStartup.State.Failed, startup.state)
        assertEquals(1, failures)
    }
}
