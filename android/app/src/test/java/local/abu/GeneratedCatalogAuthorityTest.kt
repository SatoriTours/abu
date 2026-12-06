package local.abu

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import local.abu.data.GeneratedAppsClient
import local.abu.ui.model.CatalogRefreshResult
import local.abu.ui.model.GeneratedOfflineEntries
import local.abu.ui.model.GeneratedUiState
import local.abu.ui.model.MiniappOpenResult
import local.abu.ui.model.buildProductionMiniappLauncher
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class GeneratedCatalogAuthorityTest {
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    @Test
    fun onlyAnAuthoritativeCurrentCatalogCanClearRememberedTool() = runBlocking {
        val root = Files.createTempDirectory("catalog-authority").toFile()
        var mode = "503"
        val http = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/generated-apps" -> when (mode) {
                    "503" -> respond("""{"error":"service_unavailable"}""", HttpStatusCode.ServiceUnavailable, json)
                    else -> respond("""{"apps":[]}""", HttpStatusCode.OK, json)
                }
                "/api/app-drafts" -> respond(
                    """{"jobs":[],"modelConfigured":true}""",
                    HttpStatusCode.OK, json,
                )
                else -> respond("{}", HttpStatusCode.NotFound, json)
            }
        }) { followRedirects = false }
        val state = GeneratedUiState(
            GeneratedAppsClient(http) { "https://example.test" },
            "tok-a",
            root,
            GeneratedOfflineEntries(root.resolve("directory")),
        )
        try {
            var directoryShown = false
            val launcher = buildProductionMiniappLauncher(state) { directoryShown = true }

            var forgotten = false
            assertEquals(
                MiniappOpenResult.DIRECTORY_TRANSIENT,
                launcher.open("app-weather") { forgotten = true },
            )
            assertFalse(forgotten)
            assertTrue(directoryShown)
            assertIs<CatalogRefreshResult.NotAuthoritative>(state.refreshCenter())

            mode = "ok"
            assertIs<CatalogRefreshResult.Authoritative>(state.refreshCenter())
            directoryShown = false
            assertEquals(
                MiniappOpenResult.DIRECTORY_MISSING_CLEARED,
                launcher.open("app-weather") { forgotten = true },
            )
            assertTrue(forgotten)
            assertTrue(directoryShown)
        } finally {
            state.retire()
            http.close()
        }
    }
}
