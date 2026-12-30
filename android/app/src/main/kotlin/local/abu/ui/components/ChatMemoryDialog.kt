package local.abu.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import local.abu.data.*
import local.abu.ui.model.*

internal sealed interface MemoryPage {
    data object Library : MemoryPage
    data object Choose : MemoryPage
    data class Compose(val source: RememberCandidate? = null) : MemoryPage
    data object Edit : MemoryPage
    data class Merge(val target: BotMemory) : MemoryPage
}

@Composable
internal fun ChatMemoryDialog(
    client: ChatClient, token: String, bot: Bot, sessionId: String, messages: List<ChatMessage>, state: ChatMemoryState,
    initial: MemoryPage, onUnauthorized: () -> Unit, onSaved: () -> Unit, close: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var page by remember { mutableStateOf(initial) }
    var draft by remember(page) { mutableStateOf((page as? MemoryPage.Compose)?.source?.text.orEmpty()) }
    var confirmation by remember { mutableStateOf<ChatConfirmation?>(null) }
    var search by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("") }
    var tags by remember { mutableStateOf("") }
    var expiry by remember { mutableStateOf("") }
    var sourceView by remember { mutableStateOf<ChatMessage?>(null) }
    var mergeSource by remember { mutableStateOf<BotMemory?>(null) }
    var mergeText by remember { mutableStateOf("") }
    var manageError by remember { mutableStateOf("") }
    var managing by remember { mutableStateOf(false) }
    val load = suspend { client.listMemories(token, bot.id, sessionId) }
    val loadAuto = suspend { client.autoMemory(token, bot.id) }
    val put: suspend (BotMemory) -> BotMemory = { client.updateMemory(token, it, sessionId) }
    val putAuto: suspend (Boolean, Long) -> AutoMemoryState = { nextEnabled, rev ->
        client.setAutoMemory(token, bot.id, nextEnabled, rev)
    }
    fun refresh() {
        scope.launch { state.restorePending(); state.refresh(onUnauthorized, load) }
        scope.launch { state.refreshAutoMemory(onUnauthorized, loadAuto) }
    }
    fun save(retry: Boolean) {
        scope.launch {
            val reference = (page as? MemoryPage.Compose)?.source?.key?.substringAfter(':')?.let { "$sessionId~$it" }.orEmpty()
            if (state.create(draft, retry, onUnauthorized, reference) {
                    val from = it.sourceRef.substringBefore('~', sessionId)
                    val source = it.sourceRef.substringAfter('~', "")
                    client.createMemory(token, bot.id, it.id, it.text, from, source)
                }) {
                page = MemoryPage.Library
                if (!retry) onSaved()
            } else if (state.pendingCreate != null) page = MemoryPage.Library
        }
    }
    fun back() {
        if (state.busy || state.autoMemoryBusy) return
        if (page == MemoryPage.Library || page == initial) close()
        else { state.dismissEdit(); page = MemoryPage.Library }
    }
    DisposableEffect(state) { onDispose { state.invalidate() } }
    LaunchedEffect(state) {
        launch { state.refresh(onUnauthorized, load) }
        launch { state.refreshAutoMemory(onUnauthorized, loadAuto) }
    }
    val candidates = remember(messages, bot.name, page == MemoryPage.Choose) {
        if (page == MemoryPage.Choose) extractRememberCandidates(messages, bot.name) else emptyList()
    }
    val ready = !state.busy && !state.pendingStorageUnavailable && state.pendingCreate == null && state.loaded
    ChatExtrasDialog(when (page) {
        MemoryPage.Library -> "长期记忆"
        MemoryPage.Choose -> "选择聊天原文"
        MemoryPage.Edit -> "编辑长期记忆"
        is MemoryPage.Merge -> "手动合并长期记忆"
        is MemoryPage.Compose -> "保存长期记忆"
    }, ::back, page) {
        item {
            Text("所属角色：${bot.name}", style = MaterialTheme.typography.titleMedium)
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            ExtraNotice(state.error ?: manageError.ifEmpty { null }, state.notice)
            if (state.error != null || state.pendingStorageUnavailable) {
                if (state.pendingStorageUnavailable) Text("本机待确认记录不可用，已暂停新建。")
                ExtraAction("重新读取", !state.busy, ::refresh)
            }
        }
        val ticket = state.pendingCreate
        if (ticket != null) item {
            Text("待确认记忆：${ticket.text}")
            Text("先查列表；重试会使用原编号和原文。")
            ExtraAction("只读核对", !state.busy, ::refresh)
            ExtraAction("按原编号重试保存", state.loaded && !state.busy && !state.pendingStorageUnavailable) { save(true) }
            ExtraAction("放弃本机记录", !state.busy) {
                confirmation = ChatConfirmation("放弃待确认记忆？", "后台可能已保存。放弃不会删除后台记忆。", "确认放弃", state::forgetPendingCreate)
            }
        }
        when (val current = page) {
            MemoryPage.Library -> {
                item {
                    OutlinedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            val auto = state.autoMemory
                            Text(
                                text = when {
                                    auto == null && state.autoMemoryBusy -> "自动长期记忆 · 正在读取…"
                                    auto == null -> "自动长期记忆 · 未读取"
                                    !state.autoMemoryLoaded -> "自动长期记忆 · 状态未核实（请先重读）"
                                    auto.enabled -> "自动长期记忆 · 已开启（当前角色全部普通会话生效）"
                                    else -> "自动长期记忆 · 已关闭（默认关闭）"
                                },
                                style = MaterialTheme.typography.titleSmall,
                            )
                            if (state.autoMemoryBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text(
                                text = "只尝试明确且低敏感的常见偏好（如「我喜欢列表式回复」「我喜欢使用摄氏度」、回复简洁/详细、24 小时时间等），不等于每条消息都存，也不会主动从人名、健康、财务、密码等内容学习；其他内容请手动「记住」。默认私有，不回溯历史，可随时查看、编辑或删除。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (auto?.atCapacity == true) {
                                Text(
                                    text = "当前角色长期记忆已达容量上限，自动提炼已暂停；删除部分记忆并刷新后可恢复。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                            ExtraNotice(state.autoMemoryError, state.autoMemoryNotice)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (auto != null) {
                                    val nextEnabled = !auto.enabled
                                    ExtraAction(
                                        label = if (nextEnabled) "开启自动记忆" else "关闭自动记忆",
                                        enabled = !state.autoMemoryBusy && state.autoMemoryLoaded,
                                    ) {
                                        confirmation = if (nextEnabled) {
                                            ChatConfirmation(
                                                title = "开启自动长期记忆？",
                                                message = "新发送的普通聊天成功回复后，可能额外调用模型提炼一条低敏感稳定偏好（如「我喜欢列表式回复」「我喜欢使用摄氏度」、回复简洁/详细、24 小时时间等）；不回溯历史，不等于每条消息都存，也不会主动从人名、健康、财务、密码等内容学习。自动保存默认私有，可在此查看/编辑/删除。",
                                                verb = "确认开启",
                                            ) {
                                                scope.launch {
                                                    state.setAutoMemory(true, onUnauthorized, putAuto, loadAuto)
                                                }
                                            }
                                        } else {
                                            ChatConfirmation(
                                                title = "关闭自动长期记忆？",
                                                message = "关闭不会撤回已产生的模型提炼请求，但后续不会再自动落库；已自动保存的记录仍保留，可在此查看、编辑或删除。",
                                                verb = "确认关闭",
                                            ) {
                                                scope.launch {
                                                    state.setAutoMemory(false, onUnauthorized, putAuto, loadAuto)
                                                }
                                            }
                                        }
                                    }
                                }
                                if (state.autoMemoryError != null || !state.autoMemoryLoaded) {
                                    ExtraAction("重读开关状态", !state.autoMemoryBusy) {
                                        scope.launch { state.refreshAutoMemory(onUnauthorized, loadAuto) }
                                    }
                                }
                            }
                        }
                    }
                }
                item {
                    Text("新记忆仅供本角色使用。显式共享后，同账号所有角色都可在普通回复中使用。")
                    OutlinedTextField(search, { search = it }, label = { Text("搜索正文、分类或标签") },
                        modifier = Modifier.fillMaxWidth(), singleLine = true)
                    ExtraAction("新建私有记忆", ready) { page = MemoryPage.Compose() }
                    ExtraAction("从聊天选择原文", ready) { page = MemoryPage.Choose }
                    ExtraAction("刷新列表", !state.busy && !state.autoMemoryBusy, ::refresh)
                }
                if (state.loaded && state.memories.isEmpty()) item { Text("这个角色还没有长期记忆。") }
                items(state.memories.asReversed().filter { search.isBlank() || (it.text + " " + it.category + " " + it.tags.joinToString(" ")).contains(search.trim(), true) }, key = { it.id }) { m ->
                    HorizontalDivider()
                    val sourceLabel = if (m.source == "automatic") "自动提炼" else "手动保存"
                    val scopeLabel = if (m.shared) "已共享 · 同账号所有角色" else "私有 · 仅${bot.name}"
                    Text(
                        "$sourceLabel · $scopeLabel",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    SelectionContainer { Text(m.text) }
                    if (m.category.isNotEmpty() || m.tags.isNotEmpty()) Text(listOf(m.category, m.tags.joinToString("、")).filter(String::isNotEmpty).joinToString(" · "))
                    if (m.expiresAt != 0L) Text("有效期 ${java.time.Instant.ofEpochSecond(m.expiresAt).atZone(java.time.ZoneOffset.UTC).toLocalDate()} UTC" +
                        if (m.expiresAt <= java.time.Instant.now().epochSecond) " · 已过期" else "")
                    if (m.conflicts.isNotEmpty()) Text("存在同分类或重复的记忆，请核对。", color = MaterialTheme.colorScheme.error)
                    if (m.sourceMessage.isNotEmpty()) ExtraAction("核对来源", !managing) {
                        scope.launch {
                            try { sourceView = client.memorySource(token, sessionId, m); manageError = "" }
                            catch (e: kotlinx.coroutines.CancellationException) { throw e }
                            catch (e: ChatException) { if (e.statusCode == 401) onUnauthorized() else manageError = "来源已删除或不可访问。" }
                        }
                    }
                    if (state.memories.size > 1) ExtraAction("选择合并…", !state.busy && !managing) {
                        mergeSource = null; mergeText = m.text; page = MemoryPage.Merge(m)
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ExtraAction("编辑", !state.busy) {
                            category = m.category; tags = m.tags.joinToString("、")
                            expiry = if (m.expiresAt == 0L) "" else java.time.Instant.ofEpochSecond(m.expiresAt).atZone(java.time.ZoneOffset.UTC).toLocalDate().toString()
                            state.startEdit(m); page = MemoryPage.Edit
                        }
                        val verb = if (m.shared) "撤回共享" else "共享"
                        ExtraAction(verb, !state.busy) {
                            val audience = if (m.shared) "之后仅本角色可用。已生成的回复不会改变。"
                                           else "同账号所有角色都能在普通回复中使用这条记忆。"
                            confirmation = ChatConfirmation("${verb}这条记忆？", "$audience\n\n${m.text}", "确认$verb") {
                                scope.launch { state.toggleShared(m, !m.shared, onUnauthorized, put, load) }
                            }
                        }
                        ExtraAction("删除", !state.busy) {
                            confirmation = ChatConfirmation("删除这条长期记忆？", "删除后不可恢复。\n\n${m.text}", "确认删除") {
                                scope.launch {
                                    if (state.delete(m, onUnauthorized, { client.deleteMemory(token, it, sessionId) }, load)) {
                                        state.refreshAutoMemory(onUnauthorized, loadAuto)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            MemoryPage.Choose -> {
                item { Text("选择最近的消息或回复后可核对、编辑，不会自动保存。更早的原文可从对应消息的「消息操作」选择。") }
                if (candidates.isEmpty()) item { Text("当前没有可选原文；可以返回聊天加载更早消息，或手动输入。") }
                item { ExtraAction("手动输入", ready) { page = MemoryPage.Compose() } }
                items(candidates, key = { it.key }) { candidate ->
                    OutlinedCard(onClick = { page = MemoryPage.Compose(candidate) }, enabled = ready) {
                        Column(Modifier.fillMaxWidth().padding(12.dp)) {
                            Text(candidate.sourceLabel, style = MaterialTheme.typography.labelLarge)
                            Text(candidate.text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            is MemoryPage.Compose -> {
                current.source?.let { source -> item {
                    OutlinedTextField(value = source.text, onValueChange = {}, readOnly = true, maxLines = 5,
                        label = { Text(source.sourceLabel + " · 原文") }, modifier = Modifier.fillMaxWidth())
                } }
                item {
                    ExtraTextField("将保存的私有记忆", draft, MAX_MEMORY_CODE_POINTS, !state.busy) { draft = it }
                    Button(onClick = { save(false) }, enabled = ready && isValidMemoryText(draft)) { Text("保存为私有记忆") }
                }
            }
            is MemoryPage.Merge -> {
                item { Text("选择要合入的记忆。合并后移除来源条目；共享范围和期限取较严格的一方。") }
                items(state.memories.filter { it.id != current.target.id }, key = { it.id }) { other ->
                    ExtraAction((if (mergeSource?.id == other.id) "已选 · " else "") + other.text.take(60), !managing) {
                        mergeSource = other
                    }
                }
                item {
                    ExtraTextField("合并后的正文", mergeText, MAX_MEMORY_CODE_POINTS, !managing) { mergeText = it }
                    val chosen = mergeSource
                    if (chosen != null) ExtraAction("确认合并", !managing && isValidMemoryText(mergeText)) {
                        managing = true
                        scope.launch {
                            try {
                                client.mergeMemories(token, sessionId, current.target, chosen, mergeText.trim())
                                state.refresh(onUnauthorized, load)
                                page = MemoryPage.Library
                            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                            catch (e: ChatException) { if (e.statusCode == 401) onUnauthorized() else manageError = "版本已变更，请刷新核对。" }
                            finally { managing = false }
                        }
                    }
                }
            }
            MemoryPage.Edit -> item {
                Text(if (state.editingTarget?.shared == true) "此记忆已共享；修改后同账号所有角色可用。" else "此记忆仅当前角色可用。")
                ExtraTextField("记忆内容", state.editDraft, MAX_MEMORY_CODE_POINTS, !state.busy, state::updateEditDraft)
                ExtraTextField("分类", category, 32, !state.busy) { category = it }
                ExtraTextField("标签，以顿号分隔", tags, 192, !state.busy) { tags = it }
                ExtraTextField("UTC 到期日 YYYY-MM-DD，留空为长期", expiry, 10, !state.busy) { expiry = it }
                val expires = if (expiry.isBlank()) 0 else runCatching { java.time.LocalDate.parse(expiry)
                    .atStartOfDay(java.time.ZoneOffset.UTC).toEpochSecond() }.getOrNull()
                state.conflictLatest?.let {
                    Text("服务器最新版本（${if (it.shared) "已共享" else "私有"}）：${it.text}")
                    ExtraAction("改用服务器内容", !state.busy, state::useServerVersionInEdit)
                    ExtraAction("在最新版上保留我的草稿", !state.busy, state::adoptConflictRevisionForRetry)
                }
                Button(enabled = !state.busy && !state.editConflict && isValidMemoryText(state.editDraft) && expires != null,
                    onClick = {
                        scope.launch {
                            if (state.saveEdit(onUnauthorized, { next -> client.updateMemory(token, next.copy(
                                    category = category.trim(), tags = tags.split('、').map(String::trim).filter(String::isNotEmpty).distinct(),
                                    expiresAt = expires ?: 0), sessionId, metadata = true) }, load)) page = MemoryPage.Library
                        }
                    }) { Text("保存修改") }
            }
        }
    }
    sourceView?.let { original ->
        AlertDialog(onDismissRequest = { sourceView = null }, title = { Text("记忆来源") },
            text = { Column { Text(original.content); if (original.reply.isNotEmpty()) Text(original.reply) } },
            confirmButton = { TextButton(onClick = { sourceView = null }) { Text("返回") } })
    }
    ChatConfirmationDialog(confirmation) { confirmation = null }
}
