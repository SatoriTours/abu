package local.abu

import java.io.StringWriter
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import local.abu.data.*
import local.abu.ui.components.ChatExportProgress
import local.abu.ui.components.EarlySummary
import local.abu.ui.components.historySearchFilter
import local.abu.ui.components.readEarlySummary
import local.abu.ui.components.matchesFreshHistoryHit
import local.abu.ui.components.moveDocument
import local.abu.ui.components.position
import local.abu.ui.model.DocumentPreviewGate
import local.abu.ui.model.writeChatExport
import kotlin.test.*

class AndroidHistoryUpgradeTest {
    @Test fun dateFilterUsesLocalMidnightAndExclusiveEndEvenAcrossDst() {
        val zone = ZoneId.of("America/Los_Angeles")
        val filter = historySearchFilter("关键词", "leaf", "work", "2026-03-08", "2026-03-09", zone)
        assertEquals("2026-03-08T08:00:00Z", filter.from)
        assertEquals("2026-03-09T07:00:00Z", filter.to)
        assertFailsWith<IllegalArgumentException> {
            historySearchFilter("x", "leaf", null, "2026-03-09", "2026-03-08", zone)
        }
    }

    @Test fun originalMustStillMatchExactIdScopeTimeAndField() {
        val hit = ChatSearchHit("m", "work", "now", "reply", "甲")
        val msg = ChatMessage("m", "甲", "now", "甲乙", replyStatus = "completed", botId = "leaf", sessionId = "work")
        val filter = ChatSearchFilter("甲", "leaf", "work")
        assertTrue(matchesFreshHistoryHit(msg, hit, filter))
        for (other in listOf(msg.copy(id = "other"), msg.copy(botId = "abu"), msg.copy(sessionId = "else"),
            msg.copy(reply = "edited"), msg.copy(createdAt = "later"), msg.copy(usesSource = true),
            msg.copy(replyStatus = "running"), msg.copy(content = "忘记：甲"))) {
            assertFalse(matchesFreshHistoryHit(other, hit, filter))
        }
    }

    @Test fun exportReadsAllPagesAndAvailableDocumentTextWithoutCredential() = runTest {
        val output = StringWriter()
        val requests = mutableListOf<String?>()
        val temp = DocumentSource("doc-1", "资料.pdf", DocumentArea.Temporary, 2, 8)
        val library = DocumentSource("doc-2", "资料.txt", DocumentArea.Library, 3, null)
        val old = ChatMessage("old", "旧正文", "2026-01-01", "旧回答", botId = "leaf", sessionId = "work",
            materialName = "附件.jpg")
        val new = old.copy(id = "new", content = "新正文 SECRET-FIXTURE", reply = "新回答", createdAt = "2026-01-02",
            materialName = "", quoteId = old.id, documentSources = listOf(temp, library))
        writeChatExport(output, "leaf", "work", "会话名称", "SECRET-FIXTURE", history = { cursor ->
            requests += cursor
            if (cursor == null) ChatHistory(listOf(new), true, "work", true, new.id)
            else ChatHistory(listOf(old), true, "work")
        }) { scope, id, offset, limit ->
            assertEquals(0, offset)
            assertEquals(50, limit)
            when (scope) {
                DocumentScope.Temporary("leaf", "work") -> {
                    assertEquals(temp.documentId, id)
                    val meta = DocumentInfo(id, temp.name, "pdf", temp.scope, "now", 3, 100)
                    DocumentPage(meta, listOf(
                        DocumentSegment(1, 8, "未引用的页首"),
                        DocumentSegment(2, 8, "PDF 已引用的原文"),
                        DocumentSegment(3, 8, "未引用的页末"),
                    ), null)
                }
                DocumentScope.Library -> {
                    assertEquals(library.documentId, id)
                    throw ChatException("deleted", "document_not_found", 404)
                }
                else -> error("Unexpected document scope")
            }
        }
        assertEquals(listOf(null, "new"), requests)
        val exported = output.toString()
        listOf("新正文", "旧正文", "新回答", "旧回答", "2026-01-01", "2026-01-02", "附件.jpg",
            "引用消息 · old", "PDF 已引用的原文", "第 8 页", "个人库", "原文不可用").forEach { assertContains(exported, it) }
        assertFalse(exported.contains("SECRET-FIXTURE"))
        assertFalse(exported.contains("未引用"))
        assertContains(exported, "来源已删除")
    }

