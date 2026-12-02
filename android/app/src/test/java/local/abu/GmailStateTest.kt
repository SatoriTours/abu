package local.abu

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.formUrlEncode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import local.abu.data.GmailClient
import local.abu.data.GmailDisconnect
import local.abu.data.GmailException
import local.abu.data.GmailMessage
import local.abu.data.GmailPage
import local.abu.data.GmailStart
import local.abu.data.GmailStatus
import local.abu.data.GmailSummary
import local.abu.ui.model.AuthMode
import local.abu.ui.model.GmailService
import local.abu.ui.model.GmailState
import local.abu.ui.model.ClientGmailService
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GmailStateTest {

    private val base = "https://family.example.test"
    private val attemptRef = "a".repeat(43)
    private val validAuthUrl = "https://accounts.google.com/o/oauth2/v2/auth?" + listOf(
        "client_id" to "fake.apps.googleusercontent.com",
        "response_type" to "code",
        "redirect_uri" to "$base/oauth/gmail/callback",
        "scope" to "https://www.googleapis.com/auth/gmail.readonly",
        "access_type" to "offline",
        "prompt" to "consent select_account",
        "state" to attemptRef,
        "code_challenge" to attemptRef,
        "code_challenge_method" to "S256",
    ).formUrlEncode().replace("consent%20select_account", "consent+select_account")

    @Test
    fun devModeUnconfiguredAndCleartextBoundariesDoNotLeakOrHarmApp() = runBlocking {
        var requests = 0
        HttpClient(MockEngine {
            requests++
            respond("""{"state":"unconfigured"}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }) { followRedirects = false }.use { http ->
            var server = base
            val state = GmailState(
                service = ClientGmailService(GmailClient(http) { server }),
                openSystemBrowser = { error("browser must not open") },
            )

            // 1) Dev-token mode: strictly disabled, 0 HTTP calls.
            state.bindSession(server, "", "dev-token-1234567890", AuthMode.DEV_TOKEN)
            assertFalse(state.familyAccountEnabled)
            state.refreshStatus()
            assertEquals(0, requests)
            assertNull(state.status)

            // 2) Family account with unconfigured server: calm status, no error, no inbox fetch.
            state.bindSession(server, "alice", "tok_alice_0123456789abcdef", AuthMode.ACCOUNT)
            assertTrue(state.familyAccountEnabled)
            state.refreshStatus()
            assertEquals(1, requests)
            assertEquals("unconfigured", state.status?.state)
            assertNull(state.error)
            assertTrue(state.messages.isEmpty())

            // 3) Cleartext HTTP server: rejected locally by GmailClient before any network call.
            server = "http://family.example.test"
            state.bindSession(server, "alice", "tok_alice_0123456789abcdef", AuthMode.ACCOUNT)
            state.refreshStatus()
            assertEquals(1, requests) // Still 1! Zero cleartext transmission!
            assertContains(state.error.orEmpty(), "HTTPS")
        }
    }

    @Test
    fun startConfirmFlowValidatesUrlPreservesLeadingZerosHandlesInvalidCodeExpiryAndBusy() = runBlocking {
        val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
        var serverState = "disconnected"
        var serverEmail: String? = null
        var serverAttempt: String? = null
        var nextAuthUrl = validAuthUrl
        var confirmBehavior: String = "invalid_once_then_ok"
        var invalidHits = 0
        val confirmBodies = mutableListOf<String>()
        val openedUrls = mutableListOf<String>()

        HttpClient(MockEngine { req ->
            when (req.url.encodedPath) {
                "/api/gmail/status" -> {
                    val obj = buildJsonObject {
                        put("state", serverState)
                        serverEmail?.let { put("email", it) }
                        serverAttempt?.let { put("attemptId", it) }
                    }
                    respond(obj.toString(), HttpStatusCode.OK, jsonHeaders)
                }
                "/api/gmail/start" -> {
                    val body = Json.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject
                    val email = body.getValue("email").jsonPrimitive.content
                    if (nextAuthUrl == validAuthUrl) {
                        serverState = "authorizing"
                        serverEmail = email
                        serverAttempt = attemptRef
                    }
                    respond(
                        buildJsonObject {
                            put("attemptId", attemptRef)
                            put("authorizationUrl", nextAuthUrl)
                        }.toString(),
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                }
                "/api/gmail/confirm" -> {
                    val raw = req.body.toByteArray().decodeToString()
                    confirmBodies += raw
                    when (confirmBehavior) {
                        "invalid_once_then_ok" -> {
                            invalidHits++
                            if (invalidHits == 1) {
                                respond("""{"error":"invalid_browser_code"}""", HttpStatusCode.BadRequest, jsonHeaders)
                            } else {
                                serverState = "connected"
                                serverAttempt = null
                                respond("""{"state":"connected","email":"$serverEmail"}""", HttpStatusCode.OK, jsonHeaders)
                            }
                        }
                        "attempt_invalid" -> {
                            serverState = "disconnected"
                            serverEmail = null
                            serverAttempt = null
                            respond("""{"error":"attempt_invalid"}""", HttpStatusCode.Conflict, jsonHeaders)
                        }
                        "gmail_busy" -> {
                            respond("""{"error":"gmail_busy"}""", HttpStatusCode.Conflict, jsonHeaders)
                        }
                        "network_uncertain" -> {
                            throw IllegalStateException("socket dropped")
                        }
                        else -> error("unknown behavior")
                    }
                }
                "/api/gmail/cancel" -> {
                    serverState = "disconnected"
                    serverEmail = null
                    serverAttempt = null
                    respond("", HttpStatusCode.NoContent)
                }
                "/api/gmail/inbox" -> {
                    respond("""{"messages":[]}""", HttpStatusCode.OK, jsonHeaders)
                }
                else -> error("unexpected ${req.method} ${req.url.encodedPath}")
            }
        }) { followRedirects = false }.use { http ->
            val state = GmailState(
                service = ClientGmailService(GmailClient(http) { base }),
                openSystemBrowser = { url ->
                    openedUrls += url
                    true
                },
            )
            state.bindSession(base, "alice", "tok_alice_0123456789abcdef", AuthMode.ACCOUNT)
            state.refreshStatus()
            assertEquals("disconnected", state.status?.state)

            // Reject untrusted/spoofed authorizationUrl from backend -> browser NEVER opens!
            nextAuthUrl = validAuthUrl.replace("accounts.google.com/", "accounts.google.com.evil/")
            state.updateEmailInput("alice@example.test")
            assertFalse(state.startConnect())
            assertTrue(openedUrls.isEmpty())
            assertNotNull(state.error)

            // Valid authorizationUrl -> passed directly to system browser ONCE, never stored in state.
            nextAuthUrl = validAuthUrl
            assertTrue(state.startConnect())
            assertEquals(listOf(validAuthUrl), openedUrls)
            assertEquals("authorizing", state.status?.state)

            // User returns after Google callback -> awaiting_confirmation; code MUST NOT be auto-filled!
            serverState = "awaiting_confirmation"
            state.refreshStatus()
            assertEquals("awaiting_confirmation", state.status?.state)
            assertEquals("", state.browserCodeInput)
            assertFalse(state.canSubmitConfirm)
            // Unconfirmed state MUST NOT fetch inbox or open messages!
            assertFalse(state.loadInbox())
            assertFalse(state.openMessage("m1"))
            assertTrue(state.messages.isEmpty())

            // Full-width / wrong length rejected locally -> 0 confirm HTTP calls.
            state.updateBrowserCode("００１２３４５６")
            assertFalse(state.canSubmitConfirm)
            assertFalse(state.confirmConnect())
            assertTrue(confirmBodies.isEmpty())

            state.updateBrowserCode("0012345")
            assertFalse(state.canSubmitConfirm)
            assertFalse(state.confirmConnect())
            assertTrue(confirmBodies.isEmpty())

            // Valid 8 ASCII digits with leading zeros -> 1st attempt returns 400 invalid_browser_code (no auto-replay).
            state.updateBrowserCode("00123456")
            assertTrue(state.canSubmitConfirm)
            assertFalse(state.confirmConnect())
            assertEquals(1, confirmBodies.size)
            assertEquals("awaiting_confirmation", state.status?.state)
            assertContains(state.error.orEmpty(), "确认码")

            // Manual retry with exact leading-zero code succeeds & clears browserCodeInput immediately!
            state.updateBrowserCode("00123456")
            assertTrue(state.confirmConnect())
            assertEquals(2, confirmBodies.size)
            val sent = Json.parseToJsonElement(confirmBodies.last()).jsonObject
            assertEquals("00123456", sent.getValue("browserCode").jsonPrimitive.content)
            assertEquals(attemptRef, sent.getValue("attemptId").jsonPrimitive.content)
            assertEquals("alice@example.test", sent.getValue("email").jsonPrimitive.content)
            assertEquals("connected", state.status?.state)
            assertEquals("", state.browserCodeInput)

            // Test 3rd-error 409 attempt_invalid -> clears code, refreshes real status, 0 auto-replay.
            serverState = "awaiting_confirmation"
            serverEmail = "alice@example.test"
            serverAttempt = attemptRef
            state.refreshStatus()
            confirmBehavior = "attempt_invalid"
            state.updateBrowserCode("00999999")
            assertFalse(state.confirmConnect())
            assertEquals("", state.browserCodeInput)
            assertEquals("disconnected", state.status?.state)
            assertEquals(3, confirmBodies.size) // No auto-replay!

            // Test 409 gmail_busy -> NOT treated as success, 0 auto-replay.
            serverState = "awaiting_confirmation"
            serverEmail = "alice@example.test"
            serverAttempt = attemptRef
            state.refreshStatus()
            confirmBehavior = "gmail_busy"
            state.updateBrowserCode("00112233")
            assertFalse(state.confirmConnect())
            assertEquals("awaiting_confirmation", state.status?.state)
            assertEquals(4, confirmBodies.size)

            // Test uncertain network -> NOT treated as success, 0 auto-replay, does not silently swap code.
            confirmBehavior = "network_uncertain"
            state.updateBrowserCode("00112233")
            assertFalse(state.confirmConnect())
            assertEquals("awaiting_confirmation", state.status?.state)
            assertEquals(5, confirmBodies.size)
            assertContains(state.error.orEmpty(), "刷新状态")

            // Test cancelConnect() clears browserCodeInput and returns to disconnected!
            assertTrue(state.cancelConnect())
            assertEquals("", state.browserCodeInput)
            assertEquals("disconnected", state.status?.state)
        }
    }

    @Test
    fun inboxPaginationPlainTextDetailAndHonestDisconnectRevocation() = runBlocking {
        val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
        var disconnectOutcome = "unknown"
        val evilBody = "<script>alert(1)</script> **bold** [click](https://evil.invalid) https://evil.invalid"
        val calls = mutableListOf<String>()

        HttpClient(MockEngine { req ->
            calls += "${req.method.value} ${req.url.encodedPath}?${req.url.encodedQuery}"
            when (req.url.encodedPath) {
                "/api/gmail/status" -> respond(
                    """{"state":"connected","email":"alice@example.test"}""",
                    HttpStatusCode.OK,
                    jsonHeaders,
                )
                "/api/gmail/inbox" -> {
                    val pageToken = req.url.parameters["pageToken"]
                    if (pageToken == null) {
                        respond(
                            """{"messages":[{"id":"m1","from":"sender1@test","subject":"Subject 1","receivedAt":"2027-01-02T12:00:00Z","snippet":"Snippet 1"}],"nextPageToken":"page_2"}""",
                            HttpStatusCode.OK,
                            jsonHeaders,
                        )
                    } else {
                        assertEquals("page_2", pageToken)
                        respond(
                            """{"messages":[{"id":"m2","from":"sender2@test","subject":"Subject 2","receivedAt":"2027-01-01T12:00:00Z","snippet":"Snippet 2"}]}""",
                            HttpStatusCode.OK,
                            jsonHeaders,
                        )
                    }
                }
                "/api/gmail/messages/m1" -> respond(
                    buildJsonObject {
                        put("summary", buildJsonObject {
                            put("id", "m1")
                            put("from", "sender1@test")
                            put("subject", "Subject 1")
                            put("receivedAt", "2027-01-02T12:00:00Z")
                            put("snippet", "Snippet 1")
                        })
                        put("text", evilBody)
                        put("truncated", true)
                    }.toString(),
                    HttpStatusCode.OK,
                    jsonHeaders,
                )
                "/api/gmail/disconnect" -> respond(
                    """{"remoteRevocation":"$disconnectOutcome"}""",
                    HttpStatusCode.OK,
                    jsonHeaders,
                )
                else -> error("unexpected ${req.url}")
            }
        }) { followRedirects = false }.use { http ->
            val state = GmailState(
                service = ClientGmailService(GmailClient(http) { base }),
                openSystemBrowser = { false },
            )
            state.bindSession(base, "alice", "tok_alice_0123456789abcdef", AuthMode.ACCOUNT)
            state.refreshStatus()
            state.loadInbox()
            assertEquals(listOf("m1"), state.messages.map { it.id })
            assertTrue(state.hasMoreMessages)

            state.loadMoreInbox()
            assertEquals(listOf("m1", "m2"), state.messages.map { it.id })
            assertFalse(state.hasMoreMessages)

            // Open malicious email -> preserved verbatim as plain text, truncated flag preserved, 0 external calls.
            state.openMessage("m1")
            val detail = assertNotNull(state.selectedMessage)
            assertEquals(evilBody, detail.text)
            assertTrue(detail.truncated)

            // Disconnect with remoteRevocation = "unknown" -> clears local immediately, NEVER claims Google revoked!
            disconnectOutcome = "unknown"
            assertTrue(state.disconnect())
            assertTrue(state.messages.isEmpty())
            assertNull(state.selectedMessage)
            assertEquals("disconnected", state.status?.state)
            assertContains(state.notice.orEmpty(), "无法确认")
            assertFalse(state.notice.orEmpty().contains("已确认撤销"))

            // Disconnect with remoteRevocation = "confirmed" -> reports confirmed revocation accurately.
            state.refreshStatus()
            disconnectOutcome = "confirmed"
            assertTrue(state.disconnect())
            assertContains(state.notice.orEmpty(), "已确认撤销")

            // Verify zero non-Abu requests ever occurred.
            assertTrue(calls.none { it.contains("evil.invalid") })
        }
    }

    @Test
    fun leaveClearsCodeAndIdentitySwitchIgnoresLateResponsesAndHandles401() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var fail401 = false
        val unauthorizedTokens = mutableListOf<String>()

        val fakeService = object : GmailService {
            override suspend fun status(token: String): GmailStatus {
                if (fail401) throw GmailException("unauthorized", 401)
                gate.await()
                return GmailStatus("connected", "alice@example.test", null)
            }
            override suspend fun start(token: String, email: String): GmailStart = error("unused")
            override suspend fun confirm(token: String, attemptId: String, email: String, browserCode: String): GmailStatus = error("unused")
            override suspend fun cancel(token: String, attemptId: String) = Unit
            override suspend fun inbox(token: String, pageToken: String?): GmailPage =
                GmailPage(listOf(GmailSummary("m1", "a@b", "secret", "2027-01-01T00:00:00Z", "alice-private")), null)
            override suspend fun message(token: String, id: String): GmailMessage = error("unused")
            override suspend fun disconnect(token: String): GmailDisconnect = GmailDisconnect("confirmed")
        }

        val state = GmailState(
            service = fakeService,
            openSystemBrowser = { false },
            onUnauthorized = { unauthorizedTokens += it },
        )

        // Bind Alice, type confirmation code, leave board -> code cleared immediately!
        state.bindSession(base, "alice", "tok_alice_0123456789abcdef", AuthMode.ACCOUNT)
        state.updateBrowserCode("00887766")
        state.onBoardClosed()
        assertEquals("", state.browserCodeInput)

        // Start in-flight status read for Alice, then switch to Bob before it returns!
        val inflight = async { state.refreshStatus() }
        yield()
        state.bindSession(base, "bob", "tok_bob_9876543210fedcba", AuthMode.ACCOUNT)
        gate.complete(Unit)
        inflight.await()

        // Bob MUST NOT receive Alice's late status or email!
        assertNull(state.status)
        assertTrue(state.messages.isEmpty())

        // 401 unauthorized clears state and notifies AuthController with exact failing token!
        fail401 = true
        state.refreshStatus()
        assertEquals(listOf("tok_bob_9876543210fedcba"), unauthorizedTokens)
        assertNull(state.status)
    }

    @Test
    fun inFlightMessageDetailIsInvalidatedByPauseCloseAndBackWithoutClobberingNewForegroundRead() = runBlocking {
        val m1Gate = CompletableDeferred<Unit>()
        val m2Gate = CompletableDeferred<Unit>()
        val m3Gate = CompletableDeferred<Unit>()
        val m4Gate = CompletableDeferred<Unit>()
        var failM3 = false

        val fakeService = object : GmailService {
            override suspend fun status(token: String) = GmailStatus("connected", "alice@example.test", null)
            override suspend fun start(token: String, email: String): GmailStart = error("unused")
            override suspend fun confirm(token: String, attemptId: String, email: String, browserCode: String): GmailStatus = error("unused")
            override suspend fun cancel(token: String, attemptId: String) = Unit
            override suspend fun inbox(token: String, pageToken: String?) = GmailPage(
                listOf(
                    GmailSummary("m1", "a@test", "Secret 1", "2027-01-01T00:00:00Z", "s1"),
                    GmailSummary("m2", "b@test", "Fresh 2", "2027-01-02T00:00:00Z", "s2"),
                    GmailSummary("m3", "c@test", "Err 3", "2027-01-03T00:00:00Z", "s3"),
                    GmailSummary("m4", "d@test", "Back 4", "2027-01-04T00:00:00Z", "s4"),
                ),
                null,
            )
            override suspend fun message(token: String, id: String): GmailMessage = when (id) {
                "m1" -> {
                    m1Gate.await()
                    GmailMessage(GmailSummary("m1", "a@test", "Secret 1", "2027-01-01T00:00:00Z", "s1"), "body-1", false)
                }
                "m2" -> {
                    m2Gate.await()
                    GmailMessage(GmailSummary("m2", "b@test", "Fresh 2", "2027-01-02T00:00:00Z", "s2"), "body-2", false)
                }
                "m3" -> {
                    m3Gate.await()
                    if (failM3) throw GmailException("gmail_unavailable", 503)
                    GmailMessage(GmailSummary("m3", "c@test", "Err 3", "2027-01-03T00:00:00Z", "s3"), "body-3", false)
                }
                "m4" -> {
                    m4Gate.await()
                    GmailMessage(GmailSummary("m4", "d@test", "Back 4", "2027-01-04T00:00:00Z", "s4"), "body-4", false)
                }
                else -> error("unexpected $id")
            }
            override suspend fun disconnect(token: String) = GmailDisconnect("confirmed")
        }

        val state = GmailState(service = fakeService, openSystemBrowser = { false })
        state.bindSession(base, "alice", "tok_alice_0123456789abcdef", AuthMode.ACCOUNT)
        assertTrue(state.refreshStatus())
        assertTrue(state.loadInbox())

        // 1) Exact verifier repro: open m1 -> ON_PAUSE -> same account resumes -> release m1 response!
        val pausedDetail = async { state.openMessage("m1") }
        yield()
        assertTrue(state.loadingMessage)
        state.onAppPaused()
        assertNull(state.selectedMessage)
        assertFalse(state.loadingMessage)

        // Release stale m1 response -> MUST return false and NEVER restore selectedMessage!
        m1Gate.complete(Unit)
        assertFalse(pausedDetail.await())
        assertNull(state.selectedMessage)
        assertFalse(state.loadingMessage)
        assertEquals("connected", state.status?.state)

        // 2) Close board while m3 is in flight (will fail with 503) -> reopen board -> click m2 in foreground ->
        //    stale m3 error & finally MUST NOT clear m2's loadingMessage or inject stale error!
        failM3 = true
        val closedDetail = async { state.openMessage("m3") }
        yield()
        assertTrue(state.loadingMessage)
        state.onBoardClosed()
        assertFalse(state.loadingMessage)
        assertNull(state.selectedMessage)

        // Foreground user explicitly opens m2 while old m3 is still in flight.
        val freshDetail = async { state.openMessage("m2") }
        yield()
        assertTrue(state.loadingMessage)

        // Stale m3 throws 503 and runs finally -> must NOT clear m2's loadingMessage or set error!
        m3Gate.complete(Unit)
        assertFalse(closedDetail.await())
        assertTrue(state.loadingMessage)
        assertNull(state.error)
        assertNull(state.selectedMessage)

        // Now m2 completes -> displays cleanly!
        m2Gate.complete(Unit)
        assertTrue(freshDetail.await())
        assertFalse(state.loadingMessage)
        assertEquals("body-2", state.selectedMessage?.text)

        // 3) Explicit closeMessage() while m4 is in flight also invalidates late response!
        state.closeMessage()
        val backDetail = async { state.openMessage("m4") }
        yield()
        state.closeMessage()
        m4Gate.complete(Unit)
        assertFalse(backDetail.await())
        assertNull(state.selectedMessage)
        assertFalse(state.loadingMessage)
    }
}
