package local.abu

import local.abu.data.ChatSessionInfo
import local.abu.ui.components.filterHistorySessions
import local.abu.ui.components.historyEmptyMessage
import local.abu.ui.components.sessionTitleError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatHistoryFilterTest {
    private fun session(
        id: String,
        title: String,
        archived: Boolean = false,
        favorite: Boolean = false,
        pinned: Boolean = false,
    ) = ChatSessionInfo(
        id = id,
        botId = "abu",
        title = title,
        createdAt = "2026-12-30T00:00:00Z",
        updatedAt = "2026-12-30T00:00:00Z",
        pinned = pinned,
        favorite = favorite,
        archived = archived,
    )

    private val sessions = listOf(
        session("fav-archived", "Alpha 归档收藏", archived = true, favorite = true),
        session("fav-archived-pinned", "Beta 归档收藏", archived = true, favorite = true, pinned = true),
        session("plain-archived-pinned", "Alpha 归档普通", archived = true, pinned = true),
        session("plain-archived", "Gamma 归档普通", archived = true),
        session("fav-active", "Alpha 当前收藏", favorite = true),
        session("plain-active", "Alpha 当前普通"),
    )

    @Test
    fun searchTrimsQueryAndMatchesTitleIgnoringCase() {
        assertEquals(
            listOf("fav-active", "plain-active"),
            filterHistorySessions(sessions, "  ALPHA  ", archived = false, favorites = false).map { it.id },
        )
        assertEquals(
            sessions.filterNot { it.archived }.map { it.id },
            filterHistorySessions(sessions, "   ", archived = false, favorites = false).map { it.id },
        )
        assertTrue(filterHistorySessions(sessions, "abu", archived = false, favorites = false).isEmpty())
    }

    @Test
    fun archiveFavoriteAndSearchFiltersCombine() {
        assertEquals(
            listOf("fav-archived"),
            filterHistorySessions(sessions, "alpha", archived = true, favorites = true).map { it.id },
        )
        assertEquals(
            listOf("plain-archived-pinned", "fav-archived"),
            filterHistorySessions(sessions, "alpha", archived = true, favorites = false).map { it.id },
        )
        assertEquals(
            listOf("fav-active"),
            filterHistorySessions(sessions, "alpha", archived = false, favorites = true).map { it.id },
        )
        assertEquals(
            listOf("fav-active", "plain-active"),
            filterHistorySessions(sessions, "alpha", archived = false, favorites = false).map { it.id },
        )
        assertTrue(filterHistorySessions(sessions, "beta", archived = false, favorites = true).isEmpty())
    }

    @Test
    fun pinnedSessionsComeFirstWithoutChangingRelativeOrder() {
        assertEquals(
            listOf("fav-archived-pinned", "plain-archived-pinned", "fav-archived", "plain-archived"),
            filterHistorySessions(sessions, "", archived = true, favorites = false).map { it.id },
        )
        assertEquals(
            listOf("fav-archived-pinned", "fav-archived"),
            filterHistorySessions(sessions, "", archived = true, favorites = true).map { it.id },
        )
    }

    @Test
    fun emptyTitleIsAllowedAndLimitCountsUnicodeCodePoints() {
        assertNull(sessionTitleError(""))
        assertNull(sessionTitleError("   "))
        assertNull(sessionTitleError("🪻".repeat(60)))
        assertEquals("会话标题最多 60 个字符", sessionTitleError("🪻".repeat(61)))
        assertNull(sessionTitleError("  " + "a".repeat(60) + "  "))
        assertEquals("会话标题最多 60 个字符", sessionTitleError("a".repeat(61)))
    }

    @Test
    fun emptyStateExplainsFilteredAndUnfilteredLists() {
        assertEquals("没有符合条件的会话。", historyEmptyMessage("alpha", archived = false, favorites = false))
        assertEquals("没有符合条件的会话。", historyEmptyMessage("  ", archived = true, favorites = true))
        assertEquals("还没有已归档的会话。", historyEmptyMessage("", archived = true, favorites = false))
        assertEquals("还没有历史对话。", historyEmptyMessage("", archived = false, favorites = false))
    }
}
