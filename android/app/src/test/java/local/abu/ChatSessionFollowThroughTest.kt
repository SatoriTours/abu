package local.abu

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import local.abu.data.ChatClient
import local.abu.data.ChatHistory
import local.abu.data.ChatException
import local.abu.data.ChatMessage
import local.abu.data.TaskScheduleClient
import local.abu.ui.ChatSession
import local.abu.ui.ChatState
import local.abu.ui.model.ChatReminderCoordinator
import local.abu.ui.model.ReminderCardPhase
import local.abu.ui.model.SessionEnsureResult
import local.abu.ui.model.SessionModelSeed
import local.abu.ui.model.SessionRequestState
import local.abu.ui.model.ensureSessionForRequest
import kotlin.test.*

class ChatSessionFollowThroughTest {
    private val token = "token-0123456789abcdef0123456789"
    private val base = "https://home.example.com"
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    @Test
    fun newConversationWithDelayedCapabilityPostsOnceAndReadsBackCompletedReply() = runTest {
        var saved: JsonObject? = null
        var replyCalls = 0
        var unavailableFirstRead = true
        var postCount = 0
        val probeSeen = CompletableDeferred<Unit>()
        val releaseProbe = CompletableDeferred<Unit>()
        HttpClient(MockEngine { req ->
            assertEquals("Bearer $token", req.headers[HttpHeaders.Authorization])
            when (req.method to req.url.encodedPath) {
                HttpMethod.Post to "/api/chat/sessions" -> {
                    assertEquals("default", req.body.toByteArray().decodeToString().objectValue().string("modelSource"))
                    respond(
                        """{"id":"control","botId":"abu","title":"对照","createdAt":"","updatedAt":"","modelSource":"default"}""",
                        HttpStatusCode.Created, json,
                    )
                }
                HttpMethod.Get to "/api/chat/messages" -> {
                    assertEquals("control", req.url.parameters["sessionId"])
                    if (unavailableFirstRead) {
                        unavailableFirstRead = false
                        respond("""{"error":"storage_failed"}""", HttpStatusCode.ServiceUnavailable, json)
                    } else {
                        if (replyCalls == 0) {
                            probeSeen.complete(Unit)
                            releaseProbe.await()
                        }
                        respond("""{"sessionId":"control","modelConfigured":true,"messages":[${checkNotNull(saved)}]}""", HttpStatusCode.OK, json)
                    }
                }
                HttpMethod.Post to "/api/chat/messages" -> {
                    assertNull(saved, "must not replay the original POST")
                    val body = req.body.toByteArray().decodeToString().objectValue()
                    assertEquals("control", body.string("sessionId"))
                    postCount++
                    saved = buildJsonObject {
                        put("id", body.string("id"))
                        put("content", body.string("content"))
                        put("createdAt", "2026-12-06T09:46:26Z")
                        put("botId", "abu")
                        put("sessionId", "control")
                    }
                    respond(saved.toString(), HttpStatusCode.Created, json)
                }
                HttpMethod.Post to "/api/chat/replies/stream" -> {
                    val body = req.body.toByteArray().decodeToString().objectValue()
                    assertEquals(checkNotNull(saved).string("id"), body.string("messageId"))
                    assertEquals("control", body.string("sessionId"))
                    assertEquals("false", body.getValue("retry").jsonPrimitive.content)
                    replyCalls++
                    saved = JsonObject(checkNotNull(saved) + mapOf(
                        "reply" to JsonPrimitive("57"), "replyStatus" to JsonPrimitive("completed"),
                    ))
                    respond(
                        "event: delta\ndata: {\"delta\":\"57\"}\n\nevent: done\ndata: $saved\n\n",
                        HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"),
                    )
                }
                else -> error("unexpected HTTP ${req.method} ${req.url.encodedPath}")
            }
        }) { followRedirects = false }.use { http ->
            val chat = ChatClient(http) { base }
            val session = ChatSession(token)
            val created = chat.createSession(token, "control", "对照", "abu", "default", null)
            session.setSessions("abu", listOf(created))
            session.selectSession("abu", created.id)
            val state = session.forBot("abu")
            val readHistory: suspend () -> ChatHistory = { chat.loadHistory(token, "abu", sessionId = state.sessionId, limit = 50) }
            state.refreshHistory(load = readHistory)
            assertFalse(state.historyLoaded)
            assertEquals(
                SessionEnsureResult.NotNeeded,
                ensureSessionForRequest(
                    SessionModelSeed("default", null),
                    { SessionRequestState(created, state.messages.isNotEmpty(), state.historyLoaded) },
                    { fail("an existing model snapshot does not load history") },
                    { _, _ -> fail("an existing model snapshot must not be rewritten") },
                    { true },
                ),
            )
            state.draft = "31+26?"
            val sending = async {
                state.submit(false, { p -> chat.send(token, p.id, p.text, "abu", state.sessionId) }, { id ->
                    state.requestReply(chat, token, id, retry = false)
                }, loadReplyHistory = readHistory)
            }
            select<Unit> {
                probeSeen.onAwait {
                    assertEquals(1, postCount)
                    assertEquals(0, replyCalls)
                    releaseProbe.complete(Unit)
                }
                sending.onAwait {}
            }
            sending.await()
            assertEquals(1, postCount)
            assertEquals(1, replyCalls, "an unknown model capability must not silently skip the first reply")
            assertEquals("57", state.messages.single().reply)
            val reopened = ChatSession(token).forSession("abu", state.sessionId)
            reopened.reload(chat, token)
            assertEquals("completed", reopened.messages.single().replyStatus)
            assertEquals("57", reopened.messages.single().reply)
        }
    }

