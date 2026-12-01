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
}

@Composable
internal fun ChatMemoryDialog(
    client: ChatClient, token: String, bot: Bot, messages: List<ChatMessage>, state: ChatMemoryState,
    initial: MemoryPage, onUnauthorized: () -> Unit, onSaved: () -> Unit, close: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var page by remember { mutableStateOf(initial) }
    var draft by remember(page) { mutableStateOf((page as? MemoryPage.Compose)?.source?.text.orEmpty()) }
    var confirmation by remember { mutableStateOf<ChatConfirmation?>(null) }
    val load = suspend { client.listMemories(token, bot.id) }
    val put: suspend (BotMemory) -> BotMemory = { client.updateMemory(token, it) }
    fun refresh() { scope.launch { state.restorePending(); state.refresh(onUnauthorized, load) } }
    fun save(retry: Boolean) {
        scope.launch {
            if (state.create(draft, retry, onUnauthorized) { client.createMemory(token, bot.id, it.id, it.text) }) {
                page = MemoryPage.Library
                if (!retry) onSaved()
            } else if (state.pendingCreate != null) page = MemoryPage.Library
        }
    }
    fun back() {
        if (state.busy) return
        if (page == MemoryPage.Library || page == initial) close()
        else { state.dismissEdit(); page = MemoryPage.Library }
    }
    DisposableEffect(state) { onDispose { state.invalidate() } }
    LaunchedEffect(state) { state.refresh(onUnauthorized, load) }
    val candidates = remember(messages, bot.name, page == MemoryPage.Choose) {
        if (page == MemoryPage.Choose) extractRememberCandidates(messages, bot.name) else emptyList()
    }
    val ready = !state.busy && !state.pendingStorageUnavailable && state.pendingCreate == null && state.loaded
    ChatExtrasDialog(when (page) {
        MemoryPage.Library -> "长期记忆"
        MemoryPage.Choose -> "选择聊天原文"
        MemoryPage.Edit -> "编辑长期记忆"
        is MemoryPage.Compose -> "保存长期记忆"
    }, ::back, page) {
        item {
            Text("所属角色：${bot.name}", style = MaterialTheme.typography.titleMedium)
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            ExtraNotice(state.error, state.notice)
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
                    Text("新记忆仅供本角色使用。显式共享后，同账号所有角色都可在普通回复中使用。")
                    ExtraAction("新建私有记忆", ready) { page = MemoryPage.Compose() }
                    ExtraAction("从聊天选择原文", ready) { page = MemoryPage.Choose }
                    ExtraAction("刷新列表", !state.busy, ::refresh)
                }
                if (state.loaded && state.memories.isEmpty()) item { Text("这个角色还没有长期记忆。") }
                items(state.memories.asReversed(), key = { it.id }) { m ->
                    HorizontalDivider()
                    Text(if (m.shared) "已共享 · 同账号所有角色" else "私有 · 仅${bot.name}",
                        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    SelectionContainer { Text(m.text) }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ExtraAction("编辑", !state.busy) { state.startEdit(m); page = MemoryPage.Edit }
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
                                scope.launch { state.delete(m, onUnauthorized, { client.deleteMemory(token, it) }, load) }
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
            MemoryPage.Edit -> item {
                Text(if (state.editingTarget?.shared == true) "此记忆已共享；修改后同账号所有角色可用。" else "此记忆仅当前角色可用。")
                ExtraTextField("记忆内容", state.editDraft, MAX_MEMORY_CODE_POINTS, !state.busy, state::updateEditDraft)
                state.conflictLatest?.let {
                    Text("服务器最新版本（${if (it.shared) "已共享" else "私有"}）：${it.text}")
                    ExtraAction("改用服务器内容", !state.busy, state::useServerVersionInEdit)
                    ExtraAction("在最新版上保留我的草稿", !state.busy, state::adoptConflictRevisionForRetry)
                }
                Button(enabled = !state.busy && !state.editConflict && isValidMemoryText(state.editDraft),
                    onClick = { scope.launch { if (state.saveEdit(onUnauthorized, put, load)) page = MemoryPage.Library } }) { Text("保存修改") }
            }
        }
    }
    ChatConfirmationDialog(confirmation) { confirmation = null }
}
