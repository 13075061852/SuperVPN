package app.supervpn.android

import app.supervpn.android.data.AppData
import app.supervpn.android.data.Runtime
import app.supervpn.android.data.Settings
import app.supervpn.android.data.applyAllowList
import app.supervpn.android.data.needsAppSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppRoutingTest {
    @Test fun legacyEmptyOnlyRequiresConsentInsteadOfSilentlyExpandingScope() {
        val data = AppData.fromJson("""{"settings":{"perAppMode":"only","perAppPackages":[]}}""")
        assertEquals("only", data.settings.perAppMode)
        assertTrue(data.settings.needsAppSelection { error("No package to inspect") })
        assertFalse(data.settings.applyAllowList { error("Never call the builder for an empty list") })
    }

    @Test fun ownPackageBlankAndUninstalledSelectionsDoNotCount() {
        val settings = Settings(
            perAppMode = "only",
            perAppPackages = listOf(" ", BuildConfig.APPLICATION_ID, "app.removed", "app.hidden"),
        )
        val checked = mutableListOf<String>()
        assertTrue(settings.needsAppSelection { checked.add(it); false })
        assertEquals(listOf("app.removed", "app.hidden"), checked)
    }

    @Test fun builderTriesAllUniquePackagesAndRejectsTotalFailureAfterPreflight() {
        val settings = Settings(
            perAppMode = "only",
            perAppPackages = listOf("app.removed", "app.one", "app.one", "app.two", BuildConfig.APPLICATION_ID),
        )
        assertFalse(settings.needsAppSelection { it == "app.one" })
        val attempted = mutableListOf<String>()
        assertTrue(settings.applyAllowList { attempted.add(it); it != "app.removed" })
        assertEquals(listOf("app.removed", "app.one", "app.two"), attempted)
        assertFalse(settings.applyAllowList { false })
    }

    @Test fun allAndBypassDoNotNeedAnInstalledSelection() {
        for (mode in listOf("all", "bypass")) {
            val settings = Settings(perAppMode = mode, perAppPackages = listOf("app.unavailable"))
            assertFalse(settings.needsAppSelection { error("Do not query packages outside only mode") })
        }
    }

    @Test fun invalidEditsKeepPreviousRoutingPolicy() {
        val before = Runtime.data.settings
        assertFalse(Runtime.setPerAppConfig("only", emptyList()))
        assertFalse(Runtime.setPerAppConfig("only", listOf(BuildConfig.APPLICATION_ID, " ")))
        assertFalse(Runtime.setPerAppConfig("unknown", listOf("app.any")))
        assertEquals(before, Runtime.data.settings)
    }
}
