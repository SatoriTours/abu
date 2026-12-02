package local.abu

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import local.abu.data.AccountDeletionResult
import local.abu.data.AuthClient
import local.abu.data.AuthException
import local.abu.data.AuthIdentity
import local.abu.data.AuthSessionInfo
import local.abu.data.AuthSessionResult
import local.abu.data.HealthResult
import local.abu.ui.model.AuthController
import local.abu.ui.model.AuthMode
import local.abu.ui.model.AuthService
import local.abu.ui.model.AuthTab
import local.abu.ui.model.ClientAuthService
import local.abu.ui.model.ConnectionPreference
import local.abu.ui.model.InMemoryConnectionStorage
import local.abu.ui.model.PendingCollaborationStart
import local.abu.ui.model.PendingCollaborationStore
import local.abu.ui.model.PendingMemoryCreate
import local.abu.ui.model.PendingMemoryStore
import local.abu.ui.model.PendingSend
import local.abu.ui.model.PendingSendStore
import local.abu.ui.model.SessionPhase
import local.abu.ui.model.formatSessionTimestamp
import local.abu.ui.model.purgeAccountPendingStores
import java.time.ZoneOffset
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AccountSecurityTest {

    private class FakeSecurityAuthService : AuthService {
        var registerHandler: suspend (String, String, String, String) -> AuthSessionResult =
            { u, _, _, _ -> AuthSessionResult("tok_reg_${u}_0123456789abcdef", u) }
        var loginHandler: suspend (String, String, String) -> AuthSessionResult =
            { u, _, _ -> AuthSessionResult("tok_login_${u}_0123456789abcdef", u) }
        var meHandler: suspend (String, String) -> AuthIdentity =
            { _, _ -> AuthIdentity("alice") }
        var logoutHandler: suspend (String, String) -> Unit = { _, _ -> }
        var changePasswordHandler: suspend (String, String, String, String) -> Unit = { _, _, _, _ -> }
        var listSessionsHandler: suspend (String, String) -> List<AuthSessionInfo> = { _, _ -> emptyList() }
        var revokeSessionHandler: suspend (String, String, String) -> Unit = { _, _, _ -> }
        var deleteAccountHandler: suspend (String, String, String, String) -> AccountDeletionResult =
            { _, _, _, _ -> AccountDeletionResult.DELETED }

        val logoutCalls = mutableListOf<Pair<String, String>>()
        val changePasswordCalls = mutableListOf<List<String>>()
        val listSessionsCalls = mutableListOf<Pair<String, String>>()
        val revokeSessionCalls = mutableListOf<Triple<String, String, String>>()
        val deleteAccountCalls = mutableListOf<List<String>>()

        override suspend fun register(username: String, password: String, inviteCode: String, baseUrl: String) =
            registerHandler(username, password, inviteCode, baseUrl)

        override suspend fun login(username: String, password: String, baseUrl: String) =
            loginHandler(username, password, baseUrl)

        override suspend fun me(token: String, baseUrl: String) = meHandler(token, baseUrl)

        override suspend fun logout(token: String, baseUrl: String) {
            logoutCalls += token to baseUrl
            logoutHandler(token, baseUrl)
        }

        override suspend fun changePassword(
            token: String,
            currentPassword: String,
            newPassword: String,
            baseUrl: String,
        ) {
            changePasswordCalls += listOf(token, currentPassword, newPassword, baseUrl)
            changePasswordHandler(token, currentPassword, newPassword, baseUrl)
        }

        override suspend fun listSessions(token: String, baseUrl: String): List<AuthSessionInfo> {
            listSessionsCalls += token to baseUrl
            return listSessionsHandler(token, baseUrl)
        }

        override suspend fun revokeSession(token: String, sessionId: String, baseUrl: String) {
            revokeSessionCalls += Triple(token, sessionId, baseUrl)
            revokeSessionHandler(token, sessionId, baseUrl)
        }

        override suspend fun deleteAccount(
            token: String,
            currentPassword: String,
            confirmUsername: String,
            baseUrl: String,
        ): AccountDeletionResult {
            deleteAccountCalls += listOf(token, currentPassword, confirmUsername, baseUrl)
            return deleteAccountHandler(token, currentPassword, confirmUsername, baseUrl)
        }
    }

    private suspend fun loginAccount(
        auth: AuthController,
        url: String = "https://home.example.com",
        username: String = "alice",
        password: String = "alicepass123",
    ) {
        auth.updateServerUrlInput(url)
        auth.updateUsernameInput(username)
        auth.updatePasswordInput(password)
        auth.submitLogin()
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
        assertEquals(AuthMode.ACCOUNT, auth.authMode)
    }

    @Test
    fun devModeDisablesAccountSecurityAndNeverCallsService() = runTest {
        val storage = InMemoryConnectionStorage()
        val service = FakeSecurityAuthService()
        val auth = AuthController(
            connection = ConnectionPreference(storage, allowCleartext = true),
            service = service,
            checkHealth = { HealthResult.Connected },
        )
        auth.updateServerUrlInput("http://127.0.0.1:8080")
        auth.updateDevTokenInput("d".repeat(32))
        assertTrue(auth.applyDevToken())
        assertEquals(AuthMode.DEV_TOKEN, auth.authMode)
        assertFalse(auth.canManageFamilyAccount)

        auth.loadSessions()
        auth.updateCurrentPasswordInput("oldpass123")
        auth.updateNewPasswordInput("newpass123")
        auth.updateConfirmNewPasswordInput("newpass123")
        assertFalse(auth.requestPasswordChangeConfirmation())
        assertFalse(auth.submitChangePassword())
        assertFalse(
            auth.revokeSession(
                AuthSessionInfo("s_1", true, "2026-12-01T00:00:00Z", "2027-01-01T00:00:00Z"),
            ),
        )
        auth.updateDeleteConfirmUsernameInput("alice")
        auth.updateDeletePasswordInput("oldpass123")
        assertFalse(auth.canConfirmDeleteAccount)
        assertNull(auth.submitDeleteAccount())

        assertTrue(service.listSessionsCalls.isEmpty())
        assertTrue(service.changePasswordCalls.isEmpty())
        assertTrue(service.revokeSessionCalls.isEmpty())
        assertTrue(service.deleteAccountCalls.isEmpty())
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
    }

    @Test
    fun changePasswordValidatesLocallySendsUntrimmedPasswordsAndClearsSessionWithoutLogout() = runTest {
        val storage = InMemoryConnectionStorage()
        val service = FakeSecurityAuthService()
        val cleared = mutableListOf<Pair<String, String>>()
        val auth = AuthController(
            connection = ConnectionPreference(storage, allowCleartext = false),
            service = service,
            checkHealth = { HealthResult.Connected },
            onClearSession = { url, tok -> cleared += url to tok },
        )
        loginAccount(auth)
        val aliceToken = auth.token
        assertTrue(auth.canManageFamilyAccount)

        // Local validation rejects missing/short/mismatched/identical passwords without hitting network.
        assertFalse(auth.requestPasswordChangeConfirmation())
        assertNotNull(auth.passwordChangeError)

        auth.updateCurrentPasswordInput("  old pass  ")
        auth.updateNewPasswordInput("short")
        auth.updateConfirmNewPasswordInput("short")
        assertFalse(auth.requestPasswordChangeConfirmation())
        assertNotNull(auth.passwordChangeError)

        auth.updateNewPasswordInput("  new pass  ")
        auth.updateConfirmNewPasswordInput("  different  ")
        assertFalse(auth.requestPasswordChangeConfirmation())
        assertNotNull(auth.passwordChangeError)

        auth.updateNewPasswordInput("  old pass  ")
        auth.updateConfirmNewPasswordInput("  old pass  ")
        assertFalse(auth.requestPasswordChangeConfirmation())
        assertNotNull(auth.passwordChangeError)
        assertTrue(service.changePasswordCalls.isEmpty())

        // Valid untrimmed passwords pass confirmation and succeed.
        auth.updateNewPasswordInput("  new pass  ")
        auth.updateConfirmNewPasswordInput("  new pass  ")
        assertTrue(auth.requestPasswordChangeConfirmation())
        assertTrue(auth.passwordChangeConfirmPending)
        assertNull(auth.passwordChangeError)

        assertTrue(auth.submitChangePassword())
        assertEquals(
            listOf(listOf(aliceToken, "  old pass  ", "  new pass  ", "https://home.example.com")),
            service.changePasswordCalls,
        )
        // Must NOT call POST /api/auth/logout for an already-invalidated token.
        assertTrue(service.logoutCalls.isEmpty())
        assertEquals(SessionPhase.UNAUTHENTICATED, auth.phase)
        assertEquals(AuthTab.LOGIN, auth.authTab)
        assertEquals("alice", auth.usernameInput)
        assertEquals("https://home.example.com", auth.serverUrlInput)
        assertEquals("", storage.load().token)
        assertEquals(listOf("https://home.example.com" to aliceToken), cleared)
        assertTrue(auth.sessionNotice?.contains("密码") == true)

        // All sensitive password fields cleared in memory.
        assertEquals("", auth.currentPasswordInput)
        assertEquals("", auth.newPasswordInput)
        assertEquals("", auth.confirmNewPasswordInput)
        assertEquals("", auth.passwordInput)
        assertFalse(auth.passwordChangeConfirmPending)
    }

    @Test
    fun changePasswordErrorsKeepSessionOnInvalidCredentials429404NetworkAndExpireOnUnauthorized() = runTest {
        val storage = InMemoryConnectionStorage()
        val service = FakeSecurityAuthService()
        val cleared = mutableListOf<Pair<String, String>>()
        val auth = AuthController(
            connection = ConnectionPreference(storage, allowCleartext = false),
            service = service,
            checkHealth = { HealthResult.Connected },
            onClearSession = { url, tok -> cleared += url to tok },
        )
        loginAccount(auth)
        val aliceToken = auth.token

        fun fillPasswords() {
            auth.updateCurrentPasswordInput("wrongpass123")
            auth.updateNewPasswordInput("newpass1234")
            auth.updateConfirmNewPasswordInput("newpass1234")
        }

        // 1) 401 invalid_credentials must NOT log out.
        fillPasswords()
        service.changePasswordHandler = { _, _, _, _ ->
            throw AuthException("当前密码不正确", "invalid_credentials", 401)
        }
        assertFalse(auth.submitChangePassword())
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
        assertEquals(aliceToken, storage.load().token)
        assertTrue(cleared.isEmpty())
        assertTrue(auth.passwordChangeError?.contains("当前密码") == true)
        assertEquals(1, service.changePasswordCalls.size)

        // 2) 429 rate_limited: honest message, no auto-replay.
        fillPasswords()
        service.changePasswordHandler = { _, _, _, _ ->
            throw AuthException("请求过于频繁", "rate_limited", 429)
        }
        assertFalse(auth.submitChangePassword())
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
        assertTrue(auth.passwordChangeError?.contains("频繁") == true)
        assertEquals(2, service.changePasswordCalls.size)

        // 3) 404 auth_unavailable: honest message, no auto-replay.
        fillPasswords()
        service.changePasswordHandler = { _, _, _, _ ->
            throw AuthException("未启用", "auth_unavailable", 404)
        }
        assertFalse(auth.submitChangePassword())
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
        assertTrue(auth.passwordChangeError?.contains("不支持") == true)
        assertEquals(3, service.changePasswordCalls.size)

        // 4) Network uncertain: honest message, no auto-replay.
        fillPasswords()
        service.changePasswordHandler = { _, _, _, _ ->
            throw AuthException("无法连接服务器", "connection_failed")
        }
        assertFalse(auth.submitChangePassword())
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
        assertTrue(auth.passwordChangeError?.contains("无法确认") == true)
        assertEquals(4, service.changePasswordCalls.size)

        // 5) 401 unauthorized: session expired -> clears login, clears secrets, no logout POST.
        fillPasswords()
        service.changePasswordHandler = { _, _, _, _ ->
            throw AuthException("登录已失效，请重新登录", "unauthorized", 401)
        }
        assertFalse(auth.submitChangePassword())
        assertEquals(SessionPhase.UNAUTHENTICATED, auth.phase)
        assertEquals("", storage.load().token)
        assertEquals(listOf("https://home.example.com" to aliceToken), cleared)
        assertTrue(service.logoutCalls.isEmpty())
        assertEquals("", auth.currentPasswordInput)
        assertEquals("", auth.newPasswordInput)
        assertEquals("", auth.confirmNewPasswordInput)
    }

    @Test
    fun listAndRevokeSessionsShowsCurrentFirstKeepsLocalOnOtherAndClearsOnCurrentWithoutLogout() = runTest {
        val storage = InMemoryConnectionStorage()
        val service = FakeSecurityAuthService()
        val cleared = mutableListOf<Pair<String, String>>()
        val auth = AuthController(
            connection = ConnectionPreference(storage, allowCleartext = false),
            service = service,
            checkHealth = { HealthResult.Connected },
            onClearSession = { url, tok -> cleared += url to tok },
        )
        loginAccount(auth)
        val aliceToken = auth.token

        val otherSession = AuthSessionInfo("s_other_001", false, "2026-12-01T10:00:00Z", "2027-01-01T10:00:00Z")
        val currentSession = AuthSessionInfo("s_curr_002", true, "2026-12-02T08:00:00+08:00", "2027-01-02T08:00:00+08:00")
        service.listSessionsHandler = { _, _ -> listOf(otherSession, currentSession) }

        auth.loadSessions()
        assertTrue(auth.sessionsLoaded)
        assertNull(auth.sessionsError)
        assertEquals(listOf("s_curr_002", "s_other_001"), auth.sessions.map { it.id })
        assertTrue(auth.sessions.first().current)
        assertEquals("2026-12-01 10:00", formatSessionTimestamp(otherSession.createdAt, ZoneOffset.UTC))
        assertEquals("2026-12-02 00:00", formatSessionTimestamp(currentSession.createdAt, ZoneOffset.UTC))

        // 404 session_not_found / 429 / network errors on revoke stay logged in with honest messages.
        service.revokeSessionHandler = { _, _, _ ->
            throw AuthException("会话已失效", "session_not_found", 404)
        }
        assertFalse(auth.revokeSession(otherSession))
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
        assertTrue(auth.sessionsError?.contains("不存在或已失效") == true)

        service.revokeSessionHandler = { _, _, _ ->
            throw AuthException("请求过于频繁", "rate_limited", 429)
        }
        assertFalse(auth.revokeSession(otherSession))
        assertTrue(auth.sessionsError?.contains("频繁") == true)

        service.revokeSessionHandler = { _, _, _ ->
            throw AuthException("无法连接服务器", "connection_failed")
        }
        assertFalse(auth.revokeSession(otherSession))
        assertTrue(auth.sessionsError?.contains("无法确认") == true)
        assertEquals(3, service.revokeSessionCalls.size)

        // Revoking another session succeeds while keeping local session active.
        service.revokeSessionHandler = { _, _, _ -> }
        assertTrue(auth.revokeSession(otherSession))
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
        assertEquals(aliceToken, storage.load().token)
        assertTrue(cleared.isEmpty())
        assertEquals(listOf("s_curr_002"), auth.sessions.map { it.id })
        assertTrue(auth.sessionsNotice?.contains("已撤销") == true)

        // Revoking the current session clears local login and returns to login screen WITHOUT calling logout.
        assertTrue(auth.revokeSession(currentSession))
        assertTrue(service.logoutCalls.isEmpty())
        assertEquals(SessionPhase.UNAUTHENTICATED, auth.phase)
        assertEquals("", storage.load().token)
        assertEquals(listOf("https://home.example.com" to aliceToken), cleared)
        assertTrue(auth.sessions.isEmpty())
        assertTrue(auth.sessionNotice?.contains("当前登录") == true)
    }

    @Test
    fun deleteAccountRequiresManualUsernameHandlesDeletedAndPendingAndPurgesOnlyCurrentIdentityResiduals() = runTest {
        val tempRoot = createTempDirectory("abu-delete-account").toFile()
        try {
            val storage = InMemoryConnectionStorage()
            val service = FakeSecurityAuthService()
            val cleared = mutableListOf<Pair<String, String>>()
            val purged = mutableListOf<Triple<String, String, String>>()
            val auth = AuthController(
                connection = ConnectionPreference(storage, allowCleartext = false),
                service = service,
                checkHealth = { HealthResult.Connected },
                onClearSession = { url, tok -> cleared += url to tok },
                onPurgeAccountLocalData = { url, user, tok ->
                    purged += Triple(url, user, tok)
                    purgeAccountPendingStores(tempRoot, url, user, tok)
                },
            )

            // 1) DELETED path: verify manual confirmation, untrimmed password, explicit "已删除", and scoped cleanup.
            loginAccount(auth, username = "alice")
            val aliceToken = auth.token
            val serverUrl = auth.serverUrl

            // Populate pending stores for BOTH Alice and Bob on the same server.
            val aliceSend = PendingSendStore(tempRoot.resolve("chat-pending"), serverUrl, "alice", aliceToken)
            val aliceMemory = PendingMemoryStore(tempRoot.resolve("memory-pending"), serverUrl, "alice", aliceToken)
            val aliceCollab = PendingCollaborationStore(tempRoot.resolve("collaboration-pending"), serverUrl, "alice", aliceToken)
            aliceSend.replace("abu", "default", null, PendingSend("id-a", "Alice private pending"))
            aliceMemory.replace("abu", null, PendingMemoryCreate("mem-a", "Alice memory"))
            aliceCollab.replace("abu", "default", null, PendingCollaborationStart("col-a", "Alice task", 1))

            val bobSend = PendingSendStore(tempRoot.resolve("chat-pending"), serverUrl, "bob", "tok_bob_0123456789abcdef")
            bobSend.replace("abu", "default", null, PendingSend("id-b", "Bob private pending"))

            // Confirmation username MUST start empty (never auto-filled).
            assertEquals("", auth.deleteConfirmUsernameInput)
            assertFalse(auth.canConfirmDeleteAccount)

            // Wrong confirmation username, whitespace, or case mismatch fails locally without calling API.
            for (badConfirm in listOf("bob", "  Alice  ", "Alice", " alice", "alice ")) {
                auth.updateDeleteConfirmUsernameInput(badConfirm)
                assertEquals(badConfirm, auth.deleteConfirmUsernameInput)
                auth.updateDeletePasswordInput("  alice pass  ")
                assertFalse(auth.canConfirmDeleteAccount)
                assertNull(auth.submitDeleteAccount())
                assertNotNull(auth.deleteAccountError)
                assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
                assertEquals(aliceToken, storage.load().token)
                assertEquals("Alice private pending", aliceSend.read("abu", "default")?.text)
            }
            assertTrue(service.deleteAccountCalls.isEmpty())
            assertTrue(purged.isEmpty())
            assertTrue(cleared.isEmpty())

            // Exact character-for-character username + untrimmed password succeeds with DELETED.
            auth.updateDeleteConfirmUsernameInput("alice")
            assertTrue(auth.canConfirmDeleteAccount)
            service.deleteAccountHandler = { _, _, _, _ -> AccountDeletionResult.DELETED }
            assertEquals(AccountDeletionResult.DELETED, auth.submitDeleteAccount())

            assertEquals(
                listOf(listOf(aliceToken, "  alice pass  ", "alice", serverUrl)),
                service.deleteAccountCalls,
            )
            assertTrue(service.logoutCalls.isEmpty())
            assertEquals(SessionPhase.UNAUTHENTICATED, auth.phase)
            assertEquals("", storage.load().token)
            assertEquals("", auth.usernameInput)
            assertEquals("", auth.deleteConfirmUsernameInput)
            assertEquals("", auth.deletePasswordInput)
            assertTrue(auth.sessionNotice?.contains("已删除") == true)
            assertEquals(listOf(Triple(serverUrl, "alice", aliceToken)), purged)
            assertEquals(listOf(serverUrl to aliceToken), cleared)

            // Alice's pending residuals purged, Bob's untouched!
            assertNull(aliceSend.read("abu", "default"))
            assertNull(aliceMemory.read("abu"))
            assertNull(aliceCollab.read("abu", "default"))
            assertEquals("Bob private pending", bobSend.read("abu", "default")?.text)

            // 2) PENDING path: also exits & cleans up, but explicitly states accepted/cleaning rather than deleted.
            loginAccount(auth, username = "carol")
            val carolToken = auth.token
            auth.updateDeleteConfirmUsernameInput("carol")
            auth.updateDeletePasswordInput("carolpass123")
            service.deleteAccountHandler = { _, _, _, _ -> AccountDeletionResult.PENDING }

            assertEquals(AccountDeletionResult.PENDING, auth.submitDeleteAccount())
            assertTrue(service.logoutCalls.isEmpty())
            assertEquals(SessionPhase.UNAUTHENTICATED, auth.phase)
            assertEquals("", storage.load().token)
            assertEquals("", auth.deleteConfirmUsernameInput)
            assertEquals("", auth.deletePasswordInput)
            assertTrue(auth.sessionNotice?.contains("已受理") == true)
            assertTrue(auth.sessionNotice?.contains("清理") == true)
            assertFalse(auth.sessionNotice?.contains("已删除") == true)
            assertEquals(Triple(serverUrl, "carol", carolToken), purged.last())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun deleteAccountErrorsStayHonestNeverAutoRetryAndUnauthorizedDoesNotClaimDeleted() = runTest {
        val storage = InMemoryConnectionStorage()
        val service = FakeSecurityAuthService()
        val purged = mutableListOf<Triple<String, String, String>>()
        val auth = AuthController(
            connection = ConnectionPreference(storage, allowCleartext = false),
            service = service,
            checkHealth = { HealthResult.Connected },
            onPurgeAccountLocalData = { url, user, tok -> purged += Triple(url, user, tok) },
        )
        loginAccount(auth, username = "alice")
        val aliceToken = auth.token

        fun fillDeleteForm() {
            auth.updateDeleteConfirmUsernameInput("alice")
            auth.updateDeletePasswordInput("alicepass123")
        }

        // 1) 401 invalid_credentials: stays logged in!
        fillDeleteForm()
        service.deleteAccountHandler = { _, _, _, _ ->
            throw AuthException("当前密码不正确", "invalid_credentials", 401)
        }
        assertNull(auth.submitDeleteAccount())
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
        assertEquals(aliceToken, storage.load().token)
        assertTrue(purged.isEmpty())
        assertTrue(auth.deleteAccountError?.contains("当前密码不正确") == true)
        assertFalse(auth.deleteAccountError?.contains("已删除") == true)
        assertEquals(1, service.deleteAccountCalls.size)

        // 2) 400 confirmation_mismatch
        fillDeleteForm()
        service.deleteAccountHandler = { _, _, _, _ ->
            throw AuthException("确认账号名不匹配", "confirmation_mismatch", 400)
        }
        assertNull(auth.submitDeleteAccount())
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
        assertTrue(auth.deleteAccountError?.contains("不匹配") == true)
        assertEquals(2, service.deleteAccountCalls.size)

        // 3) 429 rate_limited
        fillDeleteForm()
        service.deleteAccountHandler = { _, _, _, _ ->
            throw AuthException("过于频繁", "rate_limited", 429)
        }
        assertNull(auth.submitDeleteAccount())
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
        assertTrue(auth.deleteAccountError?.contains("频繁") == true)
        assertEquals(3, service.deleteAccountCalls.size)

        // 4) 503 service_unavailable
        fillDeleteForm()
        service.deleteAccountHandler = { _, _, _, _ ->
            throw AuthException("服务忙", "service_unavailable", 503)
        }
        assertNull(auth.submitDeleteAccount())
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
        assertTrue(auth.deleteAccountError?.contains("503") == true)
        assertEquals(4, service.deleteAccountCalls.size)

        // 5) Ambiguous network failure: no retry, never claims deleted.
        fillDeleteForm()
        service.deleteAccountHandler = { _, _, _, _ ->
            throw AuthException("无法连接服务器", "connection_failed")
        }
        assertNull(auth.submitDeleteAccount())
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
        assertTrue(auth.deleteAccountError?.contains("无法确认") == true)
        assertFalse(auth.deleteAccountError?.contains("已删除") == true)
        assertEquals(5, service.deleteAccountCalls.size)

        // 6) 401 unauthorized: session expired, MUST NOT claim deleted and MUST NOT run account purge!
        fillDeleteForm()
        service.deleteAccountHandler = { _, _, _, _ ->
            throw AuthException("登录已失效", "unauthorized", 401)
        }
        assertNull(auth.submitDeleteAccount())
        assertEquals(SessionPhase.UNAUTHENTICATED, auth.phase)
        assertTrue(purged.isEmpty())
        assertTrue(auth.sessionNotice?.contains("失效") == true)
        assertTrue(auth.sessionNotice?.contains("无法") == true)
        assertEquals("", auth.deleteConfirmUsernameInput)
        assertEquals("", auth.deletePasswordInput)
    }

    @Test
    fun lateResponsesAfterIdentityOrServerSwitchNeverLogoutLeakSessionsOrPurgeNewIdentity() = runTest {
        val storage = InMemoryConnectionStorage()
        val service = FakeSecurityAuthService()
        val cleared = mutableListOf<Pair<String, String>>()
        val purged = mutableListOf<Triple<String, String, String>>()
        val auth = AuthController(
            connection = ConnectionPreference(storage, allowCleartext = false),
            service = service,
            checkHealth = { HealthResult.Connected },
            onClearSession = { url, tok -> cleared += url to tok },
            onPurgeAccountLocalData = { url, user, tok -> purged += Triple(url, user, tok) },
        )

        // Scenario A: Late listSessions from Alice must not populate Bob's sessions list.
        loginAccount(auth, url = "https://server-a.example", username = "alice")
        val aliceListGate = CompletableDeferred<List<AuthSessionInfo>>()
        service.listSessionsHandler = { _, _ -> aliceListGate.await() }
        val listJob = launch { auth.loadSessions() }
        runCurrent()

        auth.logout()
        loginAccount(auth, url = "https://server-b.example", username = "bob")
        val bobToken = auth.token
        cleared.clear()
        purged.clear()

        aliceListGate.complete(
            listOf(AuthSessionInfo("s_alice", true, "2026-12-01T00:00:00Z", "2027-01-01T00:00:00Z")),
        )
        listJob.join()
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
        assertEquals("bob", auth.username)
        assertEquals(bobToken, storage.load().token)
        assertTrue(auth.sessions.isEmpty())

        // Scenario B: Late changePassword success from Alice must not log out Bob.
        auth.logout()
        loginAccount(auth, url = "https://server-a.example", username = "alice")
        val pwdGate = CompletableDeferred<Unit>()
        service.changePasswordHandler = { _, _, _, _ -> pwdGate.await() }
        auth.updateCurrentPasswordInput("oldpass123")
        auth.updateNewPasswordInput("newpass123")
        auth.updateConfirmNewPasswordInput("newpass123")
        val pwdJob = launch { auth.submitChangePassword() }
        runCurrent()

        auth.logout()
        loginAccount(auth, url = "https://server-b.example", username = "bob")
        val bobToken2 = auth.token
        cleared.clear()

        pwdGate.complete(Unit)
        pwdJob.join()
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
        assertEquals("bob", auth.username)
        assertEquals(bobToken2, storage.load().token)
        assertTrue(cleared.isEmpty())

        // Scenario C: Late revokeSession(current) success from Alice must not log out Bob.
        auth.logout()
        loginAccount(auth, url = "https://server-a.example", username = "alice")
        val revokeGate = CompletableDeferred<Unit>()
        service.revokeSessionHandler = { _, _, _ -> revokeGate.await() }
        val revokeJob = launch {
            auth.revokeSession(AuthSessionInfo("s_alice_curr", true, "2026-12-01T00:00:00Z", "2027-01-01T00:00:00Z"))
        }
        runCurrent()

        auth.logout()
        loginAccount(auth, url = "https://server-b.example", username = "bob")
        val bobToken3 = auth.token
        cleared.clear()

        revokeGate.complete(Unit)
        revokeJob.join()
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
        assertEquals("bob", auth.username)
        assertEquals(bobToken3, storage.load().token)
        assertTrue(cleared.isEmpty())

        // Scenario D: Late deleteAccount(DELETED) from Alice must not log out Bob or purge Bob's data.
        auth.logout()
        loginAccount(auth, url = "https://server-a.example", username = "alice")
        val deleteGate = CompletableDeferred<AccountDeletionResult>()
        service.deleteAccountHandler = { _, _, _, _ -> deleteGate.await() }
        auth.updateDeleteConfirmUsernameInput("alice")
        auth.updateDeletePasswordInput("alicepass123")
        val deleteJob = launch { auth.submitDeleteAccount() }
        runCurrent()

        auth.logout()
        loginAccount(auth, url = "https://server-b.example", username = "bob")
        val bobToken4 = auth.token
        cleared.clear()
        purged.clear()

        deleteGate.complete(AccountDeletionResult.DELETED)
        deleteJob.join()
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
        assertEquals("bob", auth.username)
        assertEquals(bobToken4, storage.load().token)
        assertTrue(cleared.isEmpty())
        assertTrue(purged.isEmpty())
        assertNull(auth.sessionNotice)

        // Scenario E: Late deleteAccount(PENDING) and late 401 unauthorized from Alice must not disturb Bob.
        auth.logout()
        loginAccount(auth, url = "https://server-a.example", username = "alice")
        val pendingGate = CompletableDeferred<AccountDeletionResult>()
        val unauthListGate = CompletableDeferred<List<AuthSessionInfo>>()
        service.deleteAccountHandler = { _, _, _, _ -> pendingGate.await() }
        service.listSessionsHandler = { _, _ -> unauthListGate.await() }
        auth.updateDeleteConfirmUsernameInput("alice")
        auth.updateDeletePasswordInput("alicepass123")
        val pendingJob = launch { auth.submitDeleteAccount() }
        val unauthListJob = launch { auth.loadSessions() }
        runCurrent()

        auth.logout()
        loginAccount(auth, url = "https://server-b.example", username = "bob")
        val bobToken5 = auth.token
        cleared.clear()
        purged.clear()

        pendingGate.complete(AccountDeletionResult.PENDING)
        unauthListGate.completeExceptionally(AuthException("登录已失效", "unauthorized", 401))
        pendingJob.join()
        unauthListJob.join()
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
        assertEquals("bob", auth.username)
        assertEquals(bobToken5, storage.load().token)
        assertTrue(cleared.isEmpty())
        assertTrue(purged.isEmpty())
        assertNull(auth.sessionNotice)
    }

    @Test
    fun leavingFormsClearsSensitiveInputsImmediately() = runTest {
        val auth = AuthController(
            connection = ConnectionPreference(InMemoryConnectionStorage(), allowCleartext = false),
            service = FakeSecurityAuthService(),
            checkHealth = { HealthResult.Connected },
        )
        loginAccount(auth)

        auth.updateCurrentPasswordInput("secret-old")
        auth.updateNewPasswordInput("secret-new")
        auth.updateConfirmNewPasswordInput("secret-new")
        auth.clearPasswordChangeForm()
        assertEquals("", auth.currentPasswordInput)
        assertEquals("", auth.newPasswordInput)
        assertEquals("", auth.confirmNewPasswordInput)
        assertNull(auth.passwordChangeError)

        auth.updateDeleteConfirmUsernameInput("alice")
        auth.updateDeletePasswordInput("secret-delete")
        auth.clearDeleteAccountForm()
        assertEquals("", auth.deleteConfirmUsernameInput)
        assertEquals("", auth.deletePasswordInput)
        assertNull(auth.deleteAccountError)
    }

    @Test
    fun deleteAccountRequiresExactCharacterMatchAndRejectsWhitespaceOrCaseVariants() = runTest {
        val tempRoot = createTempDirectory("abu-delete-exact-confirm").toFile()
        try {
            val storage = InMemoryConnectionStorage()
            val service = FakeSecurityAuthService()
            val cleared = mutableListOf<Pair<String, String>>()
            val purged = mutableListOf<Triple<String, String, String>>()
            val auth = AuthController(
                connection = ConnectionPreference(storage, allowCleartext = false),
                service = service,
                checkHealth = { HealthResult.Connected },
                onClearSession = { url, tok -> cleared += url to tok },
                onPurgeAccountLocalData = { url, user, tok ->
                    purged += Triple(url, user, tok)
                    purgeAccountPendingStores(tempRoot, url, user, tok)
                },
            )

            // Login normalization still works as usual ("  ConfirmCheck " -> canonical "confirmcheck").
            loginAccount(auth, username = "  ConfirmCheck ", password = "checkpass123")
            assertEquals("confirmcheck", auth.username)
            val token = auth.token
            val serverUrl = auth.serverUrl
            val pendingStore = PendingSendStore(tempRoot.resolve("chat-pending"), serverUrl, "confirmcheck", token)
            pendingStore.replace("abu", "default", null, PendingSend("id-1", "ConfirmCheck pending"))

            // Confirmation input starts empty and never auto-fills.
            assertEquals("", auth.deleteConfirmUsernameInput)
            auth.updateDeletePasswordInput("checkpass123")

            // Minimal reproduction & variants: whitespace or case mismatch MUST disable button AND block direct submit.
            val invalidVariants = listOf(
                " ConfirmCheck ",
                "ConfirmCheck",
                "CONFIRMCHECK",
                " confirmcheck",
                "confirmcheck ",
                "confirmcheck\t",
            )
            for (rawInput in invalidVariants) {
                auth.updateDeleteConfirmUsernameInput(rawInput)
                // Input setter must NOT trim, lowercase, or rewrite raw text.
                assertEquals(rawInput, auth.deleteConfirmUsernameInput)
                assertFalse(auth.canConfirmDeleteAccount, "Button must stay disabled for '$rawInput'")
                assertNull(auth.submitDeleteAccount(), "Direct submit must reject '$rawInput'")
                assertNotNull(auth.deleteAccountError)
                assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
                assertEquals(token, storage.load().token)
                assertEquals("ConfirmCheck pending", pendingStore.read("abu", "default")?.text)
            }
            assertTrue(service.deleteAccountCalls.isEmpty())
            assertTrue(service.logoutCalls.isEmpty())
            assertTrue(service.revokeSessionCalls.isEmpty())
            assertTrue(cleared.isEmpty())
            assertTrue(purged.isEmpty())

            // Exact character-for-character match enables button and submits exactly once with raw text.
            auth.updateDeleteConfirmUsernameInput("confirmcheck")
            assertTrue(auth.canConfirmDeleteAccount)
            assertEquals(AccountDeletionResult.DELETED, auth.submitDeleteAccount())
            assertEquals(
                listOf(listOf(token, "checkpass123", "confirmcheck", serverUrl)),
                service.deleteAccountCalls,
            )
            assertEquals(SessionPhase.UNAUTHENTICATED, auth.phase)
            assertEquals("", storage.load().token)
            assertNull(pendingStore.read("abu", "default"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun clientAuthServiceEndToEndRoutesPasswordSessionsRevokeAndDeleteAccount() = runTest {
        val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
        val seenRequests = mutableListOf<String>()
        var deleteStatus = HttpStatusCode.NoContent
        var deleteBody = ""
        HttpClient(MockEngine { request ->
            val route = "${request.method.value} ${request.url.encodedPath}"
            seenRequests += route
            when (route) {
                "POST /api/auth/login" -> {
                    val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    val user = body.getValue("username").jsonPrimitive.content
                    respond(
                        """{"token":"tok_${user}_0123456789abcdef012345","username":"$user"}""",
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                }
                "GET /api/auth/sessions" -> respond(
                    """{"sessions":[{"id":"s_curr_1","current":true,"createdAt":"2026-12-01T00:00:00Z","expiresAt":"2027-01-01T00:00:00Z"},{"id":"s_other_2","current":false,"createdAt":"2026-12-01T01:00:00Z","expiresAt":"2027-01-01T01:00:00Z"}]}""",
                    HttpStatusCode.OK,
                    jsonHeaders,
                )
                "DELETE /api/auth/sessions/s_other_2" -> respond("", HttpStatusCode.NoContent)
                "POST /api/auth/password" -> {
                    val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    assertEquals(" old pass ", body.getValue("currentPassword").jsonPrimitive.content)
                    assertEquals(" new pass ", body.getValue("newPassword").jsonPrimitive.content)
                    respond("", HttpStatusCode.NoContent)
                }
                "POST /api/auth/delete-account" -> {
                    val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    assertEquals("alice", body.getValue("confirmUsername").jsonPrimitive.content)
                    assertEquals(" new pass ", body.getValue("currentPassword").jsonPrimitive.content)
                    respond(deleteBody, deleteStatus)
                }
                else -> error("Unexpected route: $route")
            }
        }) { followRedirects = false }.use { http ->
            val storage = InMemoryConnectionStorage()
            val auth = AuthController(
                connection = ConnectionPreference(storage, allowCleartext = false),
                service = ClientAuthService(AuthClient(http)),
                checkHealth = { HealthResult.Connected },
            )

            // Login -> list sessions -> revoke other -> change password (no logout call!).
            loginAccount(auth, username = "alice", password = " old pass ")
            auth.loadSessions()
            assertEquals(listOf("s_curr_1", "s_other_2"), auth.sessions.map { it.id })
            assertTrue(auth.revokeSession(auth.sessions.last()))
            assertEquals(listOf("s_curr_1"), auth.sessions.map { it.id })

            auth.updateCurrentPasswordInput(" old pass ")
            auth.updateNewPasswordInput(" new pass ")
            auth.updateConfirmNewPasswordInput(" new pass ")
            assertTrue(auth.submitChangePassword())
            assertEquals(SessionPhase.UNAUTHENTICATED, auth.phase)

            // Re-login -> non-exact confirmation must NOT hit POST /api/auth/delete-account.
            loginAccount(auth, username = "alice", password = " new pass ")
            val beforeRejectCount = seenRequests.count { it == "POST /api/auth/delete-account" }
            auth.updateDeleteConfirmUsernameInput(" Alice ")
            auth.updateDeletePasswordInput(" new pass ")
            assertFalse(auth.canConfirmDeleteAccount)
            assertNull(auth.submitDeleteAccount())
            assertEquals(beforeRejectCount, seenRequests.count { it == "POST /api/auth/delete-account" })
            assertEquals(SessionPhase.AUTHENTICATED, auth.phase)

            // Latest shared contract: non-empty 204 or 202 response body is rejected as invalid_response.
            auth.updateDeleteConfirmUsernameInput("alice")
            deleteStatus = HttpStatusCode.NoContent
            deleteBody = """{"unexpected":true}"""
            assertNull(auth.submitDeleteAccount())
            assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
            assertTrue(auth.deleteAccountError?.contains("不符合协议") == true)

            deleteStatus = HttpStatusCode.Accepted
            deleteBody = """{"unexpected":true}"""
            assertNull(auth.submitDeleteAccount())
            assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
            assertTrue(auth.deleteAccountError?.contains("不符合协议") == true)

            // Clean empty-body 204 DELETED succeeds.
            deleteStatus = HttpStatusCode.NoContent
            deleteBody = ""
            assertEquals(AccountDeletionResult.DELETED, auth.submitDeleteAccount())
            assertTrue(auth.sessionNotice?.contains("已删除") == true)

            // Re-login -> clean empty-body 202 PENDING succeeds.
            loginAccount(auth, username = "alice", password = " new pass ")
            auth.updateDeleteConfirmUsernameInput("alice")
            auth.updateDeletePasswordInput(" new pass ")
            deleteStatus = HttpStatusCode.Accepted
            deleteBody = ""
            assertEquals(AccountDeletionResult.PENDING, auth.submitDeleteAccount())
            assertTrue(auth.sessionNotice?.contains("已受理") == true)
            assertFalse(auth.sessionNotice?.contains("已删除") == true)

            // Confirm POST /api/auth/logout was NEVER called for invalidated tokens.
            assertFalse(seenRequests.any { it.contains("/api/auth/logout") })
        }
    }
}
