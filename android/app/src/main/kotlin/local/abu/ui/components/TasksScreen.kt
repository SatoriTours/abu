package local.abu.ui.components

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import local.abu.R
import local.abu.data.Bot
import local.abu.data.TaskPlan
import local.abu.data.TaskRecord
import local.abu.data.TaskStatus
import local.abu.notifications.ScheduleNotificationsController
import local.abu.ui.model.PlanFrequency
import local.abu.ui.model.PlanKind
import local.abu.ui.model.TaskKey
import local.abu.ui.model.TaskSchedulesState
import local.abu.ui.model.TaskTextLimit
import local.abu.ui.model.TasksState
import local.abu.ui.model.formatPlanInstant
import local.abu.ui.model.formatPlanLastStatus
import local.abu.ui.model.formatWeekdayLabel
import local.abu.ui.model.key

@Composable
internal fun TasksScreen(
    state: TasksState,
    schedules: TaskSchedulesState,
    notifications: ScheduleNotificationsController,
    bots: List<Bot>,
    onRefresh: () -> Unit,
    onSelectBot: (String?) -> Unit,
    onLoadOlder: () -> Unit,
    onSubmit: (String) -> Unit,
    onVerifyPending: () -> Unit = {},
    onRerun: (TaskKey) -> Unit,
    onCancel: (TaskKey) -> Unit,
    onSubmitPlan: (onCreated: () -> Unit) -> Unit,
    onTogglePlanPaused: (TaskPlan, Boolean) -> Unit,
    onDeletePlan: (TaskPlan) -> Unit,
    onLoadPlanHistory: (refresh: Boolean) -> Unit,
    onLoadOlderPlanHistory: () -> Unit,
    onEnableNotifications: () -> Unit,
    onDisableNotifications: () -> Unit,
    onBack: (() -> Unit)? = null,
    sessionTitle: String? = null,
    onLegacyView: (Boolean) -> Unit = {},
) {
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { onRefresh() }
    val context = LocalContext.current
    var confirmAbandon by remember(state.pending?.id) { mutableStateOf(false) }
    var createPlanOpen by remember { mutableStateOf(false) }
    var pendingDeletePlan by remember { mutableStateOf<TaskPlan?>(null) }
    val pending = state.pending
    val selected = state.selectedBotId
    var filterOpen by remember { mutableStateOf(false) }
    var legacyView by remember(state.sessionFilter) { mutableStateOf(false) }
    val listedTasks = if (legacyView) state.legacyTasks else state.visibleTasks
    fun botName(id: String) = bots.firstOrNull { it.id == id }?.name ?: id

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            onEnableNotifications()
        } else {
            notifications.onPermissionDenied()
        }
    }

    LaunchedEffect(schedules.familyAccountEnabled) {
        if (!schedules.familyAccountEnabled) {
            createPlanOpen = false
            pendingDeletePlan = null
        }
    }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).imePadding()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().wrapContentWidth().widthIn(max = 720.dp),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                val density = LocalDensity.current
                val textMeasurer = rememberTextMeasurer()
                val titleStyle = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold)
                val actionStyle = MaterialTheme.typography.labelLarge
                val refreshEnabled = state.hasToken && !state.busy && !schedules.busy
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val titleWidth = textMeasurer.measure(
                        text = "任务与定时",
                        style = titleStyle,
                        density = density,
                    ).size.width
                    val minTextButtonPx = with(density) { 58.dp.toPx() }
                    val textButtonHPadPx = with(density) { 24.dp.toPx() }
                    val backTextWidth = maxOf(
                        minTextButtonPx,
                        textMeasurer.measure(
                            text = "返回对话",
                            style = actionStyle,
                            density = density,
                        ).size.width + textButtonHPadPx,
                    )
                    val refreshTextWidth = maxOf(
                        minTextButtonPx,
                        textMeasurer.measure(
                            text = "刷新",
                            style = actionStyle,
                            density = density,
                        ).size.width + textButtonHPadPx,
                    )
                    val actionTextWidth = (if (onBack != null) backTextWidth else 0f) + refreshTextWidth
                    val textLayoutNeeded = actionTextWidth + titleWidth + with(density) { 4.dp.toPx() }
                    val availableWidth = constraints.maxWidth.toFloat()
                    val iconButtonPx = with(density) { 48.dp.toPx() }
                    val iconGapPx = with(density) { 4.dp.toPx() }
                    val singleRowTitleAvail = availableWidth -
                        (if (onBack != null) iconButtonPx + iconGapPx else 0f) -
                        iconButtonPx - iconGapPx
                    when {
                        availableWidth >= textLayoutNeeded -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                                    if (onBack != null) {
                                        TextButton(onClick = onBack) { Text("返回对话") }
                                    }
                                    Text("任务与定时", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                                }
                                TextButton(
                                    onClick = onRefresh,
                                    enabled = refreshEnabled,
                                ) {
                                    Text("刷新")
                                }
                            }
                        }
                        titleWidth <= singleRowTitleAvail - 1f -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (onBack != null) {
                                    IconButton(
                                        onClick = onBack,
                                        modifier = Modifier.size(48.dp),
                                    ) {
                                        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "返回对话")
                                    }
                                    Spacer(Modifier.width(4.dp))
                                }
                                Text(
                                    "任务与定时",
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(Modifier.width(4.dp))
                                IconButton(
                                    onClick = onRefresh,
                                    enabled = refreshEnabled,
                                    modifier = Modifier.size(48.dp),
                                ) {
                                    Icon(painterResource(R.drawable.ic_refresh), contentDescription = "刷新")
                                }
                            }
                        }
                        else -> {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (onBack != null) {
                                        IconButton(
                                            onClick = onBack,
                                            modifier = Modifier.size(48.dp),
                                        ) {
                                            Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "返回对话")
                                        }
                                    }
                                    Spacer(Modifier.weight(1f))
                                    IconButton(
                                        onClick = onRefresh,
                                        enabled = refreshEnabled,
                                        modifier = Modifier.size(48.dp),
                                    ) {
                                        Icon(painterResource(R.drawable.ic_refresh), contentDescription = "刷新")
                                    }
                                }
                                Text(
                                    "任务与定时",
                                    style = titleStyle.copy(lineBreak = LineBreak.Heading),
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }
            if (state.sessionFilter != null) {
                item {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                if (legacyView) "历史任务（无会话归属）" else "仅本会话任务" + (sessionTitle?.let { " · " + it } ?: ""),
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                            TextButton(onClick = {
                                legacyView = !legacyView
                                onLegacyView(legacyView)
                            }) {
                                Text(if (legacyView) "返回本会话" else "历史任务")
                            }
                        }
                    }
                }
            }
            item {
                Box {
                    OutlinedButton(
                        onClick = { filterOpen = true },
                        enabled = state.hasToken && !state.busy && schedules.sessionContextId == null,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
                        modifier = Modifier.heightIn(min = 42.dp),
                    ) {
                        Text(if (selected == null) "范围：全部角色" else "范围：${botName(selected)}")
                    }
                    DropdownMenu(expanded = filterOpen, onDismissRequest = { filterOpen = false }) {
                        DropdownMenuItem(text = { Text("全部角色") }, onClick = {
                            onSelectBot(null); filterOpen = false
                        })
                        bots.forEach { bot ->
                            DropdownMenuItem(text = { Text(bot.name) }, onClick = {
                                onSelectBot(bot.id); filterOpen = false
                            })
                        }
                    }
                }
                if (selected == null && pending == null) {
                    Text(
                        "所选范围为全部角色。新建任务或查看定时计划前请选择负责的角色。",
                        Modifier.padding(top = 6.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Family-account system notifications card (hidden in dev mode / unauthenticated).
            if (notifications.familyAccountEnabled) {
                item(key = "__schedule_notifications__") {
                    SystemNotificationsCard(
                        notifications = notifications,
                        onToggle = { turnOn ->
                            if (!turnOn) {
                                onDisableNotifications()
                            } else if (Build.VERSION.SDK_INT >= 33 &&
                                ContextCompat.checkSelfPermission(
                                    context,
                                    Manifest.permission.POST_NOTIFICATIONS,
                                ) != PackageManager.PERMISSION_GRANTED
                            ) {
                                permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                onEnableNotifications()
                            }
                        },
                        onCheckSystemStatus = { notifications.refreshLocalStatus() },
                    )
                }
            }

            // Family-account scheduled plans management card (hidden in dev mode / unauthenticated).
            if (schedules.familyAccountEnabled) {
                item(key = "__scheduled_plans__") {
                    ScheduledPlansCard(
                        schedules = schedules,
                        selectedBotId = selected,
                        bots = bots,
                        botName = ::botName,
                        onOpenCreate = {
                            if (schedules.pendingCreate == null) {
                                schedules.prepareCreateForm(selected ?: bots.firstOrNull()?.id)
                            }
                            createPlanOpen = true
                        },
                        onTogglePaused = onTogglePlanPaused,
                        onRequestDelete = { plan -> pendingDeletePlan = plan },
                        onToggleHistory = {
                            if (schedules.toggleHistoryExpanded()) {
                                onLoadPlanHistory(false)
                            }
                        },
                        onRefreshHistory = { onLoadPlanHistory(true) },
                        onLoadOlderHistory = onLoadOlderPlanHistory,
                    )
                }
            }

            item {
                Text(
                    "每条普通任务只执行一次文本请求。关闭应用后任务仍可继续，但 Go 后台须保持运行。取消不保证远端停止计算或计费。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (!state.hasToken) {
                item {
                    TaskNotice("请先登录家庭账号，再查看或创建后台任务。")
                }
            }
            state.operation?.let { operation ->
                item {
                    Text(
                        when (operation) {
                            TasksState.Operation.REFRESH -> "正在读取任务…"
                            TasksState.Operation.LOAD_OLDER -> "正在加载更早任务…"
                            TasksState.Operation.SUBMIT -> "正在提交任务…"
                            TasksState.Operation.VERIFY -> "正在核对原任务…"
                            TasksState.Operation.CANCEL -> "正在请求取消…"
                        },
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
            state.error?.let { message -> item { TaskNotice(message, isError = true) } }
            if (state.modelConfigured == false) item { TaskNotice("后台未配置模型。仍可查看任务记录。") }
            if (state.hasOtherUnscopedPending) item {
                TaskNotice("另一个角色有待确认的任务。请选择原角色核对后再提交。")
            }
            if (state.pendingStorageUnavailable) item {
                TaskNotice("本机待确认记录不可读写。请重新打开任务页后核对。", isError = true)
            }
            if (state.storageAvailable == false) item { TaskNotice("任务存储不可写。仍可查看上次确认的记录。") }

            item {
                TaskSurface {
                    Text(if (pending != null) "待确认 · ${botName(pending.botId)}"
                        else selected?.let { "新建任务 · ${botName(it)}" } ?: "单次文本任务", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    AbuTextField(
                        value = pending?.content ?: state.draft,
                        onValueChange = state::edit,
                        label = if (pending == null) "任务正文" else "待确认正文",
                        placeholder = "输入要后台执行的文本任务…",
                        readOnly = state.busy || pending != null,
                        enabled = state.hasToken && (selected != null || pending != null),
                        singleLine = false,
                        minLines = 3,
                        maxLines = 6,
                        isError = pending == null && state.draftLength > TaskTextLimit,
                        supportingText = if (pending == null) {
                            if (state.draftLength > TaskTextLimit) "最多 $TaskTextLimit 字符，请缩短正文。"
                            else "${state.draftLength} / $TaskTextLimit 字符"
                        } else null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (pending != null && state.operation != TasksState.Operation.SUBMIT) {
                        Text(
                            "尚未确认提交。可以按原编号查证或手动重试原文。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    val target = pending?.botId ?: selected
                    Button(onClick = { target?.let(onSubmit) }, enabled = target?.let(state::canSubmitFor) == true) {
                        Text(if (pending == null) "创建任务" else "重试原任务")
                    }
                    if (pending != null) {
                        TextButton(onClick = onVerifyPending, enabled = !state.busy) {
                            Text(if (state.operation == TasksState.Operation.VERIFY) "正在查证…" else "查证原任务")
                        }
                        TextButton(onClick = { confirmAbandon = true }, enabled = !state.busy) {
                            Text("放弃未确认提交")
                        }
                    }
                }
            }

            item {
                Text("任务记录", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            if (listedTasks.isEmpty()) {
                item {
                    val message = when {
                        !state.hasToken -> "登录后可读取任务记录。"
                        state.operation == TasksState.Operation.REFRESH -> "正在从后台加载记录。"
                        !state.loaded -> "尚未读取记录，可点击刷新。"
                        else -> if (selected == null) "还没有任务" else "这个角色还没有任务"
                    }
                    TaskNotice(message)
                }
            }

            items(listedTasks.asReversed(), key = { "${it.botId}:${it.id}" }) { task ->
                TaskCard(
                    task = task,
                    botName = botName(task.botId),
                    canCancel = state.canCancel(task),
                    canRerun = state.canRerun(task),
                    onCancel = { onCancel(task.key) },
                    onRerun = { onRerun(task.key) }
                )
            }
            if (state.hasMore) {
                item(key = "__load_older_tasks__") {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        state.loadOlderError?.let { message ->
                            TaskNotice(message, isError = true)
                        }
                        OutlinedButton(
                            onClick = onLoadOlder,
                            enabled = state.canLoadOlder,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
                            modifier = Modifier.heightIn(min = 42.dp),
                        ) {
                            Text(if (state.operation == TasksState.Operation.LOAD_OLDER) "正在加载更早…" else "加载更早")
                        }
                    }
                }
            }
        }
    }

    if (confirmAbandon && pending != null) {
        AlertDialog(
            onDismissRequest = { confirmAbandon = false },
            title = { Text("放弃此次重试？") },
            text = { Text("任务可能已在后台创建。放弃只会清除本次重试信息，不会取消任务。请先刷新查看记录，避免重复创建。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        state.abandon()
                        confirmAbandon = false
                    },
                    enabled = !state.busy
                ) { Text("确认放弃") }
            },
            dismissButton = { TextButton(onClick = { confirmAbandon = false }) { Text("继续保留") } }
        )
    }

    if (schedules.familyAccountEnabled && createPlanOpen) {
        CreatePlanDialog(
            schedules = schedules,
            bots = bots,
            botName = ::botName,
            onDismiss = { if (!schedules.createBusy) createPlanOpen = false },
            onSubmit = { onSubmitPlan { createPlanOpen = false } },
        )
    }

    val deleteTarget = if (schedules.familyAccountEnabled) pendingDeletePlan else null
    if (deleteTarget != null) {
        AlertDialog(
            onDismissRequest = { if (schedules.mutatingPlanId == null) pendingDeletePlan = null },
            shape = RoundedCornerShape(22.dp),
            title = { Text("删除定时计划？", fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    "删除后该定时计划将立即停止，尚未开始的排队任务也会被取消，且无法恢复。",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            dismissButton = {
                TextButton(
                    enabled = schedules.mutatingPlanId == null,
                    onClick = { pendingDeletePlan = null },
                ) { Text("取消") }
            },
            confirmButton = {
                TextButton(
                    enabled = schedules.mutatingPlanId == null,
                    onClick = {
                        val target = deleteTarget
                        pendingDeletePlan = null
                        onDeletePlan(target)
                    },
                ) { Text("确认删除", color = MaterialTheme.colorScheme.error) }
            },
        )
    }
}

@Composable
private fun SystemNotificationsCard(
    notifications: ScheduleNotificationsController,
    onToggle: (Boolean) -> Unit,
    onCheckSystemStatus: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    TaskSurface {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "系统通知",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                )
                Text(
                    text = if (notifications.busy) "正在建立通知起点…"
                    else if (notifications.enabled && notifications.systemAllowed) "已开启（联网后台定期检查）"
                    else if (notifications.enabled) "系统权限或通道已关闭"
                    else "未开启",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (notifications.enabled && !notifications.systemAllowed) colors.error else colors.onSurfaceVariant,
                )
            }
            Switch(
                checked = notifications.enabled,
                enabled = !notifications.busy,
                onCheckedChange = onToggle,
            )
        }

        Text(
            text = "通过系统 WorkManager 联网定期拉取事件游标（最短约 15 分钟周期），受系统省电策略影响可能延迟；非精确闹钟，不承诺分钟级送达。通知默认不展示提示词、任务正文或账号隐私，也不调用模型。",
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )

        notifications.statusNotice?.let { notice ->
            TaskNotice(notice, isError = notifications.enabled && !notifications.systemAllowed)
        }
        notifications.error?.let { err ->
            TaskNotice(err, isError = true)
        }
        if (!notifications.systemAllowed) {
            TextButton(
                onClick = onCheckSystemStatus,
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
            ) {
                Text("重新检查系统通知状态", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun ScheduledPlansCard(
    schedules: TaskSchedulesState,
    selectedBotId: String?,
    bots: List<Bot>,
    botName: (String) -> String,
    onOpenCreate: () -> Unit,
    onTogglePaused: (TaskPlan, Boolean) -> Unit,
    onRequestDelete: (TaskPlan) -> Unit,
    onToggleHistory: () -> Unit,
    onRefreshHistory: () -> Unit,
    onLoadOlderHistory: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    TaskSurface {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "定时计划",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                )
                Text(
                    text = selectedBotId?.let {
                        "当前角色：${botName(it)} · 在用 ${schedules.plans.size} / 100"
                    } ?: "家庭账号定时提醒与定时任务",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            FilledTonalButton(
                enabled = bots.isNotEmpty() && !schedules.createBusy,
                onClick = onOpenCreate,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = colors.surfaceVariant,
                    contentColor = colors.onSurface,
                ),
            ) {
                Text(if (schedules.pendingCreate != null) "继续未确认计划" else "新建计划")
            }
        }

        schedules.notice?.let { msg -> TaskNotice(msg) }
        schedules.error?.let { msg -> TaskNotice(msg, isError = true) }

        if (selectedBotId == null) {
            TaskNotice("请在上方「范围」选择一个角色查看其定时计划，或直接点击「新建计划」选择所属角色。")
        } else {
            if (schedules.busy && !schedules.loaded) {
                Text(
                    text = "正在加载在用计划…",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            } else if (schedules.loaded && schedules.plans.isEmpty()) {
                TaskNotice("该角色暂无在用定时计划。")
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    schedules.plans.forEach { plan ->
                        ScheduledPlanItem(
                            plan = plan,
                            mutating = schedules.mutatingPlanId == plan.input.id,
                            actionsEnabled = !schedules.busy && schedules.mutatingPlanId == null,
                            onTogglePaused = { onTogglePaused(plan, plan.status == "active") },
                            onDelete = { onRequestDelete(plan) },
                        )
                    }
                }
            }

            HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)

            // Separate on-demand finished plan history (never merged into active 100 list or auto-fetched).
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = if (schedules.historyLoaded) {
                        "已完成计划历史（已加载 ${schedules.historyPlans.size}）"
                    } else {
                        "已完成计划历史"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                    color = colors.onSurface,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (schedules.historyExpanded) {
                        TextButton(
                            enabled = !schedules.historyLoading,
                            onClick = onRefreshHistory,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text(if (schedules.historyLoading) "读取中…" else "刷新", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    TextButton(
                        onClick = onToggleHistory,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = if (schedules.historyExpanded) "收起" else "展开查看",
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }

            if (schedules.historyExpanded) {
                schedules.historyError?.let { msg -> TaskNotice(msg, isError = true) }
                if (schedules.historyLoading && !schedules.historyLoaded) {
                    Text(
                        text = "正在按需读取已完成计划…",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                } else if (schedules.historyLoaded && schedules.historyPlans.isEmpty()) {
                    TaskNotice("该角色暂无已完成的历史计划。")
                } else if (schedules.historyPlans.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        schedules.historyPlans.forEach { plan ->
                            FinishedPlanItem(plan = plan)
                        }
                    }
                }
                if (schedules.historyNextBefore != null) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        OutlinedButton(
                            onClick = onLoadOlderHistory,
                            enabled = schedules.canLoadMoreHistory,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(0.75.dp, colors.outlineVariant),
                        ) {
                            Text(if (schedules.historyLoading) "正在加载更早…" else "加载更早历史")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ScheduledPlanItem(
    plan: TaskPlan,
    mutating: Boolean,
    actionsEnabled: Boolean,
    onTogglePaused: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val isPaused = plan.status == "paused"
    val isAiTask = plan.input.kind == PlanKind.AI_TASK.wire
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = colors.surfaceVariant.copy(alpha = 0.35f),
        border = BorderStroke(0.6.dp, colors.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = if (isPaused) "已暂停" else "生效中",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isPaused) colors.onSurfaceVariant else colors.primary,
                )
                Text(
                    text = if (plan.input.kind == "web_monitor") "网页监控" else if (isAiTask) "AI 定时任务" else "普通提醒",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSecondaryContainer,
                    modifier = Modifier
                        .clip(RoundedCornerShape(99.dp))
                        .background(colors.secondaryContainer.copy(alpha = 0.7f))
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                )
            }
            Text(
                text = plan.input.content,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurface,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            plan.input.targetUrl?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            val scheduleLabel = if (plan.input.kind == "web_monitor") {
                "每天 ${plan.input.localTime.orEmpty()}"
            } else if (plan.input.frequency == PlanFrequency.WEEKLY.wire) {
                "每周${formatWeekdayLabel(plan.input.weekday)} ${plan.input.localTime.orEmpty()}"
            } else {
                "单次 · ${formatPlanInstant(plan.input.runAt, plan.input.timeZone)}"
            }
            Text(
                text = "$scheduleLabel · 时区 ${plan.input.timeZone}",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
            if (plan.nextAt != null) {
                Text(
                    text = "下次执行：${formatPlanInstant(plan.nextAt, plan.input.timeZone)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            if (plan.lastAt != null) {
                Text(
                    text = "上次：${formatPlanInstant(plan.lastAt, plan.input.timeZone)} · ${formatPlanLastStatus(plan.lastStatus)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(
                    enabled = actionsEnabled,
                    onClick = onTogglePaused,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = when {
                            mutating -> "处理中…"
                            isPaused -> "恢复"
                            else -> "暂停"
                        },
                    )
                }
                TextButton(
                    enabled = actionsEnabled,
                    onClick = onDelete,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text("删除", color = if (actionsEnabled) colors.error else colors.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun FinishedPlanItem(plan: TaskPlan) {
    val colors = MaterialTheme.colorScheme
    val isAiTask = plan.input.kind == PlanKind.AI_TASK.wire
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = colors.surfaceVariant.copy(alpha = 0.25f),
        border = BorderStroke(0.5.dp, colors.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(11.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "已结束",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
                Text(
                    text = if (plan.input.kind == "web_monitor") "网页监控" else if (isAiTask) "AI 定时任务" else "普通提醒",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
            }
            Text(
                text = plan.input.content,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "时区 ${plan.input.timeZone}" + (plan.lastAt?.let {
                    " · 结束于 ${formatPlanInstant(it, plan.input.timeZone)} · ${formatPlanLastStatus(plan.lastStatus)}"
                } ?: ""),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun CreatePlanDialog(
    schedules: TaskSchedulesState,
    bots: List<Bot>,
    botName: (String) -> String,
    onDismiss: () -> Unit,
    onSubmit: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var botMenuOpen by remember { mutableStateOf(false) }
    val locked = schedules.createBusy || schedules.pendingCreate != null
    val monitor = schedules.createMonitor
    schedules.monitorReview?.let { input ->
        AlertDialog(
            onDismissRequest = schedules::dismissReview,
            title = { Text("确认每日监控") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("${botName(input.botId)} · 本会话 · 每天 ${input.localTime}（${input.timeZone}）")
                    Text(input.targetUrl.orEmpty())
                    Text("分析范围：${input.content}")
                    Text("服务器匿名只读页面标题和正文前 2000 字。首次建立基线；之后仅变化时将前后摘录和范围发给服务默认模型，可能产生费用，结果回到本会话。")
                    Text("手机关闭时仍执行。连续失败三次自动暂停。通知须开启，由系统定期同步，可能延迟。可在计划中暂停或删除。")
                }
            },
            confirmButton = { TextButton(onClick = onSubmit, enabled = !locked) { Text("确认并启用") } },
            dismissButton = { TextButton(onClick = schedules::dismissReview) { Text("返回修改") } },
        )
        return
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        shape = RoundedCornerShape(22.dp),
        title = {
            Text(
                text = if (schedules.pendingCreate != null) "待确认定时计划" else "新建定时计划",
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Bot picker
                Box {
                    OutlinedButton(
                        enabled = !locked && schedules.sessionContextId == null,
                        onClick = { botMenuOpen = true },
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(0.75.dp, colors.outlineVariant),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        val chosen = schedules.createBotId.takeIf { it.isNotBlank() }?.let(botName) ?: "请选择所属角色"
                        Text("所属角色：$chosen")
                    }
                    DropdownMenu(expanded = botMenuOpen, onDismissRequest = { botMenuOpen = false }) {
                        bots.forEach { bot ->
                            DropdownMenuItem(
                                text = { Text(bot.name) },
                                onClick = {
                                    schedules.createBotId = bot.id
                                    botMenuOpen = false
                                },
                            )
                        }
                    }
                }

                if ((schedules.sessionContextId != null && !schedules.legacyOnly) || monitor) {
                    OutlinedButton(
                        enabled = !locked,
                        onClick = { schedules.createMonitor = !monitor },
                    ) { Text(if (monitor) "改建普通计划" else "每天监控公开网页变化") }
                } else {
                    Text("监控公开网页：请从目标对话的「计划与网页监控」进入。", style = MaterialTheme.typography.bodySmall)
                }
                if (monitor) {
                    AbuTextField(
                        value = schedules.monitorUrl,
                        onValueChange = { schedules.monitorUrl = it },
                        label = "固定公开网址（白名单 HTTPS）",
                        placeholder = "https://…",
                        enabled = !locked,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    AbuTextField(
                        value = schedules.createWeeklyTime,
                        onValueChange = { schedules.createWeeklyTime = it },
                        label = "每天执行时间（HH:mm）",
                        placeholder = "09:00",
                        enabled = !locked,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    // Kind selector (Reminder default, AI Task opt-in with explicit explanation)
                    Text("计划类型", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.surfaceVariant)
                            .padding(4.dp)
                            .selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        PlanKind.entries.forEach { kind ->
                            val selected = schedules.createKind == kind
                            Box(
                                Modifier
                                    .weight(1f)
                                    .height(36.dp)
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(if (selected) colors.surface else Color.Transparent)
                                    .then(
                                        if (selected) Modifier.border(0.6.dp, colors.outlineVariant, RoundedCornerShape(9.dp))
                                        else Modifier
                                    )
                                    .selectable(
                                        selected = selected,
                                        enabled = !locked,
                                        role = Role.RadioButton,
                                        onClick = { schedules.createKind = kind },
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = if (kind == PlanKind.REMINDER) "普通提醒" else "AI 任务",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (selected) colors.onSurface else colors.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    Text(
                        text = if (schedules.createKind == PlanKind.REMINDER) {
                            "默认普通提醒：到点仅记录提醒事件，不调用 AI 模型。"
                        } else {
                            "AI 定时任务：到点会自动发起后台 AI 任务并调用模型，可能产生模型调用与费用。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )

                    // Frequency selector
                    Text("执行频率", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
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
                            val selected = schedules.createFrequency == freq
                            Box(
                                Modifier
                                    .weight(1f)
                                    .height(36.dp)
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(if (selected) colors.surface else Color.Transparent)
                                    .then(
                                        if (selected) Modifier.border(0.6.dp, colors.outlineVariant, RoundedCornerShape(9.dp))
                                        else Modifier
                                    )
                                    .selectable(
                                        selected = selected,
                                        enabled = !locked,
                                        role = Role.RadioButton,
                                        onClick = { schedules.createFrequency = freq },
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = freq.label,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (selected) colors.onSurface else colors.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    if (schedules.createFrequency == PlanFrequency.ONCE) {
                        AbuTextField(
                            value = schedules.createOnceDate,
                            onValueChange = { schedules.createOnceDate = it },
                            label = "执行日期（YYYY-MM-DD）",
                            placeholder = "2026-12-03",
                            enabled = !locked,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        AbuTextField(
                            value = schedules.createOnceTime,
                            onValueChange = { schedules.createOnceTime = it },
                            label = "执行时间（HH:mm，未来时刻）",
                            placeholder = "09:30",
                            enabled = !locked,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        Text("重复星期", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            (1..7).forEach { day ->
                                val selected = schedules.createWeekday == day
                                Text(
                                    text = formatWeekdayLabel(day),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (selected) colors.onPrimary else colors.onSurface,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(if (selected) colors.primary else colors.surfaceVariant)
                                        .clickable(enabled = !locked) { schedules.createWeekday = day }
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                )
                            }
                        }
                        AbuTextField(
                            value = schedules.createWeeklyTime,
                            onValueChange = { schedules.createWeeklyTime = it },
                            label = "执行时间（HH:mm）",
                            placeholder = "09:00",
                            enabled = !locked,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                }

                AbuTextField(
                    value = schedules.createTimeZone,
                    onValueChange = { schedules.createTimeZone = it },
                    label = "IANA 时区",
                    placeholder = "Asia/Shanghai",
                    enabled = !locked,
                    modifier = Modifier.fillMaxWidth(),
                )

                AbuTextField(
                    value = schedules.createContent,
                    onValueChange = { schedules.createContent = it },
                    label = if (monitor) "变化分析范围（最多 300 字）" else if (schedules.createKind == PlanKind.REMINDER) "提醒内容" else "定时任务正文",
                    placeholder = if (monitor) "例如：只说明价格和上市日期的变化" else if (schedules.createKind == PlanKind.REMINDER) "输入提醒事项…" else "输入到点要执行的 AI 任务…",
                    enabled = !locked,
                    singleLine = false,
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth(),
                )

                schedules.createError?.let { msg ->
                    TaskNotice(msg, isError = true)
                }

                if (schedules.pendingCreate != null && !schedules.createBusy) {
                    TextButton(
                        onClick = schedules::abandonPendingCreate,
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        Text("放弃未确认计划（先刷新核对避免重复）", color = colors.error)
                    }
                }
            }
        },
        dismissButton = {
            TextButton(enabled = !schedules.createBusy, onClick = onDismiss) { Text("取消") }
        },
        confirmButton = {
            TextButton(
                enabled = !schedules.createBusy,
                onClick = { if (monitor && schedules.pendingCreate == null) schedules.reviewMonitor() else onSubmit() },
            ) {
                Text(
                    text = when {
                        schedules.createBusy -> "正在提交…"
                        schedules.pendingCreate != null -> "用同一编号重试"
                        monitor -> "核对监控计划"
                        else -> "创建计划"
                    },
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
    )
}

@Composable
private fun TaskCard(
    task: TaskRecord,
    botName: String,
    canCancel: Boolean,
    canRerun: Boolean,
    onCancel: () -> Unit,
    onRerun: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    TaskSurface {
        Text(
            when (task.status) {
                TaskStatus.QUEUED -> "排队中"
                TaskStatus.RUNNING -> "执行中"
                TaskStatus.COMPLETED -> "已完成"
                TaskStatus.FAILED -> "执行失败"
                TaskStatus.INTERRUPTED -> "已中断"
                TaskStatus.CANCELLED -> "已取消"
            },
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = if (task.status == TaskStatus.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
        )
        Text("负责角色：$botName", style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (expanded) {
            val context = LocalContext.current
            fun copyText(text: String) {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
                clipboard.setPrimaryClip(ClipData.newPlainText("abu-task", text))
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SelectionContainer { Text(task.content) }
                task.result?.let { resultText ->
                    Text(
                        "结果：",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    MarkdownContent(
                        text = resultText,
                        onCopyCode = ::copyText,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                task.errorCode?.let {
                    Text(
                        when (it) {
                            "monitor_failed" -> "监控未完成，请检查浏览器授权、页面和模型。未更新基线。"
                            "monitor_verification" -> "网页要求验证，未更新基线。"
                            "model_failed" -> "模型调用失败。"
                            "model_timeout" -> "模型调用超时。"
                            "interrupted" -> "任务在后台退出或重启时中断。"
                            "storage_uncertain" -> "最终结果未能确认写入存储。"
                            else -> "任务未成功完成。"
                        },
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Text("更新：${task.updatedAt}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            Text(task.content, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }

        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起详情" else "查看详情") }
            if (task.webMonitor) {
                Text("网页监控 · 在计划中管理", style = MaterialTheme.typography.labelMedium)
            } else when (task.status) {
                TaskStatus.QUEUED, TaskStatus.RUNNING ->
                    TextButton(onClick = onCancel, enabled = canCancel) { Text("取消任务") }
                TaskStatus.FAILED, TaskStatus.INTERRUPTED, TaskStatus.CANCELLED ->
                    TextButton(onClick = onRerun, enabled = canRerun) { Text("重新执行") }
                TaskStatus.COMPLETED -> Unit
            }
        }
    }
}

@Composable
private fun TaskSurface(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content,
        )
    }
}

@Composable
private fun TaskNotice(text: String, isError: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = if (isError) colors.errorContainer.copy(alpha = 0.45f) else colors.surfaceVariant.copy(alpha = 0.5f),
    ) {
        Text(
            text,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
            style = MaterialTheme.typography.bodySmall,
            color = if (isError) colors.error else colors.onSurfaceVariant,
        )
    }
}
