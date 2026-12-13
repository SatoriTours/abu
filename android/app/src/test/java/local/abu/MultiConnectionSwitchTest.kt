package local.abu

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import local.abu.data.AuthException
import local.abu.data.AuthIdentity
import local.abu.data.AuthSessionResult
import local.abu.data.HealthResult
import local.abu.ui.model.AuthController
import local.abu.ui.model.AuthMode
import local.abu.ui.model.AuthService
import local.abu.ui.model.ConnectionPreference
import local.abu.ui.model.InMemoryConnectionStorage
import local.abu.ui.model.InMemorySavedConnectionsStorage
import local.abu.ui.model.SavedConnection
import local.abu.ui.model.SavedConnections
import local.abu.ui.model.SessionPhase
import local.abu.ui.model.StoredConnection
import local.abu.ui.model.accountKeyOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)

class MultiConnectionSwitchTest {
    private val homeToken = "home-token-0123456789abcdef01234567"
    private val workToken = "work-token-0123456789abcdef01234567"

    private class FakeAuthService : AuthService {
        var meHandler: suspend (String, String) -> AuthIdentity = { token, _ ->
            AuthIdentity(if (token.startsWith("work")) "bob" else "alice")
        }

        var loginHandler: suspend (String, String, String) -> AuthSessionResult = { username, _, _ ->
            AuthSessionResult("tok_login", username)
        }

        val meCalls = mutableListOf<Pair<String, String>>()

        override suspend fun register(username: String, password: String, inviteCode: String, baseUrl: String) =
            AuthSessionResult("tok_register", username)

        override suspend fun login(username: String, password: String, baseUrl: String) =
            loginHandler(username, password, baseUrl)

        override suspend fun me(token: String, baseUrl: String): AuthIdentity {
            meCalls += token to baseUrl
            return meHandler(token, baseUrl)
        }

        override suspend fun logout(token: String, baseUrl: String) = Unit
    }

    private fun setup(
        service: FakeAuthService = FakeAuthService(),
        saved: SavedConnections? = null,
        activated: MutableList<Pair<String, String>> = mutableListOf(),
    ): Triple<AuthController, ConnectionPreference, FakeAuthService> {
        val storage = InMemoryConnectionStorage(
            StoredConnection("https://home.example.com", homeToken, "alice", AuthMode.ACCOUNT),
        )
        val pref = ConnectionPreference(storage, allowCleartext = false)
        val registry = saved ?: SavedConnections(
            InMemorySavedConnectionsStorage(
                initial = listOf(SavedConnection("https://home.example.com", homeToken, "alice", AuthMode.ACCOUNT)),
                initialActiveKey = accountKeyOf("https://home.example.com", "alice", AuthMode.ACCOUNT),
            ),
        )
        val auth = AuthController(
            connection = pref,
            service = service,
            checkHealth = { HealthResult.Connected },
            onActivateSession = { url, token, _ -> activated += url to token },
            savedConnections = registry,
        )
        return Triple(auth, pref, service)
    }

