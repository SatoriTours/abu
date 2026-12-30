package local.abu.ui.components

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import kotlinx.serialization.json.*
import local.abu.ui.model.StagedChatDocument
import local.abu.ui.model.stageChatDocument
import java.util.UUID
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.platform.LocalWindowInfo
import local.abu.ui.model.GroupComposerStore
import local.abu.ui.model.PendingSend

private const val GROUP_PROMPT_LIMIT = 48 * 1024
private fun GroupAttachment.canAsk() = !unavailable && (mime.startsWith("image/") || promptBytes in 1..GROUP_PROMPT_LIMIT)
private fun GroupAttachment.askScope() =
    if (mime.startsWith("image/")) "整张图片" else "$promptBytes 字节解析正文"
private fun GroupBotInfo.targetLabel() = modelLabel.ifBlank { modelId.ifBlank { "服务默认模型" } }

private const val GROUP_NOTICE = "加入后可见完整群历史。BOT 依群设置参与，可能产生模型费用。角色原有权限不会带入。"

internal fun groupRemovalMessage(kind: String, target: String, owner: String?): String = when {
    kind == "bots" -> "移除后，该 BOT 不再参与此群聊。"
    kind == "invites" -> "撤销后，对方无法使用这条邀请加入群聊。"
    kind == "members" && target == owner -> "解散后所有成员将无法打开这个群聊。"
    else -> "保存后立即生效。"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GroupsScreen(
    client: GroupsClient, token: String, username: String, bots: List<Bot>, seed: Bot?, initialGroup: String, composer: GroupComposerStore,
    foreground: Boolean, onUnauthorized: (String) -> Unit, onNoticeCleared: (String) -> Unit, onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    var directory by remember { mutableStateOf<GroupDirectory?>(null) }
    var page by remember { mutableStateOf<GroupPage?>(null) }
    var selected by remember { mutableStateOf(initialGroup) }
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
    var unresolved by remember { mutableStateOf<PendingSend?>(null) }
    var storageFailed by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf(false) }
    var older by remember { mutableStateOf(false) }
    var caughtUp by remember { mutableStateOf(false) }
    var refreshSerial by remember { mutableIntStateOf(0) }
    var acknowledged by remember { mutableStateOf<Pair<String, Long>?>(null) }
    var selection by remember { mutableIntStateOf(0) }
    var mentionPicker by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var readBusy by remember { mutableStateOf(false) }
    var readFailed by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var unavailable by remember { mutableStateOf(false) }
    var tailRequest by remember { mutableIntStateOf(0) }
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var changeCursor by remember { mutableStateOf<Long?>(null) }
    var actionLine by remember { mutableStateOf<GroupLine?>(null) }
    var editLine by remember { mutableStateOf<GroupLine?>(null) }
    var edited by remember { mutableStateOf("") }
    var withdrawal by remember { mutableStateOf<GroupLine?>(null) }
    var quote by remember { mutableStateOf<GroupLine?>(null) }
    var picks by remember { mutableStateOf(setOf<Long>()) }
    var forwarding by remember { mutableStateOf<List<GroupLine>>(emptyList()) }
    var destination by remember { mutableStateOf<GroupItem?>(null) }
    var groupOptions by remember { mutableStateOf(false) }
    var modePicker by remember { mutableStateOf(false) }
    var hostPicker by remember { mutableStateOf(false) }
    var botLimit by remember { mutableStateOf<GroupBotInfo?>(null) }
    var staged by remember { mutableStateOf<Pair<String, StagedChatDocument>?>(null) }
    var attachment by remember { mutableStateOf<GroupAttachment?>(null) }
    var filePickerOwner by remember { mutableStateOf<Int?>(null) }
    var preview by remember { mutableStateOf<Pair<GroupAttachment, ByteArray>?>(null) }
    var askPicker by remember { mutableStateOf(false) }
    var askConfirm by remember { mutableStateOf(false) }
    var askBot by remember { mutableStateOf<GroupBotInfo?>(null) }
    val readingHistory = selected.isNotEmpty() && !manage && !creating
    val historyScroll = key(selected) { rememberLazyListState() }
    val controlsScroll = key(selected, creating) { rememberLazyListState() }
    val renderedTail = remember(selected) { mutableIntStateOf(tailRequest) }
    val focused = LocalWindowInfo.current.isWindowFocused
    val active by rememberUpdatedState(foreground)
    val atLatest by remember(historyScroll, history) {
        derivedStateOf {
            val info = historyScroll.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()
            val seq = history.lastOrNull()?.seq
            seq != null && last?.key == seq && last.offset + last.size <= info.viewportEndOffset
        }
    }

    fun loadComposer(id: String) {
        draft = composer.draft(id)
        storageFailed = false
        unresolved = if (id.isEmpty()) null else try {
            composer.ticket(id)
        } catch (_: Exception) {
            storageFailed = true
            null
        }
    }

    fun edit(value: String) {
        try {
            composer.edit(selected, value)
            draft = value
        } catch (_: Exception) {
            error = "无法保存本机群聊草稿。"
        }
    }

    fun finish(id: String, message: PendingSend, confirmed: Boolean) {
        composer.finish(id, message, confirmed)
        if (selected == id) loadComposer(id)
    }

    LaunchedEffect(composer) { loadComposer(selected) }

    fun open(id: String) {
        selection++
        selected = id
        page = null
        history = emptyList()
        cursor = 0
        changeCursor = null
        actionLine = null
        editLine = null
        withdrawal = null
        quote = null
        picks = emptySet()
        forwarding = emptyList()
        destination = null
        staged = null
        attachment = null
        preview = null
        askBot = null
        askPicker = false
        askConfirm = false
        manage = false
        loadComposer(id)
        older = false
        caughtUp = false
        acknowledged = null
        discard = false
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
        if (status == 404 && code == "group_not_found" && target.isNotEmpty()) {
            onNoticeCleared(target)
            open("")
        }
        error = when (code) {
            "group_not_found" -> "群聊已解散或你已不在群里。"
            "group_invite_not_found" -> "邀请已失效。请刷新收件。"
            "group_recipient_not_found" -> "此服务没有该账号。"
            "group_owner_required" -> "仅群主可以执行此操作。"
            "group_member_limit", "group_bot_limit", "group_limit", "group_history_full" -> "已达到群聊容量上限。"
            "group_message_changed" -> "这条消息的发送标识已使用。请刷新后核对。"
            "invalid_group_message", "invalid_group_request" -> "服务拒绝了这条消息。请修改后再发送。"
            "group_roster_changed" -> "群内 BOT 已更新，请核对点名后再发送。"
            "material_model_changed" -> "模型目标已改变，请重新选择并确认。"
            "group_model_unavailable" -> "所选 BOT 当前无法参与，请重新选择。"
            "pdf_ocr_unavailable" -> "服务器缺少 Tesseract 或所选语言包。"
            "pdf_ocr_no_text", "pdf_ocr_failed", "pdf_ocr_limit", "pdf_extraction_timeout" -> "本地 OCR 未完整识别。请检查扫描、语言或页数后重试。"
            "group_question_limit" -> "材料解析内容超过 48 KiB，可作为普通附件发送。"
            "group_message_not_found" -> "原消息已失效。"
            "group_attachment_limit" -> "群附件容量已满。"
            "group_material_unavailable", "group_attachment_not_found" -> "群附件已失效或无法用于此模型。"
            "group_revision_changed" -> "消息已更新，请核对最新版。"
            "bot_not_found" -> "该角色已不可用。"
            else -> if (unavailable) "当前服务暂不支持群聊。"
                else "操作未确认，请刷新核对。消息可用原标识重试。"
        }
    }
    suspend fun refresh(earlier: Boolean = false, latest: Boolean = false) {
        if (readBusy || busy || unavailable || !active) return
        val target = selected
        val requested = selection
        readBusy = true
        try {
            if (target.isEmpty()) {
                val result = client.directory(token)
                if (selection == requested) {
                    directory = result
                    readFailed = false
                }
                return
            }
            val previous = if (latest) null else page
            val before = if (earlier) history.firstOrNull()?.seq ?: return else 0
            val result = if (previous != null && previous.generation == null) client.page(token, target, cursor)
                else client.timeline(token, target, previous?.generation, after = if (earlier) 0 else cursor, before = before, changes = changeCursor)
            if (selection != requested) return
            val following = history.isEmpty() || atLatest
            page = result
            readFailed = false
            val visible = result.visibleMessages
            when {
                previous == null || result.reset -> {
                    if (result.reset) preview = null
                    changeCursor = result.changes
                    history = visible
                    cursor = result.cursor
                    older = result.generation != null && result.more
                    caughtUp = result.generation != null || !result.more
                    if (readingHistory && visible.isNotEmpty()) tailRequest++
                }
                earlier -> {
                    history = visible + history
                    older = result.more
                }
                else -> {
                    val patches = result.patches.associateBy { it.seq }
                    history = (history + visible).map { row ->
                        val line = patches[row.seq] ?: row
                        val target = patches[line.quote]
                        if (target == null) line else line.copy(quoteText = if (target.withdrawn) "原消息已失效"
                            else target.text.ifBlank { target.attachment?.name.orEmpty() })
                    }
                    preview?.let { (file, _) ->
                        if (result.patches.any { it.attachment?.id == file.id && it.attachment?.unavailable == true } ||
                            patches.values.any { it.withdrawn } && history.none { it.attachment?.id == file.id && it.attachment?.unavailable == false }) {
                            preview = null
                        }
                    }
                    changeCursor = result.changes
                    cursor = result.cursor
                    caughtUp = !result.more && !result.changesMore
                    if (visible.isNotEmpty() && readingHistory && following) tailRequest++
                }
            }
            refreshSerial++
            val message = unresolved
            if (message != null) {
                val saved = client.receipt(token, target, message.id)
                if (selection == requested && saved != null) {
                    val matches = if (saved.revised || message.attachment.isNotEmpty() || message.quoteId.isNotEmpty()) {
                        client.verifyReceipt(token, target, message.id, message.text, message.quoteId.toLongOrNull() ?: 0,
                            message.attachment, message.askBot, message.askTarget)
                    } else saved.text == message.text
                    if (selection != requested) return
                    finish(target, message, confirmed = matches)
                    if (matches) { attachment = null; quote = null; askBot = null }
                    error = if (matches) "" else "这条消息的发送标识已使用，原草稿已保留。"
                }
            }
        } catch (e: Exception) {
            if (selection == requested || e is CancellationException) failure(e, target, false)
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

    fun sendGroupMessage() {
        val id = selected
        val ticket = unresolved
        val file = attachment
        val bot = askBot
        val quoted = quote?.seq ?: 0
        if (ticket == null && bot != null && (draft.isBlank() || file?.canAsk() != true)) return
        change {
            val message = composer.prepare(id, quoted, file?.id.orEmpty(), bot?.id.orEmpty(), bot?.destination.orEmpty())
            unresolved = message
            try {
                client.send(token, id, message.id, message.text, message.quoteId.toLongOrNull() ?: 0,
                    message.attachment, message.askBot, message.askTarget)
            } catch (e: GroupRequestException) {
                if (e.code in setOf("material_model_changed", "group_model_unavailable", "group_question_limit", "group_material_unavailable")) askBot = null
                if (e.code in setOf("group_message_changed", "material_model_changed", "group_model_unavailable", "group_question_limit", "group_material_unavailable", "group_attachment_not_found", "group_message_not_found") || ticket == null &&
                    e.code in setOf("invalid_group_message", "invalid_group_request", "group_roster_changed", "group_history_full", "group_not_found")) {
                    finish(id, message, confirmed = false)
                }
                throw e
            }
            finish(id, message, confirmed = true)
            quote = null
            attachment = null
            askBot = null
        }
    }

    LaunchedEffect(client, token, selected, foreground) {
        if (!foreground) return@LaunchedEffect
        while (!unavailable) {
            refresh()
            delay(if (selected.isNotEmpty() && page != null && !caughtUp && !readFailed) 150 else if (!readFailed) 3_000 else 6_000)
        }
    }
    LaunchedEffect(historyScroll, readingHistory, tailRequest) {
        val requested = tailRequest
        if (readingHistory && history.isNotEmpty() && renderedTail.intValue != requested) {
            historyScroll.scrollToItem(history.lastIndex + if (older) 2 else 1)
            renderedTail.intValue = requested
        }
    }
    val seen = if (foreground && focused && readingHistory && caughtUp && atLatest && !mentionPicker &&
        !discard && removal == null && preview == null && editLine == null && withdrawal == null &&
        forwarding.isEmpty() && !groupOptions && !askPicker && !askConfirm && staged == null && !readFailed) history.lastOrNull()?.seq else null
    val generation = page?.generation
    LaunchedEffect(selected, generation, seen, refreshSerial) {
        if (seen == null || generation == null || acknowledged == (generation to seen)) return@LaunchedEffect
        try {
            client.acknowledge(token, selected, seen, generation)
            acknowledged = generation to seen
            onNoticeCleared(selected)
        } catch (e: CancellationException) {
            throw e
        } catch (e: GroupRequestException) {
            if (e.status == 401) onUnauthorized(token)
            else if (e.code == "group_not_found") {
                open("")
                error = "群聊已解散或你已不在群里。"
            }
        } catch (_: Exception) {
            // The next refresh retries the read receipt.
        }
    }
    fun backFromGroup() {
        if (initialGroup.isNotEmpty()) onClose() else open("")
    }

    BackHandler {
        if (!busy) {
            when {
                manage -> manage = false
                creating -> creating = false
                selected.isNotEmpty() -> backFromGroup()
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
                change {
                    client.remove(token, id, kind, target)
                    if (kind == "members" && target == username) {
                        onNoticeCleared(id)
                        open("")
                    }
                }
            }) { Text("确认") } },
            dismissButton = { TextButton(onClick = { removal = null }) { Text("取消") } })
    }

    suspend fun act(op: String, body: JsonObjectBuilder.() -> Unit = {}) =
        client.action(token, selected, buildJsonObject { put("op", op); body() })

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val owner = filePickerOwner
        filePickerOwner = null
        if (uri != null && owner == selection) change {
            val item = stageChatDocument(context.applicationContext, uri, allowImages = true)
            if (owner == selection) staged = UUID.randomUUID().toString() to item
        }
    }

    fun jump(seq: Long) {
        if (busy || readBusy) return
        val id = selected
        val owner = selection
        readBusy = true
        scope.launch {
            try {
                val loaded = history.indexOfFirst { it.seq == seq }
                val atIndex = if (loaded >= 0) loaded else {
                    val result = client.at(token, id, seq)
                    if (owner != selection) return@launch
                    history = result.visibleMessages
                    page = result
                    cursor = result.cursor
                    older = true
                    caughtUp = !result.more
                    changeCursor = result.changes
                    0
                }
                historyScroll.scrollToItem(atIndex + if (older) 2 else 1)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (owner == selection) error = "原消息不可用。"
            } finally { readBusy = false }
        }
    }

    val detail = page
    val mentionableBots = detail?.bots.orEmpty().filter { it.available }
    if (mentionPicker && readingHistory) {
        AlertDialog(
            onDismissRequest = { mentionPicker = false },
            title = { Text("点名") },
            text = {
                LazyColumn(Modifier.heightIn(max = 240.dp)) {
                    items(detail?.members.orEmpty().filter { it != username }, key = { "person:$it" }) { person ->
                        val next = draft.trimEnd() + " @{$person} "
                        TextButton(enabled = next.codePointCount(0, next.length) <= 1200, onClick = {
                            edit(next.trimStart()); mentionPicker = false
                        }) { Text("成员 · $person") }
                    }
                    items(mentionableBots, key = { it.id }) { bot ->
                        val next = appendGroupBotMention(draft, bot.id)
                        TextButton(modifier = Modifier.fillMaxWidth(), enabled = next != null && !busy, onClick = {
                            if (next != null) edit(next)
                            mentionPicker = false
                        }) {
                            Column(Modifier.fillMaxWidth()) {
                                Text("BOT · ${bot.name}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(bot.id, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { mentionPicker = false }) { Text("取消") } },
        )
    }
    val modes = linkedMapOf("mentions" to "仅点名", "smart" to "智能参与", "host" to "主持人", "paused" to "暂停 AI")
    if (groupOptions && detail != null) AlertDialog(
        onDismissRequest = { groupOptions = false }, title = { Text("群聊设置") },
        text = { Column {
            Text("BOT 模式 · ${modes[detail.mode] ?: "智能参与"}")
            TextButton(enabled = !busy, onClick = {
                groupOptions = false
                change {
                    act("mute") { put("muted", !detail.muted) }
                    if (!detail.muted) onNoticeCleared(detail.id)
                }
            }) { Text(if (detail.muted) "关闭免打扰" else "开启免打扰") }
            if (detail.owner == username) TextButton(onClick = { groupOptions = false; modePicker = true }) { Text("设置 BOT 模式") }
        } }, confirmButton = { TextButton(onClick = { groupOptions = false }) { Text("关闭") } })
    if (modePicker || hostPicker) AlertDialog(onDismissRequest = { modePicker = false; hostPicker = false },
        title = { Text(if (hostPicker) "选择主持 BOT" else "BOT 发言模式") },
        text = { LazyColumn(Modifier.heightIn(max = 260.dp)) {
            if (hostPicker) items(mentionableBots.filter { it.limit != "paused" }) { bot ->
                TextButton(onClick = { hostPicker = false; change {
                    act("mode") { put("mode", "host"); put("host", bot.id) }
                } }) { Text("${bot.name} · ${bot.id}") }
            } else items(modes.entries.toList()) { (value, label) ->
                TextButton(onClick = {
                    modePicker = false
                    if (value == "host") hostPicker = true
                    else change { act("mode") { put("mode", value) } }
                }) { Text(label) }
            }
        } }, confirmButton = { TextButton(onClick = { modePicker = false; hostPicker = false }) { Text("取消") } })
    botLimit?.let { bot -> AlertDialog(onDismissRequest = { botLimit = null }, title = { Text(bot.name) },
        text = { Column {
            listOf("inherit" to "跟随群设置", "mentions" to "仅点名", "paused" to "暂停").forEach { (value, label) ->
                TextButton(onClick = { botLimit = null; change {
                    act("botLimit") { put("botId", bot.id); put("limit", value) }
                } }) { Text(label) }
            }
        } }, confirmButton = { TextButton(onClick = { botLimit = null }) { Text("取消") } }) }
    actionLine?.let { line -> AlertDialog(onDismissRequest = { actionLine = null }, title = { Text("消息操作") },
        text = { Column {
            TextButton(onClick = { clipboard.setText(AnnotatedString(line.text)); actionLine = null }) { Text("复制") }
            if (!line.withdrawn && detail?.mode?.isNotEmpty() == true) {
                TextButton(onClick = { quote = line; actionLine = null }) { Text("引用") }
                TextButton(onClick = { picks = setOf(line.seq); actionLine = null }) { Text("多选") }
                TextButton(onClick = { forwarding = listOf(line); destination = null; actionLine = null }) { Text("转发") }
                if (line.kind == "human" && line.author == username) {
                    TextButton(onClick = { editLine = line; edited = line.text; actionLine = null }) { Text("编辑") }
                    TextButton(onClick = { withdrawal = line; actionLine = null }) { Text("撤回") }
                }
            }
        } }, confirmButton = { TextButton(onClick = { actionLine = null }) { Text("关闭") } }) }
    editLine?.let { line -> AlertDialog(onDismissRequest = { editLine = null }, title = { Text("编辑消息") },
        text = { OutlinedTextField(edited, { if (it.codePointCount(0, it.length) <= 1200) edited = it }, maxLines = 5) },
        confirmButton = { TextButton(enabled = !busy && edited.isNotBlank(), onClick = {
            change {
                act("edit") { put("seq", line.seq); put("revision", line.revision); put("text", edited) }
                editLine = null
            }
        }) { Text("保存") } }, dismissButton = { TextButton(onClick = { editLine = null }) { Text("取消") } }) }
    withdrawal?.let { line -> AlertDialog(onDismissRequest = { withdrawal = null }, title = { Text("撤回这条消息？") },
        confirmButton = { TextButton(enabled = !busy, onClick = { change {
            act("withdraw") { put("seq", line.seq); put("revision", line.revision) }
            withdrawal = null
        } }) { Text("确认撤回") } }, dismissButton = { TextButton(onClick = { withdrawal = null }) { Text("取消") } }) }
    if (forwarding.isNotEmpty()) {
        val batch = forwarding
        val request = remember(batch, destination) { UUID.randomUUID().toString() }
        LaunchedEffect(batch) { try { directory = client.directory(token) } catch (e: Exception) { failure(e, selected, true) } }
        AlertDialog(onDismissRequest = { forwarding = emptyList() }, title = { Text("转发预览") },
            text = { LazyColumn(Modifier.heightIn(max = 300.dp)) {
                items(batch) { Text("${it.author} · ${it.text.ifBlank { it.attachment?.name.orEmpty() }}") }
                item { Text(destination?.let { "发送到 ${it.title}" } ?: "选择群聊") }
                items(directory?.groups.orEmpty()) { group -> TextButton(onClick = { destination = group }) { Text(group.title) } }
            } },
            confirmButton = { TextButton(enabled = !busy && destination != null, onClick = {
                val group = destination ?: return@TextButton
                change {
                    act("forward") { put("destination", group.id); put("id", request)
                        putJsonArray("messages") { batch.forEach { add(it.seq) } }
                        putJsonArray("revisions") { batch.forEach { add(it.revision) } }
                    }
                    forwarding = emptyList(); picks = emptySet()
                }
            }) { Text("确认转发") } }, dismissButton = { TextButton(onClick = { forwarding = emptyList() }) { Text("取消") } })
    }
    var knowledgeOpen by remember(client, token, selected) { mutableStateOf(false) }
    if (knowledgeOpen && detail != null) GroupKnowledgeDialog(client, token, detail,
        onSent = { knowledgeOpen = false }, close = { knowledgeOpen = false })

    var groupOCR by remember(staged?.first) { mutableStateOf("") }
    staged?.let { (id, file) -> AlertDialog(onDismissRequest = { if (!busy) staged = null }, title = { Text("添加群附件") },
        text = { Column {
            Text("${file.name}\n${file.bytes.size} 字节")
            if (file.name.endsWith(".pdf",true)) {
                Text("扫描 PDF 可选择服务器本地 OCR。识别失败不会上传部分正文。")
                for ((language,label) in listOf("" to "不使用 OCR", "eng" to "本地 OCR 英语", "eng+chi_sim" to "本地 OCR 中英")) {
                    FilterChip(selected = groupOCR == language, enabled = !busy,
                        onClick = { groupOCR = language }, label = { Text(label) })
                }
            }
        } },
        confirmButton = { TextButton(enabled = !busy, onClick = { change {
            val previous = attachment
            attachment = client.upload(token, selected, id, file.name, file.bytes, groupOCR)
            askBot = null
            if (previous != null) client.discardAttachment(token, selected, previous)
            staged = null
        } }) { Text("确认上传") } }, dismissButton = { TextButton(enabled = !busy, onClick = { staged = null }) { Text("取消") } }) }
    preview?.let { (item, bytes) ->
        val ask: (() -> Unit)? = if (item.canAsk() && page?.mode != "paused" && unresolved == null) { {
            change {
                attachment?.takeIf { it.id != item.id }?.let { client.discardAttachment(token, selected, it) }
                attachment = item
                askBot = null
                askPicker = true
                preview = null
            }
        } } else null
        GroupAttachmentPreview(item, bytes, reload = { client.file(token, selected, item) }, ask = ask, close = { preview = null })
    }
    if (askPicker && attachment != null) AlertDialog(onDismissRequest = { askPicker = false }, title = { Text("选择问答模型") },
        text = { LazyColumn(Modifier.heightIn(max = 240.dp)) {
            item { attachment?.let { Text("材料 · ${it.name}\n${it.askScope()}") } }
            items(mentionableBots.filter { it.limit != "paused" && it.destination.isNotBlank() }) { bot ->
                TextButton(onClick = { askBot = bot; askPicker = false }) {
                    Text("${bot.name} · ${bot.targetLabel()}")
                }
            }
        } }, confirmButton = { TextButton(onClick = { askPicker = false }) { Text("取消") } })
    val questionFile = attachment
    val questionBot = askBot
    if (askConfirm && questionFile != null && questionBot != null) {
        fun cancelQuestion() {
            askConfirm = false
            askBot = null
        }
        AlertDialog(
            onDismissRequest = { cancelQuestion() },
            title = { Text("确认问答") },
            text = {
                Column(Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("材料 · ${questionFile.name}")
                    Text(questionFile.askScope())
                    Text("BOT · ${questionBot.name}")
                    Text("模型 · ${questionBot.targetLabel()}")
                    Text("可能产生模型费用。")
                }
            },
            confirmButton = {
                TextButton(enabled = !busy && !storageFailed && draft.isNotBlank() && questionFile.canAsk(), onClick = {
                    askConfirm = false
                    sendGroupMessage()
                }) { Text("确认问答") }
            },
            dismissButton = { TextButton(onClick = { cancelQuestion() }) { Text("取消") } },
        )
    }
    Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = !busy, onClick = {
                when {
                    manage -> manage = false
                    creating -> creating = false
                    selected.isNotEmpty() -> backFromGroup()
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
        if (detail != null && !creating) FlowRow {
            if (detail.mode.isNotEmpty()) TextButton(onClick = { groupOptions = true }) { Text("群设置") }
            if (picks.isNotEmpty()) {
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString(history.filter { it.seq in picks }.joinToString("\n") { "${it.author} · ${it.text}" }))
                    picks = emptySet()
                }) { Text("复制所选") }
                TextButton(onClick = { forwarding = history.filter { it.seq in picks && !it.withdrawn }; destination = null }) { Text("转发所选") }
                TextButton(onClick = { picks = emptySet() }) { Text("取消选择") }
            }
            TextButton(onClick = { manage = !manage }) { Text(if (manage) "返回消息" else "成员与 BOT") }
            if (readingHistory && history.isNotEmpty()) TextButton(onClick = { if (!readBusy && !busy) scope.launch { refresh(latest = true) }; tailRequest++ }) { Text("最新消息") }
        }
        if (busy || readBusy && page == null && directory == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
        if (storageFailed) Text("无法读取本机待确认消息。", color = MaterialTheme.colorScheme.error)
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
                            if (detail.owner == username && detail.mode.isNotEmpty()) TextButton(onClick = { botLimit = bot }) { Text("限制") }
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
                    if (older) item(key = "older") {
                        TextButton(enabled = !readBusy && !busy, onClick = { scope.launch { refresh(earlier = true) } }) { Text("更早消息") }
                    }
                    if (detail != null && history.isEmpty()) item { Text("暂无消息") }
                    items(history, key = { it.seq }) { line ->
                        Column {
                            val isBot = line.kind != "human"
                            FlowRow(verticalArrangement = Arrangement.Center) {
                                Text((if (isBot) "BOT · " else "成员 · ") + line.author + "  " + line.at.take(16).replace('T',' '),
                                    style = MaterialTheme.typography.labelLarge)
                                if (picks.isEmpty()) TextButton(onClick = { actionLine = line }) { Text("操作") }
                                else Checkbox(checked = line.seq in picks, onCheckedChange = {
                                    if (it && picks.size < 10) picks = picks + line.seq
                                    else if (!it) picks = picks - line.seq
                                })
                            }
                            if (line.forwardedBy.isNotEmpty()) Text("转发自 ${line.forwardedBy}")
                            if (line.quote > 0) TextButton(onClick = { jump(line.quote) }) {
                                Text(listOf(line.quoteAuthor,line.quoteText).filter { it.isNotEmpty() }.joinToString(" · "),
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            Text(if (line.kind != "decision") line.text else when (line.state) {
                                "busy" -> "模型繁忙，本条未生成"
                                "interrupted" -> "本条模型处理已中断"
                                "material_model_changed" -> "模型目标已改变，请重新确认问答"
                                "bot_unavailable", "model_unavailable" -> "所选 BOT 或模型当前不可用"
                                else -> "本条模型处理失败"
                            })
                            line.knowledgeSources.forEach { cite ->
                            Text(cite.value("name") + (cite.number("page")?.let { " · 第 ${it} 页" } ?: " · 段 ${cite.value("segment")}"),
                                style = MaterialTheme.typography.labelSmall)
                        }
                        line.attachment?.let { file -> TextButton(enabled = !busy && !file.unavailable, onClick = {
                                change { preview = file to client.file(token, selected, file) }
                            }) { Text(if (file.unavailable) "${file.name} · 已失效" else file.name) } }
                        }
                    }
                }
            }
        }
        if (selected.isNotEmpty() && detail != null && !creating && !manage) {
            val ticket = unresolved
            if (ticket != null) Text("此消息的保存结果待确认。")
            OutlinedTextField(ticket?.text ?: draft, { if (it.codePointCount(0, it.length) <= 1200) edit(it) },
                enabled = !busy && ticket == null && !storageFailed,
                label = { Text("群聊消息") }, maxLines = 4, modifier = Modifier.fillMaxWidth())
            quote?.takeIf { ticket == null }?.let { line ->
                TextButton(onClick = { quote = null }) { Text("引用 ${line.author} · 取消") }
            }
            attachment?.takeIf { ticket == null }?.let { file ->
                TextButton(enabled = !busy, onClick = { change {
                    client.discardAttachment(token, selected, file)
                    attachment = null; askBot = null
                } }) { Text("${file.name} · 移除") }
                if (file.promptBytes > GROUP_PROMPT_LIMIT) Text("解析内容超过 48 KiB，可发送普通附件。")
            }
            askBot?.let { Text("问答 · ${it.name} · ${it.targetLabel()}，可能产生模型费用。") }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (ticket == null && (mentionableBots.isNotEmpty() || detail.mode.isNotEmpty())) TextButton(enabled = !busy && !storageFailed, onClick = {
                    keyboard?.hide()
                    mentionPicker = true
                }) { Text(if (detail.mode.isEmpty()) "@ BOT" else "@ 点名") }
                if (ticket == null && detail.mode.isNotEmpty()) {
                    TextButton(enabled = !busy, onClick = {
                        filePickerOwner = selection
                        filePicker.launch(arrayOf("image/*", "application/pdf", "text/*", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"))
                    }) { Text("附件") }
                    TextButton(enabled = !busy, onClick = { knowledgeOpen = true }) { Text("群知识库") }
                    if (attachment?.canAsk() == true && detail.mode != "paused") TextButton(onClick = { askPicker = true }) { Text("文档问答") }
                }
                Button(enabled = !busy && !storageFailed && (ticket != null || draft.isNotBlank() || attachment != null && askBot == null), onClick = {
                    if (ticket == null && askBot != null) {
                        keyboard?.hide()
                        askConfirm = true
                    } else {
                        sendGroupMessage()
                    }
                }) { Text(if (ticket != null) "用原标识重试" else if (askBot != null) "核对问答" else "发送") }
                if (ticket != null) TextButton(enabled = !busy, onClick = { discard = true }) { Text("放弃重试") }
            }
            if (discard && ticket != null) AlertDialog(
                onDismissRequest = { discard = false },
                title = { Text("放弃核对这条消息？") },
                text = { Text("消息可能已保存。当前文字将保留为可编辑草稿。") },
                confirmButton = {
                    TextButton(onClick = {
                        discard = false
                        try { finish(selected, ticket, confirmed = false); error = "" }
                        catch (_: Exception) { error = "无法更新本机待确认记录。" }
                    }) { Text("确认放弃") }
                },
                dismissButton = { TextButton(onClick = { discard = false }) { Text("取消") } },
            )
        }
    }
}
