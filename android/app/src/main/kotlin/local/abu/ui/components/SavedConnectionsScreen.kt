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
import local.abu.ui.model.SavedConnection

/**
 * Saved server/account list. Every row is one saved connection with its own credential; the
 * current one is marked, switching re-verifies that entry's own token, and removal only forgets
 * the selected entry (other servers stay signed in).
 */
@Composable
internal fun SavedConnectionsScreen(
    connections: List<SavedConnection>,
    activeKey: String?,
    activeServerUrl: String,
    switching: Boolean,
    notice: String?,
    onBack: () -> Unit,
    onAdd: () -> Unit,
    onSwitch: (SavedConnection) -> Unit,
    onOpenDetail: (SavedConnection) -> Unit,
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
            Text(
                "服务器连接",
                modifier = Modifier.weight(1f),
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
            )
            TextButton(enabled = !switching, onClick = onAdd) { Text("添加") }
        }

        Text(
            "登录状态按服务器和账号分别保存；切换不会把令牌用于其他地址。",
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )

        notice?.takeIf { it.isNotBlank() }?.let { message ->
            Text(
                message,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(connections, key = { it.accountKey }) { connection ->
                val isActive = connection.accountKey == activeKey
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(64.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .clickable { onOpenDetail(connection) },
                    shape = RoundedCornerShape(16.dp),
                    color = colors.surface,
                    border = BorderStroke(0.75.dp, colors.outlineVariant),
                ) {
                    Row(
                        Modifier
                            .fillMaxSize()
                            .padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                connection.displayName + " · " + connection.origin,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                when {
                                    isActive -> "当前连接 · " + activeServerUrl
                                    switching -> "正在校验该连接的登录…"
                                    else -> if (connection.authMode == local.abu.ui.model.AuthMode.DEV_TOKEN) "开发凭证" else "已保存登录"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (isActive) {
                            Text(
                                "当前",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.primary,
                            )
                        } else {
                            TextButton(
                                enabled = !switching,
                                onClick = { onSwitch(connection) },
                            ) { Text("切换", style = MaterialTheme.typography.labelMedium) }
                        }
                    }
                }
            }
            if (connections.isEmpty()) {
                item {
                    Text(
                        "还没有保存的连接。点击右上角“添加”，用真实服务器登录后会保存在这里。",
                        modifier = Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