    @Test
    fun switchingUsesTargetOwnTokenAndKeepsOtherSavedLogin() = runTest {
        val activated = mutableListOf<Pair<String, String>>()
        val (auth, pref, service) = setup(activated = activated)
        val registry = SavedConnections(
            InMemorySavedConnectionsStorage(
                initial = listOf(SavedConnection("https://home.example.com", homeToken, "alice", AuthMode.ACCOUNT)),
                initialActiveKey = accountKeyOf("https://home.example.com", "alice", AuthMode.ACCOUNT),
            ),
        )
        val authWithRegistry = AuthController(
            connection = pref,
            service = service,
            checkHealth = { HealthResult.Connected },
            onActivateSession = { url, token, _ -> activated += url to token },
            savedConnections = registry,
        )
        authWithRegistry.restoreSession()
        assertEquals(SessionPhase.AUTHENTICATED, authWithRegistry.phase)
        assertEquals(1, registry.connections.size)

        val work = SavedConnection("https://work.example.com", workToken, "bob", AuthMode.ACCOUNT)
        assertTrue(registry.remember(work, activate = false))
        assertTrue(authWithRegistry.switchToSavedAccount(work))

        // The target's own token/address are used; no cross-origin reuse.
        assertEquals(workToken to "https://work.example.com", service.meCalls.last())
        assertEquals("https://work.example.com", authWithRegistry.serverUrl)
        assertEquals(workToken, authWithRegistry.token)
        assertEquals("bob", authWithRegistry.username)
        assertEquals(work.accountKey, registry.activeKey)
        assertEquals(2, registry.connections.size)
        assertEquals(workToken, pref.token)
        assertEquals("https://work.example.com", pref.serverUrl)
        assertEquals("https://work.example.com" to workToken, activated.last())
    }

    @Test
    fun switchingDeveloperCredentialNeverCallsFamilyMeAndKeepsSavedAccounts() = runTest {
        val (auth, pref, service) = setup()
        val registry = SavedConnections(
            InMemorySavedConnectionsStorage(
                initial = listOf(SavedConnection("https://home.example.com", homeToken, "alice", AuthMode.ACCOUNT)),
                initialActiveKey = accountKeyOf("https://home.example.com", "alice", AuthMode.ACCOUNT),
            ),
        )
        val controller = AuthController(
            connection = pref,
            service = service,
            checkHealth = { HealthResult.Connected },
            onActivateSession = { _, _, _ -> },
            savedConnections = registry,
        )
        controller.restoreSession()
        val meBefore = service.meCalls.size
        val devToken = "dev-token-0123456789abcdef012345678"
        val dev = SavedConnection("https://dev.example.com", devToken, "", AuthMode.DEV_TOKEN)
        assertTrue(registry.remember(dev, activate = false))

        assertTrue(controller.switchToSavedAccount(dev))
        assertEquals(meBefore, service.meCalls.size)
        assertEquals(SessionPhase.AUTHENTICATED, controller.phase)
        assertEquals(AuthMode.DEV_TOKEN, controller.authMode)
        assertEquals(devToken, controller.token)
        assertEquals("https://dev.example.com", controller.serverUrl)
        assertEquals(2, registry.connections.size)
        assertEquals(homeToken, registry.connections.first { it.username == "alice" }.token)
    }

    @Test
    fun identityMismatchRejectsSwitchAndKeepsCurrentSession() = runTest {
        val (auth, pref, service) = setup()
        val registry = SavedConnections(
            InMemorySavedConnectionsStorage(
                initial = listOf(SavedConnection("https://home.example.com", homeToken, "alice", AuthMode.ACCOUNT)),
                initialActiveKey = accountKeyOf("https://home.example.com", "alice", AuthMode.ACCOUNT),
            ),
        )
        val controller = AuthController(
            connection = pref,
            service = service,
            checkHealth = { HealthResult.Connected },
            onActivateSession = { _, _, _ -> },
            savedConnections = registry,
        )
        controller.restoreSession()
        val intruder = SavedConnection("https://work.example.com", workToken, "carol", AuthMode.ACCOUNT)
        registry.remember(intruder, activate = false)
        service.meHandler = { _, _ -> AuthIdentity("bob") }

        assertFalse(controller.switchToSavedAccount(intruder))
        assertTrue(controller.authError?.contains("不一致") == true)
        assertEquals(SessionPhase.AUTHENTICATED, controller.phase)
        assertEquals(homeToken, controller.token)
        assertEquals("https://home.example.com", pref.serverUrl)
        assertEquals(2, registry.connections.size)
    }

