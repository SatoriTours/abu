package local.abu.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import io.ktor.http.content.TextContent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

class GroupedDocumentsClientTest {
    private val pdf = "doc-" + "a".repeat(30)
    private val library = "doc-" + "b".repeat(30)
    private val target = DocumentScope.Temporary("leaf", "work")
    private val destination = "destination-1"
    private val question = "比较兰花的资料"
    private val ids = listOf(pdf, library)
    private fun receipt(order: List<String>, mode: String) =
        """{"documentIds":[${order.joinToString(",") { "\"$it\"" }}],"mode":"$mode","modelId":"","destinationId":"$destination","selectionId":"${"A".repeat(70)}"}"""

    private fun group(id: String, count: Int = 1, segments: Int = count, text: String = "兰花"): String {
        val isPdf = id == pdf
        val page = if (isPdf) ""","page":4""" else ""
        val parts = (1..segments).joinToString(",") { """{"segment":$it$page,"text":${JsonPrimitive(text)}}""" }
        val doc = """{"id":"$id","name":"文档.${if (isPdf) "pdf" else "txt"}","format":"${if (isPdf) "pdf" else "txt"}","scope":"${if (isPdf) "temporary" else "library"}","createdAt":"now","segmentCount":$count,"textBytes":262144}"""
        return """{"document":$doc,"segments":[$parts]}"""
    }

    @Test fun comparePreservesOrderedReceiptAndSupportsExactPdfSourceAndHistoryRetry() = runBlocking {
        val selected = receipt(ids, "compare")
        val base = """"id":"turn","content":"$question","createdAt":"now","botId":"leaf","sessionId":"work","usesSource":true,"document":$selected"""
        val sources = ids.mapIndexed { i, id ->
            val page = if (i == 0) ""","page":4""" else ""
            """{"documentId":"$id","name":"文档.${if (i == 0) "pdf" else "txt"}","scope":"${if (i == 0) "temporary" else "library"}","segment":1$page}"""
        }.joinToString(",")
        var sent = 0
        var replies = 0
        HttpClient(MockEngine { request ->
            val body = (request.body as? TextContent)?.text?.let { Json.parseToJsonElement(it).jsonObject }
            when (request.url.encodedPath) {
                "/api/chat/documents/preview" -> {
                    assertEquals("leaf", body?.getValue("botId")?.jsonPrimitive?.content)
                    assertEquals(ids, body?.getValue("documentIds")?.jsonArray?.map { it.jsonPrimitive.content })
                    respond("""{"selection":$selected,"documents":[${group(pdf)},${group(library)}]}""")
                }
                "/api/chat/messages" -> if (request.method == HttpMethod.Post) {
                    assertEquals(Json.parseToJsonElement(selected), body?.get("document"))
                    sent++
                    respond("{$base}", HttpStatusCode.Created)
                } else respond("""{"messages":[{$base}],"sessionId":"work","modelConfigured":true}""")
                "/api/chat/replies/stream" -> {
                    assertEquals("round", body?.getValue("runId")?.jsonPrimitive?.content)
                    assertTrue(body?.getValue("retry")?.jsonPrimitive?.boolean == true)
                    replies++
                    respond("event: done\ndata: {$base,\"replyStatus\":\"completed\",\"reply\":\"结果\",\"runId\":\"round\",\"documentSources\":[$sources]}\n\n",
                        headers = headersOf(HttpHeaders.ContentType, "text/event-stream"))
                }
                "/api/chat/documents/$pdf" -> {
                    assertEquals("0", request.url.parameters["offset"])
                    assertEquals("1", request.url.parameters["limit"])
                    val fixture = Json.parseToJsonElement(group(pdf)).jsonObject
                    val metadata = fixture.getValue("document").jsonObject
                    respond(JsonObject(metadata + ("segments" to fixture.getValue("segments"))).toString())
                }
                else -> fail("Unexpected route")
            }
        }).use { http ->
            val client = ChatClient(http)
            val preview = client.previewDocuments("owner", target, ids, DocumentMode.Compare, question, "", destination)
            assertEquals(listOf(DocumentArea.Temporary, DocumentArea.Library), preview.documents.map { it.document.scope })
            assertEquals(4, preview.documents.first().segments.single().page)
            for ((token, role, session) in listOf(Triple("other", "leaf", "work"), Triple("owner", "abu", "work"),
                Triple("owner", "leaf", "other"))) {
                assertEquals("document_selection_changed", assertFailsWith<ChatException> {
                    client.send(token, "turn", question, role, session, document = preview.selection)
                }.code)
            }
            assertFailsWith<ChatException> {
                client.send("owner", "turn", question + "?", "leaf", "work", document = preview.selection)
            }
            client.send("owner", "turn", question, "leaf", "work", document = preview.selection)
            val saved = client.loadHistory("owner", "leaf", "work").messages.single()
            assertEquals(ids, saved.documentIds)
            val completed = client.replyStream("owner", saved.id, true, "leaf", "round", sessionId = "work",
                expectedDocumentIds = saved.documentIds) {}
            assertEquals(ids, completed.documentSources.map { it.documentId })
            val source = completed.documentSources.first()
            assertEquals(4, client.readDocument("owner", target, source.documentId, source.segment - 1, 1).segments.single().page)
            assertEquals(1, sent)
            assertEquals(1, replies)
        }
    }

