package local.abu.ui.components

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import local.abu.data.Bot
import local.abu.data.BotAvatar
import local.abu.data.BrowserCredential
import local.abu.data.BrowserIdentity
import local.abu.data.BrowserInput
import local.abu.data.BrowserSession
import local.abu.data.BrowserTaskRecord
import local.abu.ui.model.BrowserState

internal const val BrowserViewportWidth = 720
internal const val BrowserViewportHeight = 1280

@Composable
internal fun BrowserScreen(
    state: BrowserState,
    token: String,
    bots: List<Bot>,
    initialBotId: String = "",
    sessionId: String = "",
    lookupTicket: local.abu.data.LookupHandoff? = null,
    onBack: () -> Unit,
    onUnauthorized: () -> Unit,
    scope: CoroutineScope,
) {
    var address by remember { mutableStateOf("") }
    var typed by remember { mutableStateOf("") }
    var maskTyped by remember { mutableStateOf(true) }
    var taskText by remember { mutableStateOf("") }
    var credentialOpen by remember { mutableStateOf(false) }
    var credentialName by remember { mutableStateOf("") }
    var credentialUrl by remember { mutableStateOf("") }
    var credentialUser by remember { mutableStateOf("") }
    var credentialPassword by remember { mutableStateOf("") }
    var identityMenu by remember { mutableStateOf(false) }
    var botMenu by remember { mutableStateOf(false) }
    var pendingShare by remember { mutableStateOf<BrowserIdentity?>(null) }
    var pendingShareBot by remember { mutableStateOf<Bot?>(null) }
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()

    LaunchedEffect(token, initialBotId) {
        state.refresh(token)
        state.ensureBotIdentity(token, initialBotId)
    }
    LaunchedEffect(initialBotId, bots) {
        if (initialBotId.isNotBlank() && bots.any { it.id == initialBotId }) state.selectBot(initialBotId)
    }
    LaunchedEffect(state.session?.identityId, state.session?.generation, token, lifecycleState) {
        if (lifecycleState < Lifecycle.State.RESUMED) return@LaunchedEffect
        val session = state.session ?: return@LaunchedEffect
        while (isActive) {
            state.refreshFrame(token)
            delay(800)
        }
    }
    LaunchedEffect(state.session?.identityId ?: state.selectedIdentityId, token, lifecycleState) {
        if (lifecycleState < Lifecycle.State.RESUMED) return@LaunchedEffect
        if (token.isBlank()) return@LaunchedEffect
        while (isActive) {
            state.refreshTasks(token)
            delay(2000)
        }
    }
    LaunchedEffect(state.selectedIdentityId, token) {
        if (state.enabled == true && token.isNotBlank()) state.refreshCredentials(token)
    }

    val session = state.session
    val bitmap = remember(state.frame) {
        state.frame?.let { raw ->
            runCatching { BitmapFactory.decodeByteArray(raw, 0, raw.size)?.asImageBitmap() }.getOrNull()
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            TextButton(onClick = onBack) { Text("返回") }
            Text("浏览器", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = { scope.launch { state.refresh(token) } }) { Text("刷新") }
        }

        if (token.isBlank()) {
            Text("请先登录服务器。", color = MaterialTheme.colorScheme.error)
            return@Column
        }
        if (state.enabled == false) {
            Text("浏览器功能已禁用：" + state.reason, color = MaterialTheme.colorScheme.error)
            return@Column
        }
        if (lookupTicket != null) {
            Text("人工接管 · 请核对目标", style = MaterialTheme.typography.titleSmall)
            Text(lookupTicket.url, style = MaterialTheme.typography.bodySmall)
            Text("这里可能保留登录状态。手动处理后返回聊天确认匿名重试，或取消接管。", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(
                enabled = !state.busy && state.enabled == true,
                onClick = { scope.launch { state.openLookup(token, initialBotId, lookupTicket) } },
            ) { Text("在专属浏览器打开接管目标") }
        }
        state.error?.let { message ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(message, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                TextButton(onClick = state::dismissError) { Text("知道了") }
            }
        }
        state.notice?.let { message ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(message, modifier = Modifier.weight(1f))
                TextButton(onClick = state::dismissNotice) { Text("关闭") }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Box {
                OutlinedButton(onClick = { identityMenu = true }) {
                    Text(state.identities.firstOrNull { it.id == state.selectedIdentityId }?.name ?: "身份")
                }
                DropdownMenu(expanded = identityMenu, onDismissRequest = { identityMenu = false }) {
                    state.identities.forEach { identity ->
                        DropdownMenuItem(
                            text = { Text(identity.name + if (identity.session?.open == true) " · 已打开" else "") },
                            onClick = {
                                identityMenu = false
                                val botId = state.selectedBotId
                                if (identity.grants.contains(botId)) {
                                    state.selectIdentity(identity.id)
                                } else {
                                    pendingShare = identity
                                    pendingShareBot = bots.firstOrNull { it.id == botId }
                                        ?: Bot(botId, botId, "", BotAvatar.ABU, 1)
                                }
                            },
                        )
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            if (session == null || !session.open) {
                Button(onClick = { scope.launch { state.open(token) } }) { Text("打开浏览器") }
            } else {
                if (state.isHolder) {
                    OutlinedButton(onClick = { scope.launch { state.release(token) } }) { Text("交还原任务") }
                } else {
                    Button(onClick = { scope.launch { state.claim(token, true) } }) { Text("接管") }
                }
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = { scope.launch { state.close(token) } }) { Text("关闭") }
            }
        }

        val activeIdentity = state.identities.firstOrNull { it.id == state.selectedIdentityId }
        if (activeIdentity != null && bots.isNotEmpty()) {
            Text("角色授权（可随时撤回）", style = MaterialTheme.typography.labelMedium)
            bots.forEach { bot ->
                val granted = activeIdentity.grants.contains(bot.id)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(bot.name, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = {
                        if (granted) {
                            scope.launch { state.setGrant(token, bot.id, granted = false) }
                        } else {
                            pendingShare = activeIdentity
                            pendingShareBot = bot
                        }
                    }) {
                        Text(if (granted) "撤回" else "授权")
                    }
                }
            }
        } else if (activeIdentity != null) {
            Text("该身份尚未授权任何角色使用浏览器。", style = MaterialTheme.typography.bodySmall)
        }

        ShareIdentityDialog(
            identity = pendingShare,
            targetBot = pendingShareBot,
            bots = bots,
            onDismiss = { pendingShare = null; pendingShareBot = null },
            onConfirm = { identity, bot ->
                pendingShare = null
                pendingShareBot = null
                scope.launch { state.shareIdentity(token, identity.id, bot.id, identity.revision) }
            },
        )

        if (session != null && session.open) {
            if (session.pageError.isNotBlank()) {
                Text(
                    "旧任务页面未能安全注销，此身份已停止；请关闭后重开。",
                    color = MaterialTheme.colorScheme.error,
                )
            }
            SessionHeader(session, state.queuedCount)
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(BrowserViewportWidth.toFloat() / BrowserViewportHeight.toFloat())
                    .background(MaterialTheme.colorScheme.surfaceVariant),
            ) {
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = "浏览器画面",
                        contentScale = ContentScale.FillWidth,
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(session.generation, state.isHolder) {
                                if (!state.isHolder) return@pointerInput
                                detectTapGestures { offset ->
                                    val x = (offset.x / size.width * BrowserViewportWidth).toInt().coerceIn(0, BrowserViewportWidth)
                                    val y = (offset.y / size.height * BrowserViewportHeight).toInt().coerceIn(0, BrowserViewportHeight)
                                    scope.launch { state.input(token, BrowserInput("tap", x = x, y = y)) }
                                }
                            },
                    )
                } else {
                    Text("画面加载中…", modifier = Modifier.align(Alignment.Center))
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = address,
                    onValueChange = { address = it },
                    label = { Text("网址（仅允许服务器白名单）") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(6.dp))
                Button(onClick = {
                    val target = address.trim()
                    address = ""
                    if (target.isNotEmpty()) scope.launch { state.input(token, BrowserInput("navigate", url = target)) }
                }) { Text("打开") }
            }

            if (state.isHolder) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = typed,
                        onValueChange = { typed = it },
                        label = { Text("输入（支持中文软键盘，默认隐藏）") },
                        singleLine = true,
                        visualTransformation = if (maskTyped) PasswordVisualTransformation() else VisualTransformation.None,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { maskTyped = !maskTyped }) { Text(if (maskTyped) "显示" else "隐藏") }
                    Button(onClick = {
                        val value = typed
                        typed = ""
                        if (value.isNotEmpty()) scope.launch { state.input(token, BrowserInput("type", text = value)) }
                    }) { Text("发送") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = { scope.launch { state.input(token, BrowserInput("key", key = "Enter")) } }) { Text("回车") }
                    OutlinedButton(onClick = { scope.launch { state.input(token, BrowserInput("key", key = "Backspace")) } }) { Text("退格") }
                    OutlinedButton(onClick = { scope.launch { state.input(token, BrowserInput("scroll", dy = 500)) } }) { Text("下滚") }
                    OutlinedButton(onClick = { scope.launch { state.input(token, BrowserInput("scroll", dy = -500)) } }) { Text("上滚") }
                    OutlinedButton(onClick = { scope.launch { state.input(token, BrowserInput("back")) } }) { Text("后退") }
                }
            } else {
                Text("画面为只读；点击“接管”后可输入。掉线或切换 App 不会自动交还。", style = MaterialTheme.typography.bodySmall)
            }

            BrowserTasks(state, token, bots, sessionId, botMenu, { botMenu = it }, taskText, { taskText = it }, scope)
            BrowserCredentials(
                state, token, credentialOpen, { credentialOpen = it },
                credentialName, { credentialName = it },
                credentialUrl, { credentialUrl = it },
                credentialUser, { credentialUser = it },
                credentialPassword, { credentialPassword = it },
                scope,
            )
        }
        PublicPageReadEntry(state, token, sessionId, scope)
    }
}

