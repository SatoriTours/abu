package local.abu.ui.components

import android.webkit.WebView
import android.widget.FrameLayout
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import local.abu.R
import local.abu.data.GeneratedAppsException
import local.abu.data.parseGeneratedDocument
import local.abu.miniapps.GeneratedOpenPage
import local.abu.miniapps.GeneratedPageHost
import local.abu.miniapps.GeneratedWebView
import local.abu.ui.model.GeneratedRoute
import local.abu.ui.model.GeneratedUiState
import local.abu.ui.model.PublicationIntent
import local.abu.ui.theme.LocalAbuDark

@Composable
internal fun GeneratedPageScreen(
    state: GeneratedUiState, route: GeneratedRoute.View, scope: CoroutineScope, back: () -> Unit,
) {
    val model = state.page?.takeIf {
        it.page.bundle.manifest.appId == route.appId && (it.page.bundle.manifest.version == 0) == (route.previewJob != null)
    }
    val page = model?.page
    val dark = LocalAbuDark.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateAsState()
    var installedTheme by remember(page) { mutableStateOf(dark) }
    var host by remember(page) { mutableStateOf<GeneratedWebView?>(null) }
    var intent by remember(page) { mutableStateOf<PublicationIntent.Publish?>(null) }
    var reviewingPending by remember(page) { mutableStateOf(false) }
    var editingOffline by remember(page) { mutableStateOf(false) }
    var confirmingSync by remember(page) { mutableStateOf(false) }
    var resolvingConflict by remember(page) { mutableStateOf(false) }
    var message by remember(page) { mutableStateOf<String?>(null) }

    // A remount changes busy/page. Only dispatch from their observer; a key change must not cancel the reopen.
    val desiredDark by rememberUpdatedState(dark)
    val reviewingInstall by rememberUpdatedState(intent != null)
    LaunchedEffect(dark, installedTheme, model, state.busy, intent) {
        if (model != null && dark != installedTheme && !state.busy && model.approval == null &&
            model.pending == null && intent == null) {
            val target = dark
            state.requestTheme(scope, route, model.page) { desiredDark == target && !reviewingInstall }
        }
    }

    DisposableEffect(host, lifecycle, page) {
        val view = host
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> view?.onResume()
                Lifecycle.Event.ON_PAUSE -> {
                    view?.onPause()
                    intent = null
                    confirmingSync = false
                    resolvingConflict = false
                    if (page != null) state.page?.approval?.let { state.dismiss(page, it) }
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    val approval = model?.approval
    LaunchedEffect(approval, lifecycleState) {
        if (approval != null && page != null) {
            if (!lifecycleState.isAtLeast(Lifecycle.State.RESUMED)) {
                state.dismiss(page, approval)
            } else {
                val now = System.nanoTime() / 1_000_000
                delay((approval.expires - now).coerceAtLeast(0))
                state.dismiss(page, approval)
                message = "确认已超时。请在页面重新提出变更。"
            }
        }
    }
    if (approval != null && page != null && lifecycleState.isAtLeast(Lifecycle.State.RESUMED)) {
        GeneratedReviewDialog(
            title = if (approval.offline) "确认保存为本机离线草稿？" else "确认保存数据？",
            appName = route.title,
            revision = approval.update.baseRevision,
            old = approval.prior.document, next = approval.update.document,
            confirmLabel = if (approval.offline) "保存到本机草稿" else "确认保存",
            note = if (approval.offline) "当前处于离线状态：确认后仅保存到本机草稿，不会立即写入后台，联网后需再次确认同步。" else null,
            onConfirm = { scope.launch { state.confirm(page, approval) } },
            onDismiss = { state.dismiss(page, approval) },
            enabled = !state.busy,
        )
    }
    if (editingOffline && model != null && page != null && model.canEditOffline) {
        GeneratedOfflineEditorDialog(
            appName = route.title,
            baseRevision = model.offlineDraft?.baseSnapshot?.revision ?: model.confirmed?.snapshot?.revision ?: 0L,
            initial = model.workingDocument,
            enabled = !state.busy,
            onSave = { edited ->
                editingOffline = false
                scope.launch { state.saveOfflineDraft(page, edited) }
            },
            onDismiss = { editingOffline = false },
        )
    }
    if (confirmingSync && model != null && page != null && model.online &&
        model.offlineDraft != null && !model.hasOfflineConflict && model.pending == null &&
        lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    ) {
        val draft = model.offlineDraft
        GeneratedReviewDialog(
            title = "确认同步本机草稿？",
            appName = route.title,
            revision = model.confirmed?.snapshot?.revision ?: draft.baseSnapshot.revision,
            old = model.confirmed?.snapshot?.document,
            next = draft.document,
            confirmLabel = "确认同步到后台",
            note = "服务端修订未变化（修订 ${draft.baseSnapshot.revision}）。确认后将本机离线草稿（共 ${draft.editCount} 次修改）写入后台。",
            onConfirm = {
                confirmingSync = false
                scope.launch { state.syncOfflineDraft(page) }
            },
            onDismiss = { confirmingSync = false },
            enabled = !state.busy,
        )
    }
    val candidateDoc = model?.conflictCandidateDocument
    if (resolvingConflict && model != null && page != null && model.canResolveConflict &&
        model.confirmed != null && candidateDoc != null &&
        lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    ) {
        val baseSnap = model.conflictBaseSnapshot
        GeneratedConflictDialog(
            appName = route.title,
            baseRevision = baseSnap?.revision,
            baseDocument = baseSnap?.document,
            submittedBaseRevision = model.pending?.takeIf { it.conflict }?.update?.baseRevision,
            remoteRevision = model.confirmed.snapshot.revision,
            remoteDocument = model.confirmed.snapshot.document,
            localDocument = candidateDoc,
            editCount = model.conflictEditCount,
            enabled = !state.busy,
            onKeepRemote = {
                resolvingConflict = false
                scope.launch { state.resolveConflictKeepRemote(page) }
            },
            onKeepLocal = {
                resolvingConflict = false
                scope.launch { state.resolveConflictSubmit(page, candidateDoc) }
            },
            onSaveMerged = { merged ->
                resolvingConflict = false
                scope.launch { state.resolveConflictSubmit(page, merged) }
            },
            onDismiss = { resolvingConflict = false },
        )
    }
    if (reviewingPending && model?.pending != null && page != null) {
        val pending = model.pending
        GeneratedReviewDialog(
            title = "核对未确认写入",
            appName = route.title,
            revision = pending.update.baseRevision,
            old = model.confirmed?.snapshot?.document,
            next = pending.update.document,
            confirmLabel = if (pending.conflict) "放弃原提交" else "重试原提交",
            onConfirm = {
                reviewingPending = false
                scope.launch { if (pending.conflict) state.discard(page) else state.retryData(page) }
            },
            onDismiss = { reviewingPending = false },
            enabled = !state.busy && state.retryGate.allows(page) && model.online,
        )
    }
    intent?.let { bound ->
        AlertDialog(
            onDismissRequest = { intent = null },
            title = { Text("确认安装并启用？") },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(route.title)
                Text(if (bound.version == 0) "首次安装；不会改变数据。" else "从资源 v${bound.version} 更新；不改变数据。")
                Text("预期激活修订：${bound.revision}")
                Text("已预览资源校验指纹：${bound.hash}")
                Text("仅安装此预览对应的版本。生成页面仍是不可信内容。")
            } },
            confirmButton = { TextButton(onClick = {
                intent = null
                scope.launch { state.publish(bound) }
            }, enabled = !state.busy) { Text("确认安装") } },
            dismissButton = { TextButton(onClick = { intent = null }) { Text("取消") } },
        )
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = back, enabled = state.canGoBack) {
                Icon(painterResource(R.drawable.ic_arrow_back), "返回")
            }
            Column(Modifier.weight(1f)) {
                Text(route.title, style = MaterialTheme.typography.titleMedium, maxLines = 2,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                Text(if (route.previewJob != null) "草稿预览 · 无生产数据"
                    else page?.let { "资源 v${it.bundle.manifest.version}" }.orEmpty(),
                    style = MaterialTheme.typography.labelMedium)
            }
            if (route.previewJob == null && page != null && !state.offlineOnly) {
                TextButton(onClick = { scope.launch { state.refreshData() } }, enabled = !state.busy) { Text("刷新数据") }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        if (model?.confirmed != null) {
            val stamp = model.confirmed
            val draft = model.offlineDraft
            val baseSnap = model.conflictBaseSnapshot
            val statusLine = when {
                state.offlineOnly && model.pending != null ->
                    "离线恢复模式（无法实时核验账号撤权）· 存在未确认或冲突中的提交（已持久保留），请返回恢复页重试连接成功后再到正常入口处理"
                state.offlineOnly && draft != null ->
                    "离线恢复模式（无法实时核验账号撤权）· 本机草稿（未同步，基于修订 ${draft.baseSnapshot.revision}，${draft.editCount} 次修改）；返回恢复页重试连接成功后再同步"
                state.offlineOnly ->
                    "离线恢复模式（无法实时核验账号撤权）· 已确认修订 ${stamp.snapshot.revision} · 仅可查看或继续编辑本机草稿，返回恢复页重试连接成功后再同步"
                model.online && model.hasOfflineConflict && draft != null ->
                    "在线 · 同步冲突：本机草稿基于修订 ${draft.baseSnapshot.revision}（${draft.editCount} 次修改），服务端已更新至修订 ${stamp.snapshot.revision}"
                model.online && model.hasPendingConflict -> {
                    val baseNote = baseSnap?.let { "原基准修订 ${it.revision} 已保留，" } ?: "原基准不可得（不伪造基准），"
                    "在线 · 提交冲突：${baseNote}服务端已更新至修订 ${stamp.snapshot.revision}，可直接进入三方对照处理"
                }
                model.hasPendingConflict -> {
                    val baseNote = baseSnap?.let { "与原基准修订 ${it.revision}" }.orEmpty()
                    "提交冲突 · 候选内容$baseNote 已持久保留，请先点击「刷新数据」核对服务端最新修订后进入三方对照"
                }
                model.online && draft != null ->
                    "在线 · 服务端修订 ${stamp.snapshot.revision} · 有本机离线草稿（待同步，${draft.editCount} 次修改）"
                model.online ->
                    "在线 · 服务端已确认修订 ${stamp.snapshot.revision}"
                draft != null ->
                    "离线 · 本机草稿（未同步，基于修订 ${draft.baseSnapshot.revision}，${draft.editCount} 次修改；离线无法实时核验账号撤权）"
                else ->
                    "离线 · 已确认修订 ${stamp.snapshot.revision} · ${DateFormat.getDateTimeInstance().format(Date(stamp.millis))}（离线无法实时核验账号撤权）"
            }
            Text(
                statusLine,
                Modifier.padding(horizontal = 16.dp, vertical = 5.dp),
                style = MaterialTheme.typography.labelMedium,
            )
            if (route.previewJob == null && page != null) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (model.canEditOffline) {
                        OutlinedButton(
                            onClick = { editingOffline = true },
                            enabled = !state.busy,
                        ) {
                            Text(if (draft != null) "继续离线编辑" else "原生离线编辑")
                        }
                    }
                    if (!state.offlineOnly && model.online && draft != null && !model.hasOfflineConflict && model.pending == null) {
                        Button(
                            onClick = { confirmingSync = true },
                            enabled = !state.busy,
                        ) {
                            Text("同步本机草稿")
                        }
                    }
                    if (!state.offlineOnly && model.canResolveConflict) {
                        Button(
                            onClick = { resolvingConflict = true },
                            enabled = !state.busy,
                        ) {
                            Text("处理同步冲突")
                        }
                    }
                }
            }
        } else if (route.previewJob == null && page != null) {
            Text("没有已确认快照。首次使用需先联网刷新确认数据，之后才可离线编辑。", Modifier.padding(12.dp))
        }
        if (!state.offlineOnly && model?.pending != null && !model.pending.conflict) {
            TextButton(onClick = { reviewingPending = true }, enabled = !state.busy) {
                Text("写入未确认 · 先刷新再核对")
            }
        } else if (!state.offlineOnly && model?.pending?.conflict == true && !model.canResolveConflict) {
            TextButton(onClick = { scope.launch { state.refreshData() } }, enabled = !state.busy) {
                Text("有修订冲突 · 先刷新数据进入三方对照")
            }
        }
        if (state.publication.pending != null) {
            TextButton(onClick = { scope.launch { state.retryPublication() } }, enabled = !state.busy) { Text("重试原版本操作") }
        }
        (message ?: state.notice ?: state.publication.error)?.let {
            Text(it, Modifier.padding(horizontal = 16.dp, vertical = 5.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        state.discardedDocument?.let { draft ->
            var reveal by remember(draft) { mutableStateOf(false) }
            TextButton(onClick = { reveal = true }) { Text("查看保留的数据草稿") }
            if (reveal) AlertDialog(onDismissRequest = { reveal = false }, title = { Text("数据草稿") },
                text = { SelectionContainer { Text(draft, Modifier.verticalScroll(rememberScrollState())) } },
                confirmButton = { TextButton(onClick = { reveal = false }) { Text("返回") } })
        }
        if (page != null && !state.renderingFailed) {
            key(page) {
                AndroidView(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    factory = { context ->
                        FrameLayout(context).apply {
                            try {
                                val mounted = GeneratedPageHost.mount(context,state.runtime,page,dark) {
                                    state.rendererFailed(route)
                                }
                                host = mounted
                                installedTheme = dark
                                addView(mounted, FrameLayout.LayoutParams(-1,-1))
                            } catch (_: Exception) {
                                post { state.rendererFailed(route) }
                            }
                        }
                    },
                    onRelease = { frame -> (frame.getChildAt(0) as? GeneratedWebView)?.release() },
                    update = {},
                )
            }
        } else {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(20.dp)) {
                Text(if (state.busy) "正在准备页面…" else "页面未打开。可返回应用中心。")
            }
        }
        val readyDraft = state.job?.takeIf { it.summary.id == route.previewJob && it.publishedVersion == null }
        if (readyDraft != null && page != null && !state.renderingFailed && state.publication.pending == null) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.End) {
                Button(onClick = {
                    val view = host
                    if (view == null || view.progress < 100 || view.url != page.origin.entryUrl || !view.isShown) {
                        message = "页面还未完成预览，请稍后再确认。"
                    } else {
                        view.postVisualStateCallback(0, object : WebView.VisualStateCallback() {
                            override fun onComplete(requestId: Long) {
                                if (state.runtime.active(page) && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                                    state.acceptPreview(page)
                                    scope.launch { intent = state.preparePublication(readyDraft) }
                                }
                            }
                        })
                    }
                }, enabled = !state.busy, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("核对并安装")
                }
            }
        }
    }
}

