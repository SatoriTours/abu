package local.abu

import kotlinx.coroutines.test.runTest
import local.abu.data.ChatHistory
import local.abu.data.ChatException
import local.abu.data.ChatMessage
import local.abu.ui.ChatSession
import local.abu.ui.model.*
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class ChatMemoryCommandSendTest {
    @get:Rule val temp = TemporaryFolder()
    private val drafts = InMemoryDraftStorage()
    private fun store() = PendingSendStore(temp.root, "server", "member", "token")
    private fun open() = ChatSession("token", drafts, store()).forBot("abu")
    private val symbol = "🌿"

    @Test fun trimsLikeGoAndCountsTheCommandBodyNotThePrefixOrUtf16Units() {
        for (prefix in listOf("记住：","记住:","记住这个：","记住这个:")) {
            val good = "\u0085$prefix\u00a0" + symbol.repeat(512) + "\u3000"
            assertEquals(good, sendableChatText(good, false))
            assertNull(sendableChatText(good + symbol, false))
            assertNull(sendableChatText("$prefix\u0085\u3000", false))
            assertEquals(MemoryCommandKind.EXPLICIT_SERVER_COMMAND, classifyMemoryCommand("$prefix "))
        }
        val body = symbol.repeat(513)
        for (plain in listOf("请记住：$body", "记住 ：$body", "记住这个词:$body", "\u001c记住：$body")) {
            assertEquals(plain, sendableChatText(plain, false))
            assertEquals(MemoryCommandKind.NONE, classifyMemoryCommand(plain))
        }
        assertNull(sendableChatText("\u0085", false))
        assertNull(sendableChatText("bad\uD83D", false))
        assertEquals(MemoryCommandKind.BARE_REMEMBER_PROMPT, classifyMemoryCommand("记住这个"))
    }

    @Test fun oversizedCommandIsRejectedBeforeSavingAnyTicketAndEditingUnlocksComposer() = runTest {
        val s = open()
        val text = "记住：" + symbol.repeat(513)
        s.draft = text
        s.submit(false, { fail("no POST for invalid command") }, { fail() })
        assertContains(s.error.orEmpty(),"512")
        assertNull(open().pending)
        assertEquals(text, open().draft)
        s.draft = "下一条"
        s.submit(false, { ChatMessage(it.id,it.text,"") }, { fail() })
        assertEquals("下一条",s.messages.single().content)
    }

    @Test fun definiteMemoryLimitLeavesOriginalDraftAndNoDurableTicket() = runTest {
        val s = open()
        s.draft = "记住：喝水"
        s.submit(false, { throw ChatException("full","memory_limit",409) }, { fail() })
        assertNotNull(s.error)
        assertEquals("记住：喝水",open().draft)
        assertNull(open().pending)
    }

    @Test fun definitiveRejectionOnManualRetryOfLegacyTicketKeepsNewDraft() = runTest {
        val old = PendingSend("legacy", "记住：" + "甲".repeat(513), "old")
        store().replace("abu","default",null,old)
        val s = open()
        s.draft = "修改后的草稿"
        s.submit(true, { assertEquals(old,it); throw ChatException("invalid","invalid_memory",400) }, { fail() })
        assertNull(open().pending)
        assertEquals("修改后的草稿",open().draft)
    }

    @Test fun onlyExactSendStageCodeStatusAndCommandCanClearTicket() = runTest {
        for ((i, failure) in listOf(ChatException("storage","storage_failed",500),
            ChatException("lost","connection_failed"),ChatException("mismatch","invalid_memory",500),
            ChatException("unrelated","id_conflict",409),ChatException("mismatch","memory_limit",400),
            ChatException("not a command","memory_limit",409)).withIndex()) {
            val s = open()
            s.draft = if (i == 5) "普通文字" else "记住：x"
            assertFailsWith<ChatException> { s.submit(false, { throw failure }, { fail() }) }
            assertEquals(assertNotNull(s.pending), open().pending)
            s.forgetPending()
        }
        val s = open()
        s.refreshHistory { ChatHistory(s.messages, modelConfigured = true, sessionId = s.sessionId) }
        s.draft = "记住：x"
        val other = PendingSend("next","新任务","rev2")
        assertFailsWith<ChatException> {
            s.submit(false, { ChatMessage(it.id,it.text,"") }, {
                store().replace("abu","default",null,other)
                throw ChatException("reply failure","memory_limit",409)
            })
        }
        assertEquals(other,open().pending)
        assertEquals("记住：x",s.messages.single().content)
    }
}
