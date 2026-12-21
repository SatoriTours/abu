package local.abu.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
    client: ChatClient,
    token: String,
    state: ChatCollaborationState,
    title: String,
    bots: List<Bot>,
    botsState: BotsState,
    messages: List<ChatMessage>,
    show: Boolean,
    initialSourceMessage: ChatMessage? = null,
    onConsumeInitialSource: () -> Unit = {},
    onRefreshBots: suspend () -> Unit = {},
    onContinueInChat: (CollaborationRun) -> Unit = {},
    onConvertToReminder: (CollaborationRun) -> Unit = {},
    close: () -> Unit,
    onUnauthorized: () -> Unit,
) {
    val bot = state.botId
    val session = state.sessionId
    val load = suspend { client.collaboration(token, bot, session) }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val foreground = lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    val recipientCandidates = remember(bots, bot) { bots.filter { it.id != bot } }

    DisposableEffect(state) { onDispose { state.invalidate() } }
    LaunchedEffect(state, token, foreground, show) {
        if (foreground && token.isNotBlank()) {
            state.restorePending()
            state.refresh(preserveOlder = true, onUnauthorized = onUnauthorized, load = load)
        }
    }
    LaunchedEffect(show, initialSourceMessage?.id) {
        if (show && initialSourceMessage != null) {
            if (!botsState.modelsLoaded && !botsState.modelsLoading) {
                onRefreshBots()
            }
            val defaultTarget = state.selectedTargetBotId
                ?.takeIf { id -> recipientCandidates.any { it.id == id } }
                ?: recipientCandidates.singleOrNull()?.id
            val frozen = defaultTarget?.let { freezeRouteTarget(it, botsState.bots, botsState.models) }
            state.selectMaterialHandoff(initialSourceMessage.id, defaultTarget, frozen)
            onConsumeInitialSource()
        }
    }
    LaunchedEffect(show, botsState.modelsLoaded, state.selectedTargetBotId) {
        if (show && state.selectedSourceMessageId != null && state.selectedTargetBotId != null &&
            state.frozenHandoffTarget == null && !state.modelChangedRequiresRefresh && botsState.modelsLoaded
        ) {
            state.refreezeHandoffTarget(botsState.bots, botsState.models)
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

    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var confirmation by remember { mutableStateOf<ChatConfirmation?>(null) }
    var sourcePickerOpen by remember { mutableStateOf(false) }
    var targetMenuOpen by remember { mutableStateOf(false) }

    fun refresh() {
        scope.launch {
            state.restorePending()
            if (state.refresh(onUnauthorized = onUnauthorized, load = load)) state.clearPollExhausted()
        }
    }

    val selectedSourceMsg = remember(messages, state.selectedSourceMessageId) {
        state.selectedSourceMessageId?.let { id -> messages.firstOrNull { it.id == id } }
    }
    val selectedTargetBot = remember(recipientCandidates, state.selectedTargetBotId) {
        state.selectedTargetBotId?.let { id -> recipientCandidates.firstOrNull { it.id == id } }
    }
    val frozenTarget = state.frozenHandoffTarget
    val handoffRouteBlock = state.handoffRouteBlockReason(bots, botsState.models)
    val handoffBlockMessage = selectedTargetBot?.let {
        routeBlockUserMessage(handoffRouteBlock, frozenTarget, it.name)
    }

    fun send(retry: Boolean = false) {
        scope.launch {
            state.startTask(
                retryOriginal = retry,
                liveBots = bots,
                liveModels = botsState.models,
                onUnauthorized = onUnauthorized,
                post = { ticket ->
                    client.startCollaboration(
                        token = token,
                        botId = bot,
                        sessionId = session,
                        id = ticket.id,
                        task = ticket.task,
                        revision = ticket.revision,
                        targetBotId = ticket.targetBotId,
                        sourceMessageId = ticket.sourceMessageId,
                        targetModelId = ticket.targetModelId,
                        targetDestinationId = ticket.targetDestinationId,
                    )
                },
                load = load,
            )
        }
    }

    fun refreshCatalogAndRefreeze() {
        scope.launch {
            onRefreshBots()
            state.clearModelChangedNotice()
            state.refreezeHandoffTarget(botsState.bots, botsState.models)
        }
    }

    fun name(id: String) = resolveBotDisplayName(id, bots)
    fun botModelCaption(candidate: Bot): String {
        val model = botsState.modelFor(candidate.modelId)
        return when {
            botsState.isModelUnavailable(candidate.modelId) -> "模型不可用"
            model != null -> if (model.vision) "${model.name} · 支持看图" else "${model.name} · 仅文字"
            candidate.modelId.isEmpty() -> "默认模型"
            else -> candidate.modelId
        }
    }

    if (sourcePickerOpen) {
        AlertDialog(
            onDismissRequest = { sourcePickerOpen = false },
            containerColor = colors.surface,
            shape = RoundedCornerShape(22.dp),
            title = { Text("选择要交接的本会话消息或材料", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (messages.none { !it.isDocumentTurn }) {
                        Text("当前会话还没有消息可交接。", color = colors.onSurfaceVariant)
                    } else {
                        val ordered = remember(messages) {
                            messages.asReversed().filterNot(ChatMessage::isDocumentTurn).sortedByDescending { it.materialName.isNotEmpty() }
                        }
                        ordered.take(25).forEach { msg ->
                            val isSelected = msg.id == state.selectedSourceMessageId
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = if (isSelected) colors.primaryContainer else colors.surfaceVariant.copy(alpha = 0.55f),
                                border = BorderStroke(
                                    if (isSelected) 1.dp else 0.5.dp,
                                    if (isSelected) colors.primary else colors.outlineVariant,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable {
                                        val nextTarget = state.selectedTargetBotId
                                            ?.takeIf { id -> recipientCandidates.any { it.id == id } }
                                            ?: recipientCandidates.singleOrNull()?.id
                                        val frozen = nextTarget?.let { freezeRouteTarget(it, bots, botsState.models) }
                                        state.selectMaterialHandoff(msg.id, nextTarget, frozen)
                                        sourcePickerOpen = false
                                    },
                            ) {
                                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    if (msg.materialName.isNotEmpty()) {
                                        Text(
                                            "材料：${msg.materialName}",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (isSelected) colors.onPrimaryContainer else colors.primary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Text(
                                        msg.content.replace(Regex("\\s+"), " ").trim(),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (isSelected) colors.onPrimaryContainer else colors.onSurface,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            },
            dismissButton = {
                if (state.selectedSourceMessageId != null) {
                    TextButton(onClick = { state.clearMaterialHandoff(); sourcePickerOpen = false }) {
                        Text("清除材料")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { sourcePickerOpen = false }) { Text("关闭") }
            },
        )
    }

    ChatExtrasDialog("会话协作与材料交接", { if (!state.busy) close() }, state) {
        item {
            Text("${name(bot)} · $title", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                "仅授权本会话。接手角色只收到你明确交接的材料与指令，不读取其他私聊或长期记忆，也不会直接执行写操作。",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            ExtraNotice(state.error, state.notice)
            if (state.modelChangedRequiresRefresh) {
                OutlinedButton(
                    enabled = !state.busy && !botsState.busy && !botsState.modelsLoading,
                    onClick = ::refreshCatalogAndRefreeze,
                    shape = RoundedCornerShape(12.dp),
                ) { Text("刷新角色与模型后重新预览确认") }
            }
            if (state.pendingStorageUnavailable) {
                Text("本机派发记录不可用，已暂停派发。", color = colors.error)
            }
            Text(
                when {
                    !state.loaded -> "授权状态待核对"
                    state.enabled -> "协作授权：已启用"
                    else -> "协作授权：关闭（交接材料前需先启用本会话授权）"
                },
                style = MaterialTheme.typography.titleSmall,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ExtraAction("只读刷新", !state.busy, ::refresh)
                val verb = if (state.enabled) "撤销授权" else "启用授权"
                ExtraAction(verb, state.loaded && !state.busy) {
                    val target = !state.enabled
                    confirmation = ChatConfirmation(
                        "${verb}？",
                        if (target) "只允许在本会话中明确派发任务或交接材料。启用不会启动模型。"
                        else "此会话正在进行的协作将中止，已产生的调用可能计费。",
                        "确认$verb",
                    ) {
                        scope.launch {
                            state.setEnabled(target, onUnauthorized, { enabled, revision ->
                                client.setCollaboration(token, bot, session, enabled, revision)
                            }, load)
                        }
                    }
                }
            }
        }
        if (state.pollExhausted) {
            item { Text("自动查看进度已暂停；请点「只读刷新」核对。", color = colors.onSurfaceVariant) }
        }
        val pending = state.pendingStart
        if (pending != null) item {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = colors.secondaryContainer.copy(alpha = 0.55f),
                border = BorderStroke(0.75.dp, colors.outlineVariant),
            ) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("派发回执待确认", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text("原任务：${pending.task}")
                    if (!pending.targetBotId.isNullOrEmpty()) {
                        Text("接收角色：${name(pending.targetBotId)}", style = MaterialTheme.typography.bodySmall)
                    }
                    Text("编号：${pending.id}", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    Text(
                        "先只读核对；若仍无记录，按原编号重试可能开始执行。",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ExtraAction("按原编号重试派发", state.loaded && state.enabled && !state.busy && !state.pendingStorageUnavailable) {
                            confirmation = ChatConfirmation("按原编号重试？", pending.task, "确认重试") { send(true) }
                        }
                        ExtraAction("放弃本机记录", !state.busy) {
                            confirmation = ChatConfirmation(
                                "放弃待确认记录？",
                                "后台可能仍在执行。放弃不等于取消任务。",
                                "确认放弃",
                                state::forgetPendingStart,
                            )
                        }
                    }
                }
            }
        }
        if (state.loaded && state.enabled && pending == null) item {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = colors.background,
                border = BorderStroke(0.75.dp, colors.outlineVariant),
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("发起协作 / 交接材料", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    // Material / source selector (full-width wrapping row)
                    PreviewSelectRow(
                        label = "交接材料（可选）",
                        actionLabel = if (state.selectedSourceMessageId == null) "选择 ▾" else "更换 ▾",
                        enabled = !state.busy && messages.isNotEmpty(),
                        onClick = { sourcePickerOpen = true },
                    ) {
                        Text(
                            when {
                                state.selectedSourceMessageId == null -> "未指定材料（普通多角色协作）"
                                selectedSourceMsg?.materialName?.isNotEmpty() == true ->
                                    "材料：${selectedSourceMsg.materialName}"
                                selectedSourceMsg != null ->
                                    "来源消息：${truncateCodePoints(selectedSourceMsg.content.replace(Regex("\\s+"), " ").trim(), 120)}"
                                else -> "来源消息（${state.selectedSourceMessageId}）"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (state.selectedSourceMessageId != null) colors.primary else colors.onSurfaceVariant,
                        )
                    }

                    // Target bot selector when handing over a source message/material
                    if (state.selectedSourceMessageId != null) {
                        if (recipientCandidates.isEmpty()) {
                            Text(
                                "当前没有其他角色可接收材料，请先在对话页新建其他角色。",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.error,
                            )
                        } else {
                            Box {
                                PreviewSelectRow(
                                    label = "接手角色（必选）",
                                    actionLabel = if (recipientCandidates.size > 1) "切换 ▾" else null,
                                    enabled = !state.busy,
                                    onClick = { targetMenuOpen = true },
                                ) {
                                    if (selectedTargetBot != null) {
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            BotAvatar(22.dp, avatar = selectedTargetBot.avatar)
                                            Text(
                                                selectedTargetBot.name,
                                                Modifier.weight(1f),
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                color = colors.onSurface,
                                            )
                                        }
                                    } else {
                                        Text(
                                            "请选择接手角色",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onSurfaceVariant,
                                        )
                                    }
                                }
                                DropdownMenu(
                                    expanded = targetMenuOpen,
                                    onDismissRequest = { targetMenuOpen = false },
                                ) {
                                    recipientCandidates.forEach { candidate ->
                                        DropdownMenuItem(
                                            text = {
                                                Column {
                                                    Text(candidate.name, fontWeight = FontWeight.Medium)
                                                    Text(
                                                        botModelCaption(candidate),
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = colors.onSurfaceVariant,
                                                    )
                                                }
                                            },
                                            onClick = {
                                                state.selectTargetBot(
                                                    candidate.id,
                                                    freezeRouteTarget(candidate.id, bots, botsState.models),
                                                )
                                                targetMenuOpen = false
                                            },
                                        )
                                    }
                                }
                            }
                            if (selectedTargetBot != null) {
                                val blocked = handoffRouteBlock != RouteBlockReason.NONE
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (blocked) colors.errorContainer else colors.surfaceVariant.copy(alpha = 0.6f),
                                ) {
                                    Column(
                                        Modifier.fillMaxWidth().padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        val previewModelLabel = frozenTarget?.modelName
                                            ?: botsState.modelDisplayName(selectedTargetBot.modelId)
                                        Text(
                                            "目标模型：$previewModelLabel",
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.Medium,
                                            color = if (blocked) colors.onErrorContainer else colors.onSurface,
                                        )
                                        if (blocked && handoffBlockMessage != null) {
                                            Text(
                                                handoffBlockMessage,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.onErrorContainer,
                                            )
                                            TextButton(
                                                enabled = !state.busy && !botsState.busy && !botsState.modelsLoading,
                                                onClick = ::refreshCatalogAndRefreeze,
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                            ) { Text("刷新目录并重新预览") }
                                        } else if (frozenTarget != null) {
                                            Text(
                                                if (frozenTarget.vision) "支持看图 · 已锁定当前目标路由。"
                                                else if (selectedSourceMsg?.materialName?.isNotEmpty() == true)
                                                    "仅支持文字 · 已锁定当前目标路由（若为图片服务端将拒绝，不会静默换模型）。"
                                                else "已锁定当前目标路由。",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.primary,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    ExtraTextField("协作任务说明", state.taskDraft, MAX_COLLAB_TASK_CODE_POINTS, !state.busy) {
                        state.taskDraft = it
                    }
                    Button(
                        enabled = state.canSubmitNewTask && handoffRouteBlock == RouteBlockReason.NONE,
                        onClick = { send() },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                    ) {
                        Text(
                            handoffConfirmButtonLabel(selectedTargetBot != null && state.selectedSourceMessageId != null),
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    Text(
                        "只提交协作，不发送普通消息。遵守现有协作次数与超时限制。",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }
        item { HorizontalDivider(); Text("本会话的协作记录", style = MaterialTheme.typography.titleMedium) }
        if (state.loaded && state.runs.isEmpty()) item { Text("还没有派发过协作任务。", color = colors.onSurfaceVariant) }
        items(state.runs.asReversed(), key = { it.id }) { run ->
            CollaborationRunCard(
                run = run,
                messages = messages,
                busy = state.busy,
                botName = ::name,
                onCancel = {
                    confirmation = ChatConfirmation("取消协作任务？", run.task, "确认取消") {
                        scope.launch {
                            state.cancelRun(run.id, onUnauthorized, { client.cancelCollaboration(token, bot, session, it) }, load)
                        }
                    }
                },
                onContinueInChat = {
                    close()
                    onContinueInChat(run)
                },
                onConvertToReminder = {
                    onConvertToReminder(run)
                },
            )
        }
        if (state.hasMore) {
            item(key = "__load_older_collaboration__") {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.loadOlderError?.let { Text(it, color = colors.error, style = MaterialTheme.typography.bodySmall) }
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

@Composable
private fun CollaborationRunCard(
    run: CollaborationRun,
    messages: List<ChatMessage>,
    busy: Boolean,
    botName: (String) -> String,
    onCancel: () -> Unit,
    onContinueInChat: () -> Unit,
    onConvertToReminder: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    // Steps stay collapsed by default per spec ("摘要、来源和步骤默认收起").
    var stepsExpanded by remember(run.id) { mutableStateOf(false) }
    val sourceMsg = remember(run.sourceMessageId, messages) {
        if (run.sourceMessageId.isEmpty()) null else messages.firstOrNull { it.id == run.sourceMessageId }
    }

    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    collaborationStatusLabel(run.status),
                    modifier = Modifier
                        .clip(RoundedCornerShape(99.dp))
                        .background(
                            if (run.status == "completed" || run.status == "running") colors.primaryContainer
                            else colors.surfaceVariant,
                        )
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (run.status == "completed" || run.status == "running") colors.onPrimaryContainer else colors.onSurfaceVariant,
                )
                if (run.targetBotId.isNotEmpty()) {
                    Text(
                        "接手：${botName(run.targetBotId)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant,
                    )
                }
            }

            if (run.sourceMessageId.isNotEmpty()) {
                val sourceLabel = when {
                    sourceMsg?.materialName?.isNotEmpty() == true -> "交接材料：${sourceMsg.materialName}"
                    sourceMsg != null -> "来源消息：${truncateCodePoints(sourceMsg.content.replace(Regex("\\s+"), " ").trim(), 48)}"
                    else -> "来源消息（原消息未在当前已加载记录中）"
                }
                Text(
                    sourceLabel,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.surfaceVariant.copy(alpha = 0.55f))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            SelectionContainer {
                Text("任务：${run.task}", style = MaterialTheme.typography.bodyMedium)
            }

            if (run.steps.isEmpty() && run.status == "running") {
                Text("正在等待接收角色处理…", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }

            if (run.steps.isNotEmpty()) {
                TextButton(
                    onClick = { stepsExpanded = !stepsExpanded },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                ) {
                    Text(
                        if (stepsExpanded) "收起协作步骤（${run.steps.size} 步）▴"
                        else "展开协作步骤（${run.steps.size} 步）▾",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                if (stepsExpanded) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.surfaceVariant.copy(alpha = 0.4f))
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        run.steps.forEachIndexed { index, step ->
                            Text(
                                "第 ${index + 1} 步 · ${botName(step.fromBotId)} → ${botName(step.toBotId)}",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            SelectionContainer {
                                Text(step.instruction, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }

            if (run.result.isNotBlank()) {
                HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)
                Text("协作成果", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = colors.primary)
                SelectionContainer {
                    Text(run.result, style = MaterialTheme.typography.bodyMedium)
                }
            }

            if (run.error.isNotBlank()) {
                Text(collaborationRunErrorMessage(run.error), color = colors.error, style = MaterialTheme.typography.bodySmall)
            }

            if (run.status == "running") {
                ExtraAction("取消任务", !busy, onCancel)
            } else if (run.status == "completed" && run.result.isNotBlank()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedButton(
                        onClick = onContinueInChat,
                        shape = RoundedCornerShape(12.dp),
                    ) { Text("在原会话继续") }
                    OutlinedButton(
                        onClick = onConvertToReminder,
                        shape = RoundedCornerShape(12.dp),
                    ) { Text("转为待确认提醒") }
                }
            }
        }
    }
}
