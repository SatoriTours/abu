package local.abu.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import local.abu.data.TodoItem
import local.abu.miniapps.TodoCommand
import local.abu.miniapps.TodoPortGate
import local.abu.miniapps.TodoState
import local.abu.miniapps.TodoTheme
import local.abu.miniapps.TodoVersions
import local.abu.miniapps.TodoWebView
import local.abu.miniapps.validTodoText
import local.abu.ui.theme.LocalAbuDark
import java.util.UUID

@Composable
internal fun MiniappsScreen(
    state: TodoState,
    scope: CoroutineScope,
    onDirectoryBack: () -> Unit,
    offlineOnly: Boolean = state.offlineOnly,
) {
    val generation = state.generation
    val gate = remember { TodoPortGate() }
    val dark = LocalAbuDark.current
    val pageBackground = MaterialTheme.colorScheme.background
    val theme = rememberUpdatedState(if (dark) TodoTheme.DARK else TodoTheme.LIGHT)
    var versionsOpen by remember(generation, state.viewing) { mutableStateOf(false) }
    var versionChange by remember(generation, state.viewing) { mutableStateOf<Pair<String, Boolean>?>(null) }
    var offlineEditorOpen by remember(generation, state.viewing) { mutableStateOf(false) }
    var syncConfirmOpen by remember(generation, state.viewing) { mutableStateOf(false) }
    var conflictDialogOpen by remember(generation, state.viewing) { mutableStateOf(false) }
    LaunchedEffect(generation, offlineOnly) {
        if (!offlineOnly && state.hasToken && !state.viewing) state.refreshCatalog()
    }
    LaunchedEffect(state.canEditOffline) {
        if (!state.canEditOffline) offlineEditorOpen = false
    }

    versionChange?.let { (version, downloadAgain) ->
        AlertDialog(
            onDismissRequest = { versionChange = null },
            title = { Text(if (downloadAgain) "重新下载 $version？" else "切换到 $version？") },
            text = { Text("此操作只更换页面，不会更改或回退已保存的数据与本机草稿。若正在旧版页面编辑，请先返回保存草稿；继续将关闭当前编辑页面。") },
            dismissButton = { TextButton(onClick = { versionChange = null }) { Text("返回编辑") } },
            confirmButton = {
                TextButton(onClick = {
                    versionChange = null
                    scope.launch { state.switchVersion(version, downloadAgain) }
                }, enabled = state.pending == null && !state.busy) { Text("继续") }
            }
        )
    }

    if (offlineEditorOpen && state.canEditOffline) {
        TodoOfflineEditorDialog(
            state = state,
            onDismiss = { offlineEditorOpen = false },
        )
    }

    if (syncConfirmOpen && state.online && state.offlineDraft != null && !state.hasOfflineConflict) {
        val draft = state.offlineDraft!!
        AlertDialog(
            onDismissRequest = { if (!state.busy) syncConfirmOpen = false },
            shape = RoundedCornerShape(22.dp),
            title = { Text("确认同步本机草稿？", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "服务端当前修订 ${state.snapshot?.revision} 与草稿基准一致。确认后将以单一幂等编号写入后台。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text("拟同步内容（共 ${draft.items.size} 条，本地修改 ${draft.editCount} 次）", style = MaterialTheme.typography.labelLarge)
                    TodoItemsPreviewList(draft.items)
                }
            },
            dismissButton = {
                TextButton(enabled = !state.busy, onClick = { syncConfirmOpen = false }) { Text("暂不同步") }
            },
            confirmButton = {
                TextButton(
                    enabled = !state.busy,
                    onClick = {
                        syncConfirmOpen = false
                        scope.launch { state.confirmSyncOfflineDraft() }
                    },
                ) { Text("确认同步到后台", fontWeight = FontWeight.SemiBold) }
            },
        )
    }

    if (conflictDialogOpen && state.canResolveConflict) {
        TodoConflictResolutionDialog(
            baseItems = state.conflictBaseSnapshot?.items,
            baseRevision = state.conflictBaseSnapshot?.revision,
            submittedBaseRevision = state.pending?.takeIf { it.conflict }?.update?.baseRevision,
            remoteRevision = state.snapshot?.revision ?: 0L,
            remoteItems = state.snapshot?.items.orEmpty(),
            localItems = state.conflictCandidateItems.orEmpty(),
            busy = state.busy,
            onDismiss = { conflictDialogOpen = false },
            onKeepRemote = {
                conflictDialogOpen = false
                state.resolveConflictKeepRemote()
            },
            onSubmitResolved = { resolved ->
                conflictDialogOpen = false
                scope.launch { state.resolveConflictSaveItems(resolved) }
            },
        )
    }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).imePadding()) {
        Column(Modifier.fillMaxSize()) {
            if (state.viewing) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    TextButton(onClick = {
                        state.close()
                        if (offlineOnly) onDirectoryBack()
                    }) { Text(if (offlineOnly) "返回本机小程序" else "返回目录") }
                    if (!offlineOnly) {
                        Box {
                            TextButton(onClick = { versionsOpen = true }, enabled = state.bundle != null && !state.busy) {
                                Text("版本 ${state.preferred.orEmpty()}")
                            }
                            DropdownMenu(expanded = versionsOpen, onDismissRequest = { versionsOpen = false }) {
                                if (state.pending != null) {
                                    DropdownMenuItem(
                                        text = { Text("请先处理待确认操作") }, onClick = {}, enabled = false
                                    )
                                } else {
                                    TodoVersions.forEach { version ->
                                        val current = version == state.preferred
                                        val latest = state.catalog?.currentVersion == version
                                        val label = when {
                                            current -> "$version · 当前"
                                            version in state.cachedVersions -> "切换到 $version（已缓存）"
                                            latest -> "下载并切换到新版 $version"
                                            else -> "下载并切换到 $version"
                                        }
                                        val available = version in state.cachedVersions ||
                                            version in (state.catalog?.versions ?: TodoVersions)
                                        DropdownMenuItem(text = { Text(label) }, enabled = !current && available, onClick = {
                                            versionsOpen = false
                                            versionChange = version to false
                                        })
                                    }
                                    val latest = state.catalog?.currentVersion ?: state.preferred
                                    if (latest != null) {
                                        DropdownMenuItem(text = { Text("重新下载 $latest") }, onClick = {
                                            versionsOpen = false
                                            versionChange = latest to true
                                        })
                                    }
                                }
                            }
                        }
                    } else {
                        Text(
                            text = "离线恢复 · ${state.preferred.orEmpty()}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                val bundle = state.bundle
                if (bundle == null) {
                    Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("个人待办", fontSize = 24.sp, fontWeight = FontWeight.Bold)
                        val message = when {
                            state.authRejected -> state.notice
                            state.busy -> "正在准备页面与数据…"
                            else -> "没有可用的已验证页面。第一次打开需要联网下载。"
                        }
                        Text(message ?: "暂时无法打开个人待办。")
                        if (!state.authRejected) state.notice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        if (!state.authRejected) {
                            OutlinedButton(onClick = { scope.launch { state.open() } }, enabled = !state.busy) {
                                Text("重试打开")
                            }
                        }
                    }
                } else {
                    TodoOfflineSyncBanner(
                        state = state,
                        offlineOnly = offlineOnly,
                        onOpenOfflineEditor = { offlineEditorOpen = true },
                        onRefresh = { if (!offlineOnly) scope.launch { state.command(TodoCommand.Refresh) } },
                        onOpenSyncConfirm = { if (!offlineOnly) syncConfirmOpen = true },
                        onOpenConflict = { if (!offlineOnly) conflictDialogOpen = true },
                    )
                    key(generation, bundle) {
                        var rendererGone by remember { mutableStateOf(false) }
                        if (rendererGone) {
                            Text("待办页面已关闭，请返回目录重新打开。", Modifier.padding(24.dp))
                        } else {
                            AndroidView(
                                modifier = Modifier.fillMaxWidth().weight(1f),
                                factory = { context ->
                                    TodoWebView(context, bundle, gate, {
                                        generation == state.generation && state.viewing && state.bundle === bundle
                                    }, { command, isActive, reply ->
                                        scope.launch {
                                            if (isActive()) {
                                                state.command(command)
                                                if (isActive() && command !is TodoCommand.Draft) reply(state.pageState(theme.value))
                                            }
                                        }
                                    }, { rendererGone = true })
                                },
                                onRelease = TodoWebView::release,
                                update = {
                                    it.setBackgroundColor(pageBackground.toArgb())
                                    it.updatePageState(state.pageState(theme.value))
                                },
                            )
                        }
                    }
                }
            } else {
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Row(
                        Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = onDirectoryBack) { Text("返回应用中心") }
                        OutlinedButton(
                            onClick = { scope.launch { state.refreshCatalog() } },
                            enabled = state.hasToken && !state.busy
                        ) { Text("刷新目录") }
                    }
                    Text("打开内置的个人待办。有已确认快照时可在离线态使用原生兼容编辑暂存本机草稿，联网后手动核对同步或处理冲突。")
                    if (!state.hasToken) Text("请先登录家庭账号。")
                    if (state.busy) Text("正在读取小程序…")
                    state.notice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    Surface(
                        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surface, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("个人待办", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                when {
                                    state.cachedVersions.isNotEmpty() -> "已缓存版本：${state.cachedVersions.joinToString("、")}"
                                    state.catalog != null -> "可下载版本：${state.catalog?.currentVersion}"
                                    else -> "首次打开需要联网"
                                }
                            )
                            if (state.offlineDraft != null) {
                                Text(
                                    "本机有未同步离线草稿（共 ${state.offlineDraft!!.editCount} 次修改，待联网核对同步）。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            Button(
                                enabled = state.hasToken && !state.busy && !state.authRejected,
                                onClick = { scope.launch { state.open() } }
                            ) { Text("打开个人待办") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TodoOfflineSyncBanner(
    state: TodoState,
    offlineOnly: Boolean,
    onOpenOfflineEditor: () -> Unit,
    onRefresh: () -> Unit,
    onOpenSyncConfirm: () -> Unit,
    onOpenConflict: () -> Unit,
) {
    val draft = state.offlineDraft
    val pendingConflict = state.pending?.takeIf { it.conflict }
    val showBanner = offlineOnly || state.canEditOffline || draft != null || pendingConflict != null
    if (!showBanner) return
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        shape = RoundedCornerShape(14.dp),
        color = colors.surfaceVariant.copy(alpha = 0.65f),
        border = BorderStroke(0.6.dp, colors.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = when {
                    offlineOnly && state.pending != null ->
                        "离线恢复模式（无法实时核验账号撤权）· 存在未确认或冲突中的提交（已持久保留），请返回恢复页重试连接成功后再到正常入口核对处理。"
                    offlineOnly && draft != null ->
                        "离线恢复模式（无法实时核验账号撤权）· 本机草稿未同步（基于已确认修订 ${draft.baseSnapshot.revision}，共 ${draft.editCount} 次修改）；返回恢复页重试连接成功后再同步。"
                    offlineOnly ->
                        "离线恢复模式（无法实时核验账号撤权）· 已确认修订 ${state.snapshot?.revision}；可继续使用原生兼容离线编辑暂存草稿，返回恢复页重试连接成功后再同步。"
                    draft != null && state.online && state.hasOfflineConflict ->
                        "同步冲突：服务端已至修订 ${state.snapshot?.revision}，本机草稿基于修订 ${draft.baseSnapshot.revision}（共 ${draft.editCount} 次修改）。"
                    draft != null && state.online ->
                        "本机离线草稿待同步（共 ${draft.editCount} 次修改，服务端修订 ${state.snapshot?.revision} 未变化）。"
                    draft != null ->
                        "离线模式 · 本机草稿未同步（基于已确认修订 ${draft.baseSnapshot.revision}，共 ${draft.editCount} 次修改；离线无法实时核验撤权）。"
                    pendingConflict != null && state.canResolveConflict -> {
                        val baseNote = state.conflictBaseSnapshot?.let { "（原基准修订 ${it.revision} 已保留）" }
                            ?: "（原基准不可得，不伪造基准）"
                        "上次提交与服务端最新修订 ${state.snapshot?.revision} 冲突$baseNote，可直接进入三方对照处理。"
                    }
                    pendingConflict != null -> {
                        val baseNote = state.conflictBaseSnapshot?.let { "与原基准修订 ${it.revision}" }.orEmpty()
                        "上次提交因修订冲突未写入（候选内容$baseNote 已持久保留）。请先联网刷新获取服务端最新数据，再进入三方对照。"
                    }
                    else ->
                        "离线模式 · 已确认修订 ${state.snapshot?.revision}（旧页面自身可能只读，可使用原生兼容离线编辑暂存草稿）。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurface,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (state.canEditOffline) {
                    FilledTonalButton(
                        enabled = !state.busy,
                        onClick = onOpenOfflineEditor,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Text(if (draft == null) "离线编辑（原生兼容）" else "继续离线编辑")
                    }
                }
                if (!offlineOnly && ((draft != null && !state.online) || (pendingConflict != null && !state.canResolveConflict))) {
                    OutlinedButton(
                        enabled = !state.busy,
                        onClick = onRefresh,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) { Text(if (pendingConflict != null) "联网刷新核对" else "联网核对并同步") }
                }
                if (!offlineOnly && draft != null && state.online && !state.hasOfflineConflict) {
                    Button(
                        enabled = !state.busy,
                        onClick = onOpenSyncConfirm,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) { Text("核对并同步到后台") }
                }
                if (!offlineOnly && state.canResolveConflict) {
                    Button(
                        enabled = !state.busy,
                        onClick = onOpenConflict,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) { Text("处理冲突（3 方对照）") }
                }
            }
        }
    }
}

@Composable
private fun TodoOfflineEditorDialog(
    state: TodoState,
    onDismiss: () -> Unit,
) {
    var newText by remember { mutableStateOf("") }
    var editingId by remember { mutableStateOf<String?>(null) }
    var editingText by remember { mutableStateOf("") }
    val items = state.workingItems
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(22.dp),
        title = { Text("离线编辑待办（原生兼容）", fontWeight = FontWeight.SemiBold) },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "修改仅保存在本机离线草稿（基于服务端已确认修订 ${state.offlineDraft?.baseSnapshot?.revision ?: state.snapshot?.revision}），联网并明确确认后才会同步。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    AbuTextField(
                        value = newText,
                        onValueChange = { newText = it },
                        placeholder = "新增一条离线待办…",
                        modifier = Modifier.weight(1f),
                    )
                    FilledTonalButton(
                        enabled = validTodoText(newText) && items.size < 100,
                        onClick = {
                            if (state.editOffline(TodoCommand.Add(newText))) newText = ""
                        },
                    ) { Text("添加") }
                }
                if (items.isEmpty()) {
                    Text("当前草稿为空。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                items.forEach { item ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    ) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (editingId == item.id) {
                                AbuTextField(
                                    value = editingText,
                                    onValueChange = { editingText = it },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(
                                        enabled = validTodoText(editingText),
                                        onClick = {
                                            if (state.editOffline(TodoCommand.Edit(item.id, editingText))) editingId = null
                                        },
                                    ) { Text("保存修改") }
                                    TextButton(onClick = { editingId = null }) { Text("取消") }
                                }
                            } else {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Checkbox(
                                        checked = item.done,
                                        onCheckedChange = { checked -> state.editOffline(TodoCommand.Toggle(item.id, checked)) },
                                    )
                                    Text(item.text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    TextButton(onClick = { editingId = item.id; editingText = item.text }) { Text("编辑") }
                                    TextButton(onClick = { state.editOffline(TodoCommand.Delete(item.id)) }) {
                                        Text("删除", color = MaterialTheme.colorScheme.error)
                                    }
                                }
                            }
                        }
                    }
                }
                state.notice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } },
    )
}

