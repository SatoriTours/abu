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
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import local.abu.data.AppAsset
import local.abu.data.AppCatalogEntry
import local.abu.data.AppManifest
import local.abu.data.AppsClient
import local.abu.data.AppsException
import local.abu.data.GENERATED_FILES
import local.abu.data.GeneratedApp
import local.abu.data.GeneratedAppsClient
import local.abu.data.GeneratedAppsException
import local.abu.data.GeneratedAsset
import local.abu.data.GeneratedJob
import local.abu.data.GeneratedJobSummary
import local.abu.data.GeneratedManifest
import local.abu.data.GeneratedSnapshot
import local.abu.data.GeneratedUpdate
import local.abu.data.TodoItem
import local.abu.data.TodoSnapshot
import local.abu.data.TodoUpdate
import local.abu.data.parseGeneratedDocument
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import local.abu.miniapps.ClientTodoService
import local.abu.miniapps.GeneratedBundle
import local.abu.miniapps.GeneratedCache
import local.abu.miniapps.GeneratedRuntimeNetwork
import local.abu.miniapps.GeneratedRuntimeSource
import local.abu.miniapps.GeneratedRuntimeState
import local.abu.miniapps.TodoAppId
import local.abu.miniapps.TodoBundle
import local.abu.miniapps.TodoCache
import local.abu.miniapps.TodoCommand
import local.abu.miniapps.TodoConnection
import local.abu.miniapps.TodoMime
import local.abu.miniapps.TodoService
import local.abu.miniapps.TodoState
import local.abu.miniapps.TodoTheme
import local.abu.miniapps.todoIdentity
import local.abu.ui.model.GeneratedOfflineEntries
import local.abu.ui.model.GeneratedUiState
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MiniAppOfflineSyncTest {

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

    private inner class FakeTodoServer(var data: TodoSnapshot = TodoSnapshot(0, emptyList())) : TodoService {
        var offline = false
        var denyAuth = false
        var loseNextResponse = false
        val updates = mutableListOf<TodoUpdate>()
        private val applied = mutableMapOf<String, Pair<TodoUpdate, TodoSnapshot>>()

        override suspend fun catalog(token: String): AppCatalogEntry {
            if (denyAuth) throw AppsException("unauthorized", 401)
            if (offline) throw AppsException("connection_failed")
            return AppCatalogEntry(TodoAppId, "个人待办", "v3", listOf("v1", "v2", "v3"))
        }

        override suspend fun download(token: String, version: String): TodoBundle {
            if (denyAuth) throw AppsException("unauthorized", 401)
            if (offline) throw AppsException("connection_failed")
            val html = "<!doctype html><html><body>todo-$version</body></html>".encodeToByteArray()
            val js = "window.todoVersion='$version';".encodeToByteArray()
            val css = "body{margin:0;}".encodeToByteArray()
            val bytes = mapOf("index.html" to html, "todo.js" to js, "todo.css" to css)
            val assets = TodoMime.map { (path, mime) ->
                val raw = bytes.getValue(path)
                AppAsset(path, mime, raw.size, sha256Hex(raw))
            }
            return TodoBundle(AppManifest(1, TodoAppId, version, "index.html", listOf("todo.read", "todo.write"), assets), bytes)
        }

        override suspend fun connect(token: String): TodoConnection {
            if (denyAuth) throw AppsException("unauthorized", 401)
            if (offline) throw AppsException("connection_failed")
            return TodoConnection(data) { update ->
                updates += update
                if (denyAuth) throw AppsException("unauthorized", 401)
                if (offline) throw AppsException("connection_failed")
                applied[update.mutationId]?.let { (prev, saved) ->
                    if (prev != update) throw AppsException("mutation_conflict", 409)
                    if (loseNextResponse) {
                        loseNextResponse = false
                        throw AppsException("connection_failed", writeOutcomeUnknown = true)
                    }
                    return@TodoConnection saved
                }
                if (update.baseRevision != data.revision) throw AppsException("revision_conflict", 409)
                val saved = TodoSnapshot(data.revision + 1, update.items)
                data = saved
                applied[update.mutationId] = update to saved
                if (loseNextResponse) {
                    loseNextResponse = false
                    throw AppsException("connection_failed", writeOutcomeUnknown = true)
                }
                saved
            }
        }
    }

    @Test
    fun todoOfflineEditPersistsAcrossRestartMergesEditsAndSyncsIdempotentlyWithLostReceipt() = runTest {
        val dir = createTempDirectory("abu-todo-offline").toFile()
        try {
            val cache = TodoCache(dir)
            val server = FakeTodoServer(TodoSnapshot(1, listOf(TodoItem("i1", "买牛奶", false))))
            val state = TodoState(cache, server)

            // 1) Never synced offline -> editing is strictly forbidden.
            state.setToken("tok-alice-01")
            server.offline = true
            cache.saveBundle(todoIdentity("tok-alice-01"), todoBundle("v3"))
            state.open()
            assertFalse(state.canEditOffline)
            assertFalse(state.editOffline(TodoCommand.Add("不能创建")))
            assertNull(state.offlineDraft)
            assertTrue(server.updates.isEmpty())

            // 2) Connect online once to get confirmed snapshot rev 1, then disconnect.
            server.offline = false
            state.command(TodoCommand.Refresh)
            assertEquals(1L, state.snapshot?.revision)
            server.offline = true
            state.command(TodoCommand.Refresh)
            assertFalse(state.online)
            assertContains(state.pageState(TodoTheme.LIGHT), "\"online\":false")
            assertTrue(state.canEditOffline)

            // 3) Multiple offline edits (add, edit, toggle, delete) merge onto same baseSnapshot rev 1 with ZERO server writes!
            assertTrue(state.editOffline(TodoCommand.Edit("i1", "买全脂牛奶")))
            assertTrue(state.editOffline(TodoCommand.Toggle("i1", true)))
            assertTrue(state.editOffline(TodoCommand.Add("取快递")))
            assertTrue(state.editOffline(TodoCommand.Add("临时项")))
            val tempId = state.workingItems.last().id
            assertTrue(state.editOffline(TodoCommand.Delete(tempId)))

            assertTrue(server.updates.isEmpty())
            val draft = assertNotNull(state.offlineDraft)
            assertEquals(1L, draft.baseSnapshot.revision)
            assertEquals(5, draft.editCount)
            assertEquals(listOf("买全脂牛奶", "取快递"), draft.items.map { it.text })
            assertTrue(draft.items.first().done)
            // Confirmed snapshot remains untouched rev 1!
            assertEquals("买牛奶", state.snapshot?.items?.single()?.text)

            // 4) Cold restart preserves offlineDraft & confirmed snapshot, isolated from other identity.
            val otherUser = TodoState(cache, server)
            otherUser.setToken("tok-bob-02")
            assertNull(otherUser.offlineDraft)
            assertNull(otherUser.snapshot)

            val reopened = TodoState(cache, server)
            reopened.setToken("tok-alice-01")
            reopened.open()
            assertFalse(reopened.online)
            assertEquals(draft.items, reopened.offlineDraft?.items)
            assertEquals(1L, reopened.offlineDraft?.baseSnapshot?.revision)
            assertTrue(server.updates.isEmpty())

            // 5) Reconnect online -> refresh reads rev 1, ZERO server write until explicit confirmation!
            server.offline = false
            reopened.command(TodoCommand.Refresh)
            assertTrue(reopened.online)
            assertFalse(reopened.hasOfflineConflict)
            assertNotNull(reopened.offlineDraft)
            assertTrue(server.updates.isEmpty())

            // 6) Explicit sync with lost receipt -> server applies rev 2, local locks exact pending(mutationId, baseRevision, items).
            server.loseNextResponse = true
            reopened.confirmSyncOfflineDraft()
            assertEquals(1, server.updates.size)
            val lockedPending = assertNotNull(reopened.pending)
            assertNull(reopened.offlineDraft)
            assertFalse(reopened.canEditOffline) // Already-sent pending cannot be overwritten!

            // Reopen + refresh + retry sends EXACT SAME (mutationId, baseRevision, items) -> idempotent ACK, no duplicate!
            val afterCrash = TodoState(cache, server)
            afterCrash.setToken("tok-alice-01")
            afterCrash.open()
            assertEquals(lockedPending.update, afterCrash.pending?.update)
            afterCrash.command(TodoCommand.Retry)
            assertEquals(2, server.updates.size)
            assertEquals(server.updates[0], server.updates[1])
            assertNull(afterCrash.pending)
            assertEquals(2L, afterCrash.snapshot?.revision)
            assertEquals(listOf("买全脂牛奶", "取快递"), afterCrash.snapshot?.items?.map { it.text })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun todoTwoDeviceConflictSupportsCancelKeepRemoteKeepLocalMergeAndMidResolutionConflict() = runTest {
        val dir = createTempDirectory("abu-todo-conflict").toFile()
        try {
            val cache = TodoCache(dir)
            val baseItem = TodoItem("i1", "原待办", false)
            val server = FakeTodoServer(TodoSnapshot(1, listOf(baseItem)))
            val state = TodoState(cache, server)
            state.setToken("tok-alice-01")
            state.open()

            // Device A goes offline and edits i1.
            server.offline = true
            state.command(TodoCommand.Refresh)
            assertTrue(state.editOffline(TodoCommand.Edit("i1", "设备A改法")))

            // Device B updates i1 on server to rev 2.
            server.data = TodoSnapshot(2, listOf(TodoItem("i1", "设备B改法", true)))

            // Device A reconnects and refreshes -> conflict detected, Base/Remote/Local all intact, ZERO server write!
            server.offline = false
            state.command(TodoCommand.Refresh)
            assertTrue(state.online)
            assertTrue(state.hasOfflineConflict)
            assertEquals("原待办", state.offlineDraft?.baseSnapshot?.items?.single()?.text)
            assertEquals("设备B改法", state.snapshot?.items?.single()?.text)
            assertEquals("设备A改法", state.offlineDraft?.items?.single()?.text)
            assertTrue(server.updates.isEmpty())

            // Back out / do not decide yet -> draft stays intact on disk.
            assertNotNull(cache.data(todoIdentity("tok-alice-01")).offlineDraft)

            // Resource version rollback does NOT roll back confirmed snapshot or offline draft!
            state.switchVersion("v2")
            assertEquals("v2", state.bundle?.manifest?.version)
            assertEquals("设备B改法", state.snapshot?.items?.single()?.text)
            assertEquals("设备A改法", state.offlineDraft?.items?.single()?.text)

            // Server changes AGAIN to rev 3 while user is about to resolve against rev 2!
            server.data = TodoSnapshot(3, listOf(TodoItem("i1", "设备C再次修改", true)))
            val merged = listOf(TodoItem("i1", "合并A+B", true))
            state.resolveConflictSaveItems(merged)
            // Must reject with 409 conflict and keep pending(conflict=true) without silent overwrite!
            assertEquals(1, server.updates.size)
            assertEquals(2L, server.updates[0].baseRevision)
            assertTrue(state.pending?.conflict == true)
            assertEquals("设备C再次修改", server.data.items.single().text)

            // Refresh fetches rev 3, then explicit merged save succeeds with NEW baseRevision=3 and NEW mutationId!
            state.command(TodoCommand.Refresh)
            assertEquals(3L, state.snapshot?.revision)
            val finalMerged = listOf(TodoItem("i1", "合并A+B+C", true))
            state.resolveConflictSaveItems(finalMerged)
            assertEquals(2, server.updates.size)
            assertEquals(3L, server.updates[1].baseRevision)
            assertNotEquals(server.updates[0].mutationId, server.updates[1].mutationId)
            assertNull(state.pending)
            assertNull(state.offlineDraft)
            assertEquals(4L, state.snapshot?.revision)
            assertEquals("合并A+B+C", state.snapshot?.items?.single()?.text)

            // Also verify "Keep Remote" discards offline draft with ZERO server writes!
            server.offline = true
            state.command(TodoCommand.Refresh)
            assertTrue(state.editOffline(TodoCommand.Add("本地想丢弃")))
            server.offline = false
            server.data = TodoSnapshot(5, listOf(TodoItem("i1", "远端最新5", true)))
            state.command(TodoCommand.Refresh)
            assertTrue(state.hasOfflineConflict)
            val updatesBeforeKeepRemote = server.updates.size
            state.resolveConflictKeepRemote()
            assertEquals(updatesBeforeKeepRemote, server.updates.size)
            assertNull(state.offlineDraft)
            assertEquals("远端最新5", state.snapshot?.items?.single()?.text)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun generatedAppOfflineEditingSupportsNativeAndControlledBridgeWithZeroPrematureWritesAndConflictResolution() = runTest {
        val dir = createTempDirectory("abu-gen-offline").toFile()
        try {
            val appId = "gen-notes"
            val bundle = generatedBundle(appId, 1)
            val cache = GeneratedCache(dir)
            val idAlice = todoIdentity("tok-alice-01")
            val idBob = todoIdentity("tok-bob-02")
            var serverSnap = GeneratedSnapshot(1, parseGeneratedDocument("""{"title":"原笔记","count":1}"""))
            var offline = false
            var loseNextWrite = false
            val writes = mutableListOf<GeneratedUpdate>()
            val applied = mutableMapOf<String, Pair<GeneratedUpdate, GeneratedSnapshot>>()

            val source = object : GeneratedRuntimeSource {
                override suspend fun currentVersion(appId: String) = 1
                override suspend fun manifest(appId: String, version: Int) = bundle.manifest
                override suspend fun asset(manifest: GeneratedManifest, path: String, draft: String?) = bundle.bytes(path)
                override suspend fun job(id: String) = GeneratedJob(
                    summary = GeneratedJobSummary(id, "abu", appId, "draft", "ready", "测试预览"),
                    baseVersion = 0,
                    request = "preview",
                    manifest = bundle.manifest.copy(version = 0),
                    proposal = null,
                    error = null,
                    publishedVersion = null,
                )
                override suspend fun read(appId: String): GeneratedSnapshot {
                    if (offline) throw GeneratedAppsException("connection_failed")
                    return serverSnap
                }
                override suspend fun write(appId: String, update: GeneratedUpdate, current: () -> Boolean): GeneratedSnapshot {
                    writes += update
                    if (offline) throw GeneratedAppsException("connection_failed")
                    applied[update.mutationId]?.let { (prev, saved) ->
                        if (prev != update) throw GeneratedAppsException("mutation_conflict", 409)
                        if (loseNextWrite) {
                            loseNextWrite = false
                            throw GeneratedAppsException("connection_failed")
                        }
                        return saved
                    }
                    if (update.baseRevision != serverSnap.revision) throw GeneratedAppsException("revision_conflict", 409)
                    val saved = GeneratedSnapshot(serverSnap.revision + 1, update.document)
                    serverSnap = saved
                    applied[update.mutationId] = update to saved
                    if (loseNextWrite) {
                        loseNextWrite = false
                        throw GeneratedAppsException("connection_failed")
                    }
                    return saved
                }
            }

            // Seed another account's data to prove strict isolation.
            cache.store(idBob, bundle)
            cache.select(idBob, appId, 1)
            cache.storeJournal(
                idBob,
                appId,
                local.abu.miniapps.GeneratedJournal(
                    local.abu.miniapps.GeneratedTimed(GeneratedSnapshot(9, parseGeneratedDocument("""{"owner":"bob"}""")), 1000L),
                ),
            )

            // 1) Preview MUST reject offline draft saving!
            val runtime = GeneratedRuntimeState(source, dir, "tok-alice-01", { true }, {})
            val previewPage = runtime.openPreview("draft-1")
            assertFalse(runtime.state!!.canEditOffline)
            assertFailsWith<GeneratedAppsException> {
                runtime.saveOfflineDraft(previewPage, parseGeneratedDocument("""{"title":"hack"}"""))
            }

            // 2) Open published online once (verifies bundle + caches confirmed rev 1), then go offline!
            runtime.openPublished(appId, 1, online = true)
            runtime.close()
            offline = true

            val offlineRuntime = GeneratedRuntimeState(source, dir, "tok-alice-01", { true }, {})
            val page = offlineRuntime.openPublished(appId, online = false)
            assertFalse(offlineRuntime.state!!.online)
            assertTrue(offlineRuntime.state!!.canEditOffline)
            assertContains(offlineRuntime.state!!.webState(), "\"mode\":\"offline\"")

            // 3) Controlled webpage offline propose -> unconfirmed dismiss writes ZERO draft!
            assertNotNull(offlineRuntime.portCommand(page, """["propose",1,{"title":"网页提议未确认","count":2}]"""))
            val offlineTicket = assertNotNull(offlineRuntime.state!!.approval)
            assertTrue(offlineTicket.offline)
            assertNull(offlineRuntime.state!!.offlineDraft)
            offlineRuntime.dismiss(page, offlineTicket)
            assertNull(offlineRuntime.state!!.offlineDraft)
            assertTrue(writes.isEmpty())

            // Controlled webpage offline propose -> confirmed saves local draft (ZERO server write!).
            assertNotNull(offlineRuntime.portCommand(page, """["propose",1,{"title":"网页确认草稿","count":2}]"""))
            val confirmedTicket = assertNotNull(offlineRuntime.state!!.approval)
            offlineRuntime.confirm(page, confirmedTicket)
            assertTrue(writes.isEmpty())
            assertEquals("网页确认草稿", offlineRuntime.state!!.offlineDraft?.document?.get("title")?.jsonPrimitive?.content)
            assertEquals(1, offlineRuntime.state!!.offlineDraft?.editCount)

            // 4) Native compatible offline edit merges onto SAME baseSnapshot rev 1!
            offlineRuntime.saveOfflineDraft(page, parseGeneratedDocument("""{"title":"原生编辑合并","count":3}"""))
            assertTrue(writes.isEmpty())
            assertEquals(1L, offlineRuntime.state!!.offlineDraft?.baseSnapshot?.revision)
            assertEquals(2, offlineRuntime.state!!.offlineDraft?.editCount)
            assertContains(offlineRuntime.state!!.webState(), "\"mode\":\"offline\"")
            assertContains(offlineRuntime.state!!.webState(), "原生编辑合并")

            // 5) Cold restart preserves offline draft!
            offlineRuntime.close()
            val restarted = GeneratedRuntimeState(source, dir, "tok-alice-01", { true }, {})
            val reopenedPage = restarted.openPublished(appId, online = false)
            assertEquals("原生编辑合并", restarted.state!!.offlineDraft?.document?.get("title")?.jsonPrimitive?.content)
            assertEquals(1L, restarted.state!!.offlineDraft?.baseSnapshot?.revision)

            // 6) Device B changes server to rev 2 while Device A is offline!
            serverSnap = GeneratedSnapshot(2, parseGeneratedDocument("""{"title":"另一设备修改","count":1}"""))
            offline = false

            // Reconnect & refresh -> conflict detected, Base/Remote/Local all preserved, ZERO server writes!
            restarted.refresh(reopenedPage)
            assertTrue(restarted.state!!.online)
            assertTrue(restarted.state!!.hasOfflineConflict)
            assertEquals("原笔记", restarted.state!!.offlineDraft?.baseSnapshot?.document?.get("title")?.jsonPrimitive?.content)
            assertEquals("另一设备修改", restarted.state!!.confirmed?.snapshot?.document?.get("title")?.jsonPrimitive?.content)
            assertEquals("原生编辑合并", restarted.state!!.offlineDraft?.document?.get("title")?.jsonPrimitive?.content)
            assertTrue(writes.isEmpty())

            // Clean sync must refuse while conflicted!
            assertEquals("revision_conflict", assertFailsWith<GeneratedAppsException> {
                restarted.syncOfflineDraft(reopenedPage)
            }.code)
            assertTrue(writes.isEmpty())

            // Device C changes server AGAIN to rev 3 before Device A confirms merged resolution against rev 2!
            serverSnap = GeneratedSnapshot(3, parseGeneratedDocument("""{"title":"第三设备修改","count":9}"""))
            val mergeV1 = parseGeneratedDocument("""{"title":"合并1","count":3}""")
            assertEquals("revision_conflict", assertFailsWith<GeneratedAppsException> {
                restarted.resolveConflictSubmit(reopenedPage, mergeV1)
            }.code)
            assertEquals(1, writes.size)
            assertEquals(2L, writes[0].baseRevision)
            assertTrue(restarted.state!!.pending?.conflict == true)

            // Refresh fetches rev 3, then explicit merged submit with lost receipt -> idempotent retry succeeds and reads back!
            restarted.refresh(reopenedPage)
            assertEquals(3L, restarted.state!!.confirmed?.snapshot?.revision)
            loseNextWrite = true
            val finalMerged = parseGeneratedDocument("""{"title":"最终合并","count":9}""")
            assertFailsWith<GeneratedAppsException> {
                restarted.resolveConflictSubmit(reopenedPage, finalMerged)
            }
            assertEquals(2, writes.size)
            assertEquals(3L, writes[1].baseRevision)
            assertNotEquals(writes[0].mutationId, writes[1].mutationId)
            val lockedPending = assertNotNull(restarted.state!!.pending)
            assertFalse(lockedPending.conflict)
            // While pending write is locked, offline edit MUST be rejected!
            assertFailsWith<GeneratedAppsException> {
                restarted.saveOfflineDraft(reopenedPage, parseGeneratedDocument("""{"title":"不能覆盖"}"""))
            }

            restarted.refresh(reopenedPage)
            restarted.retry(reopenedPage)
            assertEquals(3, writes.size)
            assertEquals(writes[1], writes[2]) // exact same mutationId + baseRevision + document!
            assertNull(restarted.state!!.pending)
            assertNull(restarted.state!!.offlineDraft)
            assertEquals(4L, restarted.state!!.confirmed?.snapshot?.revision)
            assertEquals("最终合并", restarted.state!!.confirmed?.snapshot?.document?.get("title")?.jsonPrimitive?.content)

            // Verify read-back from server matches!
            restarted.refresh(reopenedPage)
            assertEquals("最终合并", restarted.state!!.confirmed?.snapshot?.document?.get("title")?.jsonPrimitive?.content)

            // Verify Bob's cached journal is completely untouched!
            assertEquals("bob", cache.journal(idBob, appId).timed?.snapshot?.document?.get("owner")?.jsonPrimitive?.content)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun realAppsAndGeneratedClientsEndToEndOfflineSyncAndKeepRemote() = runBlocking {
        val dir = createTempDirectory("abu-offline-e2e").toFile()
        try {
            val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
            val appId = "gen-budget"
            val genBundle = generatedBundle(appId, 1)
            var genRev = 1L
            var genDoc = """{"budget":100,"note":"init"}"""
            var offline = false
            val putRequests = mutableListOf<String>()

            HttpClient(MockEngine { request ->
                if (offline) throw IllegalStateException("offline")
                val path = request.url.encodedPath
                when {
                    request.method == HttpMethod.Get && path == "/api/generated-apps" -> respond(
                        """{"apps":[{"id":"$appId","name":"家庭预算","currentVersion":1,"revision":1,"versions":[1]}]}""",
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
                        val assetMime = genBundle.manifest.assets.single { it.path == file }.mime
                        respond(genBundle.bytes(file), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, assetMime))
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
                        val bodyStr = request.body.toByteArray().decodeToString()
                        putRequests += bodyStr
                        val payload = Json.parseToJsonElement(bodyStr).jsonObject
                        val baseRev = payload.getValue("baseRevision").jsonPrimitive.content.toLong()
                        if (baseRev != genRev) {
                            respond("""{"error":"revision_conflict"}""", HttpStatusCode.Conflict, jsonHeaders)
                        } else {
                            genRev++
                            genDoc = payload.getValue("document").toString()
                            respond("""{"revision":$genRev,"document":$genDoc}""", HttpStatusCode.OK, jsonHeaders)
                        }
                    }
                    else -> error("unexpected ${request.method} $path")
                }
            }) { followRedirects = false }.use { http ->
                val client = GeneratedAppsClient(http) { "https://home.example.com" }
                val ui = GeneratedUiState(
                    client = client,
                    token = "tok_alice_0123456789abcdef",
                    root = dir,
                    offlineEntries = GeneratedOfflineEntries(dir.resolve("entries")),
                )
                val app = GeneratedApp(appId, "家庭预算", 1, 1, listOf(1))
                ui.open(app, offline = false)
                assertEquals(1L, ui.page?.confirmed?.snapshot?.revision, "notice=${ui.notice}, page=${ui.page}")

                // Reopen offline -> edit via UI state -> ZERO server PUT!
                offline = true
                ui.open(app, offline = true)
                assertTrue(ui.page!!.canEditOffline)
                val page = ui.page!!.page
                ui.saveOfflineDraft(page, parseGeneratedDocument("""{"budget":250,"note":"离线修改"}"""))
                assertTrue(putRequests.isEmpty())
                assertEquals(250, ui.page?.offlineDraft?.document?.get("budget")?.jsonPrimitive?.content?.toInt())

                // Reconnect -> refresh -> clean sync succeeds & reads back via real GeneratedAppsClient!
                offline = false
                ui.refreshData()
                assertTrue(putRequests.isEmpty()) // Still ZERO writes before explicit sync confirmation!
                ui.syncOfflineDraft(ui.page!!.page)
                assertEquals(1, putRequests.size)
                assertEquals(2L, ui.page?.confirmed?.snapshot?.revision)
                assertEquals(250, ui.page?.confirmed?.snapshot?.document?.get("budget")?.jsonPrimitive?.content?.toInt())
                assertNull(ui.page?.offlineDraft)

                // Offline edit again + remote changes -> Keep Remote discards with ZERO PUT!
                offline = true
                ui.open(app, offline = true)
                ui.saveOfflineDraft(ui.page!!.page, parseGeneratedDocument("""{"budget":999,"note":"不要"}"""))
                offline = false
                genRev = 3L
                genDoc = """{"budget":300,"note":"远端版本"}"""
                ui.refreshData()
                assertTrue(ui.page!!.hasOfflineConflict)
                ui.resolveConflictKeepRemote(ui.page!!.page)
                assertEquals(1, putRequests.size) // Still only 1 PUT total!
                assertNull(ui.page?.offlineDraft)
                assertEquals(300, ui.page?.confirmed?.snapshot?.document?.get("budget")?.jsonPrimitive?.content?.toInt())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun offlineEditingEnforcesAuthDenialNeverSyncedStaleIdentityAndVersionRollbackBoundaries() = runTest {
        val dir = createTempDirectory("abu-offline-boundaries").toFile()
        try {
            // 1) Todo 401 denial blocks offline edit immediately.
            val todoCache = TodoCache(dir.resolve("todo"))
            val todoServer = FakeTodoServer(TodoSnapshot(1, listOf(TodoItem("i1", "原事项", false))))
            val todoState = TodoState(todoCache, todoServer)
            todoState.setToken("tok-alice-01")
            todoState.open()
            assertEquals(1L, todoState.snapshot?.revision)
            todoServer.denyAuth = true
            todoState.command(TodoCommand.Refresh)
            assertFalse(todoState.online)
            assertFalse(todoState.canEditOffline)
            assertFalse(todoState.editOffline(TodoCommand.Add("越权新增")))
            assertNull(todoState.offlineDraft)
            assertTrue(todoServer.updates.isEmpty())

            // 2) Generated App: never synced offline, invalid/oversized JSON, identity retirement, and version rollback.
            val genDir = dir.resolve("gen")
            val genCache = GeneratedCache(genDir)
            val appId = "gen-guard"
            val v1 = generatedBundle(appId, 1)
            val v2 = generatedBundle(appId, 2)
            val idAlice = todoIdentity("tok-alice-01")
            genCache.store(idAlice, v1)
            genCache.store(idAlice, v2)
            genCache.select(idAlice, appId, 2)

            var offline = true
            var activeIdentity = true
            val writes = mutableListOf<GeneratedUpdate>()
            val source = object : GeneratedRuntimeSource {
                override suspend fun currentVersion(appId: String) = 2
                override suspend fun manifest(appId: String, version: Int) = if (version == 1) v1.manifest else v2.manifest
                override suspend fun asset(manifest: GeneratedManifest, path: String, draft: String?) =
                    (if (manifest.version == 1) v1 else v2).bytes(path)
                override suspend fun job(id: String): GeneratedJob = error("unused")
                override suspend fun read(appId: String): GeneratedSnapshot {
                    if (offline) throw GeneratedAppsException("connection_failed")
                    return GeneratedSnapshot(5, parseGeneratedDocument("""{"k":"v5"}"""))
                }
                override suspend fun write(appId: String, update: GeneratedUpdate, current: () -> Boolean): GeneratedSnapshot {
                    writes += update
                    return GeneratedSnapshot(update.baseRevision + 1, update.document)
                }
            }

            // Never synced (no confirmed snapshot) -> offline edit strictly forbidden!
            val runtime = GeneratedRuntimeState(source, genDir, "tok-alice-01", { activeIdentity }, {})
            val neverSyncedPage = runtime.openPublished(appId, version = 2, online = false)
            assertNull(runtime.state!!.confirmed)
            assertFalse(runtime.state!!.canEditOffline)
            assertFailsWith<GeneratedAppsException> {
                runtime.saveOfflineDraft(neverSyncedPage, parseGeneratedDocument("""{"k":"nope"}"""))
            }

            // Go online once -> rev 5 confirmed -> go offline -> edit draft -> rollback resource v2 -> v1 preserves draft & data!
            offline = false
            runtime.refresh(neverSyncedPage)
            assertEquals(5L, runtime.state!!.confirmed?.snapshot?.revision)
            offline = true
            val v2Offline = runtime.openPublished(appId, version = 2, online = false)
            runtime.saveOfflineDraft(v2Offline, parseGeneratedDocument("""{"k":"local-draft"}"""))

            // Malformed / oversized JSON rejected by parseGeneratedDocument without touching existing draft.
            assertFailsWith<IllegalArgumentException> { parseGeneratedDocument("""[1,2,3]""") }
            assertFailsWith<IllegalArgumentException> { parseGeneratedDocument("""{"huge":"${"a".repeat(70_000)}"}""") }
            assertFailsWith<Exception> { parseGeneratedDocument("""{not-json""") }
            assertEquals("local-draft", runtime.state!!.offlineDraft?.document?.get("k")?.jsonPrimitive?.content)

            // Rollback resource version to v1 -> bundle switches to v1, data rev 5 & offlineDraft remain intact!
            val v1Offline = runtime.openPublished(appId, version = 1, online = false)
            assertEquals(1, v1Offline.bundle.manifest.version)
            assertEquals(5L, runtime.state!!.confirmed?.snapshot?.revision)
            assertEquals("local-draft", runtime.state!!.offlineDraft?.document?.get("k")?.jsonPrimitive?.content)

            // Identity switch / retirement -> late offline save & sync are rejected with zero side effects!
            activeIdentity = false
            assertFailsWith<GeneratedAppsException> {
                runtime.saveOfflineDraft(v1Offline, parseGeneratedDocument("""{"k":"late-edit"}"""))
            }
            assertFailsWith<GeneratedAppsException> {
                runtime.syncOfflineDraft(v1Offline)
            }
            assertTrue(writes.isEmpty())
            assertEquals("local-draft", genCache.journal(idAlice, appId).offlineDraft?.document?.get("k")?.jsonPrimitive?.content)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun todoSecond409PreservesOriginalBaseAcrossColdRestartAndReadsLegacyV1V2WithoutForgingBase() = runTest {
        val dir = createTempDirectory("abu-todo-second-409").toFile()
        try {
            val cache = TodoCache(dir)
            val idAlice = todoIdentity("tok-alice-01")
            val baseItems = listOf(TodoItem("i1", "共同基准v1", false))
            val server = FakeTodoServer(TodoSnapshot(1, baseItems))
            val state = TodoState(cache, server)
            state.setToken("tok-alice-01")
            state.open()

            // Device A goes offline and edits.
            server.offline = true
            state.command(TodoCommand.Refresh)
            assertTrue(state.editOffline(TodoCommand.Edit("i1", "设备A离线修改")))

            // Device B updates to rev 2; Device A refreshes -> initial 3-way conflict.
            server.data = TodoSnapshot(2, listOf(TodoItem("i1", "设备B改法v2", false)))
            server.offline = false
            state.command(TodoCommand.Refresh)
            assertTrue(state.canResolveConflict)
            assertEquals(TodoSnapshot(1, baseItems), state.conflictBaseSnapshot)

            // Device B updates AGAIN to rev 3 before Device A submits merged M1 against rev 2 -> real 409!
            server.data = TodoSnapshot(3, listOf(TodoItem("i1", "设备B再改v3", true)))
            val mergedM1 = listOf(TodoItem("i1", "合并候选M1", true))
            state.resolveConflictSaveItems(mergedM1)
            assertTrue(state.pending?.conflict == true)
            assertFalse(state.online)
            assertFalse(state.canResolveConflict) // Must require authorized refresh first!
            assertEquals(1, server.updates.size)

            // Cold restart BEFORE refresh -> persisted disk journal MUST keep original base rev 1 + candidate M1!
            val cold = TodoState(cache, server)
            cold.setToken("tok-alice-01")
            server.offline = true
            cold.open()
            assertTrue(cold.pending?.conflict == true)
            assertFalse(cold.canResolveConflict)
            assertEquals(TodoSnapshot(1, baseItems), cold.conflictBaseSnapshot)
            assertEquals(mergedM1, cold.conflictCandidateItems)
            assertEquals(1, server.updates.size) // Zero automatic writes on reopen!

            // Authorized online refresh reads rev 3 -> 3-way UI eligible with TRUE base rev 1, remote rev 3, candidate M1!
            server.offline = false
            cold.command(TodoCommand.Refresh)
            assertTrue(cold.canResolveConflict)
            assertEquals(TodoSnapshot(1, baseItems), cold.conflictBaseSnapshot)
            assertEquals(TodoSnapshot(3, listOf(TodoItem("i1", "设备B再改v3", true))), cold.snapshot)
            assertEquals(mergedM1, cold.conflictCandidateItems)
            assertEquals(1, server.updates.size) // Still zero automatic writes!

            // Final explicit merge submit against rev 3 succeeds with fresh mutationId and clears pending.
            val finalMerged = listOf(TodoItem("i1", "最终合并M2", true))
            cold.resolveConflictSaveItems(finalMerged)
            assertEquals(2, server.updates.size)
            assertEquals(3L, server.updates[1].baseRevision)
            assertNotEquals(server.updates[0].mutationId, server.updates[1].mutationId)
            assertNull(cold.pending)
            assertNull(cold.conflictBaseSnapshot)
            assertEquals(4L, cold.snapshot?.revision)
            assertEquals(finalMerged, cold.snapshot?.items)

            // Legacy v1 journal with conflicted pending (no offlineOrigin) -> reads cleanly, base is null (never forged!),
            // and after authorized refresh can still resolve without forced discard!
            val legacyDir = dir.resolve("legacy-v1-todo")
            val legacyCache = TodoCache(legacyDir)
            legacyCache.saveBundle(idAlice, todoBundle("v3"))
            val journalFile = File(legacyDir, "$idAlice-$TodoAppId/journal")
            DataOutputStream(FileOutputStream(journalFile)).use { out ->
                out.writeInt(1) // v1 format
                out.writeBoolean(true) // timed
                out.writeLong(1000L)
                out.writeLong(2L)
                out.writeInt(1); out.writeUTF("i1"); out.writeUTF("远端v2"); out.writeBoolean(false)
                out.writeBoolean(true) // pending
                out.writeUTF("11111111-1111-4111-8111-111111111111")
                out.writeLong(1L)
                out.writeInt(1); out.writeUTF("i1"); out.writeUTF("旧v1候选"); out.writeBoolean(true)
                out.writeUTF("""["edit","i1","旧v1候选"]""")
                out.writeBoolean(true) // conflict = true
            }
            val legacyServer = FakeTodoServer(TodoSnapshot(3, listOf(TodoItem("i1", "远端v3", false))))
            val legacyState = TodoState(legacyCache, legacyServer)
            legacyState.setToken("tok-alice-01")
            legacyState.open()
            assertTrue(legacyState.canResolveConflict)
            assertNull(legacyState.conflictBaseSnapshot) // Never forged!
            assertEquals("旧v1候选", legacyState.conflictCandidateItems?.single()?.text)
            legacyState.resolveConflictSaveItems(listOf(TodoItem("i1", "保留旧v1候选并提交", true)))
            assertNull(legacyState.pending)
            assertEquals(4L, legacyState.snapshot?.revision)
            assertEquals("保留旧v1候选并提交", legacyState.snapshot?.items?.single()?.text)

            // Ordinary online write hitting 409 MUST NOT forge an offline base!
            legacyServer.data = TodoSnapshot(5, listOf(TodoItem("i1", "其他设备在线改v5", false)))
            legacyState.command(TodoCommand.Add("普通在线新增"))
            assertTrue(legacyState.pending?.conflict == true)
            assertNull(legacyState.pending?.offlineOrigin)
            assertNull(legacyState.conflictBaseSnapshot)

            // Legacy v2 journal with offlineDraft reads cleanly!
            val legacyV2Dir = dir.resolve("legacy-v2-todo")
            val legacyV2Cache = TodoCache(legacyV2Dir)
            legacyV2Cache.saveBundle(idAlice, todoBundle("v3"))
            val v2File = File(legacyV2Dir, "$idAlice-$TodoAppId/journal")
            DataOutputStream(FileOutputStream(v2File)).use { out ->
                out.writeInt(2) // v2 format
                out.writeBoolean(true); out.writeLong(1000L); out.writeLong(1L)
                out.writeInt(1); out.writeUTF("i1"); out.writeUTF("v2基准"); out.writeBoolean(false)
                out.writeBoolean(false) // pending = null
                out.writeBoolean(true) // offlineDraft = present
                out.writeLong(1L); out.writeInt(1); out.writeUTF("i1"); out.writeUTF("v2基准"); out.writeBoolean(false)
                out.writeInt(1); out.writeUTF("i1"); out.writeUTF("v2草稿"); out.writeBoolean(true)
                out.writeLong(2000L); out.writeInt(2)
            }
            val loadedV2 = legacyV2Cache.data(idAlice)
            assertEquals("v2基准", loadedV2.offlineDraft?.baseSnapshot?.items?.single()?.text)
            assertEquals("v2草稿", loadedV2.offlineDraft?.items?.single()?.text)
            assertEquals(2, loadedV2.offlineDraft?.editCount)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun generatedSecond409PreservesOriginalBaseAndThreeWayUiEligibilityAcrossColdRestartAndLegacyV1() = runBlocking {
        val dir = createTempDirectory("abu-gen-second-409").toFile()
        try {
            val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
            val appId = "gen-plan"
            val genBundle = generatedBundle(appId, 1)
            val baseDocStr = """{"title":"原始计划v1","step":1}"""
            var genRev = 1L
            var genDoc = baseDocStr
            var offline = false
            val putPayloads = mutableListOf<JsonObject>()

            HttpClient(MockEngine { request ->
                if (offline) throw IllegalStateException("offline")
                val path = request.url.encodedPath
                when {
                    request.method == HttpMethod.Get && path == "/api/generated-apps" -> respond(
                        """{"apps":[{"id":"$appId","name":"旅行计划","currentVersion":1,"revision":1,"versions":[1]}]}""",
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
                        val assetMime = genBundle.manifest.assets.single { it.path == file }.mime
                        respond(genBundle.bytes(file), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, assetMime))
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
                        val payload = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        putPayloads += payload
                        val baseRev = payload.getValue("baseRevision").jsonPrimitive.content.toLong()
                        if (baseRev != genRev) {
                            respond("""{"error":"revision_conflict"}""", HttpStatusCode.Conflict, jsonHeaders)
                        } else {
                            genRev++
                            genDoc = payload.getValue("document").toString()
                            respond("""{"revision":$genRev,"document":$genDoc}""", HttpStatusCode.OK, jsonHeaders)
                        }
                    }
                    else -> error("unexpected ${request.method} $path")
                }
            }) { followRedirects = false }.use { http ->
                val client = GeneratedAppsClient(http) { "https://home.example.com" }
                val token = "tok_alice_0123456789abcdef"
                val app = GeneratedApp(appId, "旅行计划", 1, 1, listOf(1))
                val entries = GeneratedOfflineEntries(dir.resolve("entries"))

                val ui = GeneratedUiState(client, token, dir, entries)
                ui.open(app, offline = false)
                assertEquals(1L, ui.page?.confirmed?.snapshot?.revision)

                // A goes offline and edits locally.
                offline = true
                ui.open(app, offline = true)
                ui.saveOfflineDraft(ui.page!!.page, parseGeneratedDocument("""{"title":"A离线改法","step":2}"""))

                val localDraft = assertNotNull(ui.page?.offlineDraft)
                assertEquals("A离线改法", localDraft.document.getValue("title").jsonPrimitive.content)
                assertTrue(putPayloads.isEmpty())

                // B updates to rev 2; A refreshes -> initial 3-way conflict.
                offline = false
                genRev = 2L
                genDoc = """{"title":"B改法v2","step":1}"""
                ui.refreshData()
                assertTrue(ui.page!!.canResolveConflict)
                assertEquals(1L, ui.page!!.conflictBaseSnapshot?.revision)
                assertEquals("原始计划v1", ui.page!!.conflictBaseSnapshot?.document?.get("title")?.jsonPrimitive?.content)

                assertEquals(localDraft.document, ui.page?.conflictCandidateDocument)
                assertTrue(putPayloads.isEmpty())

                // B updates AGAIN to rev 3 before A submits merged M1 against rev 2 -> real 409!
                genRev = 3L
                genDoc = """{"title":"B再改v3","step":9}"""
                val mergedM1 = parseGeneratedDocument("""{"title":"合并M1","step":2}""")
                ui.resolveConflictSubmit(ui.page!!.page, mergedM1)
                assertEquals(1, putPayloads.size)
                assertTrue(ui.page!!.hasPendingConflict)
                assertFalse(ui.page!!.canResolveConflict) // Requires authorized refresh first!
                ui.retire()

                // Cold restart offline -> persisted journal retains TRUE base rev 1 + candidate M1, 0 writes!
                offline = true
                val coldUi = GeneratedUiState(client, token, dir, entries)
                coldUi.open(app, offline = true)
                assertTrue(coldUi.page!!.hasPendingConflict)
                assertFalse(coldUi.page!!.canResolveConflict)
                assertEquals(1L, coldUi.page!!.conflictBaseSnapshot?.revision)
                assertEquals("原始计划v1", coldUi.page!!.conflictBaseSnapshot?.document?.get("title")?.jsonPrimitive?.content)
                assertEquals("合并M1", coldUi.page!!.conflictCandidateDocument?.get("title")?.jsonPrimitive?.content)
                assertEquals(1, putPayloads.size)

                // Authorized refresh reads rev 3 -> production 3-way UI eligible with base rev 1, remote rev 3, candidate M1!
                offline = false
                coldUi.refreshData()
                assertTrue(coldUi.page!!.canResolveConflict)
                assertEquals(1L, coldUi.page!!.conflictBaseSnapshot?.revision)
                assertEquals("原始计划v1", coldUi.page!!.conflictBaseSnapshot?.document?.get("title")?.jsonPrimitive?.content)
                assertEquals(3L, coldUi.page!!.confirmed?.snapshot?.revision)
                assertEquals("B再改v3", coldUi.page!!.confirmed?.snapshot?.document?.get("title")?.jsonPrimitive?.content)
                assertEquals("合并M1", coldUi.page!!.conflictCandidateDocument?.get("title")?.jsonPrimitive?.content)
                assertEquals(1, putPayloads.size) // Still zero automatic writes!

                // Final explicit merge submit against rev 3 succeeds with fresh mutationId and reads back rev 4!
                val finalMerged = parseGeneratedDocument("""{"title":"最终合并M2","step":9}""")
                coldUi.resolveConflictSubmit(coldUi.page!!.page, finalMerged)
                assertEquals(2, putPayloads.size)
                assertEquals(3L, putPayloads[1].getValue("baseRevision").jsonPrimitive.content.toLong())
                assertNotEquals(
                    putPayloads[0].getValue("mutationId").jsonPrimitive.content,
                    putPayloads[1].getValue("mutationId").jsonPrimitive.content,
                )
                assertNull(coldUi.page!!.pending)
                assertNull(coldUi.page!!.conflictBaseSnapshot)
                assertEquals(4L, coldUi.page!!.confirmed?.snapshot?.revision)
                assertEquals("最终合并M2", coldUi.page!!.confirmed?.snapshot?.document?.get("title")?.jsonPrimitive?.content)
                coldUi.retire()

                // Legacy v1 generated journal with conflicted pending (no offlineOrigin) -> reads cleanly, base is null (never forged!),
                // and after authorized online open can resolve directly without forced discard!
                val legacyDir = dir.resolve("legacy-v1-gen")
                val legacyCache = GeneratedCache(legacyDir)
                val idAlice = todoIdentity(token)
                legacyCache.store(idAlice, genBundle)
                legacyCache.select(idAlice, appId, 1)
                val jFile = File(File(File(legacyDir, idAlice), appId), "journal")
                fun DataOutputStream.writeDoc(s: String) {
                    val b = s.encodeToByteArray(); writeInt(b.size); write(b)
                }
                DataOutputStream(FileOutputStream(jFile)).use { out ->
                    out.writeInt(1) // v1 format
                    out.writeBoolean(true); out.writeLong(1000L); out.writeLong(3L); out.writeDoc("""{"title":"旧远端v3"}""")
                    out.writeBoolean(true); out.writeUTF("legacy_mut_01"); out.writeLong(2L); out.writeBoolean(true); out.writeDoc("""{"title":"旧v1生成候选"}""")
                }
                val legacyUi = GeneratedUiState(client, token, legacyDir, GeneratedOfflineEntries(legacyDir.resolve("entries")))
                legacyUi.open(app, offline = false)
                assertTrue(legacyUi.page!!.canResolveConflict)
                assertNull(legacyUi.page!!.conflictBaseSnapshot) // Explicitly unavailable, never forged!
                assertEquals("旧v1生成候选", legacyUi.page!!.conflictCandidateDocument?.get("title")?.jsonPrimitive?.content)
                legacyUi.resolveConflictSubmit(legacyUi.page!!.page, parseGeneratedDocument("""{"title":"旧v1解决后提交"}"""))
                assertNull(legacyUi.page!!.pending)
                assertEquals(5L, legacyUi.page!!.confirmed?.snapshot?.revision)
                legacyUi.retire()

                // Legacy v2 generated journal with offlineDraft reads cleanly!
                val legacyV2Dir = dir.resolve("legacy-v2-gen")
                val legacyV2Cache = GeneratedCache(legacyV2Dir)
                legacyV2Cache.store(idAlice, genBundle)
                legacyV2Cache.select(idAlice, appId, 1)
                val v2File = File(File(File(legacyV2Dir, idAlice), appId), "journal")
                DataOutputStream(FileOutputStream(v2File)).use { out ->
                    out.writeInt(2) // v2 format
                    out.writeBoolean(true); out.writeLong(1000L); out.writeLong(1L); out.writeDoc("""{"title":"v2基准"}""")
                    out.writeBoolean(false) // pending = null
                    out.writeBoolean(true) // offlineDraft
                    out.writeLong(1L); out.writeDoc("""{"title":"v2基准"}"""); out.writeDoc("""{"title":"v2草稿"}""")
                    out.writeLong(2000L); out.writeInt(3)
                }
                val loadedGenV2 = legacyV2Cache.journal(idAlice, appId)
                assertEquals("v2基准", loadedGenV2.offlineDraft?.baseSnapshot?.document?.get("title")?.jsonPrimitive?.content)
                assertEquals("v2草稿", loadedGenV2.offlineDraft?.document?.get("title")?.jsonPrimitive?.content)
                assertEquals(3, loadedGenV2.offlineDraft?.editCount)
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
