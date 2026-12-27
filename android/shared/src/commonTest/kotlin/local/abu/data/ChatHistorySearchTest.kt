package local.abu.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import io.ktor.http.content.TextContent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

class ChatHistorySearchTest {
    @Test fun searchUsesLiteralBodyAndStableFiltersThenOpensExactMessage() = runBlocking {
        val requests = mutableListOf<JsonObject>()
        HttpClient(MockEngine { request ->
            assertEquals("Bearer fixture", request.headers[HttpHeaders.Authorization])
            if (request.method == HttpMethod.Post) {
                assertEquals("/api/chat/search", request.url.encodedPath)
                assertTrue(request.url.parameters.isEmpty())
                val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                requests += body
                val first = requests.size == 1
                val id = if (first) "new" else "old"
                respond("""{"hits":[{"messageId":"$id","sessionId":"work","createdAt":"2026-01-01T12:00:00Z","match":"reply","excerpt":"甲_%"}],"hasMore":$first${if (first) ""","nextCursor":"88"""" else ""}}""")
            } else {
                assertEquals("/api/chat/messages/old", request.url.encodedPath)
                assertEquals("leaf", request.url.parameters["botId"])
                assertEquals("work", request.url.parameters["sessionId"])
                respond("""{"id":"old","botId":"leaf","sessionId":"work","content":"问题","reply":"甲_%","createdAt":"2026-01-01T12:00:00Z"}""")
            }
        }).use { http ->
            val client = ChatClient(http)
            val filter = ChatSearchFilter("甲_%", "leaf", from = "2026-01-01T00:00:00Z", to = "2026-01-02T00:00:00Z")
            val first = client.searchHistory("fixture", filter)
            val next = client.searchHistory("fixture", filter, first.nextCursor)
            assertEquals("88", first.nextCursor)
            assertNull(next.nextCursor)
            assertEquals(requests[0], JsonObject(requests[1] - "cursor"))
            assertEquals("甲_%", requests[0].getValue("query").jsonPrimitive.content)
            assertEquals("2026-01-02T00:00:00Z", requests[0].getValue("to").jsonPrimitive.content)
            assertFalse("sessionId" in requests[0])
            assertEquals("甲_%", client.getMessage("fixture", next.hits.single().messageId, "leaf", "work").reply)
        }
    }

    @Test fun oldSearchRouteAndExpiredOrWrongScopeReadRemainDistinct() = runBlocking {
        val filter = ChatSearchFilter("x", "leaf", "work")
        HttpClient(MockEngine { request ->
            when (request.url.encodedPath.substringAfterLast('/')) {
                "search" -> {
                    assertContains((request.body as TextContent).text, """"sessionId":"work"""")
                    respond("404 page not found", HttpStatusCode.NotFound)
                }
                "old" -> respond("""{"error":"message_not_found"}""", HttpStatusCode.NotFound)
                else -> respond("""{"id":"wrong","content":"x","createdAt":"now","botId":"leaf","sessionId":"other"}""")
            }
        }).use { http ->
            val client = ChatClient(http)
            assertEquals("search_unavailable", assertFailsWith<ChatException> { client.searchHistory("fixture", filter) }.code)
            assertEquals("message_not_found", assertFailsWith<ChatException> { client.getMessage("fixture", "old", "leaf", "work") }.code)
            assertEquals("invalid_response", assertFailsWith<ChatException> { client.getMessage("fixture", "wrong", "leaf", "work") }.code)
        }
    }

    @Test fun rejectsMalformedScopeAndNonAdvancingCursor() = runBlocking {
        val filter = ChatSearchFilter("x", "leaf", "work")
        HttpClient(MockEngine {
            respond("""{"sessionId":"work","hits":[{"messageId":"a","sessionId":"work","createdAt":"now","match":"content","excerpt":"x"}],"hasMore":true,"nextCursor":"8"}""")
        }).use { http ->
            assertEquals("invalid_response", assertFailsWith<ChatException> {
                ChatClient(http).searchHistory("fixture", filter, "8")
            }.code)
            assertEquals("invalid_response", assertFailsWith<ChatException> {
                ChatClient(http).searchHistory("fixture", filter.copy(sessionId = "other"))
            }.code)
        }
    }
}
