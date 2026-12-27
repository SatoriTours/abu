package local.abu.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class ChatHistoryPagingBudgetTest {
    @Test fun defaultAndExplicitLargePagesShrinkWithTheSameCursor() = runBlocking {
        val name = "\\u003c".repeat(116) + ".txt"
        val sources = ('a'..'d').flatMap { seed ->
            val id = "doc-" + seed.toString().repeat(36)
            (1..512).map { segment ->
                """{"documentId":"$id","name":"$name","scope":"temporary","segment":$segment}"""
            }
        }.joinToString(",")
        fun message(id: String): String =
            """{"id":"$id","botId":"leaf","sessionId":"work","content":"问题","createdAt":"now","usesSource":true,"documentSources":[$sources]}"""
        val one = message("only")
        val eight = (1..8).joinToString(",") { message("m$it") }
        assertTrue(one.length > 1_600_000)
        assertTrue(eight.length > 10 * 1024 * 1024)
        for (requestedLimit in listOf(null, 50)) {
            val limits = mutableListOf<String?>()
            HttpClient(MockEngine { request ->
                val query = request.url.parameters
                assertEquals(HttpMethod.Get, request.method)
                assertEquals("/api/chat/messages", request.url.encodedPath)
                assertEquals("anchor", query["before"])
                assertEquals("leaf", query["botId"])
                assertEquals("work", query["sessionId"])
                val limit = query["limit"]
                limits += limit
                val rows = if (limit == "1") one else eight
                val cursor = if (limit == "1") "only" else "m1"
                respond("""{"messages":[$rows],"sessionId":"work","modelConfigured":true,"hasMore":true,"nextBefore":"$cursor"}""")
            }).use { http ->
                val page = ChatClient(http).loadHistory("fixture", "leaf", "work", "anchor", requestedLimit)
                assertTrue(page.supportsPaging)
                assertTrue(page.hasMore)
                assertEquals("only", page.nextBefore)
                assertEquals(2048, page.messages.single().documentSources.size)
            }
            assertEquals(listOf(requestedLimit?.toString(), "8", "1"), limits)
        }
    }

    @Test fun fallbackWithoutPagingMetadataCannotLookCompleteAndSinglePageRemainsBounded() = runBlocking {
        val oversized = "x".repeat(10 * 1024 * 1024 + 1)
        val limits = mutableListOf<String?>()
        HttpClient(MockEngine { request ->
            val limit = request.url.parameters["limit"]
            limits += limit
            if (limit == null || limit == "1") respond(oversized)
            else respond("""{"messages":[],"modelConfigured":true}""")
        }).use { http ->
            val client = ChatClient(http)
            assertEquals("history_paging_unavailable",
                assertFailsWith<ChatException> { client.loadHistory("fixture") }.code)
            assertEquals("response_too_large",
                assertFailsWith<ChatException> { client.loadHistory("fixture", limit = 1) }.code)
        }
        assertEquals(listOf(null, "8", "1"), limits)
    }

    @Test fun historyStillReturnsTheServerDefaultPageWithNoLimitOrNextPageRequest() = runBlocking {
        var requests = 0
        HttpClient(MockEngine { request ->
            requests++
            assertTrue(request.url.parameters.isEmpty())
            respond("""{"messages":[{"id":"m","content":"旧服务","createdAt":"now"}],"modelConfigured":false}""")
        }).use { http ->
            assertEquals("m", ChatClient(http).history("fixture").single().id)
        }
        assertEquals(1, requests)
    }
}
