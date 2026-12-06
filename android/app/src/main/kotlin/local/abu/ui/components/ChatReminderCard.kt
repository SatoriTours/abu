package local.abu.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import local.abu.data.ChatMessage
import local.abu.ui.model.ChatReminderCoordinator
import local.abu.ui.model.PlanFrequency
import local.abu.ui.model.PlanKind
import local.abu.ui.model.ReminderCardEntry
import local.abu.ui.model.ReminderCardPhase
import local.abu.ui.model.ReminderConfirmForm
import local.abu.ui.model.TaskTextLimit
import local.abu.ui.model.formatPlanInstant
import local.abu.ui.model.formatPlanLastStatus
import local.abu.ui.model.formatWeekdayLabel

@Composable
internal fun ChatReminderInlineCard(
    msg: ChatMessage,
    token: String,
    botId: String,
    sessionId: String,
    coordinator: ChatReminderCoordinator,
    scope: CoroutineScope,
    notificationsEnabled: Boolean,
    notificationsSystemAllowed: Boolean,
    onOpenTasks: () -> Unit,
    onPlanChanged: () -> Unit = {},
) {
    val planId = msg.reminderPlanId
    if (planId.isEmpty()) return
    LaunchedEffect(token, botId, sessionId, msg.id, planId) {
        if (token.isNotBlank()) {
            coordinator.loadIfNeeded(token, botId, sessionId, msg.id, planId)
        }
    }
    val entry = coordinator.entryOf(planId)
    ReminderCardSurface(
        entry = entry,
        token = token,
        botId = botId,
        sessionId = sessionId,
        messageId = msg.id,
        fallbackContent = msg.content,
        coordinator = coordinator,
        scope = scope,
        notificationsEnabled = notificationsEnabled,
        notificationsSystemAllowed = notificationsSystemAllowed,
        onOpenTasks = onOpenTasks,
        onPlanChanged = onPlanChanged,
    )
}

@Composable
internal fun StandaloneReminderConfirmDialog(
    title: String,
    planId: String,
    initialContent: String,
    token: String,
    botId: String,
    sessionId: String,
    coordinator: ChatReminderCoordinator,
    scope: CoroutineScope,
    notificationsEnabled: Boolean,
    notificationsSystemAllowed: Boolean,
    onOpenTasks: () -> Unit,
    onPlanChanged: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    LaunchedEffect(token, botId, sessionId, planId, initialContent) {
        if (token.isNotBlank()) {
            coordinator.refresh(
                token = token,
                botId = botId,
                sessionId = sessionId,
                messageId = null,
                planId = planId,
                fallbackContent = initialContent,
            )
        }
    }
    val entry = coordinator.entryOf(planId)
    AlertDialog(
        onDismissRequest = { if (!entry.busy) onDismiss() },
        containerColor = colors.surface,
        shape = RoundedCornerShape(22.dp),
        title = { Text(title, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ReminderCardSurface(
                    entry = entry,
                    token = token,
                    botId = botId,
                    sessionId = sessionId,
                    messageId = null,
                    fallbackContent = initialContent,
                    coordinator = coordinator,
                    scope = scope,
                    notificationsEnabled = notificationsEnabled,
                    notificationsSystemAllowed = notificationsSystemAllowed,
                    onOpenTasks = {
                        onDismiss()
                        onOpenTasks()
                    },
                    onPlanChanged = onPlanChanged,
                )
            }
        },
        confirmButton = {
            TextButton(enabled = !entry.busy, onClick = onDismiss) { Text("关闭") }
        },
    )
}

