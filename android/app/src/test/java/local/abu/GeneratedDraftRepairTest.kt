package local.abu

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import io.ktor.http.content.TextContent
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import local.abu.data.*
import local.abu.ui.model.*
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class GeneratedDraftRepairTest {
    private val source = "failed"
    private val repairPath = "/api/app-drafts/$source/repair"
    private val token = "fixture-token"
    private fun job(id: String, status: String = "failed", bot: String = "leaf", app: String = "gen-notes") =
        """{"id":"$id","kind":"draft","botId":"$bot","appId":"$app","name":"记录","status":"$status","request":"生成记录","baseVersion":0${if (status == "failed") ""","error":"invalid_generated_output"""" else ""}}"""
    private val reason = """{"code":"invalid_generated_output_save","hint":"server fixture text must not surface"}"""

    @Test fun explicitConfirmationAndColdRetryReuseOneRepairIdWithoutLeakingHint() = runBlocking {
        val root = createTempDirectory("abu-repair-test").toFile()
        try {
            val submitted = mutableListOf<String>()
            var reasonReads = 0
            var loseReceipt = true
            HttpClient(MockEngine { request ->
                assertEquals("Bearer $token", request.headers[HttpHeaders.Authorization])
                when (request.method to request.url.encodedPath) {
                    HttpMethod.Get to "/api/app-drafts/$source" -> respond(job(source))
                    HttpMethod.Get to repairPath -> {
                        reasonReads++
                        respond(reason)
                    }
                    HttpMethod.Post to repairPath -> {
                        val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                        assertEquals(setOf("id"), body.keys)
                        val id = body.getValue("id").jsonPrimitive.content
                        submitted += id
                        if (loseReceipt) respond("""{"error":"storage_unavailable"}""", HttpStatusCode.ServiceUnavailable)
                        else respond(job(id, "queued"))
                    }
                    else -> fail("Unexpected request")
                }
            }) { followRedirects = false }.use { http ->
                val client = GeneratedAppsClient(http) { "https://fixture.invalid" }
                val entries = GeneratedOfflineEntries(root.resolve("entries"))
                fun state() = GeneratedUiState(client, token, root, entries)
                val first = state()
                first.seeJob(source)
                assertEquals(0, reasonReads)
                first.inspectRepair(source)
                val declined = assertNotNull(first.repairReview)
                assertEquals(DraftRepairReason.SAVE_BUTTON, declined.reason)
                val display = describeRepairReason(declined.reason)
                assertContains(display, "保存按钮")
                assertFalse(display.contains("server fixture"))
                first.dismissRepair(declined)
                first.confirmRepair(declined)
                assertTrue(submitted.isEmpty())
                first.inspectRepair(source)
                first.confirmRepair(assertNotNull(first.repairReview))
                val id = submitted.single()
                assertEquals(id, first.repairReview?.retryId)
                assertContains(assertNotNull(first.notice), "尚未确认")
                first.retire()

                val reopened = state()
                reopened.seeJob(source)
                reopened.inspectRepair(source)
                assertEquals(id, reopened.repairReview?.retryId)
                assertEquals(1, submitted.size)
                loseReceipt = false
                reopened.confirmRepair(assertNotNull(reopened.repairReview))
                assertEquals(listOf(id, id), submitted)
                assertEquals(GeneratedRoute.Job(id), reopened.route)
                assertEquals("queued", reopened.job?.summary?.status)
                reopened.seeJob(source)
                reopened.inspectRepair(source)
                assertNull(reopened.repairReview?.retryId)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun cancelledReasonReadAndRetiredIdentityCannotPublishLateRepairState() = runBlocking {
        val root = createTempDirectory("abu-repair-cancel").toFile()
        try {
            val reading = CompletableDeferred<Unit>()
            val releaseRead = CompletableDeferred<Unit>()
            val posting = CompletableDeferred<Unit>()
            val releasePost = CompletableDeferred<Unit>()
            var reads = 0
            var posts = 0
            HttpClient(MockEngine { request ->
                when (request.method to request.url.encodedPath) {
                    HttpMethod.Get to "/api/app-drafts/$source" -> respond(job(source))
                    HttpMethod.Get to repairPath -> {
                        if (++reads == 1) {
                            reading.complete(Unit)
                            releaseRead.await()
                        }
                        respond(reason)
                    }
                    HttpMethod.Post to repairPath -> {
                        posts++
                        val id = Json.parseToJsonElement((request.body as TextContent).text).jsonObject.getValue("id").jsonPrimitive.content
                        posting.complete(Unit)
                        releasePost.await()
                        respond(job(id, "queued"))
                    }
                    else -> fail("Unexpected request")
                }
            }) { followRedirects = false }.use { http ->
                val state = GeneratedUiState(GeneratedAppsClient(http), token, root, GeneratedOfflineEntries(root.resolve("entries")))
                state.seeJob(source)
                val lookup = launch { state.inspectRepair(source) }
                withTimeout(5_000) { reading.await() }
                lookup.cancelAndJoin()
                releaseRead.complete(Unit)
                assertNull(state.repairReview)
                assertEquals(0, posts)
                state.inspectRepair(source)
                val submit = launch { state.confirmRepair(assertNotNull(state.repairReview)) }
                withTimeout(5_000) { posting.await() }
                state.retire()
                releasePost.complete(Unit)
                submit.join()
                assertEquals(GeneratedRoute.Job(source), state.route)
                assertNull(state.repairReview)
                assertEquals(source, state.job?.summary?.id)
                assertEquals(1, posts)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun oldServiceAndNonRepairableJobKeepTheManualFormAvailable() = runBlocking {
        val root = createTempDirectory("abu-repair-old").toFile()
        try {
            var legacy = true
            HttpClient(MockEngine { request ->
                assertEquals(HttpMethod.Get, request.method)
                when (request.url.encodedPath) {
                    repairPath -> if (legacy) respond("404 page not found", HttpStatusCode.NotFound)
                        else respond("""{"error":"draft_not_repairable"}""", HttpStatusCode.Conflict)
                    "/api/app-drafts/$source" -> respond(job(source))
                    else -> fail("Unexpected request")
                }
            }) { followRedirects = false }.use { http ->
                val state = GeneratedUiState(GeneratedAppsClient(http), token, root, GeneratedOfflineEntries(root.resolve("entries")))
                state.seeJob(source)
                state.inspectRepair(source)
                assertContains(assertNotNull(state.notice), "服务版本不支持")
                assertNull(state.repairReview)
                legacy = false
                state.inspectRepair(source)
                assertContains(assertNotNull(state.notice), "没有可用的修复原因")
                state.redo(assertNotNull(state.job))
                assertEquals("生成记录", assertIs<GeneratedRoute.Form>(state.route).form.request)
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
