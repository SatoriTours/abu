package local.abu.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

class TaskScheduleClientTest {
    private val input = TaskPlanInput("p1", "abu", "提醒", "reminder", "weekly", "Asia/Shanghai", weekday = 1, localTime = "09:00")
    private val plan = """{"id":"p1","botId":"abu","content":"提醒","kind":"reminder","frequency":"weekly","timeZone":"Asia/Shanghai","weekday":1,"localTime":"09:00","status":"active","nextAt":"2027-03-01T01:00:00Z"}"""

    @Test fun planBindsToConversationOnlyWhenProvided() = runBlocking {
        var posted: kotlinx.serialization.json.JsonObject? = null
        val bound = """{"id":"p1","botId":"abu","content":"提醒","kind":"ai_task","frequency":"weekly","timeZone":"Asia/Shanghai","weekday":1,"localTime":"09:00","sessionId":"default","status":"active","nextAt":"2027-03-01T01:00:00Z"}"""
        HttpClient(MockEngine { r ->
            posted = Json.parseToJsonElement(r.body.toByteArray().decodeToString()).jsonObject
            respond("""{"plan":$bound}""", HttpStatusCode.Created)
        }) { followRedirects = false }.use { http ->
            val client = TaskScheduleClient(http, { "https://home.example.com" })
            val aiInput = input.copy(kind = "ai_task", sessionId = "default")
            val created = client.create("tok", aiInput)
            assertEquals("default", created.input.sessionId)
            assertEquals("default", posted!!["sessionId"]!!.jsonPrimitive.content)
        }
        HttpClient(MockEngine { r ->
            posted = Json.parseToJsonElement(r.body.toByteArray().decodeToString()).jsonObject
            respond("""{"plan":$plan}""", HttpStatusCode.Created)
        }) { followRedirects = false }.use { http ->
            TaskScheduleClient(http, { "https://home.example.com" }).create("tok", input)
            assertFalse("sessionId" in posted!!)
        }
    }

    @Test fun planRequestsPreserveRoleAndOnlyExplicitActionsWrite() = runBlocking {
        val calls = mutableListOf<HttpMethod>()
        HttpClient(MockEngine { r ->
            assertEquals("Bearer tok", r.headers[HttpHeaders.Authorization])
            calls += r.method
            when (r.method) {
                HttpMethod.Get -> {
                    assertEquals("abu", r.url.parameters["botId"])
                    assertEquals("/api/task-plans", r.url.encodedPath)
                    respond("""{"plans":[$plan]}""")
                }
                HttpMethod.Post -> {
                    val body = Json.parseToJsonElement(r.body.toByteArray().decodeToString()).jsonObject
                    assertEquals("reminder", body["kind"]!!.jsonPrimitive.content)
                    assertEquals("09:00", body["localTime"]!!.jsonPrimitive.content)
                    respond("""{"plan":$plan}""", HttpStatusCode.Created)
                }
                HttpMethod.Delete -> {
                    assertEquals("/api/task-plans/p1", r.url.encodedPath)
                    assertEquals("abu", r.url.parameters["botId"])
                    respond("", HttpStatusCode.NoContent)
                }
                else -> error("unexpected request")
            }
        }) { followRedirects = false }.use { http ->
            val api = TaskScheduleClient(http)
            assertEquals(input, api.create("tok", input).input)
            assertEquals(input, api.list("tok", "abu").single().input)
            api.delete("tok","abu","p1")
            assertEquals(listOf(HttpMethod.Post,HttpMethod.Get,HttpMethod.Delete),calls)
        }
    }

    @Test fun malformedOrCrossRoleRepliesAreNotActedOn() = runBlocking {
        HttpClient(MockEngine { respond("""{"plans":[${plan.replace("\"abu\"","\"other\"")}]}""") }) { followRedirects = false }.use {
            assertEquals("invalid_response", assertFailsWith<TaskException> { TaskScheduleClient(it).list("tok","abu") }.code)
        }
        val event = """{"cursor":"7","id":"t1","botId":"abu","kind":"task","status":"completed","at":"2027-03-01T00:00:00Z","taskId":"old"}"""
        HttpClient(MockEngine { r ->
            assertEquals(HttpMethod.Get,r.method)
            assertEquals("/api/task-events",r.url.encodedPath)
            respond("""{"events":[$event],"nextCursor":"7","hasMore":false}""")
        }) { followRedirects = false }.use {
            val api = TaskScheduleClient(it)
            assertEquals("old",api.events("tok","1").events.single().taskId)
            assertEquals("invalid_response",assertFailsWith<TaskException> { api.events("tok","8") }.code)
        }
    }
    @Test fun stoppingAQueuedOneShotIsFinishedNotResumable() = runBlocking {
        val stopped = """{"id":"p1","botId":"abu","content":"文本","kind":"ai_task","frequency":"once","runAt":"2027-03-01T01:00:00Z","timeZone":"UTC","status":"finished","lastAt":"2027-03-01T01:00:00Z","lastStatus":"cancelled","lastTaskId":"original"}"""
        HttpClient(MockEngine { respond("""{"plan":$stopped}""") }) { followRedirects = false }.use {
            val result = TaskScheduleClient(it).setPaused("tok","abu","p1",true)
            assertEquals("finished",result.status)
            assertEquals("cancelled",result.lastStatus)
            assertEquals("original",result.lastTaskId)
        }
    }
}