@Composable
private fun TodoConflictResolutionDialog(
    baseItems: List<TodoItem>?,
    baseRevision: Long?,
    submittedBaseRevision: Long?,
    remoteRevision: Long,
    remoteItems: List<TodoItem>,
    localItems: List<TodoItem>,
    busy: Boolean,
    onDismiss: () -> Unit,
    onKeepRemote: () -> Unit,
    onSubmitResolved: (List<TodoItem>) -> Unit,
) {
    var mode by remember { mutableStateOf("compare") } // compare | confirm_local | merge | confirm_remote
    var mergedItems by remember {
        mutableStateOf(
            (remoteItems + localItems.filter { local -> remoteItems.none { it.id == local.id } })
                .take(100),
        )
    }
    var mergeNewText by remember { mutableStateOf("") }

    when (mode) {
        "confirm_remote" -> AlertDialog(
            onDismissRequest = { mode = "compare" },
            shape = RoundedCornerShape(22.dp),
            title = { Text("确认保留远端？", fontWeight = FontWeight.SemiBold) },
            text = { Text("将丢弃本机离线草稿，保留服务端修订 $remoteRevision 的最新数据；不会向服务端写入。") },
            dismissButton = { TextButton(onClick = { mode = "compare" }) { Text("返回对照") } },
            confirmButton = {
                TextButton(enabled = !busy, onClick = onKeepRemote) {
                    Text("确认保留远端", color = MaterialTheme.colorScheme.error)
                }
            },
        )
        "confirm_local" -> AlertDialog(
            onDismissRequest = { mode = "compare" },
            shape = RoundedCornerShape(22.dp),
            title = { Text("确认用本机草稿覆盖提交？", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("将以服务端最新修订 $remoteRevision 为新基准、新提交编号写入本机草稿（共 ${localItems.size} 条）。若期间远端再次变化，将重新对照。")
                    TodoItemsPreviewList(localItems)
                }
            },
            dismissButton = { TextButton(onClick = { mode = "compare" }) { Text("返回对照") } },
            confirmButton = {
                TextButton(enabled = !busy, onClick = { onSubmitResolved(localItems) }) {
                    Text("确认覆盖提交", fontWeight = FontWeight.SemiBold)
                }
            },
        )
        "merge" -> AlertDialog(
            onDismissRequest = { mode = "compare" },
            shape = RoundedCornerShape(22.dp),
            title = { Text("编辑合并结果", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(Modifier.fillMaxWidth().heightIn(max = 380.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("以服务端修订 $remoteRevision 为新基准确认提交。可增改勾删后提交合并结果。", style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        AbuTextField(value = mergeNewText, onValueChange = { mergeNewText = it }, placeholder = "补充合并项…", modifier = Modifier.weight(1f))
                        FilledTonalButton(
                            enabled = validTodoText(mergeNewText) && mergedItems.size < 100,
                            onClick = {
                                mergedItems = mergedItems + TodoItem(UUID.randomUUID().toString(), mergeNewText, false)
                                mergeNewText = ""
                            },
                        ) { Text("添加") }
                    }
                    mergedItems.forEachIndexed { idx, item ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Checkbox(
                                checked = item.done,
                                onCheckedChange = { checked ->
                                    mergedItems = mergedItems.toMutableList().apply { this[idx] = item.copy(done = checked) }
                                },
                            )
                            Text(item.text, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = { mergedItems = mergedItems.filterNot { it.id == item.id } }) {
                                Text("移除", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            },
            dismissButton = { TextButton(onClick = { mode = "compare" }) { Text("返回对照") } },
            confirmButton = {
                TextButton(enabled = !busy, onClick = { onSubmitResolved(mergedItems) }) {
                    Text("确认提交合并结果", fontWeight = FontWeight.SemiBold)
                }
            },
        )
        else -> AlertDialog(
            onDismissRequest = onDismiss,
            shape = RoundedCornerShape(22.dp),
            title = { Text("待办同步冲突对照", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val baseSummary = when {
                        baseRevision != null && submittedBaseRevision != null && submittedBaseRevision != baseRevision ->
                            "服务端已更新至修订 $remoteRevision（原始共同基准修订 $baseRevision，上次尝试基于修订 $submittedBaseRevision 提交）。未决定前候选内容仍安全保留。"
                        baseRevision != null ->
                            "服务端已更新至修订 $remoteRevision（共同基准修订 $baseRevision）。未决定前本机草稿/候选仍安全保留。"
                        else ->
                            "服务端已更新至修订 $remoteRevision（旧日志或在线单次提交未记录原始共同基准，不伪造基准）。未决定前候选内容仍安全保留。"
                    }
                    Text(
                        baseSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (baseItems != null && baseRevision != null) {
                        Text("1. 共同基准（修订 $baseRevision）", style = MaterialTheme.typography.labelLarge)
                        TodoItemsPreviewList(baseItems)
                    } else {
                        Text(
                            "1. 原基准不可得（旧日志或在线单次提交未记录共同基准，不伪造基准）",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text("2. 远端最新（修订 $remoteRevision）", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    TodoItemsPreviewList(remoteItems)
                    Text("3. 本机草稿 / 候选（共 ${localItems.size} 条）", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.error)
                    TodoItemsPreviewList(localItems)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(enabled = !busy, onClick = { mode = "confirm_remote" }) { Text("保留远端") }
                        FilledTonalButton(enabled = !busy, onClick = { mode = "confirm_local" }) { Text("保留本机") }
                        Button(enabled = !busy, onClick = { mode = "merge" }) { Text("编辑合并") }
                    }
                }
            },
            confirmButton = { TextButton(onClick = onDismiss) { Text("稍后决定（保留草稿）") } },
        )
    }
}

@Composable
private fun TodoItemsPreviewList(items: List<TodoItem>) {
    if (items.isEmpty()) {
        Text("（空列表）", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        items.take(20).forEach { item ->
            Text(
                text = "${if (item.done) "☑" else "☐"} ${item.text}",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (items.size > 20) {
            Text("… 共 ${items.size} 条", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