@Composable
private fun ReminderCardSurface(
    entry: ReminderCardEntry,
    token: String,
    botId: String,
    sessionId: String,
    messageId: String?,
    fallbackContent: String,
    coordinator: ChatReminderCoordinator,
    scope: CoroutineScope,
    notificationsEnabled: Boolean,
    notificationsSystemAllowed: Boolean,
    onOpenTasks: () -> Unit,
    onPlanChanged: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var confirmCancel by remember(entry.planId) { mutableStateOf(false) }

    val confirmedIsAiTask = (entry.phase as? ReminderCardPhase.Confirmed)?.isAiTask == true
    if (confirmCancel) {
        AlertDialog(
            onDismissRequest = { confirmCancel = false },
            containerColor = colors.surface,
            shape = RoundedCornerShape(22.dp),
            title = {
                Text(if (confirmedIsAiTask) "取消这个 AI 定时任务？" else "取消这条提醒？", fontWeight = FontWeight.SemiBold)
            },
            text = {
                Text(
                    if (confirmedIsAiTask) "取消后将删除该计划，不再触发后续执行。"
                    else "取消后将删除该定时提醒计划，到点不再触发通知。",
                    color = colors.onSurfaceVariant,
                )
            },
            dismissButton = { TextButton(onClick = { confirmCancel = false }) { Text("保留") } },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmCancel = false
                        scope.launch {
                            if (coordinator.cancelPlan(token, botId, entry.planId)) {
                                onPlanChanged()
                            }
                        }
                    },
                ) { Text("确认取消", color = colors.error) }
            },
        )
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = colors.surface,
        border = BorderStroke(0.75.dp, colors.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (val phase = entry.phase) {
                ReminderCardPhase.Loading -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text(
                            "正在核对提醒状态…",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }

                is ReminderCardPhase.FamilyAccountRequired -> {
                    Text(
                        "定时提醒不可用",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                    )
                    Text(
                        phase.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }

                is ReminderCardPhase.Deleted -> {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                "计划已取消",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurfaceVariant,
                            )
                            Text(
                                "原计划已删除，不会再触发。",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                        TextButton(
                            enabled = !entry.busy && token.isNotBlank(),
                            onClick = {
                                scope.launch {
                                    coordinator.refresh(token, botId, sessionId, messageId, entry.planId, fallbackContent)
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) { Text("刷新") }
                    }
                }

                is ReminderCardPhase.Error -> {
                    Text(
                        "提醒卡片未就绪",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.error,
                    )
                    Text(
                        entry.error ?: phase.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = !entry.busy && token.isNotBlank(),
                            onClick = {
                                scope.launch {
                                    coordinator.refresh(token, botId, sessionId, messageId, entry.planId, fallbackContent)
                                }
                            },
                            shape = RoundedCornerShape(12.dp),
                        ) { Text("重试") }
                        if (phase.allowManualDraft) {
                            TextButton(
                                enabled = !entry.busy,
                                onClick = { coordinator.openManualDraft(entry.planId, fallbackContent) },
                            ) { Text("手动填写提醒") }
                        }
                    }
                }

                is ReminderCardPhase.Confirmed -> {
                    val plan = phase.plan
                    val statusLabel = when (plan.status) {
                        "active" -> "生效中"
                        "paused" -> "已暂停"
                        "finished" -> "已结束" + (plan.lastStatus?.let { " · ${formatPlanLastStatus(it)}" }.orEmpty())
                        else -> plan.status
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                phase.title,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurface,
                            )
                            Text(
                                statusLabel,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(99.dp))
                                    .background(
                                        if (plan.status == "active") colors.primaryContainer
                                        else colors.surfaceVariant,
                                    )
                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                color = if (plan.status == "active") colors.onPrimaryContainer else colors.onSurfaceVariant,
                            )
                        }
                        TextButton(
                            enabled = !entry.busy && token.isNotBlank(),
                            onClick = {
                                scope.launch {
                                    coordinator.refresh(token, botId, sessionId, messageId, entry.planId, fallbackContent)
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        ) { Text("刷新") }
                    }
                    Text(
                        plan.input.content,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurface,
                    )
                    val scheduleSummary = if (plan.input.frequency == PlanFrequency.WEEKLY.wire) {
                        "每周${formatWeekdayLabel(plan.input.weekday)} ${plan.input.localTime.orEmpty()}"
                    } else {
                        "单次 · ${formatPlanInstant(plan.input.runAt, plan.input.timeZone)}"
                    }
                    Text(
                        "$scheduleSummary · 时区 ${plan.input.timeZone}",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                    plan.nextAt?.let { next ->
                        val nextLabel = if (phase.isAiTask) "下次执行" else "下次提醒"
                        Text(
                            "$nextLabel：${formatPlanInstant(next, plan.input.timeZone)}",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.primary,
                        )
                    }
                    entry.notice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.primary) }
                    entry.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.error) }
                    if (!phase.isAiTask && plan.status == "active" && (!notificationsEnabled || !notificationsSystemAllowed)) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = colors.secondaryContainer.copy(alpha = 0.65f),
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    if (!notificationsEnabled) "开启任务页系统通知，到点可收到提醒推送。"
                                    else "系统通知权限未开启，暂无法弹窗提醒。",
                                    Modifier.weight(1f),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSecondaryContainer,
                                )
                                TextButton(
                                    onClick = onOpenTasks,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                ) { Text("去开启") }
                            }
                        }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = onOpenTasks,
                            enabled = !entry.busy,
                            shape = RoundedCornerShape(12.dp),
                        ) { Text("查看计划") }
                        if (plan.status != "finished") {
                            TextButton(
                                enabled = !entry.busy && token.isNotBlank(),
                                onClick = { confirmCancel = true },
                            ) {
                                Text(
                                    if (entry.busy) "取消中…" else if (phase.isAiTask) "取消计划" else "取消提醒",
                                    color = colors.error,
                                )
                            }
                        }
                    }
                }

                is ReminderCardPhase.DraftReady -> {
                    val form = phase.form
                    val issues = remember(form) { form.missingOrInvalidReasons() }
                    val showEditor = form.editing || issues.isNotEmpty()
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            "待确认提醒",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.onSurface,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                        Text(
                            "确认前不会创建",
                            modifier = Modifier
                                .align(Alignment.CenterVertically)
                                .clip(RoundedCornerShape(99.dp))
                                .background(colors.secondaryContainer)
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSecondaryContainer,
                        )
                        if (issues.isEmpty()) {
                            TextButton(
                                enabled = !entry.busy,
                                onClick = {
                                    coordinator.updateForm(entry.planId) { it.copy(editing = !it.editing) }
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) { Text(if (form.editing) "收起修改" else "修改") }
                        }
                    }

                    if (!showEditor) {
                        Text(
                            if (form.kind == PlanKind.AI_TASK) "执行内容：${form.content.trim()}"
                            else "事项：${form.content.trim()}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurface,
                        )
                        val whenSummary = when (form.frequency) {
                            PlanFrequency.WEEKLY -> "每周${formatWeekdayLabel(form.weekday)} ${form.weeklyTime}"
                            PlanFrequency.ONCE -> "单次 · ${form.onceDate} ${form.onceTime}"
                            null -> "未指定"
                        }
                        Text(
                            "时间：$whenSummary",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                        Text(
                            if (form.kind == PlanKind.AI_TASK) {
                                "时区：${form.timeZone}（到点执行一次，并把结果发回本会话）"
                            } else {
                                "时区：${form.timeZone}（到点仅提醒，不调用模型）"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    } else {
                        if (issues.isNotEmpty()) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = colors.secondaryContainer.copy(alpha = 0.65f),
                            ) {
                                Column(
                                    Modifier.fillMaxWidth().padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Text(
                                        "部分信息尚不明确，请补充核对后再确认：",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.onSecondaryContainer,
                                    )
                                    issues.forEach { reason ->
                                        Text(
                                            "· $reason",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.onSecondaryContainer,
                                        )
                                    }
                                }
                            }
                        }
                        ReminderDraftEditorFields(
                            form = form,
                            enabled = !entry.busy,
                            onChange = { next -> coordinator.updateForm(entry.planId) { next } },
                        )
                    }

                    entry.notice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.primary) }
                    entry.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.error) }

                    // Single primary action on the confirmation card.
                    Column(
                        Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Button(
                            onClick = {
                                scope.launch {
                                    val created = coordinator.confirmCreate(token, botId, entry.planId)
                                    if (created != null) onPlanChanged()
                                }
                            },
                            enabled = !entry.busy && token.isNotBlank() && issues.isEmpty(),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                        ) {
                            Text(
                                when {
                                    entry.busy -> "创建中…"
                                    entry.uncertainCreateReceipt -> "重试创建"
                                    else -> "确认创建"
                                },
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        if (entry.uncertainCreateReceipt) {
                            TextButton(
                                enabled = !entry.busy && token.isNotBlank(),
                                onClick = {
                                    scope.launch {
                                        coordinator.refresh(token, botId, sessionId, messageId, entry.planId, fallbackContent)
                                    }
                                },
                                modifier = Modifier.align(Alignment.End),
                            ) { Text("先核对服务端状态") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReminderDraftEditorFields(
    form: ReminderConfirmForm,
    enabled: Boolean,
    onChange: (ReminderConfirmForm) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("到点做什么", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(colors.surfaceVariant)
                .padding(4.dp)
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            PlanKind.entries.forEach { option ->
                val selected = form.kind == option
                Box(
                    Modifier
                        .weight(1f)
                        .height(38.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (selected) colors.surface else Color.Transparent)
                        .selectable(selected = selected, enabled = enabled, role = Role.RadioButton) {
                            onChange(form.copy(kind = option))
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (option == PlanKind.AI_TASK) "执行并发回本会话" else "仅提醒",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (selected) colors.onSurface else colors.onSurfaceVariant,
                    )
                }
            }
        }
        if (form.kind == PlanKind.AI_TASK) {
            Text(
                "到点会调用模型执行这条内容，并把结果作为一条消息发回当前会话；不会创建新的外部资讯来源。",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
        AbuTextField(
            value = form.content,
            onValueChange = { if (it.length <= 8000) onChange(form.copy(content = it)) },
            label = if (form.kind == PlanKind.AI_TASK) "执行内容" else "提醒事项",
            placeholder = if (form.kind == PlanKind.AI_TASK) "例如：每天早上九点整理已保存的科技资讯" else "例如：倒垃圾、吃药、开会",
            enabled = enabled,
            singleLine = false,
            minLines = 1,
            maxLines = 3,
            isError = form.content.isBlank() || form.content.codePointCount(0, form.content.length) > TaskTextLimit,
            modifier = Modifier.fillMaxWidth(),
        )
        Text("重复周期", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(colors.surfaceVariant)
                .padding(4.dp)
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            PlanFrequency.entries.forEach { freq ->
                val selected = form.frequency == freq
                Box(
                    Modifier
                        .weight(1f)
                        .heightIn(min = 38.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (selected) colors.surface else Color.Transparent)
                        .then(
                            if (selected) Modifier.border(0.6.dp, colors.outlineVariant, RoundedCornerShape(9.dp))
                            else Modifier,
                        )
                        .selectable(
                            selected = selected,
                            enabled = enabled,
                            role = Role.RadioButton,
                            onClick = { onChange(form.copy(frequency = freq)) },
                        )
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        freq.label,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (selected) colors.onSurface else colors.onSurfaceVariant,
                    )
                }
            }
        }
        when (form.frequency) {
            PlanFrequency.ONCE -> {
                AbuTextField(
                    value = form.onceDate,
                    onValueChange = { onChange(form.copy(onceDate = it)) },
                    label = "执行日期（YYYY-MM-DD）",
                    placeholder = "2026-12-05",
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth(),
                )
                AbuTextField(
                    value = form.onceTime,
                    onValueChange = { onChange(form.copy(onceTime = it)) },
                    label = "当地时间（HH:mm）",
                    placeholder = "20:00",
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            PlanFrequency.WEEKLY -> {
                Text("每周几", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    (1..7).forEach { day ->
                        val selected = form.weekday == day
                        val shape = RoundedCornerShape(10.dp)
                        Box(
                            Modifier
                                .clip(shape)
                                .background(if (selected) colors.primaryContainer else colors.surfaceVariant.copy(alpha = 0.7f))
                                .border(
                                    if (selected) 1.dp else 0.5.dp,
                                    if (selected) colors.primary else colors.outlineVariant,
                                    shape,
                                )
                                .clickable(enabled = enabled) { onChange(form.copy(weekday = day)) }
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                        ) {
                            Text(
                                formatWeekdayLabel(day),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (selected) colors.onPrimaryContainer else colors.onSurface,
                            )
                        }
                    }
                }
                AbuTextField(
                    value = form.weeklyTime,
                    onValueChange = { onChange(form.copy(weeklyTime = it)) },
                    label = "当地时间（HH:mm）",
                    placeholder = "20:00",
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            null -> Unit
        }
        AbuTextField(
            value = form.timeZone,
            onValueChange = { onChange(form.copy(timeZone = it)) },
            label = "时区（IANA）",
            placeholder = "Asia/Shanghai",
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
