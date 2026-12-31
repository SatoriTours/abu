package local.abu

import local.abu.ui.components.chatLoadOlderScrollIndex
import local.abu.ui.components.chatMessageItemIndex
import local.abu.ui.components.chatMessageStartIndex
import kotlin.test.Test
import kotlin.test.assertEquals

class ChatScrollIndexTest {
    @Test
    fun messageStartIndexCombinesTemporaryBannerAndPagingRow() {
        assertEquals(0, chatMessageStartIndex(hasMore = false, temporary = false))
        assertEquals(1, chatMessageStartIndex(hasMore = true, temporary = false))
        assertEquals(1, chatMessageStartIndex(hasMore = false, temporary = true))
        assertEquals(2, chatMessageStartIndex(hasMore = true, temporary = true))
    }

    @Test
    fun messageItemIndexAddsEveryOffsetCombination() {
        assertEquals(5, chatMessageItemIndex(5, hasMore = false, temporary = false))
        assertEquals(6, chatMessageItemIndex(5, hasMore = true, temporary = false))
        assertEquals(6, chatMessageItemIndex(5, hasMore = false, temporary = true))
        assertEquals(7, chatMessageItemIndex(5, hasMore = true, temporary = true))
    }

    @Test
    fun sameMessageKeepsItemIndexWhenHasMoreDropsAfterPrepending() {
        assertEquals(
            chatMessageItemIndex(11, hasMore = true, temporary = true),
            chatMessageItemIndex(12, hasMore = false, temporary = true),
        )
        assertEquals(
            chatMessageItemIndex(4, hasMore = true, temporary = false),
            chatMessageItemIndex(5, hasMore = false, temporary = false),
        )
    }

    @Test
    fun loadOlderAnchorAccountsForOffsetAndClampsToLastMessage() {
        assertEquals(6, chatLoadOlderScrollIndex(added = 5, hasMore = true, temporary = false, lastMessageIndex = 10))
        assertEquals(5, chatLoadOlderScrollIndex(added = 5, hasMore = false, temporary = false, lastMessageIndex = 10))
        assertEquals(7, chatLoadOlderScrollIndex(added = 5, hasMore = true, temporary = true, lastMessageIndex = 10))
        assertEquals(6, chatLoadOlderScrollIndex(added = 5, hasMore = false, temporary = true, lastMessageIndex = 10))
        assertEquals(3, chatLoadOlderScrollIndex(added = 5, hasMore = true, temporary = false, lastMessageIndex = 2))
    }
}
