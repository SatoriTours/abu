package local.abu.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

class ChatWorkflowClientTest {
    @Test fun missingPreviewStampCannotSendMaterialOrHandoff() = runBlocking {
        HttpClient(MockEngine { error("unconfirmed route must not send a request") }).use {
            val client = ChatClient(it)
            assertEquals("material_model_changed", assertFailsWith<ChatException> {
                client.send("token","turn","hi",material=ChatMaterial("file","text/plain","text",""))
            }.code)
            assertEquals("material_model_changed", assertFailsWith<ChatException> {
                client.startCollaboration("token","abu","default","run","check",1,"reader","source")
            }.code)
        }
    }

    @Test fun completedReplyMustMatchItsSessionEvenWhenStreamed() = runBlocking {
        val wrong = """{"id":"ask","content":"hey","createdAt":"now","sessionId":"elsewhere","reply":"wrong","replyStatus":"completed"}"""
        HttpClient(MockEngine { r ->
            if (r.url.encodedPath.endsWith("/stream")) respond("event: done\ndata: $wrong\n\n",headers=headersOf(HttpHeaders.ContentType,"text/event-stream"))
            else respond(wrong)
        }).use {
            val client = ChatClient(it)
            assertEquals("invalid_response",assertFailsWith<ChatException> { client.reply("token","ask",false,sessionId="home") }.code)
            assertEquals("invalid_response",assertFailsWith<ChatException> { client.replyStream("token","ask",false,sessionId="home") {} }.code)
        }
    }

    @Test fun sendCarriesOnlyPreviewedMaterialAndScopedReference() = runBlocking {
        val material = ChatMaterial("摘录", "text/plain", "已选文字", "text", "route-a")
        HttpClient(MockEngine { r ->
            val body = Json.parseToJsonElement(r.body.toByteArray().decodeToString()).jsonObject
            assertEquals("session", body.string("sessionId"))
            assertEquals("route-a", body.getValue("material").jsonObject.string("destinationId"))
            assertEquals("text", body.getValue("material").jsonObject.string("modelId"))
            assertEquals("已选文字", body.getValue("material").jsonObject.string("data"))
            assertEquals("old", body.string("quoteId"))
            respond("""{"id":"one","botId":"writer","sessionId":"session","content":"检查","createdAt":"now","materialName":"摘录","quoteId":"old"}""", HttpStatusCode.Created)
        }) { followRedirects = false }.use {
            val message = ChatClient(it).send("token","one","检查","writer","session",material,"old")
            assertEquals("摘录", message.materialName)
            assertEquals("old", message.quoteId)
        }
    }

    @Test fun unknownReceiptIsNotTheSameAsCancellation() = runBlocking {
        HttpClient(MockEngine { r ->
            assertEquals(HttpMethod.Get, r.method)
            assertEquals("abu", r.url.parameters["botId"])
            when (r.url.encodedPath) {
                "/api/task-plans/missing" -> respond("""{"error":"plan_not_found"}""", HttpStatusCode.NotFound)
                "/api/task-plans/cancelled" -> respond("""{"error":"plan_deleted"}""", HttpStatusCode.Gone)
                else -> respond("""{"error":"storage_unavailable"}""", HttpStatusCode.ServiceUnavailable)
            }
        }) { followRedirects = false }.use {
            val api = TaskScheduleClient(it)
            assertNull(api.get("token","abu","missing"))
            assertEquals("plan_deleted",assertFailsWith<TaskException> { api.get("token","abu","cancelled") }.code)
            assertEquals("storage_unavailable",assertFailsWith<TaskException> { api.get("token","abu","unknown") }.code)
        }
    }

    @Test fun draftAndSummaryBelongToTheOriginalConversation() = runBlocking {
        HttpClient(MockEngine { r ->
            if (r.method == HttpMethod.Post)
                respond("""{"botId":"abu","sessionId":"home","id":"saved","content":"扫地","frequency":"weekly","weekday":5,"localTime":"20:00"}""")
            else respond("""{"botId":"abu","sessionId":"other","summary":"不属于本会话"}""")
        }) { followRedirects = false }.use {
            val api = ChatClient(it)
            assertEquals(ReminderDraft("扫地","weekly",null,5,"20:00"),
                api.reminderDraft("token","abu","home","saved","Asia/Shanghai"))
            assertEquals("invalid_response",assertFailsWith<ChatException> { api.summary("token","abu","home") }.code)
        }
    }

    @Test fun directedReceiptPinsRecipientAndSource() = runBlocking {
        HttpClient(MockEngine { r ->
            val body = Json.parseToJsonElement(r.body.toByteArray().decodeToString()).jsonObject
            assertEquals("route-b",body.string("targetDestinationId"))
            assertEquals("vision",body.string("targetModelId"))
            assertEquals("selected",body.string("sourceMessageId"))
            respond("""{"id":"r","botId":"abu","sessionId":"home","task":"检查","status":"running","result":"","error":"","steps":[{"fromBotId":"abu","toBotId":"reader","instruction":"检查"}],"targetBotId":"reader","sourceMessageId":"selected"}""",HttpStatusCode.Created)
        }) { followRedirects = false }.use {
            val run = ChatClient(it).startCollaboration("token","abu","home","r","检查",1,"reader","selected","vision","route-b")
            assertEquals("reader",run.targetBotId)
        }
    }
}