    @Test
    fun expiredTargetIsForgottenButCurrentSessionAndOtherEntriesStay() = runTest {
        val (auth, pref, service) = setup()
        val registry = SavedConnections(
            InMemorySavedConnectionsStorage(
                initial = listOf(SavedConnection("https://home.example.com", homeToken, "alice", AuthMode.ACCOUNT)),
                initialActiveKey = accountKeyOf("https://home.example.com", "alice", AuthMode.ACCOUNT),
            ),
        )
        val controller = AuthController(
            connection = pref,
            service = service,
            checkHealth = { HealthResult.Connected },
            onActivateSession = { _, _, _ -> },
            savedConnections = registry,
        )
        controller.restoreSession()
        val stale = SavedConnection("https://work.example.com", workToken, "bob", AuthMode.ACCOUNT)
        registry.remember(stale, activate = false)
        service.meHandler = { _, _ -> throw AuthException("登录已失效", "unauthorized", 401) }

        assertFalse(controller.switchToSavedAccount(stale))
        assertTrue(controller.sessionNotice?.contains("失效") == true)
        assertEquals(SessionPhase.AUTHENTICATED, controller.phase)
        assertEquals(homeToken, controller.token)
        assertNull(registry.connections.firstOrNull { it.accountKey == stale.accountKey })
        assertNotNull(registry.connections.firstOrNull { it.accountKey == registry.activeKey })
    }

    @Test
    fun transientFailureKeepsSavedEntryAndCurrentSession() = runTest {
        val (auth, pref, service) = setup()
        val registry = SavedConnections(
            InMemorySavedConnectionsStorage(
                initial = listOf(SavedConnection("https://home.example.com", homeToken, "alice", AuthMode.ACCOUNT)),
                initialActiveKey = accountKeyOf("https://home.example.com", "alice", AuthMode.ACCOUNT),
            ),
        )
        val controller = AuthController(
            connection = pref,
            service = service,
            checkHealth = { HealthResult.Connected },
            onActivateSession = { _, _, _ -> },
            savedConnections = registry,
        )
        controller.restoreSession()
        val remote = SavedConnection("https://work.example.com", workToken, "bob", AuthMode.ACCOUNT)
        registry.remember(remote, activate = false)
        service.meHandler = { _, _ -> throw AuthException("服务暂时不可用", "service_unavailable", 503) }

        assertFalse(controller.switchToSavedAccount(remote))
        assertNotNull(controller.authError)
        assertEquals(SessionPhase.AUTHENTICATED, controller.phase)
        assertEquals(homeToken, controller.token)
        assertNotNull(registry.connections.firstOrNull { it.accountKey == remote.accountKey })
        assertEquals(homeToken, pref.token)
    }

    @Test
    fun logoutRemovesOnlyCurrentSavedEntry() = runTest {
        val (auth, pref, service) = setup()
        val registry = SavedConnections(
            InMemorySavedConnectionsStorage(
                initial = listOf(SavedConnection("https://home.example.com", homeToken, "alice", AuthMode.ACCOUNT)),
                initialActiveKey = accountKeyOf("https://home.example.com", "alice", AuthMode.ACCOUNT),
            ),
        )
        val controller = AuthController(
            connection = pref,
            service = service,
            checkHealth = { HealthResult.Connected },
            onActivateSession = { _, _, _ -> },
            savedConnections = registry,
        )
        controller.restoreSession()
        val work = SavedConnection("https://work.example.com", workToken, "bob", AuthMode.ACCOUNT)
        registry.remember(work, activate = false)

        controller.logout()
        assertEquals(SessionPhase.UNAUTHENTICATED, controller.phase)
        assertEquals(1, registry.connections.size)
        assertEquals(work.accountKey, registry.connections.single().accountKey)
        assertEquals("", pref.token)
    }

