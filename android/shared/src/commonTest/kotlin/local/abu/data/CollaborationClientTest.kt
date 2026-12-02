package local.abu.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import io.ktor.http.content.TextContent
import kotlinx.serialization.json.*
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class CollaborationClientTest {
    @Test fun explicitOlderPagePreservesScopeAndUsesFirstId() = runBlocking {
        var requests = 0
        HttpClient(MockEngine { req ->
            assertEquals(HttpMethod.Get,req.method)
            assertEquals("abu",req.url.parameters["botId"])
            assertEquals("work",req.url.parameters["sessionId"])
            val ids = if (requests++ == 0) {
                assertNull(req.url.parameters["before"]); 1..32
            } else {
                assertEquals("r1",req.url.parameters["before"]); 0..0
            }
            val runs = ids.joinToString(",") { """{"id":"r$it","botId":"abu","sessionId":"work","task":"q","status":"cancelled","result":"","error":"","steps":[]}""" }
            respond("""{"botId":"abu","sessionId":"work","revision":1,"enabled":true,"runs":[$runs]}""")
        }).use { http ->
            val c = ChatClient(http)
            val latest = c.collaboration("t","abu","work")
            assertEquals(1,requests)
            assertEquals("r1",latest.nextBefore)
            val older = c.collaboration("t","abu","work",latest.nextBefore)
            assertEquals("r0",older.runs.single().id)
            assertNull(older.nextBefore)
        }
    }

    @Test fun recoveryReadsWithoutPostingAndRejectsWrongScope() = runBlocking<Unit> {
        HttpClient(MockEngine { req ->
            assertEquals(HttpMethod.Get, req.method)
            assertEquals("/api/chat/collaboration", req.url.encodedPath)
            assertEquals("local", req.url.parameters["sessionId"])
            assertEquals("Bearer session", req.headers[HttpHeaders.Authorization])
            respond("""{"botId":"abu","sessionId":"other","revision":1,"enabled":true,"runs":[]}""")
        }).use {
            val error = assertFailsWith<ChatException> { ChatClient(it).collaboration("session", "abu", "local") }
            assertEquals("invalid_response", error.code)
        }
    }

    @Test fun memoryCrudUsesPrivateDefaultsAndRevisionReceipts() = runBlocking {
        val initial = """{"id":"memo","botId":"writer","text":"天气","shared":false,"revision":1}"""
        val edited = """{"id":"memo","botId":"writer","text":"一周天气","shared":true,"revision":2}"""
        var n = 0
        HttpClient(MockEngine { req ->
            assertEquals("Bearer account", req.headers[HttpHeaders.Authorization])
            val body = (req.body as? TextContent)?.let { Json.parseToJsonElement(it.text).jsonObject }
            when (n++) {
                0 -> {
                    assertEquals(HttpMethod.Post,req.method)
                    assertEquals("/api/chat/memories",req.url.encodedPath)
                    assertEquals(setOf("id","botId","text"),body!!.keys)
                    assertEquals("writer",body.string("botId"))
                    assertEquals("memo",body.string("id"))
                    respond(initial,HttpStatusCode.Created)
                }
                1 -> {
                    assertEquals(HttpMethod.Get,req.method)
                    assertEquals("writer",req.url.parameters["botId"])
                    respond("""{"memories":[$initial]}""")
                }
                2 -> {
                    assertEquals(HttpMethod.Put,req.method)
                    assertEquals("/api/chat/memories/memo",req.url.encodedPath)
                    assertEquals(1,body!!.getValue("revision").jsonPrimitive.int)
                    assertTrue(body.getValue("shared").jsonPrimitive.boolean)
                    respond(edited)
                }
                3 -> {
                    assertEquals(HttpMethod.Put,req.method)
                    respond("""{"error":"revision_conflict"}""",HttpStatusCode.Conflict)
                }
                4 -> {
                    assertEquals(HttpMethod.Post,req.method) // same original create after a lost ack
                    assertEquals("天气",body!!.string("text"))
                    respond(edited)
                }
                else -> {
                    assertEquals(HttpMethod.Delete,req.method)
                    assertEquals(2,body!!.getValue("revision").jsonPrimitive.int)
                    assertEquals("writer",body.string("botId"))
                    respond("""{"id":"memo","deleted":true}""")
                }
            }
        }).use { http ->
            val c = ChatClient(http)
            val m = c.createMemory("account","writer","memo","天气")
            assertFalse(m.shared)
            assertEquals(listOf(m),c.listMemories("account","writer"))
            val changed = c.updateMemory("account",m.copy(shared=true,text="一周天气"))
            val conflict = assertFailsWith<ChatException> { c.updateMemory("account",m) }
            assertEquals("revision_conflict",conflict.code)
            assertEquals(409,conflict.statusCode)
            assertEquals(changed,c.createMemory("account","writer","memo","天气"))
            c.deleteMemory("account",changed)
            assertEquals(6,n)
        }
    }

    @Test fun grantSubmitRecoveryAndCancelKeepSessionAndCallerId() = runBlocking {
        val run = """{"id":"x","botId":"writer","sessionId":"work","status":"running","task":"plan","result":"","error":"","steps":[{"fromBotId":"writer","toBotId":"abu","instruction":"check"}]}"""
        val page = """{"botId":"writer","sessionId":"work","enabled":true,"revision":1,"runs":[$run]}"""
        var n = 0
        HttpClient(MockEngine { req ->
            val body = (req.body as? TextContent)?.let { Json.parseToJsonElement(it.text).jsonObject }
            assertEquals("Bearer user",req.headers[HttpHeaders.Authorization])
            if(body!=null) {
                assertEquals("writer",body.string("botId"))
                assertEquals("work",body.string("sessionId"))
            }
            when(n++) {
                0 -> {
                    assertEquals(HttpMethod.Put,req.method)
                    assertEquals("/api/chat/collaboration",req.url.encodedPath)
                    assertEquals(true,body!!.getValue("enabled").jsonPrimitive.boolean)
                    assertEquals(0,body.getValue("revision").jsonPrimitive.int)
                    respond(page.replace(run,""))
                }
                1,2 -> {
                    assertEquals(HttpMethod.Post,req.method)
                    assertEquals("/api/chat/collaboration/runs",req.url.encodedPath)
                    assertEquals("x",body!!.string("id"))
                    assertEquals("plan",body.string("task"))
                    assertEquals(1,body.getValue("revision").jsonPrimitive.int)
                    respond(run, if (n==2) HttpStatusCode.Created else HttpStatusCode.OK)
                }
                3 -> {
                    assertEquals(HttpMethod.Get,req.method)
                    assertEquals("writer",req.url.parameters["botId"])
                    assertEquals("work",req.url.parameters["sessionId"])
                    respond(page)
                }
                else -> {
                    assertEquals(HttpMethod.Post,req.method)
                    assertEquals("/api/chat/collaboration/runs/x/cancel",req.url.encodedPath)
                    respond(run.replace("running","cancelled"))
                }
            }
        }).use { http ->
            val c = ChatClient(http)
            val grant = c.setCollaboration("user","writer","work",true,0)
            assertTrue(grant.enabled)
            val receipt = c.startCollaboration("user","writer","work","x","plan",grant.revision)
            assertEquals(listOf(CollaborationStep("writer","abu","check")),receipt.steps)
            assertEquals(receipt,c.startCollaboration("user","writer","work","x","plan",grant.revision))
            assertEquals(listOf(receipt),c.collaboration("user","writer","work").runs)
            assertEquals("cancelled",c.cancelCollaboration("user","writer","work","x").status)
            assertEquals(5,n)
        }
    }

    @Test fun refusesUnsafeIdsAndCrossOwnerOrDuplicateGrants() = runBlocking<Unit> {
        var sent = 0
        HttpClient(MockEngine {
            when(sent++) {
                0 -> respond("""{"memories":[{"id":"id","botId":"other","text":"secret","shared":false,"revision":1}]}""")
                else -> respond("""{"botId":"abu","sessionId":"work","enabled":true,"enabled":false,"revision":1,"runs":[]}""")
            }
        }).use { http ->
            val c = ChatClient(http)
            assertFails { c.cancelCollaboration("t","abu","work","../unsafe") }
            assertEquals(0,sent)
            assertEquals("invalid_response",assertFailsWith<ChatException> { c.listMemories("t","abu") }.code)
            assertEquals("invalid_response",assertFailsWith<ChatException> { c.collaboration("t","abu","work") }.code)
            assertEquals(2,sent)
        }
    }
}

