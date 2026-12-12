package local.abu.ui.navigation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Root destinations only: conversations, mini-apps, settings. Tasks live inside conversations. */
enum class NavTab(val title: String) {
    CHAT("对话"), MINIAPPS("小程序"), SETTINGS("设置")
}

enum class ChatScreen { LIST, DETAIL }

/**
 * Secondary pages pushed above the root tab from the right. [context] carries the page target
 * (connection key, bot id, task id) so the same page type never mixes accounts or conversations.
 */
enum class SidePage(val title: String) {
    CONNECTIONS("服务器连接"),
    CONNECTION_DETAIL("连接详情"),
    DEFAULT_MODEL("默认模型"),
    TASKS("任务与定时"),
    BROWSER("浏览器"),
    TASK_DETAIL("任务详情"),
    MINIAPP_SWITCHER("我的小程序"),
    SETTINGS_SECURITY("账号与安全"),
    SETTINGS_MORE("更多设置"),
}

data class SidePageEntry(val page: SidePage, val context: String? = null)

class AppNavigationState {
    var currentTab by mutableStateOf(NavTab.CHAT)
        private set
    var chatScreen by mutableStateOf(ChatScreen.LIST)
        private set
    var searchOpen by mutableStateOf(false)
        private set
    var searchQuery by mutableStateOf("")
        private set

    var sidePages by mutableStateOf<List<SidePageEntry>>(emptyList())
        private set

    val sidePage: SidePage? get() = sidePages.lastOrNull()?.page
    val sidePageContext: String? get() = sidePages.lastOrNull()?.context

    fun openSearch() {
        if (currentTab == NavTab.CHAT && chatScreen == ChatScreen.LIST && sidePages.isEmpty()) searchOpen = true
    }

    fun updateSearch(value: String) {
        if (searchOpen) searchQuery = value
    }

    fun closeSearch() {
        searchOpen = false
        searchQuery = ""
    }

    fun selectTab(tab: NavTab) {
        closeSearch()
        sidePages = emptyList()
        currentTab = tab
    }

    fun openChatDetail() {
        closeSearch()
        sidePages = emptyList()
        currentTab = NavTab.CHAT
        chatScreen = ChatScreen.DETAIL
    }

    fun backToList() {
        sidePages = emptyList()
        chatScreen = ChatScreen.LIST
    }

    /** Opens a right-side page, replacing any existing stack with this single page. */
    fun openSidePage(page: SidePage, context: String? = null) {
        closeSearch()
        sidePages = listOf(SidePageEntry(page, context))
    }

    /** Pushes a nested right-side page (for example connection → default model). */
    fun pushSidePage(page: SidePage, context: String? = null) {
        closeSearch()
        sidePages = sidePages + SidePageEntry(page, context)
    }

    fun closeSidePage(): Boolean {
        if (sidePages.isEmpty()) return false
        sidePages = sidePages.dropLast(1)
        return true
    }

    fun openTasks(botId: String? = null) = openSidePage(SidePage.TASKS, botId)

    fun resetToHome() {
        closeSearch()
        sidePages = emptyList()
        chatScreen = ChatScreen.LIST
        currentTab = NavTab.CHAT
    }

    fun showsBottomBar(todoViewing: Boolean) = when {
        sidePages.isNotEmpty() -> false
        currentTab == NavTab.CHAT -> chatScreen == ChatScreen.LIST
        currentTab == NavTab.MINIAPPS -> !todoViewing
        else -> true
    }

    fun canHandleBack() =
        sidePages.isNotEmpty() || (currentTab == NavTab.CHAT && (searchOpen || chatScreen == ChatScreen.DETAIL))

    fun handleBackPressed(): Boolean {
        if (!canHandleBack()) return false
        when {
            sidePages.isNotEmpty() -> sidePages = sidePages.dropLast(1)
            searchOpen -> closeSearch()
            else -> backToList()
        }
        return true
    }
}