    @Test
    fun logoutSuggestsRemainingServerWithoutBorrowingItsLogin() = runTest {
        val work = SavedConnection("https://work.example.com", workToken, "bob")
        val registry = SavedConnections(InMemorySavedConnectionsStorage(initial = listOf(work)))
        val (auth, pref, service) = setup(saved = registry)
        auth.restoreSession()
        auth.logout()
        assertEquals(work.serverUrl, auth.serverUrlInput)
        assertEquals(work.serverUrl, pref.serverUrl)
        assertEquals("", pref.token)
        assertEquals("", auth.usernameInput)
        assertEquals(SessionPhase.UNAUTHENTICATED, auth.phase)
        assertEquals(1, service.meCalls.size)
    }

    @Test
    fun coldStartAfterOldLogoutOffersActiveServerButOnlyExplicitSelectionMayVerify() = runTest {
        val home = SavedConnection("https://home.example.com", homeToken, "alice")
        val work = SavedConnection("https://work.example.com", workToken, "bob")
        val storage = InMemoryConnectionStorage(StoredConnection("https://temporary.invalid"))
        val entries = InMemorySavedConnectionsStorage(listOf(home, work), work.accountKey)
        val registry = SavedConnections(entries)
        val service = FakeAuthService()
        val auth = AuthController(ConnectionPreference(storage, false), service, { HealthResult.Connected }, savedConnections = registry)
        auth.restoreSession()
        assertEquals(SessionPhase.UNAUTHENTICATED, auth.phase)
        assertEquals(work.serverUrl, auth.serverUrlInput)
        assertTrue(service.meCalls.isEmpty())
        assertEquals("", storage.load().token)
        auth.updateServerUrlInput("https://typing.example.com")
        service.meHandler = { _, _ -> throw AuthException("无法连接", "connection_failed") }
        assertFalse(auth.resumeSavedConnection())
        assertEquals("https://typing.example.com", auth.serverUrlInput)
        assertEquals(work.accountKey, registry.activeKey)
        assertEquals(2, registry.connections.size)
        service.meHandler = { _, _ -> AuthIdentity("alice") }
        assertTrue(auth.switchToSavedAccount(home))
        assertEquals(listOf(work.token to work.serverUrl, home.token to home.serverUrl), service.meCalls)
        assertEquals(home.token, storage.load().token)
        assertEquals(home.accountKey, SavedConnections(entries).activeKey)
    }

    @Test
    fun lateVerificationCannotReplaceOrForgetRotatedCredential() = runTest {
        for (unauthorized in listOf(false, true)) {
            val work = SavedConnection("https://work.example.com", workToken, "bob")
            val registry = SavedConnections(InMemorySavedConnectionsStorage(initial = listOf(work)))
            val (auth, pref, service) = setup(saved = registry)
            auth.restoreSession()
            val rotated = work.copy(token = workToken + "2")
            service.meHandler = { _, _ ->
                registry.remember(rotated, activate = false)
                if (unauthorized) throw AuthException("expired", "unauthorized", 401)
                AuthIdentity("bob")
            }
            assertFalse(auth.switchToSavedAccount(work))
            assertEquals(homeToken, pref.token)
            assertTrue(rotated in registry.connections)
            assertFalse(auth.busy)
        }
    }

    @Test
    fun oldLogoutWithOneEntryRequiresExplicitRecoveryAndKeepsItAfterOutage() = runTest {
        val home = SavedConnection("https://home.example.com", homeToken, "alice")
        val entries = InMemorySavedConnectionsStorage(listOf(home))
        val storage = InMemoryConnectionStorage(StoredConnection("https://temporary.invalid"))
        val service = FakeAuthService()
        fun cold() = AuthController(
            ConnectionPreference(storage, false), service, { HealthResult.Connected },
            savedConnections = SavedConnections(entries),
        )
        val auth = cold()
        assertEquals(listOf(home), auth.returnConnections)
        assertEquals(home.serverUrl, auth.serverUrlInput)
        assertEquals("", auth.token)
        assertTrue(service.meCalls.isEmpty())
        service.meHandler = { _, _ -> throw AuthException("无法连接", "connection_failed") }
        assertFalse(auth.resumeSavedConnection())
        assertEquals(listOf(home.token to home.serverUrl), service.meCalls)
        assertEquals(SessionPhase.UNAUTHENTICATED, auth.phase)
        assertEquals(listOf(home), cold().returnConnections)
        assertEquals("", storage.load().token)
        service.meHandler = { _, _ -> AuthIdentity("alice") }
        assertTrue(cold().resumeSavedConnection())
        assertEquals(home.token, storage.load().token)
        assertEquals(SessionPhase.RESTORING, cold().phase)
    }

