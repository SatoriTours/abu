package local.abu

import kotlinx.coroutines.test.runTest
import local.abu.data.GeneratedApp
import local.abu.ui.model.MiniappLauncher
import local.abu.ui.model.MiniappOpenResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MiniappLauncherTest {
    private val app = GeneratedApp("app-weather", "天气", 1, 1, listOf(1))

    @Test
    fun installedToolOpensDirectly() = runTest {
        var forgotten = false
        var directory = false
        val launcher = MiniappLauncher(
            apps = { listOf(app) },
            refreshCatalog = { true },
            openApp = { true },
            isDenied = { false },
            showDirectory = { directory = true },
        )
        assertEquals(MiniappOpenResult.OPENED, launcher.open("app-weather") { forgotten = true })
        assertFalse(forgotten)
        assertFalse(directory)
    }

    @Test
    fun confirmedMissingToolClearsMemoryButTransientCatalogFailureDoesNot() = runTest {
        var forgotten = false
        var directory = false
        val missing = MiniappLauncher(
            apps = { emptyList() },
            refreshCatalog = { true },
            openApp = { true },
            isDenied = { false },
            showDirectory = { directory = true },
        )
        assertEquals(MiniappOpenResult.DIRECTORY_MISSING_CLEARED, missing.open("gone") { forgotten = true })
        assertTrue(forgotten)
        assertTrue(directory)

        forgotten = false
        directory = false
        val offline = MiniappLauncher(
            apps = { emptyList() },
            refreshCatalog = { false },
            openApp = { true },
            isDenied = { false },
            showDirectory = { directory = true },
        )
        assertEquals(MiniappOpenResult.DIRECTORY_TRANSIENT, offline.open("app-weather") { forgotten = true })
        assertFalse(forgotten)
        assertTrue(directory)
    }

    @Test
    fun revokedOpenClearsButTransientOpenFailureKeepsMemory() = runTest {
        var forgotten = false
        var denied = true
        val launcher = MiniappLauncher(
            apps = { listOf(app) },
            refreshCatalog = { true },
            openApp = { false },
            isDenied = { denied },
            showDirectory = {},
        )
        assertEquals(MiniappOpenResult.DIRECTORY_MISSING_CLEARED, launcher.open("app-weather") { forgotten = true })
        assertTrue(forgotten)

        forgotten = false
        denied = false
        assertEquals(MiniappOpenResult.DIRECTORY_TRANSIENT, launcher.open("app-weather") { forgotten = true })
        assertFalse(forgotten)
    }
}