class AutoMemoryClientTest {
    @Test fun automaticOptInUsesScopedRevisionAndReportsCapacity() = runBlocking {
        var calls = 0
        HttpClient(MockEngine { req ->
            assertEquals("/api/chat/memory-settings", req.url.encodedPath)
            assertEquals("Bearer account", req.headers[HttpHeaders.Authorization])
            if (calls++ == 0) {
                assertEquals(HttpMethod.Get, req.method)
                assertEquals(setOf("botId"), req.url.parameters.names())
                assertEquals("writer", req.url.parameters["botId"])
                respond("""{"botId":"writer","enabled":false,"revision":0,"atCapacity":true}""")
            } else {
                assertEquals(HttpMethod.Put, req.method)
                assertTrue(req.url.parameters.isEmpty())
                val sent = Json.parseToJsonElement((req.body as TextContent).text).jsonObject
                assertEquals(setOf("botId","enabled","revision"), sent.keys)
                assertEquals("writer", sent.string("botId"))
                assertTrue(sent.getValue("enabled").jsonPrimitive.boolean)
                assertEquals(0L, sent.getValue("revision").jsonPrimitive.long)
                respond("""{"botId":"writer","enabled":true,"revision":1,"atCapacity":true}""")
            }
        }).use { http ->
            val client = ChatClient(http)
            assertEquals(AutoMemoryState("writer", false, 0, true), client.autoMemory("account", "writer"))
            assertEquals(AutoMemoryState("writer", true, 1, true), client.setAutoMemory("account", "writer", true, 0))
        }
        assertEquals(2, calls)
    }

