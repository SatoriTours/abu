package local.abu.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import local.abu.data.*
import java.util.UUID

private const val GROUP_NOTICE = "加入后可见完整群历史。@ 点名的 BOT 必须尝试回复，其他 BOT 自行判断是否发言，可能产生模型费用。角色原有私聊和权限不会带入。"

internal fun groupRemovalMessage(kind: String, target: String, owner: String?): String = when {
    kind == "bots" -> "移除后，该 BOT 不再参与此群聊。"
    kind == "invites" -> "撤销后，对方无法使用这条邀请加入群聊。"
    kind == "members" && target == owner -> "解散后所有成员将无法打开这个群聊。"
    else -> "保存后立即生效。"
}

@Composable
internal fun GroupsScreen(
    client: GroupsClient, token: String, username: String, bots: List<Bot>, seed: Bot?,
    foreground: Boolean, onUnauthorized: (String) -> Unit, onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    var directory by remember { mutableStateOf<GroupDirectory?>(null) }
    var page by remember { mutableStateOf<GroupPage?>(null) }
    var selected by remember { mutableStateOf("") }
    var history by remember { mutableStateOf(emptyList<GroupLine>()) }
    var cursor by remember { mutableLongStateOf(0) }
    var creating by remember { mutableStateOf(seed != null) }
    var manage by remember { mutableStateOf(false) }
    var title by remember { mutableStateOf(seed?.let { "${it.name} 群聊" }.orEmpty()) }
    var role by remember { mutableStateOf(seed?.id.orEmpty()) }
    var inviteName by remember { mutableStateOf("") }
    var join by remember { mutableStateOf<GroupItem?>(null) }
    var removal by remember { mutableStateOf<Triple<String, String, String>?>(null) }
    var draft by remember { mutableStateOf("") }
    var mentionPicker by remember { mutableStateOf(false) }
    val pending = remember { mutableStateMapOf<String, Pair<String, String>>() }
    var busy by remember { mutableStateOf(false) }
    var readBusy by remember { mutableStateOf(false) }
    var readFailed by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var unavailable by remember { mutableStateOf(false) }
    var tailRequest by remember { mutableIntStateOf(0) }
    val readingHistory = selected.isNotEmpty() && !manage && !creating
    val historyScroll = key(selected) { rememberLazyListState() }
    val controlsScroll = key(selected, creating) { rememberLazyListState() }
    val renderedTail = remember(selected) { mutableIntStateOf(tailRequest) }
    val active by rememberUpdatedState(foreground)

    fun open(id: String) {
        selected = id
        page = null
        history = emptyList()
        cursor = 0
        manage = false
        draft = pending[id]?.second.orEmpty()
        mentionPicker = false
        error = ""
        readFailed = false
    }
    fun failure(e: Exception, target: String, write: Boolean) {
        if (e is CancellationException) throw e
        val code = (e as? GroupRequestException)?.code
        val status = (e as? GroupRequestException)?.status
        if (status == 401) {
            directory = null
            open("")
            unavailable = true
            onUnauthorized(token)
            return
        }
        if (status in setOf(404, 405) && target.isEmpty() && !write) unavailable = true
        if (!write && !unavailable && code != "group_not_found") {
            readFailed = true
            return
        }
        if (status == 404 && code == "group_not_found" && target.isNotEmpty()) open("")
        if (write && status == 409 && code == "group_roster_changed") pending.remove(target)
        error = when (code) {
            "group_not_found" -> "群聊已解散或你已不在群里。"
            "group_invite_not_found" -> "邀请已失效。请刷新收件。"
            "group_recipient_not_found" -> "此服务没有该账号。"
            "group_owner_required" -> "仅群主可以执行此操作。"
            "group_member_limit", "group_bot_limit", "group_limit", "group_history_full" -> "已达到群聊容量上限。"
            "group_message_changed" -> "这条消息的发送标识已使用。请刷新后核对。"
            "group_roster_changed" -> "群内 BOT 已更新，请核对点名后再发送。"
            "bot_not_found" -> "该角色已不可用。"
            else -> if (unavailable) "当前服务暂不支持群聊。"
                else "操作未确认，请刷新核对。消息可用原标识重试。"
        }
    }
    suspend fun refresh() {
        if (readBusy || busy || unavailable || !active) return
        val target = selected
        readBusy = true
        try {
            if (target.isEmpty()) {
                val result = client.directory(token)
                if (selected == target) {
                    directory = result
                    readFailed = false
                }
            } else {
                repeat(4) {
                    val result = client.page(token, target, cursor)
                    if (selected != target) return
                    page = result
                    readFailed = false
                    val viewport = historyScroll.layoutInfo
                    val following = history.isEmpty() ||
                        viewport.visibleItemsInfo.lastOrNull()?.index == viewport.totalItemsCount - 1
                    val visible = result.visibleMessages
                    if (visible.isNotEmpty()) {
                        history = history + visible
                        if (!manage && following) tailRequest++
                    }
                    cursor = result.cursor
                    if (!result.more) return
                }
            }
        } catch (e: Exception) {
            if (selected == target || e is CancellationException) failure(e, target, false)
        } finally {
            readBusy = false
        }
    }
    fun change(block: suspend () -> Unit) {
        if (busy || unavailable) return
        val target = selected
        busy = true
        error = ""
        scope.launch {
            try { block() }
            catch (e: Exception) { failure(e, target, true) }
            finally { busy = false }
            refresh()
        }
    }

    LaunchedEffect(client, token, selected, foreground) {
        if (!foreground) return@LaunchedEffect
        while (!unavailable) {
            refresh()
            delay(if (error.isEmpty() && !readFailed) 3_000 else 6_000)
        }
    }
    LaunchedEffect(historyScroll, readingHistory, tailRequest) {
        val requested = tailRequest
        if (readingHistory && history.isNotEmpty() && renderedTail.intValue != requested) {
            historyScroll.scrollToItem(history.size)
            renderedTail.intValue = requested
        }
    }
    BackHandler {
        if (!busy) {
            when {
                manage -> manage = false
                creating -> creating = false
                selected.isNotEmpty() -> open("")
                else -> onClose()
            }
        }
    }

    join?.let { item ->
        AlertDialog(onDismissRequest = { join = null }, title = { Text("加入${item.title}") },
            text = { Text(GROUP_NOTICE) },
            confirmButton = { TextButton(onClick = { join = null; change { client.join(token, item); open(item.id) } }) { Text("确认加入") } },
            dismissButton = { TextButton(onClick = { join = null }) { Text("取消") } })
    }
    removal?.let { (kind, target, label) ->
        AlertDialog(onDismissRequest = { removal = null }, title = { Text(label) },
            text = { Text(groupRemovalMessage(kind, target, page?.owner)) },
            confirmButton = { TextButton(onClick = {
                removal = null
                val id = selected
                change { client.remove(token, id, kind, target); if (kind == "members" && target == username) open("") }
            }) { Text("确认") } },
            dismissButton = { TextButton(onClick = { removal = null }) { Text("取消") } })
    }

    val detail = page
    val mentionableBots = detail?.bots.orEmpty().filter { it.available }
    if (mentionPicker && readingHistory) {
        AlertDialog(
            onDismissRequest = { mentionPicker = false },
            title = { Text("@ BOT") },
            text = {
                LazyColumn(Modifier.heightIn(max = 240.dp)) {
                    if (mentionableBots.isEmpty()) item { Text("暂无可点名的 BOT") }
                    items(mentionableBots, key = { it.id }) { bot ->
                        val next = appendGroupBotMention(draft, bot.id)
                        TextButton(modifier = Modifier.fillMaxWidth(), enabled = next != null && !busy, onClick = {
                            if (next != null) draft = next
                            mentionPicker = false
                        }) {
                            Column(Modifier.fillMaxWidth()) {
                                Text(bot.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(bot.id, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { mentionPicker = false }) { Text("取消") } },
        )
    }
    Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = !busy, onClick = {
                when {
                    manage -> manage = false
                    creating -> creating = false
                    selected.isNotEmpty() -> open("")
                    else -> onClose()
                }
            }) { Text("返回") }
            Box(Modifier.weight(1f)) {
                if (selected.isNotEmpty()) Text(
                    detail?.title ?: "正在读取群聊…",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TextButton(enabled = !busy && !readBusy && !unavailable, onClick = { scope.launch { refresh() } }) { Text("刷新") }
        }
        if (detail != null && !creating) Row {
            TextButton(onClick = { manage = !manage }) { Text(if (manage) "返回消息" else "成员与 BOT") }
            if (readingHistory && history.isNotEmpty()) TextButton(onClick = { tailRequest++ }) { Text("最新消息") }
        }
        if (busy || readBusy && page == null && directory == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
        if (readFailed) Text("无法读取群聊，请重试。", color = MaterialTheme.colorScheme.error)
        LazyColumn(state = if (readingHistory) historyScroll else controlsScroll, modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (creating) {
                item {
                    Text("邀请群聊", style = MaterialTheme.typography.headlineSmall)
                    Text(GROUP_NOTICE)
                    OutlinedTextField(title, { if (it.length <= 160 && it.codePointCount(0, it.length) <= 80) title = it },
                        label = { Text("群名") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
                items(bots, key = { it.id }) { bot ->
                    TextButton(enabled = !busy, onClick = { role = bot.id }) { Text((if (role == bot.id) "已选 · " else "") + bot.name) }
                }
                item {
                    Button(enabled = title.isNotBlank() && role.isNotEmpty() && !busy && !unavailable, onClick = {
                        change { val group = client.create(token, title.trim(), role); creating = false; open(group.id); manage = true }
                    }) { Text("创建群聊") }
                }
            } else if (selected.isEmpty()) {
                item {
                    Text("群聊", style = MaterialTheme.typography.headlineSmall)
                    TextButton(enabled = !unavailable && !busy && bots.isNotEmpty(), onClick = { creating = true }) { Text("新建群聊") }
                    Text("邀请收件", style = MaterialTheme.typography.titleMedium)
                    if (directory?.invitations?.isEmpty() == true) Text("暂无邀请")
                }
                items(directory?.invitations.orEmpty(), key = { "invite-${it.id}" }) { item ->
                    OutlinedButton(enabled = !busy, onClick = { join = item }) { Text("${item.title} · ${item.owner} 邀请你") }
                }
                item {
                    Text("我的群聊", style = MaterialTheme.typography.titleMedium)
                    if (directory?.groups?.isEmpty() == true) Text("暂无群聊")
                }
                items(directory?.groups.orEmpty(), key = { it.id }) { item ->
                    TextButton(enabled = !busy, onClick = { open(item.id) }) { Text(item.title) }
                }
            } else {
                item {
                    Text(GROUP_NOTICE)
                }
                if (manage && detail != null) {
                    item { Text("成员 · 群主 ${detail.owner}", style = MaterialTheme.typography.titleMedium) }
                    items(detail.members) { person ->
                        Row { Text(person, Modifier.weight(1f))
                            if (detail.owner == username && person != username) TextButton(enabled = !busy, onClick = {
                                removal = Triple("members", person, "移除 $person")
                            }) { Text("移除") }
                        }
                    }
                    item { Text("BOT", style = MaterialTheme.typography.titleMedium) }
                    items(detail.bots, key = { it.id }) { bot ->
                        Row { Text(bot.name + if (bot.available) "" else " · 不可用", Modifier.weight(1f))
                            if (detail.owner == username) TextButton(enabled = !busy, onClick = {
                                removal = Triple("bots", bot.id, "移除 ${bot.name}")
                            }) { Text("移除") }
                        }
                    }
                    if (detail.owner == username) {
                        items(bots.filter { candidate -> detail.bots.none { it.id == candidate.id && it.available } }, key = { "add-${it.id}" }) { bot ->
                            TextButton(enabled = !busy, onClick = { change { client.addBot(token, selected, bot.id) } }) { Text("添加 ${bot.name}") }
                        }
                        item {
                            OutlinedTextField(inviteName, { if (it.length <= 64) inviteName = it },
                                label = { Text("同一服务的账号名") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                            TextButton(enabled = inviteName.isNotBlank() && !busy, onClick = {
                                change { client.invite(token, selected, inviteName.trim()); inviteName = "" }
                            }) { Text("发送邀请") }
                        }
                        items(detail.invitations, key = { it.id }) { invite ->
                            Row { Text("${invite.username} · 待加入", Modifier.weight(1f))
                                TextButton(enabled = !busy, onClick = { removal = Triple("invites", invite.id, "撤销邀请") }) { Text("撤销") }
                            }
                        }
                    }
                    item {
                        val label = if (detail.owner == username) "解散群聊" else "离开群聊"
                        TextButton(enabled = !busy, onClick = { removal = Triple("members", username, label) }) { Text(label) }
                    }
                } else {
                    if (detail != null && history.isEmpty()) item { Text("暂无消息") }
                    items(history, key = { it.seq }) { line ->
                        val isBot = line.kind != "human"
                        Text((if (isBot) "BOT · " else "成员 · ") + line.author, style = MaterialTheme.typography.labelLarge)
                        Text(if (line.kind != "decision") line.text else when (line.state) {
                            "busy" -> "模型繁忙，本条未生成"
                            "interrupted" -> "本条模型处理已中断"
                            else -> "本条模型处理失败"
                        })
                    }
                }
            }
        }
        if (selected.isNotEmpty() && detail != null && !creating && !manage) {
            val unresolved = pending[selected]
            OutlinedTextField(draft, { if (it.length <= 2400 && it.codePointCount(0, it.length) <= 1200) draft = it },
                enabled = !busy && unresolved == null,
                label = { Text("群聊消息") }, maxLines = 4, modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (unresolved == null && mentionableBots.isNotEmpty()) TextButton(enabled = !busy, onClick = {
                    keyboard?.hide()
                    mentionPicker = true
                }) { Text("@ BOT") }
                Button(enabled = !busy && (unresolved != null || draft.isNotBlank() && draft.codePointCount(0, draft.length) <= 1200), onClick = {
                    val id = selected
                    val message = unresolved ?: (UUID.randomUUID().toString() to draft.trim())
                    pending[id] = message
                    change {
                        client.send(token, id, message.first, message.second)
                        pending.remove(id)
                        draft = ""
                    }
                }) { Text(if (unresolved == null) "发送" else "用原标识重试") }
                if (unresolved != null) TextButton(enabled = !busy, onClick = { pending.remove(selected); draft = "" }) { Text("放弃重试") }
            }
        }
    }
}