    @Test
    fun unknownCapabilityCanConfirmRecordOnlyInsteadOfStartingInference() = runTest {
        val state = ChatState(sessionId = "control")
        var reads = 0
        var posts = 0
        lateinit var receipt: ChatMessage
        assertFalse(state.modelKnownUnavailable)
        state.draft = "仅保存这条消息"
        state.submit(false, { p ->
            posts++
            ChatMessage(p.id, p.text, "now", sessionId = "control").also { receipt = it }
        }, { fail("unconfigured server must not be asked to infer") }, loadReplyHistory = {
            reads++
            ChatHistory(listOf(receipt), false, sessionId = "control")
        })
        assertTrue(state.modelKnownUnavailable)
        assertEquals(1, reads)
        assertEquals(1, posts)
        assertNull(state.pending)
        assertEquals(listOf(receipt), state.messages)
    }

    @Test
    fun formerlyUnavailableModelIsCheckedAgainAndBrokenStreamIsNotRetried() = runTest {
        var posts = 0
        var streamAttempts = 0
        var saved: JsonObject? = null
        HttpClient(MockEngine { req ->
            when (req.method to req.url.encodedPath) {
                HttpMethod.Get to "/api/chat/messages" -> {
                    val received = saved
                    val rows = if (received == null) "[]" else "[$received]"
                    respond(
                        """{"sessionId":"control","modelConfigured":${received != null},"messages":$rows}""",
                        HttpStatusCode.OK, json,
                    )
                }
                HttpMethod.Post to "/api/chat/messages" -> {
                    posts++
                    val body = req.body.toByteArray().decodeToString().objectValue()
                    saved = JsonObject(body + ("createdAt" to JsonPrimitive("2026-12-06T09:46:26Z")))
                    respond(saved.toString(), HttpStatusCode.Created, json)
                }
                HttpMethod.Post to "/api/chat/replies/stream" -> {
                    streamAttempts++
                    respond(
                        "event: delta\ndata: {\"delta\":\"没有终态\"}\n\n",
                        HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"),
                    )
                }
                else -> error("unexpected request")
            }
        }) { followRedirects = false }.use { http ->
            val chat = ChatClient(http) { base }
            val state = ChatState(sessionId = "control")
            val load: suspend () -> ChatHistory = { chat.loadHistory(token, "abu", sessionId = state.sessionId, limit = 50) }
            state.refreshHistory(load = load)
            assertTrue(state.modelKnownUnavailable)
            state.draft = "模型已恢复"
            val error = assertFailsWith<ChatException> {
                state.submit(false, { p -> chat.send(token, p.id, p.text, "abu", state.sessionId) }, { id ->
                    state.requestReply(chat, token, id, retry = false)
                }, loadReplyHistory = load)
            }
            assertEquals("stream_interrupted", error.code)
            assertTrue(state.modelConfigured)
            assertEquals(1, posts)
            assertEquals(1, streamAttempts)
            assertNull(state.pending)
            assertNull(state.replyActivity)
            assertEquals("", state.streamingText)
            assertEquals("", state.messages.single().replyStatus)
            assertEquals("", state.messages.single().reply)
        }
    }