    @Test fun exportRefusesCrossScopeRepeatedPagesAndCancelledReads() = runTest {
        val msg = ChatMessage("m", "x", "now", botId = "leaf", sessionId = "work")
        assertFailsWith<IllegalArgumentException> {
            writeChatExport(StringWriter(), "leaf", "work", "title", "", history = {
                ChatHistory(listOf(msg.copy(sessionId = "other")), true, "work")
            }, readDocument = { _, _, _, _ -> error("Unexpected document read") })
        }
        assertFailsWith<IllegalArgumentException> {
            writeChatExport(StringWriter(), "leaf", "work", "title", "", history = {
                ChatHistory(listOf(msg), true, "work", true, msg.id)
            }, readDocument = { _, _, _, _ -> error("Unexpected document read") })
        }
        assertEquals("export_paging_unavailable", assertFailsWith<ChatException> {
            writeChatExport(StringWriter(), "leaf", "work", "title", "", history = {
                ChatHistory(listOf(msg), true, "work", supportsPaging = false)
            }, readDocument = { _, _, _, _ -> error("Unexpected document read") })
        }.code)
        assertFailsWith<CancellationException> {
            writeChatExport(StringWriter(), "leaf", "work", "title", "", history = {
                throw CancellationException()
            }, readDocument = { _, _, _, _ -> error("Unexpected document read") })
        }
    }

    @Test fun exportCancellationResetsTheSameDialogStateBeforeReopening() {
        val progress = ChatExportProgress()
        assertFalse(progress.cancelling)
        progress.start()
        assertTrue(progress.cancel())
        assertTrue(progress.cancelling)
        assertFalse(progress.cancel())
        assertTrue(progress.finish())

        // Closing the result and reopening uses the same remembered state.
        assertFalse(progress.busy)
        assertFalse(progress.cancelling)
        progress.start()
        assertTrue(progress.cancel())
        assertTrue(progress.finish())
        assertFalse(progress.cancelling)
    }

    @Test fun exportCoalescesFourFullDocumentSelectionsIntoPagedReads() = runTest {
        val sources = (1..4).flatMap { doc ->
            (1..512).map { segment ->
                DocumentSource("doc-$doc", "资料$doc.pdf",
                    if (doc <= 2) DocumentArea.Temporary else DocumentArea.Library, segment, segment / 10 + 1)
            }
        }
        val message = ChatMessage("m", "提问", "now", botId = "leaf", sessionId = "work", documentSources = sources)
        val secondMessage = message.copy(id = "earlier", documentSources = sources.take(2))
        val requests = mutableListOf<Triple<DocumentScope, String, Int>>()
        val output = StringWriter()
        writeChatExport(output, "leaf", "work", "title", "", history = {
            ChatHistory(listOf(secondMessage, message), true, "work")
        }) { scope, id, offset, limit ->
            assertEquals(50, limit)
            requests += Triple(scope, id, offset)
            val doc = id.substringAfterLast('-').toInt()
            val area = if (doc <= 2) DocumentArea.Temporary else DocumentArea.Library
            val end = (offset + limit).coerceAtMost(512)
            DocumentPage(
                DocumentInfo(id, "资料$doc.pdf", "pdf", area, "now", 512, 20000),
                (offset + 1..end).map { DocumentSegment(it, it / 10 + 1, "原文 $id $it") },
                end.takeIf { it < 512 },
            )
        }
        val expected = (1..4).flatMap { doc ->
            val scope = if (doc <= 2) DocumentScope.Temporary("leaf", "work") else DocumentScope.Library
            (0..500 step 50).map { Triple(scope, "doc-$doc", it) }
        }
        assertEquals(expected + expected.first(), requests)
        assertContains(output.toString(), "原文 doc-4 512")
        assertEquals(2, output.toString().lineSequence().count { it == "原文 doc-1 2" })
        assertEquals(1, output.toString().lineSequence().count { it == "原文 doc-1 3" })
    }

