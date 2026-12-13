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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import local.abu.data.TaskException
import local.abu.data.TaskPlan
import local.abu.data.TaskPlanHistory
import local.abu.data.TaskPlanInput
import local.abu.data.TaskScheduleClient
import local.abu.ui.model.AuthMode
import local.abu.ui.model.PlanFrequency
import local.abu.ui.model.PlanKind
import local.abu.ui.model.TaskSchedulesState
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TaskSchedulesStateTest {

    private val fixedNow = Instant.parse("2026-12-02T01:00:00Z")

    private fun samplePlan(
        id: String,
        botId: String = "abu",
        kind: String = "reminder",
        frequency: String = "weekly",
        status: String = "active",
        nextAt: String? = if (status == "active") "2026-12-07T01:00:00Z" else null,
        lastAt: String? = if (status == "finished") "2026-12-01T01:00:00Z" else null,
        lastStatus: String? = if (status == "finished") "reminded" else null,
    ): TaskPlan = TaskPlan(
        input = TaskPlanInput(
            id = id,
            botId = botId,
            content = "内容-$id",
            kind = kind,
            frequency = frequency,
            timeZone = "Asia/Shanghai",
            runAt = if (frequency == "once") "2026-12-03T01:30:00Z" else null,
            weekday = if (frequency == "weekly") 1 else null,
            localTime = if (frequency == "weekly") "09:00" else null,
        ),
        status = status,
        nextAt = nextAt,
        lastAt = lastAt,
        lastStatus = lastStatus,
        lastTaskId = null,
    )

    @Test
    fun webMonitorRequiresConversationAndReviewedTarget() = runTest {
        var sent: TaskPlanInput? = null
        val state = TaskSchedulesState(
            listPlans = { _, _ -> emptyList() },
            loadHistory = { _, _, _ -> TaskPlanHistory(emptyList(), null) },
            createPlan = { _, input ->
                sent = input
                TaskPlan(input, "active", "2027-01-01T08:00:00Z", null, null, null)
            },
            setPlanPaused = { _, _, _, _, _ -> error("unused") },
            deletePlan = { _, _, _, _ -> error("unused") },
        )
        state.setSession("https://home.example.com", "alice", "tok", AuthMode.ACCOUNT)
        state.selectBot("abu")
        state.prepareCreateForm("abu")
        state.createMonitor = true
        state.createContent = "价格"
        state.monitorUrl = "https://example.com/news"
        state.reviewMonitor()
        assertNull(state.monitorReview)
        state.setSessionContext("s1")
        assertFalse(state.submitCreate())
        state.reviewMonitor()
        assertNotNull(state.monitorReview)
        state.setSessionContext("s2")
        assertFalse(state.submitCreate())
        assertNull(sent)
        state.reviewMonitor()
        assertTrue(state.submitCreate())
        assertEquals("s2", sent?.sessionId)
        assertEquals("daily", sent?.frequency)
        assertEquals("https://example.com/news", sent?.targetUrl)
    }

    @Test
    fun latePlanResponseFromPreviousConversationCannotFillNewPage() = runTest {
        val aGate = CompletableDeferred<List<TaskPlan>>()
        val bGate = CompletableDeferred<List<TaskPlan>>()
        val state = TaskSchedulesState(
            listPlans = { _, _ -> error("unscoped loader must not run") },
            loadHistory = { _, _, _ -> TaskPlanHistory(emptyList(), null) },
            createPlan = { _, _ -> error("unused") },
            setPlanPaused = { _, _, _, _, _ -> error("unused") },
            deletePlan = { _, _, _, _ -> error("unused") },
            listPlansScoped = { _, _, session, legacy ->
                if (legacy) emptyList()
                else if (session == "s1") aGate.await() else bGate.await()
            },
        )
        state.setSession("https://home.example.com", "alice", "t".repeat(32), AuthMode.ACCOUNT)
        state.selectBot("abu")
        state.setSessionContext("s1")
        val oldJob = launch { state.refresh() }
        runCurrent()

        state.setSessionContext("s2")
        val newJob = launch { state.refresh() }
        runCurrent()
        bGate.complete(listOf(samplePlan("b-plan").let { p -> p.copy(input = p.input.copy(sessionId = "s2")) }))
        runCurrent()
        aGate.complete(listOf(samplePlan("a-plan").let { p -> p.copy(input = p.input.copy(sessionId = "s1")) }))
        oldJob.join()
        newJob.join()

        assertEquals(listOf("b-plan"), state.plans.map { it.input.id })
    }

    @Test
    fun planCreatedInsideConversationCarriesItsSession() = runTest {
        var captured: TaskPlanInput? = null
        val state = TaskSchedulesState(
            listPlans = { _, _ -> emptyList() },
            loadHistory = { _, _, _ -> TaskPlanHistory(emptyList(), null) },
            createPlan = { _, input ->
                captured = input
                TaskPlan(input, "active", "2026-12-03T01:30:00Z", null, null, null)
            },
            setPlanPaused = { _, _, _, _, _ -> error("unused") },
            deletePlan = { _, _, _, _ -> error("unused") },
            clock = { fixedNow },
            newId = { "plan-1" },
        )
        state.setSession("https://home.example.com", "alice", "t".repeat(32), AuthMode.ACCOUNT)
        state.selectBot("abu")
        state.setSessionContext("default")
        state.prepareCreateForm("abu", fixedNow)
        state.createContent = "整理内容"
        state.createKind = PlanKind.AI_TASK
        assertTrue(state.submitCreate())
        assertEquals("default", captured?.sessionId)
        assertEquals("ai_task", captured?.kind)
    }

    @Test
    fun devModeAndLoggedOutDisableSchedulesAndNeverCallServer() = runTest {
        var calls = 0
        val state = TaskSchedulesState(
            listPlans = { _, _ -> calls++; emptyList() },
            loadHistory = { _, _, _ -> calls++; TaskPlanHistory(emptyList(), null) },
            createPlan = { _, input -> calls++; samplePlan(input.id, input.botId) },
            setPlanPaused = { _, botId, id, _, _ -> calls++; samplePlan(id, botId, status = "paused") },
            deletePlan = { _, _, _, _ -> calls++ },
            clock = { fixedNow },
        )

        assertFalse(state.familyAccountEnabled)
        state.selectBot("abu")
        state.refresh()
        state.loadHistory(refresh = true)
        assertEquals(0, calls)

        // Dev token mode must remain disabled for family scheduling.
        state.setSession("http://127.0.0.1:8080", "", "d".repeat(32), AuthMode.DEV_TOKEN)
        assertFalse(state.familyAccountEnabled)
        state.refresh()
        state.loadHistory(refresh = true)
        assertFalse(state.submitCreate())
        assertEquals(0, calls)
    }

    @Test
    fun createPlanDefaultsToReminderValidatesOnceAndWeeklyAndPreventsDuplicateWrites() = runTest {
        var createCalls = mutableListOf<TaskPlanInput>()
        var failNetwork = true
        var idCounter = 0
        val state = TaskSchedulesState(
            listPlans = { _, _ -> emptyList() },
            loadHistory = { _, _, _ -> TaskPlanHistory(emptyList(), null) },
            createPlan = { _, input ->
                createCalls += input
                if (failNetwork) throw TaskException("connection_failed")
                TaskPlan(input, "active", "2026-12-03T01:30:00Z", null, null, null)
            },
            setPlanPaused = { _, _, _, _, _ -> error("unused") },
            deletePlan = { _, _, _, _ -> error("unused") },
            newId = { "plan-${++idCounter}" },
            clock = { fixedNow },
        )
        state.setSession("https://home.example.com", "alice", "tok_alice_0123456789abcdef", AuthMode.ACCOUNT)
        state.selectBot("abu")
        state.prepareCreateForm("abu", now = fixedNow)

        // Default kind is reminder (does not invoke model).
        assertEquals(PlanKind.REMINDER, state.createKind)
        assertEquals(PlanFrequency.ONCE, state.createFrequency)

        // Past once runAt is rejected locally without network call.
        state.createContent = "喝水提醒"
        state.createTimeZone = "Asia/Shanghai"
        state.createOnceDate = "2026-12-02"
        state.createOnceTime = "08:59" // 00:59Z < 01:00Z fixedNow
        assertFalse(state.submitCreate())
        assertNotNull(state.createError)
        assertTrue(createCalls.isEmpty())

        // Invalid timezone "Local" is rejected locally.
        state.createTimeZone = "Local"
        state.createOnceDate = "2026-12-03"
        state.createOnceTime = "09:30"
        assertFalse(state.submitCreate())
        assertNotNull(state.createError)
        assertTrue(createCalls.isEmpty())

        // Valid future once plan: uncertain network error keeps same pendingCreate ID and does NOT auto-replay.
        state.createTimeZone = "Asia/Shanghai"
        assertFalse(state.submitCreate())
        assertEquals(1, createCalls.size)
        assertEquals("plan-1", createCalls.single().id)
        assertEquals("reminder", createCalls.single().kind)
        assertEquals("once", createCalls.single().frequency)
        assertEquals("2026-12-03T01:30:00Z", createCalls.single().runAt)
        assertEquals("plan-1", state.pendingCreate?.id)
        assertTrue(state.createError?.contains("无法确认") == true || state.createError?.contains("未自动重试") == true)

        // Explicit user retry uses the EXACT SAME id (idempotent on server, no duplicate plan!).
        failNetwork = false
        assertTrue(state.submitCreate())
        assertEquals(2, createCalls.size)
        assertEquals("plan-1", createCalls[1].id)
        assertNull(state.pendingCreate)
        assertEquals(listOf("plan-1"), state.plans.map { it.input.id })

        // Explicit weekly ai_task plan validates ISO weekday 1..7 and HH:mm.
        state.prepareCreateForm("abu", now = fixedNow)
        state.createKind = PlanKind.AI_TASK
        state.createFrequency = PlanFrequency.WEEKLY
        state.createTimeZone = "Asia/Shanghai"
        state.createWeekday = 5
        state.createWeeklyTime = "18:30"
        state.createContent = "汇总本周待办"
        assertTrue(state.submitCreate())
        val weekly = createCalls.last()
        assertEquals("ai_task", weekly.kind)
        assertEquals("weekly", weekly.frequency)
        assertEquals(5, weekly.weekday)
        assertEquals("18:30", weekly.localTime)
        assertNull(weekly.runAt)
    }

    @Test
    fun finishedHistoryIsOnDemandOnlyAppendsOlderToTailAndRetainsCursorOnFailure() = runTest {
        val historyCalls = mutableListOf<Pair<String, String?>>()
        var failOlder = true
        val state = TaskSchedulesState(
            listPlans = { _, botId -> listOf(samplePlan("live-1", botId, status = "active")) },
            loadHistory = { _, botId, before ->
                historyCalls += botId to before
                when (before) {
                    null -> TaskPlanHistory(
                        plans = listOf(
                            samplePlan("fin-3", botId, status = "finished"),
                            samplePlan("fin-2", botId, status = "finished"),
                        ),
                        nextBefore = "20",
                    )
                    "20" -> {
                        if (failOlder) throw TaskException("connection_failed")
                        TaskPlanHistory(
                            plans = listOf(
                                samplePlan("fin-2", botId, status = "finished"), // duplicate ignored
                                samplePlan("fin-1", botId, status = "finished"),
                            ),
                            nextBefore = null,
                        )
                    }
                    else -> error("unexpected cursor $before")
                }
            },
            createPlan = { _, input -> samplePlan(input.id, input.botId) },
            setPlanPaused = { _, _, _, _, _ -> error("unused") },
            deletePlan = { _, _, _, _ -> error("unused") },
            clock = { fixedNow },
        )
        state.setSession("https://home.example.com", "alice", "tok_alice_0123456789abcdef", AuthMode.ACCOUNT)
        state.selectBot("abu")

        // Refreshing active plans MUST NOT auto-fetch finished history or merge finished plans into active list!
        state.refresh()
        assertEquals(listOf("live-1"), state.plans.map { it.input.id })
        assertTrue(historyCalls.isEmpty())
        assertFalse(state.historyExpanded)
        assertTrue(state.historyPlans.isEmpty())

        // Expanding triggers on-demand load of first history page.
        assertTrue(state.toggleHistoryExpanded())
        state.loadHistory()
        assertEquals(listOf<Pair<String, String?>>("abu" to null), historyCalls)
        assertEquals(listOf("fin-3", "fin-2"), state.historyPlans.map { it.input.id })
        assertEquals("20", state.historyNextBefore)
        assertTrue(state.canLoadMoreHistory)

        // Failed loadOlderHistory retains cursor "20" so user can retry cleanly.
        state.loadOlderHistory()
        assertNotNull(state.historyError)
        assertEquals("20", state.historyNextBefore)
        assertTrue(state.canLoadMoreHistory)

        // Retrying appends older page to the tail (newest -> oldest overall) and clears cursor when done.
        failOlder = false
        state.loadOlderHistory()
        assertNull(state.historyError)
        assertEquals(listOf("fin-3", "fin-2", "fin-1"), state.historyPlans.map { it.input.id })
        assertNull(state.historyNextBefore)
        assertFalse(state.canLoadMoreHistory)
    }

    @Test
    fun lateResponsesAfterBotOrIdentitySwitchAreDiscarded() = runTest {
        val listGate = CompletableDeferred<List<TaskPlan>>()
        val historyGate = CompletableDeferred<TaskPlanHistory>()
        val state = TaskSchedulesState(
            listPlans = { _, _ -> listGate.await() },
            loadHistory = { _, _, _ -> historyGate.await() },
            createPlan = { _, input -> samplePlan(input.id, input.botId) },
            setPlanPaused = { _, _, _, _, _ -> error("unused") },
            deletePlan = { _, _, _, _ -> error("unused") },
            clock = { fixedNow },
        )
        state.setSession("https://home.example.com", "alice", "tok_alice_0123456789abcdef", AuthMode.ACCOUNT)
        state.selectBot("abu")

        val listJob = launch { state.refresh() }
        val histJob = launch { state.loadHistory(refresh = true) }
        runCurrent()

        // Switch bot before responses arrive.
        state.selectBot("leaf")
        listGate.complete(listOf(samplePlan("abu-live", "abu")))
        historyGate.complete(TaskPlanHistory(listOf(samplePlan("abu-fin", "abu", status = "finished")), "10"))
        listJob.join()
        histJob.join()

        assertTrue(state.plans.isEmpty())
        assertTrue(state.historyPlans.isEmpty())
        assertNull(state.historyNextBefore)

        // Also verify identity reset wipes everything.
        state.resetSession()
        assertFalse(state.familyAccountEnabled)
        assertTrue(state.plans.isEmpty())
        assertTrue(state.historyPlans.isEmpty())
    }

    @Test
    fun realTaskScheduleClientIntegrationCoversListCreatePauseResumeDeleteAndHistory() = runTest {
        val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
        val requests = mutableListOf<String>()
        HttpClient(MockEngine { request ->
            val route = "${request.method.value} ${request.url.encodedPath}?${request.url.encodedQuery}"
            requests += route
            assertEquals("Bearer tok_alice_0123456789abcdef", request.headers[HttpHeaders.Authorization])
            when {
                request.method == HttpMethod.Get && request.url.encodedPath == "/api/task-plans" &&
                    request.url.parameters["history"] == "true" -> respond(
                    """{"plans":[{"id":"fin-1","botId":"abu","content":"旧提醒","kind":"reminder","frequency":"once","timeZone":"Asia/Shanghai","runAt":"2026-12-01T01:00:00Z","status":"finished","lastAt":"2026-12-01T01:00:00Z","lastStatus":"reminded"}]}""",
                    HttpStatusCode.OK,
                    jsonHeaders,
                )
                request.method == HttpMethod.Get && request.url.encodedPath == "/api/task-plans" -> respond(
                    """{"plans":[]}""",
                    HttpStatusCode.OK,
                    jsonHeaders,
                )
                request.method == HttpMethod.Post && request.url.encodedPath == "/api/task-plans" -> {
                    val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    val id = body.getValue("id").jsonPrimitive.content
                    respond(
                        """{"plan":{"id":"$id","botId":"abu","content":"每周打卡","kind":"reminder","frequency":"weekly","timeZone":"Asia/Shanghai","weekday":2,"localTime":"08:30","status":"active","nextAt":"2026-12-08T00:30:00Z"}}""",
                        HttpStatusCode.Created,
                        jsonHeaders,
                    )
                }
                request.method == HttpMethod.Put && request.url.encodedPath.startsWith("/api/task-plans/") -> {
                    val paused = Json.parseToJsonElement(request.body.toByteArray().decodeToString())
                        .jsonObject.getValue("paused").jsonPrimitive.content == "true"
                    val status = if (paused) "paused" else "active"
                    val nextField = if (paused) "" else ""","nextAt":"2026-12-08T00:30:00Z""""
                    val id = request.url.encodedPath.substringAfterLast('/')
                    respond(
                        """{"plan":{"id":"$id","botId":"abu","content":"每周打卡","kind":"reminder","frequency":"weekly","timeZone":"Asia/Shanghai","weekday":2,"localTime":"08:30","status":"$status"$nextField}}""",
                        HttpStatusCode.OK,
                        jsonHeaders,
                    )
                }
                request.method == HttpMethod.Delete && request.url.encodedPath.startsWith("/api/task-plans/") ->
                    respond("", HttpStatusCode.NoContent)
                else -> error("unexpected $route")
            }
        }) { followRedirects = false }.use { http ->
            val client = TaskScheduleClient(http) { "https://home.example.com" }
            val state = TaskSchedulesState(
                listPlans = client::list,
                loadHistory = client::history,
                createPlan = client::create,
                setPlanPaused = client::setPaused,
                deletePlan = client::delete,
                newId = { "plan-live-1" },
                clock = { fixedNow },
            )
            state.setSession("https://home.example.com", "alice", "tok_alice_0123456789abcdef", AuthMode.ACCOUNT)
            state.selectBot("abu")

            state.refresh()
            assertTrue(state.plans.isEmpty())

            state.prepareCreateForm("abu", now = fixedNow)
            state.createFrequency = PlanFrequency.WEEKLY
            state.createWeekday = 2
            state.createWeeklyTime = "08:30"
            state.createTimeZone = "Asia/Shanghai"
            state.createContent = "每周打卡"
            assertTrue(state.submitCreate())
            assertEquals("active", state.plans.single().status)

            assertTrue(state.setPaused(state.plans.single(), paused = true))
            assertEquals("paused", state.plans.single().status)

            assertTrue(state.setPaused(state.plans.single(), paused = false))
            assertEquals("active", state.plans.single().status)

            assertTrue(state.deletePlan(state.plans.single()))
            assertTrue(state.plans.isEmpty())

            state.toggleHistoryExpanded()
            state.loadHistory()
            assertEquals(listOf("fin-1"), state.historyPlans.map { it.input.id })
        }
    }
}
