package local.abu.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import local.abu.data.GmailMessage
import local.abu.data.GmailSummary
import local.abu.ui.model.GmailState
import local.abu.ui.model.formatSessionTimestamp

@Composable
internal fun GmailBoardContent(
    gmail: GmailState,
    onRefreshStatus: () -> Unit,
    onStartConnect: () -> Unit,
    onConfirmConnect: () -> Unit,
    onCancelConnect: () -> Unit,
    onLoadInbox: () -> Unit,
    onLoadMoreInbox: () -> Unit,
    onOpenMessage: (String) -> Unit,
    onDisconnect: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(0.95f).fillMaxHeight(0.88f),
) {
    val colors = MaterialTheme.colorScheme
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var confirmDisconnect by remember { mutableStateOf(false) }

    DisposableEffect(gmail) {
        onDispose { gmail.onBoardClosed() }
    }

    DisposableEffect(lifecycle, gmail) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                confirmDisconnect = false
                gmail.onAppPaused()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(gmail.familyAccountEnabled, gmail.status) {
        if (gmail.familyAccountEnabled && gmail.status == null && !gmail.busy) {
            onRefreshStatus()
        }
    }

    LaunchedEffect(gmail.status?.state, gmail.inboxLoaded) {
        if (gmail.status?.state == "connected" && !gmail.inboxLoaded && !gmail.loadingInbox) {
            onLoadInbox()
        }
    }

    if (confirmDisconnect) {
        AlertDialog(
            onDismissRequest = { if (!gmail.busy) confirmDisconnect = false },
            containerColor = colors.surface,
            shape = RoundedCornerShape(22.dp),
            title = { Text("确认断开 Gmail 连接？", fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    text = "断开后将立即清除本机展示的收件箱与邮件内容，并由服务端移除已保存的只读凭证与尝试撤销远端授权（结果将如实反馈）。",
                    color = colors.onSurfaceVariant,
                )
            },
            dismissButton = {
                TextButton(enabled = !gmail.busy, onClick = { confirmDisconnect = false }) { Text("取消") }
            },
            confirmButton = {
                TextButton(
                    enabled = !gmail.busy,
                    onClick = {
                        confirmDisconnect = false
                        onDisconnect()
                    },
                ) { Text("确认断开", color = colors.error) }
            },
        )
    }

        Surface(
            modifier = modifier,
            shape = RoundedCornerShape(24.dp),
            color = colors.surface,
            border = BorderStroke(0.75.dp, colors.outlineVariant),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .imePadding()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Gmail 只读邮箱",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.onSurface,
                        )
                        Text(
                            text = "仅限当前家庭账号 · 纯文本只读展示",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    TextButton(
                        enabled = !gmail.busy,
                        onClick = {
                            gmail.onBoardClosed()
                            onDismiss()
                        },
                    ) { Text("关闭") }
                }

                HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)

                gmail.notice?.let { msg ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = colors.surfaceVariant.copy(alpha = 0.6f),
                    ) {
                        Text(
                            text = msg,
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurface,
                        )
                    }
                }

                gmail.error?.let { err ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = colors.errorContainer.copy(alpha = 0.45f),
                    ) {
                        Text(
                            text = err,
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.error,
                        )
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    val status = gmail.status
                    val activeMessage = gmail.selectedMessage
                    when {
                        status == null -> {
                            Column(
                                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(
                                    text = if (gmail.busy) "正在查询 Gmail 连接状态…" else "尚未获取 Gmail 连接状态。",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.onSurfaceVariant,
                                )
                                FilledTonalButton(
                                    enabled = !gmail.busy,
                                    onClick = onRefreshStatus,
                                    shape = RoundedCornerShape(12.dp),
                                ) { Text("刷新状态") }
                            }
                        }

                        status.state == "unconfigured" -> {
                            Column(
                                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(
                                    text = "服务端未配置 Gmail 只读连接",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.onSurface,
                                )
                                Text(
                                    text = "当前家庭服务尚未启用 Gmail OAuth 配置，不影响聊天、任务与小程序功能。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                                FilledTonalButton(
                                    enabled = !gmail.busy,
                                    onClick = onRefreshStatus,
                                    shape = RoundedCornerShape(12.dp),
                                ) { Text("重新检查") }
                            }
                        }

                        status.state == "disconnected" || status.state == "reconnect_required" -> {
                            Column(
                                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                if (status.state == "reconnect_required") {
                                    Surface(
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(14.dp),
                                        color = colors.errorContainer.copy(alpha = 0.35f),
                                    ) {
                                        Text(
                                            text = "邮箱 ${status.email.orEmpty()} 的授权已失效或被撤销，请重新在系统浏览器完成只读授权。",
                                            modifier = Modifier.padding(12.dp),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.error,
                                        )
                                    }
                                }

                                Text(
                                    text = "连接本人的 Gmail 邮箱",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.onSurface,
                                )
                                Text(
                                    text = "仅申请 gmail.readonly 只读权限，不会发送、修改或删除邮件，也不会自动把邮件发给 AI 模型。授权通过系统浏览器完成；切勿将授权链接或确认码转发给他人。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                                OutlinedTextField(
                                    value = gmail.emailInput,
                                    onValueChange = gmail::updateEmailInput,
                                    enabled = !gmail.busy,
                                    singleLine = true,
                                    label = { Text("要连接的 Gmail 邮箱") },
                                    placeholder = { Text("name@example.com") },
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Email,
                                        imeAction = ImeAction.Done,
                                    ),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Button(
                                    enabled = gmail.canStartConnect,
                                    onClick = onStartConnect,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth().height(44.dp),
                                ) {
                                    Text(if (gmail.busy) "正在准备授权…" else "在系统浏览器中连接 Gmail（只读）")
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    FilledTonalButton(
                                        enabled = !gmail.busy,
                                        onClick = onRefreshStatus,
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.weight(1f),
                                    ) { Text("刷新状态") }
                                    if (status.state == "reconnect_required") {
                                        OutlinedButton(
                                            enabled = !gmail.busy,
                                            onClick = { confirmDisconnect = true },
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier.weight(1f),
                                        ) { Text("断开连接", color = colors.error) }
                                    }
                                }
                            }
                        }

                        status.state == "authorizing" -> {
                            Column(
                                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(
                                    text = "等待系统浏览器完成 Google 授权",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.onSurface,
                                )
                                Text(
                                    text = "预期邮箱：${status.email.orEmpty()}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.onSurface,
                                )
                                Text(
                                    text = "请在系统浏览器中完成 Google 只读授权；完成后浏览器回调页会显示一次性 8 位数字确认码。回到本页后点击「刷新状态」并手动输入确认码。请勿将链接或确认码转发给他人。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                                Button(
                                    enabled = !gmail.busy,
                                    onClick = onRefreshStatus,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth().height(44.dp),
                                ) { Text(if (gmail.busy) "正在刷新…" else "刷新状态") }
                                OutlinedButton(
                                    enabled = !gmail.busy,
                                    onClick = onCancelConnect,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth().height(44.dp),
                                ) { Text("取消本次连接", color = colors.error) }
                            }
                        }

                        status.state == "awaiting_confirmation" -> {
                            Column(
                                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(
                                    text = "核对邮箱并输入 8 位确认码",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.onSurface,
                                )
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(14.dp),
                                    color = colors.surfaceVariant.copy(alpha = 0.6f),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            text = "待绑定邮箱：${status.email.orEmpty()}",
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.onSurface,
                                        )
                                        Text(
                                            text = "请核对上方邮箱确为您本人要连接的邮箱，再手动输入 Abu 浏览器回调页显示的 8 位数字确认码（不是 Google 验证码）。切勿将授权链接或确认码转发给他人。",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onSurfaceVariant,
                                        )
                                    }
                                }
                                OutlinedTextField(
                                    value = gmail.browserCodeInput,
                                    onValueChange = gmail::updateBrowserCode,
                                    enabled = !gmail.busy,
                                    singleLine = true,
                                    label = { Text("8 位数字确认码（保留前导零）") },
                                    placeholder = { Text("例如 00123456") },
                                    supportingText = {
                                        Text("已输入 ${gmail.browserCodeInput.length}/8 位（仅限 ASCII 数字 0-9，离开页面会自动清空）")
                                    },
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Number,
                                        imeAction = ImeAction.Done,
                                    ),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Button(
                                    enabled = gmail.canSubmitConfirm,
                                    onClick = onConfirmConnect,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth().height(44.dp),
                                ) {
                                    Text(if (gmail.busy) "正在确认绑定…" else "确认绑定此邮箱")
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    FilledTonalButton(
                                        enabled = !gmail.busy,
                                        onClick = onRefreshStatus,
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.weight(1f),
                                    ) { Text("刷新状态") }
                                    OutlinedButton(
                                        enabled = !gmail.busy,
                                        onClick = onCancelConnect,
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.weight(1f),
                                    ) { Text("取消本次连接", color = colors.error) }
                                }
                            }
                        }

                        status.state == "connected" && activeMessage != null -> {
                            GmailPlainTextMessageView(
                                message = activeMessage,
                                onBack = gmail::closeMessage,
                            )
                        }

                        status.state == "connected" -> {
                            Column(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(14.dp),
                                    color = colors.surfaceVariant.copy(alpha = 0.55f),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(
                                                text = status.email.orEmpty(),
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                color = colors.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = "已连接 · 仅只读权限 · 不发送给 AI",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.onSurfaceVariant,
                                            )
                                        }
                                        TextButton(
                                            enabled = !gmail.busy && !gmail.loadingInbox,
                                            onClick = onLoadInbox,
                                        ) { Text(if (gmail.loadingInbox) "刷新中…" else "刷新") }
                                        TextButton(
                                            enabled = !gmail.busy,
                                            onClick = { confirmDisconnect = true },
                                        ) { Text("断开", color = colors.error) }
                                    }
                                }

                                if (gmail.loadingMessage) {
                                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                }

                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxWidth()
                                        .verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    if (gmail.loadingInbox && gmail.messages.isEmpty()) {
                                        Text(
                                            text = "正在加载收件箱…",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onSurfaceVariant,
                                        )
                                    } else if (gmail.messages.isEmpty()) {
                                        Text(
                                            text = "收件箱暂无可显示的邮件。",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onSurfaceVariant,
                                        )
                                    } else {
                                        for (item in gmail.messages) {
                                            GmailSummaryCard(
                                                summary = item,
                                                enabled = !gmail.loadingMessage && !gmail.busy,
                                                onClick = { onOpenMessage(item.id) },
                                            )
                                        }
                                        if (gmail.hasMoreMessages) {
                                            FilledTonalButton(
                                                enabled = !gmail.loadingMoreInbox && !gmail.loadingInbox && !gmail.busy,
                                                onClick = onLoadMoreInbox,
                                                shape = RoundedCornerShape(12.dp),
                                                modifier = Modifier.fillMaxWidth(),
                                            ) {
                                                Text(if (gmail.loadingMoreInbox) "正在加载更多…" else "加载更多（每页最多 10 封）")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

}

@Composable
internal fun GmailBoardDialog(
    gmail: GmailState,
    onRefreshStatus: () -> Unit,
    onStartConnect: () -> Unit,
    onConfirmConnect: () -> Unit,
    onCancelConnect: () -> Unit,
    onLoadInbox: () -> Unit,
    onLoadMoreInbox: () -> Unit,
    onOpenMessage: (String) -> Unit,
    onDisconnect: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = {
            if (!gmail.busy) {
                gmail.onBoardClosed()
                onDismiss()
            }
        },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        GmailBoardContent(
            gmail = gmail,
            onRefreshStatus = onRefreshStatus,
            onStartConnect = onStartConnect,
            onConfirmConnect = onConfirmConnect,
            onCancelConnect = onCancelConnect,
            onLoadInbox = onLoadInbox,
            onLoadMoreInbox = onLoadMoreInbox,
            onOpenMessage = onOpenMessage,
            onDisconnect = onDisconnect,
            onDismiss = onDismiss,
        )
    }
}

/** Right-side settings page variant: no modal dialog. */
@Composable
internal fun GmailBoardPage(
    gmail: GmailState,
    onRefreshStatus: () -> Unit,
    onStartConnect: () -> Unit,
    onConfirmConnect: () -> Unit,
    onCancelConnect: () -> Unit,
    onLoadInbox: () -> Unit,
    onLoadMoreInbox: () -> Unit,
    onOpenMessage: (String) -> Unit,
    onDisconnect: () -> Unit,
    onDismiss: () -> Unit,
) {
    GmailBoardContent(
        gmail = gmail,
        onRefreshStatus = onRefreshStatus,
        onStartConnect = onStartConnect,
        onConfirmConnect = onConfirmConnect,
        onCancelConnect = onCancelConnect,
        onLoadInbox = onLoadInbox,
        onLoadMoreInbox = onLoadMoreInbox,
        onOpenMessage = onOpenMessage,
        onDisconnect = onDisconnect,
        onDismiss = onDismiss,
        modifier = Modifier.fillMaxSize(),
    )
}

@Composable
private fun GmailSummaryCard(
    summary: GmailSummary,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        color = colors.surface,
        border = BorderStroke(0.75.dp, colors.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = summary.subject.ifBlank { "（无主题）" },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = formatSessionTimestamp(summary.receivedAt),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
            }
            Text(
                text = summary.from,
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (summary.snippet.isNotBlank()) {
                Text(
                    text = summary.snippet,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Strictly plain-text email reader:
 * - Renders subject, sender, timestamp, and body with plain Compose Text only.
 * - No Markdown parser, no auto-linking, no HTML/WebView, no remote images, no AI calls.
 */
@Composable
private fun GmailPlainTextMessageView(
    message: GmailMessage,
    onBack: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            TextButton(onClick = onBack) { Text("← 返回收件箱") }
            Text(
                text = "纯文本只读视图（不解析链接/HTML）",
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = message.summary.subject.ifBlank { "（无主题）" },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
            )
            Text(
                text = "发件人：${message.summary.from}",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
            Text(
                text = "时间：${formatSessionTimestamp(message.summary.receivedAt)}",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
            if (message.truncated) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = colors.surfaceVariant.copy(alpha = 0.7f),
                ) {
                    Text(
                        text = "提示：该邮件正文已按安全上限截断，仅展示服务端返回的纯文本片段。",
                        modifier = Modifier.padding(10.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
            HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)
            Text(
                text = message.text.ifBlank { "（邮件无纯文本正文）" },
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurface,
            )
        }
    }
}
