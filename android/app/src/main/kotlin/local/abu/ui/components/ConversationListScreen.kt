package local.abu.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import local.abu.R
import local.abu.data.GroupItem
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
    groups: List<GroupItem> = emptyList(), onGroup: (String) -> Unit = {},
    onGroups: (() -> Unit)? = null, onInviteGroup: ((local.abu.data.Bot) -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var rowMenuBotId by remember { mutableStateOf<String?>(null) }
    var shareBotId by remember(chats) { mutableStateOf<String?>(null) }
    var headerMenuOpen by remember { mutableStateOf(false) }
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
    val groupMatches = groups.filter { query.isEmpty() || it.title.contains(query, ignoreCase = true) ||
        groupPreview(it).contains(query, ignoreCase = true) }
    val privateRows = rows.filterNot { it.third.isPinned }.associateBy { "private:${it.first.id}" }
    val groupRows = groupMatches.associateBy { "group:${it.id}" }
    val entries = (privateRows.keys + groupRows.keys).sortedByDescending { key ->
        val stamp = privateRows[key]?.second?.messages?.lastOrNull()?.createdAt ?: groupRows[key]?.latest?.at
        stamp?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: Instant.MIN
    }
    val searchHint = if (onGroups != null || groups.isNotEmpty()) "搜索角色、消息或群聊" else "搜索角色或消息"

    state.bots.firstOrNull { it.id == shareBotId }?.let { bot ->
        BotShareDialog(bot, onDismiss = { shareBotId = null }, onInvite = onInviteGroup?.let { { it(bot) } })
    }

    LazyColumn(
        Modifier.fillMaxSize().imePadding().widthIn(max = 720.dp),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        item {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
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
                        placeholder = searchHint,
                        contentDescription = searchHint,
                        focusRequester = focus,
                        modifier = Modifier.weight(1f),
                        trailing = {
                            if (nav.searchQuery.isNotEmpty()) {
                                IconButton(
                                    onClick = { nav.updateSearch(""); focus.requestFocus() },
                                    modifier = Modifier.size(48.dp),
                                ) {
                                    Icon(
                                        painterResource(R.drawable.ic_close),
                                        "清空搜索",
                                        Modifier.size(18.dp),
                                        tint = colors.onSurfaceVariant,
                                    )
                                }
                            }
                        },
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
                        Icon(painterResource(R.drawable.ic_search), searchHint, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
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
                    Box {
                        IconButton(
                            onClick = { headerMenuOpen = true },
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(painterResource(R.drawable.ic_more), "更多操作", Modifier.size(20.dp), tint = colors.onSurfaceVariant)
                        }
                        DropdownMenu(expanded = headerMenuOpen, onDismissRequest = { headerMenuOpen = false }) {
                            if (onGroups != null) {
                                DropdownMenuItem(
                                    text = { Text("群聊与邀请") },
                                    onClick = {
                                        headerMenuOpen = false
                                        keyboard?.hide()
                                        onGroups()
                                    },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("刷新角色") },
                                enabled = state.hasToken && !state.busy,
                                onClick = {
                                    headerMenuOpen = false
                                    onRefresh()
                                },
                            )
                        }
                    }
                }
            }
        }
        item {
            if (query.isNotEmpty()) {
                Text("搜索结果 · ${rows.size + groupMatches.size}", style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant, modifier = Modifier.padding(bottom = 4.dp))
            }
        }
        val notice = when {
            !state.hasToken -> "请先登录家庭账号。"
            state.error != null -> state.error
            state.busy -> "正在读取角色…"
            rows.isEmpty() && groupMatches.isEmpty() && query.isNotEmpty() -> "没有匹配的对话，试试其他关键词。"
            state.loaded && rows.isEmpty() && groupMatches.isEmpty() -> "还没有角色。点右上方的加号开始对话。"
            state.bots.size >= 32 -> "角色已达 32 个。"
            else -> null
        }
        notice?.let { message -> item {
            Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                if (state.busy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                    color = if (state.error != null) colors.error else colors.onSurfaceVariant)
                if (state.error != null && state.hasToken && !state.busy) {
                    TextButton(onClick = onRefresh, modifier = Modifier.heightIn(min = 48.dp)) { Text("重试") }
                }
            }
        } }
        items(active, key = { "private:${it.first.id}" }) { entry ->
            ConversationRow(entry, chats, state, nav, keyboard, rowMenuBotId,
                { rowMenuBotId = it }, { shareBotId = it }, onChat, colors)
        }
        if (query.isEmpty() && entries.isNotEmpty()) item { GroupLabel("最近对话", colors) }
        items(entries, key = { it }) { key ->
            val group = groupRows[key]
            if (group != null) {
                GroupConversationRow(group, now, zone, keyboard, onGroup, colors)
            } else {
                ConversationRow(privateRows.getValue(key), chats, state, nav, keyboard, rowMenuBotId,
                    { rowMenuBotId = it }, { shareBotId = it }, onChat, colors)
            }
        }
    }
}

