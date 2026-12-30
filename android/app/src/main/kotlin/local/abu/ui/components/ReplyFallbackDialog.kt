package local.abu.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import local.abu.data.ChatClient
import local.abu.data.ChatException
import local.abu.data.ChatMessage
import local.abu.data.ReplyFallbackChoices
import local.abu.data.ReplyFallbackPreview
import local.abu.data.RoleModel
import java.util.UUID

@Composable
internal fun ReplyFallbackDialog(
    client: ChatClient, token: String, message: ChatMessage, revision: String,
    unauthorized: (Exception) -> Boolean, close: () -> Unit, confirm: (ReplyFallbackPreview) -> Unit,
) {
    val run = remember(message, revision) { UUID.randomUUID().toString() }
    var choices by remember(run) { mutableStateOf<ReplyFallbackChoices?>(null) }
    var target by remember(run) { mutableStateOf<RoleModel?>(null) }
    var preview by remember(run) { mutableStateOf<ReplyFallbackPreview?>(null) }
    var error by remember(run) { mutableStateOf("") }
    LaunchedEffect(run, target) {
        error = ""
        preview = null
        try {
            val selected = target
            if (selected != null) preview = client.previewFallback(token, message, run, revision, selected)
            else if (choices == null) choices = client.fallbackChoices(token, message, run, revision)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!unauthorized(e)) error = (e as? ChatException)?.message ?: "无法读取备用模型，请刷新后再试"
        }
    }
    AlertDialog(onDismissRequest = close, title = { Text("用备用模型重试") }, text = {
        LazyColumn(Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val staged = preview
            val available = choices
            when {
                error.isNotEmpty() -> item { Text(error, color = MaterialTheme.colorScheme.error) }
                staged != null -> item {
                    Text("原失败模型 · ${staged.original}")
                    Text("本次目标 · ${staged.target.name}（${staged.model} · ${if (staged.target.vision) "图文" else "文字"}）")
                    Text("仅发送下方问题。历史、角色说明、记忆、引用和材料均不发送。会话模型保留原设置。")
                    Text("确认后调用一次，可能再次计费。总费用待实际用量结算。")
                    Text(staged.question)
                }
                target != null || available == null -> item { Text("正在核对备用模型…") }
                else -> {
                    item { Text("原失败模型 · ${available.original}") }
                    if (available.options.isEmpty()) item { Text("当前目录没有其他可用模型。") }
                    items(available.options, key = { it.id }) { option ->
                        TextButton(onClick = { error = ""; preview = null; target = option }) { Text(option.name) }
                    }
                }
            }
        }
    }, confirmButton = {
        preview?.let { staged ->
            TextButton(onClick = { preview = null; confirm(staged) }) { Text("确认重试一次") }
        }
    }, dismissButton = {
        if (target != null) TextButton(onClick = { preview = null; target = null }) { Text("返回选模型") }
        TextButton(onClick = close) { Text("取消") }
    })
}
