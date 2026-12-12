package local.abu.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import io.ktor.http.content.TextContent
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class BrowserClientTest {
    private fun jsonHeaders() = headersOf(HttpHeaders.ContentType, "application/json")

    @Test fun statusParsesIdentityAndSession() = runBlocking {
        HttpClient(MockEngine { request ->
            assertEquals("/api/browser", request.url.encodedPath)
            assertEquals("Bearer tok", request.headers[HttpHeaders.Authorization])
            respond(
                """{"enabled":true,"maxSteps":6,"identities":[{"id":"default","name":"默认","grants":["abu"],"session":{"identityId":"default","open":true,"generation":3,"holder":"manual","url":"https://app.example.org/","activeTask":"","queued":1,"temporary":false}}]}""",
                HttpStatusCode.OK, jsonHeaders(),
            )
        }).use { http ->
            val status = BrowserClient(http).status("tok")
            assertTrue(status.enabled)
            val identity = status.identities.single()
            assertEquals(listOf("abu"), identity.grants)
            assertEquals(3, identity.session?.generation)
            assertEquals("manual", identity.session?.holder)
            assertEquals(1, identity.session?.queued)
        }
    }

    @Test fun ensureBotIdentityUsesDedicatedEndpoint() = runBlocking {
        HttpClient(MockEngine { request ->
            assertEquals("/api/browser/identities/ensure", request.url.encodedPath)
            val body = (request.body as TextContent).text
            assertTrue(body.contains("\"botId\":\"abu\""))
            respond(
                """{"id":"bot-abu","name":"阿布 专属浏览器","grants":["abu"],"ownerBotId":"abu","revision":1}""",
                HttpStatusCode.OK, jsonHeaders(),
            )
        }).use { http ->
            val identity = BrowserClient(http).ensureBotIdentity("tok", "abu")
            assertEquals("bot-abu", identity.id)
            assertEquals("abu", identity.ownerBotId)
            assertEquals(1, identity.revision)
        }
    }

    @Test fun shareGrantSendsConfirmationAndRevision() = runBlocking {
        HttpClient(MockEngine { request ->
            assertEquals("/api/browser/identities/shared/grants", request.url.encodedPath)
            val body = (request.body as TextContent).text
            assertTrue(body.contains("\"confirmShare\":true"))
            assertTrue(body.contains("\"expectedRevision\":4"))
            respond(
                """{"id":"shared","name":"共享","grants":["abu","writer"],"revision":5}""",
                HttpStatusCode.OK, jsonHeaders(),
            )
        }).use { http ->
            val identity = BrowserClient(http).setGrant("tok", "shared", "writer", true, true, 4)
            assertTrue(identity.grants.contains("writer"))
            assertEquals(5, identity.revision)
        }
    }

    @Test fun grantSendsExplicitZeroRevision() = runBlocking {
        HttpClient(MockEngine { request ->
            val body = (request.body as TextContent).text
            assertTrue(body.contains("\"expectedRevision\":0"))
            assertTrue(body.contains("\"confirmShare\":true"))
            respond(
                """{"id":"legacy","name":"Legacy","grants":["writer"],"revision":1}""",
                HttpStatusCode.OK, jsonHeaders(),
            )
        }).use { http ->
            val identity = BrowserClient(http).setGrant("tok", "legacy", "writer", true, true, 0)
            assertEquals(1, identity.revision)
        }
    }

    @Test fun disabledStatusKeepsReason() = runBlocking {
        HttpClient(MockEngine { respond("""{"enabled":false,"reason":"browser_binary_missing","identities":[]}""", HttpStatusCode.OK, jsonHeaders()) }).use { http ->
            val status = BrowserClient(http).status("tok")
            assertFalse(status.enabled)
            assertEquals("browser_binary_missing", status.reason)
        }
    }

    @Test fun staleGenerationIsReportedAsItsOwnCode() = runBlocking {
        HttpClient(MockEngine { respond("""{"error":"stale_generation"}""", HttpStatusCode.Conflict, jsonHeaders()) }).use { http ->
            val failure = assertFailsWith<BrowserException> {
                BrowserClient(http).input("tok", "default", 2, "control", BrowserInput("type", text = "hi"))
            }
            assertEquals("stale_generation", failure.code)
            assertEquals(409, failure.statusCode)
        }
    }

    @Test fun inputCarriesGenerationControlTokenAndAction() = runBlocking {
        HttpClient(MockEngine { request ->
            assertEquals("/api/browser/identities/default/input", request.url.encodedPath)
            val body = (request.body as TextContent).text
            assertTrue(body.contains("\"generation\":4"))
            assertTrue(body.contains("\"token\":\"control\""))
            assertTrue(body.contains("\"action\":\"tap\""))
            respond(
                """{"identityId":"default","open":true,"generation":4,"holder":"manual","url":"https://app.example.org/","queued":0,"temporary":false,"token":"fresh"}""",
                HttpStatusCode.OK, jsonHeaders(),
            )
        }).use { http ->
            val session = BrowserClient(http).input("tok", "default", 4, "control", BrowserInput("tap", x = 12, y = 34))
            assertEquals("fresh", session.token)
            assertEquals(4, session.generation)
        }
    }

    @Test fun screenRequiresJpegAndReturnsBytes() = runBlocking {
        val raw = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
        HttpClient(MockEngine { request ->
            assertEquals("/api/browser/identities/default/screen", request.url.encodedPath)
            assertEquals("7", request.url.parameters["generation"])
            respond(ByteReadChannel(raw), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/jpeg"))
        }).use { http ->
            assertContentEquals(raw, BrowserClient(http).screen("tok", "default", 7, "control"))
        }
    }

    @Test fun screenRejectsNonJpegContent() = runBlocking {
        HttpClient(MockEngine { respond(ByteReadChannel("<html>"), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html")) }).use { http ->
            val failure = assertFailsWith<BrowserException> { BrowserClient(http).screen("tok", "default", 1, "control") }
            assertEquals("invalid_response", failure.code)
        }
    }

    @Test fun googleTaskSendsReadOnlyKind() = runBlocking {
        HttpClient(MockEngine { request ->
            val body = (request.body as TextContent).text
            assertTrue(body.contains("\"kind\":\"google_first_result\""))
            assertTrue(body.contains("\"content\":\"site:iana.org\""))
            respond(
                """{"id":"g1","identityId":"default","botId":"abu","content":"site:iana.org","kind":"google_first_result","status":"queued","createdAt":"now","updatedAt":"now"}""",
                HttpStatusCode.Created, jsonHeaders(),
            )
        }).use { http ->
            val task = BrowserClient(http).createTask("tok", "default", "g1", "abu", "site:iana.org", kind = "google_first_result")
            assertEquals("queued", task.status)
        }
    }

    @Test fun publicPageReadSendsPostWithKindUrlAndSession() = runBlocking {
        var calls = 0
        HttpClient(MockEngine { request ->
            calls++
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("/api/browser/identities/default/tasks", request.url.encodedPath)
            val body = (request.body as TextContent).text
            assertTrue(body.contains("\"id\":\"p1\""))
            assertTrue(body.contains("\"kind\":\"public_page_read\""))
            assertTrue(body.contains("\"content\":\"https://www.iana.org/help/example-domains\""))
            assertTrue(body.contains("\"sessionId\":\"session-1\""))
            respond(
                """{"id":"p1","identityId":"default","botId":"abu","content":"https://www.iana.org/help/example-domains","kind":"public_page_read","sessionId":"session-1","status":"queued","createdAt":"now","updatedAt":"now"}""",
                HttpStatusCode.Created, jsonHeaders(),
            )
        }).use { http ->
            val task = BrowserClient(http).createTask(
                "tok", "default", "p1", "abu",
                "https://www.iana.org/help/example-domains", "session-1", "public_page_read",
            )
            assertEquals("p1", task.id)
            assertEquals("public_page_read", task.kind)
            assertEquals("https://www.iana.org/help/example-domains", task.content)
            assertEquals("queued", task.status)
        }
        assertEquals(1, calls)
    }

    @Test fun defaultTaskStillSendsPostWithoutKind() = runBlocking {
        HttpClient(MockEngine { request ->
            assertEquals(HttpMethod.Post, request.method)
            val body = (request.body as TextContent).text
            assertFalse(body.contains("\"kind\""))
            assertTrue(body.contains("\"content\":\"read page\""))
            respond(
                """{"id":"d1","identityId":"default","botId":"abu","content":"read page","status":"queued","createdAt":"now","updatedAt":"now"}""",
                HttpStatusCode.Created, jsonHeaders(),
            )
        }).use { http ->
            val task = BrowserClient(http).createTask("tok", "default", "d1", "abu", "read page")
            assertEquals("", task.kind)
            assertEquals("queued", task.status)
        }
    }

    @Test fun unknownTaskKindIsRejectedBeforeNetwork() = runBlocking {
        var calls = 0
        HttpClient(MockEngine { _ ->
            calls++
            respond("{}", HttpStatusCode.InternalServerError, jsonHeaders())
        }).use { http ->
            val failure = assertFailsWith<IllegalArgumentException> {
                BrowserClient(http).createTask("tok", "default", "u1", "abu", "https://app.example.org/", kind = "unknown_kind")
            }
            assertEquals("invalid task kind", failure.message)
        }
        assertEquals(0, calls)
    }

    @Test fun taskListExposesQueuePosition() = runBlocking {
        HttpClient(MockEngine { respond(
            """{"tasks":[{"id":"t1","identityId":"default","botId":"abu","content":"site:iana.org","kind":"google_first_result","stage":"google_search_verification","status":"waiting_handover","queuePosition":2,"createdAt":"now","updatedAt":"now"}]}""",
            HttpStatusCode.OK, jsonHeaders(),
        ) }).use { http ->
            val task = BrowserClient(http).listTasks("tok", "default").single()
            assertEquals("waiting_handover", task.status)
            assertEquals("google_first_result", task.kind)
            assertEquals("google_search_verification", task.stage)
            assertEquals(2, task.queuePosition)
        }
    }

    @Test fun unknownErrorIsNotEchoedAsACode() = runBlocking {
        HttpClient(MockEngine { respond("""{"error":"internal secret detail"}""", HttpStatusCode.BadGateway, jsonHeaders()) }).use { http ->
            val failure = assertFailsWith<BrowserException> { BrowserClient(http).status("tok") }
            assertEquals("http_error", failure.code)
        }
    }
}
