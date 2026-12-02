package local.abu.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.*

class GeneratedAppsClientTest {
    @Test fun olderJobsUseOneExplicitGetWithTheFirstIdOfAFullPage() = runBlocking {
        var requests = 0
        HttpClient(MockEngine { req ->
            assertEquals(HttpMethod.Get, req.method)
            assertEquals("Bearer account", req.headers[HttpHeaders.Authorization])
            assertEquals("/api/app-drafts", req.url.encodedPath)
            val rows = when (requests++) {
                0 -> {
                    assertTrue(req.url.parameters.isEmpty())
                    (1..300).joinToString(",") {
                        """{"id":"j$it","botId":"abu","appId":"gen-reader","kind":"draft","name":"n","status":"failed"}"""
                    }
                }
                1 -> {
                    assertEquals(listOf("j1"), req.url.parameters.getAll("before"))
                    ""
                }
                else -> error("implicit request")
            }
            respond("""{"modelConfigured":false,"jobs":[$rows]}""")
        }) { followRedirects = false }.use {
            val client = GeneratedAppsClient(it)
            val latest = client.jobs("account")
            assertEquals(1, requests)
            assertEquals("j1", latest.nextBefore)
            assertEquals("j300", latest.jobs.last().id)
            assertFailsWith<IllegalArgumentException> { client.jobsPage("account", "bad&scope=other") }
            val last = client.jobsPage("account", latest.nextBefore)
            assertTrue(last.jobs.isEmpty())
            assertNull(last.nextBefore)
            assertEquals(2, requests)
        }
    }

    @Test fun scopesPublicDataToNativeSessionAndClassifiesConflict() = runBlocking<Unit> {
        val root = "/api/generated-apps/gen-counter"
        HttpClient(MockEngine { req ->
            assertEquals("127.0.0.1", req.url.host)
            when (req.url.encodedPath) {
                "$root/session" -> {
                    assertEquals("Bearer dev", req.headers[HttpHeaders.Authorization])
                    respond("""{"appToken":"scoped","expiresAt":"2035-01-02T00:00:00Z"}""")
                }
                "$root/data" -> {
                    assertEquals("Bearer scoped", req.headers[HttpHeaders.Authorization])
                    if (req.method == HttpMethod.Get) respond("""{"revision":1,"document":{"value":2.5}}""")
                    else respond("""{"error":"revision_conflict"}""", HttpStatusCode.Conflict)
                }
                else -> error("wrong route")
            }
        }) { followRedirects = false }.use {
            val client = GeneratedAppsClient(it)
            val session = client.openSession("dev", "gen-counter")
            assertFalse(session.toString().contains("scoped"))
            assertEquals(1L, client.data(session).revision)
            val err = assertFailsWith<GeneratedAppsException> {
                client.write(session, GeneratedUpdate("m", 1, Json.parseToJsonElement("""{"value":2}""").jsonObject))
            }
            assertEquals("revision_conflict", err.code)
        }
    }

    @Test fun strictGeneratedDocumentsRejectDuplicatesUnicodeAndUnboundedNumbers() {
        for (raw in listOf("""{"a":1,"a":2}""", """{"a":"\udfff"}""", """{"a":1e400}""",
            """{"a":9007199254740993}""", """{"a":9007199254740991.1}""", """{"a":[[[[[[[[0]]]]]]]]}""")) {
            assertFailsWith<IllegalArgumentException> { parseGeneratedDocument(raw) }
        }
        assertNotNull(parseGeneratedDocument("""{"a":[true,null,2.5,0.00001]}"""))
    }

