package local.abu.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import local.abu.data.*
import local.abu.ui.model.*

@Composable
internal fun SessionCollaboration(
    client: ChatClient, token: String, state: ChatCollaborationState, title: String, bots: List<Bot>,
    show: Boolean, close: () -> Unit, onUnauthorized: () -> Unit,
) {
    val bot = state.botId
    val session = state.sessionId
    val load = suspend { client.collaboration(token, bot, session) }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val foreground = lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    DisposableEffect(state) { onDispose { state.invalidate() } }
    LaunchedEffect(state, token, foreground, show) {
        if (foreground && token.isNotBlank()) {
            state.restorePending()
            state.refresh(preserveOlder = true, onUnauthorized = onUnauthorized, load = load)
        }
    }
    // Only observe while inspecting this conversation in the foreground. No POST in either effect.
    LaunchedEffect(state, foreground, state.hasRunning, state.pollExhausted) {
        if (foreground && state.hasRunning && !state.pollExhausted) {
            repeat(MAX_COLLAB_POLL_ATTEMPTS) {
                delay(COLLAB_POLL_INTERVAL_MS)
                if (!state.hasRunning) return@LaunchedEffect
                if (!state.busy) {
                    state.refresh(silent = true, onUnauthorized = onUnauthorized, load = load)
                    if (state.pollExhausted) return@LaunchedEffect
                }
            }
            state.markPollExhausted()
        }
    }
    if (!show) return
    val scope = rememberCoroutineScope()
    var confirmation by remember { mutableStateOf<ChatConfirmation?>(null) }
    fun refresh() {
        scope.launch {
            state.restorePending()
            if (state.refresh(onUnauthorized = onUnauthorized, load = load)) state.clearPollExhausted()
        }
    }
    fun send(retry: Boolean = false) {
        scope.launch {
            state.startTask(retryOriginal = retry, onUnauthorized = onUnauthorized, post = {
                client.startCollaboration(token, bot, session, it.id, it.task, it.revision)
            }, load = load)
        }
    }
    fun name(id: String) = resolveBotDisplayName(id, bots)
    ChatExtrasDialog("会话协作", { if (!state.busy) close() }, state) {
        item {
            Text("${name(bot)} · $title", style = MaterialTheme.typography.titleMedium)
            Text("仅授权本会话。其他角色只收到派发的指令，不读取聊天历史或长期记忆。")
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            ExtraNotice(state.error, state.notice)
            if (state.pendingStorageUnavailable) Text("本机派发记录不可用，已暂停派发。")
            Text(when {
                !state.loaded -> "授权状态待核对"
                state.enabled -> "协作授权：已启用"
                else -> "协作授权：关闭"
            }, style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ExtraAction("只读刷新", !state.busy, ::refresh)
                val verb = if (state.enabled) "撤销授权" else "启用授权"
                ExtraAction(verb, state.loaded && !state.busy) {
                    val target = !state.enabled
                    confirmation = ChatConfirmation("${verb}？", if (target) "只允许在本会话中明确派发任务。启用不会启动模型。"
                        else "此会话正在进行的协作将中止，已产生的调用可能计费。", "确认$verb") {
                        scope.launch { state.setEnabled(target, onUnauthorized, { enabled, revision ->
                            client.setCollaboration(token, bot, session, enabled, revision)
                        }, load) }
                    }
                }
            }
        }
        if (state.pollExhausted) item { Text("自动查看进度已暂停；请点「只读刷新」核对。") }
        val pending = state.pendingStart
        if (pending != null) item {
            Text("派发回执待确认", style = MaterialTheme.typography.titleMedium)
            Text("原任务：${pending.task}\n编号：${pending.id}")
            Text("先只读核对；若仍无记录，按原编号重试可能开始执行。")
            ExtraAction("按原编号重试派发", state.loaded && state.enabled && !state.busy && !state.pendingStorageUnavailable) {
                confirmation = ChatConfirmation("按原编号重试？", pending.task, "确认重试") { send(true) }
            }
            ExtraAction("放弃本机记录", !state.busy) {
                confirmation = ChatConfirmation("放弃待确认记录？", "后台可能仍在执行。放弃不等于取消任务。", "确认放弃", state::forgetPendingStart)
            }
        }
        if (state.loaded && state.enabled && pending == null) item {
            ExtraTextField("协作任务", state.taskDraft, MAX_COLLAB_TASK_CODE_POINTS, !state.busy) { state.taskDraft = it }
            Button(enabled = state.canSubmitNewTask, onClick = { send() }) { Text("派发协作任务") }
            Text("只提交协作，不发送普通消息。角色可能多次调用模型。", style = MaterialTheme.typography.bodySmall)
        }
        item { HorizontalDivider(); Text("本会话的协作记录", style = MaterialTheme.typography.titleMedium) }
        if (state.loaded && state.runs.isEmpty()) item { Text("还没有派发过协作任务。") }
        items(state.runs.asReversed(), key = { it.id }) { run ->
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(collaborationStatusLabel(run.status), style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary)
                    SelectionContainer { Text("任务：${run.task}") }
                    if (run.steps.isEmpty() && run.status == "running") Text("正在等待发起角色派单…")
                    run.steps.forEachIndexed { index, step ->
                        Text("第 ${index+1} 步 · ${name(step.fromBotId)} → ${name(step.toBotId)}", style = MaterialTheme.typography.titleSmall)
                        SelectionContainer { Text(step.instruction) }
                    }
                    if (run.result.isNotBlank()) SelectionContainer { Text("结果：${run.result}") }
                    if (run.error.isNotBlank()) Text(collaborationRunErrorMessage(run.error), color = MaterialTheme.colorScheme.error)
                    if (run.status == "running") ExtraAction("取消任务", !state.busy) {
                        confirmation = ChatConfirmation("取消协作任务？", run.task, "确认取消") {
                            scope.launch { state.cancelRun(run.id, onUnauthorized, { client.cancelCollaboration(token, bot, session, it) }, load) }
                        }
                    }
                }
            }
        }
        if (state.hasMore) {
            item(key = "__load_older_collaboration__") {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.loadOlderError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    ExtraAction(
                        label = if (state.loadingOlder) "正在加载更早…" else "加载更早",
                        enabled = state.canLoadOlder,
                    ) {
                        scope.launch {
                            state.loadOlder(onUnauthorized = onUnauthorized) { before ->
                                client.collaboration(token, bot, session, before = before)
                            }
                        }
                    }
                }
            }
        }
    }
    ChatConfirmationDialog(confirmation) { confirmation = null }
}
