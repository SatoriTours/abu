package local.abu.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class GroupsClientTest {
    @Test fun pickerAppendsEditableIdWithoutReplacingDraft() {
        assertEquals("请比较 @[author_one] @[author_two] ",
            appendGroupBotMention(requireNotNull(appendGroupBotMention("请比较", "author_one")), "author_two"))
        assertEquals("第一行\n@[author] ", appendGroupBotMention("第一行\n", "author"))
        assertNull(appendGroupBotMention("问".repeat(1200), "author"))
        assertFailsWith<IllegalArgumentException> { appendGroupBotMention("", "../other") }
    }

    @Test fun latestBeforeDeltaResetAndExactReceipt() = runBlocking {
        val headers = headersOf(HttpHeaders.ContentType, "application/json")
        val line = """{"seq":70,"kind":"human","author":"bob","text":"Visible","at":"2026-12-29T12:00:00Z"}"""
        HttpClient(MockEngine { req ->
            when (req.url.encodedPath) {
                "/api/groups" -> respond("""{"groups":[{"id":"room","title":"Room","owner":"bob","latest":$line,"unread":2}],"invitations":[]}""", headers = headers)
                "/api/groups/room/messages/send-id" -> respond("""{"id":"send-id","text":"Original"}""", headers = headers)
                "/api/groups/room/read" -> {
                    assertEquals("""{"seq":70,"generation":"new"}""", (req.body as OutgoingContent.ByteArrayContent).bytes().decodeToString())
                    respond("""{"ok":true}""", headers = headers)
                }
                else -> {
                    val query = req.url.parameters
                    val (cursor, rows, flags) = when (query["page"]) {
                        "latest" -> Triple(70, "[$line]", """"more":true,"generation":"" """)
                        "before" -> {
                            assertEquals("70", query["before"])
                            Triple(65, "[${line.replace("70", "65")}]", """"more":false,"generation":"" """)
                        }
                        "after" -> {
                            assertEquals("70", query["after"])
                            Triple(70, "[$line]", """"more":false,"generation":"new","reset":true""")
                        }
                        else -> error("missing page mode")
                    }
                    respond("""{"id":"room","title":"Room","owner":"bob","members":["bob"],"bots":[],"invitations":[],"messages":$rows,"cursor":$cursor,$flags}""", headers = headers)
                }
            }
        }) { followRedirects = false }.use { http ->
            val client = GroupsClient(http, "https://abu.example.test", false)
            val token = "token"
            assertEquals(2, client.directory(token).groups.single().unread)
            val latest = client.timeline(token, "room")
            assertEquals(70L, latest.cursor)
            assertTrue(latest.more)
            assertEquals(65L, client.timeline(token, "room", "", before = 70).cursor)
            val reset = client.timeline(token, "room", "", after = 70)
            assertTrue(reset.reset)
            assertEquals("Original", client.savedText(token, "room", "send-id"))
            client.acknowledge(token, "room", reset.cursor, requireNotNull(reset.generation))
        }
    }

    @Test fun pinnedQuestionAndRevisedReceiptKeepTheOriginalPayload() = runBlocking {
        val headers = headersOf(HttpHeaders.ContentType, "application/json")
        val fields = """"text":"Question","quote":11,"attachment":"notes","ask":"abu","destination":"ready" """
            .trim()
        HttpClient(MockEngine { request ->
            val body = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            assertEquals(HttpMethod.Post, request.method)
            when (request.url.encodedPath) {
                "/api/groups/room/messages" -> {
                    assertEquals("""{"id":"question",$fields}""", body)
                    respond("""{"ok":true}""", HttpStatusCode.Created, headers)
                }
                "/api/groups/room/messages/question" -> {
                    assertEquals("""{$fields}""", body)
                    respond("""{"id":"question","text":"Edited","revised":true,"matches":true}""", headers = headers)
                }
                else -> error("unexpected group route")
            }
        }) { followRedirects = false }.use { http ->
            val client = GroupsClient(http, "https://abu.example.test", false)
            client.send("token", "room", "question", "Question", 11, "notes", "abu", "ready")
            assertTrue(client.verifyReceipt("token", "room", "question", "Question", 11, "notes", "abu", "ready"))
        }
    }

    @Test fun usesDirectedJoinAndStableSendIdAndChecksCursor() = runBlocking {
        val headers = headersOf(HttpHeaders.ContentType, "application/json")
        var sends = 0
        HttpClient(MockEngine { request ->
            assertEquals("Bearer member-fixture", request.headers[HttpHeaders.Authorization])
            val path = request.url.encodedPath
            when (request.method to path) {
                HttpMethod.Get to "/api/groups" -> respond(
                    """{"groups":[],"invitations":[{"id":"room","title":"Discussion","owner":"alice","inviteId":"direct"}]}""",
                    headers = headers,
                )
                HttpMethod.Post to "/api/groups/room/join" -> {
                    assertEquals("""{"inviteId":"direct"}""", (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString())
                    respond("""{"ok":true}""", headers = headers)
                }
                HttpMethod.Post to "/api/groups/room/messages" -> {
                    assertEquals("""{"id":"same-id","text":"Hello"}""", (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString())
                    respond("""{"ok":true}""", if (++sends == 1) HttpStatusCode.Created else HttpStatusCode.OK, headers)
                }
                HttpMethod.Get to "/api/groups/room" -> {
                    val cursor = request.url.parameters["after"]
                    val (messages, next, more) = when (cursor) {
                        "0" -> Triple("""[{"seq":5,"kind":"decision","author":"Abu","text":"","state":"silent","at":"now"}]""", 5, true)
                        "5" -> Triple("""[{"seq":8,"kind":"bot","author":"Abu","text":"Yes","state":"replied","at":"now"},{"seq":9,"kind":"decision","author":"Abu","text":"","state":"failed","at":"now"},{"seq":10,"kind":"decision","author":"Abu","text":"","state":"silent","at":"now"}]""", 10, false)
                        else -> Triple("[]", 10, false)
                    }
                    respond("""{"id":"room","title":"Discussion","owner":"alice","members":["alice","bob"],"bots":[],"invitations":[],"messages":$messages,"cursor":$next,"more":$more}""", headers = headers)
                }
                HttpMethod.Delete to "/api/groups/room/members/bob" ->
                    respond("""{"error":"unauthorized"}""", HttpStatusCode.Unauthorized, headers)
                else -> error("unexpected group route")
            }
        }) { followRedirects = false }.use { http ->
            val client = GroupsClient(http, "https://abu.example.test", false)
            val token = "member-fixture"
            client.join(token, client.directory(token).invitations.single())
            repeat(2) { client.send(token, "room", "same-id", "Hello") }
            assertEquals(2, sends)
            val page = client.page(token, "room", 0)
            assertTrue(page.visibleMessages.isEmpty())
            assertTrue(page.more)
            val next = client.page(token, "room", page.cursor)
            assertEquals(listOf("replied", "failed"), next.visibleMessages.map { it.state })
            assertEquals(10L, next.cursor)
            assertTrue(client.page(token, "room", next.cursor).messages.isEmpty())
            assertFails { client.page(token, "room", 11) }
            assertFails { client.page(token, "../bots", 0) }
            assertEquals(401, assertFailsWith<GroupRequestException> { client.remove(token, "room", "members", "bob") }.status)
        }
    }
}
