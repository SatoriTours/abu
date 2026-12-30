package local.abu

import java.io.File
import java.io.IOException
import kotlinx.coroutines.test.runTest
import local.abu.data.ChatHistory
import local.abu.data.ChatMessage
import local.abu.ui.ChatSession
import local.abu.ui.model.ChatDraft
import local.abu.ui.model.InMemoryDraftStorage
import local.abu.ui.model.PendingSendStore
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class PendingChatSendTest {
    @get:Rule val temp = TemporaryFolder()
    private fun session(server: String = "https://one", account: String = "alice", token: String = "token-A",
                        root: File = temp.root) =
        ChatSession(token, pendingStore = PendingSendStore(root, server, account, token))

    @Test fun receiptLostThenReopenedRetryOnlySubmitsOriginalAndNeverStartsModel() = runTest {
        val state = session().forSession("bot", "s")
        state.draft = " 第一行\n第二行 "
        var postCount = 0
        var originalId = ""
        assertFailsWith<IOException> {
            state.submit(false, { ticket ->
                postCount++
                originalId = ticket.id
                assertEquals(ticket, session().forSession("bot", "s").pending)
                throw IOException("lost receipt")
            }, { fail("no reply without receipt") })
        }
        val recovered = session(token = "renewed").forSession("bot", "s")
        assertEquals(originalId, recovered.pending?.id)
        recovered.draft = "下一条"
        recovered.submit(false, { fail("must not replace unresolved send") }, { fail() })
        recovered.refreshHistory { ChatHistory(emptyList(), true, sessionId = "s") }
        assertEquals(originalId, recovered.pending?.id)
        recovered.submit(true, { ticket ->
            postCount++
            assertEquals(originalId, ticket.id)
            assertEquals(" 第一行\n第二行 ", ticket.text)
            ChatMessage(ticket.id, ticket.text, "", botId = "bot", sessionId = "s")
        }, { fail("retry is save-only even with configured model") })
        assertEquals(2, postCount)
        assertEquals("下一条", recovered.draft)
        assertNull(session().forSession("bot", "s").pending)
    }

    @Test fun uncertainPostKeepsOriginalRoutingAcrossReopen() = runTest {
        val state = session().forSession("bot", "s")
        state.draft = "question"
        assertFailsWith<IOException> {
            state.submit(false, { throw IOException("unconfirmed") }, { fail() }, routingRevision = "before")
        }
        val recovered = session().forSession("bot", "s")
        assertEquals("before", recovered.pending?.routingRevision)
        recovered.draft = "keep this draft"
        recovered.submit(true, { ticket ->
            assertEquals("before", ticket.routingRevision)
            throw local.abu.data.ChatException("model changed", "session_model_changed", 409)
        }, { fail("stale request must not call a model") }, routingRevision = "after")
        assertNull(recovered.pending)
        assertEquals("keep this draft", recovered.draft)
    }

    @Test fun scopeAndReceiptMustMatchBeforeClearing() = runTest {
        val state = session().forSession("bot", "s")
        state.draft = "original"
        assertFails { state.submit(false, { ChatMessage(it.id, it.text, "", botId = "bot", sessionId = "other") }, { fail() }) }
        val pending = assertNotNull(state.pending)
        assertNull(session(account = "bob").forSession("bot", "s").pending)
        assertNull(session(server = "https://two").forSession("bot", "s").pending)
        assertNull(session().forSession("bot", "other").pending)
        assertNull(session().forSession("other", "s").pending)
        assertNull(session(account = "").forSession("bot", "s").pending)
        state.refreshHistory { ChatHistory(listOf(ChatMessage(pending.id, "edited", "", botId = "bot", sessionId = "s")), true, "s") }
        assertEquals(pending, state.pending)
        state.prependOlderHistory(ChatHistory(listOf(ChatMessage(pending.id, pending.text, "", botId = "bot", sessionId = "s")), true, "s"))
        assertNull(session().forSession("bot", "s").pending)
    }

    @Test fun unconfirmedBodyIsNotExposedThroughComposerIfSwitchCleanupWasInterrupted() = runTest {
        val shared = InMemoryDraftStorage()
        fun state(user: String) = ChatSession("token", shared, PendingSendStore(temp.root, "server", user, "token")).forBot("bot")
        val alice = state("alice")
        alice.draft = "private"
        assertFailsWith<IOException> { alice.submit(false, { throw IOException() }, { fail() }) }
        assertNull(state("bob").pending)
        assertEquals("", state("bob").draft)
        assertEquals("private", state("alice").draft)
    }

    @Test fun devTokenIsNotStoredAndDoesNotShareRecordsWithAnotherToken() = runTest {
        val state = session(account = "").forBot("bot")
        state.draft = "body"
        assertFailsWith<IOException> { state.submit(false, { throw IOException() }, { fail() }) }
        assertNotNull(session(account = "").forBot("bot").pending)
        assertNull(session(account = "", token = "other").forBot("bot").pending)
        for (file in temp.root.walk()) {
            assertFalse("token-A" in file.path)
            if (file.isFile) assertFalse("token-A" in file.readBytes().decodeToString())
        }
    }

    @Test fun editingBackToIdenticalTextCreatesANewDraftEvenAcrossReopen() = runTest {
        val drafts = InMemoryDraftStorage()
        fun reopen() = ChatSession("token", drafts, PendingSendStore(temp.root, "server", "alice", "token")).forBot("bot")
        val state = reopen()
        state.draft = "再发一次"
        assertFailsWith<IOException> { state.submit(false, { throw IOException() }, { fail() }) }
        state.draft = "别的草稿"
        state.draft = "再发一次"
        val recovered = reopen()
        val pending = assertNotNull(recovered.pending)
        recovered.refreshHistory {
            ChatHistory(listOf(ChatMessage(pending.id, pending.text, "", botId = "bot")), true)
        }
        assertNull(reopen().pending)
        assertEquals("再发一次", reopen().draft)
    }

    @Test fun firstConfirmedPostStartsOneReplyAndReleasesOnlyThatDraft() = runTest {
        val state = session().forBot("bot")
        state.refreshHistory { ChatHistory(state.messages, modelConfigured = true, sessionId = state.sessionId) }
        state.draft = "question"
        val ids = mutableListOf<String>()
        state.submit(false, { ChatMessage(it.id, it.text, "", botId = "bot") }, { ids += it })
        assertEquals(listOf(state.messages.single().id), ids)
        assertNull(state.pending)
        assertEquals("", state.draft)
    }

    @Test fun staleScreenCannotResubmitOrForgetAnotherSend() = runTest {
        val first = session().forBot("bot")
        first.draft = "first"
        assertFailsWith<IOException> { first.submit(false, { throw IOException() }, { fail() }) }
        val stale = session().forBot("bot")
        first.forgetPending()
        first.draft = "second"
        assertFailsWith<IOException> { first.submit(false, { throw IOException() }, { fail() }) }
        stale.forgetPending()
        assertTrue(stale.pendingStorageUnavailable)
        assertEquals("second", session().forBot("bot").pending?.text)
        stale.restorePending()
        first.forgetPending()
        stale.submit(true, { fail("no POST for a forgotten record") }, { fail() })
        assertNull(stale.pending)
    }

    @Test fun legacyDraftCanOnlyBeAdoptedByRestoredOwnerAndDeletionIsScoped() = runTest {
        val drafts = InMemoryDraftStorage()
        drafts.save("bot", "s", ChatDraft("legacy"))
        fun login(user: String, restored: Boolean) =
            ChatSession("token", drafts, PendingSendStore(temp.root, "url", user, "token"), restored)
        assertEquals("", login("bob", false).forSession("bot", "s").draft)
        val alice = login("alice", true)
        assertEquals("legacy", alice.forSession("bot", "s").draft)
        assertEquals("", drafts.load("bot", "s").text)
        for ((bot, id) in listOf("bot" to "s", "bot" to "other", "other" to "s")) {
            val state = alice.forSession(bot, id)
            state.draft = "unconfirmed"
            assertFailsWith<IOException> { state.submit(false, { throw IOException() }, { fail() }) }
        }
        alice.removeSession("bot", "s")
        assertNull(login("alice", true).forSession("bot", "s").pending)
        assertNotNull(login("alice", true).forSession("bot", "other").pending)
        alice.removeBot("bot")
        assertNull(login("alice", true).forSession("bot", "other").pending)
        assertNotNull(login("alice", true).forSession("other", "s").pending)
    }

    @Test fun unavailableStoragePreventsPost() = runTest {
        val state = session(root = temp.newFile()).forBot("bot")
        state.draft = "must survive"
        var posts = 0
        runCatching { state.submit(false, { posts++; error("unexpected post") }, { fail() }) }
        assertEquals(0, posts)
        assertEquals("must survive", state.draft)
    }
}
