package local.abu.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import local.abu.data.ModelConfig
import local.abu.ui.model.ModelConfigEditor

private data class RateEdit(
    val input: String = "", val output: String = "", val capacity: String = "",
    val stream: Boolean = false, val temperature: Boolean = false,
    val reasoning: Boolean = false, val completionTokens: Boolean = false,
)

@Composable
internal fun ModelFinanceScreen(editor: ModelConfigEditor, config: ModelConfig, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var revision by remember { mutableStateOf("") }
    var currency by remember { mutableStateOf("") }
    var daily by remember { mutableStateOf("") }
    var monthly by remember { mutableStateOf("") }
    var rates by remember { mutableStateOf(emptyMap<String, RateEdit>()) }
    var usage by remember { mutableStateOf<JsonObject?>(null) }
    var error by remember { mutableStateOf("") }
    var saved by remember { mutableStateOf(false) }
    val models = listOf("" to "服务默认模型") + (config.catalog + config.providers.flatMap { it.catalog }).map { it.id to it.name }
    fun boolean(row: JsonObject, field: String) = row[field]?.jsonPrimitive?.booleanOrNull == true
    fun apply(data: JsonObject) {
        revision = data.value("revision")
        currency = data.value("currency")
        daily = money(data.number("daily"))
        monthly = money(data.number("monthly"))
        rates = data.rows("rates").associate { row ->
            row.value("modelId") to RateEdit(money(row.number("input")), money(row.number("output")),
                row.number("context")?.takeIf { it != 0L }?.toString().orEmpty(), boolean(row, "streamUsage"),
                boolean(row, "temperature"), boolean(row, "reasoning"), boolean(row, "completionTokens"))
        }
    }
    suspend fun load() {
        editor.finance()?.let { apply(it); usage = editor.financeUsage() }
    }
    LaunchedEffect(editor) { load() }
    BackHandler(enabled = !editor.busy) { close() }
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row {
            TextButton(enabled = !editor.busy, onClick = close) { Text("返回") }
            TextButton(enabled = !editor.busy, onClick = { scope.launch { load() } }) { Text("重新读取") }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("模型费率与预算", style = MaterialTheme.typography.titleLarge)
            Text("全家账号合计，按调用开始时间（UTC）计入日/月。超限提醒，费用为已知用量的估算。")
            usage?.let { totals ->
                for ((name, key) in listOf("今日" to "daily", "本月" to "monthly")) {
                    val item = totals[key]?.jsonObject ?: continue
                    Text("$name ${money(item.number("used"))} ${totals.value("currency")} · ${item.value("unknown")} 次费用未知" +
                        if (boolean(item, "exceeded")) " · 超预算" else "")
                }
            }
            if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
            else if (saved) Text("已保存，费率适用于之后的调用")
            else editor.error?.let { Text(modelConfigErrorLabel(it), color = MaterialTheme.colorScheme.error) }
            OutlinedTextField(currency, { currency = it.uppercase().take(3) }, label = { Text("币种代码") }, enabled = !editor.busy)
            OutlinedTextField(daily, { daily = it.take(18) }, label = { Text("每日预算 · 0 为关闭") }, enabled = !editor.busy)
            OutlinedTextField(monthly, { monthly = it.take(18) }, label = { Text("每月预算 · 0 为关闭") }, enabled = !editor.busy)
            for ((id, name) in models) {
                val row = rates[id] ?: RateEdit()
                fun update(edit: RateEdit) { rates = rates + (id to edit) }
                HorizontalDivider()
                Text(name, style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(row.input, { update(row.copy(input = it.take(18))) }, label = { Text("每百万输入令牌单价") }, enabled = !editor.busy)
                OutlinedTextField(row.output, { update(row.copy(output = it.take(18))) }, label = { Text("每百万输出令牌单价") }, enabled = !editor.busy)
                OutlinedTextField(row.capacity, { update(row.copy(capacity = it.take(8))) }, label = { Text("上下文容量（令牌）") }, enabled = !editor.busy)
                Text("两项单价留空表示费用未知。能力开关请根据提供商接口设置。")
                Row { Checkbox(row.stream, { update(row.copy(stream = it)) }, enabled = !editor.busy); Text("请求 SSE 末帧用量") }
                Row { Checkbox(row.temperature, { update(row.copy(temperature = it)) }, enabled = !editor.busy); Text("接受温度参数") }
                Row { Checkbox(row.reasoning, { update(row.copy(reasoning = it)) }, enabled = !editor.busy); Text("接受推理强度参数") }
                Row { Checkbox(row.completionTokens, { update(row.copy(completionTokens = it)) }, enabled = !editor.busy); Text("使用 max_completion_tokens") }
            }
        }
        Button(enabled = !editor.busy && revision.isNotEmpty(), onClick = {
            val day = moneyInput(daily)
            val month = moneyInput(monthly)
            if (day == null || month == null || !currency.matches(Regex("[A-Z]{3}")) ||
                rates.values.any {
                    (it.input.isNotBlank() || it.output.isNotBlank()) && (moneyInput(it.input) == null || moneyInput(it.output) == null) ||
                        it.capacity.isNotBlank() && it.capacity.toIntOrNull() !in 1..10000000
                }) {
                error = "请检查币种、预算、容量与成对的输入输出单价。"
                return@Button
            }
            val draft = buildJsonObject {
                put("revision", revision); put("currency", currency); put("daily", day); put("monthly", month)
                putJsonArray("rates") { models.filter { rates[it.first] != null && rates[it.first] != RateEdit() }.forEach { (id, _) ->
                    val row = rates.getValue(id)
                    addJsonObject {
                        put("modelId", id)
                        moneyInput(row.input)?.let { put("input", it) }
                        moneyInput(row.output)?.let { put("output", it) }
                        put("context", row.capacity.toIntOrNull() ?: 0)
                        put("streamUsage", row.stream); put("temperature", row.temperature)
                        put("reasoning", row.reasoning); put("completionTokens", row.completionTokens)
                    }
                } }
            }
            error = ""
            saved = false
            scope.launch {
                editor.finance(draft)?.let { apply(it); saved = true; usage = editor.financeUsage() }
            }
        }) { Text("保存费率与预算") }
    }
}