    @Test
    fun switchingConversationDuringCapabilityLookupCannotStartOrTransferThatReply() = runTest {
        val session = ChatSession(token)
        session.selectSession("abu", "control")
        val original = session.forBot("abu")
        original.draft = "原会话消息"
        val checking = CompletableDeferred<Unit>()
        val releaseCheck = CompletableDeferred<Unit>()
        lateinit var receipt: ChatMessage
        val sending = launch {
            original.submit(false, { p ->
                ChatMessage(p.id, p.text, "now", sessionId = "control").also { receipt = it }
            }, { fail("stale selection must not start a new inference") }, loadReplyHistory = {
                checking.complete(Unit)
                releaseCheck.await()
                ChatHistory(listOf(receipt), true, sessionId = "control")
            }, isStillCurrent = { session.activeSessionId("abu") == original.sessionId })
        }
        checking.await()
        session.selectSession("abu", "other")
        releaseCheck.complete(Unit)
        sending.join()
        assertEquals(listOf(receipt), original.messages)
        assertFalse(original.historyLoaded)
        assertTrue(session.forBot("abu").messages.isEmpty())
    }

    @Test
    fun delayedHistoryCannotOverwriteTheStoredStreamTerminalReceipt() = runTest {
        val state = ChatState(sessionId = "control")
        val historyRequested = CompletableDeferred<Unit>()
        val releaseHistory = CompletableDeferred<Unit>()
        val row = """{"id":"m1","content":"31+26?","createdAt":"2026-12-06T09:46:26Z","botId":"abu","sessionId":"control"}"""
        HttpClient(MockEngine { req ->
            when (req.method to req.url.encodedPath) {
                HttpMethod.Get to "/api/chat/messages" -> {
                    historyRequested.complete(Unit)
                    releaseHistory.await()
                    respond("""{"sessionId":"control","modelConfigured":false,"messages":[$row]}""", HttpStatusCode.OK, json)
                }
                HttpMethod.Post to "/api/chat/replies/stream" -> respond(
                    "event: done\ndata: ${row.dropLast(1)},\"replyStatus\":\"completed\",\"reply\":\"57\"}\n\n",
                    HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"),
                )
                else -> error("unexpected request")
            }
        }) { followRedirects = false }.use { http ->
            val chat = ChatClient(http) { base }
            state.update(ChatMessage("m1", "31+26?", "2026-12-06T09:46:26Z", sessionId = "control"))
            val lateRead = launch { state.reload(chat, token) }
            historyRequested.await()
            state.requestReply(chat, token, "m1", retry = false)
            assertEquals("57", state.messages.single().reply)
            releaseHistory.complete(Unit)
            lateRead.join()
            assertEquals("completed", state.messages.single().replyStatus)
            assertEquals("57", state.messages.single().reply)
            assertFalse(state.modelKnownUnavailable)
            assertNull(state.replyActivity)
        }
    }

    @Test
    fun failedOrCancelledCapabilityLookupKeepsReceiptAndNeverStartsInference() = runTest {
        for (cancel in listOf(false, true)) {
            val state = ChatState(sessionId = "control")
            val checking = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            state.draft = "已保存的消息"
            val request = launch {
                state.submit(false, { p ->
                    ChatMessage(p.id, p.text, "now", sessionId = "control")
                }, { fail("no model was confirmed") }, loadReplyHistory = {
                    checking.complete(Unit)
                    if (cancel) release.await()
                    throw ChatException("network unavailable", "connection_failed")
                })
            }
            checking.await()
            if (cancel) request.cancel()
            request.join()
            assertEquals("已保存的消息", state.messages.single().content)
            assertNull(state.pending)
            assertFalse(state.busy)
            assertFalse(state.modelKnownUnavailable)
            if (cancel) assertNull(state.error) else assertTrue(assertNotNull(state.error).startsWith("消息已保存"))
        }
    }

