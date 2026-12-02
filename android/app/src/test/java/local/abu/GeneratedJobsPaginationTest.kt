package local.abu

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import local.abu.data.*
import local.abu.ui.model.GeneratedOfflineEntries
import local.abu.ui.model.GeneratedUiState
import kotlin.test.*

class GeneratedJobsPaginationTest {
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

    private fun jobJson(id: String, botId: String = "abu", status: String = "ready", name: String = "工具 $id") =
        """{"id":"$id","botId":"$botId","appId":"gen-$id","kind":"draft","status":"$status","name":"$name"}"""

    private fun jobsBody(entries: List<String>, modelConfigured: Boolean = true) =
        """{"jobs":[${entries.joinToString(",")}],"modelConfigured":$modelConfigured}"""

    private fun detailBody(id: String, botId: String = "abu") =
        """{"id":"$id","botId":"$botId","appId":"gen-$id","kind":"draft","status":"ready","name":"工具 $id","request":"需求","baseVersion":0}"""

    @Test
    fun pagesBeyond300KeepsReverseDisplayOrderHandlesExact300TailAndIssuesOnlyGet() = runBlocking {
        val root = Files.createTempDirectory("gen-jobs-page-300").toFile()
        val calls = mutableListOf<String>()
        try {
            // 1) 305 total jobs: page 1 (j6..j305), page 2 (j1..j5), plus detail GET for j1 must not truncate.
            HttpClient(MockEngine { req ->
                val query = req.url.encodedQuery.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
                calls += "${req.method.value} ${req.url.encodedPath}$query"
                assertEquals(HttpMethod.Get, req.method)
                when (req.url.encodedPath) {
                    "/api/generated-apps" -> respond("""{"apps":[]}""", headers = jsonHeaders)
                    "/api/app-drafts" -> when (req.url.parameters["before"]) {
                        null -> respond(jobsBody((6..305).map { jobJson("j$it") }), headers = jsonHeaders)
                        "j6" -> respond(jobsBody((1..5).map { jobJson("j$it") }), headers = jsonHeaders)
                        else -> error("unexpected before=${req.url.parameters["before"]}")
                    }
                    "/api/app-drafts/j1" -> respond(detailBody("j1"), headers = jsonHeaders)
                    else -> error("unexpected ${req.url}")
                }
            }) { followRedirects = false }.use { http ->
                val client = GeneratedAppsClient(http) { "https://example.test" }
                val state = GeneratedUiState(client, "tok-a", root, GeneratedOfflineEntries(root.resolve("dir")))
                state.refreshCenter()
                assertEquals(300, state.jobs.size)
                assertEquals("j6", state.jobsNextBefore)
                assertTrue(state.hasMoreJobs)
                assertTrue(state.canLoadOlderJobs)

                val added = state.loadOlderJobs()
                assertEquals(5, added)
                assertEquals((1..305).map { "j$it" }, state.jobs.map { it.id })
                assertEquals((305 downTo 1).map { "j$it" }, state.visibleJobs(null).map { it.id })
                assertNull(state.jobsNextBefore)
                assertFalse(state.hasMoreJobs)

                // Opening an old job must not truncate the loaded >300 jobs list back to 300.
                state.seeJob("j1")
                assertEquals(305, state.jobs.size)
                assertEquals("j1", state.jobs.first().id)
                state.retire()
            }
            assertEquals(
                listOf(
                    "GET /api/generated-apps",
                    "GET /api/app-drafts",
                    "GET /api/app-drafts?before=j6",
                    "GET /api/app-drafts/j1",
                ),
                calls,
            )

            // 2) Exact 300 jobs: page 1 has cursor e1, page 2 is empty and terminates cleanly with no error.
            val exactCalls = mutableListOf<String>()
            HttpClient(MockEngine { req ->
                val query = req.url.encodedQuery.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
                exactCalls += "${req.method.value} ${req.url.encodedPath}$query"
                assertEquals(HttpMethod.Get, req.method)
                when (req.url.encodedPath) {
                    "/api/generated-apps" -> respond("""{"apps":[]}""", headers = jsonHeaders)
                    "/api/app-drafts" -> when (req.url.parameters["before"]) {
                        null -> respond(jobsBody((1..300).map { jobJson("e$it") }), headers = jsonHeaders)
                        "e1" -> respond(jobsBody(emptyList()), headers = jsonHeaders)
                        else -> error("unexpected before=${req.url.parameters["before"]}")
                    }
                    else -> error("unexpected ${req.url}")
                }
            }) { followRedirects = false }.use { http ->
                val client = GeneratedAppsClient(http) { "https://example.test" }
                val state = GeneratedUiState(client, "tok-a", root, GeneratedOfflineEntries(root.resolve("dir2")))
                state.refreshCenter()
                assertEquals(300, state.jobs.size)
                assertEquals("e1", state.jobsNextBefore)
                assertEquals(0, state.loadOlderJobs())
                assertEquals(300, state.jobs.size)
                assertNull(state.jobsNextBefore)
                assertFalse(state.hasMoreJobs)
                assertNull(state.loadOlderJobsError)
                assertNull(state.notice)
                state.retire()
            }
            assertEquals(
                listOf("GET /api/generated-apps", "GET /api/app-drafts", "GET /api/app-drafts?before=e1"),
                exactCalls,
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun roleFilterWithEmptyFirstPageStillAllowsPagingAndNeverLeaksOtherRoles() = runBlocking {
        val root = Files.createTempDirectory("gen-jobs-role-filter").toFile()
        val methods = mutableListOf<HttpMethod>()
        try {
            HttpClient(MockEngine { req ->
                methods += req.method
                when (req.url.encodedPath) {
                    "/api/generated-apps" -> respond("""{"apps":[]}""", headers = jsonHeaders)
                    "/api/app-drafts" -> when (req.url.parameters["before"]) {
                        null -> respond(jobsBody((6..305).map { jobJson("j$it", botId = "abu") }), headers = jsonHeaders)
                        "j6" -> respond(
                            jobsBody(
                                listOf(
                                    jobJson("j1", botId = "abu"),
                                    jobJson("j2", botId = "leaf"),
                                    jobJson("j3", botId = "abu"),
                                    jobJson("j4", botId = "leaf"),
                                    jobJson("j5", botId = "abu"),
                                ),
                            ),
                            headers = jsonHeaders,
                        )
                        else -> error("unexpected before=${req.url.parameters["before"]}")
                    }
                    else -> error("unexpected ${req.url}")
                }
            }) { followRedirects = false }.use { http ->
                val client = GeneratedAppsClient(http) { "https://example.test" }
                val state = GeneratedUiState(client, "tok-role", root, GeneratedOfflineEntries(root.resolve("dir")))
                state.refreshCenter()

                // Page 1 has 0 matching records for "leaf", yet paging MUST stay available!
                assertTrue(state.visibleJobs("leaf").isEmpty())
                assertTrue(state.hasMoreJobs)
                assertTrue(state.canLoadOlderJobs)

                assertEquals(5, state.loadOlderJobs())
                assertEquals(listOf("j4", "j2"), state.visibleJobs("leaf").map { it.id })
                assertTrue(state.visibleJobs("leaf").all { it.botId == "leaf" })
                assertEquals(303, state.visibleJobs("abu").size)
                assertTrue(state.visibleJobs("abu").all { it.botId == "abu" })
                assertFalse(state.hasMoreJobs)
                state.retire()
            }
            assertTrue(methods.all { it == HttpMethod.Get })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun loadOlderFailurePreservesDataAndCursorRetriesWithDedupStopsNonAdvancingAndRefreshResets() = runBlocking {
        val root = Files.createTempDirectory("gen-jobs-retry-stop").toFile()
        var olderAttempt = 0
        val queries = mutableListOf<String?>()
        try {
            HttpClient(MockEngine { req ->
                assertEquals(HttpMethod.Get, req.method)
                when (req.url.encodedPath) {
                    "/api/generated-apps" -> respond("""{"apps":[]}""", headers = jsonHeaders)
                    "/api/app-drafts" -> {
                        val before = req.url.parameters["before"]
                        queries += before
                        when (before) {
                            null -> respond(jobsBody((301..600).map { jobJson("j$it") }), headers = jsonHeaders)
                            "j301" -> {
                                olderAttempt++
                                if (olderAttempt == 1) {
                                    respond("""{"error":"storage_unavailable"}""", HttpStatusCode.ServiceUnavailable, jsonHeaders)
                                } else {
                                    // 300 items overlapping j301 -> nextBefore is j2 from single page
                                    respond(jobsBody((2..301).map { jobJson("j$it") }), headers = jsonHeaders)
                                }
                            }
                            "j2" -> {
                                // Legacy server ignores ?before=j2 and returns the identical page with nextBefore=j2
                                respond(jobsBody((2..301).map { jobJson("j$it") }), headers = jsonHeaders)
                            }
                            else -> error("unexpected before=$before")
                        }
                    }
                    else -> error("unexpected ${req.url}")
                }
            }) { followRedirects = false }.use { http ->
                val client = GeneratedAppsClient(http) { "https://example.test" }
                val state = GeneratedUiState(client, "tok-retry", root, GeneratedOfflineEntries(root.resolve("dir")))
                state.refreshCenter()
                assertEquals(300, state.jobs.size)
                assertEquals("j301", state.jobsNextBefore)

                // Failure keeps existing jobs and original cursor.
                assertEquals(0, state.loadOlderJobs())
                assertEquals(300, state.jobs.size)
                assertEquals("j301", state.jobsNextBefore)
                assertTrue(state.hasMoreJobs)
                assertNotNull(state.loadOlderJobsError)
                assertNotNull(state.notice)

                // Retry uses same cursor, deduplicates j301, prepends j2..j300, advances cursor to j2.
                assertEquals(299, state.loadOlderJobs())
                assertNull(state.loadOlderJobsError)
                assertNull(state.notice)
                assertEquals((2..600).map { "j$it" }, state.jobs.map { it.id })
                assertEquals("j2", state.jobsNextBefore)

                // Old server returning identical non-advancing page stops pagination with no duplicates.
                assertEquals(0, state.loadOlderJobs())
                assertEquals((2..600).map { "j$it" }, state.jobs.map { it.id })
                assertNull(state.jobsNextBefore)
                assertFalse(state.hasMoreJobs)
                assertEquals(0, state.loadOlderJobs()) // No-op once cursor cleared.

                // Explicit refresh returns to latest page and fresh cursor.
                state.refreshCenter()
                assertEquals((301..600).map { "j$it" }, state.jobs.map { it.id })
                assertEquals("j301", state.jobsNextBefore)
                assertTrue(state.hasMoreJobs)
                state.retire()
            }
            assertEquals(listOf(null, "j301", "j301", "j2", null), queries)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun retiringIdentityDiscardsLateOlderPageAndUnauthorizedClearsPaginationState() = runBlocking {
        val root = Files.createTempDirectory("gen-jobs-identity").toFile()
        val olderEntered = CompletableDeferred<Unit>()
        val releaseOlder = CompletableDeferred<Unit>()
        var failUnauthorized = false
        val unauthorizedTokens = mutableListOf<String>()
        try {
            HttpClient(MockEngine { req ->
                assertEquals(HttpMethod.Get, req.method)
                when (req.url.encodedPath) {
                    "/api/generated-apps" -> respond("""{"apps":[]}""", headers = jsonHeaders)
                    "/api/app-drafts" -> when (req.url.parameters["before"]) {
                        null -> respond(jobsBody((6..305).map { jobJson("j$it") }), headers = jsonHeaders)
                        "j6" -> {
                            if (failUnauthorized) {
                                respond("""{"error":"unauthorized"}""", HttpStatusCode.Unauthorized, jsonHeaders)
                            } else {
                                olderEntered.complete(Unit)
                                releaseOlder.await()
                                respond(jobsBody((1..5).map { jobJson("j$it") }), headers = jsonHeaders)
                            }
                        }
                        else -> error("unexpected before=${req.url.parameters["before"]}")
                    }
                    else -> error("unexpected ${req.url}")
                }
            }) { followRedirects = false }.use { http ->
                val client = GeneratedAppsClient(http) { "https://example.test" }
                val first = GeneratedUiState(client, "tok-old", root, GeneratedOfflineEntries(root.resolve("dir1")))
                first.refreshCenter()
                val inFlight = async { first.loadOlderJobs() }
                olderEntered.await()
                first.retire()

                val second = GeneratedUiState(
                    client,
                    "tok-new",
                    root,
                    GeneratedOfflineEntries(root.resolve("dir2")),
                    onUnauthorized = { unauthorizedTokens += it },
                )
                releaseOlder.complete(Unit)
                assertFailsWith<CancellationException> { inFlight.await() }
                assertEquals(300, first.jobs.size)
                assertTrue(second.jobs.isEmpty())

                // 401 during loadOlderJobs clears jobs and cursor and reports unauthorized.
                second.refreshCenter()
                assertEquals(300, second.jobs.size)
                failUnauthorized = true
                assertEquals(0, second.loadOlderJobs())
                assertEquals(listOf("tok-new"), unauthorizedTokens)
                assertTrue(second.denial)
                assertTrue(second.jobs.isEmpty())
                assertNull(second.jobsNextBefore)
                assertFalse(second.hasMoreJobs)
                second.retire()
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