    @Test fun rejectsChangedOrderMissingPartsAndInvalidSelectionsBeforeSending() = runBlocking {
        var response = """{"selection":${receipt(ids.reversed(), "compare")},"documents":[${group(library)},${group(pdf)}]}"""
        var requests = 0
        HttpClient(MockEngine { requests++; respond(response) }).use { http ->
            val client = ChatClient(http)
            for (bad in listOf(listOf(pdf), listOf(pdf, pdf), List(5) { pdf })) {
                assertFailsWith<IllegalArgumentException> { client.previewDocuments("owner", target, bad, DocumentMode.Compare, question, "", destination) }
            }
            assertEquals(0, requests)
            suspend fun reject() {
                assertEquals("invalid_response", assertFailsWith<ChatException> {
                    client.previewDocuments("owner", target, ids, DocumentMode.Compare, question, "", destination)
                }.code)
            }
            reject()
            response = """{"selection":${receipt(ids, "compare")},"documents":[${group(pdf, count = 2, segments = 1)},${group(library)}]}"""
            reject()
            response = """{"selection":${receipt(ids, "compare")},"documents":[${group(pdf, count = 100, text = "字".repeat(1000))},${group(library)}]}"""
            reject()
            response = """{"selection":${receipt(ids, "compare")},"documents":[${group(pdf, count = 512, text = "字".repeat(1000))},${group(library, count = 512, text = "字".repeat(1000))}]}"""
            reject()
        }
    }

    @Test fun honorsLongSummaryPdfAskAndExplicitServerRejections() = runBlocking {
        var mode = DocumentMode.Summarize
        var reject: String? = null
        HttpClient(MockEngine { request ->
            reject?.let { return@MockEngine respond("""{"error":"$it"}""", HttpStatusCode.UnprocessableEntity) }
            assertEquals(mode.wire, Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                .getValue("mode").jsonPrimitive.content)
            val groups = if (mode == DocumentMode.Summarize)
                group(pdf, 140, text = "a".repeat(960)) + "," + group(library, 140, text = "b".repeat(960))
            else group(pdf, 512, 2) + "," + group(library, 8, 1)
            respond("""{"selection":${receipt(ids, mode.wire)},"documents":[$groups]}""")
        }).use { http ->
            val client = ChatClient(http)
            suspend fun preview() = client.previewDocuments("owner", target, ids, mode, question, "", destination)
            assertEquals(280, preview().documents.sumOf { it.segments.size })
            mode = DocumentMode.Ask
            assertEquals(4, preview().documents.first().segments.last().page)
            for (code in listOf("document_no_match", "document_summary_limit")) {
                reject = code
                assertEquals(code, assertFailsWith<ChatException> { preview() }.code)
            }
        }
    }
}
