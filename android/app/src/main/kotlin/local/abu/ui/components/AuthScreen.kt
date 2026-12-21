package local.abu.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.abu.data.BotAvatar as AvatarPreset
import local.abu.ui.model.AuthController
import local.abu.ui.model.AuthTab
import local.abu.ui.model.HealthCheckState
import local.abu.ui.model.SavedConnection
import local.abu.ui.model.SessionPhase
import local.abu.ui.theme.LocalAbuDark
import local.abu.ui.theme.ThemeMode
import local.abu.ui.theme.ThemePreference

@Composable
internal fun AuthGateScreen(
    auth: AuthController,
    theme: ThemePreference,
    onSubmitAuth: () -> Unit,
    onReturnSaved: (SavedConnection) -> Unit,
    onCheckHealth: () -> Unit,
    onApplyDevToken: () -> Unit,
    onRetryRestore: () -> Unit,
    onSwitchFromRecovery: () -> Unit,
    canOpenOfflineMiniApps: Boolean = false,
    onOpenOfflineMiniApps: () -> Unit = {},
) {
    when (auth.phase) {
        SessionPhase.RESTORING -> RestoringSessionScreen(auth = auth, theme = theme)
        SessionPhase.OFFLINE_RECOVERY -> OfflineRecoveryScreen(
            auth = auth,
            theme = theme,
            onRetry = onRetryRestore,
            onSwitchAccount = onSwitchFromRecovery,
            canOpenOfflineMiniApps = canOpenOfflineMiniApps,
            onOpenOfflineMiniApps = onOpenOfflineMiniApps,
        )
        SessionPhase.UNAUTHENTICATED, SessionPhase.AUTHENTICATED -> AuthEntryScreen(
            auth = auth,
            theme = theme,
            onSubmitAuth = onSubmitAuth,
            onReturnSaved = onReturnSaved,
            onCheckHealth = onCheckHealth,
            onApplyDevToken = onApplyDevToken,
        )
    }
}

@Composable
private fun AuthTopBar(theme: ThemePreference) {
    val colors = MaterialTheme.colorScheme
    val dark = LocalAbuDark.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = buildAnnotatedString {
                append("abu")
                withStyle(SpanStyle(color = colors.primary)) { append(".") }
            },
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.sp,
            color = colors.onSurface,
        )
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(99.dp))
                .background(colors.surfaceVariant.copy(alpha = 0.72f))
                .border(0.6.dp, colors.outlineVariant, RoundedCornerShape(99.dp))
                .clickable {
                    theme.choose(if (dark) ThemeMode.LIGHT else ThemeMode.DARK)
                }
                .heightIn(min = 48.dp)
                .padding(horizontal = 14.dp, vertical = 6.dp),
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
                text = if (dark) "切换浅色" else "切换深色",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun BulingHeroAvatar(
    sizeDp: Int = 74,
    working: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val dark = LocalAbuDark.current
    Box(
        modifier = Modifier.size((sizeDp + 26).dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            colors.primary.copy(alpha = if (dark) 0.22f else 0.16f),
                            Color.Transparent,
                        ),
                    ),
                    CircleShape,
                ),
        )
        BotAvatar(
            size = sizeDp.dp,
            avatar = AvatarPreset.ABU,
            animate = true,
            working = working,
        )
    }
}

