package local.abu

import local.abu.ui.navigation.AppNavigationState
import local.abu.ui.navigation.ChatScreen
import local.abu.ui.navigation.NavTab
import local.abu.ui.navigation.SidePage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NavigationSidePagesTest {
    @Test
    fun rootHasOnlyThreeEntriesAndNoGlobalTasksTab() {
        assertEquals(listOf(NavTab.CHAT, NavTab.MINIAPPS, NavTab.SETTINGS), NavTab.entries.toList())
        assertEquals(listOf("对话", "小程序", "设置"), NavTab.entries.map { it.title })
    }

    @Test
    fun sidePageHidesBottomBarAndBackPopsItFirst() {
        val nav = AppNavigationState()
        nav.openChatDetail()
        nav.openTasks("abu")
        assertEquals(SidePage.TASKS, nav.sidePage)
        assertEquals("abu", nav.sidePageContext)
        assertFalse(nav.showsBottomBar(todoViewing = false))
        assertTrue(nav.handleBackPressed())
        assertNull(nav.sidePage)
        assertEquals(ChatScreen.DETAIL, nav.chatScreen)
    }

    @Test
    fun nestedSidePagesPopOneAtATimeAndTabsResetStack() {
        val nav = AppNavigationState()
        nav.openSidePage(SidePage.CONNECTIONS)
        nav.pushSidePage(SidePage.CONNECTION_DETAIL, "https://home.example.com|alice")
        nav.pushSidePage(SidePage.DEFAULT_MODEL, "https://home.example.com|alice")
        assertTrue(nav.handleBackPressed())
        assertEquals(SidePage.CONNECTION_DETAIL, nav.sidePage)
        assertTrue(nav.handleBackPressed())
        assertEquals(SidePage.CONNECTIONS, nav.sidePage)

        nav.selectTab(NavTab.SETTINGS)
        assertNull(nav.sidePage)
        assertTrue(nav.showsBottomBar(todoViewing = true))
    }

    @Test
    fun settingsAndConnectionPagesAreRightStackedWithBack() {
        val nav = AppNavigationState()
        nav.selectTab(NavTab.SETTINGS)
        nav.openSidePage(SidePage.CONNECTIONS)
        nav.pushSidePage(SidePage.CONNECTION_DETAIL, "https://home.example.com|alice")
        nav.pushSidePage(SidePage.DEFAULT_MODEL, "https://home.example.com|alice")
        nav.pushSidePage(SidePage.SETTINGS_SECURITY, "https://home.example.com|alice")
        assertEquals(SidePage.SETTINGS_SECURITY, nav.sidePage)
        assertTrue(nav.handleBackPressed())
        assertEquals(SidePage.DEFAULT_MODEL, nav.sidePage)
        assertTrue(nav.handleBackPressed())
        assertEquals(SidePage.CONNECTION_DETAIL, nav.sidePage)
        assertTrue(nav.handleBackPressed())
        assertEquals(SidePage.CONNECTIONS, nav.sidePage)
        assertEquals(NavTab.SETTINGS, nav.currentTab)
        assertTrue(nav.handleBackPressed())
        assertNull(nav.sidePage)
        assertTrue(nav.showsBottomBar(todoViewing = false))
    }

    @Test
    fun taskPageContextCarriesBotAndSessionWithoutMixing() {
        val nav = AppNavigationState()
        nav.openTasks("abu|s1")
        assertEquals(SidePage.TASKS, nav.sidePage)
        assertEquals("abu|s1", nav.sidePageContext)
        nav.openTasks("abu|s2")
        assertEquals("abu|s2", nav.sidePageContext)
    }

    @Test
    fun openingSidePageClosesSearchAndKeepsSelectionIsolatedPerContext() {
        val nav = AppNavigationState()
        nav.openSearch()
        nav.updateSearch("草稿")
        nav.openSidePage(SidePage.CONNECTIONS)
        assertFalse(nav.searchOpen)
        assertEquals("", nav.searchQuery)
        nav.closeSidePage()
        assertEquals(NavTab.CHAT, nav.currentTab)
    }
}
