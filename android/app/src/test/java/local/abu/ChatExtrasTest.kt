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
}