    @Test fun watchDraftProgressParsesStrictPhasesAndStopsAtTerminal() = runBlocking<Unit> {
        val seen = mutableListOf<GeneratedDraftPhase>()
        val sse = buildString {
            append(": keepalive\n\n")
            append("data: {\"phase\":\"queued\"}\n\n")
            append("data: {\"phase\":\"waiting\"}\n\n")
            append("data: {\"phase\":\"receiving\"}\n\n")
            append("data: {\"phase\":\"validating\"}\n\n")
            append("data: {\"phase\":\"ready\"}\n\n")
            // Anything trailing after a terminal event must never be delivered.
            append("data: {\"phase\":\"failed\"}\n\n")
        }
        HttpClient(MockEngine { req ->
            assertEquals(HttpMethod.Get, req.method)
            assertEquals("/api/app-drafts/job-1/progress", req.url.encodedPath)
            assertEquals("Bearer dev", req.headers[HttpHeaders.Authorization])
            assertEquals(ContentType.Text.EventStream.toString(), req.headers[HttpHeaders.Accept])
            respond(sse, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream; charset=utf-8"))
        }) { followRedirects = false }.use {
            val outcome = GeneratedAppsClient(it).watchDraftProgress("dev", "job-1") { seen += it }
            assertEquals(DraftProgressStreamOutcome.TERMINAL, outcome)
            assertEquals(
                listOf(
                    GeneratedDraftPhase.QUEUED,
                    GeneratedDraftPhase.WAITING,
                    GeneratedDraftPhase.RECEIVING,
                    GeneratedDraftPhase.VALIDATING,
                    GeneratedDraftPhase.READY,
                ),
                seen,
            )
        }
    }

    @Test fun watchDraftProgressSupportsSkippedPhasesOldServersInvalidPayloadsAndAuth() = runBlocking<Unit> {
        // 1) Skipped intermediate phases + failed terminal.
        val skippedSeen = mutableListOf<GeneratedDraftPhase>()
        HttpClient(MockEngine {
            respond(
                "data: {\"phase\":\"waiting\"}\n\ndata: {\"phase\":\"failed\"}\n\n",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        }) { followRedirects = false }.use {
            val outcome = GeneratedAppsClient(it).watchDraftProgress("dev", "job-2") { skippedSeen += it }
            assertEquals(DraftProgressStreamOutcome.TERMINAL, outcome)
            assertEquals(listOf(GeneratedDraftPhase.WAITING, GeneratedDraftPhase.FAILED), skippedSeen)
        }

        // 2) Old server 404 / 405 / 501 / non-SSE content type -> UNSUPPORTED.
        for ((status, ct) in listOf(
            HttpStatusCode.NotFound to "application/json",
            HttpStatusCode.MethodNotAllowed to "text/plain",
            HttpStatusCode.NotImplemented to "text/plain",
            HttpStatusCode.OK to "text/html; charset=utf-8",
        )) {
            HttpClient(MockEngine {
                respond("""{"error":"generated_not_found"}""", status, headersOf(HttpHeaders.ContentType, ct))
            }) { followRedirects = false }.use {
                val outcome = GeneratedAppsClient(it).watchDraftProgress("dev", "job-old") {
                    fail("Unsupported response must not emit phases")
                }
                assertEquals(DraftProgressStreamOutcome.UNSUPPORTED, outcome, "Expected UNSUPPORTED for $status / $ct")
            }
        }

        // 3) Invalid payloads (extra fields, duplicate keys, unknown phase, unexpected EOF) -> DISCONNECTED.
        val badStreams = listOf(
            "data: {\"phase\":\"waiting\",\"percent\":50}\n\n",
            "data: {\"phase\":\"waiting\",\"token\":\"secret\"}\n\n",
            "data: {\"phase\":\"waiting\",\"phase\":\"ready\"}\n\n",
            "data: {\"phase\":\"streaming\"}\n\n",
            "data: not-json\n\n",
            "event: custom\ndata: {\"phase\":\"waiting\"}\n\n",
            "data: {\"phase\":\"receiving\"}\n\n",
        )
        for (stream in badStreams) {
            val delivered = mutableListOf<GeneratedDraftPhase>()
            HttpClient(MockEngine {
                respond(stream, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            }) { followRedirects = false }.use {
                val outcome = GeneratedAppsClient(it).watchDraftProgress("dev", "job-bad") { delivered += it }
                assertEquals(DraftProgressStreamOutcome.DISCONNECTED, outcome, "Expected DISCONNECTED for $stream")
            }
        }

        // 4) 401 unauthorized MUST propagate GeneratedAppsException("unauthorized", 401).
        HttpClient(MockEngine {
            respond("""{"error":"unauthorized"}""", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.ContentType, "application/json"))
        }) { followRedirects = false }.use {
            val err = assertFailsWith<GeneratedAppsException> {
                GeneratedAppsClient(it).watchDraftProgress("dev", "job-unauth") {}
            }
            assertEquals("unauthorized", err.code)
            assertEquals(401, err.statusCode)
        }
    }
}
