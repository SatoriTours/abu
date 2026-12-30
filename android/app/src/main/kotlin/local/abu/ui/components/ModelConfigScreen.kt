package local.abu.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import local.abu.data.MODEL_CATALOG_LIMIT
import local.abu.data.MODEL_PROVIDER_LIMIT
import local.abu.data.ModelConfigProvider
import local.abu.data.ModelConfigEntry
import local.abu.data.ModelConfigError
import local.abu.data.modelConfigInputError
import local.abu.ui.model.ModelConfigEditor
import java.util.UUID

@Composable
internal fun ModelConfigAccess(editor: ModelConfigEditor, onOpen: () -> Unit) {
    val scope = rememberCoroutineScope()
    when {
        editor.config != null -> OutlinedButton(onClick = onOpen, modifier = Modifier.fillMaxWidth()) {
            Text("配置提供商")
        }
        editor.busy -> Text("正在读取全局模型设置…", style = MaterialTheme.typography.bodySmall)
        editor.error == ModelConfigError.UNAVAILABLE -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text(modelConfigErrorLabel(ModelConfigError.UNAVAILABLE), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { scope.launch { editor.load() } }) { Text("重试") }
        }
        else -> editor.error?.let { Text(modelConfigErrorLabel(it), style = MaterialTheme.typography.bodySmall) }
    }
}

internal fun modelConfigErrorLabel(error: ModelConfigError): String = when (error) {
    ModelConfigError.UNAUTHORIZED -> "登录已失效，请重新登录。"
    ModelConfigError.FORBIDDEN -> "全局模型设置由管理员管理。"
    ModelConfigError.UNSUPPORTED -> "此服务器版本尚不支持在客户端配置提供商。"
    ModelConfigError.KEY_REQUIRED -> "新增提供商、更换地址或首次配置时，请为该提供商输入 API Key。"
    ModelConfigError.INVALID -> "请检查提供商名称、HTTPS 地址、模型和 API Key。每个附加提供商至少需要一个模型，模型 ID 不能重复。"
    ModelConfigError.CONFLICT -> "模型设置已被更新。请重新读取后再编辑。"
    ModelConfigError.UNAVAILABLE -> "无法确认模型设置，请检查连接后重试。"
}

