package local.abu.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.util.UUID
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import local.abu.data.*

internal fun JsonObject.number(name: String): Long? = this[name]?.jsonPrimitive?.longOrNull
internal fun JsonObject.value(name: String): String = this[name]?.jsonPrimitive?.contentOrNull.orEmpty()
internal fun JsonObject.rows(name: String): List<JsonObject> = this[name]?.jsonArray?.map { it.jsonObject }.orEmpty()
internal fun money(value: Long?): String = value?.let { BigDecimal.valueOf(it, 6).stripTrailingZeros().toPlainString() }.orEmpty()
internal fun moneyInput(value: String): Long? = runCatching {
    BigDecimal(value).movePointRight(6).longValueExact().takeIf { it >= 0 }
}.getOrNull()

@Composable
internal fun ModelUsageDialog(
    client: ChatClient, token: String, bot: String, session: String, close: () -> Unit,
) {
    var payload by remember { mutableStateOf<JsonObject?>(null) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(client, token, bot, session) {
        try { payload = client.modelUsage(token, bot, session) }
        catch (e: ChatException) { error = e.message.orEmpty() }
    }
    AlertDialog(onDismissRequest = close, title = { Text("模型用量") }, text = {
        LazyColumn(Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val data = payload
            if (data == null) item { Text(error.ifEmpty { "正在读取…" }) }
            else {
                item {
                    Text("UTC 本月 · 本账号 · 按调用开始时间")
                    if (data["dailyExceeded"]?.jsonPrimitive?.booleanOrNull == true) Text("全家今日已知估算费用超预算")
                    if (data["monthlyExceeded"]?.jsonPrimitive?.booleanOrNull == true) Text("全家本月已知估算费用超预算")
                }
                data["context"]?.jsonObject?.let { context ->
                    item {
                        val source = when (context.value("source")) {
                            "provider" -> "提供商用量"
                            "estimated" -> "按字符估算"
                            else -> "图片令牌未知"
                        }
                        val used = if (context.value("source") == "unavailable") "未知" else context.value("used")
                        Text("最近一轮 · ${context.value("model")}\n已用 $used · 剩余 ${context.value("remaining").ifEmpty { "未知" }}\n$source")
                    }
                }
                if (data.rows("rows").isEmpty()) item { Text("本月暂无模型调用") }
                items(data.rows("rows")) { row ->
                    Text(listOf(row.value("model"), row.value("role"), row.value("group"), row.value("purpose"), row.value("state"))
                        .filter { it.isNotEmpty() }.joinToString(" · "), style = MaterialTheme.typography.labelLarge)
                    Text("${row.value("calls")} 次 · 输入 ${row.value("input")} · 输出 ${row.value("output")}")
                    val unknown = row.number("unknown") ?: 0
                    val known = (row.number("calls") ?: 0) > unknown
                    Text((if (known) "已知估算 ${money(row.number("micros"))} ${row.value("currency")}" else "费用未知") +
                        if (unknown > 0) " · $unknown 次缺计费数据" else "")
                }
                if (data["truncated"]?.jsonPrimitive?.booleanOrNull == true) item { Text("仅展示前 500 项汇总") }
            }
        }
    }, confirmButton = { TextButton(onClick = close) { Text("关闭") } })
}

@Composable
internal fun RoleInferenceDialog(client: ChatClient, token: String, bot: String, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var temperature by remember { mutableStateOf("") }
    var output by remember { mutableStateOf("") }
    var reasoning by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(true) }
    var loaded by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(client, token, bot) {
        try {
            val data = client.roleInference(token, bot)
            temperature = data.value("temperature")
            output = data.value("maxOutput")
            reasoning = data.value("reasoning")
            loaded = true
        } catch (e: ChatException) { error = e.message.orEmpty() } finally { busy = false }
    }
    AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text("角色推理参数") }, text = {
        Column {
            Text("留空沿用模型原设置。温度和推理强度随目录的兼容性设置生效。")
            OutlinedTextField(temperature, { temperature = it.take(12) }, label = { Text("温度 0–2") }, enabled = !busy)
            OutlinedTextField(output, { output = it.take(5) }, label = { Text("最大输出令牌 1–32768") }, enabled = !busy)
            OutlinedTextField(reasoning, { reasoning = it.take(8) }, label = { Text("推理强度 low / medium / high") }, enabled = !busy)
            if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
        }
    }, confirmButton = {
        TextButton(enabled = loaded && !busy, onClick = {
            val t = temperature.toDoubleOrNull()
            val n = output.toIntOrNull()
            if (temperature.isNotEmpty() && (t == null || t !in 0.0..2.0) ||
                output.isNotEmpty() && (n == null || n !in 1..32768) || reasoning !in setOf("", "low", "medium", "high")) {
                error = "请检查温度、输出上限和推理强度"
                return@TextButton
            }
            busy = true
            scope.launch {
                try {
                    client.roleInference(token, bot, buildJsonObject {
                        t?.let { put("temperature", it) }
                        n?.let { put("maxOutput", it) }
                        if (reasoning.isNotEmpty()) put("reasoning", reasoning)
                    })
                    close()
                } catch (e: ChatException) { error = e.message.orEmpty() } finally { busy = false }
            }
        }) { Text("保存") }
    }, dismissButton = { TextButton(onClick = close, enabled = !busy) { Text("取消") } })
}

