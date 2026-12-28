package local.abu.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.abu.data.AuthSessionInfo
import local.abu.data.BotAvatar as AvatarPreset
import local.abu.ui.model.AuthController
import local.abu.ui.model.AuthMode
import local.abu.ui.model.GmailState
import local.abu.ui.model.HealthCheckState
import local.abu.ui.model.SavedConnection
import local.abu.ui.model.formatSessionTimestamp
import local.abu.ui.theme.*

@Composable
internal fun SettingsScreen(
    auth: AuthController,
    gmail: GmailState,
    connections: List<SavedConnection> = emptyList(),
    activeConnectionKey: String? = null,
    onOpenConnections: () -> Unit = {},
    modelChoiceLabel: String?,
    onOpenModelSettings: () -> Unit,
    onOpenUpdates: (() -> Unit)? = null,
    onCheckHealth: () -> Unit,
    onLogout: () -> Unit,
    onApplyDevToken: () -> Unit,
    onLoadSessions: () -> Unit,
    onSubmitChangePassword: () -> Unit,
    onRevokeSession: (AuthSessionInfo) -> Unit,
    onSubmitDeleteAccount: () -> Unit,
    onRefreshGmailStatus: () -> Unit,
    onStartGmailConnect: () -> Unit,
    onConfirmGmailConnect: () -> Unit,
    onCancelGmailConnect: () -> Unit,
    onLoadGmailInbox: () -> Unit,
    onLoadMoreGmailInbox: () -> Unit,
    onOpenGmailMessage: (String) -> Unit,
    onDisconnectGmail: () -> Unit,
    theme: ThemePreference,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    var page by remember { mutableStateOf<SettingsPage?>(null) }
    val activeSaved = connections.firstOrNull { it.accountKey == activeConnectionKey }
    val accountLabel = when {
        auth.authMode == AuthMode.ACCOUNT && auth.username.isNotBlank() -> "@" + auth.username
        auth.authMode == AuthMode.DEV_TOKEN -> "开发者令牌"
        else -> "未登录"
    }
    val serverLine = (activeSaved?.origin ?: auth.serverUrl.ifBlank { "未配置服务地址" }) + " · " + accountLabel

    Box(modifier.fillMaxSize().background(colors.background)) {
        Column(
            Modifier
                .fillMaxSize()
                .wrapContentWidth()
                .widthIn(max = 680.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.padding(horizontal = 2.dp, vertical = 4.dp)) {
                Text("设置", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = colors.onSurface)
                Text(
                    "连接、外观与账号安全",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            SettingsEntryRow(
                title = "服务器连接",
                subtitle = serverLine,
                onClick = onOpenConnections,
            )
            modelChoiceLabel?.let {
                SettingsEntryRow("模型设置", "新会话默认模型 · $it", onOpenModelSettings)
            }
            SettingsEntryRow(
                title = "外观",
                subtitle = "外观主题 · " + when (theme.mode) {
                    ThemeMode.SYSTEM -> "跟随系统"
                    ThemeMode.LIGHT -> "浅色"
                    ThemeMode.DARK -> "深色"
                },
                onClick = { page = SettingsPage.APPEARANCE },
            )
            SettingsEntryRow(
                title = "外部连接",
                subtitle = "Gmail 只读邮箱 · " + when (val st = gmail.status) {
                    null -> "未连接"
                    else -> when (st.state) {
                        "connected" -> "已连接（只读）"
                        "awaiting_confirmation" -> "待确认"
                        "authorizing" -> "等待授权"
                        "reconnect_required" -> "需要重新连接"
                        "unconfigured" -> "服务端未配置"
                        else -> "未连接"
                    }
                },
                onClick = { page = SettingsPage.EXTERNAL },
            )
            onOpenUpdates?.let {
                SettingsEntryRow("应用更新", "版本、渠道与检查设置", it)
            }
            SettingsEntryRow(
                title = "其他",
                subtitle = "版本与本机数据说明",
                onClick = { page = SettingsPage.MORE },
            )
        }
        AnimatedVisibility(
            visible = page != null,
            enter = slideInHorizontally { it } + fadeIn(),
            exit = slideOutHorizontally { it } + fadeOut(),
        ) {
            Surface(Modifier.fillMaxSize(), color = colors.background) {
                when (page) {
                    SettingsPage.APPEARANCE -> AppearanceSettingsPage(theme = theme, onBack = { page = null })
                    SettingsPage.EXTERNAL -> ExternalConnectionsPage(
                        gmail = gmail,
                        onBack = { page = null },
                        onRefreshStatus = onRefreshGmailStatus,
                        onStartConnect = onStartGmailConnect,
                        onConfirmConnect = onConfirmGmailConnect,
                        onCancelConnect = onCancelGmailConnect,
                        onLoadInbox = onLoadGmailInbox,
                        onLoadMoreInbox = onLoadMoreGmailInbox,
                        onOpenMessage = onOpenGmailMessage,
                        onDisconnect = onDisconnectGmail,
                    )
                    SettingsPage.MORE -> AboutSettingsPage(onBack = { page = null })
                    null -> Unit
                }
            }
        }
    }
}

private enum class SettingsPage { APPEARANCE, EXTERNAL, MORE }

@Composable
private fun SettingsEntryRow(title: String, subtitle: String, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = colors.surface,
        border = BorderStroke(0.75.dp, colors.outlineVariant),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text("›", style = MaterialTheme.typography.titleLarge, color = colors.primary)
        }
    }
}

