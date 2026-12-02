package local.abu

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import local.abu.data.*
import local.abu.ui.model.*
import java.io.IOException
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class ChatExtrasTest {
    @get:Rule val temp = TemporaryFolder()
    private fun room(url: String = "one", user: String = "alice", bot: String = "abc", session: String = "s",
                     token: String = "test"): ChatCollaborationState {
        val store = PendingCollaborationStore(temp.root, url, user, token)
        return ChatCollaborationState(bot, session, { store.read(bot, session) },
            { old, next -> store.replace(bot, session, old, next) }, { "saved-id" })
    }
    private val grant = CollaborationState("abc", "s", true, 1, emptyList())
    private val run = CollaborationRun("saved-id", "abc", "s", "查资料", "running", "", "", emptyList())

    @Test fun lostDispatchStaysInOriginalRoomAndRequiresReadBeforeExplicitReplay() = runTest {
        val s = room()
        assertFalse(s.enabled)
        s.refresh { grant }
        s.taskDraft = "查资料"
        assertFalse(s.startTask(post = { throw IOException() }, load = { fail() }))
        val ticket = assertNotNull(s.pendingStart)
        assertNull(room(url="two").pendingStart)
        assertNull(room(user="bob").pendingStart)
        assertNull(room(bot="other").pendingStart)
        assertNull(room(session="other").pendingStart)
        val reopened = room(token="renewed")
        assertEquals(ticket, reopened.pendingStart)
        assertFalse(reopened.startTask(true, post = { fail("no POST before successful read") }, load = { fail() }))
        assertTrue(reopened.refresh { grant })
        assertEquals(ticket, reopened.pendingStart)
        assertTrue(reopened.startTask(true, post = { assertEquals(ticket, it); run }, load = { fail() }))
        assertNull(room().pendingStart)
        assertEquals(listOf(run), reopened.runs)
    }

    @Test fun stalePollCannotUndoRevocationOrRestoreRunningStatus() = runTest {
        val s = room()
        val running = grant.copy(runs=listOf(run))
        s.refresh { running }
        val started = CompletableDeferred<Unit>()
        val oldGet = CompletableDeferred<CollaborationState>()
        val poll = async { s.refresh(silent=true) { started.complete(Unit); oldGet.await() } }
        started.await()
        val revoked = grant.copy(enabled=false, revision=2, runs=listOf(run.copy(status="cancelled")))
        assertTrue(s.setEnabled(false, put={ _, _ -> revoked }, load={ fail() }))
        oldGet.complete(running)
        poll.await()
        assertFalse(s.enabled)
        assertFalse(s.hasRunning)
    }

    @Test fun readOnlyReopenFindsPersistedRunAndInvalidatedResponsesAreIgnored() = runTest {
        val s = room()
        s.refresh { grant }
        s.taskDraft = "查资料"
        s.startTask(post={ throw IOException() }, load={ fail() })
        val reopened = room()
        reopened.refresh { grant.copy(runs=listOf(run)) }
        assertNull(reopened.pendingStart)
        assertEquals(listOf(run), reopened.runs)
        assertFalse(reopened.refresh { reopened.invalidate(); grant })
        assertEquals(listOf(run), reopened.runs)
    }

    @Test fun serverMayReturnEditedMemoryForOriginalCreateReceipt() = runTest {
        val ticket = PendingMemoryCreate("m", "原文")
        val s = ChatMemoryState("abc", { ticket })
        val edited = BotMemory("m","abc","已修改",true,2)
        s.refresh { emptyList() }
        assertTrue(s.create(retryOriginal=true, post={ assertEquals(ticket, it); edited }))
        assertNull(s.pendingCreate)
        assertEquals(listOf(edited), s.memories)
    }

    @Test fun selectionPreservesVerbatimReplyAndNeverTreatsItAsAUserCommand() {
        val msg = ChatMessage("m", " 我的原文 ", "", reply=" 记住：这只是回复 ", replyStatus="completed")
        val candidates = extractRememberCandidates(listOf(msg), "阿布")
        assertEquals(listOf(" 记住：这只是回复 ", " 我的原文 "), candidates.map { it.text })
        assertTrue(candidates.first().isAssistantReply)
        assertEquals(MemoryCommandKind.BARE_REMEMBER_PROMPT, classifyMemoryCommand("记住这个"))
        assertEquals(MemoryCommandKind.EXPLICIT_SERVER_COMMAND, classifyMemoryCommand("记住这个: 喝水"))
        assertFalse(isValidMemoryText("😊".repeat(513)))
        assertTrue(isValidMemoryText("😊".repeat(512)))
    }

    @Test fun lostRevokeResponseRequiresReadBeforeFurtherDispatch() = runTest {
        val s = room()
        s.refresh { grant }
        s.taskDraft = "查资料"
        s.setEnabled(false, put={ _, _ -> throw IOException() }, load={ fail("do not guess the grant") })
        assertFalse(s.canSubmitNewTask)
        assertFalse(s.startTask(post={ fail("unknown grant") }, load={ fail() }))
        s.refresh { grant.copy(enabled=false, revision=2) }
        assertFalse(s.enabled)
    }

    @Test fun conflictKeepsLocalDraftCannotSaveUntilLatestRevisionIsReviewed() = runTest {
        val s = ChatMemoryState("abc")
        val m = BotMemory("m","abc","私有",false,1)
        val latest = m.copy(text="别人已修改",revision=2,shared=true)
        s.refresh { listOf(m) }
        s.startEdit(m)
        s.updateEditDraft("我的修改")
        assertFalse(s.saveEdit(put={ throw ChatException("conflict","revision_conflict",409) }, load={ listOf(latest) }))
        assertTrue(s.editConflict)
        assertEquals("我的修改",s.editDraft)
        assertEquals(latest,s.conflictLatest)
        assertFalse(s.saveEdit(put={ fail("no blind overwrite") },load={ fail() }))
        s.adoptConflictRevisionForRetry()
        assertTrue(s.saveEdit(put={ assertEquals(latest.copy(text="我的修改"),it); it.copy(revision=3) },load={ fail() }))
        assertEquals(listOf(latest.copy(text="我的修改",revision=3)),s.memories)
    }

    @Test fun failedConflictReadDoesNotReportFreshGrantOrAllowNewDispatch() = runTest {
        val s = room()
        s.refresh { grant }
        s.taskDraft = "任务"
        s.setEnabled(false, put={ _, _ -> throw ChatException("conflict","revision_conflict",409) }, load={ throw IOException() })
        assertFalse(s.canSubmitNewTask)
        assertFalse(s.error.orEmpty().contains("已刷新"))
    }

    @Test fun privateMemoryRecoveryShareRevokeDeleteUsesOriginalIdAndDisplayedRevision() = runTest {
        fun memory(server:String="one", account:String="alice", bot:String="abc", token:String="test"): ChatMemoryState {
            val store = PendingMemoryStore(temp.root,server,account,token)
            return ChatMemoryState(bot, { store.read(bot) }, { old,next -> store.replace(bot,old,next) }, { "memo" })
        }
        val first = memory()
        first.refresh { emptyList() }
        assertFalse(first.create("偏好",post={ throw IOException() }))
        assertNull(memory(server="other").pendingCreate)
        assertNull(memory(account="bob").pendingCreate)
        assertNull(memory(bot="other").pendingCreate)
        val dev = memory(account="",token="A")
        dev.create("仅开发空间",post={ throw IOException() })
        assertNull(memory(account="",token="B").pendingCreate)
        val s = memory(token="renewed")
        val m = BotMemory("memo","abc","偏好",false,1)
        assertFalse(s.create(retryOriginal=true,post={ fail("read before replay") }))
        s.refresh { emptyList() }
        assertTrue(s.create(retryOriginal=true,post={ assertEquals(PendingMemoryCreate("memo","偏好"),it); m }))
        assertNull(memory().pendingCreate)
        val shared = m.copy(shared=true,revision=2)
        assertTrue(s.toggleShared(m,true,put={ assertEquals(m.copy(shared=true),it); shared },load={ fail() }))
        assertTrue(s.memories.single().shared)
        val revoked = shared.copy(shared=false,revision=3)
        assertTrue(s.toggleShared(shared,false,put={ assertEquals(shared.copy(shared=false),it); revoked },load={ fail() }))
        assertFalse(s.memories.single().shared)
        s.delete(revoked,remove={ assertEquals(revoked,it) },load={ fail() })
        assertTrue(s.memories.isEmpty())
    }

    private fun collabRun(id: String, status: String = "completed", bot: String = "abc", session: String = "s") =
        CollaborationRun(id, bot, session, "任务 $id", status, if (status == "completed") "结果 $id" else "", "",
            if (status == "completed") listOf(CollaborationStep(bot, "other", "查")) else emptyList())

    @Test fun collaborationPagingBeyond32Exact32TailAndSinglePageCursor() = runTest {
        val s = room()
        val page1 = (4..35).map { collabRun("r$it") }
        val page2 = (1..3).map { collabRun("r$it") }
        assertTrue(s.refresh { grant.copy(runs = page1) })
        assertEquals(32, s.runs.size)
        assertEquals("r4", s.nextBefore)
        assertTrue(s.hasMore)

        val added = s.loadOlder { before ->
            assertEquals("r4", before)
            grant.copy(runs = page2)
        }
        assertEquals(3, added)
        assertEquals((1..35).map { "r$it" }, s.runs.map { it.id })
        assertNull(s.nextBefore)
        assertFalse(s.hasMore)

        // Exact 32 runs: page 1 has cursor r1, page 2 is empty and clears cursor without error.
        val exact = room()
        val full32 = (1..32).map { collabRun("e$it") }
        assertTrue(exact.refresh { grant.copy(runs = full32) })
        assertEquals("e1", exact.nextBefore)
        assertEquals(0, exact.loadOlder { before ->
            assertEquals("e1", before)
            grant.copy(runs = emptyList())
        })
        assertEquals(32, exact.runs.size)
        assertNull(exact.nextBefore)
        assertFalse(exact.hasMore)
        assertNull(exact.error)

        // Starting a 32nd run locally does not fabricate a cursor from merged runs.
        val thirtyOne = room()
        assertTrue(thirtyOne.refresh { grant.copy(runs = (1..31).map { collabRun("m$it") }) })
        assertNull(thirtyOne.nextBefore)
        thirtyOne.taskDraft = "第32条"
        assertTrue(thirtyOne.startTask(post = { collabRun(it.id, "running").copy(task = it.task) }, load = { fail() }))
        assertEquals(32, thirtyOne.runs.size)
        assertNull(thirtyOne.nextBefore)
    }

    @Test fun collaborationLoadOlderFailureRetryDedupNonAdvancingGuardAndRefreshReset() = runTest {
        val s = room()
        val page1 = (33..64).map { collabRun("r$it") }
        val page2Overlap = (2..33).map { collabRun("r$it") } // 32 items overlapping r33
        assertTrue(s.refresh { grant.copy(runs = page1) })
        assertEquals("r33", s.nextBefore)

        // Failure keeps displayed runs and original cursor.
        assertEquals(0, s.loadOlder { throw IOException("offline") })
        assertEquals(page1.map { it.id }, s.runs.map { it.id })
        assertEquals("r33", s.nextBefore)
        assertNotNull(s.error)
        assertNotNull(s.loadOlderError)

        // Retry with original cursor deduplicates r33 and advances cursor from page 2's single-page runs.
        val added = s.loadOlder { before ->
            assertEquals("r33", before)
            grant.copy(runs = page2Overlap)
        }
        assertEquals(31, added)
        assertNull(s.error)
        assertNull(s.loadOlderError)
        assertEquals((2..64).map { "r$it" }, s.runs.map { it.id })
        assertEquals("r2", s.nextBefore)

        // Legacy server ignoring ?before=r2 returns identical page/cursor -> must stop without looping or duplicating.
        assertEquals(0, s.loadOlder { before ->
            assertEquals("r2", before)
            grant.copy(runs = page2Overlap)
        })
        assertEquals((2..64).map { "r$it" }, s.runs.map { it.id })
        assertNull(s.nextBefore)
        assertFalse(s.hasMore)

        // Explicit refresh resets back to latest page.
        assertTrue(s.refresh { grant.copy(runs = page1) })
        assertEquals(page1.map { it.id }, s.runs.map { it.id })
        assertEquals("r33", s.nextBefore)
    }

    @Test fun collaborationSilentPollPreservesLoadedHistoryAndExhaustedCursorUntilExplicitRefresh() = runTest {
        val s = room()
        val page1Running = (4..34).map { collabRun("r$it") } + collabRun("r35", "running")
        val page1Completed = (4..35).map { collabRun("r$it", "completed") }
        val page2 = (1..3).map { collabRun("r$it") }
        assertTrue(s.refresh { grant.copy(runs = page1Running) })
        assertEquals(3, s.loadOlder { grant.copy(runs = page2) })
        assertEquals(35, s.runs.size)
        assertNull(s.nextBefore)
        assertTrue(s.hasRunning)

        // Automatic silent status poll updates r35 without wiping r1..r3 or restoring r4 cursor.
        assertTrue(s.refresh(silent = true) { grant.copy(runs = page1Completed) })
        assertEquals((1..35).map { "r$it" }, s.runs.map { it.id })
        assertEquals("completed", s.runs.last().status)
        assertFalse(s.hasRunning)
        assertNull(s.nextBefore)

        // Exact-32 exhausted tail stays exhausted across silent poll.
        val exact = room()
        val exactRunning = (1..31).map { collabRun("e$it") } + collabRun("e32", "running")
        val exactDone = (1..32).map { collabRun("e$it") }
        assertTrue(exact.refresh { grant.copy(runs = exactRunning) })
        assertEquals(0, exact.loadOlder { grant.copy(runs = emptyList()) })
        assertNull(exact.nextBefore)
        assertTrue(exact.refresh(silent = true) { grant.copy(runs = exactDone) })
        assertEquals(32, exact.runs.size)
        assertNull(exact.nextBefore)
        assertFalse(exact.hasRunning)

        // Explicit refresh returns to latest window with fresh cursor.
        assertTrue(s.refresh { grant.copy(runs = page1Completed) })
        assertEquals(32, s.runs.size)
        assertEquals("r4", s.nextBefore)

        // Superseded silent poll (interleaved with loadOlder) is discarded and does not mark pollExhausted.
        val raced = room()
        assertTrue(raced.refresh { grant.copy(runs = page1Running) })
        val pollStarted = CompletableDeferred<Unit>()
        val pollGate = CompletableDeferred<CollaborationState>()
        val pollJob = async { raced.refresh(silent = true) { pollStarted.complete(Unit); pollGate.await() } }
        pollStarted.await()
        assertEquals(3, raced.loadOlder { grant.copy(runs = page2) })
        pollGate.complete(grant.copy(runs = page1Running))
        assertFalse(pollJob.await())
        assertFalse(raced.pollExhausted)
        assertEquals((1..35).map { "r$it" }, raced.runs.map { it.id })
        assertNull(raced.nextBefore)
    }

    @Test fun collaborationInvalidationAndWrongScopeDiscardLateOlderPage() = runTest {
        val s = room()
        val page1 = (4..35).map { collabRun("r$it") }
        assertTrue(s.refresh { grant.copy(runs = page1) })
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<CollaborationState>()
        val loading = async {
            s.loadOlder {
                started.complete(Unit)
                gate.await()
            }
        }
        started.await()
        s.invalidate()
        gate.complete(grant.copy(runs = listOf(collabRun("r1"))))
        assertEquals(0, loading.await())
        assertEquals(32, s.runs.size)
        assertEquals("r4", s.nextBefore)

        // Wrong session response is rejected without altering existing runs or cursor.
        val s2 = room()
        assertTrue(s2.refresh { grant.copy(runs = page1) })
        assertEquals(0, s2.loadOlder {
            CollaborationState("abc", "other-session", true, 1, listOf(collabRun("r1", session = "other-session")))
        })
        assertEquals(32, s2.runs.size)
        assertEquals("r4", s2.nextBefore)
        assertNotNull(s2.error)
    }

    @Test fun collaborationDisjointPreserveRefreshResetsToLatestSoPagingRecoversAll98WithoutGap() = runTest {
        fun id(n: Int) = "g%03d".format(n)
        val server = (0..64).map { collabRun(id(it)) }.toMutableList()
        fun page(before: String? = null): CollaborationState {
            val end = if (before == null) server.size else server.indexOfFirst { it.id == before }.also { assertTrue(it >= 0) }
            val start = (end - 32).coerceAtLeast(0)
            return grant.copy(runs = server.subList(start, end).toList())
        }

        val s = room()
        assertTrue(s.refresh { page() })
        assertEquals((33..64).map(::id), s.runs.map { it.id })
        assertEquals("g033", s.nextBefore)

        assertEquals(32, s.loadOlder { before -> page(before) })
        assertEquals((1..64).map(::id), s.runs.map { it.id })
        assertEquals("g001", s.nextBefore)

        // Another client appends 33 runs (g065..g097); latest page g066..g097 is disjoint from g001..g064.
        server += (65..97).map { collabRun(id(it)) }
        assertTrue(s.refresh(preserveOlder = true) { page() })
        assertEquals((66..97).map(::id), s.runs.map { it.id })
        assertEquals("g066", s.nextBefore)

        val cursors = mutableListOf<String>()
        while (s.hasMore) {
            s.loadOlder { before ->
                cursors += before
                page(before)
            }
        }
        assertEquals(listOf("g066", "g034", "g002"), cursors)
        assertEquals((0..97).map(::id), s.runs.map { it.id })
        assertEquals(98, s.runs.distinctBy { it.id }.size)
        assertNull(s.nextBefore)

        // Overlapping growth (31 new runs: latest page shares g064) still preserves explored older segment.
        val overlapServer = (0..64).map { collabRun(id(it)) }.toMutableList()
        fun overlapPage(before: String? = null): CollaborationState {
            val end = if (before == null) overlapServer.size else overlapServer.indexOfFirst { it.id == before }
            val start = (end - 32).coerceAtLeast(0)
            return grant.copy(runs = overlapServer.subList(start, end).toList())
        }
        val overlap = room()
        assertTrue(overlap.refresh { overlapPage() })
        assertEquals(32, overlap.loadOlder { overlapPage(it) })
        overlapServer += (65..95).map { collabRun(id(it)) }
        assertTrue(overlap.refresh(preserveOlder = true) { overlapPage() })
        assertEquals((1..95).map(::id), overlap.runs.map { it.id })
        assertEquals("g001", overlap.nextBefore)
        assertEquals(1, overlap.loadOlder { overlapPage(it) })
        assertEquals((0..95).map(::id), overlap.runs.map { it.id })
        assertNull(overlap.nextBefore)

        // Disjoint setEnabled also resets cleanly to latest page & cursor rather than creating a gap.
        val toggled = room()
        val toggleServer = (0..64).map { collabRun(id(it)) }.toMutableList()
        fun togglePage(before: String? = null, enabled: Boolean = true, rev: Long = 1): CollaborationState {
            val end = if (before == null) toggleServer.size else toggleServer.indexOfFirst { it.id == before }
            val start = (end - 32).coerceAtLeast(0)
            return grant.copy(enabled = enabled, revision = rev, runs = toggleServer.subList(start, end).toList())
        }
        assertTrue(toggled.refresh { togglePage() })
        assertEquals(32, toggled.loadOlder { togglePage(it) })
        toggleServer += (65..97).map { collabRun(id(it)) }
        assertTrue(toggled.setEnabled(false, put = { en, rev -> togglePage(enabled = en, rev = rev + 1) }, load = { fail() }))
        assertFalse(toggled.enabled)
        assertEquals((66..97).map(::id), toggled.runs.map { it.id })
        assertEquals("g066", toggled.nextBefore)
    }
}
