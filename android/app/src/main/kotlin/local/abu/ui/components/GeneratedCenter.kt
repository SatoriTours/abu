package local.abu.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import local.abu.R
import local.abu.data.Bot
import local.abu.data.GeneratedApp
import local.abu.data.GeneratedJob
import local.abu.ui.model.*

@Composable
internal fun GeneratedCenter(
    state: GeneratedUiState, bots: List<Bot>, scope: CoroutineScope, author: Bot?,
    chatContext: ChatDistillationContext? = null,
    onTodo: (() -> Unit)?, onBack: () -> Unit,
) {
    val route = state.route
    val scopedChatContext = chatContext?.takeIf { author != null && it.botId == author.id }
    var requestedVersion by remember(route) { mutableStateOf<Int?>(null) }
    var discardForm by remember(route is GeneratedRoute.Form) { mutableStateOf(false) }
    fun back() {
        if (!state.canGoBack) return
        if (state.pendingFormReplace != null) {
            state.cancelFormReplace()
            return
        }
        if (state.needsDiscardFormConfirmation) {
            discardForm = true
        } else onBack()
    }
    // Keeps real input across settings-only configuration changes; never saves the development credential.
    androidx.activity.compose.BackHandler(route != GeneratedRoute.Center || author != null) { back() }
    if (discardForm) {
        AlertDialog(onDismissRequest = { discardForm = false },
            title = { Text("放弃这次需求？") },
            text = { Text("未提交的需求不会送给模型。") },
            confirmButton = { TextButton(onClick = { discardForm = false; onBack() }) { Text("放弃需求") } },
            dismissButton = { TextButton(onClick = { discardForm = false }) { Text("继续编辑") } })
    }
    state.pendingFormReplace?.let { pending ->
        val form = (route as? GeneratedRoute.Form)?.form
        if (form != null) {
            val prompt = describeFormReplace(pending, form)
            AlertDialog(
                onDismissRequest = { state.cancelFormReplace() },
                title = { Text(prompt.title) },
                text = { Text(prompt.message) },
                confirmButton = {
                    TextButton(onClick = { state.confirmFormReplace() }) { Text(prompt.confirmLabel) }
                },
                dismissButton = {
                    TextButton(onClick = { state.cancelFormReplace() }) { Text("取消") }
                },
            )
        }
    }
    if (route is GeneratedRoute.View) {
        GeneratedPageScreen(state, route, scope, ::back)
        return
    }
    if (route is GeneratedRoute.Center) {
        LaunchedEffect(state, author?.id) { state.refreshCenter() }
    } else if (route is GeneratedRoute.Form && state.modelConfigured == null && state.apps.isEmpty()) {
        LaunchedEffect(state, author?.id) { state.refreshCenter() }
    }

    Column(Modifier.fillMaxSize().imePadding().wrapContentWidth().widthIn(max = 720.dp)) {
        if (route != GeneratedRoute.Center || author != null) {
            Row(Modifier.fillMaxWidth().padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = ::back, enabled = !state.busy) {
                    Icon(painterResource(R.drawable.ic_arrow_back), if (author != null && route == GeneratedRoute.Center) "返回对话" else "返回应用中心")
                }
                Text(
                    when (route) {
                        GeneratedRoute.Center -> "${author?.name.orEmpty()} · 小程序"
                        is GeneratedRoute.Form -> route.form.action.title
                        is GeneratedRoute.Job -> "生成任务"
                        is GeneratedRoute.Versions -> "资源版本"
                        else -> "小程序"
                    },
                    fontSize = if (route == GeneratedRoute.Center) 26.sp else 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
        }

        if (route == GeneratedRoute.Center) {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    if (author == null) Text("小程序", fontSize = 26.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        "生成后可反复使用，打开、刷新和保存不会调用 AI。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (author != null && scopedChatContext != null) {
                    item {
                        GeneratedCard {
                            Text(
                                "沉淀当前会话「${scopedChatContext.sessionTitle}」",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                if (scopedChatContext.turns.isNotEmpty()) {
                                    "已找到本会话中 ${scopedChatContext.turns.size} 条已确认问答，可用于新建小程序或更新已安装应用；进入表单后可预览、编辑或去除，点击开始生成才请求 AI。"
                                } else {
                                    "当前会话暂无已确认问答，仍可直接填写需求创建或更新小程序。"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                "仅限当前账号、角色「${author.name}」和当前会话，不会带入其他会话、系统说明或未确认流式内容。",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { state.start(GenerationAction.NEW, author?.id, chatContext = scopedChatContext) },
                            enabled = state.hasToken && !state.busy && !state.denial &&
                                state.generation.pending == null && state.modelConfigured != false,
                        ) {
                            Text(if (scopedChatContext != null && scopedChatContext.turns.isNotEmpty()) "从当前会话创建小程序" else "创建小程序")
                        }
                        OutlinedButton(onClick = { scope.launch { state.refreshCenter() } },
                            enabled = state.hasToken && !state.busy) { Text("刷新应用中心") }
                    }
                    if (!state.hasToken) Text("请先登录家庭账号。")
                    if (state.modelConfigured == false) Text("后台未配置生成模型。已安装应用仍可使用。")
                    GeneratedNotices(state, scope)
                }
                if (onTodo != null) item {
                    GeneratedCard {
                        Text("个人待办", style = MaterialTheme.typography.titleMedium)
                        Text("内置工具 · 保留 v1、v2、v3 与已保存的待办")
                        OutlinedButton(onClick = onTodo) { Text("打开个人待办") }
                    }
                }
                item { Text("已安装应用", style = MaterialTheme.typography.titleMedium) }
                val entries = (state.apps + state.cached).distinctBy { it.id }
                items(entries, key = { "app/${it.id}" }) { app ->
                    GeneratedCard {
                        Text(app.name, style = MaterialTheme.typography.titleMedium)
                        val live = app.id in state.apps.map { it.id }
                        Text(if (live) "后台资源 v${app.currentVersion} · 激活修订 ${app.revision}" else "仅有已验证的离线缓存")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { scope.launch { state.open(app, offline = !live) } }, enabled = !state.busy) {
                                Text(if (live) "打开应用" else "离线打开")
                            }
                            if (live) OutlinedButton(onClick = { state.manage(app) }, enabled = !state.busy) { Text("版本管理") }
                        }
                        if (author != null && live) AuthorActions(state, app, author.id, scopedChatContext)
                    }
                }
                if (entries.isEmpty()) item { Text("还没有已安装的生成应用。") }
                item { Text(if (author == null) "生成与建议任务" else "此角色的生成与建议任务", style = MaterialTheme.typography.titleMedium) }
                val jobs = state.visibleJobs(author?.id)
                items(jobs, key = { "job/${it.id}" }) { entry ->
                    GeneratedCard {
                        Text(entry.name ?: entries.firstOrNull { it.id == entry.appId }?.name ?: "数据建议")
                        Text("${statusLabel(entry.status)} · ${bots.firstOrNull { it.id == entry.botId }?.name ?: entry.botId}")
                        TextButton(onClick = { scope.launch { state.seeJob(entry.id) } }, enabled = !state.busy) {
                            Text("查看任务")
                        }
                    }
                }
                if (jobs.isEmpty()) item {
                    Text(
                        if (state.hasMoreJobs) {
                            if (author == null) "当前页暂无生成任务，可加载更早记录。"
                            else "当前页暂无此角色的生成任务，可加载更早记录。"
                        } else {
                            "暂无生成任务。"
                        },
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (state.hasMoreJobs) {
                    item(key = "__load_older_generated_jobs__") {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            state.loadOlderJobsError?.let { err ->
                                Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                            }
                            OutlinedButton(
                                onClick = { scope.launch { state.loadOlderJobs() } },
                                enabled = state.canLoadOlderJobs,
                            ) {
                                Text(if (state.loadingOlderJobs) "正在加载更早…" else "加载更早")
                            }
                        }
                    }
                }
            }
        } else {
            val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                GeneratedNotices(state, scope)
                when (route) {
                    is GeneratedRoute.Form -> GenerationEditor(state, route.form, bots, author)
                    is GeneratedRoute.Job -> JobDetail(state, route.id, bots, scope)
                    is GeneratedRoute.Versions -> {
                        val app = route.app
                        Text(app.name, style = MaterialTheme.typography.headlineSmall)
                        Text("后台当前资源 v${app.currentVersion} · 激活修订 ${app.revision}")
                        Text("回退仅切换页面资源，绝不回退数据。当前未确认的数据写入必须先处理。")
                        AuthorActions(state, app, author?.id, scopedChatContext)
                        Button(onClick = { scope.launch { state.open(app) } }, enabled = !state.busy) { Text("打开应用") }
                        if (state.cached.any { it.id == app.id }) {
                            OutlinedButton(onClick = { scope.launch { state.open(app, offline = true) } }, enabled = !state.busy) {
                                Text("打开已验证的缓存")
                            }
                        }
                        for (version in app.versions.reversed()) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text("资源 v$version", Modifier.weight(1f))
                                if (version == app.currentVersion) Text("当前版本")
                                else OutlinedButton(
                                    onClick = { requestedVersion = version },
                                    enabled = !state.busy && state.publication.pending == null
                                ) { Text(if (version < app.currentVersion) "回退到 v$version" else "切换到 v$version") }
                            }
                        }
                    }
                    else -> Unit
                }
            }
            if (route is GeneratedRoute.Form && state.generation.pending == null) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    Modifier.fillMaxWidth().padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val reqCp = codePointLength(route.form.request)
                    Text(
                        if (reqCp > GENERATED_REQUEST_MAX_CODE_POINTS) "需求超出 ${reqCp - GENERATED_REQUEST_MAX_CODE_POINTS} 字符"
                        else "点击右侧按钮才请求 AI",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (reqCp > GENERATED_REQUEST_MAX_CODE_POINTS) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = {
                        keyboard?.hide()
                        scope.launch { state.submit(route.form) }
                    }, enabled = state.canGenerate(route.form), modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (route.form.action == GenerationAction.SUGGEST) "请求 AI 建议" else "开始生成")
                    }
                }
            }
        }
    }
    requestedVersion?.let { version ->
        if (route is GeneratedRoute.Versions) {
            AlertDialog(onDismissRequest = { requestedVersion = null },
                title = { Text("切换资源到 v$version？") },
                text = { Text("应用：${route.app.name}。先验证完整资源，再切换；数据修订不变。") },
                confirmButton = { TextButton(onClick = {
                    requestedVersion = null
                    scope.launch { state.switchVersion(route.app, version) }
                }) { Text("确认切换") } },
                dismissButton = { TextButton(onClick = { requestedVersion = null }) { Text("取消") } })
        }
    }
}

