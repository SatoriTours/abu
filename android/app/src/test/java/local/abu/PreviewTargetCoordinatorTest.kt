package local.abu

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import local.abu.data.Bot
import local.abu.data.BotAvatar
import local.abu.data.ChatClient
import local.abu.data.ChatMaterial
import local.abu.data.ChatSessionInfo
import local.abu.data.RoleModel
import local.abu.ui.model.ConnectionModelChoice
import local.abu.ui.model.ConnectionModelMode
import local.abu.ui.model.PreviewPrepareResult
import local.abu.ui.model.PreviewSendResult
import local.abu.ui.model.PreviewSessionsResult
import local.abu.ui.model.PreviewSessionPort
import local.abu.ui.ChatSession
import local.abu.ui.model.ConversationsPreviewPort
import local.abu.ui.model.InMemoryDraftStorage
import local.abu.ui.model.PreviewTargetCoordinator
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class PreviewTargetCoordinatorTest {
    private val requests = mutableListOf<String>()

    private class Port(
        private val chat: ChatClient,
        private val token: String,
    ) : PreviewSessionPort {
        val infos = mutableMapOf<Pair<String, String>, ChatSessionInfo>()
        val loaded = mutableSetOf<Pair<String, String>>()
        val messages = mutableSetOf<Pair<String, String>>()
        var onLoad: suspend (String, String) -> Unit = { _, _ -> }
        val applied = mutableListOf<Pair<String, List<ChatSessionInfo>>>()

        override fun info(botId: String, sessionId: String) = infos[botId to sessionId]
        override fun hasMessages(botId: String, sessionId: String) = (botId to sessionId) in messages
        override fun historyLoaded(botId: String, sessionId: String) = (botId to sessionId) in loaded
        override suspend fun loadHistory(botId: String, sessionId: String, isCurrent: () -> Boolean) {
            onLoad(botId, sessionId)
            chat.loadHistory(token, botId, sessionId = sessionId, limit = 50)
            loaded += botId to sessionId
        }
        override fun replaceSessions(botId: String, sessions: List<ChatSessionInfo>) {
            applied += botId to sessions
            infos.keys.removeAll { it.first == botId }
            sessions.forEach { infos[botId to it.id] = it }
        }

        override fun upsertSession(botId: String, updated: ChatSessionInfo) {
            infos[botId to updated.id] = updated
        }
    }

    @Test fun returnedToSameModelStillRequiresFreshMaterialPreview() = runTest {
        http().use { engine ->
            val chat = ChatClient(engine) { "https://home.example.com" }
            val port = Port(chat, "fixture-token")
            val target = "abu" to "work"
            val info = ChatSessionInfo("work", "abu", "工作", "", "", "selected", "fast", routingRevision = "first")
            port.infos[target] = info
            val coordinator = coordinator(engine, chat, port)
            val generation = coordinator.begin("abu", "work")
            val before = assertIs<PreviewPrepareResult.Ready>(coordinator.prepare(generation)).frozen
            port.infos[target] = info.copy(routingRevision = "later")
            val result = coordinator.confirmAndSend(
                generation, "m1", "待发送", before.modelId, before.destinationId, null, before.routingRevision,
            )
            assertIs<PreviewSendResult.Failed>(result)
            assertFalse(requests.any { it.startsWith("POST ") })
        }
    }

    private fun http(): HttpClient = HttpClient(MockEngine { request ->
        val body = (request.body as? io.ktor.http.content.TextContent)?.text.orEmpty()
        requests += request.method.value + " " + request.url.encodedPath + "|" + body
        when {
            request.method == HttpMethod.Get && request.url.encodedPath == "/api/chat/messages" ->
                respond(
                    """{"messages":[],"modelConfigured":true,"sessionId":"default"}""",
                    HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"),
                )
            request.method == HttpMethod.Put && request.url.encodedPath.endsWith("/model") ->
                respond(
                    """{"id":"default","botId":"abu","title":"默认对话","createdAt":"","updatedAt":"","modelSource":"selected","modelId":"fast"}""",
                    HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"),
                )
            else -> respond("{}", HttpStatusCode.NotFound)
        }
    })

    private fun coordinator(
        http: HttpClient,
        chat: ChatClient,
        port: Port,
        bots: List<Bot> = listOf(Bot("abu", "阿布", "", BotAvatar.ABU, 1, "")),
        models: List<RoleModel> = listOf(
            RoleModel("", "默认", vision = false, destinationId = "srv"),
            RoleModel("fast", "快速", vision = false, destinationId = "fast-route"),
            RoleModel("vision", "视觉", vision = true, destinationId = "vision-route"),
        ),
        choice: () -> ConnectionModelChoice = { ConnectionModelChoice(ConnectionModelMode.SELECTED, "fast") },
    ) = PreviewTargetCoordinator(
        chat = chat,
        token = { "token-0123456789abcdef0123456789" },
        identityEpoch = { 1L },
        choice = choice,
        sessions = port,
        bots = { bots },
        models = { models },
    )

    @Test
    fun closedPreviewCannotPublishALateHistory401() = runTest {
        val requested = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Unit>()
        HttpClient(MockEngine { req ->
            assertEquals("/api/chat/messages", req.url.encodedPath)
            requested.complete(Unit)
            reply.await()
            respond("{}", HttpStatusCode.Unauthorized)
        }).use { http ->
            val chat = ChatClient(http) { "https://home.example.com" }
            val session = ChatSession("token")
            session.setSessions("abu", listOf(ChatSessionInfo("default", "abu", "默认", "", "")))
            var unauthorized = 0
            val coordinator = PreviewTargetCoordinator(
                chat, { "token" }, { 1L }, { ConnectionModelChoice(ConnectionModelMode.SELECTED, "fast") },
                ConversationsPreviewPort(session, chat, { "token" }, { unauthorized++ }),
                { emptyList() }, { emptyList() },
            )
            val id = coordinator.begin("abu", "default")
            val preparing = launch { assertIs<PreviewPrepareResult.Stale>(coordinator.prepare(id)) }
            requested.await()
            coordinator.invalidate()
            reply.complete(Unit)
            preparing.join()
            assertEquals(0, unauthorized)
            assertNull(session.forBot("abu").error)
        }
    }

    @Test
    fun existingSnapshotDoesNotWriteAndTargetChangeBlocksStaleGeneration() = runTest {
        val client = http()
        val chat = ChatClient(client) { "https://home.example.com" }
        val token = "token-0123456789abcdef0123456789"
        val port = Port(chat, token)
        port.infos["abu" to "default"] = ChatSessionInfo("default", "abu", "默认", "", "", "selected", "fast")
        port.loaded += "abu" to "default"
        val coordinator = coordinator(client, chat, port)

        val genA = coordinator.begin("abu", "default")
        val prepared = coordinator.prepare(genA)
        assertIs<PreviewPrepareResult.Ready>(prepared)
        assertTrue(requests.none { it.startsWith("PUT") })

        // Switch target before confirmation: the old generation must not write or send.
        val genB = coordinator.begin("abu", "other")
        assertFalse(coordinator.isCurrent(genA))
        assertEquals(PreviewPrepareResult.Stale, coordinator.prepare(genA))
        assertTrue(requests.none { it.startsWith("PUT") || it.startsWith("POST") })
        assertTrue(coordinator.isCurrent(genB))
    }

    @Test
    fun unsetPreferenceAndSwitchedTargetNeverWritesOrSends() = runTest {
        val client = http()
        val chat = ChatClient(client) { "https://home.example.com" }
        val port = Port(chat, "token-0123456789abcdef0123456789")
        port.infos["abu" to "default"] = ChatSessionInfo("default", "abu", "默认", "", "")
        val coordinator = coordinator(
            client, chat, port,
            choice = { ConnectionModelChoice(ConnectionModelMode.UNSET) },
        )
        val oldGeneration = coordinator.begin("abu", "default")
        coordinator.begin("abu", "other")
        assertEquals(PreviewPrepareResult.Stale, coordinator.prepare(oldGeneration))
        assertTrue(requests.none { it.startsWith("PUT") || it.startsWith("POST") })
    }

    @Test
    fun slowLoadAcrossABADoesNotApplyOldRequest() = runTest {
        val client = http()
        val chat = ChatClient(client) { "https://home.example.com" }
        val port = Port(chat, "token-0123456789abcdef0123456789")
        port.infos["abu" to "default"] = ChatSessionInfo("default", "abu", "A", "", "")
        port.infos["abu" to "b"] = ChatSessionInfo("b", "abu", "B", "", "", "selected", "fast")
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        port.onLoad = { _, session ->
            if (session == "default") {
                started.complete(Unit)
                gate.await()
            }
        }
        val coordinator = coordinator(client, chat, port)

        val genA = coordinator.begin("abu", "default")
        val job = launch { coordinator.prepare(genA) }
        started.await()
        coordinator.begin("abu", "b")
        coordinator.begin("abu", "default")
        gate.complete(Unit)
        job.join()
        assertTrue(requests.none { it.startsWith("PUT") || it.startsWith("POST") })
    }

    @Test
    fun roleSwitchLoadsAutoSelectedVisionSessionWithoutExtraSelection() = runTest {
        val client = http()
        val chat = ChatClient(client) { "https://home.example.com" }
        val port = Port(chat, "token-0123456789abcdef0123456789")
        port.infos["pics" to "default"] =
            ChatSessionInfo("default", "pics", "默认", "", "", "selected", "vision")
        val bots = listOf(
            Bot("abu", "阿布", "", BotAvatar.ABU, 1, ""),
            Bot("pics", "图片", "", BotAvatar.ABU, 1, "fast"),
        )
        val coordinator = coordinator(client, chat, port, bots = bots)

        // Role switch auto-selects the session; preparation loads its own route (vision) once.
        val gen = coordinator.begin("pics", "default")
        val prepared = coordinator.prepare(gen)
        val ready = assertIs<PreviewPrepareResult.Ready>(prepared)
        assertTrue(ready.frozen.vision)
        assertEquals("vision", ready.frozen.modelId)
        assertEquals("vision-route", ready.frozen.destinationId)
    }

    @Test
    fun coldPreviewLoadsBothSessionsAndOnlySendsToTheExplicitlyConfirmedTarget() = runTest {
        val posted = mutableListOf<String>()
        val headers = headersOf(HttpHeaders.ContentType, "application/json")
        HttpClient(MockEngine { req ->
            if (req.method == HttpMethod.Get) assertEquals("abu", req.url.parameters["botId"])
            when (req.method to req.url.encodedPath) {
                HttpMethod.Get to "/api/chat/sessions" -> respond(
                    """{"sessions":[{"id":"default","botId":"abu","title":"默认","createdAt":"","updatedAt":""},
                        {"id":"research","botId":"abu","title":"调查","createdAt":"","updatedAt":"","modelSource":"selected","modelId":"fast"}]}""",
                    HttpStatusCode.OK, headers,
                )
                HttpMethod.Get to "/api/chat/messages" -> {
                    assertEquals("research", req.url.parameters["sessionId"])
                    respond("""{"messages":[],"modelConfigured":true,"sessionId":"research"}""", HttpStatusCode.OK, headers)
                }
                HttpMethod.Post to "/api/chat/messages" -> {
                    posted += req.body.toByteArray().decodeToString()
                    respond(
                        """{"id":"m1","content":"合成材料","createdAt":"now","botId":"abu","sessionId":"research","materialName":"合成材料.txt"}""",
                        HttpStatusCode.Created, headers,
                    )
                }
                else -> error("Unexpected preview request: ${req.method} ${req.url.encodedPath}")
            }
        }) { followRedirects = false }.use { http ->
            val token = "token-0123456789abcdef0123456789"
            val chat = ChatClient(http) { "https://home.example.com" }
            val cold = ChatSession(token, InMemoryDraftStorage())
            val coordinator = PreviewTargetCoordinator(
                chat, { token }, { 1L }, { ConnectionModelChoice(ConnectionModelMode.UNSET) },
                ConversationsPreviewPort(cold, chat, { token }),
                { listOf(Bot("abu", "阿布", "", BotAvatar.ABU, 1, "")) },
                { listOf(RoleModel("fast", "快速", false, "fast-route")) },
            )
            assertEquals(listOf("default"), cold.sessionsForBot("abu").map { it.id })
            val entry = coordinator.begin("abu", cold.activeSessionId("abu"))
            val listing = assertIs<PreviewSessionsResult.Loaded>(coordinator.loadSessions(entry, "abu"))
            assertEquals(listOf("default", "research"), listing.sessions.map { it.id })
            val choice = coordinator.begin("abu", "research")
            val route = assertIs<PreviewPrepareResult.Ready>(coordinator.prepare(choice))
            assertTrue(posted.isEmpty())
            assertEquals(PreviewSendResult.Stale, coordinator.confirmAndSend(entry, "m1", "合成材料", "fast", "fast-route", null))
            val attachment = ChatMaterial("合成材料.txt", "text/plain", "无隐私的样本", "fast", "fast-route")
            assertIs<PreviewSendResult.Sent>(
                coordinator.confirmAndSend(choice, "m1", "合成材料", route.frozen.modelId, route.frozen.destinationId, attachment),
            )
            val sent = Json.parseToJsonElement(posted.single()).jsonObject
            assertEquals("research", sent.getValue("sessionId").jsonPrimitive.content)
            assertEquals("abu", sent.getValue("botId").jsonPrimitive.content)
            assertEquals("合成材料.txt", sent.getValue("material").jsonObject.getValue("name").jsonPrimitive.content)
        }
    }

    @Test
    fun staleDirectoryForFirstACannotReplaceSelectionAndConfirmPostsToA2() = runTest {
        val gate = CompletableDeferred<Unit>()
        var listCalls = 0
        val requests = mutableListOf<String>()
        val http = HttpClient(MockEngine { request ->
            val body = (request.body as? io.ktor.http.content.TextContent)?.text.orEmpty()
            requests += request.method.value + " " + request.url.encodedPath + "|" + body
            when {
                request.method == HttpMethod.Get && request.url.encodedPath == "/api/chat/sessions" -> {
                    listCalls++
                    if (listCalls == 1) gate.await()
                    respond(
                        """{"sessions":[{"id":"default","botId":"abu","title":"默认","createdAt":"","updatedAt":""},""" +
                            """{"id":"a1","botId":"abu","title":"A1","createdAt":"","updatedAt":"","modelSource":"selected","modelId":"fast"},""" +
                            """{"id":"a2","botId":"abu","title":"A2","createdAt":"","updatedAt":"","modelSource":"selected","modelId":"fast"}]}""",
                        HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
                request.method == HttpMethod.Get && request.url.encodedPath == "/api/chat/messages" ->
                    respond("""{"messages":[],"modelConfigured":true,"sessionId":"a2"}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                request.method == HttpMethod.Post && request.url.encodedPath == "/api/chat/messages" ->
                    respond(
                        """{"id":"m1","content":"p","createdAt":"now","botId":"abu","sessionId":"a2"}""",
                        HttpStatusCode.Created, headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                else -> respond("{}", HttpStatusCode.NotFound, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }) { followRedirects = false }
        val chat = ChatClient(http) { "https://home.example.com" }
        val conversations = ChatSession("token-0123456789abcdef0123456789", InMemoryDraftStorage())
        conversations.setSessions("abu", listOf(
            ChatSessionInfo("default", "abu", "默认", "", ""),
            ChatSessionInfo("a1", "abu", "A1", "", "", "selected", "fast"),
            ChatSessionInfo("a2", "abu", "A2", "", "", "selected", "fast"),
        ))
        conversations.selectSession("abu", "a1")
        val coordinator = PreviewTargetCoordinator(
            chat = chat,
            token = { "token-0123456789abcdef0123456789" },
            identityEpoch = { 1L },
            choice = { ConnectionModelChoice(ConnectionModelMode.UNSET) },
            sessions = ConversationsPreviewPort(conversations, chat, { "token-0123456789abcdef0123456789" }),
            bots = { listOf(Bot("abu", "阿布", "", BotAvatar.ABU, 1, "")) },
            models = { listOf(RoleModel("", "默认", false, "srv"), RoleModel("fast", "快速", false, "fast-route")) },
        )
        val firstGeneration = coordinator.begin("abu", "a1")
        val oldJob = launch { coordinator.loadSessions(firstGeneration, "abu") }
        runCurrent()
        // The user picks A2 before the first directory response returns.
        val secondGeneration = coordinator.begin("abu", "a2")
        conversations.selectSession("abu", "a2")
        gate.complete(Unit)
        oldJob.join()
        assertEquals(listOf("default", "a1", "a2"), conversations.sessionsForBot("abu").map { it.id })
        assertEquals("a2", conversations.activeSessionId("abu"))
        assertTrue(coordinator.isCurrent(secondGeneration))

        // A valid second refresh may replace the directory, then the real confirm POST goes to A2.
        val refreshed = coordinator.loadSessions(secondGeneration, "abu")
        assertIs<local.abu.ui.model.PreviewSessionsResult.Loaded>(refreshed)
        val sent = coordinator.confirmAndSend(
            targetGeneration = secondGeneration,
            messageId = "m1",
            prompt = "p",
            expectedModelId = "fast",
            expectedDestinationId = "fast-route",
            material = null,
        )
        assertIs<local.abu.ui.model.PreviewSendResult.Sent>(sent)
        assertEquals(1, requests.count { it.startsWith("POST /api/chat/messages") })
        assertTrue(requests.last().contains("a2"))
        http.close()
    }

    @Test
    fun closedAndReopenedPreviewIgnoresOldDirectoryResponse() = runTest {
        val gate = CompletableDeferred<Unit>()
        var first = true
        val requests = mutableListOf<String>()
        val http = HttpClient(MockEngine { request ->
            requests += request.method.value + " " + request.url.encodedPath
            when {
                request.method == HttpMethod.Get && request.url.encodedPath == "/api/chat/sessions" -> {
                    if (first) {
                        first = false
                        gate.await()
                    }
                    respond(
                        """{"sessions":[{"id":"default","botId":"abu","title":"默认","createdAt":"","updatedAt":""},""" +
                            """{"id":"a2","botId":"abu","title":"A2","createdAt":"","updatedAt":"","modelSource":"selected","modelId":"fast"}]}""",
                        HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
                else -> respond("{}", HttpStatusCode.NotFound, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }) { followRedirects = false }
        val chat = ChatClient(http) { "https://home.example.com" }
        val conversations = ChatSession("token-0123456789abcdef0123456789", InMemoryDraftStorage())
        conversations.setSessions("abu", listOf(ChatSessionInfo("default", "abu", "默认", "", "")))
        val coordinator = PreviewTargetCoordinator(
            chat, { "token-0123456789abcdef0123456789" }, { 1L },
            { ConnectionModelChoice(ConnectionModelMode.UNSET) },
            ConversationsPreviewPort(conversations, chat, { "token-0123456789abcdef0123456789" }),
            { listOf(Bot("abu", "阿布", "", BotAvatar.ABU, 1, "")) },
            { listOf(RoleModel("", "默认", false, "srv")) },
        )
        val oldGeneration = coordinator.begin("abu", "default")
        val job = launch { coordinator.loadSessions(oldGeneration, "abu") }
        runCurrent()
        coordinator.invalidate()
        val reopened = coordinator.begin("abu", "default")
        gate.complete(Unit)
        job.join()
        assertEquals(listOf("default"), conversations.sessionsForBot("abu").map { it.id })
        assertTrue(coordinator.isCurrent(reopened))
        assertFalse(coordinator.isCurrent(oldGeneration))
        http.close()
    }

    @Test
    fun defaultSnapshotPutUpsertsOnlyDefaultAndKeepsOtherSelection() = runTest {
        var putGate: CompletableDeferred<Unit>? = null
        val http = HttpClient(MockEngine { request ->
            when {
                request.method == HttpMethod.Get && request.url.encodedPath == "/api/chat/messages" ->
                    respond("""{"messages":[],"modelConfigured":true,"sessionId":"default"}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                request.method == HttpMethod.Put && request.url.encodedPath.endsWith("/model") -> {
                    putGate?.await()
                    respond(
                        """{"id":"default","botId":"abu","title":"默认","createdAt":"","updatedAt":"","modelSource":"selected","modelId":"fast"}""",
                        HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
                else -> respond("{}", HttpStatusCode.NotFound, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }) { followRedirects = false }
        val chat = ChatClient(http) { "https://home.example.com" }
        val conversations = ChatSession("token-0123456789abcdef0123456789", InMemoryDraftStorage())
        conversations.setSessions("abu", listOf(
            ChatSessionInfo("default", "abu", "默认", "", ""),
            ChatSessionInfo("other", "abu", "其他", "", "", "selected", "vision"),
        ))
        conversations.selectSession("abu", "other")
        val coordinator = PreviewTargetCoordinator(
            chat, { "token-0123456789abcdef0123456789" }, { 1L },
            { ConnectionModelChoice(ConnectionModelMode.SELECTED, "fast") },
            ConversationsPreviewPort(conversations, chat, { "token-0123456789abcdef0123456789" }),
            { listOf(Bot("abu", "阿布", "", BotAvatar.ABU, 1, "")) },
            { listOf(RoleModel("", "默认", false, "srv"), RoleModel("fast", "快速", false, "fast-route"), RoleModel("vision", "视觉", true, "vision-route")) },
        )
        val generation = coordinator.begin("abu", "default")
        assertIs<PreviewPrepareResult.Ready>(coordinator.prepare(generation))
        assertEquals(listOf("default", "other"), conversations.sessionsForBot("abu").map { it.id })
        assertEquals("other", conversations.activeSessionId("abu"))
        assertEquals("fast", conversations.sessionsForBot("abu").first { it.id == "default" }.modelId)
        assertEquals("vision", conversations.sessionsForBot("abu").first { it.id == "other" }.modelId)

        // A delayed PUT whose selection changed before the response must not overwrite either row.
        conversations.setSessions("abu", listOf(
            ChatSessionInfo("default", "abu", "默认", "", ""),
            ChatSessionInfo("other", "abu", "其他", "", "", "selected", "vision"),
        ))
        conversations.selectSession("abu", "other")
        val delayedGate = CompletableDeferred<Unit>()
        putGate = delayedGate
        val delayedGeneration = coordinator.begin("abu", "default")
        val job = launch { coordinator.prepare(delayedGeneration) }
        runCurrent()
        coordinator.begin("abu", "other")
        delayedGate.complete(Unit)
        job.join()
        assertEquals(listOf("default", "other"), conversations.sessionsForBot("abu").map { it.id })
        assertEquals("", conversations.sessionsForBot("abu").first { it.id == "default" }.modelId)
        assertEquals("vision", conversations.sessionsForBot("abu").first { it.id == "other" }.modelId)
        assertEquals("other", conversations.activeSessionId("abu"))
        http.close()
    }

    @Test
    fun unauthorizedTargetLoadFailsWithoutAnyWriteOrSend() = runTest {
        val client = HttpClient(MockEngine { request ->
            requests += request.method.value + " " + request.url.encodedPath
            respond("{}", HttpStatusCode.Unauthorized, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val chat = ChatClient(client) { "https://home.example.com" }
        val port = Port(chat, "token-0123456789abcdef0123456789")
        port.infos["abu" to "default"] = ChatSessionInfo("default", "abu", "默认", "", "")
        val coordinator = coordinator(client, chat, port)
        val gen = coordinator.begin("abu", "default")
        val prepared = coordinator.prepare(gen)
        assertIs<PreviewPrepareResult.Failed>(prepared)
        assertTrue(requests.none { it.startsWith("PUT") || it.startsWith("POST") })
    }
}
