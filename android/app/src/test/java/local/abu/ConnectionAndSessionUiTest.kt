package local.abu

import androidx.compose.runtime.derivedStateOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import local.abu.data.AppCatalogEntry
import local.abu.data.ChatClient
import local.abu.data.ChatException
import local.abu.data.ChatHistory
import local.abu.data.ChatMessage
import local.abu.data.ChatSessionInfo
import local.abu.data.DEFAULT_SERVER_BASE_URL
import local.abu.data.DEFAULT_SESSION_ID
import local.abu.data.GeneratedSnapshot
import local.abu.data.parseGeneratedDocument
import local.abu.miniapps.GeneratedCache
import local.abu.miniapps.GeneratedJournal
import local.abu.miniapps.GeneratedTimed
import local.abu.miniapps.TodoCache
import local.abu.miniapps.todoIdentity
import local.abu.ui.ChatSession
import local.abu.ui.ChatState
import local.abu.ui.model.ConnectionApplyResult
import local.abu.ui.model.ConnectionPreference
import local.abu.ui.model.InMemoryConnectionStorage
import local.abu.ui.model.InMemoryDraftStorage
import local.abu.ui.model.PendingSend
import local.abu.ui.model.PendingSendStore
import local.abu.ui.model.StoredConnection
import local.abu.ui.model.serverScopedCacheDir
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class ConnectionAndSessionUiTest {
    private val validToken = "a".repeat(32)

    @Test
    fun connectionPreferenceEnforcesCleartextPolicyPersistsAndClears() {
        val storage = InMemoryConnectionStorage()
        val releasePref = ConnectionPreference(storage, allowCleartext = false)
        assertEquals("", releasePref.serverUrl)
        assertEquals("", releasePref.token)

        val rejected = releasePref.apply("http://127.0.0.1:8080", validToken)
        assertTrue(rejected is ConnectionApplyResult.Invalid)
        assertEquals("", releasePref.token)

        val shortToken = releasePref.apply("https://abu.example.com:8443/", "too-short")
        assertTrue(shortToken is ConnectionApplyResult.Invalid)

        val applied = releasePref.apply("https://abu.example.com:8443/", "  $validToken  ")
        assertTrue(applied is ConnectionApplyResult.Applied)
        assertEquals("https://abu.example.com:8443", releasePref.serverUrl)
        assertEquals(validToken, releasePref.token)
        assertTrue(releasePref.persisted)

        // Reopening restores the saved URL and token automatically.
        val reopened = ConnectionPreference(storage, allowCleartext = false)
        assertEquals("https://abu.example.com:8443", reopened.serverUrl)
        assertEquals(validToken, reopened.token)
        assertTrue(reopened.persisted)

        reopened.clearToken()
        assertEquals("", reopened.token)
        assertFalse(reopened.persisted)
        assertEquals("", ConnectionPreference(storage, allowCleartext = false).token)

        // Debug allows cleartext HTTP and defaults to loopback.
        val debugPref = ConnectionPreference(InMemoryConnectionStorage(), allowCleartext = true)
        assertEquals(DEFAULT_SERVER_BASE_URL, debugPref.serverUrl)
        assertTrue(debugPref.apply("http://192.168.1.5:8080/", validToken) is ConnectionApplyResult.Applied)
        assertEquals("http://192.168.1.5:8080", debugPref.serverUrl)

        // Stored HTTP URL is ignored if opened in release mode.
        val releaseRejectsStoredHttp = ConnectionPreference(
            InMemoryConnectionStorage(StoredConnection("http://127.0.0.1:8080", validToken)),
            allowCleartext = false,
        )
        assertEquals("", releaseRejectsStoredHttp.serverUrl)
        assertEquals("", releaseRejectsStoredHttp.token)
    }

    @Test
    fun draftStoragePersistsPerBotAndSessionAndClearsOnRemoval() {
        val drafts = InMemoryDraftStorage()
        val firstSession = ChatSession(validToken, drafts)
        firstSession.forSession("abu", DEFAULT_SESSION_ID).draft = "默认草稿"
        firstSession.forSession("abu", "s2").draft = "会话二草稿"
        firstSession.forSession("leaf", DEFAULT_SESSION_ID).draft = "小叶草稿"

        // Reopening with the same draft store restores each session's draft cleanly.
        val reopened = ChatSession(validToken, drafts)
        assertEquals("默认草稿", reopened.forSession("abu", DEFAULT_SESSION_ID).draft)
        assertEquals("会话二草稿", reopened.forSession("abu", "s2").draft)
        assertEquals("小叶草稿", reopened.forSession("leaf", DEFAULT_SESSION_ID).draft)

        reopened.removeSession("abu", "s2")
        assertEquals("", drafts.load("abu", "s2").text)
        assertEquals("默认草稿", drafts.load("abu", DEFAULT_SESSION_ID).text)

        reopened.removeBot("abu")
        assertEquals("", drafts.load("abu", DEFAULT_SESSION_ID).text)
        assertEquals("小叶草稿", drafts.load("leaf", DEFAULT_SESSION_ID).text)
    }

    @Test
    fun chatSessionTracksActiveSessionAndSearchesAcrossLoadedSessions() {
        val session = ChatSession(validToken)
        session.setSessions(
            "abu",
            listOf(
                ChatSessionInfo(DEFAULT_SESSION_ID, "abu", "默认对话", "", ""),
                ChatSessionInfo("s2", "abu", "工作计划", "", ""),
            ),
        )
        assertEquals(DEFAULT_SESSION_ID, session.activeSessionId("abu"))
        session.forSession("abu", DEFAULT_SESSION_ID).update(
            ChatMessage("m1", "默认会话消息", "2026-11-24T08:00:00Z", botId = "abu", sessionId = DEFAULT_SESSION_ID),
        )
        session.selectSession("abu", "s2")
        assertEquals("s2", session.activeSessionId("abu"))
        session.forBot("abu").update(
            ChatMessage("m2", "工作会话消息", "2026-11-24T09:00:00Z", botId = "abu", sessionId = "s2"),
        )
        assertEquals("默认会话消息", session.findLoadedSnippet("abu", "默认"))
        assertEquals("工作会话消息", session.findLoadedSnippet("abu", "会话"))
        val result = derivedStateOf { session.findLoadedSnippet("abu", "会话") }
        assertEquals("工作会话消息", result.value)
        session.selectSession("abu", DEFAULT_SESSION_ID)
        assertEquals("默认会话消息", result.value)
        session.selectSession("abu", "s2")
        assertEquals("工作会话消息", result.value)

        // Deleting the active session falls back to default.
        session.removeSession("abu", "s2")
        assertEquals("默认会话消息", result.value)
        assertNull(session.findLoadedSnippet("abu", "工作"))
        assertEquals(DEFAULT_SESSION_ID, session.activeSessionId("abu"))
        assertEquals(listOf(DEFAULT_SESSION_ID), session.sessionsForBot("abu").map { it.id })
    }

    @Test
    fun liveSearchTracksLoadedHistoryAndStopsReadingAfterFirstMatch() {
        val session = ChatSession(validToken)
        val current = session.forBot("abu")
        val earlier = session.forSession("abu", "s2")
        val result = derivedStateOf { session.findLoadedSnippet("abu", "A B") }
        assertNull(result.value)
        val match = ChatMessage("m", "内容 a b", "", reply = "回复 A\n  B", materialName = "a b.pdf")
        earlier.messages = listOf(match)
        assertEquals("回复 A B", result.value)
        val later = session.forSession("abu", "s3")
        later.messages = listOf(match.copy(reply = ""))
        assertEquals("内容 a b", result.value)
        current.messages = listOf(match.copy(content = "", reply = ""))
        assertEquals("a b.pdf", result.value)
        var reads = 0
        earlier.messages = object : AbstractList<ChatMessage>() {
            override val size = 1000
            override fun get(index: Int): ChatMessage {
                reads++
                return match
            }
        }
        reads = 0 // Setting snapshot state may compare the old and new lists.
        assertEquals("a b.pdf", session.findLoadedSnippet("abu", "a b"))
        assertEquals(0, reads)
        current.messages = emptyList()
        assertEquals("内容 a b", result.value)
        assertEquals(0, reads)
        assertNull(session.findLoadedSnippet("abu", "不存在"))
        assertEquals(1000, reads)
        session.removeSession("abu", "s2")
        session.removeSession("abu", "s3")
        session.forBot("leaf").messages = listOf(match)
        assertNull(result.value)
        assertNull(ChatSession("another").findLoadedSnippet("leaf", "a b"))
    }

    @Test
    fun onlyCompleteDirectoryRetiresMissingHistoriesAndKeepsLocalWork() = runTest {
        val root = createTempDirectory("abu-session-directory").toFile()
        try {
            val store = PendingSendStore(root, "server", "member", validToken)
            val pending = PendingSend("ticket", "待确认")
            store.replace("abu", "gone", null, pending)
            val owner = ChatSession(validToken, pendingStore = store)
            val home = ChatSessionInfo(DEFAULT_SESSION_ID, "abu", "默认", "", "")
            val gone = home.copy(id = "gone")
            val old = owner.forSession("abu", gone.id)
            old.draft = "留存草稿"
            old.update(ChatMessage("old", "已删正文", "", sessionId = gone.id))
            val other = owner.forSession("leaf", gone.id)
            other.update(ChatMessage("other", "另一角色", "", botId = "leaf", sessionId = gone.id))
            val hit = derivedStateOf { owner.findLoadedSnippet("abu", "已删") }
            assertEquals("已删正文", hit.value)
            owner.upsertSession("abu", home)
            assertEquals("已删正文", hit.value)
            HttpClient(MockEngine { respond("{}", HttpStatusCode.ServiceUnavailable) }).use { http ->
                assertFailsWith<ChatException> { owner.refreshDirectory("abu", ChatClient(http)) }
            }
            assertEquals("已删正文", hit.value)
            owner.setSessions("abu", listOf(home))
            assertNull(hit.value)
            assertFalse(old.syncIdle)
            assertEquals("另一角色", owner.findLoadedSnippet("leaf", "角色"))
            owner.setSessions("abu", listOf(home, gone))
            val replacement = owner.forSession("abu", gone.id)
            assertNotSame(old, replacement)
            assertTrue(replacement.messages.isEmpty())
            assertEquals("留存草稿", replacement.draft)
            assertEquals(pending, replacement.pending)
            assertNull(hit.value)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun deletingActiveSessionRemotelyFallsBackAndRejectsLateHistory() = runTest {
        val owner = ChatSession(validToken)
        val home = ChatSessionInfo(DEFAULT_SESSION_ID, "abu", "默认", "", "")
        owner.setSessions("abu", listOf(home, home.copy(id = "gone")))
        val retained = owner.forBot("abu")
        retained.update(ChatMessage("home", "默认正文", ""))
        owner.selectSession("abu", "gone")
        val old = owner.forBot("abu")
        old.update(ChatMessage("old", "失效正文", "", sessionId = "gone"))
        val result = derivedStateOf { owner.findLoadedSnippet("abu", "正文") }
        assertEquals("失效正文", result.value)
        assertFalse(old.refreshHistory {
            owner.setSessions("abu", listOf(home))
            ChatHistory(listOf(ChatMessage("late", "迟到正文", "", sessionId = "gone")), true, "gone")
        })
        assertSame(retained, owner.forBot("abu"))
        assertEquals("默认正文", result.value)
        assertNull(owner.findLoadedSnippet("abu", "失效"))
        assertNull(owner.findLoadedSnippet("abu", "迟到"))
    }

    @Test
    fun loadOlderHistoryPrependsDeduplicatedMessagesAndUpdatesCursor() = runTest {
        val state = ChatState(botId = "abu", sessionId = "s1")
        state.refreshHistory {
            ChatHistory(
                messages = listOf(
                    ChatMessage("m3", "第三条", "2026-11-24T09:00:00Z", botId = "abu", sessionId = "s1"),
                    ChatMessage("m4", "第四条", "2026-11-24T10:00:00Z", botId = "abu", sessionId = "s1"),
                ),
                modelConfigured = true,
                sessionId = "s1",
                hasMore = true,
                nextBefore = "m3",
            )
        }
        assertTrue(state.hasMore)
        assertEquals("m3", state.nextBefore)

        val added = state.loadOlderHistory { before ->
            assertEquals("m3", before)
            ChatHistory(
                messages = listOf(
                    ChatMessage("m1", "第一条", "2026-11-24T07:00:00Z", botId = "abu", sessionId = "s1"),
                    ChatMessage("m2", "第二条", "2026-11-24T08:00:00Z", botId = "abu", sessionId = "s1"),
                    ChatMessage("m3", "重复项应去重", "2026-11-24T09:00:00Z", botId = "abu", sessionId = "s1"),
                ),
                modelConfigured = true,
                sessionId = "s1",
                hasMore = false,
                nextBefore = null,
            )
        }
        assertEquals(2, added)
        assertEquals(listOf("m1", "m2", "m3", "m4"), state.messages.map { it.id })
        assertFalse(state.hasMore)
        assertNull(state.nextBefore)
    }

    @Test
    fun miniAppCachesAreIsolatedAcrossServersEvenWithTheSameToken() {
        val root = createTempDirectory("abu-server-cache").toFile()
        try {
            val serverA = DEFAULT_SERVER_BASE_URL
            val serverB = "https://server-b.example:8443"
            val serverC = "https://server-c.example:8443"

            val todoDirA = serverScopedCacheDir(root, "miniapps", serverA)
            val todoDirB = serverScopedCacheDir(root, "miniapps", serverB)
            val todoDirBUpper = serverScopedCacheDir(root, "miniapps", "HTTPS://SERVER-B.EXAMPLE:8443/")
            val todoDirC = serverScopedCacheDir(root, "miniapps", serverC)
            val todoDirEmpty = serverScopedCacheDir(root, "miniapps", "")

            assertEquals(root.resolve("miniapps"), todoDirA)
            assertEquals(todoDirB, todoDirBUpper)
            assertNotEquals(todoDirA, todoDirB)
            assertNotEquals(todoDirB, todoDirC)
            assertNotEquals(todoDirA, todoDirEmpty)

            val identity = todoIdentity(validToken)
            val cacheA = TodoCache(todoDirA)
            val cacheB = TodoCache(todoDirB)
            val catalogA = AppCatalogEntry("personal-todo", "个人待办", "v3", listOf("v3"))
            cacheA.saveCatalog(identity, catalogA)

            // Same token on server B must not see server A's cached catalog.
            assertEquals(catalogA, cacheA.catalog(identity))
            assertNull(cacheB.catalog(identity))

            val genDirA = serverScopedCacheDir(root, "generated-miniapps", serverA)
            val genDirB = serverScopedCacheDir(root, "generated-miniapps", serverB)
            assertNotEquals(genDirA, genDirB)
            val genCacheA = GeneratedCache(genDirA)
            val genCacheB = GeneratedCache(genDirB)
            val journalA = GeneratedJournal(
                timed = GeneratedTimed(
                    GeneratedSnapshot(1, parseGeneratedDocument("""{"server":"A"}""")),
                    1_700_000_000_000L,
                ),
            )
            genCacheA.storeJournal(identity, "gen-app-a", journalA)

            // Same token on server B must not see server A's cached generated app offline snapshot.
            assertEquals(journalA, genCacheA.journal(identity, "gen-app-a"))
            assertNull(genCacheB.journal(identity, "gen-app-a").timed)
        } finally {
            root.deleteRecursively()
        }
    }
}
