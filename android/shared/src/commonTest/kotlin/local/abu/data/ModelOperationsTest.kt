package local.abu.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

class ModelOperationsTest {
    @Test fun fallbackPreviewsWithoutReplyAndConfirmsWithTheSameRun() = runBlocking {
        var previews = 0
        var replies = 0
        val proof = "a".repeat(64)
        HttpClient(MockEngine { request ->
            val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            val selected = body.getValue("fallback").jsonObject
            assertEquals("writer", body.string("botId"))
            assertEquals("work", body.string("sessionId"))
            assertEquals("failed", body.string("messageId"))
            assertEquals("once", body.string("runId"))
            assertEquals("current", body.string("routingRevision"))
            when (request.url.encodedPath) {
                "/api/chat/replies/fallback" -> {
                    previews++
                    assertFalse("confirm" in selected)
                    if (selected.isEmpty()) {
                        respond("""{"original":"primary","models":[{"id":"spare","name":"Spare","vision":true,"destinationId":"route"}]}""")
                    } else {
                        assertEquals("spare", selected.string("modelId"))
                        assertEquals("route", selected.string("destinationId"))
                        respond("""{"original":"primary","question":"question","model":"actual-target","vision":true,"scope":"question_only","confirm":"$proof"}""")
                    }
                }
                "/api/chat/replies/stream" -> {
                    replies++
                    assertEquals(proof, selected.string("confirm"))
                    assertTrue(body.getValue("retry").jsonPrimitive.boolean)
                    assertFalse("question" in body || "autoLookup" in body)
                    respond(
                        "event: done\ndata: " +
                            """{"id":"failed","botId":"writer","sessionId":"work","runId":"once","createdAt":"stamp","content":"question","reply":"answer","replyStatus":"completed","fallbackFrom":"primary","replyModel":"backup-actual"}""" +
                            "\n\n", headers = headersOf(HttpHeaders.ContentType, ContentType.Text.EventStream.toString()),
                    )
                }
                else -> error("unexpected fallback destination")
            }
        }).use { http ->
            val client = ChatClient(http)
            val failed = ChatMessage("failed", "question", "stamp", replyStatus = "failed",
                botId = "writer", sessionId = "work", routingRevision = "old", fallbackAllowed = true)
            val options = client.fallbackChoices("fixture-token", failed, "once", "current")
            assertEquals(0, replies)
            val preview = client.previewFallback("fixture-token", failed, "once", "current", options.options.single())
            assertEquals(2, previews)
            assertEquals(0, replies)
            assertEquals("actual-target", preview.model)
            val reply = client.replyStream("fixture-token", failed.id, true, failed.botId, preview.runId,
                sessionId = failed.sessionId, routingRevision = preview.routingRevision, fallback = preview) {}
            assertEquals("primary", reply.fallbackFrom)
            assertEquals("backup-actual", reply.replyModel)
            assertEquals(1, replies)
        }
    }

    @Test fun comparisonUsesExactScopeAndOwnQuestion() = runBlocking {
        HttpClient(MockEngine { request ->
            assertEquals("/api/chat/model-comparison", request.url.encodedPath)
            assertEquals(HttpMethod.Post, request.method)
            val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            assertEquals(setOf("botId", "sessionId", "id", "question", "confirm", "targets"), body.keys)
            assertEquals("work", body.string("sessionId"))
            assertEquals("fixture", body.string("question"))
            assertTrue(body.getValue("confirm").jsonPrimitive.boolean)
            assertEquals(listOf("first-route", "second-route"), body.getValue("targets").jsonArray.map {
                it.jsonObject.string("destinationId")
            })
            respond("""{"state":"completed","results":[{"model":"first","state":"completed","text":"fixture"}]}""")
        }).use { http ->
            val result = ChatClient(http).compareModels("fixture-token", "abu", "work", "request", "fixture",
                listOf(RoleModel("", "first", false, "first-route"), RoleModel("second", "second", false, "second-route")))
            assertEquals("completed", result.string("state"))
        }
    }

    @Test fun probeUsesAdminEndpointAndExplicitConfirmation() = runBlocking {
        HttpClient(MockEngine { request ->
            assertEquals("/api/admin/model-config/probe", request.url.encodedPath)
            assertEquals(HttpMethod.Post, request.method)
            val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            assertEquals("https://fixture.example/v1", body.string("baseUrl"))
            assertEquals("discover", body.string("operation"))
            assertTrue(body.getValue("confirm").jsonPrimitive.boolean)
            respond("""{"ok":true,"models":["fixture-model"]}""")
        }) { followRedirects = false }.use { http ->
            assertEquals(listOf("fixture-model"), ModelConfigClient(http, "https://abu.example.com")
                .probe("fixture-token-0123456789", "rev", "", "https://fixture.example/v1", "", "", "discover"))
        }
    }
}