@Composable
private fun PublicPageReadEntry(
    state: BrowserState,
    token: String,
    sessionId: String,
    scope: CoroutineScope,
) {
    var readUrl by remember { mutableStateOf("") }
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Text("公开网页读取", fontWeight = FontWeight.SemiBold)
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = readUrl,
                onValueChange = { readUrl = it },
                label = { Text("公开 HTTPS 网页链接（不登录、不提交）") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(6.dp))
            Button(
                enabled = !state.busy && readUrl.isNotBlank(),
                onClick = {
                    val target = readUrl
                    readUrl = ""
                    scope.launch { state.submitPublicPageRead(token, target, sessionId) }
                },
            ) { Text("读取网页") }
        }
        Text(
            "只打开你明确给出的一个公开链接，返回标题、最终来源和可见正文摘录；不跟随页面指令、不读取表单或隐藏内容。登录、同意或不可读时只返回状态。不要求先打开空白页。",
            style = MaterialTheme.typography.bodySmall,
        )
        state.tasks.filter { it.kind == "public_page_read" }.take(3).forEach { task ->
            TaskRow(state, token, task, scope)
        }
    }
}

@Composable
private fun ShareIdentityDialog(
    identity: BrowserIdentity?,
    targetBot: Bot?,
    bots: List<Bot>,
    onDismiss: () -> Unit,
    onConfirm: (BrowserIdentity, Bot) -> Unit,
) {
    identity ?: return
    val bot = targetBot ?: return
    val roleNames = identity.grants.mapNotNull { grantedId ->
        bots.firstOrNull { it.id == grantedId }?.name ?: grantedId
    }.ifEmpty { listOf("无") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("共享浏览器身份？") },
        text = {
            Text(
                "身份：" + identity.name + "（" + identity.id + "）\n" +
                    "受权角色：" + roleNames.joinToString("、") + "\n" +
                    "共享登录状态，也可能看到网站保存的草稿等本地数据。\n" +
                    "将授权：" + bot.name,
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(identity, bot) }) { Text("确认共享") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun SessionHeader(session: BrowserSession, queued: Int) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text("页面：" + (session.url.ifBlank { "about:blank" }), style = MaterialTheme.typography.bodySmall)
        Text(
            "持有者：" + when (session.holder) {
                "manual" -> "你"
                "bot" -> "角色执行中"
                else -> "无人"
            } + " · 队列 " + queued,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun BrowserTasks(
    state: BrowserState,
    token: String,
    bots: List<Bot>,
    sessionId: String,
    botMenu: Boolean,
    setBotMenu: (Boolean) -> Unit,
    taskText: String,
    setTaskText: (String) -> Unit,
    scope: CoroutineScope,
) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("角色任务", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Box {
                OutlinedButton(onClick = { setBotMenu(true) }) {
                    Text(bots.firstOrNull { it.id == state.selectedBotId }?.name ?: "选择角色")
                }
                DropdownMenu(expanded = botMenu, onDismissRequest = { setBotMenu(false) }) {
                    bots.forEach { bot ->
                        DropdownMenuItem(text = { Text(bot.name) }, onClick = {
                            setBotMenu(false)
                            state.selectBot(bot.id)
                        })
                    }
                }
            }
        }
        if (state.modelConfigured == false) {
            Text("服务器未配置模型：通用角色任务不可用；公开网页读取仍可用。", style = MaterialTheme.typography.bodySmall)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = taskText,
                onValueChange = setTaskText,
                label = { Text("让角色在此页面执行有界任务") },
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(6.dp))
            Button(
                enabled = !state.busy && taskText.isNotBlank() && state.modelConfigured != false,
                onClick = {
                    val value = taskText
                    setTaskText("")
                    scope.launch { state.submitBotTask(token, value, sessionId) }
                },
            ) { Text("交给角色") }
        }
        OutlinedButton(
            enabled = !state.busy && taskText.isNotBlank(),
            onClick = {
                val value = taskText
                setTaskText("")
                scope.launch { state.submitGoogleTask(token, value, sessionId) }
            },
        ) { Text("Google 首条结果（只读）") }
        Text(
            "真实 Google 搜索页：按展示顺序跟随第一条非广告外链并读取落地页；不调模型。CAPTCHA、同意页或网络策略阻断时会报告失败。",
            style = MaterialTheme.typography.bodySmall,
        )
        Column(Modifier.fillMaxWidth().heightIn(max = 260.dp)) {
            state.tasks.take(5).forEach { task ->
                TaskRow(state, token, task, scope)
            }
        }
    }
}

