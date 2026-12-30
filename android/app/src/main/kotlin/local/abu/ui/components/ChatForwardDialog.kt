package local.abu.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import local.abu.data.*

internal fun ChatMessage.canShareText(): Boolean =
    !usesSource && !isDocumentTurn && !forwarded && materialName.isEmpty() && quoteId.isEmpty() &&
        reminderPlanId.isEmpty() && taskDeliveryId.isEmpty() && lookup.isEmpty() && replyStatus != "running"

@Composable
internal fun ChatForwardDialog(
    client: ChatClient,
    token: String,
    bot: Bot,
    sessionId: String,
    rows: List<ChatMessage>,
    initial: String,
    bots: List<Bot>,
    loadGroups: (suspend () -> List<GroupItem>)?,
    isCurrent: () -> Boolean,
    onUnauthorized: () -> Unit,
    onClose: (Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val id = remember { UUID.randomUUID().toString() }
    var selected by remember { mutableStateOf(setOf(initial)) }
    var rolesOpen by remember { mutableStateOf(false) }
    var targetBot by remember { mutableStateOf<Bot?>(null) }
    var targetSession by remember { mutableStateOf<ChatSessionInfo?>(null) }
    var targetGroup by remember { mutableStateOf<GroupItem?>(null) }
    var sessions by remember { mutableStateOf(emptyList<ChatSessionInfo>()) }
    var groups by remember { mutableStateOf(emptyList<GroupItem>()) }
    var preview by remember { mutableStateOf<ChatForwardPreview?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun run(action: suspend () -> Unit) {
        if (busy || !isCurrent()) return
        busy = true
        error = null
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: ChatException) {
                if (isCurrent()) {
                    if (e.statusCode == 401) onUnauthorized()
                    else {
                        error = e.message
                        if (e.code == "chat_forward_changed") preview = null
                    }
                }
            } finally {
                busy = false
            }
        }
    }
    LaunchedEffect(loadGroups != null) {
        try {
            groups = loadGroups?.invoke().orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ChatException) {
            if (isCurrent()) error = e.message
        } catch (_: Exception) {
            if (isCurrent()) error = "群聊目录暂不可用。"
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onClose(false) },
        title = { Text(if (preview == null) "合并转发" else "确认转发到 " + preview!!.target) },
        text = {
            LazyColumn(Modifier.heightIn(max = 410.dp)) {
                val result = preview
                if (result != null) {
                    item { Text("合并成一条消息。转发不会调用模型，也不会加入目标会话的模型上下文。") }
                    item { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
                    item { Text(result.content) }
                } else {
                    item { Text("选择 1–10 条文字消息，按历史顺序合并。") }
                    items(rows.filter { it.canShareText() }.asReversed(), key = { it.id }) { row ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(row.id in selected, onCheckedChange = { checked ->
                                selected = if (checked && selected.size < 10) selected + row.id else if (!checked) selected - row.id else selected
                            }, enabled = !busy)
                            Text(row.content, maxLines = 2)
                        }
                    }
                    item { HorizontalDivider() }
                    item {
                        Box {
                            TextButton(onClick = { rolesOpen = true }, enabled = !busy) {
                                Text(targetBot?.name ?: "选择机器人")
                            }
                            DropdownMenu(rolesOpen, onDismissRequest = { rolesOpen = false }) {
                                bots.filter { it.id != bot.id }.forEach { role ->
                                    DropdownMenuItem(text = { Text(role.name) }, onClick = {
                                        rolesOpen = false
                                        targetBot = role
                                        targetSession = null
                                        targetGroup = null
                                        sessions = emptyList()
                                        run { sessions = client.listSessions(token, role.id).filterNot { it.archived } }
                                    })
                                }
                            }
                        }
                    }
                    items(sessions, key = { "session/" + it.id }) { row ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(targetSession == row, { targetSession = row; targetGroup = null }, enabled = !busy)
                            Text(row.title)
                        }
                    }
                    if (groups.isNotEmpty()) item { Text("或选择群聊", Modifier.padding(top = 8.dp)) }
                    items(groups, key = { "group/" + it.id }) { row ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(targetGroup == row, { targetGroup = row; targetSession = null }, enabled = !busy)
                            Text(row.title)
                        }
                    }
                }
                error?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && selected.isNotEmpty() && (targetSession != null || targetGroup != null),
                onClick = {
                    val current = preview
                    val ids = selected.toList()
                    val target = targetSession
                    val room = targetGroup
                    run {
                        val response = client.forward(token, bot.id, sessionId, id, ids, target?.botId, target?.id, room?.id, current?.confirmation)
                        if (isCurrent()) {
                            if (current != null) onClose(true) else preview = response
                        }
                    }
                },
            ) { Text(if (preview == null) "预览" else "确认发送") }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = {
                if (preview != null) { preview = null; error = null } else onClose(false)
            }) { Text(if (preview != null) "返回修改" else "取消") }
        },
    )
}