@Composable
private fun GroupLabel(label: String, colors: ColorScheme) {
    Text(label, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant,
        modifier = Modifier.padding(top = 16.dp, bottom = 2.dp))
}

private fun groupPreview(group: GroupItem): String = group.latest?.let { line ->
    val content = if (line.kind == "decision") when (line.state) {
        "busy" -> "模型繁忙，本条未生成"
        "interrupted" -> "本条模型处理已中断"
        else -> "本条模型处理失败"
    } else line.text.lineSequence().firstOrNull().orEmpty().ifBlank { line.attachment?.name.orEmpty() }
    "${line.author} · $content"
} ?: "暂无消息"

@Composable
private fun UnreadBadge(text: String, colors: ColorScheme) {
    Text(
        text,
        Modifier
            .clip(RoundedCornerShape(99.dp))
            .background(colors.primary.copy(alpha = 0.12f))
            .padding(horizontal = 7.dp, vertical = 1.dp),
        style = MaterialTheme.typography.labelSmall,
        color = colors.primary,
        maxLines = 1,
    )
}

@Composable
private fun GroupConversationRow(
    group: GroupItem,
    now: Instant,
    zone: ZoneId,
    keyboard: androidx.compose.ui.platform.SoftwareKeyboardController?,
    onGroup: (String) -> Unit,
    colors: ColorScheme,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClickLabel = "打开群聊") { keyboard?.hide(); onGroup(group.id) }
            .padding(horizontal = 6.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        Box(
            Modifier.size(44.dp).clip(CircleShape).background(colors.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(R.drawable.ic_tab_chat),
                contentDescription = null,
                modifier = Modifier.size(22.dp),
                tint = colors.onPrimaryContainer,
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    group.title,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val time = formatRelativeChatTime(group.latest?.at, now, zone)
                if (time.isNotEmpty()) {
                    Text(
                        time,
                        Modifier.widthIn(max = 64.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        softWrap = false,
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    groupPreview(group),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (group.unread > 0) UnreadBadge("${group.unread} 条未读", colors)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ConversationRow(
    entry: Triple<local.abu.data.Bot, local.abu.ui.ChatState, ConversationItem>,
    chats: ChatSession, state: BotsState, nav: AppNavigationState,
    keyboard: androidx.compose.ui.platform.SoftwareKeyboardController?, menuId: String?, setMenu: (String?) -> Unit,
    onShare: (String) -> Unit, onChat: (String) -> Unit, colors: ColorScheme,
) {
    val (bot, chat, row) = entry
    val working = chat.replyActivity != null || chat.messages.lastOrNull()?.replyStatus == "running"
    val selected = row.isPinned
    val shape = RoundedCornerShape(if (selected) 16.dp else 12.dp)
    Box(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .then(if (selected) Modifier.background(colors.secondaryContainer) else Modifier)
                .combinedClickable(
                    role = Role.Button,
                    onClickLabel = "打开对话",
                    onLongClickLabel = "角色操作",
                    onClick = { keyboard?.hide(); onChat(bot.id) },
                    onLongClick = {
                        if (!state.busy) { keyboard?.hide(); setMenu(bot.id) }
                    },
                )
                .padding(horizontal = if (selected) 14.dp else 6.dp, vertical = if (selected) 12.dp else 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            BotAvatar(
                size = 44.dp,
                avatar = bot.avatar,
                animate = working,
                working = working,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        row.name,
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (selected) colors.onSecondaryContainer else colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (row.timestamp.isNotEmpty()) {
                        Text(
                            row.timestamp,
                            Modifier.widthIn(max = 64.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (selected) colors.onSecondaryContainer.copy(alpha = 0.65f) else colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            softWrap = false,
                        )
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        when {
                            working -> "正在生成回复…"
                            row.lastMessagePreview.isNotEmpty() -> row.lastMessagePreview
                            chat.busy -> "正在读取记录…"
                            chat.error != null -> "记录未读取，打开后可刷新"
                            chat.historyLoaded -> "还没有对话，来聊聊吧"
                            else -> "打开对话"
                        },
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                        color = when {
                            working -> colors.primary
                            selected -> colors.onSecondaryContainer.copy(alpha = 0.72f)
                            else -> colors.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (chats.hasUnread(bot.id)) UnreadBadge("未读", colors)
                }
            }
            IconButton(
                enabled = !state.busy,
                onClick = { keyboard?.hide(); setMenu(bot.id) },
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    painterResource(R.drawable.ic_more),
                    "角色操作",
                    Modifier.size(20.dp),
                    tint = if (selected) colors.onSecondaryContainer.copy(alpha = 0.7f) else colors.onSurfaceVariant,
                )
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
}