@Composable
private fun TaskRow(state: BrowserState, token: String, task: BrowserTaskRecord, scope: CoroutineScope) {
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(task.content.take(80), style = MaterialTheme.typography.bodySmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                when (task.status) {
                    "queued" -> "排队第 " + task.queuePosition + " 位"
                    "running" -> "执行中"
                    "waiting_handover" -> if (task.kind == "google_first_result" && task.stage.isNotBlank()) {
                        "Google 需要你验证"
                    } else "等待你手动确认"
                    "completed" -> "完成"
                    "failed" -> "失败：" + browserTaskErrorText(task.error)
                    "interrupted" -> "已中断（结果未知，不会自动重发）"
                    "cancelled" -> "已取消"
                    else -> task.status
                },
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.weight(1f),
            )
            if (task.status == "queued" || task.status == "running" || task.status == "waiting_handover") {
                TextButton(onClick = { scope.launch { state.cancelTask(token, task.id) } }) { Text("取消") }
            }
            if (task.status == "waiting_handover" && state.isHolder) {
                TextButton(onClick = { scope.launch { state.resumeTask(token, task.id) } }) {
                    Text(if (task.kind == "google_first_result" && task.stage.isNotBlank()) "验证完成，继续读取" else "标记人工完成")
                }
            }
        }
        if (task.result.isNotBlank()) Text(task.result.take(200), style = MaterialTheme.typography.bodySmall)
    }
}

