package local.abu.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

class KnowledgeOperationsTest {
    @Test fun folderQuestionSearchPreservesOcrPageAndDoesNotSubmitReply() = runBlocking {
        HttpClient(MockEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("/api/chat/documents/search", request.url.encodedPath)
            assertEquals("library", request.url.parameters["scope"])
            assertEquals("field", request.url.parameters["folder"])
            assertEquals("question", request.url.parameters["mode"])
            assertEquals("How is the orbital assay run?", request.url.parameters["q"])
            respond("""{"hits":[{"documentId":"doc-11111111111111111111111111111111","name":"Fixture.pdf","scope":"library","segment":2,"page":3,"ocr":true,"excerpt":"Orbital assay"}],"more":false}""")
        }).use { http ->
            val result = ChatClient(http).searchDocuments("fixture-token", DocumentScope.Library,
                "How is the orbital assay run?", byQuestion = true, folderId = "field")
            assertEquals(3, result.hits.single().source.page)
            assertTrue(result.hits.single().source.ocr)
        }
    }

    @Test fun temporaryCreationSendsOptInAndParsesScope() = runBlocking {
        HttpClient(MockEngine { request ->
            assertEquals("/api/chat/sessions", request.url.encodedPath)
            assertEquals("1", request.headers["Abu-Chat-Knowledge"])
            val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            assertTrue(body.getValue("temporary").jsonPrimitive.boolean)
            respond("""{"id":"temp","botId":"abu","title":"Temporary","createdAt":"stamp","updatedAt":"stamp","temporary":true}""",
                status = HttpStatusCode.Created)
        }).use { http ->
            assertTrue(ChatClient(http).createSession("fixture-token", "temp", "Temporary", "abu", temporary = true).temporary)
        }
    }

    @Test fun groupKnowledgePreviewAndConfirmationKeepTheSameExplicitSelection() = runBlocking {
        var previews = 0
        var confirms = 0
        HttpClient(MockEngine { request ->
            assertEquals("/api/groups/room/knowledge",request.url.encodedPath)
            assertEquals(HttpMethod.Post,request.method)
            val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            assertEquals("room-request",body.string("id"))
            assertEquals(listOf("group-file"),body.getValue("files").jsonArray.map { it.jsonPrimitive.content })
            assertEquals("destination",body.string("destination"))
            assertEquals("orbital assay",body.string("question"))
            if ("confirm" in body) {
                confirms++
                assertEquals("opaque",body.string("confirm"))
                respond("""{"ok":true}""",status=HttpStatusCode.Created)
            } else {
                previews++
                respond("""{"confirm":"opaque","model":"fixture","hits":[]}""")
            }
        }) { followRedirects = false }.use { http ->
            val groups = GroupsClient(http, "https://abu.example.com", false)
            val bot = GroupBotInfo("abu","Fixture",true,destination="destination")
            val token = "fixture-token-0123456789"
            val review = groups.askKnowledge(token,"room","room-request","orbital assay",listOf("group-file"),bot)
            assertEquals(0,confirms)
            groups.askKnowledge(token,"room","room-request","orbital assay",listOf("group-file"),bot,review.string("confirm"))
            assertEquals(1,previews)
            assertEquals(1,confirms)
        }
    }
}
