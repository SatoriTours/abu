package local.abu

import io.ktor.client.statement.HttpResponsePipeline
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import local.abu.data.ChatClient
import local.abu.data.ChatException
import local.abu.data.ChatHistory
import local.abu.data.ChatMessage
import local.abu.data.summary
import local.abu.platform.createHealthHttpClient
import local.abu.ui.ChatSession
import local.abu.ui.ChatState
import local.abu.ui.model.PendingSendStore
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class ChatLoopbackRecoveryTest {
    @get:Rule val temp = TemporaryFolder()
    private val token = "local-test"
    private val turn = ChatMessage("msg", "问题", "now")
    private lateinit var server: ServerSocket
    private lateinit var activeUrl: String

    private fun loopback(
        onBody: ((Int) -> Unit)? = null,
        test: suspend CoroutineScope.(ChatClient, String) -> Unit,
    ) = runBlocking {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use {
            server = it
            server.soTimeout = 4_000
            activeUrl = "http://127.0.0.1:${server.localPort}"
            createHealthHttpClient().use { http ->
                if (onBody != null) http.responsePipeline.intercept(HttpResponsePipeline.Receive) {
                    onBody(context.response.status.value)
                }
                withTimeout(10_000) { test(ChatClient(http) { activeUrl }, activeUrl) }
            }
        }
    }

    private suspend fun <T> receive(
        path: String, method: String = "POST", block: suspend Socket.(JsonObject) -> T,
    ): T {
        var peer: Socket? = null
        try {
            val socket = withContext(Dispatchers.IO) {
                server.accept().also { peer = it; it.soTimeout = 3_000 }
            }
            return socket.block(socket.body(path, method))
        } finally {
            peer?.close()
        }
    }

    @Suppress("DEPRECATION") // ASCII HTTP headers only. Decode the JSON body separately as UTF-8.
    private fun Socket.body(path: String, method: String): JsonObject {
        val input = DataInputStream(getInputStream().buffered())
        assertEquals("$method /api/chat/$path HTTP/1.1", input.readLine())
        val headers = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
        if (method == "GET") {
            assertTrue(headers.any { it.equals("Authorization: Bearer $token", ignoreCase = true) })
            return buildJsonObject { }
        }
        val length = headers
            .single { it.startsWith("Content-Length:", ignoreCase = true) }.substringAfter(':').trim().toInt()
        require(length in 1..8192)
        val bytes = ByteArray(length)
        input.readFully(bytes)
        return Json.parseToJsonElement(bytes.decodeToString()).jsonObject
    }

    private fun Socket.respond(body: String, type: String = "application/json") {
        val headers = "HTTP/1.1 200 OK\r\nContent-Type: $type\r\nConnection: close\r\n\r\n"
        getOutputStream().write((headers + body).encodeToByteArray())
    }

    private fun event(name: String, json: String) = "event: $name\ndata: $json\n\n"

    private val summaryPath = "summary?botId=abu&sessionId=work"

    @Test fun summaryRecoversOneLostHeaderRead() = loopback { client, _ ->
        val read = async { client.summary(token, "abu", "work") }
        receive(summaryPath, "GET") { } // Drop the socket before sending any headers.
        receive(summaryPath, "GET") {
            respond("""{"botId":"abu","sessionId":"work","summary":"已恢复"}""")
        }
        assertEquals("已恢复", read.await())
    }

    @Test fun summaryStopsAfterTwoDroppedConnections() = loopback { client, _ ->
        val read = async { assertFailsWith<ChatException> { client.summary(token, "abu", "work") } }
        repeat(2) { receive(summaryPath, "GET") { } }
        assertEquals("connection_failed", read.await().code)
    }

    @Test fun summaryDoesNotReplayAfterChangingServer() = loopback { client, url ->
        val read = async { assertFailsWith<ChatException> { client.summary(token, "abu", "work") } }
        receive(summaryPath, "GET") { activeUrl = "$url/another-server" }
        assertEquals("connection_failed", read.await().code)
    }

    @Test fun summaryRejectsHttpFailuresAndMalformedDataWithoutReplay() = loopback { client, _ ->
        for (status in listOf(401, 503, 200)) {
            val read = async { assertFailsWith<ChatException> { client.summary(token, "abu", "work") } }
            receive(summaryPath, "GET") {
                // Known errors stay authoritative even if the body is truncated.
                val length = if (status == 200) 2 else 1024
                val raw = "HTTP/1.1 $status response\r\nContent-Length: $length\r\nConnection: close\r\n\r\n{}"
                getOutputStream().write(raw.encodeToByteArray())
            }
            val failure = read.await()
            assertEquals(status, failure.statusCode, "HTTP $status returned ${failure.code}")
            if (status == 200) assertEquals("invalid_response", failure.code)
        }
    }

    @Test fun summaryKeepsRejectionOnTheRecoveryAttempt() = loopback { client, _ ->
        for (truncated in listOf(true, false)) {
            val read = async { assertFailsWith<ChatException> { client.summary(token, "abu", "work") } }
            receive(summaryPath, "GET") { } // First request lost before headers.
            receive(summaryPath, "GET") {
                val body = if (truncated) "{" else """{"error":"unauthorized"}"""
                val length = if (truncated) 1024 else body.length
                val raw = "HTTP/1.1 401 Unauthorized\r\nContent-Length: $length\r\nConnection: close\r\n\r\n$body"
                getOutputStream().write(raw.encodeToByteArray())
            }
            val failure = read.await()
            assertEquals(401, failure.statusCode)
            if (!truncated) assertEquals("unauthorized", failure.code)
        }
    }

    @Test fun cancellationWhileReadingSummaryRejectionIsNotAnHttpFailure() {
        val readingBody = CompletableDeferred<Int>()
        loopback(onBody = { readingBody.complete(it) }) { client, _ ->
            val read = async { client.summary(token, "abu", "work") }
            receive(summaryPath, "GET") {
                val raw = "HTTP/1.1 401 Unauthorized\r\nContent-Length: 1024\r\nConnection: close\r\n\r\n{"
                getOutputStream().write(raw.encodeToByteArray())
                assertEquals(401, readingBody.await())
                read.cancel()
            }
            assertFailsWith<CancellationException> { read.await() }
        }
    }

    @Test fun summaryCancellationDoesNotReplay() = loopback { client, _ ->
        val read = async { client.summary(token, "abu", "work") }
        receive(summaryPath, "GET") { read.cancel() }
        assertFailsWith<CancellationException> { read.await() }
        // A different request sees our next response, with no previous GET left in the queue.
        val next = async { client.summary(token, "abu", "other") }
        receive("summary?botId=abu&sessionId=other", "GET") {
            respond("""{"botId":"abu","sessionId":"other","summary":"ok"}""")
        }
        assertEquals("ok", next.await())
    }

    @Test fun reopenedSessionRetriesOriginalPostWithoutStartingReply() = loopback { client, url ->
        fun reopen() = ChatSession(token, pendingStore = PendingSendStore(temp.root, url, "alice", token))
            .forSession("abu", "work")
        suspend fun ChatState.send(retry: Boolean) = submit(retry,
            post = { client.send(token, it.id, it.text, botId, sessionId) },
            startReply = { fail("no inference on lost receipt or original-message retry") },
        )
        val original = reopen().apply { draft = " 第一行\n第二行 " }
        val lost = async { assertFailsWith<ChatException> { original.send(false) } }
        val saved = receive("messages") { it } // Drop the connection before response headers.
        assertEquals("connection_failed", lost.await().code)
        val recovered = reopen()
        val ticket = assertNotNull(recovered.pending)
        assertEquals(JsonPrimitive(ticket.id), saved["id"])
        assertEquals(JsonPrimitive(original.draft), saved["content"])
        assertEquals(JsonPrimitive("abu"), saved["botId"])
        assertEquals(JsonPrimitive("work"), saved["sessionId"])
        assertTrue(recovered.refreshHistory { ChatHistory(emptyList(), true, sessionId = "work") })
        assertTrue(recovered.modelConfigured)
        recovered.draft = "下一条"
        val retry = async { recovered.send(true) }
        receive("messages") {
            assertEquals(saved, it)
            respond(JsonObject(saved + ("createdAt" to JsonPrimitive("now"))).toString())
        }
        retry.await()
        assertEquals(ticket.id, recovered.messages.single().id)
        assertEquals("下一条", recovered.draft)
        assertNull(reopen().pending)
    }

    @Test fun stopActiveStreamKeepsPartialReceipt() = loopback { client, _ ->
        val state = ChatState().apply { update(turn) }
        val reply = async { state.requestReply(client, token, turn.id, retry = false) }
        receive("replies/stream") { request ->
            respond(event("delta", """{"delta":"半截"}"""), "text/event-stream")
            while (state.streamingText.isEmpty() && reply.isActive) delay(5)
            assertEquals("半截", state.streamingText)
            val runId = assertNotNull(state.activeReplyRunId)
            assertEquals(JsonPrimitive(runId), request["runId"])
            val stop = async { client.cancelReply(token, turn.id, state.botId, runId, state.sessionId) }
            receive("replies/cancel") { cancel ->
                assertEquals(request["runId"], cancel["runId"])
                assertEquals(JsonPrimitive(turn.id), cancel["messageId"])
                respond("""{"cancelled":true}""")
            }
            assertTrue(stop.await())
            val done = """{"id":"msg","content":"问题","createdAt":"now","replyStatus":"interrupted","reply":"半截"}"""
            getOutputStream().write(event("done", done).encodeToByteArray())
        }
        reply.await()
        assertEquals(turn.copy(reply = "半截", replyStatus = "interrupted"), state.messages.single())
        assertNull(state.activeReplyRunId)
        assertEquals("", state.streamingText)
    }

    @Test fun failedStreamRetriesSameMessageWithNewRunId() = loopback { client, _ ->
        val state = ChatState().apply { update(turn) }
        val failed = async {
            assertFailsWith<ChatException> { state.requestReply(client, token, turn.id, retry = false) }
        }
        val firstRun = receive("replies/stream") { request ->
            assertEquals(JsonPrimitive(turn.id), request["messageId"])
            assertEquals(JsonPrimitive(false), request["retry"])
            respond(event("error", """{"error":"model_reply_failed"}"""), "text/event-stream")
            request.getValue("runId")
        }
        assertEquals("model_reply_failed", failed.await().code)
        assertNull(state.activeReplyRunId)
        val retry = async { state.requestReply(client, token, turn.id, retry = true) }
        receive("replies/stream") { request ->
            assertEquals(JsonPrimitive(true), request["retry"])
            assertEquals(JsonPrimitive(turn.id), request["messageId"])
            assertNotEquals(firstRun, request.getValue("runId"))
            val done = """{"id":"msg","content":"问题","createdAt":"now","replyStatus":"completed","reply":"完整"}"""
            respond(event("done", done), "text/event-stream")
        }
        retry.await()
        assertEquals(turn.copy(reply = "完整", replyStatus = "completed"), state.messages.single())
    }
}