    @Test fun memorySourceIsStrictAndOldManualRowsRemainReadable() = runBlocking {
        var calls = 0
        HttpClient(MockEngine {
            val source = when (calls++) {
                0 -> ""
                1 -> ",\"source\":\"automatic\""
                else -> ",\"source\":\"external\""
            }
            respond("""{"memories":[{"id":"memo","botId":"writer","text":"天气","shared":false,"revision":1$source}]}""")
        }).use { http ->
            val client = ChatClient(http)
            assertEquals("manual", client.listMemories("account", "writer").single().source)
            assertEquals("automatic", client.listMemories("account", "writer").single().source)
            assertEquals("invalid_response", assertFailsWith<ChatException> { client.listMemories("account", "writer") }.code)
        }
    }

    @Test fun rejectsWrongRoleAndUnconfirmedToggleRevision() = runBlocking {
        var calls = 0
        HttpClient(MockEngine {
            if (calls++ == 0) respond("""{"botId":"other","enabled":false,"revision":0,"atCapacity":false}""")
            else respond("""{"botId":"writer","enabled":true,"revision":3,"atCapacity":false}""")
        }).use { http ->
            val client = ChatClient(http)
            assertEquals("invalid_response", assertFailsWith<ChatException> { client.autoMemory("account", "writer") }.code)
            assertEquals("invalid_response", assertFailsWith<ChatException> { client.setAutoMemory("account", "writer", true, 0) }.code)
        }
    }
}
