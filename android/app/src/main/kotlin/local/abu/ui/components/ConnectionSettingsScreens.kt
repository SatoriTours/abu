package local.abu.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import local.abu.data.RoleModel
import local.abu.ui.model.ConnectionModelChoice
import local.abu.ui.model.ConnectionModelMode
import local.abu.ui.model.SavedConnection
import local.abu.ui.model.connectionModelChoiceLabel

@Composable
internal fun ConnectionDetailScreen(
    connection: SavedConnection,
    activeKey: String?,
    choice: ConnectionModelChoice,
    models: List<RoleModel>?,
    switching: Boolean,
    notice: String?,
    onBack: () -> Unit,
    onOpenDefaultModel: () -> Unit,
    onOpenAccountSecurity: () -> Unit,
    onSwitch: () -> Unit,
    onForget: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val isActive = connection.accountKey == activeKey
    var confirmForget by remember { mutableStateOf(false) }

    if (confirmForget) {
        AlertDialog(
            onDismissRequest = { if (!switching) confirmForget = false },
            title = { Text("移除本机登录？", fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    "只从本机移除这个服务器账号的已保存登录，其他连接和账号保持登录。",
                    color = colors.onSurfaceVariant,
                )
            },
            dismissButton = { TextButton(enabled = !switching, onClick = { confirmForget = false }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    enabled = !switching,
                    onClick = {
                        confirmForget = false
                        onForget()
                    },
                ) { Text("移除", color = colors.error) }
            },
        )
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(colors.background)
            .imePadding(),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) { Text("返回") }
            Text(
                "连接详情",
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
            )
        }

        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SettingsInfoCard {
                InfoLine("服务器", connection.origin)
                InfoLine("账号", connection.displayName)
                InfoLine("登录方式", if (connection.authMode == local.abu.ui.model.AuthMode.DEV_TOKEN) "开发凭证" else "家庭账号")
                if (isActive) InfoLine("状态", "当前连接")
            }

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 60.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .clickable(onClick = onOpenDefaultModel),
                shape = RoundedCornerShape(16.dp),
                color = colors.surface,
                border = BorderStroke(0.75.dp, colors.outlineVariant),
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("新会话默认模型", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
                        Text(
                            connectionModelChoiceLabel(choice, models),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text("›", color = colors.onSurfaceVariant)
                }
            }

            if (isActive) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .clickable(onClick = onOpenAccountSecurity),
                    shape = RoundedCornerShape(16.dp),
                    color = colors.surface,
                    border = BorderStroke(0.75.dp, colors.outlineVariant),
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("账号与安全", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
                            Text(
                                "修改密码、查看或撤销登录，在设置中管理",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                        Text("›", color = colors.onSurfaceVariant)
                    }
                }
            } else {
                Button(
                    onClick = onSwitch,
                    enabled = !switching,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp),
                    shape = RoundedCornerShape(13.dp),
                ) {
                    Text(if (switching) "正在校验该连接的登录…" else "切换到此连接")
                }
                OutlinedButton(
                    onClick = { confirmForget = true },
                    enabled = !switching,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp),
                    shape = RoundedCornerShape(13.dp),
                    border = BorderStroke(0.75.dp, colors.outlineVariant),
                ) { Text("移除本机登录", color = colors.error) }
            }

            notice?.takeIf { it.isNotBlank() }?.let { message ->
                Text(message, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun DefaultModelScreen(
    connection: SavedConnection,
    models: List<RoleModel>?,
    choice: ConnectionModelChoice,
    loading: Boolean,
    error: String?,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onSelect: (ConnectionModelChoice) -> Unit,
    sharedSettings: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier
            .fillMaxSize()
            .background(colors.background)
            .imePadding(),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) { Text("返回") }
            Text("模型设置", Modifier.weight(1f), fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            TextButton(onClick = onRefresh, enabled = !loading) { Text(if (error == null) "刷新目录" else "重试") }
        }
        Text(
            "${connection.origin} · ${connection.displayName}",
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )
        val namedModels = models.orEmpty().filter { it.id.isNotBlank() }
        val notice = when {
            loading -> "正在读取该服务器的模型目录…"
            error != null -> error
            models?.isEmpty() == true -> "服务器尚未配置模型。配置完成后请刷新目录。"
            models != null && namedModels.isEmpty() -> "服务器目前只提供默认模型。"
            else -> null
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            sharedSettings?.let { content -> item { content() } }
            item {
                Text("新会话默认模型", style = MaterialTheme.typography.titleMedium)
            }
            notice?.let {
                item {
                    Text(it, Modifier.padding(horizontal = 4.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall,
                        color = if (error != null) colors.error else colors.onSurfaceVariant)
                }
            }
            item {
                ModelChoiceRow(
                    title = "跟随角色",
                    subtitle = "新会话使用该角色的模型设置",
                    selected = choice.mode == ConnectionModelMode.UNSET,
                    onClick = { onSelect(ConnectionModelChoice()) },
                )
            }
            item {
                ModelChoiceRow(
                    title = "跟随服务器默认",
                    subtitle = if (models != null && models.none { it.id.isEmpty() }) {
                        "服务器尚未提供默认模型。配置后此选择生效。"
                    } else {
                        "新会话跟随服务器的默认模型设置"
                    },
                    selected = choice.mode == ConnectionModelMode.FOLLOW_SERVER_DEFAULT,
                    onClick = { onSelect(ConnectionModelChoice(ConnectionModelMode.FOLLOW_SERVER_DEFAULT)) },
                )
            }
            val missingSelected = choice.mode == ConnectionModelMode.SELECTED &&
                namedModels.none { it.id == choice.modelId }
            if (missingSelected) {
                item {
                    ModelChoiceRow(
                        title = connectionModelChoiceLabel(choice, models),
                        subtitle = if (models == null) {
                            "等待目录加载成功后确认此模型是否可用。"
                        } else {
                            "新建会话前，请改选可用模型或跟随设置。"
                        },
                        selected = true,
                    )
                }
            }
            items(namedModels, key = { it.id }) { model ->
                ModelChoiceRow(
                    title = model.name,
                    subtitle = if (model.vision) "支持图片材料" else "文本模型",
                    selected = choice.mode == ConnectionModelMode.SELECTED && choice.modelId == model.id,
                    onClick = { onSelect(ConnectionModelChoice(ConnectionModelMode.SELECTED, model.id)) },
                )
            }
        }
    }
}

@Composable
private fun ModelChoiceRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .clip(RoundedCornerShape(16.dp))
            .then(if (onClick == null) Modifier else Modifier.clickable(onClick = onClick)),
        shape = RoundedCornerShape(16.dp),
        color = colors.surface,
        border = BorderStroke(0.75.dp, if (selected) colors.primary else colors.outlineVariant),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (selected) Text("已选", style = MaterialTheme.typography.labelLarge, color = colors.primary, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun SettingsInfoCard(content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = colors.surface,
        border = BorderStroke(0.75.dp, colors.outlineVariant),
    ) {
        Column(
            Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            content = content,
        )
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, modifier = Modifier.width(72.dp))
        Text(value, style = MaterialTheme.typography.bodySmall, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
