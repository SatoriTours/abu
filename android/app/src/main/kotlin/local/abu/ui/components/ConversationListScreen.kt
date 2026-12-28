package local.abu.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.delay
import local.abu.R
import local.abu.ui.ChatSession
import local.abu.ui.model.BotsState
import local.abu.ui.model.ConversationItem
import local.abu.ui.model.findMessageSnippet
import local.abu.ui.model.formatPreview
import local.abu.ui.model.formatRelativeChatTime
import local.abu.ui.model.searchPreview
import local.abu.ui.model.sortBotsByActivity
import local.abu.ui.navigation.AppNavigationState
import java.time.Instant
import java.time.ZoneId

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ConversationListScreen(
    nav: AppNavigationState, state: BotsState, chats: ChatSession,
    onRefresh: () -> Unit, onChat: (String) -> Unit,
    onGroups: (() -> Unit)? = null, onInviteGroup: ((local.abu.data.Bot) -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var rowMenuBotId by remember { mutableStateOf<String?>(null) }
    var shareBotId by remember(chats) { mutableStateOf<String?>(null) }
    var now by remember { mutableStateOf(Instant.now()) }
    LaunchedEffect(Unit) {
        while (true) { delay(30_000); now = Instant.now() }
    }
    val zone = ZoneId.systemDefault()
    val sortedBots = sortBotsByActivity(
        state.bots,
        state.bots.associate { bot -> bot.id to chats.forBot(bot.id).messages.lastOrNull()?.createdAt },
    )
    val query = nav.searchQuery.trim()
    val rows = sortedBots.mapNotNull { bot ->
        val chat = chats.forBot(bot.id)
        val snippet = if (query.isNotEmpty()) findMessageSnippet(chats.allLoadedMessagesForBot(bot.id), query) else null
        val preview = snippet?.let { searchPreview(it, query) } ?: formatPreview(chat.messages)
        val item = ConversationItem(bot.id, bot.name, bot.id == "abu", preview,
            formatRelativeChatTime(chat.messages.lastOrNull()?.createdAt, now = now, zone = zone))
        val matches = item.matchesQuery(query) || bot.instructions.contains(query, ignoreCase = true) ||
            (bot.id == "abu" && query.equals("Abu", true))
        if (query.isEmpty() || matches || snippet != null) Triple(bot, chat, item) else null
    }
    val active = rows.filter { it.third.isPinned }
    val others = rows.filterNot { it.third.isPinned }

    state.bots.firstOrNull { it.id == shareBotId }?.let { bot ->
        BotShareDialog(bot, onDismiss = { shareBotId = null }, onInvite = onInviteGroup?.let { { it(bot) } })
    }

    LazyColumn(
        Modifier.fillMaxSize().imePadding().widthIn(max = 720.dp),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        if (onGroups != null) item {
            TextButton(onClick = onGroups) { Text("群聊与邀请") }
        }
        item {
            Row(Modifier.fillMaxWidth().padding(bottom = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                if (nav.searchOpen) {
                    IconButton(
                        onClick = { keyboard?.hide(); nav.closeSearch() },
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(painterResource(R.drawable.ic_close), "关闭搜索", Modifier.size(20.dp))
                    }
                    AbuSearchPill(
                        value = nav.searchQuery,
                        onValueChange = nav::updateSearch,
                        placeholder = "搜索角色或消息",
                        contentDescription = "搜索角色或消息",
                        modifier = Modifier.weight(1f).focusRequester(focus),
                    )
                    LaunchedEffect(Unit) { focus.requestFocus(); keyboard?.show() }
                } else {
                    Text(
                        "对话",
                        Modifier.weight(1f).semantics { heading() },
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                    )
                    IconButton(
                        onClick = nav::openSearch,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(painterResource(R.drawable.ic_search), "搜索角色或消息", Modifier.size(20.dp), tint = colors.onSurfaceVariant)
                    }
                    IconButton(
                        onClick = onRefresh,
                        enabled = state.hasToken && !state.busy,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(painterResource(R.drawable.ic_refresh), "刷新角色", Modifier.size(19.dp), tint = colors.onSurfaceVariant)
                    }
                    IconButton(
                        onClick = { keyboard?.hide(); state.startCreate() },
                        enabled = state.canCreate,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Box(
                            Modifier.size(36.dp).clip(CircleShape).background(colors.primary),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(painterResource(R.drawable.ic_add_bot), "新建角色", Modifier.size(18.dp), tint = colors.onPrimary)
                        }
                    }
                }
            }
        }
        item {
            if (query.isNotEmpty()) {
                Text("搜索结果 · ${rows.size}", style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant, modifier = Modifier.padding(bottom = 8.dp))
            }
        }
        val notice = when {
            !state.hasToken -> "请先登录家庭账号。"
            state.error != null -> state.error
            state.busy -> "正在读取角色…"
            rows.isEmpty() && query.isNotEmpty() -> "没有匹配的对话，试试其他关键词。"
            state.loaded && rows.isEmpty() -> "还没有角色。点右上角的加号开始对话。"
            state.bots.size >= 32 -> "角色已达 32 个。"
            else -> null
        }
        notice?.let { message -> item {
            Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                if (state.busy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                    color = if (state.error != null) colors.error else colors.onSurfaceVariant)
                if (state.error != null && state.hasToken && !state.busy) TextButton(onClick = onRefresh) { Text("重试") }
            }
        } }
        if (query.isEmpty() && active.isNotEmpty()) item { GroupLabel("固定对话", colors) }
        conversationItems(active, rows, chats, state, nav, keyboard, rowMenuBotId,
            { rowMenuBotId = it }, { shareBotId = it }, onChat, colors)
        if (query.isEmpty() && others.isNotEmpty()) item { GroupLabel("全部角色", colors) }
        conversationItems(others, rows, chats, state, nav, keyboard, rowMenuBotId,
            { rowMenuBotId = it }, { shareBotId = it }, onChat, colors)
    }
}

@Composable
private fun GroupLabel(label: String, colors: ColorScheme) {
    Text(label, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant,
        modifier = Modifier.padding(top = 18.dp, bottom = 4.dp))
}

@OptIn(ExperimentalFoundationApi::class)
private fun androidx.compose.foundation.lazy.LazyListScope.conversationItems(
    list: List<Triple<local.abu.data.Bot, local.abu.ui.ChatState, ConversationItem>>,
    all: List<Triple<local.abu.data.Bot, local.abu.ui.ChatState, ConversationItem>>,
    chats: ChatSession, state: BotsState, nav: AppNavigationState,
    keyboard: androidx.compose.ui.platform.SoftwareKeyboardController?, menuId: String?, setMenu: (String?) -> Unit,
    onShare: (String) -> Unit, onChat: (String) -> Unit, colors: ColorScheme,
) {
    itemsIndexed(list, key = { _, item -> item.first.id }) { _, (bot, chat, row) ->
        val working = chat.replyActivity != null || chat.messages.lastOrNull()?.replyStatus == "running"
        val selected = row.isPinned
        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(if (selected) colors.secondaryContainer else colors.surface)
            .then(if (selected) Modifier.border(1.dp, colors.primary.copy(alpha = 0.18f), RoundedCornerShape(12.dp))
                else Modifier.border(0.5.dp, colors.outlineVariant.copy(alpha = 0.6f), RoundedCornerShape(12.dp)))) {
            Column(Modifier.fillMaxWidth().combinedClickable(role = Role.Button, onClickLabel = "打开对话",
                onLongClickLabel = "角色操作", onClick = { keyboard?.hide(); onChat(bot.id) }, onLongClick = {
                    if (!state.busy) { keyboard?.hide(); setMenu(bot.id) }
                }).padding(horizontal = 14.dp, vertical = 12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                    BotAvatar(
                        size = 38.dp,
                        avatar = bot.avatar,
                        animate = working,
                        working = working,
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(row.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (chats.hasUnread(bot.id)) Text("未读", style = MaterialTheme.typography.labelSmall, color = colors.primary)
                            if (row.timestamp.isNotEmpty()) Text(row.timestamp, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                        }
                        Text(when {
                            working -> "正在生成回复…"
                            row.lastMessagePreview.isNotEmpty() -> row.lastMessagePreview
                            chat.busy -> "正在读取记录…"
                            chat.error != null -> "记录未读取，打开后可刷新"
                            chat.historyLoaded -> "还没有对话，来聊聊吧"
                            else -> "打开对话"
                        }, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodyMedium,
                            color = if (working) colors.primary else colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    IconButton(enabled = !state.busy, onClick = { keyboard?.hide(); setMenu(bot.id) }) {
                        Icon(painterResource(R.drawable.ic_more), "角色操作", Modifier.size(20.dp))
                    }
                }
            }
            DropdownMenu(expanded = menuId == bot.id, onDismissRequest = { setMenu(null) }) {
                DropdownMenuItem(text = { Text("编辑角色") }, enabled = !state.busy, onClick = {
                    setMenu(null); nav.closeSearch(); state.startEdit(bot.id)
                })
                DropdownMenuItem(text = { Text("分享角色") }, enabled = !state.busy, onClick = {
                    setMenu(null)
                    onShare(bot.id)
                })
            }
        }
        if (!row.isPinned && list.lastOrNull()?.first?.id != bot.id) Spacer(Modifier.height(8.dp))
    }
}
