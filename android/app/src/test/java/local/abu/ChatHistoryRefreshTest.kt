package local.abu

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import local.abu.data.ChatClient
import local.abu.data.ChatException
import local.abu.data.ChatHistory
import local.abu.data.ChatMessage
import local.abu.platform.createHealthHttpClient
import local.abu.ui.model.PendingSend
import local.abu.ui.ChatSession
import local.abu.ui.ChatState
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ChatHistoryRefreshTest {
    private val previous = ChatMessage("old", "已有记录", "2026-11-22T00:00:00Z")
    private val newer = previous.copy(id = "new", content = "重新读到的记录")

    @Test
    fun reopenedTurnKeepsPartialAndNeverResendsWhileServerIsWorking() = runTest {
        val state = ChatState()
        val active = previous.copy(reply = "片段", replyStatus = "running", runId = "round")
        state.refreshHistory { ChatHistory(listOf(active), true) }
        assertEquals("round", state.remoteReply?.runId)
        assertFalse(state.autoLookup)
        state.draft = "下一条"
        state.submit(false, { error("must not send") }, { error("must not generate") })
        state.refreshHistory { ChatHistory(listOf(active.copy(reply = "完整", replyStatus = "completed")), true) }
        assertNull(state.remoteReply)
        assertEquals("完整", state.messages.single().reply)
        assertEquals("下一条", state.draft)
    }

    @Test
    fun closedConnectionLeavesRecordsAndPendingDraftIntactThenRefreshCanRecover() = runTest {
        val state = withPendingDraft()
        state.refreshHistory {
            assertTrue(state.busy)
            throw IOException("unexpected end of stream; not for UI")
        }
        assertUnchangedAfterFailure(state)

        state.refreshHistory { ChatHistory(listOf(newer), modelConfigured = true) }
        assertEquals(listOf(newer), state.messages)
        assertTrue(state.historyLoaded)
        assertTrue(state.modelConfigured)
        assertFalse(state.busy)
        assertNull(state.error)
        assertDraft(state)
    }

    @Test
    fun malformedHistoryDoesNotReportSuccessOrExposeExceptionDetails() = runTest {
        val state = withPendingDraft()
        state.refreshHistory { throw SerializationException("secret payload should not be shown") }
        assertUnchangedAfterFailure(state)
    }

    @Test
    fun cancellationIsRethrownUnchangedWithoutReportingNetworkError() = runTest {
        val state = withPendingDraft()
        val cancelled = CancellationException("cancel history")
        val thrown = assertFailsWith<CancellationException> {
            state.refreshHistory { throw cancelled }
        }
        assertSame(cancelled, thrown)
        assertFalse(state.busy)
        assertFalse(state.historyLoaded)
        assertNull(state.error)
        assertDraft(state)
    }

    @Test
    fun cancelledRefreshCannotApplyAResponseEvenIfLoaderIgnoresCancellation() = runTest {
        val state = withPendingDraft()
        val waiting = CompletableDeferred<Unit>()
        val old = launch {
            state.refreshHistory {
                try {
                    waiting.await()
                } catch (_: CancellationException) {
                    // Deliberately simulate an upstream that returns after cancellation.
                }
                ChatHistory(listOf(newer), modelConfigured = true)
            }
        }
        runCurrent()
        assertTrue(state.busy)
        old.cancel()
        old.join()
        assertFalse(state.busy)
        assertFalse(state.historyLoaded)
        assertEquals(listOf(previous), state.messages)
        assertNull(state.error)
        assertDraft(state)
    }

    @Test
    fun matchingHistoryAcknowledgesOriginalWithoutClearingNewDraft() = runTest {
        val state = withPendingDraft()
        val receipt = previous.copy(id = "keep-this-id", content = state.draft)
        state.draft = "下一条"
        state.refreshHistory { ChatHistory(listOf(receipt), true) }
        assertNull(state.pending?.id)
        assertEquals("下一条", state.draft)
    }

    @Test
    fun reopenedComparisonRecoversOneLostHistoryGetWithoutPostingAnything() = runBlocking {
        val state = withPendingDraft()
        val steps = listOf("browse", "open", "back", "open").mapIndexed { i, tool ->
            """{"tool":"$tool","route":"chromium","status":"ok","sources":["https://books.toscrape.com/$i"]}"""
        }.joinToString()
        val turn = """{"id":"old","content":"比较","createdAt":"now","reply":"完整比较","replyStatus":"completed","lookup":[$steps],"runId":"turn"}"""
        var gets = 0
        HttpClient(MockEngine { req ->
            assertEquals(HttpMethod.Get, req.method)
            assertEquals("home.example.com", req.url.host)
            assertEquals("/api/chat/messages", req.url.encodedPath)
            assertEquals("default", req.url.parameters["sessionId"])
            assertEquals("Bearer original", req.headers[HttpHeaders.Authorization])
            if (++gets == 1) throw IOException("lost response headers", EOFException())
            respond("""{"messages":[$turn],"modelConfigured":true}""")
        }).use { http ->
            val client = ChatClient(http) { "https://home.example.com" }
            state.refreshHistory {
                assertTrue(state.busy)
                assertEquals(listOf(previous), state.messages)
                client.loadHistory("original", "abu", "default")
            }
        }
        assertEquals(2, gets)
        assertNull(state.error)
        assertEquals("完整比较", state.messages.single().reply)
        assertEquals(listOf("browse", "open", "back", "open"), state.messages.single().lookup.map { it.tool })
        assertDraft(state)
    }

    @Test
    fun lateFailureCannotInvalidateANewerTranscriptOrSignOutAnotherSession() = runTest {
        val state = withPendingDraft()
        var unauthorized = 0
        state.refreshHistory(onUnauthorized = { unauthorized++ }) {
            state.update(newer)
            throw ChatException("stale", "unauthorized", 401)
        }
        assertEquals(0, unauthorized)
        assertNull(state.error)
        assertEquals(newer, state.messages.last())
        assertFalse(state.busy)
    }

    @Test
    fun retryStaysSingleFlightAndTimesOutWithoutDiscardingPreviouslyLoadedContent() = runTest {
        val state = withPendingDraft()
        state.refreshHistory { ChatHistory(listOf(previous), true) }
        var attempts = 0
        val active = launch {
            state.refreshHistory {
                if (++attempts == 1) throw ChatException("closed", "history_transport")
                awaitCancellation()
            }
        }
        runCurrent()
        state.refreshHistory { fail("must not stack refreshes") }
        assertTrue(state.busy)
        active.join()
        assertEquals(2, attempts)
        assertTrue(testScheduler.currentTime in 1..6_000)
        assertNotNull(state.historyError)
        assertTrue(state.historyLoaded && state.modelConfigured)
        assertEquals(listOf(previous), state.messages)
        assertDraft(state)
        state.refreshHistory { ChatHistory(listOf(newer), true) }
        assertNull(state.historyError)
        assertEquals(listOf(newer), state.messages)
    }

    @Test
    fun cancellationOrRetirementDuringBackoffCannotReissueHistory() = runTest {
        for (action in listOf("cancel", "retire", "switch", "newer")) {
            val session = ChatSession("active")
            val state = session.forBot("abu")
            var current = true
            var attempts = 0
            val reader = launch {
                state.refreshHistory(isStillCurrent = { current }) {
                    attempts++
                    throw ChatException("socket", "history_transport")
                }
            }
            runCurrent()
            when (action) {
                "cancel" -> reader.cancel()
                "retire" -> session.cancelAll()
                "switch" -> current = false
                else -> state.update(newer)
            }
            reader.join()
            assertEquals(1, attempts, action)
            assertNull(state.error)
            assertFalse(state.busy)
        }
    }

    @Test
    fun enteringDetailWhileCancelledListPrefetchUnwindsStillLoadsTheVisibleTurn() = runTest {
        val state = withPendingDraft()
        val release = CompletableDeferred<Unit>()
        val prefetch = launch {
            state.refreshHistory {
                withContext(NonCancellable) { release.await() }
                throw IOException("late failure")
            }
        }
        runCurrent()
        prefetch.cancel()
        var reads = 0
        val detail = launch {
            state.refreshHistory {
                reads++
                ChatHistory(listOf(newer), true)
            }
        }
        runCurrent()
        assertEquals(0, reads)
        release.complete(Unit)
        detail.join()
        assertEquals(1, reads)
        assertNull(state.error)
        assertEquals(listOf(newer), state.messages)
    }

    @Test
    fun onlyTransientTransportMayRetryNeverAuthProtocolStatusOrTlsFailure() = runBlocking {
        for (kind in listOf("401", "503", "malformed", "cross-session", "tls", "runtime", "reset")) {
            val state = withPendingDraft()
            var gets = 0
            var unauthorized = 0
            HttpClient(MockEngine { req ->
                gets++
                assertEquals(HttpMethod.Get, req.method)
                when (kind) {
                    "401" -> respond("{}", HttpStatusCode.Unauthorized)
                    "503" -> respond("""{"error":"storage_failed"}""", HttpStatusCode.ServiceUnavailable)
                    "malformed" -> respond("""{"messages":not-json}""")
                    "cross-session" -> respond("""{"sessionId":"other","messages":[],"modelConfigured":true}""")
                    "tls" -> throw javax.net.ssl.SSLHandshakeException("test only").apply { initCause(EOFException()) }
                    "reset" -> throw java.net.SocketException("reset")
                    else -> throw IllegalStateException("private-error")
                }
            }).use { http ->
                val client = ChatClient(http) { "https://home.example.com" }
                state.refreshHistory(onUnauthorized = { unauthorized++ }) { client.loadHistory("original") }
            }
            assertEquals(if (kind == "reset") 2 else 1, gets, kind)
            assertEquals(if (kind == "401") 1 else 0, unauthorized)
            val message = assertNotNull(state.error)
            assertFalse(message.contains("private-error"))
            if (kind == "malformed" || kind == "cross-session") assertTrue(message.contains("格式"))
            if (kind == "503") assertTrue(message.contains("503"))
            assertEquals(listOf(previous), state.messages)
            assertFalse(state.historyLoaded || state.busy)
            assertDraft(state)
        }
    }

    @Test
    fun realAndroidTransportRecoversLostHeadersWithTwoGetsOnly() = runBlocking {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { socket ->
            socket.soTimeout = 4_000
            val serving = launch(Dispatchers.IO) {
                repeat(2) { attempt ->
                    socket.accept().use { peer ->
                        peer.soTimeout = 2_000
                        val reader = peer.getInputStream().bufferedReader()
                        assertEquals("GET /api/chat/messages HTTP/1.1", reader.readLine())
                        val headers = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }
                        assertTrue(headers.toList().any { it.equals("Authorization: Bearer original", ignoreCase = true) })
                        // Close the first connection before sending any response headers.
                        if (attempt == 1) {
                            val body = """{"messages":[],"modelConfigured":true}"""
                            val response = "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                            peer.getOutputStream().write(response.encodeToByteArray())
                        }
                    }
                }
            }
            createHealthHttpClient().use { http ->
                val client = ChatClient(http) { "http://127.0.0.1:${socket.localPort}" }
                val state = ChatState()
                withTimeout(10_000) { state.refreshHistory { client.loadHistory("original") } }
                assertTrue(state.historyLoaded && state.modelConfigured)
                assertNull(state.error)
            }
            serving.join()
        }
    }

    private fun withPendingDraft() = ChatState(readPending = { PendingSend("keep-this-id", "需要重试的原文") }).apply {
        messages = listOf(previous)
        draft = "需要重试的原文"
    }

    private fun assertUnchangedAfterFailure(state: ChatState) {
        assertEquals("读取对话失败，请检查连接后刷新。", state.error)
        assertEquals(listOf(previous), state.messages)
        assertFalse(state.historyLoaded)
        assertFalse(state.busy)
        assertDraft(state)
    }

    private fun assertDraft(state: ChatState) {
        assertEquals("需要重试的原文", state.draft)
        assertEquals("keep-this-id", state.pending?.id)
        assertEquals(state.draft, state.pending?.text)
    }
}
