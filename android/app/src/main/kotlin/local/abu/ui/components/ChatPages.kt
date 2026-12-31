package local.abu.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.abu.R
import local.abu.data.ChatSessionInfo
import local.abu.data.DEFAULT_SESSION_ID
import local.abu.data.RoleModel
import local.abu.ui.model.formatRelativeChatTime
import local.abu.ui.model.sessionModelSnapshotLabel

internal fun sessionTitleError(rawTitle: String): String? {
    val title = rawTitle.trim()
    if (title.isEmpty()) return null
    return if (title.codePointCount(0, title.length) > 60) "会话标题最多 60 个字符" else null
}

internal fun filterHistorySessions(
    sessions: List<ChatSessionInfo>,
    query: String,
    archived: Boolean,
    favorites: Boolean,
): List<ChatSessionInfo> {
    val needle = query.trim()
    return sessions
        .filter { item ->
            item.archived == archived &&
                (!favorites || item.favorite) &&
                (needle.isEmpty() || item.title.contains(needle, ignoreCase = true))
        }
        .sortedByDescending { it.pinned }
}

internal fun historyEmptyMessage(query: String, archived: Boolean, favorites: Boolean): String = when {
    query.isNotBlank() || favorites -> "没有符合条件的会话。"
    archived -> "还没有已归档的会话。"
    else -> "还没有历史对话。"
}