@Composable
private fun AuthEntryScreen(
    auth: AuthController,
    theme: ThemePreference,
    onSubmitAuth: () -> Unit,
    onReturnSaved: (SavedConnection) -> Unit,
    onCheckHealth: () -> Unit,
    onApplyDevToken: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val scrollState = rememberScrollState()
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0

    val saved = auth.returnConnections
    var returning by remember { mutableStateOf(false) }

    fun submitForm() {
        keyboard?.hide()
        returning = false
        onSubmitAuth()
    }
    fun applyDeveloperLogin() {
        returning = false
        onApplyDevToken()
    }

    val isRegister = auth.authTab == AuthTab.REGISTER
    val submitEnabled = !auth.busy &&
        auth.serverUrlInput.isNotBlank() &&
        auth.usernameInput.isNotBlank() &&
        auth.passwordInput.isNotEmpty() &&
        (!isRegister || auth.inviteCodeInput.isNotBlank())

    @Composable
    fun AuthErrorBanner(errorMessage: String) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            color = colors.errorContainer.copy(alpha = 0.55f),
        ) {
            Text(
                text = errorMessage,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                style = MaterialTheme.typography.bodySmall,
                color = colors.error,
            )
        }
    }

    @Composable
    fun AuthPrimaryButton() {
        Button(
            onClick = ::submitForm,
            enabled = submitEnabled,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
        ) {
            if (auth.busy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = colors.onPrimary,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (isRegister) "正在注册…" else "正在登录…",
                    fontWeight = FontWeight.SemiBold,
                )
            } else {
                Text(
                    text = if (isRegister) "注册并进入" else "连接并登录",
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .wrapContentWidth()
            .widthIn(max = 520.dp),
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(scrollState)
                .padding(horizontal = 20.dp, vertical = if (imeVisible) 8.dp else 14.dp),
            verticalArrangement = Arrangement.spacedBy(if (imeVisible) 10.dp else 14.dp),
        ) {
            AuthTopBar(theme = theme)

            // Full Buling hero when keyboard is hidden; smoothly compacts while typing so inputs,
            // errors, and the primary CTA button stay clearly visible above the keyboard.
            AnimatedVisibility(visible = !imeVisible) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp, bottom = 2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    BulingHeroAvatar(sizeDp = 72, working = auth.busy)
                    Text(
                        text = buildAnnotatedString {
                            append("不只是助手，是你的")
                            withStyle(SpanStyle(color = colors.primary)) { append("小搭子") }
                        },
                        style = LocalTextStyle.current.copy(lineBreak = LineBreak.Heading),
                        fontSize = 22.sp,
                        lineHeight = 30.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.sp,
                        color = colors.onSurface,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = if (isRegister) "使用家庭邀请码注册，拥有自己的搭子与对话空间"
                        else "输入家庭服务地址并登录，随时和你的搭子聊天",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
            if (imeVisible) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    BotAvatar(size = 30.dp, avatar = AvatarPreset.ABU)
                    Text(
                        text = buildAnnotatedString {
                            append(if (isRegister) "注册家庭账号 · " else "登录家庭账号 · ")
                            withStyle(SpanStyle(color = colors.primary)) { append("小搭子") }
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                    )
                }
            }

            auth.sessionNotice?.let { notice ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = colors.secondaryContainer,
                    border = BorderStroke(0.6.dp, colors.primary.copy(alpha = 0.28f)),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(colors.primary),
                        )
                        Text(
                            text = notice,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = colors.onSecondaryContainer,
                        )
                    }
                }
            }

            // Segmented Login / Register switcher
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(13.dp))
                    .background(colors.surfaceVariant)
                    .padding(4.dp)
                    .selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                AuthTab.entries.forEach { tab ->
                    val selected = auth.authTab == tab
                    Box(
                        Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) colors.surface else Color.Transparent)
                            .then(
                                if (selected) Modifier.border(0.6.dp, colors.outlineVariant, RoundedCornerShape(10.dp))
                                else Modifier
                            )
                            .selectable(
                                selected = selected,
                                enabled = !auth.busy,
                                role = Role.Tab,
                                onClick = { auth.selectTab(tab) },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = tab.label,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (selected) colors.onSurface else colors.onSurfaceVariant,
                        )
                    }
                }
            }

            // Lightweight unified auth form
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                color = colors.surface,
                border = BorderStroke(0.75.dp, colors.outlineVariant),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    AbuTextField(
                        value = auth.serverUrlInput,
                        onValueChange = auth::updateServerUrlInput,
                        label = "家庭服务地址",
                        placeholder = if (auth.allowCleartext) "http://127.0.0.1:8080" else "https://abu.example.com",
                        enabled = !auth.busy,
                        supportingText = when (val health = auth.healthState) {
                            HealthCheckState.Idle -> if (auth.allowCleartext) null else "正式版仅支持 https:// 安全连接"
                            HealthCheckState.Checking -> "正在检查服务连通性…"
                            is HealthCheckState.Connected -> "服务可达（${health.serverUrl}）"
                            is HealthCheckState.Failed -> health.message
                        },
                        isError = auth.healthState is HealthCheckState.Failed,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            autoCorrectEnabled = false,
                            imeAction = ImeAction.Next,
                        ),
                        keyboardActions = KeyboardActions(
                            onNext = { focusManager.moveFocus(FocusDirection.Down) },
                        ),
                        labelTrailing = {
                            val testing = auth.healthState is HealthCheckState.Checking
                            Text(
                                text = if (testing) "检查中…" else "测试连接",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                color = if (!auth.busy && !testing && auth.serverUrlInput.isNotBlank()) {
                                    colors.primary
                                } else {
                                    colors.onSurfaceVariant.copy(alpha = 0.5f)
                                },
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(enabled = !auth.busy && !testing && auth.serverUrlInput.isNotBlank()) {
                                        keyboard?.hide()
                                        onCheckHealth()
                                    }
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )

                    AbuTextField(
                        value = auth.usernameInput,
                        onValueChange = auth::updateUsernameInput,
                        label = "账号名",
                        placeholder = "输入账号名",
                        supportingText = "3–32 位，可用 a–z、0–9、_ 和 -",
                        enabled = !auth.busy,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Ascii,
                            imeAction = ImeAction.Next,
                        ),
                        keyboardActions = KeyboardActions(
                            onNext = { focusManager.moveFocus(FocusDirection.Down) },
                        ),
                        labelTrailing = {
                            if (!isRegister && saved.isNotEmpty()) {
                                var expanded by remember { mutableStateOf(false) }
                                Box {
                                    Text(
                                        text = "已存账号",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Medium,
                                        color = if (!auth.busy) colors.primary else colors.onSurfaceVariant.copy(alpha = 0.5f),
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable(enabled = !auth.busy, role = Role.Button) {
                                                focusManager.clearFocus()
                                                keyboard?.hide()
                                                expanded = true
                                            }
                                            .padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                    DropdownMenu(
                                        expanded = expanded,
                                        onDismissRequest = { expanded = false },
                                    ) {
                                        saved.forEach { entry ->
                                            DropdownMenuItem(
                                                text = {
                                                    Column {
                                                        Text(entry.displayName)
                                                        Text(entry.origin, style = MaterialTheme.typography.bodySmall)
                                                    }
                                                },
                                                enabled = !auth.busy,
                                                onClick = {
                                                    expanded = false
                                                    returning = true
                                                    onReturnSaved(entry)
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (returning && saved.isNotEmpty()) auth.authError?.let { AuthErrorBanner(it) }

                    AbuTextField(
                        value = auth.passwordInput,
                        onValueChange = auth::updatePasswordInput,
                        label = "密码",
                        placeholder = "输入密码",
                        supportingText = "8–128 字节，不在本机保存",
                        enabled = !auth.busy,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Password,
                            imeAction = if (isRegister) ImeAction.Next else ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(
                            onNext = { focusManager.moveFocus(FocusDirection.Down) },
                            onDone = {
                                keyboard?.hide()
                                if (submitEnabled) submitForm()
                            },
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    if (isRegister) {
                        AbuTextField(
                            value = auth.inviteCodeInput,
                            onValueChange = auth::updateInviteCodeInput,
                            label = "家庭邀请码",
                            placeholder = "输入邀请码",
                            supportingText = "向家庭管理员获取，输入时隐藏",
                            enabled = !auth.busy,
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
                                    if (submitEnabled) submitForm()
                                },
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    if (!imeVisible) {
                        if (!returning || saved.isEmpty()) auth.authError?.let { errorMessage ->
                            AuthErrorBanner(errorMessage)
                        }
                        AuthPrimaryButton()
                    }
                }
            }

            // Quiet collapsible legacy developer-token path; never promoted to family users.
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TextButton(
                    onClick = auth::toggleDevTokenSection,
                    enabled = !auth.busy,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = if (auth.devTokenExpanded) "收起开发者兼容入口 ▴" else "开发者令牌兼容入口 ▾",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant.copy(alpha = 0.72f),
                    )
                }

                if (auth.devTokenExpanded) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        color = colors.surface,
                        border = BorderStroke(0.6.dp, colors.outlineVariant),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = "仅用于调试兼容（ABU_DEV_TOKEN），日常使用请直接通过上方账号登录。",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                            AbuTextField(
                                value = auth.devTokenInput,
                                onValueChange = auth::updateDevTokenInput,
                                label = "开发访问令牌",
                                placeholder = "至少 32 位令牌",
                                enabled = !auth.busy,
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
                                        if (auth.devTokenInput.trim().length >= 32) applyDeveloperLogin()
                                    },
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            FilledTonalButton(
                                onClick = {
                                    keyboard?.hide()
                                    applyDeveloperLogin()
                                },
                                enabled = !auth.busy &&
                                    auth.serverUrlInput.isNotBlank() &&
                                    auth.devTokenInput.trim().length >= 32,
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = colors.surfaceVariant,
                                    contentColor = colors.onSurface,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                            ) {
                                Text("应用开发令牌", fontWeight = FontWeight.Medium)
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(if (imeVisible) 8.dp else 16.dp))
        }

        // Keep error feedback and primary submission immediately visible and tappable above the
        // soft keyboard without requiring extra scrolling, even with status banners or compact screens.
        if (imeVisible) {
            HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.background)
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!returning || saved.isEmpty()) auth.authError?.let { errorMessage ->
                    AuthErrorBanner(errorMessage)
                }
                AuthPrimaryButton()
            }
        }
    }
}

@Composable
private fun RestoringSessionScreen(
    auth: AuthController,
    theme: ThemePreference,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .padding(horizontal = 24.dp, vertical = 14.dp),
    ) {
        AuthTopBar(theme = theme)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            BulingHeroAvatar(sizeDp = 82, working = true)
            Spacer(Modifier.height(12.dp))
            Text(
                text = "正在恢复你的搭子连接…",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
            )
            if (auth.username.isNotBlank() || auth.serverUrl.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = listOfNotNull(
                        auth.username.takeIf { it.isNotBlank() }?.let { "@$it" },
                        auth.serverUrl.takeIf { it.isNotBlank() },
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun OfflineRecoveryScreen(
    auth: AuthController,
    theme: ThemePreference,
    onRetry: () -> Unit,
    onSwitchAccount: () -> Unit,
    canOpenOfflineMiniApps: Boolean,
    onOpenOfflineMiniApps: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        AuthTopBar(theme = theme)
        Spacer(Modifier.height(20.dp))
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BulingHeroAvatar(sizeDp = 78, working = auth.busy)
            Text(
                text = "暂时无法连接服务器",
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                color = colors.onSurface,
            )
            Text(
                text = listOfNotNull(
                    auth.username.takeIf { it.isNotBlank() }?.let { "@$it" },
                    auth.serverUrl.takeIf { it.isNotBlank() },
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            color = colors.surface,
            border = BorderStroke(0.75.dp, colors.outlineVariant),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = auth.restoreError ?: "家庭服务暂时不可达，已保留你的登录凭证。网络恢复后可直接重试。",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                Button(
                    onClick = onRetry,
                    enabled = !auth.busy,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Text(if (auth.busy) "正在重试…" else "重试连接", fontWeight = FontWeight.SemiBold)
                }
                if (canOpenOfflineMiniApps) {
                    FilledTonalButton(
                        onClick = onOpenOfflineMiniApps,
                        enabled = !auth.busy,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Text("打开本机小程序", fontWeight = FontWeight.Medium)
                    }
                    Text(
                        text = "离线无法实时核验账号撤权；仅可查看或继续编辑当前账号已缓存的小程序草稿，网络恢复后再回到本页重试连接并显式同步。",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                OutlinedButton(
                    onClick = onSwitchAccount,
                    enabled = !auth.busy,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(0.75.dp, colors.outlineVariant),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Text("切换账号或修改服务地址", color = colors.onSurface)
                }
            }
        }
    }
}
