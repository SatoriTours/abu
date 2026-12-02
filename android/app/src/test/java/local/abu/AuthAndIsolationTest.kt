package local.abu

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import local.abu.data.*
import local.abu.miniapps.GeneratedCache
import local.abu.miniapps.GeneratedJournal
import local.abu.miniapps.GeneratedTimed
import local.abu.miniapps.TodoCache
import local.abu.miniapps.todoIdentity
import local.abu.ui.ChatSession
import local.abu.ui.model.*
import kotlin.io.path.createTempDirectory
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class AuthAndIsolationTest {

    private class FakeAuthService : AuthService {
        var registerHandler: suspend (String, String, String, String) -> AuthSessionResult =
            { u, _, _, _ -> AuthSessionResult("tok_reg_$u", u) }
        var loginHandler: suspend (String, String, String) -> AuthSessionResult =
            { u, _, _ -> AuthSessionResult("tok_login_$u", u) }
        var meHandler: suspend (String, String) -> AuthIdentity =
            { _, _ -> AuthIdentity("alice") }
        var logoutHandler: suspend (String, String) -> Unit = { _, _ -> }

        val logoutCalls = mutableListOf<Pair<String, String>>()

        override suspend fun register(username: String, password: String, inviteCode: String, baseUrl: String) =
            registerHandler(username, password, inviteCode, baseUrl)

        override suspend fun login(username: String, password: String, baseUrl: String) =
            loginHandler(username, password, baseUrl)

        override suspend fun me(token: String, baseUrl: String) = meHandler(token, baseUrl)

        override suspend fun logout(token: String, baseUrl: String) {
            logoutCalls += token to baseUrl
            logoutHandler(token, baseUrl)
        }
    }

    @Test
    fun registerLoginPersistSessionWithoutSavingSecretsAndHandleFailureGracefully() = runTest {
        val storage = InMemoryConnectionStorage()
        val pref = ConnectionPreference(storage, allowCleartext = false)
        val service = FakeAuthService()
        val activated = mutableListOf<Triple<String, String, Boolean>>()

        val auth = AuthController(
            connection = pref,
            service = service,
            checkHealth = { HealthResult.Connected },
            onActivateSession = { url, tok, clear -> activated += Triple(url, tok, clear) },
        )

        assertEquals(SessionPhase.UNAUTHENTICATED, auth.phase)

        // Release rejects http:// URLs.
        auth.selectTab(AuthTab.REGISTER)
        auth.updateServerUrlInput("http://192.168.1.10:8080")
        auth.updateUsernameInput("  Alice_Home ")
        auth.updatePasswordInput("  pass1234  ")
        auth.updateInviteCodeInput("FAM-999")
        auth.submitRegister()
        assertNotNull(auth.authError)
        assertEquals(SessionPhase.UNAUTHENTICATED, auth.phase)

        // Failure (403 invalid invite) keeps reasonable inputs and does not persist credentials.
        auth.updateServerUrlInput("https://home.example.com:8443/")
        service.registerHandler = { _, _, _, _ ->
            throw AuthException("邀请码无效，请向家庭管理员确认", "invalid_invite_code", 403)
        }
        auth.submitRegister()
        assertTrue(auth.authError?.contains("邀请码") == true)
        assertEquals("https://home.example.com:8443/", auth.serverUrlInput)
        assertEquals("  Alice_Home ", auth.usernameInput)
        assertEquals("", storage.load().token)

        // Successful registration normalizes URL/username, passes untrimmed password, clears secrets in memory.
        var capturedPassword = ""
        service.registerHandler = { user, pass, invite, url ->
            assertEquals("alice_home", user)
            capturedPassword = pass
            assertEquals("FAM-999", invite)
            assertEquals("https://home.example.com:8443", url)
            AuthSessionResult("tok_alice_0123456789abcdef01234567", "alice_home")
        }
        auth.submitRegister()
        assertEquals("  pass1234  ", capturedPassword)
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
        assertEquals("alice_home", auth.username)
        assertEquals("https://home.example.com:8443", auth.serverUrl)
        assertEquals("", auth.passwordInput)
        assertEquals("", auth.inviteCodeInput)
        assertNull(auth.authError)
        assertEquals(1, activated.size)

        // Storage persists URL, username, account mode, and token — never password or invite code.
        val saved = storage.load()
        assertEquals("https://home.example.com:8443", saved.serverUrl)
        assertEquals("alice_home", saved.username)
        assertEquals(AuthMode.ACCOUNT, saved.authMode)
        assertEquals("tok_alice_0123456789abcdef01234567", saved.token)
        assertFalse(saved.toString().contains("tok_alice_"))
        assertFalse(saved.toString().contains("pass1234"))
    }

    @Test
    fun processRestartRestoresValidSessionAndHandles401OrUnreachableServer() = runTest {
        val storage = InMemoryConnectionStorage(
            StoredConnection(
                serverUrl = "https://family.example.com",
                token = "tok_saved_0123456789abcdef0123456789",
                username = "alice",
                authMode = AuthMode.ACCOUNT,
            ),
        )

        // 1) Unreachable server -> OFFLINE_RECOVERY preserves token and recovers on retry.
        val serviceOffline = FakeAuthService()
        var reachable = false
        serviceOffline.meHandler = { token, url ->
            assertEquals("tok_saved_0123456789abcdef0123456789", token)
            assertEquals("https://family.example.com", url)
            if (!reachable) throw AuthException("无法连接服务器", "connection_failed")
            AuthIdentity("alice")
        }
        val auth1 = AuthController(
            connection = ConnectionPreference(storage, allowCleartext = false),
            service = serviceOffline,
            checkHealth = { HealthResult.Connected },
        )
        assertEquals(SessionPhase.RESTORING, auth1.phase)
        auth1.restoreSession()
        assertEquals(SessionPhase.OFFLINE_RECOVERY, auth1.phase)
        assertNotNull(auth1.restoreError)
        assertEquals("tok_saved_0123456789abcdef0123456789", storage.load().token)

        reachable = true
        auth1.restoreSession()
        assertEquals(SessionPhase.AUTHENTICATED, auth1.phase)
        assertEquals("alice", auth1.username)
        assertNull(auth1.restoreError)

        // 2) 401 on restart clears stored token and displays expiry notice while keeping username & URL.
        val cleared = mutableListOf<Pair<String, String>>()
        val serviceExpired = FakeAuthService().apply {
            meHandler = { _, _ -> throw AuthException("登录已失效，请重新登录", "unauthorized", 401) }
        }
        val auth2 = AuthController(
            connection = ConnectionPreference(storage, allowCleartext = false),
            service = serviceExpired,
            checkHealth = { HealthResult.Connected },
            onClearSession = { url, tok -> cleared += url to tok },
        )
        assertEquals(SessionPhase.RESTORING, auth2.phase)
        auth2.restoreSession()
        assertEquals(SessionPhase.UNAUTHENTICATED, auth2.phase)
        assertEquals("登录已失效，请重新登录", auth2.sessionNotice)
        assertEquals("https://family.example.com", auth2.serverUrlInput)
        assertEquals("alice", auth2.usernameInput)
        assertEquals("", auth2.passwordInput)
        assertEquals("", storage.load().token)
        assertEquals(listOf("https://family.example.com" to "tok_saved_0123456789abcdef0123456789"), cleared)
    }

    @Test
    fun runtime401ExpiresActiveSessionAndIgnoresStaleToken401() = runTest {
        val storage = InMemoryConnectionStorage()
        val pref = ConnectionPreference(storage, allowCleartext = true)
        val service = FakeAuthService().apply {
            loginHandler = { u, _, _ -> AuthSessionResult("tok_current_0123456789abcdef012345", u) }
        }
        val cleared = mutableListOf<Pair<String, String>>()
        val auth = AuthController(
            connection = pref,
            service = service,
            checkHealth = { HealthResult.Connected },
            onClearSession = { url, tok -> cleared += url to tok },
        )

        auth.updateServerUrlInput("http://127.0.0.1:8080")
        auth.updateUsernameInput("bob")
        auth.updatePasswordInput("password123")
        auth.submitLogin()
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)

        // Stale 401 from an old token must NOT log out the current user.
        auth.handleApiUnauthorized("tok_old_stale_token")
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
        assertTrue(cleared.isEmpty())

        // Real 401 from BotsState / TasksState on active token triggers clean session expiry.
        val bots = BotsState(
            load = { throw BotsException("unauthorized", 401) },
            create = { _, b -> b },
            update = { _, b -> b },
            onUnauthorized = auth::handleApiUnauthorized,
        )
        bots.setToken(auth.token)
        bots.refresh()

        assertEquals(SessionPhase.UNAUTHENTICATED, auth.phase)
        assertEquals("登录已失效，请重新登录", auth.sessionNotice)
        assertEquals("bob", auth.usernameInput)
        assertEquals("", storage.load().token)
        assertEquals(1, cleared.size)
    }

    @Test
    fun logoutAndAccountSwitchIsolateBotsTasksDraftsMiniAppCachesAndInFlightRequests() = runTest {
        val storage = InMemoryConnectionStorage()
        val pref = ConnectionPreference(storage, allowCleartext = true)
        val drafts = InMemoryDraftStorage()
        val tempRoot = createTempDirectory("abu-auth-isolation").toFile()
        try {
            val service = FakeAuthService().apply {
                loginHandler = { u, _, _ -> AuthSessionResult("tok_${u}_0123456789abcdef0123456789", u) }
                // Simulate server unreachable on logout: local wipe must still succeed!
                logoutHandler = { _, _ -> throw AuthException("offline", "connection_failed") }
            }

            val botAInFlight = CompletableDeferred<List<Bot>>()
            val taskAInFlight = CompletableDeferred<TaskList>()
            val bots = BotsState(
                load = { token ->
                    if (token.startsWith("tok_alice")) botAInFlight.await()
                    else listOf(Bot("abu", "阿布", "", BotAvatar.ABU, 1))
                },
                create = { _, b -> b },
                update = { _, b -> b },
            )
            val tasks = TasksState(
                loadTasks = { token, _, _ ->
                    if (token.startsWith("tok_alice")) taskAInFlight.await()
                    else TaskList(emptyList(), true, true)
                },
                createTask = { _, _, _, _ -> error("unused") },
                cancelTask = { _, _, _ -> error("unused") },
            )
            var chatSession = ChatSession("", drafts)

            val auth = AuthController(
                connection = pref,
                service = service,
                checkHealth = { HealthResult.Connected },
                onActivateSession = { _, tok, clear ->
                    if (clear) drafts.clearAll()
                    bots.resetSession(tok)
                    tasks.resetSession(tok)
                    chatSession = ChatSession(tok, drafts)
                },
                onClearSession = { prevUrl, prevTok ->
                    drafts.clearAll()
                    chatSession.cancelAll()
                    bots.resetSession("")
                    tasks.resetSession("")
                    if (prevTok.isNotBlank()) {
                        val id = todoIdentity(prevTok)
                        TodoCache(serverScopedCacheDir(tempRoot, "miniapps", prevUrl)).clearIdentity(id)
                        val genDir = serverScopedCacheDir(tempRoot, "generated-miniapps", prevUrl)
                        GeneratedCache(genDir).clearIdentity(id)
                        GeneratedOfflineEntries(genDir.resolve("native-directory")).clearIdentity(id)
                    }
                    chatSession = ChatSession("", drafts)
                },
            )

            // Login as Alice and populate drafts, caches, and start in-flight requests.
            auth.updateServerUrlInput("http://127.0.0.1:8080")
            auth.updateUsernameInput("alice")
            auth.updatePasswordInput("alicepass123")
            auth.submitLogin()

            val aliceToken = auth.token
            val aliceIdentity = todoIdentity(aliceToken)
            chatSession.forBot("abu").draft = "Alice 私密草稿"
            assertEquals("Alice 私密草稿", drafts.load("abu").text)

            val todoCache = TodoCache(serverScopedCacheDir(tempRoot, "miniapps", auth.serverUrl))
            val genDir = serverScopedCacheDir(tempRoot, "generated-miniapps", auth.serverUrl)
            val genCache = GeneratedCache(genDir)
            val genEntries = GeneratedOfflineEntries(genDir.resolve("native-directory"))
            todoCache.saveCatalog(aliceIdentity, AppCatalogEntry("personal-todo", "个人待办", "v3", listOf("v3")))
            genCache.storeJournal(
                aliceIdentity,
                "gen-alice",
                GeneratedJournal(GeneratedTimed(GeneratedSnapshot(1, parseGeneratedDocument("""{"u":"alice"}""")), 1000L)),
            )
            genEntries.save(aliceIdentity, GeneratedApp("gen-alice", "Alice应用", 1, 1, listOf(1)))
            assertNotNull(todoCache.catalog(aliceIdentity))
            assertTrue(genEntries.load(aliceIdentity).isNotEmpty())

            val staleBotsJob = launch { bots.refresh() }
            val staleTasksJob = launch { tasks.refresh() }
            runCurrent()

            // Logout Alice (even while server logout fails with network error).
            auth.logout()
            assertEquals(SessionPhase.UNAUTHENTICATED, auth.phase)
            assertEquals(1, service.logoutCalls.size)
            assertEquals("", auth.usernameInput)
            assertEquals("", drafts.load("abu").text)
            assertNull(todoCache.catalog(aliceIdentity))
            assertNull(genCache.journal(aliceIdentity, "gen-alice").timed)
            assertTrue(genEntries.load(aliceIdentity).isEmpty())

            // Login as Bob on another server and then resolve Alice's stale in-flight requests!
            auth.updateServerUrlInput("https://other.example.com")
            auth.updateUsernameInput("bob")
            auth.updatePasswordInput("bobpass123")
            auth.submitLogin()
            assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
            assertEquals("bob", auth.username)

            botAInFlight.complete(listOf(Bot("abu", "阿布", "", BotAvatar.ABU, 1), Bot("alice-secret", "Alice专属", "", BotAvatar.LEAF, 1)))
            taskAInFlight.complete(
                TaskList(
                    listOf(TaskRecord("t1", "Alice 任务", TaskStatus.COMPLETED, "", "", "私密结果", null)),
                    true,
                    true,
                ),
            )
            staleBotsJob.join()
            staleTasksJob.join()

            // Alice's stale async results MUST NOT appear in Bob's bots, tasks, or drafts!
            assertTrue(bots.bots.isEmpty())
            assertTrue(tasks.tasks.isEmpty())
            assertEquals("", chatSession.forBot("abu").draft)

            // Bob's fresh load only sees Bob's bots.
            bots.refresh()
            assertEquals(listOf("abu"), bots.bots.map { it.id })
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun legacyDevTokenFallbackRemainsCompatibleAndDoesNotLeakSecrets() {
        val storage = InMemoryConnectionStorage()
        val pref = ConnectionPreference(storage, allowCleartext = true)
        val auth = AuthController(
            connection = pref,
            service = FakeAuthService(),
            checkHealth = { HealthResult.Connected },
        )
        auth.updateServerUrlInput("http://127.0.0.1:8080")
        auth.updateDevTokenInput("d".repeat(32))
        assertTrue(auth.applyDevToken())
        assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
        assertEquals(AuthMode.DEV_TOKEN, auth.authMode)
        assertEquals("", auth.devTokenInput)
    }
}
