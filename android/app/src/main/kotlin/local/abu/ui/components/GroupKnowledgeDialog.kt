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
import kotlinx.serialization.json.JsonObject
import local.abu.data.GroupBotInfo
import local.abu.data.GroupPage
import local.abu.data.GroupRequestException
import local.abu.data.GroupsClient
import java.util.UUID

@Composable
internal fun GroupKnowledgeDialog(client: GroupsClient, token: String, room: GroupPage, onSent: () -> Unit, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var question by remember(room.id) { mutableStateOf("") }
    var hits by remember(room.id) { mutableStateOf(emptyList<JsonObject>()) }
    var selected by remember(room.id) { mutableStateOf(emptyList<String>()) }
    var target by remember(room.id) { mutableStateOf<GroupBotInfo?>(null) }
    var receipt by remember(room.id) { mutableStateOf<JsonObject?>(null) }
    var requestId by remember(room.id) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var attempted by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    fun run(action: suspend () -> Unit) {
        busy = true
        error = ""
        scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: GroupRequestException) {
                if (e.code == "group_knowledge_limit") {
                    receipt = null
                    error = "所选群知识原文超过 48 KiB，请减少文件或缩小问题范围。"
                } else if (e.status in listOf(401,403,404,409)) {
                    receipt = null; hits = emptyList(); selected = emptyList(); target = null
                    error = "群权限、可用资料或模型已变化。请刷新群聊后重新检索。"
                } else error = "未能确认群知识库操作。"
            } catch (_: Exception) { error = "请求未确认。已确认的发送可使用原回执核对。" }
            finally { busy = false }
        }
    }
    AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text("群知识库") }, text = {
        LazyColumn(Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item { Text("只检索本群已发布、仍可使用的文字附件。检索和预览无需模型。") }
            if (error.isNotEmpty()) item { Text(error, color = MaterialTheme.colorScheme.error) }
            val review = receipt
            if (review == null) {
                item {
                    OutlinedTextField(question, { question = it.take(120); hits = emptyList(); selected = emptyList() },
                        label = { Text("按问题检索原文") }, enabled = !busy)
                    TextButton(enabled = !busy && question.isNotBlank(), onClick = { run {
                        selected = emptyList(); target = null
                        hits = client.searchKnowledge(token, room.id, question.trim())
                        if (hits.isEmpty()) error = "当前群范围未找到相关原文。"
                    } }) { Text("检索") }
                }
                items(hits) { hit ->
                    val id = hit.value("documentId")
                    FilterChip(selected = id in selected, enabled = !busy && (id in selected || selected.size < 4),
                        onClick = { selected = if (id in selected) selected - id else selected + id }, label = { Text(hit.value("name")) })
                    Text(knowledgeCitation(hit))
                    Text(hit.value("excerpt"))
                }
                if (selected.isNotEmpty()) items(room.bots.filter { it.available && it.destination.isNotEmpty() && it.limit != "paused" }) { bot ->
                    FilterChip(selected = target == bot, enabled = !busy,
                        onClick = { target = bot }, label = { Text(bot.name + " · " + bot.modelLabel) })
                }
            } else {
                item {
                    Text("目标 · ${review.value("bot")} · ${review.value("model")}")
                    Text("发送下列原文、问题和目标角色的群职责。不会发送历史或私库。确认后调用一次，可能计费。")
                    Text(review.value("question"))
                }
                items(review.rows("hits")) { hit -> Text(knowledgeCitation(hit)); Text(hit.value("excerpt")) }
            }
        }
    }, confirmButton = {
        val bot = target
        if (bot != null) TextButton(enabled = !busy && selected.isNotEmpty(), onClick = { run {
            val confirmation = receipt?.value("confirm")
            if (confirmation == null) {
                requestId = UUID.randomUUID().toString()
                attempted = false
                receipt = client.askKnowledge(token, room.id, requestId, question.trim(), selected, bot)
            } else {
                attempted = true
                client.askKnowledge(token, room.id, requestId, question.trim(), selected, bot, confirmation)
                onSent()
            }
        } }) { Text(if (receipt == null) "预览所选范围" else if (attempted) "按原回执核对" else "确认提问") }
    }, dismissButton = { TextButton(onClick = close, enabled = !busy) { Text("取消") } })
}

private fun knowledgeCitation(hit: JsonObject) =
    hit.value("name") + (hit.number("page")?.let { " · 第 ${it} 页" } ?: " · 段 ${hit.value("segment")}") +
        if (hit.value("ocr") == "true") " · OCR" else ""
