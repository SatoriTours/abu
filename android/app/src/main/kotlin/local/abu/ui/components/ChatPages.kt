package local.abu.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.abu.data.ChatSessionInfo
import local.abu.data.DEFAULT_SESSION_ID
import local.abu.data.RoleModel
import local.abu.ui.model.formatRelativeChatTime
import local.abu.ui.model.sessionModelSnapshotLabel

/** Left-sliding conversation list of one role. Selecting a row returns to the chat. */
@Composable
internal fun ChatSessionListPage(
    botName: String,
    sessions: List<ChatSessionInfo>,
    currentId: String,
    unread: Set<String>,
    models: List<RoleModel>,
    busy: Boolean,
    error: String?,
    onBack: () -> Unit,
    onSelect: (ChatSessionInfo) -> Unit,
    onCreate: (String) -> Unit,
    onRename: (ChatSessionInfo) -> Unit,
    onDelete: (ChatSessionInfo) -> Unit,
    onOrganize: (ChatSessionInfo, String, Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var title by remember { mutableStateOf("") }
    var archived by remember { mutableStateOf(false) }
    var favorites by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().background(colors.background).wrapContentWidth().widthIn(max = 720.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) { Text("返回对话") }
            Text(
                "历史对话 · $botName",
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AbuTextField(
                value = title,
                onValueChange = { if (it.length <= 120) title = it },
                placeholder = "新对话标题（可选）",
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = {
                    onCreate(title)
                    title = ""
                },
                enabled = !busy,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text("新对话") }
        }
        error?.takeIf { it.isNotBlank() }?.let {
            Text(it, Modifier.padding(horizontal = 18.dp, vertical = 6.dp), style = MaterialTheme.typography.bodySmall, color = colors.error)
        }
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(archived, { archived = !archived }, label = { Text("已归档") })
            FilterChip(favorites, { favorites = !favorites }, label = { Text("仅收藏") })
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(sessions.filter { it.archived == archived && (!favorites || it.favorite) }.sortedByDescending { it.pinned }, key = { _, item -> item.id }) { _, item ->
                val selected = item.id == currentId
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 64.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable(enabled = !busy) { onSelect(item) },
                    shape = RoundedCornerShape(14.dp),
                    color = if (selected) colors.secondaryContainer else colors.surface,
                    border = BorderStroke(
                        if (selected) 1.dp else 0.75.dp,
                        if (selected) colors.primary.copy(alpha = 0.45f) else colors.outlineVariant,
                    ),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                (if (item.pinned) "置顶 · " else "") + (if (item.favorite) "★ " else "") + (if (item.id in unread) "● 未读 · " else "") + item.title,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val time = formatRelativeChatTime(item.updatedAt)
                            Text(
                                "模型：" + sessionModelSnapshotLabel(item, models) + if (time.isNotEmpty()) " · " + time else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Box {
                            TextButton(enabled = !busy, onClick = { menu = item.id }) { Text("管理") }
                            DropdownMenu(menu == item.id, onDismissRequest = { menu = null }) {
                                DropdownMenuItem(text = { Text(if (item.pinned) "取消置顶" else "置顶") }, onClick = {
                                    menu = null; onOrganize(item, "pinned", !item.pinned)
                                })
                                DropdownMenuItem(text = { Text(if (item.favorite) "取消收藏" else "收藏会话") }, onClick = {
                                    menu = null; onOrganize(item, "favorite", !item.favorite)
                                })
                                DropdownMenuItem(text = { Text(if (item.archived) "恢复会话" else "归档会话") }, onClick = {
                                    menu = null; onOrganize(item, "archived", !item.archived)
                                })
                                DropdownMenuItem(text = { Text("手动改名") }, onClick = { menu = null; onRename(item) })
                                if (item.id != DEFAULT_SESSION_ID) DropdownMenuItem(text = { Text("删除", color = colors.error) },
                                    onClick = { menu = null; onDelete(item) })
                            }
                        }
                    }
                }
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