@Composable
internal fun ModelConfigScreen(editor: ModelConfigEditor, onBack: () -> Unit, onSaved: () -> Unit) {
    val original = editor.config ?: return
    val scope = rememberCoroutineScope()
    var edit by remember(original) { mutableStateOf(original) }
    var replacementKeys by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var providerId by remember { mutableStateOf("") }
    val provider = edit.providers.firstOrNull { it.id == providerId }
    val keySlot = provider?.id.orEmpty()
    val baseUrl = provider?.baseUrl ?: edit.baseUrl
    val catalog = provider?.catalog ?: edit.catalog
    val keyCanBeKept = if (provider == null) {
        original.keyConfigured && original.baseUrl == baseUrl.trim()
    } else {
        original.providers.any { it.id == provider.id && it.baseUrl == baseUrl.trim() && it.keyConfigured }
    }
    var inputError by remember { mutableStateOf<ModelConfigError?>(null) }
    var saved by remember { mutableStateOf(false) }
    var confirmSave by remember { mutableStateOf(false) }
    var confirmReload by remember { mutableStateOf(false) }
    var removeIndex by remember { mutableStateOf<Int?>(null) }
    var removeProvider by remember { mutableStateOf(false) }
    val conflict = editor.error == ModelConfigError.CONFLICT
    val editable = !editor.busy && !conflict
    val colors = MaterialTheme.colorScheme
    var financeOpen by remember { mutableStateOf(false) }
    var probe by remember(keySlot, baseUrl) { mutableStateOf("") }
    var probeStatus by remember(keySlot, baseUrl) { mutableStateOf("") }
    var candidates by remember(keySlot, baseUrl) { mutableStateOf(emptyList<String>()) }
    val testModel = if (provider == null) edit.model else catalog.firstOrNull()?.model.orEmpty()
    if (financeOpen) {
        ModelFinanceScreen(editor, original) { financeOpen = false }
        return
    }

    DisposableEffect(Unit) { onDispose { replacementKeys = emptyMap() } }
    fun close() {
        if (editor.busy) return
        replacementKeys = emptyMap()
        onBack()
    }
    fun updateProvider(value: ModelConfigProvider) {
        edit = edit.copy(providers = edit.providers.map { if (it.id == value.id) value else it })
    }
    fun updateCatalog(value: List<ModelConfigEntry>) {
        if (provider == null) edit = edit.copy(catalog = value)
        else updateProvider(provider.copy(catalog = value))
    }
    fun changeEntry(index: Int, entry: ModelConfigEntry) {
        updateCatalog(catalog.toMutableList().also { it[index] = entry })
    }
    BackHandler { close() }

    Column(Modifier.fillMaxSize().imePadding()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = ::close, enabled = !editor.busy) { Text("返回") }
            Text("模型设置", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            TextButton(enabled = !editor.busy, onClick = {
                inputError = null
                saved = false
                if (conflict) {
                    confirmReload = true
                } else {
                    val normalized = edit.copy(
                        baseUrl = edit.baseUrl.trim(),
                        providers = edit.providers.map { it.copy(baseUrl = it.baseUrl.trim()) },
                    )
                    inputError = modelConfigInputError(original, normalized, replacementKeys[""].orEmpty(), replacementKeys - "")
                    if (inputError == null) {
                        edit = normalized
                        confirmSave = true
                    }
                }
            }) { Text(if (conflict) "重新读取" else "保存") }
        }
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("保存会更新所有账号使用的模型设置，不会调用模型。", style = MaterialTheme.typography.bodySmall)
            val error = inputError ?: editor.error
            when {
                editor.busy -> Text("正在处理…", style = MaterialTheme.typography.bodySmall)
                error != null -> Text(modelConfigErrorLabel(error), color = colors.error)
                saved && edit == original && replacementKeys.isEmpty() -> Text("已保存模型设置。", color = colors.primary)
            }

            Text("提供商", style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(provider == null, { providerId = "" }, { Text("默认提供商") }, enabled = !editor.busy)
                edit.providers.forEach { item ->
                    key(item.id) {
                        FilterChip(
                            provider?.id == item.id,
                            { providerId = item.id },
                            { Text(item.name.ifBlank { "新提供商" }, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
                            enabled = !editor.busy,
                            modifier = Modifier.widthIn(max = 200.dp),
                        )
                    }
                }
                TextButton(enabled = editable && edit.providers.size < MODEL_PROVIDER_LIMIT, onClick = {
                    val new = ModelConfigProvider(UUID.randomUUID().toString(), "", "", false, emptyList())
                    edit = edit.copy(providers = edit.providers + new)
                    providerId = new.id
                }) { Text("添加提供商") }
            }
            key(keySlot) {
                if (provider == null) {
                    ConfigField("默认模型名称", edit.model, editable) { edit = edit.copy(model = it) }
                } else {
                    ConfigField("提供商名称", provider.name, editable) { updateProvider(provider.copy(name = it)) }
                }
                ConfigField("HTTPS 接口地址", baseUrl, editable) {
                    if (it.trim() != baseUrl.trim()) replacementKeys = replacementKeys - keySlot
                    if (provider == null) edit = edit.copy(baseUrl = it)
                    else updateProvider(provider.copy(baseUrl = it))
                }
            }
            OutlinedTextField(
                value = replacementKeys[keySlot].orEmpty(),
                onValueChange = {
                    if (it.isEmpty()) replacementKeys = replacementKeys - keySlot
                    else if (it.length <= 4096) replacementKeys = replacementKeys + (keySlot to it)
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = editable,
                label = { Text("API Key") },
                supportingText = {
                    Text(if (keyCanBeKept) {
                        "已配置。留空保留现有密钥。"
                    } else {
                        "请输入此接口地址的密钥。"
                    })
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
            )

            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(enabled = editable && baseUrl.isNotBlank() && testModel.isNotBlank(),
                    onClick = { probe = "test" }) { Text("测试未保存连接…") }
                TextButton(enabled = editable && baseUrl.isNotBlank(), onClick = { probe = "discover" }) { Text("拉取模型列表…") }
                TextButton(enabled = editable, onClick = { financeOpen = true }) { Text("费率与预算") }
            }
            if (probeStatus.isNotEmpty()) Text(probeStatus, style = MaterialTheme.typography.bodySmall)
            candidates.forEach { name ->
                val total = edit.catalog.size + edit.providers.sumOf { it.catalog.size }
                TextButton(enabled = editable && total < MODEL_CATALOG_LIMIT, onClick = {
                    updateCatalog(catalog + ModelConfigEntry(java.util.UUID.randomUUID().toString(), name.take(40), name, false))
                    candidates = candidates - name
                }) { Text("加入草稿 · $name") }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("模型目录", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                val totalModels = edit.catalog.size + edit.providers.sumOf { it.catalog.size }
                TextButton(enabled = editable && totalModels < MODEL_CATALOG_LIMIT, onClick = {
                    updateCatalog(catalog + ModelConfigEntry("", "", "", false))
                }) { Text("添加模型") }
            }
            if (provider != null && catalog.isEmpty()) {
                Text("此提供商至少需要一个模型。", style = MaterialTheme.typography.bodySmall)
            }
            key(keySlot) {
                catalog.forEachIndexed { index, entry ->
                    OutlinedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            ConfigField("模型 ID", entry.id, editable) { changeEntry(index, entry.copy(id = it)) }
                            ConfigField("显示名称", entry.name, editable) { changeEntry(index, entry.copy(name = it)) }
                            ConfigField("接口模型名称", entry.model, editable) { changeEntry(index, entry.copy(model = it)) }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("支持看图", Modifier.weight(1f))
                                Switch(entry.vision, { changeEntry(index, entry.copy(vision = it)) }, enabled = editable)
                                TextButton(enabled = editable, onClick = { removeIndex = index }) {
                                    Text("移除", color = if (editable) colors.error else colors.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
            if (provider != null) {
                TextButton(enabled = editable, onClick = { removeProvider = true }) {
                    Text("删除提供商", color = if (editable) colors.error else colors.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }

    if (probe.isNotEmpty()) {
        val operation = probe
        val message = if (operation == "test") {
            "目标 $baseUrl\n模型 $testModel\n发送 API Key 与固定测试问题 Reply with the single word OK. 输出上限 16 令牌，可能计费。配置草稿继续保留在当前页面。"
        } else {
            "目标 $baseUrl\n携带 API Key 请求模型目录。目录请求不发送提示词，费用以提供商政策为准。可从结果选择模型加入草稿。"
        }
        ModelConfigConfirmation("确认连接操作", message, "确认请求", {
            probe = ""
            val key = replacementKeys[keySlot].orEmpty()
            scope.launch {
                val result = editor.probe(original.revision, keySlot, baseUrl.trim(), testModel, key, operation)
                if (result != null) {
                    candidates = result
                    probeStatus = if (operation == "test") "连接测试成功" else "已读取 ${result.size} 项模型"
                }
            }
        }, { probe = "" })
    }
    if (confirmSave) {
        val currentModels = edit.catalog + edit.providers.flatMap { it.catalog }
        val previousModels = original.catalog + original.providers.flatMap { it.catalog }
        val removedModels = previousModels.any { previous -> currentModels.none { it.id == previous.id } }
        val impact = "所有账号将使用更新后的模型设置。" +
            if (removedModels) "\n使用已移除或修改的模型 ID 的会话将无法继续调用该模型。" else ""
        ModelConfigConfirmation("保存模型设置？", impact, "确认保存", {
            confirmSave = false
            val confirmed = edit
            val keys = replacementKeys
            replacementKeys = emptyMap()
            scope.launch {
                if (editor.save(confirmed, keys[""].orEmpty(), keys - "")) {
                    saved = true
                    onSaved()
                }
            }
        }, { confirmSave = false })
    }
    if (confirmReload) {
        ModelConfigConfirmation("重新读取配置？", "成功读取后将替换此页未保存的修改。", "重新读取", {
            confirmReload = false
            replacementKeys = emptyMap()
            scope.launch { editor.load() }
        }, { confirmReload = false })
    }
    removeIndex?.let { index ->
        ModelConfigConfirmation("移除可选模型？", "保存后，所有账号将无法继续使用目录中的此模型。", "移除", {
            updateCatalog(catalog.toMutableList().also { it.removeAt(index) })
            removeIndex = null
        }, { removeIndex = null })
    }
    if (removeProvider && provider != null) {
        ModelConfigConfirmation("删除提供商？", "保存后将移除此提供商、密钥和它的模型目录。", "删除", {
            edit = edit.copy(providers = edit.providers.filterNot { it.id == provider.id })
            replacementKeys = replacementKeys - provider.id
            providerId = ""
            removeProvider = false
        }, { removeProvider = false })
    }
}

@Composable
private fun ConfigField(label: String, value: String, enabled: Boolean, change: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { if (it.length <= 2048) change(it) },
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
        label = { Text(label) },
        singleLine = true,
    )
}

@Composable
private fun ModelConfigConfirmation(
    title: String, message: String, action: String, onConfirm: () -> Unit, onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(action) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