/** Left-sliding conversation list of one role. Selecting a row returns to the chat. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatSessionListPage(
    botName: String,
    sessions: List<ChatSessionInfo>,
    currentId: String,
    unread: Set<String>,
    models: List<RoleModel>,
    busy: Boolean,
    error: String?,
    onClearError: () -> Unit = {},
    onBack: () -> Unit,
    onSelect: (ChatSessionInfo) -> Unit,
    onCreate: (String) -> Unit,
    onRename: (ChatSessionInfo) -> Unit,
    onDelete: (ChatSessionInfo) -> Unit,
    onOrganize: (ChatSessionInfo, String, Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val keyboard = LocalSoftwareKeyboardController.current
    val searchFocus = remember { FocusRequester() }
    var title by remember { mutableStateOf("") }
    var showCreateDialog by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var archived by remember { mutableStateOf(false) }
    var favorites by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf<String?>(null) }
    val titleError = remember(title) { sessionTitleError(title) }
    val titleCount = remember(title) {
        val trimmed = title.trim()
        trimmed.codePointCount(0, trimmed.length)
    }
    val visibleSessions = remember(sessions, query, archived, favorites) {
        filterHistorySessions(sessions, query, archived, favorites)
    }
    val filtersActive = query.isNotBlank() || archived || favorites
    fun resetFilters() {
        query = ""
        archived = false
        favorites = false
    }
    fun closeCreateDialog() {
        if (busy) return
        showCreateDialog = false
        title = ""
        onClearError()
    }
    fun openCreateDialog() {
        if (busy) return
        onClearError()
        title = ""
        showCreateDialog = true
    }
    val dialogError = error?.takeIf { it.isNotBlank() }
    if (showCreateDialog) {
        AlertDialog(
            onDismissRequest = ::closeCreateDialog,
            containerColor = colors.surface,
            shape = RoundedCornerShape(22.dp),
            title = { Text("新对话", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AbuTextField(
                        value = title,
                        onValueChange = { incoming ->
                            if (incoming.codePointCount(0, incoming.length) <= 120) title = incoming
                        },
                        placeholder = "新对话标题（可选）",
                        singleLine = true,
                        enabled = !busy,
                        isError = titleError != null,
                        supportingText = titleError ?: "${titleCount} / 60",
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (dialogError != null) {
                        Text(
                            dialogError,
                            color = colors.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !busy,
                    onClick = ::closeCreateDialog,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("取消") }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && titleError == null,
                    onClick = { onCreate(title) },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("创建") }
            },
        )
    }
    Column(
        Modifier
            .fillMaxSize()
            .background(colors.background)
            .wrapContentWidth()
            .widthIn(max = 720.dp)
            .imePadding(),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(
                onClick = { keyboard?.hide(); onBack() },
                modifier = Modifier.size(48.dp),
            ) {
                Icon(painterResource(R.drawable.ic_arrow_back), "返回对话")
            }
            Column(
                Modifier.weight(1f).padding(horizontal = 4.dp),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Text(
                    "历史对话",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    botName,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TextButton(
                onClick = ::openCreateDialog,
                enabled = !busy,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text("新对话", maxLines = 1)
            }
        }
        LazyColumn(
            Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            item(key = "search") {
                AbuSearchPill(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = "搜索会话标题",
                    contentDescription = "搜索历史会话标题",
                    focusRequester = searchFocus,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    trailing = {
                        if (query.isNotEmpty()) {
                            IconButton(
                                onClick = { query = ""; searchFocus.requestFocus() },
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
            }
            if (!showCreateDialog) {
                error?.takeIf { it.isNotBlank() }?.let { message ->
                    item(key = "error") {
                        Text(
                            message,
                            Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.error,
                        )
                    }
                }
            }
            item(key = "filters") {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    FilterChip(
                        selected = archived,
                        onClick = { archived = !archived },
                        label = { Text("已归档") },
                        modifier = Modifier.heightIn(min = 48.dp),
                    )
                    FilterChip(
                        selected = favorites,
                        onClick = { favorites = !favorites },
                        label = { Text("仅收藏") },
                        modifier = Modifier.heightIn(min = 48.dp),
                    )
                    if (filtersActive) {
                        TextButton(
                            onClick = ::resetFilters,
                            enabled = !busy,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text("重置筛选") }
                    }
                }
            }
            if (visibleSessions.isEmpty()) {
                item(key = "empty") {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            historyEmptyMessage(query, archived, favorites),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            } else {
                items(visibleSessions, key = { "session:${it.id}" }) { item ->
                    HistorySessionRow(
                        item = item,
                        selected = item.id == currentId,
                        unread = item.id in unread,
                        models = models,
                        busy = busy,
                        menuId = menu,
                        setMenu = { menu = it },
                        onSelect = { keyboard?.hide(); onSelect(item) },
                        onOrganize = onOrganize,
                        onRename = onRename,
                        onDelete = onDelete,
                        colors = colors,
                    )
                }
            }
        }
    }
}

@Composable
private fun SessionTag(text: String, colors: ColorScheme, highlight: Boolean = false) {
    Text(
        text,
        Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (highlight) colors.primary else colors.primaryContainer)
            .padding(horizontal = 6.dp, vertical = 1.dp),
        style = MaterialTheme.typography.labelSmall,
        color = if (highlight) colors.onPrimary else colors.onPrimaryContainer,
        maxLines = 1,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HistorySessionRow(
    item: ChatSessionInfo,
    selected: Boolean,
    unread: Boolean,
    models: List<RoleModel>,
    busy: Boolean,
    menuId: String?,
    setMenu: (String?) -> Unit,
    onSelect: () -> Unit,
    onOrganize: (ChatSessionInfo, String, Boolean) -> Unit,
    onRename: (ChatSessionInfo) -> Unit,
    onDelete: (ChatSessionInfo) -> Unit,
    colors: ColorScheme,
) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clip(shape)
            .background(if (selected) colors.secondaryContainer else colors.surface)
            .clickable(
                enabled = !busy,
                role = Role.Button,
                onClickLabel = if (selected) "当前会话" else "打开会话",
                onClick = onSelect,
            )
            .padding(start = 14.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    item.title,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val time = formatRelativeChatTime(item.updatedAt)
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
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (item.pinned) SessionTag("置顶", colors)
                if (item.favorite) SessionTag("收藏", colors)
                if (unread) SessionTag("未读", colors, highlight = true)
                Text(
                    "模型：" + sessionModelSnapshotLabel(item, models),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Box {
            TextButton(
                enabled = !busy,
                onClick = { setMenu(item.id) },
                modifier = Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
            ) { Text("管理", maxLines = 1) }
            DropdownMenu(menuId == item.id, onDismissRequest = { setMenu(null) }) {
                DropdownMenuItem(text = { Text(if (item.pinned) "取消置顶" else "置顶") }, onClick = {
                    setMenu(null); onOrganize(item, "pinned", !item.pinned)
                })
                DropdownMenuItem(text = { Text(if (item.favorite) "取消收藏" else "收藏会话") }, onClick = {
                    setMenu(null); onOrganize(item, "favorite", !item.favorite)
                })
                DropdownMenuItem(text = { Text(if (item.archived) "恢复会话" else "归档会话") }, onClick = {
                    setMenu(null); onOrganize(item, "archived", !item.archived)
                })
                DropdownMenuItem(text = { Text("手动改名") }, onClick = { setMenu(null); onRename(item) })
                if (item.id != DEFAULT_SESSION_ID) DropdownMenuItem(
                    text = { Text("删除", color = colors.error) },
                    onClick = { setMenu(null); onDelete(item) },
                )
            }
        }
    }
}

internal data class ChatDetailAction(
    val label: String,
    val secondary: String = "",
    val enabled: Boolean = true,
    val destructive: Boolean = false,
    val onClick: () -> Unit,
)

/** Right-sliding conversation detail sheet: every chat-level action lives here, not in the top bar. */
@Composable
internal fun ChatDetailActionsPage(
    botName: String,
    sessionTitle: String,
    actions: List<ChatDetailAction>,
    onBack: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().background(colors.background).wrapContentWidth().widthIn(max = 720.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) { Text("返回") }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text("会话详情", fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    botName + " · " + sessionTitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(actions) { action ->
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable(enabled = action.enabled) { action.onClick() },
                    shape = RoundedCornerShape(14.dp),
                    color = colors.surface,
                    border = BorderStroke(0.75.dp, colors.outlineVariant),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                action.label,
                                style = MaterialTheme.typography.bodyLarge,
                                color = if (action.destructive) colors.error else colors.onSurface,
                            )
                            if (action.secondary.isNotBlank()) {
                                Text(
                                    action.secondary,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Text("›", style = MaterialTheme.typography.titleLarge, color = colors.primary)
                    }
                }
            }
        }
    }
}
