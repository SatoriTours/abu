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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.abu.data.BotAvatar as AvatarPreset
import local.abu.ui.model.AuthMode
import local.abu.ui.model.HealthCheckState
import local.abu.ui.theme.*

@Composable
internal fun SettingsScreen(
    serverUrl: String,
    username: String,
    authMode: AuthMode,
    tokenPersisted: Boolean,
    busy: Boolean,
    healthState: HealthCheckState,
    onCheckHealth: () -> Unit,
    onLogout: () -> Unit,
    serverUrlInput: String,
    onServerUrlInputChange: (String) -> Unit,
    devTokenInput: String,
    onDevTokenInputChange: (String) -> Unit,
    connectionError: String?,
    onApplyDevToken: () -> Unit,
    allowCleartext: Boolean,
    theme: ThemePreference,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    var confirmLogout by remember { mutableStateOf(false) }
    var devSectionOpen by remember { mutableStateOf(false) }

    if (confirmLogout) {
        AlertDialog(
            onDismissRequest = { if (!busy) confirmLogout = false },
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
                TextButton(enabled = !busy, onClick = { confirmLogout = false }) { Text("取消") }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        confirmLogout = false
                        onLogout()
                    },
                ) { Text("确认退出", color = colors.error) }
            },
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
                                        authMode == AuthMode.ACCOUNT && username.isNotBlank() -> "@$username"
                                        authMode == AuthMode.DEV_TOKEN -> "开发者令牌模式"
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
                                        text = if (authMode == AuthMode.ACCOUNT) "已登录" else "兼容模式",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Medium,
                                        color = colors.onSecondaryContainer,
                                    )
                                }
                            }
                            Text(
                                text = serverUrl.ifBlank { "未配置服务地址" },
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    Text(
                        text = if (tokenPersisted) {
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
                                text = when (healthState) {
                                    HealthCheckState.Idle -> "尚未检查"
                                    HealthCheckState.Checking -> "正在检查连接…"
                                    is HealthCheckState.Connected -> "已连接（${healthState.serverUrl}）"
                                    is HealthCheckState.Failed -> healthState.message
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (healthState is HealthCheckState.Failed) colors.error else colors.onSurfaceVariant,
                            )
                        }
                        FilledTonalButton(
                            enabled = !busy && healthState !is HealthCheckState.Checking && serverUrl.isNotBlank(),
                            onClick = onCheckHealth,
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = colors.surfaceVariant,
                                contentColor = colors.onSurface,
                            ),
                        ) {
                            Text(if (healthState is HealthCheckState.Checking) "检查中…" else "检查连接")
                        }
                    }

                    OutlinedButton(
                        onClick = { confirmLogout = true },
                        enabled = !busy,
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
                    enabled = !busy,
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
                                value = serverUrlInput,
                                onValueChange = onServerUrlInputChange,
                                label = "服务端地址",
                                placeholder = if (allowCleartext) "http://127.0.0.1:8080" else "https://abu.example.com",
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            AbuTextField(
                                value = devTokenInput,
                                onValueChange = onDevTokenInputChange,
                                label = "开发访问令牌",
                                placeholder = "至少 32 个字符的访问令牌",
                                enabled = !busy,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            connectionError?.let { msg ->
                                Text(
                                    text = msg,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.error,
                                )
                            }
                            FilledTonalButton(
                                onClick = onApplyDevToken,
                                enabled = !busy && serverUrlInput.trim().isNotEmpty() && devTokenInput.trim().length >= 32,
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
