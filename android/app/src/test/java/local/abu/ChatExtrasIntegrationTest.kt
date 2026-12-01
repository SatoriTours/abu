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
}
