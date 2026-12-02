package local.abu.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import local.abu.ui.model.formatSessionTimestamp
import local.abu.ui.theme.*

@Composable
internal fun SettingsScreen(
    auth: AuthController,
    gmail: GmailState,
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
    val busy = auth.busy
    val securityBusy = auth.accountSecurityBusy
    val familyAccount = auth.canManageFamilyAccount

    // Strictly in-memory UI flags (never savedState / disk).
    var confirmLogout by remember { mutableStateOf(false) }
    var devSectionOpen by remember { mutableStateOf(false) }
    var sessionsOpen by remember { mutableStateOf(false) }
    var changePasswordOpen by remember { mutableStateOf(false) }
    var deleteAccountOpen by remember { mutableStateOf(false) }
    var gmailOpen by remember { mutableStateOf(false) }
    var pendingRevokeSession by remember { mutableStateOf<AuthSessionInfo?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            auth.clearAccountSecurityForms()
            gmail.onBoardClosed()
        }
    }

    LaunchedEffect(familyAccount) {
        if (!familyAccount) {
            sessionsOpen = false
            changePasswordOpen = false
            deleteAccountOpen = false
            gmailOpen = false
            pendingRevokeSession = null
            gmail.onBoardClosed()
        }
    }

    LaunchedEffect(sessionsOpen, familyAccount, auth.serverUrl, auth.username) {
        if (sessionsOpen && familyAccount && !auth.sessionsLoaded && !auth.sessionsLoading) {
            onLoadSessions()
        }
    }

    if (confirmLogout) {
        AlertDialog(
            onDismissRequest = { if (!securityBusy) confirmLogout = false },
            containerColor = colors.surface,
            shape = RoundedCornerShape(22.dp),
            title = { Text("退出登录并切换账号？", fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    "将退出当前会话并清除本机登录凭证、未发送草稿与小程序本地缓存，返回登录页后可切换其他家庭成员或服务地址。",
                    color = colors.onSurfaceVariant,
                )
            },
            dismissButton = {
                TextButton(enabled = !securityBusy, onClick = { confirmLogout = false }) { Text("取消") }
            },
            confirmButton = {
                TextButton(
                    enabled = !securityBusy,
                    onClick = {
                        confirmLogout = false
                        onLogout()
                    },
                ) { Text("确认退出", color = colors.error) }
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

    val revokeTarget = if (familyAccount) pendingRevokeSession else null
    if (revokeTarget != null) {
        AlertDialog(
            onDismissRequest = { if (!securityBusy) pendingRevokeSession = null },
            containerColor = colors.surface,
            shape = RoundedCornerShape(22.dp),
            title = {
                Text(
                    text = if (revokeTarget.current) "撤销当前登录？" else "撤销该登录会话？",
                    fontWeight = FontWeight.SemiBold,
                )
            },
            text = {
                Text(
                    text = if (revokeTarget.current) {
                        "撤销当前会话后，本机将立即退出登录，并清除本机登录凭证、未发送草稿与小程序本地缓存，返回登录页。"
                    } else {
                        "撤销后，该登录会话将立即失效并需要重新登录，本机当前登录不受影响。"
                    },
                    color = colors.onSurfaceVariant,
                )
            },
            dismissButton = {
                TextButton(enabled = !securityBusy, onClick = { pendingRevokeSession = null }) { Text("取消") }
            },
            confirmButton = {
                TextButton(
                    enabled = !securityBusy,
                    onClick = {
                        val target = revokeTarget
                        pendingRevokeSession = null
                        onRevokeSession(target)
                    },
                ) {
                    Text(
                        text = if (revokeTarget.current) "确认撤销并退出" else "确认撤销",
                        color = colors.error,
                    )
                }
            },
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

    if (familyAccount && gmailOpen) {
        GmailBoardDialog(
            gmail = gmail,
            onRefreshStatus = onRefreshGmailStatus,
            onStartConnect = onStartGmailConnect,
            onConfirmConnect = onConfirmGmailConnect,
            onCancelConnect = onCancelGmailConnect,
            onLoadInbox = onLoadGmailInbox,
            onLoadMoreInbox = onLoadMoreGmailInbox,
            onOpenMessage = onOpenGmailMessage,
            onDisconnect = onDisconnectGmail,
            onDismiss = { gmailOpen = false },
        )
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.padding(horizontal = 2.dp)) {
                Text(
                    text = "设置",
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.4).sp,
                    color = colors.onSurface,
                )
                Text(
                    text = "当前账号、服务连接与外观偏好",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }

            // Current account & server connection card
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                color = colors.surface,
                border = BorderStroke(0.75.dp, colors.outlineVariant),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        BotAvatar(size = 44.dp, avatar = AvatarPreset.ABU)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = when {
                                        auth.authMode == AuthMode.ACCOUNT && auth.username.isNotBlank() -> "@${auth.username}"
                                        auth.authMode == AuthMode.DEV_TOKEN -> "开发者令牌模式"
                                        else -> "未登录"
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(
                                    Modifier
                                        .clip(RoundedCornerShape(99.dp))
                                        .background(colors.primary.copy(alpha = 0.14f))
                                        .padding(horizontal = 8.dp, vertical = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Box(
                                        Modifier
                                            .size(6.dp)
                                            .clip(CircleShape)
                                            .background(colors.primary),
                                    )
                                    Text(
                                        text = if (auth.authMode == AuthMode.ACCOUNT) "已登录" else "兼容模式",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Medium,
                                        color = colors.onSecondaryContainer,
                                    )
                                }
                            }
                            Text(
                                text = auth.serverUrl.ifBlank { "未配置服务地址" },
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    Text(
                        text = if (auth.tokenPersisted) {
                            "会话凭证已加密保存，重开应用自动恢复；密码与邀请码不会留存在本机。"
                        } else {
                            "当前会话仅本次运行有效（本机加密存储不可用）。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )

                    HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)

                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "服务状态",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Medium,
                                color = colors.onSurface,
                            )
                            Text(
                                text = when (val health = auth.healthState) {
                                    HealthCheckState.Idle -> "尚未检查"
                                    HealthCheckState.Checking -> "正在检查连接…"
                                    is HealthCheckState.Connected -> "已连接（${health.serverUrl}）"
                                    is HealthCheckState.Failed -> health.message
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (auth.healthState is HealthCheckState.Failed) colors.error else colors.onSurfaceVariant,
                            )
                        }
                        FilledTonalButton(
                            enabled = !securityBusy && auth.healthState !is HealthCheckState.Checking && auth.serverUrl.isNotBlank(),
                            onClick = onCheckHealth,
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = colors.surfaceVariant,
                                contentColor = colors.onSurface,
                            ),
                        ) {
                            Text(if (auth.healthState is HealthCheckState.Checking) "检查中…" else "检查连接")
                        }
                    }

                    // Family account security controls — strictly hidden in dev-token mode.
                    if (familyAccount) {
                        HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)

                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "账号安全与登录管理",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.onSurface,
                                )
                                Text(
                                    text = "修改家庭账号密码、查看或撤销本人有效登录会话",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                FilledTonalButton(
                                    enabled = !securityBusy,
                                    onClick = {
                                        auth.clearPasswordChangeForm()
                                        changePasswordOpen = true
                                    },
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = colors.surfaceVariant,
                                        contentColor = colors.onSurface,
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(42.dp),
                                ) {
                                    Text("修改密码", fontWeight = FontWeight.Medium)
                                }

                                FilledTonalButton(
                                    enabled = !securityBusy,
                                    onClick = { sessionsOpen = !sessionsOpen },
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = colors.surfaceVariant,
                                        contentColor = colors.onSurface,
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(42.dp),
                                ) {
                                    val countSuffix = if (auth.sessionsLoaded) "（${auth.sessions.size}）" else ""
                                    Text(
                                        text = if (sessionsOpen) "收起登录$countSuffix" else "有效登录$countSuffix",
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }

                            if (sessionsOpen) {
                                ActiveSessionsSection(
                                    auth = auth,
                                    onRefresh = onLoadSessions,
                                    onRequestRevoke = { session -> pendingRevokeSession = session },
                                )
                            }
                        }

                        HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)

                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "Gmail 只读邮箱",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.onSurface,
                                )
                                Text(
                                    text = when (val st = gmail.status) {
                                        null -> "按需连接本人 Gmail（仅只读、纯文本展示）"
                                        else -> when (st.state) {
                                            "connected" -> "已连接：${st.email.orEmpty()}（只读）"
                                            "awaiting_confirmation" -> "待输入 8 位确认码完成绑定"
                                            "authorizing" -> "等待浏览器完成 Google 授权"
                                            "reconnect_required" -> "授权已失效，需要重新连接"
                                            "unconfigured" -> "服务端未配置 Gmail 连接"
                                            else -> "未连接（不影响聊天与任务）"
                                        }
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            FilledTonalButton(
                                enabled = !securityBusy,
                                onClick = { gmailOpen = true },
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = colors.surfaceVariant,
                                    contentColor = colors.onSurface,
                                ),
                            ) {
                                Text("管理 / 查看")
                            }
                        }
                    }

                    HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)

                    OutlinedButton(
                        onClick = { confirmLogout = true },
                        enabled = !securityBusy,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(0.75.dp, colors.outlineVariant),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp),
                    ) {
                        Text(
                            text = if (busy) "正在退出…" else "退出登录 / 切换账号",
                            color = colors.error,
                            fontWeight = FontWeight.Medium,
                        )
                    }

                    if (familyAccount) {
                        OutlinedButton(
                            onClick = {
                                auth.clearDeleteAccountForm()
                                deleteAccountOpen = true
                            },
                            enabled = !securityBusy,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(0.75.dp, colors.error.copy(alpha = 0.45f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(42.dp),
                        ) {
                            Text(
                                text = "注销当前账号",
                                color = colors.error,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }
            }

            // Appearance selector
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = colors.surface,
                border = BorderStroke(0.75.dp, colors.outlineVariant),
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        "外观",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                    )
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.surfaceVariant)
                            .padding(4.dp)
                            .selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        ThemeMode.entries.forEach { option ->
                            val selected = theme.mode == option
                            Box(
                                Modifier
                                    .weight(1f)
                                    .height(38.dp)
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(if (selected) colors.surface else Color.Transparent)
                                    .then(
                                        if (selected) Modifier.border(0.6.dp, colors.outlineVariant, RoundedCornerShape(9.dp))
                                        else Modifier
                                    )
                                    .selectable(
                                        selected = selected,
                                        role = Role.RadioButton,
                                        onClick = { theme.choose(option) },
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    option.label,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (selected) colors.onSurface else colors.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            // Collapsible legacy developer compatibility section
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(
                    onClick = { devSectionOpen = !devSectionOpen },
                    enabled = !securityBusy,
                ) {
                    Text(
                        text = if (devSectionOpen) "收起开发者兼容选项 ▴" else "开发者令牌兼容选项 ▾",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant.copy(alpha = 0.72f),
                    )
                }

                if (devSectionOpen) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        color = colors.surface,
                        border = BorderStroke(0.75.dp, colors.outlineVariant),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                text = "仅用于本机开发调试（ABU_DEV_TOKEN）。家庭成员请使用「退出登录 / 切换账号」通过账号密码登录。",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                            AbuTextField(
                                value = auth.serverUrlInput,
                                onValueChange = auth::updateServerUrlInput,
                                label = "服务端地址",
                                placeholder = if (auth.allowCleartext) "http://127.0.0.1:8080" else "https://abu.example.com",
                                enabled = !securityBusy,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            AbuTextField(
                                value = auth.devTokenInput,
                                onValueChange = auth::updateDevTokenInput,
                                label = "开发访问令牌",
                                placeholder = "至少 32 个字符的访问令牌",
                                enabled = !securityBusy,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            auth.authError?.let { msg ->
                                Text(
                                    text = msg,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.error,
                                )
                            }
                            FilledTonalButton(
                                onClick = onApplyDevToken,
                                enabled = !securityBusy &&
                                    auth.serverUrlInput.trim().isNotEmpty() &&
                                    auth.devTokenInput.trim().length >= 32,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(44.dp),
                            ) {
                                Text("切换为开发令牌", fontWeight = FontWeight.Medium)
                            }
                        }
                    }
                }
            }
        }
    }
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