@Composable
internal fun SettingsPageHeader(title: String, backLabel: String = "返回", onBack: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = onBack) { Text(backLabel) }
        Text(title, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun AppearanceSettingsPage(theme: ThemePreference, onBack: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().background(colors.background).wrapContentWidth().widthIn(max = 680.dp).verticalScroll(rememberScrollState())) {
        SettingsPageHeader("外观", onBack = onBack)
        Text(
            "只影响本机显示，不改变账号或会话数据。",
            Modifier.padding(horizontal = 20.dp),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ThemeMode.entries.forEach { option ->
                val selected = theme.mode == option
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .selectable(selected = selected, role = Role.RadioButton) { theme.choose(option) },
                    shape = RoundedCornerShape(14.dp),
                    color = colors.surface,
                    border = BorderStroke(0.75.dp, if (selected) colors.primary else colors.outlineVariant),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            when (option) {
                                ThemeMode.SYSTEM -> "跟随系统"
                                ThemeMode.LIGHT -> "浅色"
                                ThemeMode.DARK -> "深色"
                            },
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        if (selected) Text("已选", color = colors.primary, style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}

@Composable
private fun ExternalConnectionsPage(
    gmail: GmailState,
    onBack: () -> Unit,
    onRefreshStatus: () -> Unit,
    onStartConnect: () -> Unit,
    onConfirmConnect: () -> Unit,
    onCancelConnect: () -> Unit,
    onLoadInbox: () -> Unit,
    onLoadMoreInbox: () -> Unit,
    onOpenMessage: (String) -> Unit,
    onDisconnect: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var gmailOpen by remember { mutableStateOf(false) }
    if (gmailOpen) {
        GmailBoardPage(
            gmail = gmail,
            onRefreshStatus = onRefreshStatus,
            onStartConnect = onStartConnect,
            onConfirmConnect = onConfirmConnect,
            onCancelConnect = onCancelConnect,
            onLoadInbox = onLoadInbox,
            onLoadMoreInbox = onLoadMoreInbox,
            onOpenMessage = onOpenMessage,
            onDisconnect = onDisconnect,
            onDismiss = { gmailOpen = false },
        )
        return
    }
    Column(Modifier.fillMaxSize().background(colors.background)) {
        SettingsPageHeader("外部连接", onBack = onBack)
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Surface(
                Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = colors.surface,
                border = BorderStroke(0.75.dp, colors.outlineVariant),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Gmail 只读邮箱", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(
                        when (val st = gmail.status) {
                            null -> "按需连接本人 Gmail（只读、纯文本展示），授权在浏览器完成。"
                            else -> when (st.state) {
                                "connected" -> "已连接：" + st.email.orEmpty() + "（只读）"
                                "awaiting_confirmation" -> "待输入 8 位确认码完成绑定"
                                "authorizing" -> "等待浏览器完成 Google 授权"
                                "reconnect_required" -> "授权已失效，需要重新连接"
                                "unconfigured" -> "服务端未配置 Gmail 连接"
                                else -> "未连接（不影响聊天与任务）"
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                    FilledTonalButton(onClick = { gmailOpen = true }) { Text("管理 / 查看") }
                }
            }
            Text(
                "外部连接独立于聊天与小程序；未连接时不会发起外部请求。",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun AboutSettingsPage(onBack: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().background(colors.background)) {
        SettingsPageHeader("其他", onBack = onBack)
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Surface(
                Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = colors.surface,
                border = BorderStroke(0.75.dp, colors.outlineVariant),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Abu", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        "版本 " + local.abu.BuildConfig.VERSION_NAME,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                    Text(
                        "登录凭证加密保存在本机私有空间；账号安全与退出登录只在对应服务器连接中进行。",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun AccountSecurityContent(
    auth: AuthController,
    title: String,
    onBack: () -> Unit,
    onLogout: () -> Unit,
    onLoadSessions: () -> Unit,
    onSubmitChangePassword: () -> Unit,
    onRevokeSession: (AuthSessionInfo) -> Unit,
    onSubmitDeleteAccount: () -> Unit,
    switchHint: String? = null,
    onSwitch: (() -> Unit)? = null,
    displayUsername: String? = null,
    displayServer: String? = null,
    allowManagement: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val familyAccount = auth.canManageFamilyAccount
    var sessionsOpen by remember { mutableStateOf(false) }
    var changePasswordOpen by remember { mutableStateOf(false) }
    var deleteAccountOpen by remember { mutableStateOf(false) }
    var confirmLogout by remember { mutableStateOf(false) }
    var pendingRevoke by remember { mutableStateOf<AuthSessionInfo?>(null) }
    val securityBusy = auth.accountSecurityBusy

    if (confirmLogout) {
        AlertDialog(
            onDismissRequest = { if (!securityBusy) confirmLogout = false },
            title = { Text("退出登录并切换账号？", fontWeight = FontWeight.SemiBold) },
            text = { Text("将退出当前会话并清除本机该账号凭证、未发送草稿与缓存；其他已保存连接保持登录。") },
            dismissButton = { TextButton(enabled = !securityBusy, onClick = { confirmLogout = false }) { Text("取消") } },
            confirmButton = {
                TextButton(enabled = !securityBusy, onClick = { confirmLogout = false; onLogout() }) {
                    Text("确认退出", color = colors.error)
                }
            },
        )
    }
    if (familyAccount && changePasswordOpen) {
        ChangePasswordDialog(
            auth = auth,
            onDismiss = {
                if (!auth.passwordChangeBusy) {
                    changePasswordOpen = false
                    auth.clearPasswordChangeForm()
                }
            },
            onConfirmSubmit = onSubmitChangePassword,
        )
    }
    if (familyAccount && deleteAccountOpen) {
        DeleteAccountDialog(
            auth = auth,
            onDismiss = {
                if (!auth.deleteAccountBusy) {
                    deleteAccountOpen = false
                    auth.clearDeleteAccountForm()
                }
            },
            onConfirmDelete = onSubmitDeleteAccount,
        )
    }
    pendingRevoke?.let { target ->
        AlertDialog(
            onDismissRequest = { if (!securityBusy) pendingRevoke = null },
            title = { Text(if (target.current) "撤销当前登录？" else "撤销该登录会话？") },
            text = { Text(if (target.current) "撤销后本机将退出当前账号，其他已保存连接不受影响。" else "撤销后该登录会话失效，本机当前登录不受影响。") },
            dismissButton = { TextButton(enabled = !securityBusy, onClick = { pendingRevoke = null }) { Text("取消") } },
            confirmButton = {
                TextButton(enabled = !securityBusy, onClick = { val t = target; pendingRevoke = null; onRevokeSession(t) }) {
                    Text("确认撤销", color = colors.error)
                }
            },
        )
    }

    Column(Modifier.fillMaxSize().background(colors.background)) {
        SettingsPageHeader(title, onBack = onBack)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(
                Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = colors.surface,
                border = BorderStroke(0.75.dp, colors.outlineVariant),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        displayUsername ?: if (auth.authMode == AuthMode.ACCOUNT) "@" + auth.username else "开发者令牌模式",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        displayServer ?: auth.serverUrl,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                    if (switchHint != null) {
                        Text(switchHint, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                }
            }
            if (onSwitch != null) {
                Button(onClick = onSwitch, enabled = !securityBusy, modifier = Modifier.fillMaxWidth().height(46.dp)) {
                    Text("切换到此连接后管理")
                }
            }
            if (familyAccount && allowManagement) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilledTonalButton(
                        enabled = !securityBusy,
                        onClick = { auth.clearPasswordChangeForm(); changePasswordOpen = true },
                        modifier = Modifier.weight(1f),
                    ) { Text("修改密码") }
                    FilledTonalButton(
                        enabled = !securityBusy,
                        onClick = {
                            sessionsOpen = !sessionsOpen
                            if (sessionsOpen && !auth.sessionsLoaded) onLoadSessions()
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text(if (sessionsOpen) "收起登录" else "有效登录") }
                }
                if (sessionsOpen) {
                    ActiveSessionsSection(
                        auth = auth,
                        onRefresh = onLoadSessions,
                        onRequestRevoke = { pendingRevoke = it },
                    )
                }
                OutlinedButton(
                    onClick = { auth.clearDeleteAccountForm(); deleteAccountOpen = true },
                    enabled = !securityBusy,
                    modifier = Modifier.fillMaxWidth().height(42.dp),
                ) { Text("注销当前账号", color = colors.error) }
            }
            if (allowManagement) {
                OutlinedButton(
                    onClick = { confirmLogout = true },
                    enabled = !securityBusy,
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                ) { Text("退出登录 / 切换账号", color = colors.error) }
            }
        }
    }
}

@Composable
internal fun ConnectionSecurityScreen(
    auth: AuthController,
    connection: SavedConnection,
    isActive: Boolean,
    onBack: () -> Unit,
    onSwitch: () -> Unit,
    onLogout: () -> Unit,
    onLoadSessions: () -> Unit,
    onSubmitChangePassword: () -> Unit,
    onRevokeSession: (AuthSessionInfo) -> Unit,
    onSubmitDeleteAccount: () -> Unit,
) {
    AccountSecurityContent(
        auth = auth,
        title = "账号与安全",
        onBack = onBack,
        onLogout = onLogout,
        onLoadSessions = onLoadSessions,
        onSubmitChangePassword = onSubmitChangePassword,
        onRevokeSession = onRevokeSession,
        onSubmitDeleteAccount = onSubmitDeleteAccount,
        switchHint = if (isActive) {
            "此页只管理当前连接 " + connection.origin + " 的账号安全。"
        } else {
            "账号安全需要在对应连接上验证；切换后只影响该账号，其他连接保持登录。"
        },
        onSwitch = if (isActive) null else onSwitch,
        displayUsername = connection.displayName,
        displayServer = connection.origin,
        allowManagement = isActive,
    )
}


@Composable
private fun ActiveSessionsSection(
    auth: AuthController,
    onRefresh: () -> Unit,
    onRequestRevoke: (AuthSessionInfo) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = colors.surfaceVariant.copy(alpha = 0.45f),
        border = BorderStroke(0.6.dp, colors.outlineVariant),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "本人有效登录会话",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                )
                TextButton(
                    enabled = !auth.sessionsLoading && !auth.accountSecurityBusy,
                    onClick = onRefresh,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = if (auth.sessionsLoading) "刷新中…" else "刷新",
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }

            auth.sessionsNotice?.let { notice ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = colors.secondaryContainer.copy(alpha = 0.7f),
                ) {
                    Text(
                        text = notice,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSecondaryContainer,
                    )
                }
            }

            auth.sessionsError?.let { error ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = colors.errorContainer.copy(alpha = 0.55f),
                ) {
                    Text(
                        text = error,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.error,
                    )
                }
            }

            if (auth.sessionsLoading && !auth.sessionsLoaded) {
                Row(
                    modifier = Modifier.padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp)
                    Text(
                        text = "正在加载有效登录列表…",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            } else if (auth.sessionsLoaded && auth.sessions.isEmpty()) {
                Text(
                    text = "暂无有效登录会话记录",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            } else {
                auth.sessions.forEach { session ->
                    SessionRowItem(
                        session = session,
                        revoking = auth.revokingSessionId == session.id,
                        actionsEnabled = !auth.accountSecurityBusy && !auth.sessionsLoading,
                        onRevokeClick = { onRequestRevoke(session) },
                    )
                }
            }
        }
    }
}

@Composable
private fun SessionRowItem(
    session: AuthSessionInfo,
    revoking: Boolean,
    actionsEnabled: Boolean,
    onRevokeClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shortId = if (session.id.length > 6) "…${session.id.takeLast(6)}" else session.id
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = colors.surface,
        border = BorderStroke(
            width = if (session.current) 0.9.dp else 0.6.dp,
            color = if (session.current) colors.primary.copy(alpha = 0.45f) else colors.outlineVariant,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = if (session.current) "当前登录" else "其他登录",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                    )
                    if (session.current) {
                        Text(
                            text = "当前会话",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            color = colors.onSecondaryContainer,
                            modifier = Modifier
                                .clip(RoundedCornerShape(99.dp))
                                .background(colors.primary.copy(alpha = 0.14f))
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                    } else {
                        Text(
                            text = shortId,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
                Text(
                    text = "登录时间：${formatSessionTimestamp(session.createdAt)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                Text(
                    text = "有效期至：${formatSessionTimestamp(session.expiresAt)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            TextButton(
                enabled = actionsEnabled,
                onClick = onRevokeClick,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text(
                    text = when {
                        revoking -> "撤销中…"
                        session.current -> "撤销当前"
                        else -> "撤销"
                    },
                    color = if (actionsEnabled) colors.error else colors.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
private fun ChangePasswordDialog(
    auth: AuthController,
    onDismiss: () -> Unit,
    onConfirmSubmit: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    DisposableEffect(Unit) {
        onDispose { auth.clearPasswordChangeForm() }
    }

    if (auth.passwordChangeConfirmPending) {
        AlertDialog(
            onDismissRequest = { if (!auth.passwordChangeBusy) auth.dismissPasswordChangeConfirmation() },
            containerColor = colors.surface,
            shape = RoundedCornerShape(22.dp),
            title = { Text("确认修改密码？", fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    text = "修改密码后，本机及其他已登录设备均会立即退出登录，并清除本机登录凭证、未发送草稿与小程序本地缓存，需要用新密码重新登录。",
                    color = colors.onSurfaceVariant,
                )
            },
            dismissButton = {
                TextButton(
                    enabled = !auth.passwordChangeBusy,
                    onClick = auth::dismissPasswordChangeConfirmation,
                ) { Text("取消") }
            },
            confirmButton = {
                TextButton(
                    enabled = !auth.passwordChangeBusy,
                    onClick = onConfirmSubmit,
                ) { Text("确认修改", color = colors.error, fontWeight = FontWeight.SemiBold) }
            },
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        shape = RoundedCornerShape(22.dp),
        title = { Text("修改密码", fontWeight = FontWeight.SemiBold) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "修改成功后，本机及其他已登录设备都会退出，需要用新密码重新登录。密码仅在内存提交，不会留存在本机。",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                AbuTextField(
                    value = auth.currentPasswordInput,
                    onValueChange = auth::updateCurrentPasswordInput,
                    label = "当前密码",
                    placeholder = "输入当前密码",
                    enabled = !auth.passwordChangeBusy,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Next,
                    ),
                    keyboardActions = KeyboardActions(
                        onNext = { focusManager.moveFocus(FocusDirection.Down) },
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                AbuTextField(
                    value = auth.newPasswordInput,
                    onValueChange = auth::updateNewPasswordInput,
                    label = "新密码",
                    placeholder = "8–128 字节（首尾空格有效）",
                    enabled = !auth.passwordChangeBusy,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Next,
                    ),
                    keyboardActions = KeyboardActions(
                        onNext = { focusManager.moveFocus(FocusDirection.Down) },
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                AbuTextField(
                    value = auth.confirmNewPasswordInput,
                    onValueChange = auth::updateConfirmNewPasswordInput,
                    label = "确认新密码",
                    placeholder = "再次输入新密码",
                    enabled = !auth.passwordChangeBusy,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            keyboard?.hide()
                            auth.requestPasswordChangeConfirmation()
                        },
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                auth.passwordChangeError?.let { error ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = colors.errorContainer.copy(alpha = 0.55f),
                    ) {
                        Text(
                            text = error,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.error,
                        )
                    }
                }
            }
        },
        dismissButton = {
            TextButton(enabled = !auth.passwordChangeBusy, onClick = onDismiss) { Text("取消") }
        },
        confirmButton = {
            TextButton(
                enabled = !auth.passwordChangeBusy &&
                    auth.currentPasswordInput.isNotEmpty() &&
                    auth.newPasswordInput.isNotEmpty() &&
                    auth.confirmNewPasswordInput.isNotEmpty(),
                onClick = {
                    keyboard?.hide()
                    auth.requestPasswordChangeConfirmation()
                },
            ) {
                Text(
                    text = if (auth.passwordChangeBusy) "正在修改…" else "继续",
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
    )
}

@Composable
private fun DeleteAccountDialog(
    auth: AuthController,
    onDismiss: () -> Unit,
    onConfirmDelete: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    DisposableEffect(Unit) {
        onDispose { auth.clearDeleteAccountForm() }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        shape = RoundedCornerShape(22.dp),
        title = {
            Text(
                text = "永久注销家庭账号",
                fontWeight = FontWeight.SemiBold,
                color = colors.error,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = colors.errorContainer.copy(alpha = 0.45f),
                    border = BorderStroke(0.6.dp, colors.error.copy(alpha = 0.35f)),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Text(
                            text = "此操作危险且不可撤销，请确认以下范围与限制：",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.error,
                        )
                        Text(
                            text = "• 删除范围：仅删除当前账号（@${auth.username}）在本服务端的私有数据，不会影响其他家庭成员账号。",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurface,
                        )
                        Text(
                            text = "• 不可恢复：注销无法撤销，且不承诺后续可重新注册同名账号。",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurface,
                        )
                        Text(
                            text = "• 清理边界：成功后本机登录与可定位本地私有残留会被清理；服务端既有备份或其他已登录设备上的离线缓存无法由本机远程抹除。",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurface,
                        )
                    }
                }

                AbuTextField(
                    value = auth.deleteConfirmUsernameInput,
                    onValueChange = auth::updateDeleteConfirmUsernameInput,
                    label = "确认账号名",
                    placeholder = "请手动输入 ${auth.username} 以确认",
                    enabled = !auth.deleteAccountBusy,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Ascii,
                        imeAction = ImeAction.Next,
                    ),
                    keyboardActions = KeyboardActions(
                        onNext = { focusManager.moveFocus(FocusDirection.Down) },
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )

                AbuTextField(
                    value = auth.deletePasswordInput,
                    onValueChange = auth::updateDeletePasswordInput,
                    label = "当前密码",
                    placeholder = "重新输入当前密码（不会保存）",
                    enabled = !auth.deleteAccountBusy,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            keyboard?.hide()
                            if (auth.canConfirmDeleteAccount) onConfirmDelete()
                        },
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )

                auth.deleteAccountError?.let { error ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = colors.errorContainer.copy(alpha = 0.55f),
                    ) {
                        Text(
                            text = error,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.error,
                        )
                    }
                }
            }
        },
        dismissButton = {
            TextButton(enabled = !auth.deleteAccountBusy, onClick = onDismiss) { Text("取消") }
        },
        confirmButton = {
            TextButton(
                enabled = auth.canConfirmDeleteAccount,
                onClick = {
                    keyboard?.hide()
                    onConfirmDelete()
                },
            ) {
                Text(
                    text = if (auth.deleteAccountBusy) "正在提交注销…" else "确认永久注销",
                    color = if (auth.canConfirmDeleteAccount) colors.error else colors.onSurfaceVariant,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
    )
}