@Composable
internal fun GeneratedCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
    }
}

@Composable
internal fun GeneratedNotices(state: GeneratedUiState, scope: CoroutineScope) {
    state.notice?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    if (state.busy) Text("正在联系后台…")
    state.generation.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (state.generation.pending != null) {
        GeneratedCard {
            Text(
                "存在未确认的生成或建议提交",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.error,
            )
            Text(
                "上次提交尚未收到后台确认，原请求编号与正文已保留。点击下方按钮将复用原编号重试，不会另建第二个任务。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(onClick = { scope.launch { state.retryGeneration() } }, enabled = !state.busy) {
                Text("重试原生成请求")
            }
        }
    }
    state.publication.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (state.publication.pending != null) {
        Text("资源变更尚未确认，不会自动重试。")
        OutlinedButton(onClick = { scope.launch { state.retryPublication() } }, enabled = !state.busy) { Text("重试原版本操作") }
    }
}

@Composable
private fun AuthorActions(
    state: GeneratedUiState,
    app: GeneratedApp,
    author: String?,
    chatContext: ChatDistillationContext? = null,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(enabled = !state.busy && state.generation.pending == null && state.modelConfigured != false,
            onClick = { state.start(GenerationAction.UPDATE, author, app, chatContext = chatContext) }) {
            Text(if (chatContext != null && chatContext.turns.isNotEmpty()) "用当前会话生成新版本" else "生成新版本")
        }
        TextButton(enabled = !state.busy && state.generation.pending == null && state.modelConfigured != false,
            onClick = { state.start(GenerationAction.SUGGEST, author, app) }) { Text("请 AI 建议数据修改") }
    }
}

