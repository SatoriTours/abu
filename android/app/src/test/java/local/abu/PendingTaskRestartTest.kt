package local.abu

import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import local.abu.data.*
import local.abu.ui.model.PendingSendStore
import local.abu.ui.model.TasksState

class PendingTaskRestartTest {
    @Test fun restartReadsOnlyOwnerRoleAndSessionAndRetriesOriginalIdOnlyOnClick() = runTest {
        val root = createTempDirectory("abu-task-restart").toFile()
        try {
            val writes = mutableListOf<List<String?>>()
            var loseReceipt = true
            var found: TaskRecord? = null
            fun detail(record: TaskRecord) = TaskDetail(record, modelConfigured = true, storageAvailable = true)
            fun make(server: String, username: String, token: String) = TasksState(
                loadTasks = { _, _, _ -> TaskList(emptyList(), true, true) },
                createTask = { _, _, _, _ -> fail("Unexpected unscoped POST") },
                createTaskScoped = { _, id, text, bot, session ->
                    writes += listOf(id, text, bot, session)
                    if (loseReceipt) throw TaskException("connection_failed")
                    detail(TaskRecord(id, text, TaskStatus.QUEUED, "now", "now", null, null, bot, session.orEmpty()))
                },
                cancelTask = { _, _, _ -> fail("Unexpected cancellation") },
                newId = { if (writes.isEmpty()) "original" else "wrong-new-id" },
                findTask = { _, id, bot, session ->
                    assertEquals("original", id)
                    assertEquals("leaf", bot)
                    assertEquals("work", session)
                    found?.let(::detail) ?: throw TaskException("task_not_found", 404)
                }
            ).also { tasks -> tasks.resetSession(token, PendingSendStore(root, server, username, token)) }
            fun TasksState.open(bot: String, session: String) {
                selectBot(bot)
                applySessionFilter(session)
            }
            val first = make("https://a.invalid", "alice", "fixture-a")
            first.open("leaf", "work")
            first.refresh()
            first.edit(" 原始任务  ")
            first.submit("leaf")
            assertEquals(1, writes.size)

            for ((server, owner) in listOf("https://a.invalid" to "bob", "https://b.invalid" to "alice")) {
                val other = make(server, owner, "fixture-b")
                other.open("leaf", "work")
                assertNull(other.pending)
            }
            val reopened = make("https://a.invalid", "alice", "fixture-token-rotated")
            reopened.open("leaf", "different")
            assertNull(reopened.pending)
            reopened.open("abu", "work")
            assertNull(reopened.pending)
            reopened.open("leaf", "work")
            assertEquals("original", assertNotNull(reopened.pending).id)
            reopened.refresh()
            reopened.verifyPending()
            assertContains(assertNotNull(reopened.error), "尚未查到")
            assertEquals(1, writes.size)
            found = TaskRecord("original", " 原始任务  ", TaskStatus.QUEUED, "now", "now", null, null, "leaf", "wrong")
            reopened.verifyPending()
            assertNotNull(reopened.pending)
            assertTrue(reopened.tasks.isEmpty())
            loseReceipt = false
            reopened.submit("leaf")
            assertEquals(writes.first(), writes.last())
            assertEquals(2, writes.size)
            assertNull(reopened.pending)
            assertNull(make("https://a.invalid", "alice", "fixture-a").also { it.open("leaf", "work") }.pending)
        } finally {
            root.deleteRecursively()
        }
    }
}
