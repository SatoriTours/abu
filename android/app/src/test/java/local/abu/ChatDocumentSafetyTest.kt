package local.abu

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import local.abu.data.ChatException
import local.abu.data.ChatMessage
import local.abu.data.ChatHistory
import local.abu.data.MAX_DOCUMENT_UPLOAD_BYTES
import local.abu.ui.ChatState
import local.abu.ui.model.DocumentPreviewGate
import local.abu.ui.model.endsDocumentWrite
import local.abu.ui.model.readDocumentBytes
import local.abu.ui.model.extractRememberCandidates
import local.abu.ui.model.extractChatDistillationContext
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream

class ChatDocumentSafetyTest {
    @Test fun returningToOriginalInputDoesNotRevivePreviewAndConfirmIsOneUse() {
        val gate = DocumentPreviewGate<String>()
        gate.setWindowFocused(true)
        val first = checkNotNull(gate.begin("A"))
        gate.invalidate()
        val second = checkNotNull(gate.begin("A"))
        assertFalse(gate.matches(first, "A"))
        assertFalse(gate.matches(second, "B"))
        assertTrue(gate.consume(second, "A"))
        assertFalse(gate.consume(second, "A"))
        assertFalse(gate.matches(second, "A"))
    }

    @Test fun documentSendPreservesOrdinaryDraftAndDoesNotGenerateForChangedOwner() = runBlocking {
        val state = ChatState("writer", "work").apply { draft = "普通草稿" }
        var current = true
        var posts = 0
        var replies = 0
        val posted = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val send = launch {
            state.submitDocumentTurn("turn", "兰花？", post = {
                posts++
                posted.complete(Unit)
                resume.await()
                documentTurn()
            }, startReply = { replies++ }, isStillCurrent = { current })
        }
        withTimeout(3_000) { posted.await() }
        assertFalse(state.canSendDocumentTurn)
        current = false
        resume.complete(Unit)
        send.join()
        assertEquals("普通草稿", state.draft)
        assertTrue(state.messages.isEmpty())
        assertEquals(1, posts)
        assertEquals(0, replies)
        assertEquals("turn", state.unconfirmedDocumentTurn)
    }

    @Test fun lostPostCanBeLookedUpButCannotBeResentOrGenerateAutomatically() = runBlocking {
        val state = ChatState("writer", "work").apply { draft = "普通草稿" }
        var posts = 0
        var replies = 0
        try {
            state.submitDocumentTurn("turn", "兰花？", post = {
                posts++
                throw ChatException("传输中断", "connection_failed")
            }, startReply = { replies++ }, isStillCurrent = { true })
            fail("不应把丢失回执视为成功")
        } catch (e: ChatException) {
            assertEquals("connection_failed", e.code)
        }
        state.submitDocumentTurn("different", "兰花？", post = { error("must not re-send") },
            startReply = { replies++ }, isStillCurrent = { true })
        state.reconcileDocumentTurn(load = { id ->
            assertEquals("turn", id)
            documentTurn()
        }, isStillCurrent = { true })
        assertEquals(1, posts)
        assertEquals(0, replies)
        assertTrue(state.messages.isEmpty()) // By-ID reads must not reorder a newer transcript.
        assertNull(state.unconfirmedDocumentTurn)
        assertEquals("普通草稿", state.draft)
    }

