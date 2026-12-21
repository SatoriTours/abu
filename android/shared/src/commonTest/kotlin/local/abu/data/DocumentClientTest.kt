package local.abu.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import io.ktor.http.content.OutgoingContent
import kotlinx.serialization.json.*
import kotlin.test.*

class DocumentClientTest {
    private val id = "doc-abcdefghijklmnopqrstuvwxyz"
    private val meta = """{"id":"$id","name":"兰花 & 问.txt","format":"txt","scope":"temporary","createdAt":"2026-12-15T00:00:00Z","segmentCount":1,"textBytes":15}"""
    private val target = DocumentScope.Temporary("writer", "work")
    private val dest = "route-b"
    private val receipt = "R".repeat(46)
    private val selection = """{"id":"$id","mode":"ask","modelId":"","destinationId":"$dest","selectionId":"$receipt"}"""
    private val turn = """{"id":"turn","content":"兰花？","createdAt":"now","botId":"writer","sessionId":"work","document":$selection,"usesSource":true}"""
    private val sources = ""","documentSources":[{"documentId":"$id","name":"兰花 & 问.txt","scope":"temporary","segment":1}]"""

    @Test fun retrySendsSameEncodedScopeKeyAndOriginalBytes() = runBlocking {
        val bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte(), 65, 13, 10)
        var calls = 0
        HttpClient(MockEngine { r ->
            assertEquals(HttpMethod.Post, r.method)
            assertEquals("/api/chat/documents", r.url.encodedPath)
            assertEquals("writer", r.url.parameters["botId"])
            assertEquals("work", r.url.parameters["sessionId"])
            assertEquals("upload-one", r.url.parameters["uploadId"])
            assertEquals("兰花 & 问.txt", r.url.parameters["name"])
            assertEquals("Bearer test", r.headers[HttpHeaders.Authorization])
            assertEquals(ContentType.Application.OctetStream, r.body.contentType)
            assertContentEquals(bytes, r.body.toByteArray())
            when (++calls) {
                1 -> respond("""{"error":"document_busy"}""", HttpStatusCode.TooManyRequests)
                2 -> respond(meta, HttpStatusCode.Created)
                else -> respond(meta)
            }
        }).use {
            val api = ChatClient(it)
            assertEquals("document_busy", assertFailsWith<ChatException> {
                api.importDocument("test", target, "兰花 & 问.txt", "upload-one", bytes)
            }.code)
            repeat(2) {
                assertEquals(id, api.importDocument("test", target, "兰花 & 问.txt", "upload-one", bytes).id)
            }
            assertEquals(3, calls)
        }
    }

    @Test fun previewMustNotGenerateAndConfirmedSendAndStreamKeepActualSource() = runBlocking {
        val previewResult = """{"selection":$selection,"document":$meta,"segments":[{"segment":1,"text":"兰花 蓝色"}]}"""
        val paths = mutableListOf<String>()
        HttpClient(MockEngine { r ->
            paths += r.url.encodedPath
            val body = Json.parseToJsonElement(r.body.toByteArray().decodeToString()).jsonObject
            assertEquals("work", body.string("sessionId"))
            when (r.url.encodedPath) {
                "/api/chat/documents/$id/preview" -> {
                    assertTrue(r.url.parameters.isEmpty())
                    assertEquals("writer", body.string("botId"))
                    assertEquals("兰花？", body.string("content"))
                    assertEquals(dest, body.string("destinationId"))
                    assertEquals("", body.string("modelId"))
                    respond(previewResult)
                }
                "/api/chat/messages" -> {
                    assertEquals(Json.parseToJsonElement(selection), body["document"])
                    assertEquals(setOf("id", "content", "botId", "sessionId", "document"), body.keys)
                    respond(turn, HttpStatusCode.Created)
                }
                "/api/chat/replies/stream" -> {
                    assertEquals("run-one", body.string("runId"))
                    assertFalse("autoLookup" in body)
                    respond("event: done\ndata: ${turn.dropLast(1)},\"reply\":\"蓝色\",\"replyStatus\":\"completed\"$sources}\n\n")
                }
                else -> error("Unexpected request")
            }
        }).use {
            val api = ChatClient(it)
            val preview = api.previewDocument("test", target, id, DocumentMode.Ask, "兰花？", "", dest)
            assertEquals(listOf("/api/chat/documents/$id/preview"), paths)
            assertEquals("兰花 蓝色", preview.segments.single().text)
            assertTrue(api.send("test", "turn", "兰花？", "writer", "work", document = preview.selection).usesSource)
            val done = api.replyStream("test", "turn", false, "writer", "run-one", sessionId = "work", expectedDocumentId = id) {}
            assertEquals(id, done.documentSources.single().documentId)
            assertEquals(target, done.documentSources.single().scope.inConversation(done.botId, done.sessionId))
        }
    }
    @Test fun libraryAndTemporaryRequestsNeverMixScopeAndSearchCanLocateOriginalPage() = runBlocking {
        val libraryId = "doc-ABCDEFGHIJKLMNOPQRSTUVWXYZ"
        val library = meta.replace(id, libraryId).replace("temporary", "library").replace(""""segmentCount":1""", """"segmentCount":3""")
        val hit = """{"documentId":"$libraryId","name":"兰花 & 问.txt","scope":"library","segment":2,"page":4,"excerpt":"蓝色"}"""
        var copies = 0
        var deletes = 0
        HttpClient(MockEngine { r ->
            assertEquals("Bearer owner", r.headers[HttpHeaders.Authorization])
            val query = r.url.parameters
            if (r.url.encodedPath.endsWith("/library")) {
                assertEquals("/api/chat/documents/$id/library", r.url.encodedPath)
                assertEquals(HttpMethod.Post, r.method)
                assertEquals(setOf("botId", "sessionId", "uploadId"), query.names())
                assertEquals("writer", query["botId"])
                assertEquals("work", query["sessionId"])
                assertEquals("copy-one", query["uploadId"])
                assertTrue(r.body is OutgoingContent.NoContent || r.body.toByteArray().isEmpty())
                respond(library, if (++copies == 1) HttpStatusCode.Created else HttpStatusCode.OK)
            } else {
                assertEquals("library", query["scope"])
                assertNull(query["botId"])
                assertNull(query["sessionId"])
                when (r.url.encodedPath) {
                    "/api/chat/documents" -> respond("""{"documents":[$library]}""")
                    "/api/chat/documents/search" -> {
                        assertEquals("兰花 & 蓝色", query["q"])
                        assertEquals(libraryId, query["documentId"])
                        respond("""{"hits":[$hit],"more":true}""")
                    }
                    "/api/chat/documents/$libraryId" -> if (r.method == HttpMethod.Delete) {
                        if (++deletes == 1) respond("""{"id":"$libraryId","deleted":true}""")
                        else respond("""{"error":"document_not_found"}""", HttpStatusCode.NotFound)
                    } else {
                        assertEquals("1", query["limit"])
                        when (query["offset"]) {
                            "1" -> respond("""${library.dropLast(1)},"segments":[{"segment":2,"page":4,"text":"蓝色"}],"nextOffset":2}""")
                            "2" -> respond("""${library.dropLast(1)},"segments":[{"segment":3,"page":5,"text":"末段"}]}""")
                            else -> error("Wrong offset")
                        }
                    }
                    else -> error("Wrong route")
                }
            }
        }).use {
            val api = ChatClient(it)
            repeat(2) { assertEquals(libraryId, api.copyDocumentToLibrary("owner", target, id, "copy-one").id) }
            val scope = DocumentScope.Library
            assertEquals(libraryId, api.listDocuments("owner", scope).single().id)
            val search = api.searchDocuments("owner", scope, "兰花 & 蓝色", libraryId)
            assertTrue(search.more)
            val source = search.hits.single().source
            assertEquals(scope, source.scope.inConversation("another", "other"))
            val page = api.readDocument("owner", scope, source.documentId, source.segment - 1, 1)
            assertEquals(DocumentSegment(2, 4, "蓝色"), page.segments.single())
            val last = api.readDocument("owner", scope, source.documentId, assertNotNull(page.nextOffset), 1)
            assertEquals("末段", last.segments.single().text)
            assertNull(last.nextOffset)
            api.deleteDocument("owner", scope, libraryId)
            assertEquals("document_not_found", assertFailsWith<ChatException> { api.deleteDocument("owner", scope, libraryId) }.code)
        }
    }

    @Test fun documentsNeverFallBackOnUnsupportedServerOrHideRejection() = runBlocking {
        val cases = listOf(
            Triple(HttpStatusCode.NotFound, null, "documents_unavailable"),
            Triple(HttpStatusCode.MethodNotAllowed, null, "documents_unavailable"),
            Triple(HttpStatusCode.NotImplemented, "pdf_extraction_unavailable", "pdf_extraction_unavailable"),
            Triple(HttpStatusCode.Unauthorized, "unauthorized", "unauthorized"),
            Triple(HttpStatusCode.Conflict, "document_quota", "document_quota"),
            Triple(HttpStatusCode.Conflict, "document_upload_conflict", "document_upload_conflict"),
            Triple(HttpStatusCode.Conflict, "document_in_use", "document_in_use"),
            Triple(HttpStatusCode.Conflict, "document_scope_changed", "document_scope_changed"),
            Triple(HttpStatusCode.Conflict, "document_selection_changed", "document_selection_changed"),
            Triple(HttpStatusCode.Conflict, "material_model_changed", "material_model_changed"),
            Triple(HttpStatusCode.Conflict, "session_model_unavailable", "session_model_unavailable"),
            Triple(HttpStatusCode.UnprocessableEntity, "document_no_match", "document_no_match"),
            Triple(HttpStatusCode.UnprocessableEntity, "document_summary_limit", "document_summary_limit"),
            Triple(HttpStatusCode.PayloadTooLarge, null, "document_limit"),
        )
        for ((status, code, expected) in cases) {
            var calls = 0
            HttpClient(MockEngine { r ->
                calls++
                assertEquals("/api/chat/documents/$id/preview", r.url.encodedPath)
                respond(code?.let { """{"error":"$it"}""" } ?: "not-json", status)
            }).use {
                val e = assertFailsWith<ChatException> {
                    ChatClient(it).previewDocument("test", target, id, DocumentMode.Ask, "兰花？", "", dest)
                }
                assertEquals(expected, e.code)
                assertEquals(status.value, e.statusCode)
                assertEquals(1, calls)
            }
        }
    }

    @Test fun receiptCannotTravelToAnotherQuestionOrSessionOrCombineWithOtherSources() = runBlocking {
        var server = "https://example.invalid"
        var calls = 0
        HttpClient(MockEngine { r ->
            calls++
            assertEquals("/api/chat/documents/$id/preview", r.url.encodedPath)
            respond("""{"selection":$selection,"document":$meta,"segments":[{"segment":1,"text":"蓝色"}]}""")
        }).use {
            val api = ChatClient(it) { server }
            val confirmed = api.previewDocument("test", target, id, DocumentMode.Ask, "兰花？", "", dest).selection
            assertEquals("document_selection_changed", assertFailsWith<ChatException> {
                api.send("test", "turn", "另一个问题", "writer", "work", document = confirmed)
            }.code)
            assertEquals("document_selection_changed", assertFailsWith<ChatException> {
                api.send("test", "turn", "兰花？", "writer", "other", document = confirmed)
            }.code)
            assertEquals("document_source_conflict", assertFailsWith<ChatException> {
                api.send("test", "turn", "兰花？", "writer", "work", quoteId = "quote", document = confirmed)
            }.code)
            assertEquals("document_source_conflict", assertFailsWith<ChatException> {
                api.send("test", "turn", "兰花？", "writer", "work", reminder = true, document = confirmed)
            }.code)
            assertEquals("document_source_conflict", assertFailsWith<ChatException> {
                api.send("test", "turn", "兰花？", "writer", "work",
                    material = ChatMaterial("old", "text/plain", "旧附件", "", dest), document = confirmed)
            }.code)
            assertEquals("document_source_conflict", assertFailsWith<ChatException> {
                api.replyStream("test", "turn", false, "writer", "run", sessionId = "work",
                    autoLookup = true, expectedDocumentId = id) {}
            }.code)
            assertEquals("document_selection_changed", assertFailsWith<ChatException> {
                api.send("another-account", "turn", "兰花？", "writer", "work", document = confirmed)
            }.code)
            server = "https://other.invalid"
            assertEquals("document_selection_changed", assertFailsWith<ChatException> {
                api.send("test", "turn", "兰花？", "writer", "work", document = confirmed)
            }.code)
            server = "https://example.invalid"
            assertEquals(1, calls)
        }
    }

    @Test fun fullSummaryRejectsPartialPreviewAndWrongDestination() = runBlocking {
        val receipt = selection.replace("ask", "summarize")
        HttpClient(MockEngine { r ->
            val body = Json.parseToJsonElement(r.body.toByteArray().decodeToString()).jsonObject
            assertEquals("summarize", body.string("mode"))
            val altered = if (body.string("content") == "所有原文") receipt.replace(dest, "other-route") else receipt
            val doc = meta.replace(""""segmentCount":1""", """"segmentCount":2""")
            val parts = if (body.string("content") == "所有原文")
                """[{"segment":1,"text":"一"},{"segment":2,"text":"二"}]""" else """[{"segment":1,"text":"一"}]"""
            respond("""{"selection":$altered,"document":$doc,"segments":$parts}""")
        }).use {
            val api = ChatClient(it)
            for (question in listOf("试试截断", "所有原文")) {
                assertEquals("invalid_response", assertFailsWith<ChatException> {
                    api.previewDocument("test", target, id, DocumentMode.Summarize, question, "", dest)
                }.code)
            }
        }
    }

    @Test fun largeDoneAndByIdAndHistoryRetainEveryRealPosition() = runBlocking {
        // Go JSON HTML-escapes this valid name, yielding a legitimate >256 KiB done frame.
        val escapedName = "\\u003c".repeat(116) + ".txt"
        val citations = (1..512).joinToString(",") {
            """{"documentId":"$id","name":"$escapedName","scope":"temporary","segment":$it}"""
        }
        val completed = """${turn.dropLast(1)},"reply":"总结","replyStatus":"completed","documentSources":[$citations]}"""
        assertTrue(completed.length > 256 * 1024)
        HttpClient(MockEngine { r ->
            when (r.url.encodedPath) {
                "/api/chat/replies/stream" -> respond("event: done\ndata: $completed\n\n")
                "/api/chat/messages/turn" -> {
                    assertEquals("writer", r.url.parameters["botId"])
                    assertEquals("work", r.url.parameters["sessionId"])
                    respond(completed)
                }
                "/api/chat/messages" -> respond("""{"messages":[$completed],"sessionId":"work","modelConfigured":true}""")
                else -> error("Wrong route")
            }
        }).use {
            val api = ChatClient(it)
            val results = listOf(
                api.replyStream("test", "turn", false, "writer", "run-one", sessionId = "work", expectedDocumentId = id) {},
                api.getMessage("test", "turn", "writer", "work"),
                api.history("test", "writer", "work").single(),
            )
            for (result in results) {
                assertEquals((1..512).toList(), result.documentSources.map { it.segment })
                assertEquals(target, result.documentSources.last().scope.inConversation(result.botId, result.sessionId))
            }
        }
    }

    @Test fun mismatchedOrTruncatedPageCannotBeShownAsComplete() = runBlocking {
        val bad = listOf(
            """${meta.dropLast(1)},"segments":[],"nextOffset":1}""",
            """${meta.replace("temporary", "library").dropLast(1)},"segments":[{"segment":1,"text":"其他范围"}]}""",
            """${meta.replace("segmentCount\":1", "segmentCount\":2").dropLast(1)},"segments":[{"segment":1,"text":"第一页"}]}""",
        )
        for (result in bad) {
            HttpClient(MockEngine { respond(result) }).use {
                assertEquals("invalid_response", assertFailsWith<ChatException> {
                    ChatClient(it).readDocument("test", target, id, offset = 0, limit = 1)
                }.code)
            }
        }
    }

    @Test fun largeChatHistoryRetriesWithSmallerPageAndPreservesServerCursor() = runBlocking {
        val readLimits = mutableListOf<String?>()
        HttpClient(MockEngine { r ->
            val limit = r.url.parameters["limit"]
            assertEquals("cursor-before", r.url.parameters["before"])
            assertEquals("work", r.url.parameters["sessionId"])
            readLimits += limit
            if (limit == "50") respond(ByteArray(10 * 1024 * 1024 + 1) { 32 })
            else respond("""{"messages":[$turn],"sessionId":"work","modelConfigured":true,"hasMore":true,"nextBefore":"turn"}""")
        }).use {
            val page = ChatClient(it).loadHistory("test", "writer", "work", before = "cursor-before", limit = 50)
            assertEquals(listOf<String?>("50", "8"), readLimits.toList())
            assertEquals("turn", page.messages.single().id)
            assertTrue(page.hasMore)
            assertEquals("turn", page.nextBefore)
        }
    }

}