@Composable
private fun GeneratedReviewDialog(
    title: String, appName: String, revision: Long,
    old: JsonObject?, next: JsonObject, confirmLabel: String, onConfirm: () -> Unit,
    onDismiss: () -> Unit, enabled: Boolean,
    note: String? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 430.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text("应用：$appName")
                Text("操作基准数据修订 $revision")
                note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                val changed = (old?.keys.orEmpty() + next.keys).filter { old?.get(it) != next[it] }
                if (changed.isNotEmpty()) Text("变化字段：${changed.take(16).joinToString("、")}")
                Text("原数据", style = MaterialTheme.typography.titleSmall)
                SelectionContainer { Text(old?.let(::prettyJson) ?: "没有已确认快照") }
                Text("拟保存的数据", style = MaterialTheme.typography.titleSmall)
                SelectionContainer { Text(prettyJson(next)) }
            }
        },
        confirmButton = { TextButton(onClick = onConfirm, enabled = enabled) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun GeneratedOfflineEditorDialog(
    appName: String,
    baseRevision: Long,
    initial: JsonObject,
    enabled: Boolean,
    onSave: (JsonObject) -> Unit,
    onDismiss: () -> Unit,
) {
    val editableKeys = remember(initial) {
        initial.entries
            .filter { (_, v) -> v is JsonPrimitive && (v.isString || v.booleanOrNull != null || v.longOrNull != null || v.doubleOrNull != null) }
            .map { it.key }
    }
    var jsonMode by remember(initial) { mutableStateOf(editableKeys.isEmpty()) }
    var rawJson by remember(initial) { mutableStateOf(prettyJson(initial)) }
    val fieldValues = remember(initial) {
        mutableStateMapOf<String, String>().apply {
            for (key in editableKeys) {
                val prim = initial[key] as? JsonPrimitive ?: continue
                put(key, prim.content)
            }
        }
    }
    var validationError by remember(initial) { mutableStateOf<String?>(null) }

    fun buildFromFields(): Result<JsonObject> = runCatching {
        val merged = buildJsonObject {
            for ((k, v) in initial) {
                if (k !in editableKeys) {
                    put(k, v)
                } else {
                    val original = v as JsonPrimitive
                    val edited = fieldValues[k] ?: original.content
                    when {
                        original.isString -> put(k, JsonPrimitive(edited))
                        original.booleanOrNull != null -> {
                            val parsed = edited.trim().lowercase().let {
                                when (it) {
                                    "true" -> true
                                    "false" -> false
                                    else -> throw IllegalArgumentException("字段「$k」须为 true 或 false")
                                }
                            }
                            put(k, JsonPrimitive(parsed))
                        }
                        original.longOrNull != null -> {
                            val parsed = edited.trim().toLongOrNull()
                                ?: throw IllegalArgumentException("字段「$k」须为整数")
                            put(k, JsonPrimitive(parsed))
                        }
                        else -> {
                            val parsed = edited.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
                                ?: throw IllegalArgumentException("字段「$k」须为有效数字")
                            put(k, JsonPrimitive(parsed))
                        }
                    }
                }
            }
        }
        parseGeneratedDocument(merged.toString())
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("原生兼容离线编辑") },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("应用：$appName · 基准修订 $baseRevision", style = MaterialTheme.typography.labelMedium)
                Text(
                    "这是宿主提供的原生离线草稿编辑器（并非旧网页自身已支持离线保存）。保存后仅写入本机草稿，联网后需再次确认同步。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (editableKeys.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            onClick = {
                                if (jsonMode) {
                                    val parsed = runCatching { parseGeneratedDocument(rawJson) }
                                    parsed.onSuccess { doc ->
                                        for (k in editableKeys) {
                                            (doc[k] as? JsonPrimitive)?.let { fieldValues[k] = it.content }
                                        }
                                        validationError = null
                                        jsonMode = false
                                    }.onFailure {
                                        validationError = "JSON 格式或约束无效，修正后再切回字段编辑。"
                                    }
                                }
                            },
                            enabled = jsonMode,
                        ) { Text("字段编辑") }
                        TextButton(
                            onClick = {
                                if (!jsonMode) {
                                    buildFromFields()
                                        .onSuccess { doc ->
                                            rawJson = prettyJson(doc)
                                            validationError = null
                                            jsonMode = true
                                        }
                                        .onFailure { err ->
                                            validationError = err.message ?: "字段校验失败。"
                                        }
                                }
                            },
                            enabled = !jsonMode,
                        ) { Text("JSON 草稿") }
                    }
                }
                if (!jsonMode && editableKeys.isNotEmpty()) {
                    for (key in editableKeys) {
                        val original = initial[key] as? JsonPrimitive ?: continue
                        val currentText = fieldValues[key] ?: original.content
                        if (!original.isString && original.booleanOrNull != null) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(key, style = MaterialTheme.typography.bodyMedium)
                                Switch(
                                    checked = currentText.equals("true", ignoreCase = true),
                                    onCheckedChange = { checked ->
                                        fieldValues[key] = checked.toString()
                                        validationError = null
                                    },
                                )
                            }
                        } else {
                            OutlinedTextField(
                                value = currentText,
                                onValueChange = { next ->
                                    fieldValues[key] = next
                                    validationError = null
                                },
                                label = { Text(key) },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = !original.isString,
                            )
                        }
                    }
                } else {
                    OutlinedTextField(
                        value = rawJson,
                        onValueChange = { next ->
                            rawJson = next
                            validationError = null
                        },
                        label = { Text("结构化 JSON 草稿（须为合法 JSON 对象，<= 64KB）") },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp),
                    )
                }
                validationError?.let { err ->
                    Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val result = if (jsonMode || editableKeys.isEmpty()) {
                        runCatching { parseGeneratedDocument(rawJson) }
                    } else {
                        buildFromFields()
                    }
                    result.onSuccess { doc ->
                        validationError = null
                        onSave(doc)
                    }.onFailure { err ->
                        validationError = when {
                            err is GeneratedAppsException -> "JSON 文档不符合应用数据限制（需为合法 JSON 对象，大小/层级在允许范围内）。"
                            err is IllegalArgumentException && err.message?.startsWith("字段「") == true -> err.message
                            else -> "JSON 文档不符合应用数据格式或大小/层级限制，请检查后重试。"
                        }
                    }
                },
                enabled = enabled,
            ) { Text("保存到本机草稿") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun GeneratedConflictDialog(
    appName: String,
    baseRevision: Long?,
    baseDocument: JsonObject?,
    submittedBaseRevision: Long?,
    remoteRevision: Long,
    remoteDocument: JsonObject,
    localDocument: JsonObject,
    editCount: Int?,
    enabled: Boolean,
    onKeepRemote: () -> Unit,
    onKeepLocal: () -> Unit,
    onSaveMerged: (JsonObject) -> Unit,
    onDismiss: () -> Unit,
) {
    var editingMerge by remember(remoteRevision, localDocument) { mutableStateOf(false) }
    var mergeJson by remember(remoteRevision, localDocument) { mutableStateOf(prettyJson(localDocument)) }
    var mergeError by remember(remoteRevision, localDocument) { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("处理同步冲突") },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("应用：$appName")
                val editNote = editCount?.let { "（$it 次修改）" }.orEmpty()
                val summaryText = when {
                    baseRevision != null && submittedBaseRevision != null && submittedBaseRevision != baseRevision ->
                        "本机候选$editNote 原始共同基准为修订 $baseRevision（上次尝试基于修订 $submittedBaseRevision 提交），服务端现已更新至修订 $remoteRevision。请对照三方版本后明确选择处理方式；关闭不会丢失候选数据。"
                    baseRevision != null ->
                        "本机离线草稿$editNote 基于修订 $baseRevision，但服务端现已更新至修订 $remoteRevision。请对照三方版本后明确选择处理方式；关闭不会丢失本机草稿。"
                    else ->
                        "待提交候选与服务端最新修订 $remoteRevision 冲突（旧日志或在线单次提交未记录原始共同基准，不伪造基准）。请选择保留服务端、以候选覆盖或手动合并；关闭不会丢失候选数据。"
                }
                Text(
                    summaryText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val allKeys = (baseDocument?.keys.orEmpty() + remoteDocument.keys + localDocument.keys).distinct()
                val diffKeys = allKeys.filter {
                    (baseDocument != null && (baseDocument[it] != remoteDocument[it] || baseDocument[it] != localDocument[it])) ||
                        remoteDocument[it] != localDocument[it]
                }
                if (diffKeys.isNotEmpty()) {
                    Text("冲突/变化字段：${diffKeys.take(16).joinToString("、")}", style = MaterialTheme.typography.labelMedium)
                }
                if (baseDocument != null && baseRevision != null) {
                    Text("1. 共同基准（修订 $baseRevision）", style = MaterialTheme.typography.titleSmall)
                    SelectionContainer { Text(prettyJson(baseDocument), style = MaterialTheme.typography.bodySmall) }
                } else {
                    Text(
                        "1. 原基准不可得（旧日志或在线单次提交未记录共同基准，不伪造基准）",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text("2. 服务端最新（修订 $remoteRevision）", style = MaterialTheme.typography.titleSmall)
                SelectionContainer { Text(prettyJson(remoteDocument), style = MaterialTheme.typography.bodySmall) }
                Text("3. 本机草稿 / 候选数据", style = MaterialTheme.typography.titleSmall)
                SelectionContainer { Text(prettyJson(localDocument), style = MaterialTheme.typography.bodySmall) }

                HorizontalDivider()
                if (!editingMerge) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(onClick = onKeepRemote, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                            Text("保留服务端最新（丢弃本机草稿）")
                        }
                        OutlinedButton(onClick = onKeepLocal, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                            Text("以本机草稿覆盖服务端（基于修订 $remoteRevision）")
                        }
                        Button(
                            onClick = {
                                mergeJson = prettyJson(remoteDocument)
                                mergeError = null
                                editingMerge = true
                            },
                            enabled = enabled,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("手动编辑合并结果")
                        }
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { mergeJson = prettyJson(remoteDocument); mergeError = null }) { Text("载入服务端") }
                        TextButton(onClick = { mergeJson = prettyJson(localDocument); mergeError = null }) { Text("载入本机草稿") }
                    }
                    OutlinedTextField(
                        value = mergeJson,
                        onValueChange = { mergeJson = it; mergeError = null },
                        label = { Text("合并后的 JSON 文档（将基于修订 $remoteRevision 保存）") },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp),
                    )
                    mergeError?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = {
            if (editingMerge) {
                TextButton(
                    onClick = {
                        runCatching { parseGeneratedDocument(mergeJson) }
                            .onSuccess { doc ->
                                mergeError = null
                                onSaveMerged(doc)
                            }
                            .onFailure {
                                mergeError = "合并后的 JSON 不符合应用数据格式或大小限制。"
                            }
                    },
                    enabled = enabled,
                ) { Text("确认保存合并结果") }
            }
        },
        dismissButton = {
            TextButton(onClick = {
                if (editingMerge) {
                    editingMerge = false
                    mergeError = null
                } else {
                    onDismiss()
                }
            }) { Text(if (editingMerge) "返回对比" else "稍后决定") }
        },
    )
}

private val reviewJson = Json { prettyPrint = true; prettyPrintIndent = "  " }
private fun prettyJson(value: JsonObject) = reviewJson.encodeToString(JsonObject.serializer(),value)
