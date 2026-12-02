package local.abu

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import local.abu.data.AppAsset
import local.abu.data.AppCatalogEntry
import local.abu.data.AppManifest
import local.abu.data.AuthException
import local.abu.data.AuthIdentity
import local.abu.data.AuthSessionResult
import local.abu.data.AuthSessionInfo
import local.abu.data.AccountDeletionResult
import local.abu.data.GENERATED_FILES
import local.abu.data.GeneratedApp
import local.abu.data.GeneratedAppsClient
import local.abu.data.GeneratedAsset
import local.abu.data.GeneratedManifest
import local.abu.data.HealthResult
import local.abu.data.TodoItem
import local.abu.data.TodoSnapshot
import local.abu.data.TodoUpdate
import local.abu.data.parseGeneratedDocument
import local.abu.miniapps.GeneratedBundle
import local.abu.miniapps.GeneratedCache
import local.abu.miniapps.GeneratedJournal
import local.abu.miniapps.GeneratedTimed
import local.abu.miniapps.OfflineOnlyTodoService
import local.abu.miniapps.TodoAppId
import local.abu.miniapps.TodoBundle
import local.abu.miniapps.TodoCache
import local.abu.miniapps.TodoCommand
import local.abu.miniapps.TodoConnection
import local.abu.miniapps.TodoJournal
import local.abu.miniapps.TodoMime
import local.abu.miniapps.TodoService
import local.abu.miniapps.TodoState
import local.abu.miniapps.TimedTodo
import local.abu.miniapps.inspectOfflineRecoveryMiniApps
import local.abu.miniapps.todoIdentity
import local.abu.ui.model.AuthController
import local.abu.ui.model.AuthMode
import local.abu.ui.model.AuthService
import local.abu.ui.model.ConnectionPreference
import local.abu.ui.model.GeneratedOfflineEntries
import local.abu.ui.model.GeneratedUiState
import local.abu.ui.model.InMemoryConnectionStorage
import local.abu.ui.model.OfflineRecoveryScope
import local.abu.ui.model.SessionPhase
import local.abu.ui.model.StoredConnection
import local.abu.ui.model.serverScopedCacheDir
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OfflineRecoveryMiniAppsTest {

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun todoBundle(version: String = "v3"): TodoBundle {
        val html = "<!doctype html><html><body>todo-$version</body></html>".encodeToByteArray()
        val js = "window.todoVersion='$version';".encodeToByteArray()
        val css = "body{margin:0;}".encodeToByteArray()
        val bytes = mapOf("index.html" to html, "todo.js" to js, "todo.css" to css)
        val assets = TodoMime.map { (path, mime) ->
            val raw = bytes.getValue(path)
            AppAsset(path, mime, raw.size, sha256Hex(raw))
        }
        val manifest = AppManifest(1, TodoAppId, version, "index.html", listOf("todo.read", "todo.write"), assets)
        return TodoBundle(manifest, bytes)
    }

    private fun generatedBundle(appId: String = "gen-notes", version: Int = 1): GeneratedBundle {
        val files = mapOf(
            "index.html" to "<!doctype html><html><body>app-$appId-v$version</body></html>".encodeToByteArray(),
            "app.js" to "window.Abu={canSave:function(){return false;}};".encodeToByteArray(),
            "app.css" to "body{margin:0;}".encodeToByteArray(),
        )
        val assets = GENERATED_FILES.map { path ->
            val raw = files.getValue(path)
            val mime = when (path) {
                "index.html" -> "text/html; charset=utf-8"
                "app.js" -> "text/javascript; charset=utf-8"
                else -> "text/css; charset=utf-8"
            }
            GeneratedAsset(path, mime, raw.size, sha256Hex(raw))
        }
        val hash = sha256Hex(assets.joinToString("") { it.sha256 }.encodeToByteArray())
        val manifest = GeneratedManifest(1, appId, version, hash, "index.html", assets)
        return GeneratedBundle(manifest, files)
    }

    private class FakeAuthService(var meAction: suspend (String, String) -> AuthIdentity) : AuthService {
        override suspend fun login(username: String, password: String, baseUrl: String): AuthSessionResult = error("unused")
        override suspend fun register(username: String, password: String, inviteCode: String, baseUrl: String): AuthSessionResult = error("unused")
        override suspend fun me(token: String, baseUrl: String): AuthIdentity = meAction(token, baseUrl)
        override suspend fun logout(token: String, baseUrl: String) = Unit
        override suspend fun changePassword(token: String, currentPassword: String, newPassword: String, baseUrl: String) = Unit
        override suspend fun listSessions(token: String, baseUrl: String): List<AuthSessionInfo> = emptyList()
        override suspend fun revokeSession(token: String, sessionId: String, baseUrl: String) = Unit
        override suspend fun deleteAccount(token: String, currentPassword: String, confirmUsername: String, baseUrl: String): AccountDeletionResult =
            AccountDeletionResult.DELETED
    }

    @Test
    fun offlineRecoveryEligibilityRejects401403404AndDevModeAndAllowsOnlyNetworkOr5xxOutage() = runBlocking {
        val serverUrl = "https://home.example.test"
        val aliceToken = "tok_alice_0123456789abcdef0123456789"

        suspend fun probeRestore(action: suspend (String, String) -> AuthIdentity): AuthController {
            val storage = InMemoryConnectionStorage(
                StoredConnection(serverUrl, aliceToken, "alice", AuthMode.ACCOUNT),
            )
            val controller = AuthController(
                connection = ConnectionPreference(storage, allowCleartext = false),
                service = FakeAuthService(action),
                checkHealth = { HealthResult.Connected },
            )
            controller.restoreSession()
            return controller
        }

        // 1) 401 -> UNAUTHENTICATED, offlineRecoveryScope == null.
        val r401 = probeRestore { _, _ -> throw AuthException("unauthorized", "登录已失效", statusCode = 401) }
        assertEquals(SessionPhase.UNAUTHENTICATED, r401.phase)
        assertNull(r401.offlineRecoveryScope)

        // 2) 403 forbidden -> stays OFFLINE_RECOVERY (original error handling), BUT offlineRecoveryScope MUST be null!
        val r403 = probeRestore { _, _ -> throw AuthException("forbidden", "拒绝访问", statusCode = 403) }
        assertEquals(SessionPhase.OFFLINE_RECOVERY, r403.phase)
        assertEquals("", r403.token)
        assertNull(r403.offlineRecoveryScope)

        // 3) 404 not_found -> stays OFFLINE_RECOVERY (original error handling), BUT offlineRecoveryScope MUST be null!
        val r404 = probeRestore { _, _ -> throw AuthException("not_found", "未找到", statusCode = 404) }
        assertEquals(SessionPhase.OFFLINE_RECOVERY, r404.phase)
        assertEquals("", r404.token)
        assertNull(r404.offlineRecoveryScope)

        // 4) Real connection failure (IOException) -> OFFLINE_RECOVERY (NOT AUTHENTICATED!), token stays "",
        //    offlineRecoveryScope matches persisted verified family account!
        val rNet = probeRestore { _, _ -> throw IOException("Network unreachable") }
        assertEquals(SessionPhase.OFFLINE_RECOVERY, rNet.phase)
        assertEquals("", rNet.token)
        val scope = assertNotNull(rNet.offlineRecoveryScope)
        assertEquals(serverUrl, scope.serverUrl)
        assertEquals("alice", scope.username)
        assertEquals(aliceToken, scope.token)

        // 5) Switching account from recovery clears scope immediately!
        rNet.switchAccountFromRecovery()
        assertEquals(SessionPhase.UNAUTHENTICATED, rNet.phase)
        assertNull(rNet.offlineRecoveryScope)

        // 6) 503 transient server outage -> eligible offlineRecoveryScope.
        val r503 = probeRestore { _, _ -> throw AuthException("service_unavailable", "服务暂不可用", statusCode = 503) }
        assertEquals(SessionPhase.OFFLINE_RECOVERY, r503.phase)
        assertNotNull(r503.offlineRecoveryScope)

        // 7) Dev-token mode -> never enters OFFLINE_RECOVERY and scope is null.
        val devStorage = InMemoryConnectionStorage(
            StoredConnection(serverUrl, "dev_token_0123456789abcdef0123456789", "", AuthMode.DEV_TOKEN),
        )
        val devController = AuthController(
            connection = ConnectionPreference(devStorage, allowCleartext = false),
            service = FakeAuthService { _, _ -> error("unused") },
            checkHealth = { HealthResult.Connected },
        )
        assertEquals(SessionPhase.AUTHENTICATED, devController.phase)
        assertNull(devController.offlineRecoveryScope)
    }

    @Test
    fun offlineRecoveryInventoryIsolatesIdentityServerNeverSyncedAndTamperedCaches() {
        val dir = createTempDirectory("abu-recovery-inventory").toFile()
        try {
            val serverA = "https://home-a.example.test"
            val serverB = "https://home-b.example.test"
            val tokAlice = "tok_alice_0123456789abcdef0123456789"
            val tokBob = "tok_bob_9876543210fedcba9876543210"
            val idAlice = todoIdentity(tokAlice)

            // Seed Alice on Server A with:
            // - Todo: verified bundle ONLY (no confirmed snapshot) -> must NOT be available!
            val todoDirA = serverScopedCacheDir(dir, "miniapps", serverA)
            val todoCacheA = TodoCache(todoDirA)
            todoCacheA.saveBundle(idAlice, todoBundle("v3"))
            todoCacheA.prefer(idAlice, "v3")

            // - Generated App: verified bundle ONLY (no confirmed snapshot) -> must NOT be available!
            val genDirA = serverScopedCacheDir(dir, "generated-miniapps", serverA)
            val genCacheA = GeneratedCache(genDirA)
            val genEntriesA = GeneratedOfflineEntries(genDirA.resolve("native-directory"))
            val app = GeneratedApp("gen-notes", "家庭笔记", 1, 1, listOf(1))
            genCacheA.store(idAlice, generatedBundle("gen-notes", 1))
            genCacheA.select(idAlice, "gen-notes", 1)
            genEntriesA.save(idAlice, app)

            val scopeAliceA = OfflineRecoveryScope(serverA, "alice", tokAlice, 1L)
            val neverSynced = inspectOfflineRecoveryMiniApps(dir, scopeAliceA)
            assertFalse(neverSynced.todoAvailable)
            assertTrue(neverSynced.generatedApps.isEmpty())
            assertFalse(neverSynced.hasAnyApp)

            // Now save confirmed snapshots for Alice on Server A -> BOTH become available!
            todoCacheA.saveData(idAlice, TodoJournal(TimedTodo(TodoSnapshot(2, listOf(TodoItem("t1", "买菜", false))), 1000L)))
            genCacheA.storeJournal(
                idAlice,
                "gen-notes",
                GeneratedJournal(GeneratedTimed(local.abu.data.GeneratedSnapshot(3, parseGeneratedDocument("""{"note":"ok"}""")), 2000L)),
            )
            val ready = inspectOfflineRecoveryMiniApps(dir, scopeAliceA)
            assertTrue(ready.todoAvailable)
            assertEquals(2L, ready.todoRevision)
            assertEquals(listOf("gen-notes"), ready.generatedApps.map { it.app.id })
            assertEquals(3L, ready.generatedApps.single().revision)
            assertTrue(ready.hasAnyApp)

            // Bob on Server A MUST see ZERO of Alice's apps!
            val bobView = inspectOfflineRecoveryMiniApps(dir, OfflineRecoveryScope(serverA, "bob", tokBob, 1L))
            assertFalse(bobView.hasAnyApp)

            // Alice on Server B MUST see ZERO of Server A's apps!
            val serverBView = inspectOfflineRecoveryMiniApps(dir, OfflineRecoveryScope(serverB, "alice", tokAlice, 1L))
            assertFalse(serverBView.hasAnyApp)

            // Tampering cached bundle bytes on disk disqualifies that app!
            File(todoDirA, "$idAlice-$TodoAppId/bundle-v3").writeBytes("corrupted".encodeToByteArray())
            val afterTamper = inspectOfflineRecoveryMiniApps(dir, scopeAliceA)
            assertFalse(afterTamper.todoAvailable)
            assertEquals(1, afterTamper.generatedApps.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun offlineRecoveryReopenEditsBothTodoAndGeneratedWithZeroNetworkThenRestoresAndSyncsExplicitly() = runBlocking {
        val dir = createTempDirectory("abu-recovery-e2e").toFile()
        try {
            val serverUrl = "https://home.example.test"
            val token = "tok_alice_0123456789abcdef0123456789"
            val todoDir = serverScopedCacheDir(dir, "miniapps", serverUrl)
            val genDir = serverScopedCacheDir(dir, "generated-miniapps", serverUrl)
            val genEntries = GeneratedOfflineEntries(genDir.resolve("native-directory"))
            val appId = "gen-notes"
            val genApp = GeneratedApp(appId, "家庭笔记", 1, 1, listOf(1))
            val genBundle = generatedBundle(appId, 1)
            val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

            var serverOffline = false
            var todoSnap = TodoSnapshot(1, listOf(TodoItem("t1", "原待办", false)))
            var todoNetworkHits = 0
            val todoPuts = mutableListOf<TodoUpdate>()

            val onlineTodoService = object : TodoService {
                override suspend fun catalog(token: String): AppCatalogEntry {
                    todoNetworkHits++
                    if (serverOffline) throw local.abu.data.AppsException("connection_failed")
                    return AppCatalogEntry(TodoAppId, "个人待办", "v3", listOf("v1", "v2", "v3"))
                }
                override suspend fun download(token: String, version: String): TodoBundle {
                    todoNetworkHits++
                    if (serverOffline) throw local.abu.data.AppsException("connection_failed")
                    return todoBundle(version)
                }
                override suspend fun connect(token: String): TodoConnection {
                    todoNetworkHits++
                    if (serverOffline) throw local.abu.data.AppsException("connection_failed")
                    return TodoConnection(todoSnap) { update ->
                        todoNetworkHits++
                        todoPuts += update
                        todoSnap = TodoSnapshot(todoSnap.revision + 1, update.items)
                        todoSnap
                    }
                }
            }

            var genRev = 1L
            var genDoc = """{"note":"初始笔记","count":1}"""
            var genHttpHits = 0
            val genPuts = mutableListOf<String>()

            HttpClient(MockEngine { request ->
                genHttpHits++
                if (serverOffline) throw IllegalStateException("offline")
                val path = request.url.encodedPath
                when {
                    request.method == HttpMethod.Get && path == "/api/generated-apps" -> respond(
                        """{"apps":[{"id":"$appId","name":"家庭笔记","currentVersion":1,"revision":1,"versions":[1]}]}""",
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                    request.method == HttpMethod.Get && path == "/api/generated-apps/$appId/versions/1" -> {
                        val assetsJson = genBundle.manifest.assets.joinToString(",") {
                            """{"path":"${it.path}","mime":"${it.mime}","size":${it.size},"sha256":"${it.sha256}"}"""
                        }
                        respond(
                            """{"schemaVersion":1,"appId":"$appId","version":1,"hash":"${genBundle.manifest.hash}","entry":"index.html","assets":[$assetsJson]}""",
                            HttpStatusCode.OK,
                            jsonHeaders,
                        )
                    }
                    request.method == HttpMethod.Get && path.startsWith("/api/generated-apps/$appId/versions/1/assets/") -> {
                        val file = path.substringAfterLast('/')
                        val mime = genBundle.manifest.assets.single { it.path == file }.mime
                        respond(genBundle.bytes(file), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, mime))
                    }
                    request.method == HttpMethod.Post && path == "/api/generated-apps/$appId/session" -> respond(
                        """{"appToken":"apptok_0123456789abcdef","expiresAt":"2027-01-01T00:00:00Z"}""",
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                    request.method == HttpMethod.Get && path == "/api/generated-apps/$appId/data" -> respond(
                        """{"revision":$genRev,"document":$genDoc}""",
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                    request.method == HttpMethod.Put && path == "/api/generated-apps/$appId/data" -> {
                        val raw = request.body.toByteArray().decodeToString()
                        genPuts += raw
                        val payload = Json.parseToJsonElement(raw).jsonObject
                        genRev++
                        genDoc = payload.getValue("document").toString()
                        respond("""{"revision":$genRev,"document":$genDoc}""", HttpStatusCode.OK, jsonHeaders)
                    }
                    else -> error("unexpected ${request.method} $path")
                }
            }) { followRedirects = false }.use { http ->
                val genClient = GeneratedAppsClient(http) { serverUrl }

                // === Phase 1: Normal online session caches bundles + confirmed snapshots + initial offline drafts ===
                val todoOnline = TodoState(TodoCache(todoDir), onlineTodoService)
                todoOnline.setToken(token)
                todoOnline.open()
                assertEquals(1L, todoOnline.snapshot?.revision)

                val genOnline = GeneratedUiState(genClient, token, genDir, genEntries)
                genOnline.open(genApp, offline = false)
                assertEquals(1L, genOnline.page?.confirmed?.snapshot?.revision)

                // Go offline & make first draft before force-stop!
                serverOffline = true
                todoOnline.command(TodoCommand.Refresh)
                assertTrue(todoOnline.editOffline(TodoCommand.Add("强停前草稿")))
                todoOnline.close()

                genOnline.open(genApp, offline = true)
                genOnline.saveOfflineDraft(genOnline.page!!.page, parseGeneratedDocument("""{"note":"强停前生成草稿","count":2}"""))
                genOnline.retire()

                // === Phase 2: Force-stop & cold reopen while offline -> OFFLINE_RECOVERY ===
                val todoHitsBeforeRecovery = todoNetworkHits
                val genHitsBeforeRecovery = genHttpHits

                val storage = InMemoryConnectionStorage(
                    StoredConnection(serverUrl, token, "alice", AuthMode.ACCOUNT),
                )
                val auth = AuthController(
                    connection = ConnectionPreference(storage, allowCleartext = false),
                    service = FakeAuthService { _, _ ->
                        if (serverOffline) throw IOException("connect ECONNREFUSED")
                        AuthIdentity("alice")
                    },
                    checkHealth = { HealthResult.Connected },
                )
                auth.restoreSession()
                assertEquals(SessionPhase.OFFLINE_RECOVERY, auth.phase)
                assertEquals("", auth.token)
                val recoveryScope = assertNotNull(auth.offlineRecoveryScope)

                val inventory = inspectOfflineRecoveryMiniApps(dir, recoveryScope)
                assertTrue(inventory.todoAvailable)
                assertTrue(inventory.todoHasOfflineDraft)
                assertEquals(1, inventory.generatedApps.size)
                assertTrue(inventory.generatedApps.single().hasOfflineDraft)

                // Open Todo in offline-only recovery state: ZERO network calls even if refresh/sync/version callbacks fire!
                val recoveryTodo = TodoState(TodoCache(todoDir), OfflineOnlyTodoService, offlineOnly = true)
                recoveryTodo.setToken(recoveryScope.token)
                recoveryTodo.open()
                assertFalse(recoveryTodo.online)
                assertTrue(recoveryTodo.canEditOffline)
                assertEquals(listOf("原待办", "强停前草稿"), recoveryTodo.workingItems.map { it.text })

                // Invoking network-like actions in offline-only mode MUST be no-ops (0 HTTP calls)!
                recoveryTodo.refreshCatalog()
                recoveryTodo.command(TodoCommand.Refresh)
                recoveryTodo.switchVersion("v2")
                recoveryTodo.confirmSyncOfflineDraft()
                assertTrue(recoveryTodo.editOffline(TodoCommand.Add("恢复页续写草稿")))
                assertEquals(listOf("原待办", "强停前草稿", "恢复页续写草稿"), recoveryTodo.workingItems.map { it.text })
                recoveryTodo.close()
                recoveryTodo.setToken("")

                // Open Generated App in offline-only recovery state (client = null!): ZERO HTTP possible!
                val recoveryGen = GeneratedUiState(
                    client = null,
                    token = recoveryScope.token,
                    root = genDir,
                    offlineEntries = genEntries,
                    offlineOnly = true,
                )
                recoveryGen.open(genApp, offline = false) // Even if offline=false is passed, offlineOnly forces local offline!
                assertFalse(recoveryGen.page!!.online)
                assertTrue(recoveryGen.page!!.canEditOffline)
                assertEquals("强停前生成草稿", recoveryGen.page!!.offlineDraft?.document?.get("note")?.jsonPrimitive?.content)

                // Network-like actions MUST be no-ops in offline-only mode!
                recoveryGen.refreshData()
                recoveryGen.refreshCenter()
                recoveryGen.syncOfflineDraft(recoveryGen.page!!.page)

                // Continue editing offline draft via native editor AND controlled bridge offline propose!
                recoveryGen.saveOfflineDraft(recoveryGen.page!!.page, parseGeneratedDocument("""{"note":"恢复页原生续写","count":3}"""))
                assertNotNull(recoveryGen.runtime.portCommand(recoveryGen.page!!.page, """["propose",1,{"note":"恢复页桥接续写","count":4}]"""))
                val ticket = assertNotNull(recoveryGen.page!!.approval)
                assertTrue(ticket.offline)
                recoveryGen.confirm(recoveryGen.page!!.page, ticket)
                assertEquals("恢复页桥接续写", recoveryGen.page!!.offlineDraft?.document?.get("note")?.jsonPrimitive?.content)
                recoveryGen.retire()

                // Assert ZERO network requests across the ENTIRE offline recovery session!
                assertEquals(todoHitsBeforeRecovery, todoNetworkHits)
                assertEquals(genHitsBeforeRecovery, genHttpHits)
                assertTrue(todoPuts.isEmpty())
                assertTrue(genPuts.isEmpty())

                // === Phase 3: Network returns -> user retries restore -> AUTHENTICATED -> 0 auto-replay -> explicit sync ===
                serverOffline = false
                auth.restoreSession()
                assertEquals(SessionPhase.AUTHENTICATED, auth.phase)
                assertEquals(token, auth.token)
                assertNull(auth.offlineRecoveryScope)
                // ZERO auto-replay on login restore!
                assertTrue(todoPuts.isEmpty())
                assertTrue(genPuts.isEmpty())

                // Normal online Todo sees all 3 items (incl. recovery edit), 0 PUT until explicit confirmSyncOfflineDraft!
                val resumedTodo = TodoState(TodoCache(todoDir), onlineTodoService)
                resumedTodo.setToken(auth.token)
                resumedTodo.open()
                assertTrue(resumedTodo.online)
                assertEquals(listOf("原待办", "强停前草稿", "恢复页续写草稿"), resumedTodo.offlineDraft?.items?.map { it.text })
                assertTrue(todoPuts.isEmpty())
                resumedTodo.confirmSyncOfflineDraft()
                assertEquals(1, todoPuts.size)
                assertEquals(2L, resumedTodo.snapshot?.revision)
                assertNull(resumedTodo.offlineDraft)

                // Normal online Generated App sees recovery draft, 0 PUT until explicit syncOfflineDraft!
                val resumedGen = GeneratedUiState(genClient, auth.token, genDir, genEntries)
                resumedGen.open(genApp, offline = false)
                assertTrue(resumedGen.page!!.online)
                assertEquals("恢复页桥接续写", resumedGen.page!!.offlineDraft?.document?.get("note")?.jsonPrimitive?.content)
                assertTrue(genPuts.isEmpty())
                resumedGen.syncOfflineDraft(resumedGen.page!!.page)
                assertEquals(1, genPuts.size)
                assertEquals(2L, resumedGen.page!!.confirmed?.snapshot?.revision)
                assertEquals("恢复页桥接续写", resumedGen.page!!.confirmed?.snapshot?.document?.get("note")?.jsonPrimitive?.content)
                assertNull(resumedGen.page!!.offlineDraft)
                resumedGen.retire()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