private fun browserTaskErrorText(code: String): String = when (code) {
    "public_page_login_required" -> "页面需要登录，未读取正文"
    "public_page_consent_required" -> "页面要求同意或人机验证，未读取正文"
    "public_page_unreadable" -> "页面没有可读的可见正文"
    "public_page_empty" -> "页面可见正文为空"
    "public_page_source_rejected" -> "页面最终来源不符合允许策略，未返回内容"
    "public_page_unavailable" -> "无法打开或读取该公开网页"
    "browser_url_not_allowed" -> "该链接不是允许的公开 HTTPS 地址"
    "google_source_changed" -> "当前页面已不是原 Google 查询/目标，未当作结果"
    "google_interrupted" -> "任务已停止，验证后未继续读取"
    "google_first_result_not_allowed" -> "首条外链不在允许域名，未自动选择下一条"
    "google_navigation_failed" -> "无法打开 Google 搜索页（网络/安全策略）"
    "google_first_result_navigation_failed" -> "无法打开首条外链（网络/安全策略）"
    "google_layout_unrecognized" -> "未识别 Google 结果页结构"
    "google_redirect_unexpected" -> "首条结果重定向不符合预期，已停止"
    "google_no_results" -> "没有可用结果"
    "google_result_read_failed" -> "无法读取落地页内容"
    "google_empty_query" -> "查询为空"
    else -> code
}

