package local.abu.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import local.abu.data.ChatClient
import local.abu.data.ChatException
import local.abu.data.chatPrompts
import local.abu.data.writeChatPrompt
import java.util.UUID

@Composable
internal fun ChatPromptDialog(client: ChatClient, token: String, insert: (String) -> Unit, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var prompts by remember { mutableStateOf(emptyList<JsonObject>()) }
    var current by remember { mutableStateOf<JsonObject?>(null) }
    var name by remember { mutableStateOf("") }
    var text by remember { mutableStateOf("") }
    var id by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(true) }
    var deleting by remember { mutableStateOf(false) }
    suspend fun refresh() {
        prompts = client.chatPrompts(token)
    }
    fun save(delete: Boolean) {
        val item = current
        busy = true
        scope.launch {
            try {
                client.writeChatPrompt(token, id, name.trim(), text, item?.number("revision") ?: 0, delete)
                refresh()
                id = ""; current = null; deleting = false; error = ""
            } catch (e: CancellationException) { throw e }
            catch (e: ChatException) { error = e.message.orEmpty() }
            finally { busy = false }
        }
    }
    LaunchedEffect(client, token) {
        try { refresh() }
        catch (e: ChatException) { error = e.message.orEmpty() }
        finally { busy = false }
    }
    AlertDialog(onDismissRequest = close, title = { Text("常用提示词与快捷指令") }, text = {
        LazyColumn(Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            item {
                Text("选择后填入草稿，可编辑后手动发送。")
                if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
            }
            if (id.isEmpty()) {
                item { TextButton(enabled = !busy, onClick = { id = UUID.randomUUID().toString(); name = ""; text = "" }) { Text("新建提示词") } }
                items(prompts, key = { it.value("id") }) { row ->
                    Text(row.value("name"), style = MaterialTheme.typography.labelLarge)
                    Row {
                        TextButton(enabled = !busy, onClick = { insert(row.value("text")); close() }) { Text("填入草稿") }
                        TextButton(enabled = !busy, onClick = {
                            current = row; id = row.value("id"); name = row.value("name"); text = row.value("text")
                        }) { Text("编辑") }
                    }
                }
            } else {
                item {
                    OutlinedTextField(name, { name = it.take(60) }, label = { Text("名称") }, enabled = !busy)
                    OutlinedTextField(text, { text = it.take(4000) }, label = { Text("填入草稿的正文") }, enabled = !busy)
                    if (deleting) Text("删除「${current?.value("name")}」？既有草稿保留。")
                    if (deleting) TextButton(enabled = !busy, onClick = { save(true) }) { Text("确认删除") }
                    else {
                        TextButton(enabled = !busy && name.isNotBlank() && text.isNotBlank(), onClick = { save(false) }) { Text("保存") }
                        if (current != null) TextButton(enabled = !busy, onClick = { deleting = true }) { Text("删除…") }
                    }
                    TextButton(enabled = !busy, onClick = { id = ""; current = null; deleting = false }) { Text("返回列表") }
                }
            }
        }
    }, confirmButton = { TextButton(onClick = close) { Text("关闭") } })
}