    @Test
    fun returningFromAddWithExpiredCredentialCannotResurrectItAfterRestart() = runTest {
        val work = SavedConnection("https://work.example.com", workToken, "bob")
        val registry = SavedConnections(InMemorySavedConnectionsStorage(initial = listOf(work)))
        val (auth, pref, service) = setup(saved = registry)
        auth.restoreSession()
        auth.beginAddConnection()
        auth.updateServerUrlInput("https://typing.example.com")
        service.meHandler = { _, _ -> throw AuthException("expired", "unauthorized", 401) }
        assertFalse(auth.resumeSavedConnection())
        assertEquals("", pref.token)
        assertEquals(work.serverUrl, pref.serverUrl)
        assertEquals("https://typing.example.com", auth.serverUrlInput)
        assertEquals(listOf(work), auth.returnConnections)
        assertEquals(SessionPhase.UNAUTHENTICATED, auth.phase)
        assertEquals(2, service.meCalls.size)
    }

    @Test
    fun removedOrCleartextSavedTargetNeverReceivesACredential() = runTest {
        val work = SavedConnection("https://work.example.com", workToken, "bob")
        val plain = work.copy(serverUrl = "http://work.example.com")
        val registry = SavedConnections(InMemorySavedConnectionsStorage(listOf(plain, work)))
        val (auth, _, service) = setup(saved = registry)
        auth.restoreSession()
        auth.beginAddConnection()
        assertFalse(plain in auth.returnConnections)
        assertFalse(auth.switchToSavedAccount(plain))
        assertTrue(registry.forget(work.accountKey))
        assertFalse(auth.switchToSavedAccount(work))
        assertEquals(1, service.meCalls.size)
    }

    @Test
    fun simultaneousSavedChecksAndCancellationKeepTheExistingLogin() = runTest {
        val work = SavedConnection("https://work.example.com", workToken, "bob")
        val registry = SavedConnections(InMemorySavedConnectionsStorage(initial = listOf(work)))
        val (auth, pref, service) = setup(saved = registry)
        auth.restoreSession()
        auth.beginAddConnection()
        val gate = CompletableDeferred<Unit>()
        service.meHandler = { _, _ -> gate.await(); AuthIdentity("bob") }
        val attempt = launch { auth.switchToSavedAccount(work) }
        runCurrent()
        assertTrue(auth.busy)
        assertFalse(auth.resumeSavedConnection())
        attempt.cancel()
        attempt.join()
        assertFalse(auth.busy)
        assertEquals(2, service.meCalls.size)
        assertEquals(homeToken, pref.token)
        assertEquals(2, registry.connections.size)
        assertEquals(SessionPhase.UNAUTHENTICATED, auth.phase)
    }

