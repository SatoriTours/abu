package local.abu.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.*

class AuthClientTest {
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

    @Test
    fun usernameNormalizationTrimsLowercasesAndEnforcesAsciiCharsetAndLength() {
        assertEquals("alice_01-home", normalizeAuthUsername("  Alice_01-Home  "))
        assertEquals("abc", normalizeAuthUsername("ABC"))
        assertEquals("a".repeat(32), normalizeAuthUsername("A".repeat(32)))

        assertNull(normalizeAuthUsername("ab"))
        assertNull(normalizeAuthUsername("a".repeat(33)))
        assertNull(normalizeAuthUsername("alice.bob"))
        assertNull(normalizeAuthUsername("alice bob"))
        assertNull(normalizeAuthUsername("阿布abc"))
        assertNull(normalizeAuthUsername("   "))
    }

    @Test
    fun passwordValidationCountsUtf8BytesAndDoesNotTrim() {
        assertTrue(isValidAuthPassword("12345678"))
        assertTrue(isValidAuthPassword("  pass  "))
        assertTrue(isValidAuthPassword("a".repeat(128)))
        assertTrue(isValidAuthPassword("密码密码")) // 12 UTF-8 bytes

        assertFalse(isValidAuthPassword("1234567"))
        assertFalse(isValidAuthPassword("a".repeat(129)))
        assertFalse(isValidAuthPassword("密".repeat(43))) // 129 UTF-8 bytes
    }

    @Test
    fun authClientRequiresRedirectsDisabled() {
        HttpClient(MockEngine { respond("", HttpStatusCode.OK) }).use { client ->
            assertFailsWith<IllegalArgumentException> { AuthClient(client) }
        }
    }

    @Test
    fun registerSendsNormalizedUsernameUntrimmedPasswordAndInviteCode() = runBlocking {
        var capturedPath = ""
        var capturedBody = ""
        HttpClient(MockEngine { request ->
            assertEquals(HttpMethod.Post, request.method)
            capturedPath = request.url.encodedPath
            capturedBody = request.body.toByteArray().decodeToString()
            respond(
                """{"token":"tok_register_0123456789abcdef0123456789","username":"alice_1"}""",
                HttpStatusCode.Created,
                jsonHeaders,
            )
        }) { followRedirects = false }.use { http ->
            val client = AuthClient(http) { "https://home.example.com" }
            val result = client.register(
                username = "  Alice_1 ",
                password = "  SecretPass  ",
                inviteCode = "  FAMILY-2026  ",
            )
            assertEquals("/api/auth/register", capturedPath)
            val payload = Json.parseToJsonElement(capturedBody).jsonObject
            assertEquals("alice_1", payload.getValue("username").jsonPrimitive.content)
            assertEquals("  SecretPass  ", payload.getValue("password").jsonPrimitive.content)
            assertEquals("FAMILY-2026", payload.getValue("inviteCode").jsonPrimitive.content)
            assertEquals("alice_1", result.username)
            assertEquals("tok_register_0123456789abcdef0123456789", result.token)
            assertFalse(result.toString().contains("tok_register_"))
        }
    }

    @Test
    fun registerMapsConflictForbiddenRateLimitAndBadRequest() = runBlocking {
        val cases = listOf(
            HttpStatusCode.Conflict to 409,
            HttpStatusCode.Forbidden to 403,
            HttpStatusCode.TooManyRequests to 429,
            HttpStatusCode.BadRequest to 400,
        )
        for ((status, expectedCode) in cases) {
            HttpClient(MockEngine {
                respond("""{"error":"err_$expectedCode"}""", status, jsonHeaders)
            }) { followRedirects = false }.use { http ->
                val error = assertFailsWith<AuthException> {
                    AuthClient(http).register("alice", "password123", "invite-1")
                }
                assertEquals(expectedCode, error.statusCode)
                assertTrue(error.message!!.isNotBlank())
            }
        }
    }