@Composable
internal fun ModelComparisonDialog(client: ChatClient, token: String, bot: String, session: String,
    catalog: List<RoleModel>, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var question by remember { mutableStateOf("") }
    var choices by remember { mutableStateOf(emptyList<RoleModel>()) }
    var preview by remember { mutableStateOf(false) }
    var id by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<JsonObject?>(null) }
    var error by remember { mutableStateOf("") }
    val resultState = result?.value("state").orEmpty()
    val received = resultState == "completed" || resultState == "interrupted"
    val title = when {
        busy || resultState == "running" -> "正在对比"
        result != null -> "对比结果"
        preview -> "确认对比"
        else -> "多模型对比"
    }
    AlertDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold) },
        text = {
            LazyColumn(
                Modifier.fillMaxWidth().heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(if (result != null) 10.dp else 8.dp),
            ) {
                val out = result
                if (busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                if (out != null) itemsIndexed(out.rows("results")) { index, row ->
                    val state = row.value("state")
                    val answer = row.value("text")
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surface,
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Surface(
                                    modifier = Modifier.defaultMinSize(minWidth = 22.dp, minHeight = 22.dp),
                                    shape = RoundedCornerShape(50),
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                ) {
                                    Box(
                                        Modifier.padding(horizontal = 5.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            "${index + 1}",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        )
                                    }
                                }
                                Text(
                                    row.value("model"),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (answer.isNotEmpty()) Text(
                                answer,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            ) else Text(
                                when (state) {
                                    "failed" -> "此模型调用失败"
                                    "cancelled" -> "已取消"
                                    "unknown" -> "结果未确认"
                                    else -> "等待结果"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = if (state == "failed") MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else if (preview) {
                    item {
                        Text(
                            "每个选定模型各收到下方问题一次，可能分别计费。发送范围仅限此问题。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    item { Text(choices.joinToString("、") { it.name } + "\n\n" + question) }
                } else {
                    item {
                        OutlinedTextField(
                            question,
                            { question = it.take(4000) },
                            label = { Text("要比较的问题") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    items(catalog.filter { it.destinationId.isNotEmpty() }, key = { it.id }) { row ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(row in choices, { checked ->
                                choices = if (checked && choices.size < 4) choices + row else if (!checked) choices - row else choices
                            })
                            Text(row.name, modifier = Modifier.weight(1f))
                        }
                    }
                }
                if (error.isNotEmpty()) item { Text(error, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            if (received) {
                Button(onClick = close) { Text("完成") }
            } else {
                TextButton(enabled = !busy && (preview || choices.size in 2..4 && question.isNotBlank()), onClick = {
                    if (!preview) { id = UUID.randomUUID().toString(); preview = true }
                    else {
                        error = ""
                        busy = true
                        scope.launch {
                            try { result = client.compareModels(token, bot, session, id, question, choices) }
                            catch (e: ChatException) { error = e.message.orEmpty() }
                            finally { busy = false }
                        }
                    }
                }) { Text(when { result != null -> "核对结果"; preview -> "确认调用"; else -> "预览" }) }
            }
        },
        dismissButton = if (received) null else {
            { TextButton(onClick = close, enabled = !busy) { Text("返回") } }
        },
    )
}