    @Test fun providerBytesAreNeverNormalizedOrTruncated() {
        val raw = byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte(), 65, 13, 10, 0)
        assertArrayEquals(raw, readDocumentBytes(ByteArrayInputStream(raw)))
        assertEquals(MAX_DOCUMENT_UPLOAD_BYTES,
            readDocumentBytes(ByteArrayInputStream(ByteArray(MAX_DOCUMENT_UPLOAD_BYTES))).size)
        val failure = runCatching {
            readDocumentBytes(ByteArrayInputStream(ByteArray(MAX_DOCUMENT_UPLOAD_BYTES + 1)))
        }.exceptionOrNull()
        assertEquals("document_limit", (failure as? ChatException)?.code)
    }

    @Test fun knownReceiptUsesNormalReplyWithoutTouchingExistingDraftQuoteOrPagination() = runBlocking {
        val state = ChatState("writer", "work")
        val earlier = documentTurn().copy(id = "ordinary", documentId = null, usesSource = false)
        state.refreshHistory {
            ChatHistory(listOf(earlier), true, "work", hasMore = true, nextBefore = "ordinary")
        }
        state.draft = "普通草稿"
        state.setQuote(earlier)
        var replies = 0
        state.submitDocumentTurn("turn", "兰花？", post = { documentTurn() }, startReply = {
            replies++
            assertEquals("turn", state.messages.last().id)
        }, isStillCurrent = { true })
        assertEquals(1, replies)
        assertEquals("普通草稿", state.draft)
        assertEquals("ordinary", state.quotedMessage?.id)
        assertTrue(state.hasMore)
        assertEquals("ordinary", state.nextBefore)
        assertNull(state.unconfirmedDocumentTurn)
    }

    @Test fun changingModelAfterPostSavesTurnWithoutCallingModel() = runBlocking {
        val state = ChatState("writer", "work")
        var confirmedRouteIsCurrent = true
        state.submitDocumentTurn("turn", "兰花？", post = {
            confirmedRouteIsCurrent = false
            documentTurn()
        }, startReply = { fail("Changed target must not generate") }, isStillCurrent = { true },
            canGenerate = { confirmedRouteIsCurrent })
        assertEquals("turn", state.messages.last().id)
        assertNull(state.unconfirmedDocumentTurn)
    }

    @Test fun documentTurnCannotBecomeQuoteMemoryOrMiniAppInput() {
        val state = ChatState("writer", "work")
        val doc = documentTurn().copy(reply = "私有引文", replyStatus = "completed")
        val ordinary = doc.copy(id = "ordinary", usesSource = false, documentId = null)
        state.setQuote(ordinary)
        state.setQuote(doc)
        assertEquals("ordinary", state.quotedMessage?.id)
        assertTrue(extractRememberCandidates(listOf(doc), "作者").isEmpty())
        assertTrue(extractChatDistillationContext("token", "writer", "作者", "work", "测试", listOf(doc)).turns.isEmpty())
    }

    @Test fun dialogFocusLossInvalidatesPendingAndReadyPreviewsWhileResumed() {
        val gate = DocumentPreviewGate<String>()
        assertNull(gate.begin("same inputs"))
        gate.setWindowFocused(true)
        val pending = checkNotNull(gate.begin("same inputs"))
        gate.setWindowFocused(false)
        assertNull(gate.begin("same inputs"))
        gate.setWindowFocused(true)
        assertFalse(gate.matches(pending, "same inputs"))

        val ready = checkNotNull(gate.begin("same inputs"))
        assertTrue(gate.matches(ready, "same inputs"))
        gate.setWindowFocused(false)
        assertFalse(gate.consume(ready, "same inputs"))
        gate.setWindowFocused(true)
        assertFalse(gate.consume(ready, "same inputs"))

        val refreshed = checkNotNull(gate.begin("same inputs"))
        assertTrue(gate.consume(refreshed, "same inputs"))
        gate.setWindowFocused(false) // The accepted tap has already handed off to chat.
        assertFalse(gate.consume(refreshed, "same inputs"))
    }

    @Test fun onlyConfirmedClearDropsDocumentReceiptAndStaleNoticeButKeepsOrdinaryPending() = runBlocking {
        val state = ChatState("writer", "work").apply { draft = "普通草稿" }
        val lost = ChatException("未收回执", "connection_failed")
        assertSame(lost, runCatching {
            state.submitDocumentTurn("turn", "兰花？", post = { throw lost },
                startReply = { fail("No automatic document reply") }, isStillCurrent = { true })
        }.exceptionOrNull())

        // The unresolved document does not prevent ordinary sends or take their pending slot.
        val ordinary = ChatException("普通发送中断", "connection_failed")
        assertSame(ordinary, runCatching {
            state.submit(retryOriginal = false, post = { throw ordinary }, startReply = { fail("No reply") })
        }.exceptionOrNull())
        val ordinaryPending = checkNotNull(state.pending)
        state.noteDocumentStatus("旧文档回执提示")
        assertSame(lost, runCatching { state.clearAfterServerConfirmation { throw lost } }.exceptionOrNull())
        assertEquals("turn", state.unconfirmedDocumentTurn)
        assertEquals("旧文档回执提示", state.receiptNotice)

        state.clearAfterServerConfirmation {
            assertEquals("turn", state.unconfirmedDocumentTurn)
            assertEquals("旧文档回执提示", state.receiptNotice)
        }
        assertNull(state.unconfirmedDocumentTurn)
        assertNull(state.receiptNotice)
        assertEquals(ordinaryPending, state.pending)
        assertEquals("普通草稿", state.draft)
    }

    @Test fun deterministicPdfFailureClearsOperationButUncertainAndBusyRetainSameKey() {
        assertTrue(ChatException("旧 PDF 单页入口", "pdf_extraction_unavailable", 501).endsDocumentWrite())
        assertTrue(ChatException("旧服", "documents_unavailable", 501).endsDocumentWrite())
        assertFalse(ChatException("网络中断", "connection_failed").endsDocumentWrite())
        assertFalse(ChatException("结果不明", "invalid_response", 201).endsDocumentWrite())
        assertFalse(ChatException("繁忙", "document_busy", 429).endsDocumentWrite())
        assertFalse(ChatException("服务器故障", "storage_unavailable", 503).endsDocumentWrite())
    }

    private fun documentTurn() = ChatMessage("turn", "兰花？", "now", botId = "writer", sessionId = "work",
        documentId = "doc-abcdefghijklmnopqrstuvwxyz", usesSource = true)
}