    @Test
    fun foregroundHistoryDeliveryRefreshesOnlyDuePlansFromThisConversation() = runTest {
        val scopedReads = mutableListOf<String>()
        var delivered = false
        HttpClient(MockEngine { req ->
            when (req.url.encodedPath) {
                "/api/chat/messages" -> {
                    val rows = if (delivered) """[{"id":"delivered","botId":"abu","sessionId":"control","content":"执行结果","reply":"57","replyStatus":"completed","taskDeliveryId":"task-1","createdAt":"2026-12-06T09:44:20Z"}]""" else "[]"
                    respond("""{"sessionId":"control","modelConfigured":true,"messages":$rows}""", HttpStatusCode.OK, json)
                }
                else -> {
                    assertEquals("abu", req.url.parameters["botId"])
                    val id = req.url.encodedPath.substringAfterLast('/')
                    if (req.url.parameters["sessionId"] != null) {
                        assertEquals("control", req.url.parameters["sessionId"])
                        scopedReads += id
                    }
                    val updated = delivered && req.url.parameters["sessionId"] != null
                    val body = when (id) {
                        "once" -> plan(id, "control", if (updated) "finished" else "active")
                        "weekly" -> plan(id, "control", "active", weekly = true, advanced = updated)
                        "paused" -> plan(id, "control", "paused")
                        "other" -> plan(id, "other", "active")
                        else -> error("unexpected plan $id")
                    }
                    respond(body, HttpStatusCode.OK, json)
                }
            }
        }) { followRedirects = false }.use { http ->
            val chat = ChatClient(http) { base }
            val schedules = TaskScheduleClient(http) { base }
            val coordinator = ChatReminderCoordinator(
                familyAccountEnabled = { true },
                getPlan = { tok, bot, plan -> schedules.get(tok, bot, plan) },
                fetchDraft = { _, _, _, _, _ -> error("must not invent a draft") },
                createPlan = { _, _ -> error("must not create") },
                deletePlan = { _, _, _ -> error("must not delete") },
                currentSessionId = { "control" },
            )
            for (plan in listOf("once", "weekly", "paused", "other")) {
                coordinator.loadIfNeeded(token, "abu", "control", "m-$plan", plan)
            }
            val state = ChatState(sessionId = "control")
            val loadHistory: suspend () -> ChatHistory = { chat.loadHistory(token, "abu", sessionId = state.sessionId, limit = 50) }
            state.refreshHistory(load = loadHistory)
            assertTrue(state.messages.isEmpty())
            assertEquals("active", assertIs<ReminderCardPhase.Confirmed>(coordinator.entryOf("once").phase).plan.status)
            delivered = true
            state.refreshHistory(load = loadHistory)
            val result = state.messages.single()
            coordinator.reconcileDelivery(token, "abu", state.sessionId, result, schedules)
            val once = assertIs<ReminderCardPhase.Confirmed>(coordinator.entryOf("once").phase).plan
            assertEquals("finished", once.status)
            assertNull(once.nextAt)
            val weekly = assertIs<ReminderCardPhase.Confirmed>(coordinator.entryOf("weekly").phase).plan
            assertEquals("active", weekly.status)
            assertEquals("2026-12-13T09:44:00Z", weekly.nextAt)
            assertEquals("paused", assertIs<ReminderCardPhase.Confirmed>(coordinator.entryOf("paused").phase).plan.status)
            assertEquals("other", assertIs<ReminderCardPhase.Confirmed>(coordinator.entryOf("other").phase).plan.input.sessionId)
            assertEquals(setOf("once", "weekly"), scopedReads.toSet())
            coordinator.reconcileDelivery(token, "abu", state.sessionId, result, schedules)
            assertEquals(2, scopedReads.size, "same delivery must not re-read finished or already-advanced plans")
        }
    }

    private fun plan(id: String, session: String, status: String, weekly: Boolean = false, advanced: Boolean = false) =
        buildJsonObject {
            putJsonObject("plan") {
                put("id", id)
                put("botId", "abu")
                put("sessionId", session)
                put("kind", "ai_task")
                put("content", "合成测试")
                put("timeZone", "UTC")
                put("status", status)
                if (weekly) {
                    put("frequency", "weekly")
                    put("weekday", 7)
                    put("localTime", "09:44")
                } else {
                    put("frequency", "once")
                    put("runAt", "2026-12-06T09:44:00Z")
                }
                if (status == "active") put("nextAt", if (advanced) "2026-12-13T09:44:00Z" else "2026-12-06T09:44:00Z")
                if (status == "finished" || advanced) {
                    put("lastAt", "2026-12-06T09:44:00Z")
                    put("lastStatus", "queued")
                    put("lastTaskId", if (weekly) "task-weekly" else "task-1")
                }
            }
        }.toString()

    private fun String.objectValue(): JsonObject = Json.parseToJsonElement(this).jsonObject
    private fun JsonObject.string(key: String): String = getValue(key).jsonPrimitive.content
}