@Composable
private fun GenerationEditor(state: GeneratedUiState, form: GenerationForm, bots: List<Bot>, fixedAuthor: Bot?) {
    var chooseBot by remember { mutableStateOf(false) }
    var chooseTargetApp by remember { mutableStateOf(false) }
    val enabled = !state.busy && state.generation.pending == null && state.pendingFormReplace == null
    val bot = bots.firstOrNull { it.id == form.botId }
    val colors = MaterialTheme.colorScheme

    if (form.chatContext != null && form.action != GenerationAction.SUGGEST && state.apps.isNotEmpty()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(
                selected = form.action == GenerationAction.NEW,
                enabled = enabled,
                onClick = { state.switchFormMode(GenerationAction.NEW) },
                label = { Text("新建小程序") },
            )
            FilterChip(
                selected = form.action == GenerationAction.UPDATE,
                enabled = enabled,
                onClick = {
                    val target = form.target ?: state.apps.firstOrNull()
                    if (target != null) state.switchFormMode(GenerationAction.UPDATE, target)
                },
                label = { Text("更新已选应用") },
            )
        }
    }

    if (form.action == GenerationAction.UPDATE && form.chatContext != null && state.apps.size > 1) {
        Box {
            OutlinedButton(onClick = { chooseTargetApp = true }, enabled = enabled) {
                Text(form.target?.let { "目标应用：${it.name}（v${it.currentVersion}）" } ?: "选择目标应用")
            }
            DropdownMenu(chooseTargetApp, onDismissRequest = { chooseTargetApp = false }) {
                state.apps.forEach { app ->
                    DropdownMenuItem(
                        text = { Text("${app.name}（当前 v${app.currentVersion}）") },
                        onClick = {
                            chooseTargetApp = false
                            state.switchFormMode(GenerationAction.UPDATE, app)
                        },
                    )
                }
            }
        }
    } else {
        form.target?.let { Text("${it.name}（基于资源 v${it.currentVersion}）", style = MaterialTheme.typography.titleLarge) }
    }

    if (fixedAuthor != null) {
        Text("作者角色：${fixedAuthor.name}", style = MaterialTheme.typography.bodyMedium)
    } else Box {
        OutlinedButton(onClick = { chooseBot = true }, enabled = enabled) { Text(bot?.name?.let { "作者角色：$it" } ?: "选择作者角色") }
        DropdownMenu(chooseBot, onDismissRequest = { chooseBot = false }) {
            bots.forEach { role ->
                DropdownMenuItem(text = { Text(role.name) }, onClick = {
                    chooseBot = false
                    state.setForm(form.copy(botId = role.id))
                })
            }
        }
    }

    form.chatContext?.takeIf { it.turns.isNotEmpty() && form.action != GenerationAction.SUGGEST }?.let { ctx ->
        GeneratedCard {
            Text(
                "当前会话已确认问答（已选 ${form.selectedTurnIds.size} / ${ctx.turns.size}）",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                "来源：${ctx.botName} · 会话「${ctx.sessionTitle}」。不会带入其他会话、角色系统说明或未确认流式内容。",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    enabled = enabled && form.selectedTurnIds.size < ctx.turns.size,
                    onClick = { state.selectAllDistillationTurns() },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) { Text("全选") }
                TextButton(
                    enabled = enabled && (form.selectedTurnIds.isNotEmpty() || form.request.isNotEmpty()),
                    onClick = { state.clearDistillationSelection() },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) { Text("清空引用") }
                if (form.requestEdited && form.selectedTurnIds.isNotEmpty()) {
                    TextButton(
                        enabled = enabled,
                        onClick = { state.restoreDistilledRequest() },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) { Text("重置为已选问答") }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ctx.turns.forEachIndexed { idx, turn ->
                    val selected = turn.messageId in form.selectedTurnIds
                    val itemShape = RoundedCornerShape(12.dp)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(itemShape)
                            .background(if (selected) colors.secondaryContainer.copy(alpha = 0.45f) else colors.background)
                            .border(
                                width = if (selected) 1.dp else 0.75.dp,
                                color = if (selected) colors.primary.copy(alpha = 0.45f) else colors.outlineVariant.copy(alpha = 0.7f),
                                shape = itemShape,
                            )
                            .clickable(enabled = enabled) { state.toggleDistillationTurn(turn.messageId) }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Checkbox(
                            checked = selected,
                            onCheckedChange = if (enabled) ({ state.toggleDistillationTurn(turn.messageId) }) else null,
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(
                                "第 ${idx + 1} 轮 · 问：${turn.question}",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = colors.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                turn.answer?.let { "答：$it" } ?: "（仅已确认提问，无已确认回复）",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }

    if (form.action == GenerationAction.NEW) {
        val suggested = form.chatContext?.suggestedAppName
        if (suggested != null && form.name.isBlank()) {
            AssistChip(
                onClick = { state.setForm(form.copy(name = suggested)) },
                enabled = enabled,
                label = { Text("填入会话标题「$suggested」") },
            )
        }
        val nameCodePoints = codePointLength(form.name)
        val nameOver = nameCodePoints > GENERATED_NAME_MAX_CODE_POINTS
        AbuTextField(
            value = form.name,
            onValueChange = { incoming ->
                val bounded = truncateToCodePoints(incoming, GENERATED_NAME_EDITOR_MAX_CODE_POINTS)
                state.setForm(form.copy(name = bounded))
            },
            modifier = Modifier.fillMaxWidth(),
            label = "小程序名称",
            placeholder = "例如：喝水记录、阅读清单",
            singleLine = true,
            enabled = enabled,
            isError = nameOver,
            supportingText = if (nameOver) {
                "已超出 ${nameCodePoints - GENERATED_NAME_MAX_CODE_POINTS} 字符（$nameCodePoints / $GENERATED_NAME_MAX_CODE_POINTS）"
            } else {
                "$nameCodePoints / $GENERATED_NAME_MAX_CODE_POINTS 字符"
            },
        )
    }

    val requestCodePoints = codePointLength(form.request)
    val requestOver = requestCodePoints > GENERATED_REQUEST_MAX_CODE_POINTS
    AbuTextField(
        value = form.request,
        onValueChange = { incoming ->
            val bounded = truncateToCodePoints(incoming, GENERATED_REQUEST_EDITOR_MAX_CODE_POINTS)
            state.setForm(form.copy(request = bounded, requestEdited = true, trimmedFromCodePoints = null))
        },
        modifier = Modifier.fillMaxWidth(),
        label = "需求说明（可预览、编辑或删减）",
        placeholder = "描述你希望这个小程序有哪些功能与界面…",
        singleLine = false,
        minLines = 4,
        maxLines = 12,
        enabled = enabled,
        isError = requestOver,
        supportingText = if (requestOver) {
            "已超出 ${requestCodePoints - GENERATED_REQUEST_MAX_CODE_POINTS} 字符（$requestCodePoints / $GENERATED_REQUEST_MAX_CODE_POINTS）。请取消部分问答、手动编辑或裁剪至 $GENERATED_REQUEST_MAX_CODE_POINTS 字符以内。"
        } else {
            "$requestCodePoints / $GENERATED_REQUEST_MAX_CODE_POINTS 字符"
        },
    )

    if (requestOver) {
        GeneratedCard {
            Text(
                "当前需求超出 $GENERATED_REQUEST_MAX_CODE_POINTS 字符上限，无法直接提交。",
                style = MaterialTheme.typography.bodySmall,
                color = colors.error,
                fontWeight = FontWeight.Medium,
            )
            Text(
                "可取消勾选上方部分问答、手动精简内容，或点击下方按钮按完整字符边界裁剪至 $GENERATED_REQUEST_MAX_CODE_POINTS 字符以内。",
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
            OutlinedButton(onClick = { state.trimFormRequest() }, enabled = enabled) {
                Text("裁剪至 $GENERATED_REQUEST_MAX_CODE_POINTS 字符")
            }
        }
    } else if (form.trimmedFromCodePoints != null) {
        Text(
            "已从 ${form.trimmedFromCodePoints} 字符有界裁剪至当前内容（未截断单个字符），提交前可继续核对或编辑。",
            style = MaterialTheme.typography.labelSmall,
            color = colors.primary,
        )
    }

    Text(
        if (form.action == GenerationAction.SUGGEST)
            "只生成数据建议，不会写入。请核对改动后再确认。"
        else
            "以上内容仅在本地预览与编辑；只有点击「开始生成」才会请求 AI。生成完成后需预览并确认安装，不会自动发布。",
        style = MaterialTheme.typography.bodySmall,
        color = colors.onSurfaceVariant,
    )
}

@Composable
private fun JobDetail(state: GeneratedUiState, id: String, bots: List<Bot>, scope: CoroutineScope) {
    val job = state.job?.takeIf { it.summary.id == id }
    val summary = job?.summary ?: state.jobs.firstOrNull { it.id == id }
    val colors = MaterialTheme.colorScheme
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateAsState()
    val foreground = lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    val isDraft = summary?.kind == "draft"

    val repairScope = rememberCoroutineScope()
    val review = state.repairReview?.takeIf { it.source.summary.id == id }
    var confirmRepair by remember(state, id) { mutableStateOf<GeneratedRepairReview?>(null) }
    var readingRepair by remember(state, id) { mutableStateOf(false) }
    var repairRead by remember(state, id) { mutableStateOf<Job?>(null) }
    LaunchedEffect(lifecycleState) {
        if (lifecycleState != Lifecycle.State.RESUMED) confirmRepair = null
    }

    // Keyed only on identity (state), job id, foreground visibility, and draft kind so manual
    // refreshes or recompositions never cause repeated /progress subscriptions.
    LaunchedEffect(state, id, foreground, isDraft) {
        if (foreground && isDraft) {
            state.observeDraftProgress(id)
        } else {
            state.stopDraftProgress(onlyJobId = id)
        }
    }
    DisposableEffect(state, id) {
        onDispose { state.stopDraftProgress(onlyJobId = id) }
    }

    Text(summary?.name ?: if (summary?.kind == "proposal") "AI 数据建议" else "草稿任务",
        style = MaterialTheme.typography.headlineSmall)
    if (summary != null) {
        Text("状态：${statusLabel(summary.status)}")
        Text("作者：${bots.firstOrNull { it.id == summary.botId }?.name ?: summary.botId}")
    }
    val progress = state.draftProgress?.takeIf { it.jobId == id && isDraft }
    if (progress != null && (summary?.status in listOf("queued", "running") || progress.verifyingTerminal ||
            progress.streamStatus in listOf(DraftProgressStreamStatus.UNSUPPORTED, DraftProgressStreamStatus.DISCONNECTED))) {
        val info = describeDraftProgress(progress)
        GeneratedCard {
            Text(
                "当前阶段：${info.title}",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = colors.primary,
            )
            Text(info.detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurface)
            info.connectionNote?.let { note ->
                Text(note, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            }
        }
    }
    job?.let {
        Text("需求：${it.request}")
        it.publishedVersion?.let { version -> Text("已发布资源 v$version") }
        if (it.summary.status in listOf("failed", "interrupted", "cancelled") || it.error != null) {
            val failure = classifyGeneratedJobFailure(it)
            GeneratedCard {
                Text(
                    failure.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.error,
                )
                Text(failure.detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurface)
                Text(failure.nextStepHint, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            }
        }
    }
    if (job?.summary?.kind == "draft" && job.summary.status == "failed") {
        if (review == null) {
            if (readingRepair) {
                TextButton(onClick = { repairRead?.cancel(); readingRepair = false }) { Text("取消读取原因") }
            } else {
                OutlinedButton(enabled = !state.busy, onClick = {
                    readingRepair = true
                    repairRead = repairScope.launch {
                        try { state.inspectRepair(id) } finally { readingRepair = false }
                    }
                }) { Text("查看失败原因") }
            }
        } else {
            GeneratedCard {
                Text(describeRepairReason(review.reason), style = MaterialTheme.typography.bodyMedium)
                if (review.retryId != null) Text("上次提交尚未确认。重试会使用原编号。")
                Button(
                    enabled = !state.busy && (review.retryId != null || state.modelConfigured != false) &&
                        lifecycleState == Lifecycle.State.RESUMED,
                    onClick = { confirmRepair = review },
                ) {
                    Text(if (review.retryId == null) "修复生成结果（再次请求 AI）" else "重试原修复任务")
                }
                TextButton(enabled = !state.busy, onClick = { state.dismissRepair(review) }) { Text("关闭原因") }
            }
        }
    }
    confirmRepair?.takeIf { it === review }?.let { confirmation ->
        AlertDialog(
            onDismissRequest = { confirmRepair = null },
            title = { Text(if (confirmation.retryId == null) "确认请求 AI 修复？" else "确认重试原修复？") },
            text = {
                Text("沿用原需求、角色和基版本。此次操作可能产生模型费用，修复结果仍需预览确认。")
            },
            confirmButton = {
                TextButton(enabled = !state.busy && lifecycleState == Lifecycle.State.RESUMED, onClick = {
                    confirmRepair = null
                    scope.launch { state.confirmRepair(confirmation) }
                }) { Text(if (confirmation.retryId == null) "确认修复" else "确认重试") }
            },
            dismissButton = { TextButton(onClick = { confirmRepair = null }) { Text("取消") } },
        )
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { scope.launch { state.seeJob(id) } }, enabled = !state.busy) { Text("刷新原任务") }
        if (summary?.status in listOf("queued", "running")) {
            OutlinedButton(onClick = { scope.launch { state.cancel(id) } }, enabled = !state.busy) { Text("取消生成") }
        }
        if (job != null && summary?.status == "ready" && progress?.verifyingTerminal != true) {
            if (summary.kind == "draft" && job.manifest != null) {
                Button(onClick = { scope.launch { state.preview(job) } }, enabled = !state.busy) {
                    Text("预览草稿")
                }
            } else if (summary.kind == "proposal" && job.proposal != null) {
                Button(onClick = { scope.launch { state.reviewProposal(job) } }, enabled = !state.busy) {
                    Text("审阅数据建议")
                }
            }
        }
        if (job != null && summary?.status in listOf("failed", "cancelled", "interrupted")) {
            TextButton(onClick = { state.redo(job) }, enabled = !state.busy && state.generation.pending == null) {
                Text("编辑原需求并新建任务")
            }
        }
    }
    Text(
        "「刷新原任务」仅查询此任务状态，不会再次请求 AI；新建任务需在编辑页确认后才会发送新请求。",
        style = MaterialTheme.typography.labelSmall,
        color = colors.onSurfaceVariant,
    )
}

private val GenerationAction.title get() = when (this) {
    GenerationAction.NEW -> "创建小程序"
    GenerationAction.UPDATE -> "生成新版本"
    GenerationAction.SUGGEST -> "AI 数据建议"
}

private fun statusLabel(value: String) = when (value) {
    "queued" -> "排队中"
    "running" -> "执行中"
    "ready" -> "已就绪"
    "failed" -> "失败"
    "cancelled" -> "已取消"
    "interrupted" -> "已中断"
    else -> "未读取"
}
