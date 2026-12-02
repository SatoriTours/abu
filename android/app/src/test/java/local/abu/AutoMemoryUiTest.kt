package local.abu

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import local.abu.data.AutoMemoryState
import local.abu.data.BotMemory
import local.abu.data.ChatClient
import local.abu.data.ChatException
import local.abu.data.autoMemory
import local.abu.data.deleteMemory
import local.abu.data.listMemories
import local.abu.data.setAutoMemory
import local.abu.data.updateMemory
import local.abu.ui.model.ChatMemoryState
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AutoMemoryUiTest {

    @Test
    fun initialReadDisabledExplicitToggleConflictCapacityAndSourceDistinction() = runBlocking {
        val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
        var enabled = false
        var revision = 0L
        var atCapacity = true
        var forceConflictOnce = false
        var putCalls = 0
        val memories = mutableListOf(
            BotMemory("m-auto-1", "writer", "回复尽量简洁并使用 24 小时制", shared = false, revision = 1, source = "automatic"),
            BotMemory("m-manual-1", "writer", "喜欢用要点列表", shared = false, revision = 1, source = "manual"),
        )

        HttpClient(MockEngine { req ->
            val path = req.url.encodedPath
            when {
                req.method == HttpMethod.Get && path == "/api/chat/memory-settings" -> {
                    assertEquals("writer", req.url.parameters["botId"])
                    respond(
                        """{"botId":"writer","enabled":$enabled,"revision":$revision,"atCapacity":$atCapacity}""",
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                }
                req.method == HttpMethod.Put && path == "/api/chat/memory-settings" -> {
                    putCalls++
                    val body = Json.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject
                    val reqEnabled = body.getValue("enabled").jsonPrimitive.boolean
                    val reqRev = body.getValue("revision").jsonPrimitive.long
                    if (forceConflictOnce || reqRev != revision) {
                        forceConflictOnce = false
                        // Server already moved ahead on another device/session.
                        enabled = true
                        revision = 3L
                        respond("""{"error":"revision_conflict"}""", HttpStatusCode.Conflict, jsonHeaders)
                    } else {
                        if (reqEnabled != enabled) revision++
                        enabled = reqEnabled
                        respond(
                            """{"botId":"writer","enabled":$enabled,"revision":$revision,"atCapacity":$atCapacity}""",
                            HttpStatusCode.OK,
                            jsonHeaders,
                        )
                    }
                }
                req.method == HttpMethod.Get && path == "/api/chat/memories" -> {
                    val rows = memories.joinToString(",") { m ->
                        """{"id":"${m.id}","botId":"${m.botId}","text":"${m.text}","shared":${m.shared},"revision":${m.revision},"source":"${m.source}"}"""
                    }
                    respond("""{"memories":[$rows]}""", HttpStatusCode.OK, jsonHeaders)
                }
                req.method == HttpMethod.Put && path.startsWith("/api/chat/memories/") -> {
                    val id = path.substringAfterLast('/')
                    val body = Json.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject
                    val idx = memories.indexOfFirst { it.id == id }
                    val existing = memories[idx]
                    val updated = existing.copy(
                        text = body.getValue("text").jsonPrimitive.content,
                        shared = body.getValue("shared").jsonPrimitive.boolean,
                        revision = existing.revision + 1,
                    )
                    memories[idx] = updated
                    respond(
                        """{"id":"${updated.id}","botId":"${updated.botId}","text":"${updated.text}","shared":${updated.shared},"revision":${updated.revision},"source":"${updated.source}"}""",
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                }
                req.method == HttpMethod.Delete && path.startsWith("/api/chat/memories/") -> {
                    val id = path.substringAfterLast('/')
                    memories.removeAll { it.id == id }
                    atCapacity = false
                    respond("""{"deleted":true,"id":"$id"}""", HttpStatusCode.OK, jsonHeaders)
                }
                else -> error("unexpected ${req.method} $path")
            }
        }) { followRedirects = false }.use { http ->
            val client = ChatClient(http) { "https://family.example.test" }
            val token = "tok_alice_0123456789abcdef"
            val state = ChatMemoryState(botId = "writer")

            // 1) Initial load reads disabled state + capacity + automatic/manual sources with ZERO PUTs!
            assertTrue(state.refresh { client.listMemories(token, "writer") })
            assertTrue(state.refreshAutoMemory { client.autoMemory(token, "writer") })
            assertEquals(0, putCalls)
            assertEquals(AutoMemoryState("writer", enabled = false, revision = 0, atCapacity = true), state.autoMemory)
            assertTrue(state.autoMemoryLoaded)
            assertEquals("automatic", state.memories.first { it.id == "m-auto-1" }.source)
            assertEquals("manual", state.memories.first { it.id == "m-manual-1" }.source)
            assertFalse(state.memories.first { it.id == "m-auto-1" }.shared) // Automatic memories default private!

            // 2) Explicit user confirmation enables auto-memory (rev 0 -> 1).
            assertTrue(
                state.setAutoMemory(
                    enabled = true,
                    put = { next, rev -> client.setAutoMemory(token, "writer", next, rev) },
                    load = { client.autoMemory(token, "writer") },
                ),
            )
            assertEquals(1, putCalls)
            assertEquals(AutoMemoryState("writer", enabled = true, revision = 1, atCapacity = true), state.autoMemory)
            assertNotNull(state.autoMemoryNotice)

            // 3) Explicit disable (rev 1 -> 2), honest notice mentions in-flight requests not cancelled & existing records kept.
            assertTrue(
                state.setAutoMemory(
                    enabled = false,
                    put = { next, rev -> client.setAutoMemory(token, "writer", next, rev) },
                    load = { client.autoMemory(token, "writer") },
                ),
            )
            assertEquals(2, putCalls)
            assertEquals(AutoMemoryState("writer", enabled = false, revision = 2, atCapacity = true), state.autoMemory)
            assertContains(state.autoMemoryNotice.orEmpty(), "不会撤回")

            // 4) revision_conflict on toggle -> does NOT overwrite or auto-replay; re-reads latest server state (rev 3, enabled=true)!
            forceConflictOnce = true
            assertFalse(
                state.setAutoMemory(
                    enabled = true,
                    put = { next, rev -> client.setAutoMemory(token, "writer", next, rev) },
                    load = { client.autoMemory(token, "writer") },
                ),
            )
            assertEquals(3, putCalls) // Zero auto-replay!
            assertEquals(AutoMemoryState("writer", enabled = true, revision = 3, atCapacity = true), state.autoMemory)
            assertContains(state.autoMemoryError.orEmpty(), "已重新读取")

            // 5) Manual edit & explicit share on automatic memory preserves source="automatic" without fabricating it!
            val autoMem = state.memories.first { it.id == "m-auto-1" }
            state.startEdit(autoMem)
            state.updateEditDraft("回复简洁并默认 24 小时制")
            assertTrue(
                state.saveEdit(
                    put = { client.updateMemory(token, it) },
                    load = { client.listMemories(token, "writer") },
                ),
            )
            val editedAuto = state.memories.first { it.id == "m-auto-1" }
            assertEquals("automatic", editedAuto.source)
            assertFalse(editedAuto.shared)

            assertTrue(
                state.toggleShared(
                    memory = editedAuto,
                    shared = true,
                    put = { client.updateMemory(token, it) },
                    load = { client.listMemories(token, "writer") },
                ),
            )
            val sharedAuto = state.memories.first { it.id == "m-auto-1" }
            assertEquals("automatic", sharedAuto.source)
            assertTrue(sharedAuto.shared)

            // 6) Deleting a memory and refreshing auto-memory clears atCapacity cleanly!
            assertTrue(
                state.delete(
                    memory = sharedAuto,
                    remove = { client.deleteMemory(token, it) },
                    load = { client.listMemories(token, "writer") },
                ),
            )
            assertTrue(state.refreshAutoMemory { client.autoMemory(token, "writer") })
            assertEquals(false, state.autoMemory?.atCapacity)
        }
    }

    @Test
    fun staleIdentityOrBotSwitchRejectsLateAutoMemoryResponsesAndHandles401() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val state = ChatMemoryState(botId = "writer")
        var unauthorizedCount = 0

        // Start in-flight auto-memory read, then invalidate (simulating bot/account/session switch) before it finishes!
        val inflight = async {
            state.refreshAutoMemory {
                gate.await()
                AutoMemoryState("writer", enabled = true, revision = 1, atCapacity = false)
            }
        }
        yield()
        assertTrue(state.autoMemoryBusy)
        state.invalidate()
        gate.complete(Unit)
        assertFalse(inflight.await())

        // Late response MUST NOT pollute state!
        assertNull(state.autoMemory)
        assertFalse(state.autoMemoryLoaded)
        assertFalse(state.autoMemoryBusy)

        // Mismatched botId response MUST be rejected!
        assertFalse(
            state.refreshAutoMemory {
                AutoMemoryState("other-bot", enabled = true, revision = 1, atCapacity = false)
            },
        )
        assertNull(state.autoMemory)

        // 401 unauthorized triggers onUnauthorized cleanly!
        assertFalse(
            state.refreshAutoMemory(onUnauthorized = { unauthorizedCount++ }) {
                throw ChatException("unauthorized", statusCode = 401)
            },
        )
        assertEquals(1, unauthorizedCount)
        assertContains(state.autoMemoryError.orEmpty(), "登录")
    }

    @Test
    fun conflictFollowedByReadback503InvalidatesStaleRevisionBlocksWritesAndRecoversOnManualRefresh() = runBlocking {
        val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
        var serverEnabled = false
        var serverRevision = 0L
        var failNextGetWith: HttpStatusCode? = null
        var putCalls = 0

        HttpClient(MockEngine { req ->
            when {
                req.method == HttpMethod.Get && req.url.encodedPath == "/api/chat/memory-settings" -> {
                    val fail = failNextGetWith
                    if (fail != null) {
                        failNextGetWith = null
                        val code = if (fail == HttpStatusCode.Unauthorized) "unauthorized" else "storage_unavailable"
                        respond("""{"error":"$code"}""", fail, jsonHeaders)
                    } else {
                        respond(
                            """{"botId":"writer","enabled":$serverEnabled,"revision":$serverRevision,"atCapacity":false}""",
                            HttpStatusCode.OK,
                            jsonHeaders,
                        )
                    }
                }
                req.method == HttpMethod.Put && req.url.encodedPath == "/api/chat/memory-settings" -> {
                    putCalls++
                    val body = Json.parseToJsonElement(req.body.toByteArray().decodeToString()).jsonObject
                    val reqEnabled = body.getValue("enabled").jsonPrimitive.boolean
                    val reqRev = body.getValue("revision").jsonPrimitive.long
                    if (reqRev != serverRevision) {
                        respond("""{"error":"revision_conflict"}""", HttpStatusCode.Conflict, jsonHeaders)
                    } else {
                        if (reqEnabled != serverEnabled) serverRevision++
                        serverEnabled = reqEnabled
                        respond(
                            """{"botId":"writer","enabled":$serverEnabled,"revision":$serverRevision,"atCapacity":false}""",
                            HttpStatusCode.OK,
                            jsonHeaders,
                        )
                    }
                }
                else -> error("unexpected ${req.method} ${req.url.encodedPath}")
            }
        }) { followRedirects = false }.use { http ->
            val client = ChatClient(http) { "https://family.example.test" }
            val token = "tok_alice_0123456789abcdef"
            val state = ChatMemoryState(botId = "writer")

            // Initial read gets rev 0, disabled.
            assertTrue(state.refreshAutoMemory { client.autoMemory(token, "writer") })
            assertEquals(0L, state.autoMemory?.revision)
            assertTrue(state.autoMemoryLoaded)

            // Peer updates server to rev 1 (enabled=true); next GET after 409 will fail with 503!
            serverEnabled = true
            serverRevision = 1L
            failNextGetWith = HttpStatusCode.ServiceUnavailable

            assertFalse(
                state.setAutoMemory(
                    enabled = true,
                    put = { next, rev -> client.setAutoMemory(token, "writer", next, rev) },
                    load = { client.autoMemory(token, "writer") },
                ),
            )
            assertEquals(1, putCalls)
            // MUST invalidate stale rev 0, MUST NOT claim "已重新读取最新状态"!
            assertFalse(state.autoMemoryLoaded)
            assertFalse(state.autoMemoryError.orEmpty().contains("已重新读取"))
            assertContains(state.autoMemoryError.orEmpty(), "未能读取")

            // Attempting to write again while unverified MUST be blocked with ZERO extra PUTs!
            assertFalse(
                state.setAutoMemory(
                    enabled = true,
                    put = { next, rev -> client.setAutoMemory(token, "writer", next, rev) },
                    load = { client.autoMemory(token, "writer") },
                ),
            )
            assertEquals(1, putCalls)

            // Explicit manual refresh recovers latest rev 1 (enabled=true) and restores loaded=true!
            assertTrue(state.refreshAutoMemory { client.autoMemory(token, "writer") })
            assertTrue(state.autoMemoryLoaded)
            assertEquals(AutoMemoryState("writer", enabled = true, revision = 1, atCapacity = false), state.autoMemory)
            assertNull(state.autoMemoryError)

            // Now user can explicitly disable against verified rev 1 -> succeeds (rev 2)!
            assertTrue(
                state.setAutoMemory(
                    enabled = false,
                    put = { next, rev -> client.setAutoMemory(token, "writer", next, rev) },
                    load = { client.autoMemory(token, "writer") },
                ),
            )
            assertEquals(2, putCalls)
            assertEquals(AutoMemoryState("writer", enabled = false, revision = 2, atCapacity = false), state.autoMemory)

            // 409 followed by GET 401 triggers onUnauthorized and clears state!
            var unauthorizedCount = 0
            serverEnabled = true
            serverRevision = 3L
            failNextGetWith = HttpStatusCode.Unauthorized
            assertFalse(
                state.setAutoMemory(
                    enabled = true,
                    onUnauthorized = { unauthorizedCount++ },
                    put = { next, rev -> client.setAutoMemory(token, "writer", next, rev) },
                    load = { client.autoMemory(token, "writer") },
                ),
            )
            assertEquals(1, unauthorizedCount)
            assertFalse(state.autoMemoryLoaded)
            assertNull(state.autoMemory)
        }
    }
}