    @Test
    fun loginReturnsSessionOn200AndRejectsInvalidCredentialsAndRateLimit() = runBlocking {
        HttpClient(MockEngine { request ->
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("/api/auth/login", request.url.encodedPath)
            val payload = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            assertEquals("bob-2", payload.getValue("username").jsonPrimitive.content)
            assertEquals(" my pass ", payload.getValue("password").jsonPrimitive.content)
            respond(
                """{"token":"tok_login_0123456789abcdef0123456789ab","username":"bob-2"}""",
                HttpStatusCode.OK,
                jsonHeaders,
            )
        }) { followRedirects = false }.use { http ->
            val session = AuthClient(http).login(" Bob-2 ", " my pass ", overrideBaseUrl = "https://abu.local:8443/")
            assertEquals("bob-2", session.username)
            assertEquals("tok_login_0123456789abcdef0123456789ab", session.token)
        }

        HttpClient(MockEngine {
            respond("""{"error":"invalid_credentials"}""", HttpStatusCode.Unauthorized, jsonHeaders)
        }) { followRedirects = false }.use { http ->
            val err = assertFailsWith<AuthException> { AuthClient(http).login("bob-2", "wrongpass") }
            assertEquals(401, err.statusCode)
        }

        HttpClient(MockEngine {
            respond("""{"error":"rate_limited"}""", HttpStatusCode.TooManyRequests, jsonHeaders)
        }) { followRedirects = false }.use { http ->
            val err = assertFailsWith<AuthException> { AuthClient(http).login("bob-2", "wrongpass") }
            assertEquals(429, err.statusCode)
        }
    }

    @Test
    fun meUsesBearerAuthAndRejectsUnauthorizedOrMalformedPayload() = runBlocking {
        HttpClient(MockEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("/api/auth/me", request.url.encodedPath)
            assertEquals("Bearer tok_valid_123", request.headers[HttpHeaders.Authorization])
            respond("""{"username":"alice"}""", HttpStatusCode.OK, jsonHeaders)
        }) { followRedirects = false }.use { http ->
            assertEquals(AuthIdentity("alice"), AuthClient(http).me("tok_valid_123"))
        }

        HttpClient(MockEngine {
            respond("""{"error":"unauthorized"}""", HttpStatusCode.Unauthorized, jsonHeaders)
        }) { followRedirects = false }.use { http ->
            val err = assertFailsWith<AuthException> { AuthClient(http).me("tok_expired") }
            assertEquals(401, err.statusCode)
            assertEquals("unauthorized", err.code)
        }