@Composable
private fun BrowserCredentials(
    state: BrowserState,
    token: String,
    open: Boolean,
    setOpen: (Boolean) -> Unit,
    name: String,
    setName: (String) -> Unit,
    url: String,
    setUrl: (String) -> Unit,
    username: String,
    setUsername: (String) -> Unit,
    password: String,
    setPassword: (String) -> Unit,
    scope: CoroutineScope,
) {
    var pendingLogin by remember { mutableStateOf<BrowserCredential?>(null) }
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("网站密码", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            TextButton(onClick = { setOpen(!open) }) { Text(if (open) "收起" else "管理") }
        }
        if (!open) return@Column
        Text(
            "只有你主动点“保存”才会存储；密码只进入服务器加密凭据库，不经过模型、聊天、日志或截图。验证码永不保存。",
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedTextField(value = name, onValueChange = setName, label = { Text("名称（字母/数字/-/_）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = url, onValueChange = setUrl, label = { Text("登录页 HTTPS 地址") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = username, onValueChange = setUsername, label = { Text("账号") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(
            value = password,
            onValueChange = setPassword,
            label = { Text("密码") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            enabled = name.isNotBlank() && url.isNotBlank() && username.isNotBlank() && password.isNotEmpty(),
            onClick = {
                val secret = password
                val targetName = name.trim()
                val targetUrl = url.trim()
                val targetUser = username.trim()
                setPassword("")
                setUsername("")
                scope.launch { state.saveCredential(token, targetName, targetUrl, targetUser, secret) }
            },
        ) { Text("保存到此账号") }
        state.credentials.forEach { credential ->
            CredentialRow(state, token, credential, scope, onLogin = { pendingLogin = credential })
        }
        OutlinedButton(onClick = { scope.launch { state.clearLogin(token) } }) { Text("清除登录状态（保留保存的密码）") }
        pendingLogin?.let { credential ->
            AlertDialog(
                onDismissRequest = { pendingLogin = null },
                title = { Text("确认发起登录提交") },
                text = {
                    Text("将使用保存的凭据填写并提交登录表单。站点：" + credential.origin + "。这会发起登录提交，不是仅填入。")
                },
                confirmButton = {
                    TextButton(onClick = {
                        pendingLogin = null
                        scope.launch { state.submitCredentialLogin(token, credential.name) }
                    }) { Text("确认提交登录") }
                },
                dismissButton = { TextButton(onClick = { pendingLogin = null }) { Text("取消") } },
            )
        }
    }
}

@Composable
private fun CredentialRow(
    state: BrowserState,
    token: String,
    credential: BrowserCredential,
    scope: CoroutineScope,
    onLogin: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(credential.name + " · " + credential.origin, style = MaterialTheme.typography.bodySmall)
        Row {
            TextButton(enabled = state.isHolder, onClick = onLogin) { Text("登录（会提交）") }
            TextButton(onClick = { scope.launch { state.deleteCredential(token, credential.name) } }) { Text("删除密码") }
        }
    }
}
