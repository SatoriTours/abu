package local.abu

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import local.abu.data.*
import local.abu.ui.ChatSession
import local.abu.ui.model.PendingCollaborationStore
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.*

/** Exercise the same ChatSession/ChatClient boundary as the screen, including a real on-disk reopen. */
class ChatExtrasIntegrationTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun lostPostThenColdOpenReadsOriginalReceiptWithoutChatSendOrSecondModelCall() = runBlocking {
        fun session() = ChatSession("token", collabStore = PendingCollaborationStore(temp.root,"server","member","token"))
        var postedId = ""
        val calls = mutableListOf<String>()
        HttpClient(MockEngine { req ->
            val path = req.url.encodedPath
            calls += "${req.method.value} $path"
            when (req.method) {
                HttpMethod.Get -> {
                    val run = if (postedId.isEmpty()) "" else """{"id":"$postedId","botId":"abu","sessionId":"s","task":"plan","status":"running","result":"","error":"","steps":[]}"""
                    respond("""{"botId":"abu","sessionId":"s","enabled":true,"revision":1,"runs":[$run]}""")
                }
                else -> respond("truncated response", HttpStatusCode.Created)
            }
        }).use { http ->
            val client = ChatClient(http) { "https://example.test" }
            val load = suspend { client.collaboration("token","abu","s") }
            val first = session().collaboration("abu","s")
            first.refresh(load=load)
            first.taskDraft = "plan"
            assertFalse(first.startTask(post={
                postedId = it.id
                client.startCollaboration("token","abu","s",it.id,it.task,it.revision)
            }, load=load))
            val reopened = session().collaboration("abu","s")
            assertEquals(postedId, reopened.pendingStart?.id)
            assertTrue(reopened.refresh(load=load))
            assertNull(reopened.pendingStart)
            assertEquals(postedId,reopened.runs.single().id)
        }
        assertEquals(listOf("GET /api/chat/collaboration","POST /api/chat/collaboration/runs","GET /api/chat/collaboration"),calls)
    }

    @Test fun collaborationReadOnlyPagingBeyond32IssuesOnlyGetRequestsWithoutModelTrigger() = runBlocking {
        val calls = mutableListOf<String>()
        HttpClient(MockEngine { req ->
            calls += "${req.method.value} ${req.url.encodedPath}?${req.url.encodedQuery}"
            assertEquals(HttpMethod.Get, req.method)
            assertEquals("abu", req.url.parameters["botId"])
            assertEquals("s", req.url.parameters["sessionId"])
            val range = when (req.url.parameters["before"]) {
                null -> 3..34
                "r3" -> 1..2
                else -> error("unexpected cursor ${req.url.parameters["before"]}")
            }
            val runs = range.joinToString(",") { i ->
                """{"id":"r$i","botId":"abu","sessionId":"s","task":"task $i","status":"completed","result":"ok $i","error":"","steps":[{"fromBotId":"abu","toBotId":"leaf","instruction":"step $i"}]}"""
            }
            respond("""{"botId":"abu","sessionId":"s","enabled":true,"revision":2,"runs":[$runs]}""")
        }).use { http ->
            val client = ChatClient(http) { "https://example.test" }
            val state = ChatSession("token").collaboration("abu", "s")
            assertTrue(state.refresh { client.collaboration("token", "abu", "s") })
            assertEquals(32, state.runs.size)
            assertEquals("r3", state.nextBefore)
            assertEquals(2, state.loadOlder { before -> client.collaboration("token", "abu", "s", before = before) })
            assertEquals((1..34).map { "r$it" }, state.runs.map { it.id })
            assertNull(state.nextBefore)
        }
        assertEquals(
            listOf(
                "GET /api/chat/collaboration?botId=abu&sessionId=s",
                "GET /api/chat/collaboration?botId=abu&sessionId=s&before=r3",
            ),
            calls,
        )
    }
}