    @Test fun exportRejectsMismatchedPageAndCoalescesMissingOrCancelledSources() = runTest {
        val source = DocumentSource("doc-one", "资料.pdf", DocumentArea.Temporary, 1, 9)
        val deleted = source.copy(documentId = "doc-deleted", scope = DocumentArea.Library)
        val message = ChatMessage("m", "提问", "now", botId = "leaf", sessionId = "work", documentSources =
            listOf(source, source.copy(segment = 2), deleted, deleted.copy(segment = 50), deleted.copy(segment = 51)))
        val output = StringWriter()
        val requests = mutableListOf<String>()
        writeChatExport(output, "leaf", "work", "title", "", history = {
            ChatHistory(listOf(message), true, "work")
        }) { scope, id, _, _ ->
            requests += id
            if (id == deleted.documentId) {
                assertEquals(DocumentScope.Library, scope)
                throw ChatException("deleted", "document_not_found", 404)
            }
            DocumentPage(
                DocumentInfo(id, source.name, "pdf", source.scope, "now", 2, 20),
                listOf(DocumentSegment(1, 8, "页码不符"), DocumentSegment(2, 9, "可用原文")),
                null,
            )
        }
        assertEquals(listOf(source.documentId, deleted.documentId), requests)
        assertContains(output.toString(), "段落定位已变化")
        assertContains(output.toString(), "可用原文")
        assertFalse(output.toString().contains("页码不符"))
        assertEquals(3, output.toString().lineSequence().count { it.contains("来源已删除") })

        val entered = CompletableDeferred<Unit>()
        requests.clear()
        val running = launch {
            writeChatExport(StringWriter(), "leaf", "work", "title", "", history = {
                ChatHistory(listOf(message), true, "work")
            }) { _, id, _, _ ->
                requests += id
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        entered.await()
        running.cancelAndJoin()
        assertEquals(listOf(source.documentId), requests)
    }

    @Test fun summaryIsReadOnlyAndDistinguishesEmptyFailureAndExpiredResults() = runTest {
        assertEquals(EarlySummary.Empty, readEarlySummary({ true }) { "" })
        assertEquals(EarlySummary.Content("早期问答"), readEarlySummary({ true }) { "早期问答" })
        assertEquals(EarlySummary.Unauthorized, readEarlySummary({ true }) { throw ChatException("", "unauthorized", 401) })
        assertIs<EarlySummary.Unavailable>(readEarlySummary({ true }) { throw ChatException("", "http_error", 404) })
        assertIs<EarlySummary.Unavailable>(readEarlySummary({ true }) { throw ChatException("", "connection_failed") })
        assertNull(readEarlySummary({ false }) { fail("Inactive summary must not request") })
        var conversation = "work"
        var version = "initial"
        for (change in listOf<() -> Unit>({ conversation = "other" }, { version = "later" })) {
            val started = CompletableDeferred<Unit>()
            val wire = CompletableDeferred<String>()
            val request = async {
                readEarlySummary({ conversation == "work" && version == "initial" }) {
                    started.complete(Unit)
                    wire.await()
                }
            }
            started.await()
            change()
            wire.complete("过期摘录")
            assertNull(request.await())
            conversation = "work"
            version = "initial"
        }
    }

    @Test fun reorderedSelectionCannotConfirmOldGroupAndSourcePositionIncludesPdfPage() {
        val gate = DocumentPreviewGate<List<String>>()
        gate.setWindowFocused(true)
        val ordered = listOf("pdf", "library")
        val preview = checkNotNull(gate.begin(ordered))
        val reversed = moveDocument(ordered, 0, 1)
        assertEquals(listOf("library", "pdf"), reversed)
        assertFalse(gate.consume(preview, reversed))
        gate.invalidate()
        assertFalse(gate.consume(preview, ordered))
        val next = checkNotNull(gate.begin(reversed))
        assertTrue(gate.consume(next, reversed))
        assertFalse(gate.consume(next, reversed))
        assertEquals("第 4 页 · 第 9 段", position(9, 4))
    }
}
