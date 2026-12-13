package local.abu

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import local.abu.data.TaskClient
import local.abu.data.TaskDetail
import local.abu.data.TaskException
import local.abu.data.TaskList
import local.abu.data.TaskRecord
import local.abu.data.TaskStatus
import local.abu.ui.model.TasksState
import local.abu.ui.model.TaskKey
import local.abu.ui.model.key
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class TasksStateTest {
    @Test
    fun failedMonitorIsNeverRerunAsAPlainTextModelTask() = runTest {
        val old = record("watch", "只看价格", TaskStatus.FAILED).copy(errorCode = "monitor_failed", webMonitor = true)
        val state = stateWith(old)
        state.refresh()
        assertFalse(state.canRerun(old))
        state.rerun(old.key)
        assertEquals(listOf(old), state.tasks)
    }

    @Test
    fun retryAfterLostResponseAndFailedRefreshUsesSameIdAndExactBody() = runTest {
        var saved: TaskRecord? = null
        var offline = false
        val requests = mutableListOf<Pair<String, String>>()
        val state = TasksState(
            loadTasks = { _, _, _ ->
                if (offline) throw TaskException("connection_failed")
                TaskList(listOfNotNull(saved), true, true)
            },
            createTask = { _, id, content, _ ->
                requests.add(id to content)
                if (saved == null) {
                    saved = record(id, content)
                    throw TaskException("connection_failed")
                }
                detail(checkNotNull(saved))
            },
            cancelTask = { _, _, _ -> error("unexpected cancellation") },
            newId = { "attempt-${requests.size + 1}" }
        )
        state.setToken("first")
        state.selectBot("abu")
        state.refresh()
        state.edit("  原文\n第二行  ")
        state.submit("abu")
        val pending = assertNotNull(state.pending)
        offline = true
        state.refresh()
        state.edit("不能替换正文")

        assertEquals(pending, state.pending)
        assertEquals("  原文\n第二行  ", state.draft)
        state.submit("abu")

        assertEquals(List(2) { "attempt-1" to "  原文\n第二行  " }, requests)
        assertEquals(listOf(saved), state.tasks)
        assertNull(state.pending)
        assertEquals("", state.draft)
    }

    @Test
    fun lateTaskResponseFromPreviousConversationCannotFillNewPage() = runTest {
        val aGate = CompletableDeferred<TaskList>()
        val bGate = CompletableDeferred<TaskList>()
        val a = TaskRecord("a", "A 任务", TaskStatus.COMPLETED, "t", "t", null, null, "abu", "s1")
        val b = TaskRecord("b", "B 任务", TaskStatus.COMPLETED, "t", "t", null, null, "abu", "s2")
        val state = TasksState(
            loadTasks = { _, _, _ -> error("unscoped loader must not run") },
            createTask = { _, _, _, _ -> error("unused") },
            cancelTask = { _, _, _ -> error("unused") },
            loadScopedTasks = { _, _, session, legacy, _ ->
                if (legacy) TaskList(emptyList(), true, true)
                else if (session == "s1") aGate.await() else bGate.await()
            },
        )
        state.setToken("token")
        state.selectBot("abu")
        state.applySessionFilter("s1")
        val oldJob = launch { state.refresh() }
        runCurrent()

        state.applySessionFilter("s2")
        val newJob = launch { state.refresh() }
        runCurrent()
        bGate.complete(TaskList(listOf(b), true, true))
        runCurrent()
        aGate.complete(TaskList(listOf(a), true, true))
        oldJob.join()
        newJob.join()

        assertEquals(listOf("b"), state.visibleTasks.map { it.id })
        assertEquals("b", state.tasks.single().id)
    }

    @Test
    fun scopedTasksUseServerFilterAndSubmissionCarriesSession() = runTest {
        val requested = mutableListOf<Triple<String?, Boolean, String?>>()
        val created = mutableListOf<Pair<String, String?>>()
        val state = TasksState(
            loadTasks = { _, _, _ -> error("unscoped loader must not run") },
            createTask = { _, _, _, _ -> error("unscoped create must not run") },
            cancelTask = { _, _, _ -> error("unused") },
            loadScopedTasks = { _, bot, session, legacy, before ->
                requested += Triple(session, legacy, before)
                assertNotNull(bot)
                TaskList(emptyList(), true, true)
            },
            createTaskScoped = { _, id, _, _, session ->
                created += id to session
                TaskDetail(TaskRecord(id, "内容", TaskStatus.QUEUED, "t", "t", null, null, "abu", session.orEmpty()), true, true)
            },
        )
        state.setToken("token")
        state.selectBot("abu")
        state.applySessionFilter("s1")
        state.refresh()
        assertEquals(listOf(Triple<String?, Boolean, String?>("s1", false, null)), requested)

        state.applySessionFilter(null, legacy = true)
        state.refresh()
        assertEquals(Triple<String?, Boolean, String?>(null, true, null), requested.last())

        state.applySessionFilter("s1")
        state.edit("任务正文")
        state.submit("abu")
        assertEquals("s1", created.single().second)
    }

    @Test
    fun sessionFilterIsolatesTwoConversationsAndKeepsLegacyHistorySeparate() = runTest {
        val a = TaskRecord("a", "会话一任务", TaskStatus.COMPLETED, "t", "t", "res", null, "abu", "s1")
        val b = TaskRecord("b", "会话二任务", TaskStatus.COMPLETED, "t", "t", "res", null, "abu", "s2")
        val legacy = TaskRecord("legacy", "旧任务", TaskStatus.COMPLETED, "t", "t", "res", null, "abu", "")
        val state = TasksState(
            loadTasks = { _, _, _ -> TaskList(listOf(a, b, legacy), true, true) },
            createTask = { _, _, _, _ -> error("unused") },
            cancelTask = { _, _, _ -> error("unused") },
        )
        state.setToken("token")
        state.selectBot("abu")
        state.applySessionFilter("s1")
        state.refresh()
        assertEquals(listOf("a"), state.visibleTasks.map { it.id })
        assertEquals(listOf("legacy"), state.legacyTasks.map { it.id })

        // The sibling conversation never appears in this page.
        state.applySessionFilter("s2")
        state.refresh()
        assertEquals(listOf("b"), state.visibleTasks.map { it.id })
        assertTrue(state.visibleTasks.none { it.id == "a" })

        state.applySessionFilter(null)
        state.refresh()
        assertEquals(setOf("a", "b", "legacy"), state.visibleTasks.map { it.id }.toSet())
    }

    @Test
    fun deliberateRerunCreatesNewRecordWithoutChangingOldOneOrOtherDraft() = runTest {
        val old = record("old", "任务正文", TaskStatus.INTERRUPTED).copy(errorCode = "interrupted")
        val state = stateWith(old)
        state.refresh()
        state.edit("未提交的新草稿")
        state.rerun(old.key)
        assertEquals(listOf(old, record("new-id", "任务正文")), state.tasks)
        assertEquals("未提交的新草稿", state.draft)
    }

    @Test
    fun oldCreateCannotPopulateNewTokenSessionOrReleaseItsBusyState() = runTest {
        val oldReply = CompletableDeferred<TaskDetail>()
        val newList = CompletableDeferred<TaskList>()
        val state = TasksState(
            loadTasks = { token, _, _ ->
                if (token == "old") TaskList(emptyList(), true, true) else newList.await()
            },
            createTask = { _, _, _, _ -> oldReply.await() },
            cancelTask = { _, _, _ -> error("unexpected cancellation") },
            newId = { "old-result" },
        )
        state.setToken("old")
        state.selectBot("abu")
        state.refresh()
        state.edit("旧令牌下的文本")
        val oldRequest = launch { state.submit("abu") }
        runCurrent()
        assertNotNull(state.pending)

        state.setToken("new")
        state.selectBot("abu")
        assertNull(state.pending)
        assertEquals("", state.draft)
        state.edit("当前草稿")
        val newRequest = launch { state.refresh() }
        runCurrent()
        oldReply.complete(detail(record("old-result", "旧令牌下的文本")))
        oldRequest.join()
        assertTrue(state.busy)
        assertTrue(state.tasks.isEmpty())
        assertEquals("当前草稿", state.draft)
        newList.complete(TaskList(listOf(record("new-result", "新令牌下的记录")), true, true))
        newRequest.join()
        assertEquals(listOf("new-result"), state.tasks.map { it.id })
        assertFalse(state.busy)
    }

    @Test
    fun cancelShowsActualCompletedRecordWhenCompletionWinsRace() = runTest {
        val running = record("active", "正文", TaskStatus.RUNNING)
        val completed = running.copy(status = TaskStatus.COMPLETED, result = "真实结果")
        val state = stateWith(running, cancel = { token, id ->
            assertEquals("test", token)
            assertEquals("active", id)
            detail(completed)
        })
        state.refresh()
        state.cancel(running.key)
        assertEquals(listOf(completed), state.tasks)
        assertFalse(state.canCancel(completed))
    }

    @Test
    fun rejectsBlankAndOverLimitByUnicodeCodePointsBeforeIssuingCreate() = runTest {
        val state = stateWith()
        state.refresh()
        state.edit("　\n")
        state.submit("abu")
        assertTrue(state.tasks.isEmpty())
        state.edit("💡".repeat(4001))
        state.submit("abu")
        assertTrue(state.tasks.isEmpty())
        val valid = "💡".repeat(4000)
        state.edit(valid)
        state.submit("abu")
        assertEquals(valid, state.tasks.single().content)
    }

    @Test
    fun readsRecordsWithNoModelOrWritableStorageButDoesNotCreate() = runTest {
        val failed = record("failed", "可读取", TaskStatus.FAILED).copy(errorCode = "model_failed")
        for ((model, storage) in listOf(false to true, true to false)) {
            val state = stateWith(failed, model = model, storage = storage)
            state.refresh()
            state.edit("不发送")
            state.submit("abu")
            state.rerun(failed.key)
            assertEquals(listOf(failed), state.tasks)
            assertFalse(state.canSubmit)
            assertFalse(state.canRerun(failed))
        }
    }

    @Test
    fun coroutineCancellationIsNotConvertedToNetworkErrorOrNewSubmission() = runTest {
        val inFlight = CompletableDeferred<TaskDetail>()
        val state = TasksState(
            loadTasks = { _, _, _ -> TaskList(emptyList(), true, true) },
            createTask = { _, _, _, _ -> inFlight.await() },
            cancelTask = { _, _, _ -> error("unexpected cancellation") },
        )
        state.setToken("test")
        state.selectBot("abu")
        state.refresh()
        state.edit("在途")
        val job = launch { assertFailsWith<CancellationException> { state.submit("abu") } }
        runCurrent()
        val pending = assertNotNull(state.pending)
        state.submit("abu") // Cannot launch a duplicate while the first request is suspended.
        job.cancel()
        job.join()
        assertFalse(state.busy)
        assertNull(state.error)
        assertEquals(pending, state.pending)
    }

    @Test
    fun firstPageOf200TasksStillAllowsCreateAndRerunWithoutTruncating() = runTest {
        val records = (1..200).map { record("record-$it", "已保存 $it", TaskStatus.FAILED) }
        var createdSeq = 0
        var failLimit = false
        val state = TasksState(
            loadTasks = { _, _, _ -> TaskList(records, modelConfigured = true, storageAvailable = true, nextBefore = "100") },
            createTask = { _, id, content, botId ->
                if (failLimit) throw TaskException("task_limit", 409)
                detail(record(id, content, TaskStatus.QUEUED, botId))
            },
            cancelTask = { _, _, _ -> error("unexpected cancellation") },
            newId = { "extra-${++createdSeq}" },
        )
        state.setToken("test")
        state.selectBot("abu")
        state.refresh()

        assertEquals(200, state.tasks.size)
        assertTrue(state.hasMore)
        assertEquals("100", state.nextBefore)
        assertTrue(state.canRerun(records.first()))

        state.edit("第201条")
        assertTrue(state.canSubmit)
        state.submit("abu")
        assertEquals(201, state.tasks.size)
        assertEquals("record-1", state.tasks.first().id)
        assertEquals("extra-1", state.tasks.last().id)
        assertEquals("100", state.nextBefore)

        state.rerun(TaskKey("abu", "record-1"))
        assertEquals(202, state.tasks.size)
        assertEquals("record-1", state.tasks.first().id)
        assertEquals("extra-2", state.tasks.last().id)

        // Real server task_limit error reports active/queue limit without claiming a 200-record history cap.
        failLimit = true
        state.edit("第203条")
        state.submit("abu")
        val message = assertNotNull(state.error)
        assertFalse(message.contains("200"), "Error must not falsely claim a 200-record write cap: $message")
    }

    @Test
    fun loadOlderFetchesSecondPageRecoversFromFailureDeduplicatesStopsNonAdvancingAndRefreshResets() = runTest {
        val page1 = (201..400).map { record("t$it", "任务 $it", TaskStatus.COMPLETED) }
        val page2WithOverlap = listOf(
            record("t199", "任务 199", TaskStatus.FAILED),
            record("t200", "任务 200", TaskStatus.COMPLETED),
            record("t201", "任务 201 旧副本", TaskStatus.QUEUED),
        )
        val queries = mutableListOf<Pair<String?, String?>>()
        var olderAttempt = 0
        val state = TasksState(
            loadTasks = { _, botId, before ->
                queries += botId to before
                when (before) {
                    null -> TaskList(page1, true, true, nextBefore = "201")
                    "201" -> {
                        olderAttempt++
                        if (olderAttempt == 1) throw TaskException("connection_failed")
                        TaskList(page2WithOverlap, true, true, nextBefore = "199")
                    }
                    "199" -> TaskList(listOf(record("t199", "任务 199", TaskStatus.FAILED)), true, true, nextBefore = "199")
                    else -> error("unexpected cursor $before")
                }
            },
            createTask = { _, id, content, botId -> detail(record(id, content, TaskStatus.QUEUED, botId)) },
            cancelTask = { _, _, _ -> error("unexpected cancellation") },
            newId = { "new-after-page2" },
        )
        state.setToken("test")
        state.selectBot("abu")
        state.refresh()
        assertEquals(200, state.tasks.size)
        assertEquals("201", state.nextBefore)

        // Failed older page preserves displayed records and original cursor.
        state.loadOlder()
        assertEquals(200, state.tasks.size)
        assertEquals("201", state.nextBefore)
        assertTrue(state.hasMore)
        assertNotNull(state.error)
        assertNotNull(state.loadOlderError)

        // Retry uses original cursor, deduplicates t201 (keeping latest copy), and prepends t199..t200.
        state.loadOlder()
        assertNull(state.error)
        assertNull(state.loadOlderError)
        assertEquals(202, state.tasks.size)
        assertEquals(listOf("t199", "t200", "t201"), state.tasks.take(3).map { it.id })
        assertEquals(TaskStatus.COMPLETED, state.tasks[2].status)
        assertEquals("199", state.nextBefore)

        // Creating a task after loading page 2 does not truncate loaded history.
        state.edit("创建后保留翻页")
        state.submit("abu")
        assertEquals(203, state.tasks.size)
        assertEquals("t199", state.tasks.first().id)
        assertEquals("new-after-page2", state.tasks.last().id)

        // Non-advancing cursor / repeated page stops pagination without looping or duplicating.
        state.loadOlder()
        assertEquals(203, state.tasks.size)
        assertNull(state.nextBefore)
        assertFalse(state.hasMore)
        state.loadOlder() // No-op once cursor cleared.

        // Explicit refresh returns to latest page and restores latest cursor.
        state.refresh()
        assertEquals(200, state.tasks.size)
        assertEquals("t201", state.tasks.first().id)
        assertEquals("201", state.nextBefore)
        assertEquals(
            listOf<Pair<String?, String?>>("abu" to null, "abu" to "201", "abu" to "201", "abu" to "199", "abu" to null),
            queries,
        )
    }

    @Test
    fun queriesActiveBotScopeAndDiscardsLatePageOnRoleOrSessionSwitch() = runTest {
        val lateOlderA = CompletableDeferred<TaskList>()
        val refreshB = CompletableDeferred<TaskList>()
        val requestedScopes = mutableListOf<Triple<String, String?, String?>>()
        val state = TasksState(
            loadTasks = { token, botId, before ->
                requestedScopes += Triple(token, botId, before)
                when {
                    token == "tok-1" && botId == "a" && before == null ->
                        TaskList(listOf(record("a2", "A最新", TaskStatus.COMPLETED, "a")), true, true, nextBefore = "50")
                    token == "tok-1" && botId == "a" && before == "50" -> lateOlderA.await()
                    token == "tok-1" && botId == "b" && before == null -> refreshB.await()
                    token == "tok-1" && botId == null && before == null ->
                        TaskList(listOf(record("a2", "A最新", TaskStatus.COMPLETED, "a")), true, true, nextBefore = "90")
                    token == "tok-2" && botId == "b" && before == null ->
                        TaskList(listOf(record("b-new", "新账号B", TaskStatus.COMPLETED, "b")), true, true, nextBefore = null)
                    else -> error("unexpected query $token $botId $before")
                }
            },
            createTask = { _, _, _, _ -> error("unused") },
            cancelTask = { _, _, _ -> error("unused") },
        )
        state.setToken("tok-1")
        state.refresh()
        assertEquals(listOf("a2"), state.tasks.map { it.id })

        // Switch to bot A and start loading older page.
        assertTrue(state.selectBot("a"))
        state.refresh()
        val oldJob = launch { state.loadOlder() }
        runCurrent()
        assertEquals(TasksState.Operation.LOAD_OLDER, state.operation)

        // Switch to bot B while bot A's older page is still in flight; bot B queries its own scope.
        assertTrue(state.selectBot("b"))
        assertTrue(state.tasks.isEmpty())
        assertNull(state.nextBefore)
        assertFalse(state.busy)
        val bJob = launch { state.refresh() }
        runCurrent()
        assertTrue(state.busy)

        // Late page from bot A arrives; must be discarded and must not release bot B's busy state.
        lateOlderA.complete(TaskList(listOf(record("a1", "A旧任务", TaskStatus.COMPLETED, "a")), true, true, nextBefore = "10"))
        oldJob.join()
        assertTrue(state.busy)
        assertTrue(state.tasks.isEmpty())
        assertNull(state.nextBefore)

        // Bot B's own historical record arrives even though bot A had newer records.
        refreshB.complete(TaskList(listOf(record("b1", "B独立历史", TaskStatus.COMPLETED, "b")), true, true, nextBefore = "5"))
        bJob.join()
        assertFalse(state.busy)
        assertEquals(listOf(TaskKey("b", "b1")), state.tasks.map { it.key })
        assertEquals("5", state.nextBefore)

        // Switching account/server resets scope and discards stale state.
        state.resetSession("tok-2")
        assertTrue(state.tasks.isEmpty())
        assertNull(state.nextBefore)
        assertNull(state.selectedBotId)
        state.selectBot("b")
        state.refresh()
        assertEquals(listOf(TaskKey("b", "b-new")), state.tasks.map { it.key })
        assertEquals(
            listOf(
                Triple("tok-1", null, null),
                Triple("tok-1", "a", null),
                Triple("tok-1", "a", "50"),
                Triple("tok-1", "b", null),
                Triple("tok-2", "b", null),
            ),
            requestedScopes,
        )
    }

    @Test
    fun taskClientScopeAndExplicitPagingIntegration() = runTest {
        val calls = mutableListOf<String>()
        HttpClient(MockEngine { req ->
            calls += "${req.method.value} ${req.url.encodedPath}?${req.url.encodedQuery}"
            when {
                req.method == HttpMethod.Get && req.url.parameters["allBots"] == "true" && req.url.parameters["before"] == null ->
                    respond(
                        """{"tasks":[{"id":"all2","botId":"abu","content":"all","status":"completed","createdAt":"2026-11-21T00:00:00Z","updatedAt":"2026-11-21T00:00:00Z"}],"modelConfigured":true,"storageAvailable":true,"nextBefore":"42"}""",
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                req.method == HttpMethod.Get && req.url.parameters["botId"] == "leaf" && req.url.parameters["before"] == null ->
                    respond(
                        """{"tasks":[{"id":"leaf2","botId":"leaf","content":"leaf new","status":"completed","createdAt":"2026-11-21T00:00:00Z","updatedAt":"2026-11-21T00:00:00Z"}],"modelConfigured":true,"storageAvailable":true,"nextBefore":"12"}""",
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                req.method == HttpMethod.Get && req.url.parameters["botId"] == "leaf" && req.url.parameters["before"] == "12" ->
                    respond(
                        """{"tasks":[{"id":"leaf1","botId":"leaf","content":"leaf old","status":"completed","createdAt":"2026-11-20T00:00:00Z","updatedAt":"2026-11-20T00:00:00Z"}],"modelConfigured":true,"storageAvailable":true}""",
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                else -> error("unexpected request ${req.method} ${req.url}")
            }
        }) { followRedirects = false }.use { http ->
            val client = TaskClient(http) { "https://example.test" }
            val state = TasksState(
                loadTasks = { token, botId, before ->
                    if (botId == null) client.listAllPage(token, before)
                    else client.listPage(token, botId, before)
                },
                createTask = { token, id, content, botId -> client.create(token, id, content, botId) },
                cancelTask = { token, id, botId -> client.cancel(token, id, botId) },
            )
            state.setToken("tok")
            state.refresh()
            assertEquals(listOf("all2"), state.tasks.map { it.id })
            assertEquals("42", state.nextBefore)

            state.selectBot("leaf")
            state.refresh()
            assertEquals(listOf("leaf2"), state.tasks.map { it.id })
            assertEquals("12", state.nextBefore)

            state.loadOlder()
            assertEquals(listOf("leaf1", "leaf2"), state.tasks.map { it.id })
            assertNull(state.nextBefore)
        }
        assertEquals(
            listOf(
                "GET /api/tasks?allBots=true",
                "GET /api/tasks?botId=leaf",
                "GET /api/tasks?botId=leaf&before=12",
            ),
            calls,
        )
    }

    @Test
    fun abandoningUnconfirmedSubmissionAllowsEditingButDoesNotClearDraft() = runTest {
        val state = TasksState(
            loadTasks = { _, _, _ -> TaskList(emptyList(), true, true) },
            createTask = { _, _, _, _ -> throw TaskException("connection_failed") },
            cancelTask = { _, _, _ -> error("unexpected cancellation") },
        )
        state.setToken("test")
        state.selectBot("abu")
        state.refresh()
        state.edit("原文")
        state.submit("abu")
        assertNotNull(state.pending)
        state.abandon()
        assertNull(state.pending)
        assertEquals("原文", state.draft)
        state.edit("其他任务")
        assertEquals("其他任务", state.draft)
    }

    private fun stateWith(
        vararg records: TaskRecord,
        model: Boolean = true,
        storage: Boolean = true,
        cancel: suspend (String, String) -> TaskDetail = { _, _ -> error("unexpected cancellation") },
    ) = TasksState(
        loadTasks = { _, _, _ -> TaskList(records.toList(), model, storage) },
        createTask = { _, id, content, botId -> detail(record(id, content, botId = botId)) },
        cancelTask = { token, id, _ -> cancel(token, id) },
        newId = { "new-id" },
    ).also { it.setToken("test"); it.selectBot("abu") }

    private fun record(id: String, content: String, status: TaskStatus = TaskStatus.QUEUED, botId: String = "abu") =
        TaskRecord(id, content, status, "2026-11-21T00:00:00Z", "2026-11-21T00:00:00Z", null, null, botId = botId)

    private fun detail(record: TaskRecord) = TaskDetail(record, modelConfigured = true, storageAvailable = true)
}
