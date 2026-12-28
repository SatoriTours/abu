package local.abu.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import local.abu.data.Bot
import local.abu.data.BotShare
import local.abu.data.MAX_BOT_SHARE_BYTES
import local.abu.data.decodeBotShare
import local.abu.data.encodeBotShare

@Composable
internal fun BotShareDialog(bot: Bot, onDismiss: () -> Unit, onInvite: (() -> Unit)? = null) {
    val context = LocalContext.current
    val text = remember(bot) { runCatching { encodeBotShare(bot) }.getOrNull() }
    var copyFailed by remember(bot) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("分享角色「${bot.name}」") },
        text = {
            Column {
                Text(when {
                    text == null -> "此角色的设定无法生成分享文本。"
                    copyFailed -> "无法复制，请重试。"
                    else -> "复制角色会分享名称、头像、职责和模型。接收者导入自己的独立副本。"
                })
                if (onInvite != null) TextButton(onClick = { onDismiss(); onInvite() }) { Text("邀请群聊") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            TextButton(enabled = text != null, onClick = {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                copyFailed = clipboard == null || runCatching {
                    clipboard.setPrimaryClip(ClipData.newPlainText("Abu 角色设定", requireNotNull(text)))
                }.isFailure
                if (!copyFailed) onDismiss()
            }) { Text("复制角色") }
        },
    )
}

@Composable
internal fun BotImportDialog(onPreview: (BotShare) -> Unit, onDismiss: () -> Unit) {
    var input by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("粘贴角色分享文本") },
        text = {
            Column {
                OutlinedTextField(
                    value = input,
                    onValueChange = {
                        if (it.length > MAX_BOT_SHARE_BYTES) {
                            error = "分享文本最多 64 KiB。"
                        } else {
                            input = it
                            error = null
                        }
                    },
                    label = { Text("ABU-BOT-1 分享文本") },
                    modifier = Modifier.fillMaxWidth(),
                    isError = error != null,
                    minLines = 2,
                    maxLines = 5,
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            TextButton(enabled = input.isNotEmpty() && error == null, onClick = {
                val shared = runCatching { decodeBotShare(input) }.getOrNull()
                if (shared != null) onPreview(shared)
                else error = "格式或角色设定无效。请确认是完整的 ABU-BOT-1 文本，且模型 ID 有效。"
            }) { Text("预览角色") }
        },
    )
}