        HttpClient(MockEngine {
            respond("""{"username":"INVALID USER!"}""", HttpStatusCode.OK, jsonHeaders)
        }) { followRedirects = false }.use { http ->
            val err = assertFailsWith<AuthException> { AuthClient(http).me("tok_valid_123") }
            assertEquals("invalid_response", err.code)
        }
    }

    @Test
    fun logoutSendsBearerWithNoBodyAndAccepts204OrReports401() = runBlocking {
        HttpClient(MockEngine { request ->
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("/api/auth/logout", request.url.encodedPath)
            assertEquals("Bearer tok_logout_1", request.headers[HttpHeaders.Authorization])
            assertTrue(request.body.toByteArray().isEmpty())
            respond("", HttpStatusCode.NoContent)
        }) { followRedirects = false }.use { http ->
            AuthClient(http).logout("tok_logout_1")
        }

        HttpClient(MockEngine {
            respond("""{"error":"unauthorized"}""", HttpStatusCode.Unauthorized, jsonHeaders)
        }) { followRedirects = false }.use { http ->
            val err = assertFailsWith<AuthException> { AuthClient(http).logout("tok_expired") }
            assertEquals(401, err.statusCode)
        }
    }

    @Test
    fun sessionManagementUsesBearerAndDoesNotReplayFailedPasswordChange() = runBlocking {
        var writes = 0
        val id = "s_" + "x".repeat(43)
        HttpClient(MockEngine { request ->
            assertEquals("Bearer account-token", request.headers[HttpHeaders.Authorization])
            when (request.method) {
                HttpMethod.Get -> {
                    assertEquals("/api/auth/sessions", request.url.encodedPath)
                    respond("""{"sessions":[{"id":"$id","current":true,"createdAt":"2026-01-01T00:00:00Z","expiresAt":"2026-02-01T00:00:00Z"}]}""", HttpStatusCode.OK, jsonHeaders)
                }
                HttpMethod.Delete -> {
                    assertEquals("/api/auth/sessions/$id", request.url.encodedPath)
                    respond("", HttpStatusCode.NoContent)
                }
                HttpMethod.Post -> {
                    writes++
                    assertEquals("/api/auth/password", request.url.encodedPath)
                    val payload = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    assertEquals(" oldpass ", payload.getValue("currentPassword").jsonPrimitive.content)
                    assertEquals(" newpass ", payload.getValue("newPassword").jsonPrimitive.content)
                    respond("""{"error":"invalid_credentials"}""", HttpStatusCode.Unauthorized, jsonHeaders)
                }
                else -> error("unexpected request")
            }
        }) { followRedirects = false }.use { http ->
            val auth = AuthClient(http)
            val session = auth.listSessions("account-token").single()
            assertTrue(session.current)
            assertEquals(id, session.id)
            auth.revokeSession("account-token", session.id)
            assertFailsWith<AuthException> { auth.revokeSession("account-token", "../logout") }
            val error = assertFailsWith<AuthException> { auth.changePassword("account-token", " oldpass ", " newpass ") }
            assertEquals("invalid_credentials", error.code)
            assertEquals(1, writes)
        }
    }

    @Test
    fun deletionAcceptsOnlyExplicitCompletedOrPendingReceipts() = runBlocking {
        for ((status, expected) in listOf(
            HttpStatusCode.NoContent to AccountDeletionResult.DELETED,
            HttpStatusCode.Accepted to AccountDeletionResult.PENDING,
            HttpStatusCode.OK to null,
            HttpStatusCode.ServiceUnavailable to null,
        )) {
            var calls = 0
            HttpClient(MockEngine { request ->
                calls++
                assertEquals(HttpMethod.Post, request.method)
                assertEquals("/api/auth/delete-account", request.url.encodedPath)
                assertEquals("Bearer member", request.headers[HttpHeaders.Authorization])
                val payload = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                assertEquals(" oldpass ", payload.getValue("currentPassword").jsonPrimitive.content)
                assertEquals("alice", payload.getValue("confirmUsername").jsonPrimitive.content)
                respond("", status)
            }) { followRedirects = false }.use { http ->
                val auth = AuthClient(http)
                if (expected == null) assertFailsWith<AuthException> { auth.deleteAccount("member", " oldpass ", "alice") }
                else assertEquals(expected, auth.deleteAccount("member", " oldpass ", "alice"))
                assertEquals(1, calls)
            }
        }
    }

    @Test
    fun unexpectedBodyIsNotAnAccountDeletionReceipt() = runBlocking {
        HttpClient(MockEngine { respond("<html>proxy</html>", HttpStatusCode.Accepted) }) {
            followRedirects = false
        }.use { http ->
            val failure = assertFailsWith<AuthException> { AuthClient(http).deleteAccount("member", "password", "alice") }
            assertEquals("invalid_response", failure.code)
        }
    }

    @Test
    fun cancellationIsRethrownAndNetworkErrorsMapToConnectionFailed() = runBlocking {
        HttpClient(MockEngine { throw CancellationException("cancelled") }) {
            followRedirects = false
        }.use { http ->
            assertFailsWith<CancellationException> { AuthClient(http).me("tok_1") }
        }

        HttpClient(MockEngine { throw IllegalStateException("offline") }) {
            followRedirects = false
        }.use { http ->
            val err = assertFailsWith<AuthException> { AuthClient(http).login("alice", "password123") }
            assertEquals("connection_failed", err.code)
        }
    }
}