    @Test
    fun lateVerificationResultCannotActivateAfterSwitchingAway() = runTest {
        val (auth, pref, service) = setup()
        val registry = SavedConnections(
            InMemorySavedConnectionsStorage(
                initial = listOf(SavedConnection("https://home.example.com", homeToken, "alice", AuthMode.ACCOUNT)),
                initialActiveKey = accountKeyOf("https://home.example.com", "alice", AuthMode.ACCOUNT),
            ),
        )
        val controller = AuthController(
            connection = pref,
            service = service,
            checkHealth = { HealthResult.Connected },
            onActivateSession = { _, _, _ -> },
            savedConnections = registry,
        )
        controller.restoreSession()
        val work = SavedConnection("https://work.example.com", workToken, "bob", AuthMode.ACCOUNT)
        registry.remember(work, activate = false)

        val gate = CompletableDeferred<Unit>()
        service.meHandler = { _, _ ->
            gate.await()
            AuthIdentity("bob")
        }
        var switched = true
        val job = launch { switched = controller.switchToSavedAccount(work) }
        runCurrent()
        // While the late verification is pending, the user leaves for another identity.
        controller.logout()
        gate.complete(Unit)
        job.join()

        assertFalse(switched)
        assertEquals(SessionPhase.UNAUTHENTICATED, controller.phase)
        assertEquals("", controller.token)
        assertEquals("", pref.token)
        assertEquals(1, registry.connections.size)
        assertEquals(work.accountKey, registry.connections.single().accountKey)
    }

    @Test
    fun cancellingAddConnectionRestoresTheSavedLoginWithoutPassword() = runTest {
        val (auth, pref, service) = setup()
        val registry = SavedConnections(
            InMemorySavedConnectionsStorage(
                initial = listOf(SavedConnection("https://home.example.com", homeToken, "alice", AuthMode.ACCOUNT)),
                initialActiveKey = accountKeyOf("https://home.example.com", "alice", AuthMode.ACCOUNT),
            ),
        )
        val controller = AuthController(
            connection = pref,
            service = service,
            checkHealth = { HealthResult.Connected },
            onActivateSession = { _, _, _ -> },
            savedConnections = registry,
        )
        controller.restoreSession()
        controller.beginAddConnection()
        assertEquals(SessionPhase.UNAUTHENTICATED, controller.phase)
        // The saved credential survives leaving the authenticated view.
        assertEquals(homeToken, pref.token)
        assertEquals(1, registry.connections.size)

        assertTrue(controller.resumeSavedConnection())
        assertEquals(SessionPhase.AUTHENTICATED, controller.phase)
        assertEquals(homeToken, controller.token)
        assertEquals("alice", controller.username)
        assertEquals(registry.connections.single().accountKey, registry.activeKey)
    }

    @Test
    fun failedAddLoginKeepsSavedAccountsAndExistingStorage() = runTest {
        val (auth, pref, service) = setup()
        val registry = SavedConnections(
            InMemorySavedConnectionsStorage(
                initial = listOf(SavedConnection("https://home.example.com", homeToken, "alice", AuthMode.ACCOUNT)),
                initialActiveKey = accountKeyOf("https://home.example.com", "alice", AuthMode.ACCOUNT),
            ),
        )
        val controller = AuthController(
            connection = pref,
            service = service,
            checkHealth = { HealthResult.Connected },
            onActivateSession = { _, _, _ -> },
            savedConnections = registry,
        )
        controller.restoreSession()
        controller.beginAddConnection()
        service.loginHandler = { _, _, _ -> throw AuthException("登录失败", "invalid_credentials", 401) }
        controller.updateServerUrlInput("https://other.example.com")
        controller.updateUsernameInput("carol")
        controller.updatePasswordInput("password123")
        controller.submitLogin()

        assertEquals(SessionPhase.UNAUTHENTICATED, controller.phase)
        assertNotNull(controller.authError)
        assertEquals(1, registry.connections.size)
        assertEquals(homeToken, pref.token)
        assertEquals("https://home.example.com", pref.serverUrl)
    }

    @Test
    fun addingAnotherConnectionKeepsSavedLoginsButLeavesAuthenticatedView() = runTest {
        val (auth, _, _) = setup()
        auth.restoreSession()
        auth.beginAddConnection()
        assertEquals(SessionPhase.UNAUTHENTICATED, auth.phase)
        assertEquals("", auth.token)
        assertEquals("", auth.passwordInput)
    }
}
