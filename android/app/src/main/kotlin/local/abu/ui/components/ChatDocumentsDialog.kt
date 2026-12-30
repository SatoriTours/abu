package local.abu.ui.components

import android.view.ViewTreeObserver
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import local.abu.data.*
import local.abu.ui.model.DocumentPreviewGate
import local.abu.ui.model.FrozenRouteTarget
import local.abu.ui.model.StagedChatDocument
import local.abu.ui.model.chatMessageError
import local.abu.ui.model.endsDocumentWrite
import local.abu.ui.model.hasLoneSurrogate
import local.abu.ui.model.stageChatDocument
import java.util.UUID

internal data class DocumentLocation(val source: DocumentSource, val botId: String, val sessionId: String) {
    val scope get() = source.scope.inConversation(botId, sessionId)
}

private data class DocumentRead(
    val scope: DocumentScope, val id: String, val offset: Int = 0, val highlight: Int? = null,
)
private data class DocumentUse(
    val documents: List<DocumentInfo>, val mode: DocumentMode, val content: String, val legacy: Boolean = false,
)
private data class DocumentReview(val use: DocumentUse, val route: FrozenRouteTarget)
private class SearchRequest(val scope: DocumentScope, val query: String, val document: DocumentInfo?, val folder: String)
private sealed interface DocumentWrite {
    data class Upload(val scope: DocumentScope, val files: List<Pair<StagedChatDocument, String>>, val folder: String) : DocumentWrite
    data class Copy(val document: DocumentInfo, val key: String) : DocumentWrite
    data class Delete(val scope: DocumentScope, val document: DocumentInfo) : DocumentWrite
}

private val DocumentScope.label get() = if (this == DocumentScope.Library) "个人知识库" else "当前对话临时"
private val DocumentMode.label get() = when (this) {
    DocumentMode.Ask -> "关键词问答"
    DocumentMode.Summarize -> "全文总结"
    DocumentMode.Compare -> "全文比较"
}
private const val SUMMARY_QUESTION = "请总结所选文档的全文。"
private const val COMPARE_QUESTION = "请比较所选文档全文的共同点、差异和依据。"
private const val MATERIAL_COST = "大材料可能超出所选模型的上下文限制。确认后会调用模型，输入越长可能需要更多费用。"

internal fun <T> moveDocument(items: List<T>, index: Int, direction: Int): List<T> =
    items.toMutableList().apply {
        val target = index + direction
        if (index in indices && target in indices) add(target, removeAt(index))
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatDocumentsDialog(
    client: ChatClient,
    token: String,
    target: DocumentScope.Temporary,
    botName: String,
    sessionTitle: String,
    origin: DocumentLocation?,
    isCurrent: () -> Boolean,
    canSend: () -> Boolean,
    currentRoute: () -> FrozenRouteTarget?,
    prepareRoute: suspend () -> FrozenRouteTarget,
    onUnauthorized: () -> Unit,
    onClose: () -> Unit,
    onConfirm: (String, DocumentSelection, FrozenRouteTarget) -> Unit,
) {
    val context = LocalContext.current
    val jobs = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var foreground by remember { mutableStateOf(lifecycle.currentState == Lifecycle.State.RESUMED) }
    val gate = remember { DocumentPreviewGate<DocumentReview>() }
    var previewJob by remember { mutableStateOf<Job?>(null) }
    var activeRequest by remember { mutableStateOf<DocumentPreviewGate.Request<DocumentReview>?>(null) }
    var review by remember { mutableStateOf<Pair<DocumentPreviewGate.Request<DocumentReview>, GroupedDocumentPreview>?>(null) }
    var preparing by remember { mutableStateOf(false) }
    var reviewedIds by remember { mutableStateOf(emptySet<String>()) }
    var selectedDocuments by remember { mutableStateOf(emptyList<DocumentInfo>()) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }

    var area by remember { mutableStateOf(origin?.scope ?: target) }
    var read by remember { mutableStateOf(origin?.let {
        DocumentRead(it.scope, it.source.documentId, it.source.segment - 1, it.source.segment)
    }) }
    var use by remember { mutableStateOf<DocumentUse?>(null) }
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf<DocumentInfo?>(null) }
    var search by remember { mutableStateOf<SearchRequest?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var folders by remember { mutableStateOf(emptyList<DocumentFolder>()) }
    var folderId by remember { mutableStateOf("") }
    var folderName by remember { mutableStateOf("") }
    var folderBusy by remember { mutableStateOf(false) }
    var ocr by remember { mutableStateOf("") }
    var batchReport by remember { mutableStateOf(emptyList<String>()) }
    var pickerScope by remember { mutableStateOf<DocumentScope?>(null) }
    var staging by remember { mutableStateOf(false) }
    var write by remember { mutableStateOf<DocumentWrite?>(null) }
    var writing by remember { mutableStateOf(false) }
    var writeAttempted by remember { mutableStateOf(false) }
    val operationsLocked = pickerScope != null || staging || writing || folderBusy

    fun canInteract() =
        gate.hasWindowFocus && lifecycle.currentState == Lifecycle.State.RESUMED && isCurrent()

    fun focusedClick(action: () -> Unit): () -> Unit = { if (canInteract()) action() }

    fun invalidatePreview() {
        gate.invalidate()
        activeRequest = null
        previewJob?.cancel()
        previewJob = null
        review = null
        reviewedIds = emptySet()
        preparing = false
    }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ ->
            foreground = lifecycle.currentState == Lifecycle.State.RESUMED
            if (!foreground) {
                invalidatePreview()
                search = null
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            gate.invalidate()
        }
    }

    val route = currentRoute()
    // A route change can happen while the dialog is on screen (for example directory sync).
    LaunchedEffect(route, activeRequest) {
        activeRequest?.let { request ->
            if (request.inputs.route != route) {
                invalidatePreview()
                error = "有效模型或路由已改变，请重新预览。"
            }
        }
    }

    fun failure(e: Exception, fallback: String) {
        if (!isCurrent()) return
        val api = e as? ChatException
        if (api?.statusCode == 401 || api?.code == "unauthorized") onUnauthorized()
        else error = api?.message ?: fallback
    }

    LaunchedEffect(area, refresh) {
        if (area == DocumentScope.Library) {
            try {
                folders = client.documentFolders(token)
                if (folders.none { it.id == folderId }) folderId = ""
            } catch (e: CancellationException) { throw e }
            catch (e: ChatException) {
                if (e.statusCode == 401) onUnauthorized()
                else if (e.statusCode != 404 && e.statusCode != 405) error = e.message
            }
        }
    }

    fun changeFolder(action: suspend () -> Unit) {
        if (!canInteract() || operationsLocked) return
        folderBusy = true
        jobs.launch {
            try { action(); invalidatePreview(); search = null; refresh++ }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { failure(e, "文件夹操作未完成，请刷新核对。") }
            finally { folderBusy = false }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { entries ->
        val captured = pickerScope
        pickerScope = null
        if (entries.isNotEmpty() && captured != null && isCurrent() && captured == area && write == null) {
            val targetFolder = if (captured == DocumentScope.Library) folderId else ""
            staging = true
            ocr = ""
            batchReport = emptyList()
            jobs.launch {
                val pending = mutableListOf<Pair<StagedChatDocument, String>>()
                try {
                    for ((index, uri) in entries.take(8).withIndex()) {
                        if (!isCurrent() || captured != area) return@launch
                        try { pending.add(stageChatDocument(context.applicationContext, uri) to UUID.randomUUID().toString()) }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) { batchReport = batchReport + "第 ${index + 1} 项 · ${e.message ?: "无法读取，可检查权限后重选"}" }
                    }
                    if (entries.size > 8) batchReport = batchReport + "只处理前 8 项，剩余 ${entries.size - 8} 项请另选。"
                    if (pending.isNotEmpty() && isCurrent() && captured == area) {
                        write = DocumentWrite.Upload(captured, pending, targetFolder)
                        writeAttempted = false
                    }
                } finally { staging = false }
            }
        }
    }

    fun chooseWrite(next: DocumentWrite) {
        invalidatePreview()
        error = null
        notice = null
        write = next
        writeAttempted = false
    }

    fun performWrite(operation: DocumentWrite) {
        if (writing || write !== operation || !canInteract()) return
        writing = true
        writeAttempted = true
        error = null
        jobs.launch {
            try {
                val message = when (operation) {
                    is DocumentWrite.Upload -> {
                        val failed = mutableListOf<Pair<StagedChatDocument, String>>()
                        val results = mutableListOf<String>()
                        for ((file, key) in operation.files) {
                            currentCoroutineContext().ensureActive()
                            if (!isCurrent() || operation.scope != area) return@launch
                            try {
                                client.importDocument(token, operation.scope, file.name, key, file.bytes, operation.folder,
                                    ocr.takeIf { file.name.endsWith(".pdf", ignoreCase = true) }.orEmpty())
                                results.add("${file.name} · 已导入")
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) {
                                if (e is ChatException && e.statusCode == 401) throw e
                                failed.add(file to key)
                                results.add("${file.name} · ${(e as? ChatException)?.message ?: "结果未知，可按原回执重试"}")
                            }
                        }
                        batchReport = batchReport + results
                        if (failed.isNotEmpty()) {
                            write = operation.copy(files = failed)
                            refresh++
                            return@launch
                        }
                        "导入已完成。"
                    }
                    is DocumentWrite.Copy -> {
                        client.copyDocumentToLibrary(token, target, operation.document.id, operation.key)
                        "已复制到个人知识库，原临时文档不变。"
                    }
                    is DocumentWrite.Delete -> {
                        try {
                            client.deleteDocument(token, operation.scope, operation.document.id)
                            "已删除文档正文；已发送的内容和聊天记录不会撤回。"
                        } catch (e: ChatException) {
                            if (e.code != "document_not_found") throw e
                            "文档已删除或在这个范围内不可用。"
                        }
                    }
                }
                currentCoroutineContext().ensureActive()
                if (!isCurrent() || write !== operation) return@launch
                write = null
                notice = message
                if (operation is DocumentWrite.Copy) area = DocumentScope.Library
                if (operation is DocumentWrite.Delete) selectedDocuments = selectedDocuments.filterNot { it.id == operation.document.id }
                read = null
                use = null
                search = null
                filter = null
                query = ""
                refresh++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isCurrent()) {
                    if ((e as? ChatException)?.endsDocumentWrite() == true) {
                        write = null
                        refresh++
                    }
                    failure(e, "操作未确认，可按原参数重试，或取消后刷新核对。")
                }
            } finally {
                writing = false
            }
        }
    }

    fun requestPreview(input: DocumentUse) {
        if (preparing || !canInteract() || !canSend() || use != input ||
            (input.mode == DocumentMode.Compare && input.documents.size < 2)
        ) return
        invalidatePreview()
        preparing = true
        error = null
        previewJob = jobs.launch {
            try {
                val effective = prepareRoute()
                currentCoroutineContext().ensureActive()
                if (!canInteract() || use != input) return@launch
                val request = gate.begin(DocumentReview(input, effective)) ?: return@launch
                activeRequest = request
                val result = if (input.legacy) {
                    val old = client.previewDocument(token, target, input.documents.single().id, input.mode,
                        input.content, effective.modelId, effective.destinationId)
                    GroupedDocumentPreview(old.selection, listOf(DocumentPreviewGroup(old.document, old.segments)))
                } else {
                    client.previewDocuments(token, target, input.documents.map { it.id }, input.mode,
                        input.content, effective.modelId, effective.destinationId)
                }
                currentCoroutineContext().ensureActive()
                if (!canInteract() || use != input) return@launch
                val live = currentRoute()
                if (live == null || !gate.matches(request, DocumentReview(input, live))) {
                    error = "目标模型已改变，请重新预览。"
                    return@launch
                }
                if (result.documents.map { it.document } != input.documents) {
                    error = "文档已改变，请刷新后重新选择。"
                    return@launch
                }
                review = request to result
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (canInteract()) failure(e, "未取得文档预览；未发送消息、未调用模型。")
            } finally {
                // A cancelled request may finish after a new request starts.
                if (currentCoroutineContext()[Job]?.isActive == true) preparing = false
            }
        }
    }

    val showList = read == null && use == null
    val rows = remember(area, refresh, foreground, showList) { mutableStateOf<List<DocumentInfo>?>(null) }
    val listError = remember(rows) { mutableStateOf<String?>(null) }
    LaunchedEffect(rows) {
        if (!foreground || !showList || !isCurrent()) return@LaunchedEffect
        try {
            val result = client.listDocuments(token, area)
            currentCoroutineContext().ensureActive()
            if (isCurrent()) rows.value = result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isCurrent()) {
                val api = e as? ChatException
                if (api?.statusCode == 401) onUnauthorized()
                else listError.value = api?.message ?: "无法读取文档清单。"
            }
        }
    }

    val reading = read
    val page = remember(reading, refresh, foreground) { mutableStateOf<DocumentPage?>(null) }
    val readError = remember(page) { mutableStateOf<String?>(null) }
    LaunchedEffect(page) {
        if (!foreground || reading == null || !isCurrent()) return@LaunchedEffect
        try {
            val result = client.readDocument(token, reading.scope, reading.id, reading.offset,
                limit = if (reading.highlight != null) 1 else 20)
            currentCoroutineContext().ensureActive()
            if (isCurrent()) {
                if (reading.highlight != null && result.segments.none {
                        it.segment == reading.highlight && (origin == null ||
                            it.page == origin.source.page && result.document.name == origin.source.name)
                    })
                    readError.value = "原定位已不可用。"
                else page.value = result
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isCurrent()) {
                val api = e as? ChatException
                if (api?.statusCode == 401) onUnauthorized()
                else readError.value = api?.message ?: "无法读取文档。"
            }
        }
    }

    val requestedSearch = search
    val searchResult = remember(requestedSearch) { mutableStateOf<DocumentSearch?>(null) }
    val searchError = remember(searchResult) { mutableStateOf<String?>(null) }
    LaunchedEffect(searchResult) {
        if (!foreground || requestedSearch == null || !isCurrent()) return@LaunchedEffect
        try {
            val result = client.searchDocuments(token, requestedSearch.scope, requestedSearch.query, requestedSearch.document?.id,
                byQuestion = true, folderId = requestedSearch.folder)
            currentCoroutineContext().ensureActive()
            if (isCurrent() && search === requestedSearch) searchResult.value = result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isCurrent() && search === requestedSearch) {
                val api = e as? ChatException
                if (api?.statusCode == 401) onUnauthorized()
                else searchError.value = api?.message ?: "搜索失败，请重试。"
            }
        }
    }

    fun back() {
        if (operationsLocked || !canInteract()) return
        if (write != null) {
            write = null
            if (writeAttempted) { refresh++; notice = "已放弃重试，请刷新核对服务器上的结果。" }
        } else if (review != null || preparing) {
            invalidatePreview()
        } else if (use != null) {
            invalidatePreview()
            use = null
        } else if (read != null && origin == null) {
            read = null
        } else {
            invalidatePreview()
            onClose()
        }
        error = null
    }

    Dialog(onDismissRequest = ::back, properties = DialogProperties(usePlatformDefaultWidth = false,
        dismissOnClickOutside = false, securePolicy = SecureFlagPolicy.SecureOn)) {
        // Inside Dialog: the host Activity normally loses focus when this window opens.
        val view = LocalView.current
        DisposableEffect(view) {
            val observer = view.viewTreeObserver
            val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
                gate.setWindowFocused(focused)
                if (!focused) invalidatePreview()
            }
            observer.addOnWindowFocusChangeListener(listener)
            listener.onWindowFocusChanged(view.hasWindowFocus())
            onDispose {
                (if (observer.isAlive) observer else view.viewTreeObserver)
                    .removeOnWindowFocusChangeListener(listener)
                listener.onWindowFocusChanged(false)
            }
        }
        val interactive = foreground && gate.hasWindowFocus
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                val shown = review
                val input = use
                val operation = write
                TopAppBar(
                    title = { Text(when {
                        shown != null -> "确认把原文发给模型"
                        input != null -> "使用所选文档"
                        origin != null -> "回看文档来源"
                        reading != null -> "阅读文档"
                        else -> "文档与知识库"
                    }) },
                    navigationIcon = { TextButton(onClick = ::back, enabled = interactive && !operationsLocked) {
                        Text(if (showList && operation == null || origin != null) "关闭" else "返回")
                    } },
                )
                HorizontalDivider()
                key(reading, shown != null) {
                    LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        error?.let { item { DocumentProblem(it) } }
                        notice?.let { item { Text(it, color = MaterialTheme.colorScheme.primary) } }

                        if (operation != null) {
                            item {
                                Text(when (operation) {
                                    is DocumentWrite.Upload -> "确认导入 ${operation.files.size} 项？"
                                    is DocumentWrite.Copy -> "把「${operation.document.name}」复制到个人知识库？"
                                    is DocumentWrite.Delete -> "永久删除「${operation.document.name}」的可用正文？"
                                }, style = MaterialTheme.typography.titleMedium)
                                Spacer(Modifier.height(8.dp))
                                Text(when (operation) {
                                    is DocumentWrite.Upload -> "文件会传到当前登录的服务器，保存解析正文。\n${operation.files.joinToString("\n") { it.first.name }}\n${retention(operation.scope, botName, sessionTitle)}"
                                    is DocumentWrite.Copy -> "在服务器创建个人库副本，同账号跨对话与设备可见。原临时文档及其来源定位不变。"
                                    is DocumentWrite.Delete -> "删除后不能再次检索、发送或回看该正文。不会撤回已发给模型的内容或已有回复，也不等于擦除备份。"
                                })
                                if (writeAttempted && !writing) Text("重试使用同一操作参数与回执，不会新建一份。")
                                if (operation is DocumentWrite.Upload && operation.files.any { it.first.name.endsWith(".pdf", true) }) {
                                    Text("OCR 在当前 Abu 服务器本地运行，最多识别 12 个扫描页。失败不会跳页。")
                                    for ((code, label) in listOf("" to "只提取文字", "eng" to "本地 OCR 英语", "eng+chi_sim" to "本地 OCR 中英")) {
                                        FilterChip(selected = ocr == code, onClick = focusedClick { ocr = code },
                                            enabled = !writing && !writeAttempted, label = { Text(label) })
                                    }
                                }
                                batchReport.forEach { Text(it) }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(onClick = ::back, enabled = interactive && !writing) { Text("取消") }
                                    Button(onClick = { performWrite(operation) }, enabled = interactive && !writing) {
                                        Text(if (writing) "处理中…" else if (writeAttempted) "重试原操作" else when (operation) {
                                            is DocumentWrite.Upload -> if (writeAttempted) "按原回执重试未完成项" else "确认导入"
                                            is DocumentWrite.Copy -> "确认复制"
                                            is DocumentWrite.Delete -> "确认删除"
                                        })
                                    }
                                }
                            }
                        } else if (shown != null && input != null) {
                            val (request, preview) = shown
                            item {
                                val targetModel = request.inputs.route
                                Text("${targetModel.botName} · $sessionTitle · 有效模型：${targetModel.modelName}（${targetModel.modelId.ifEmpty { "服务器默认" }}）",
                                    style = MaterialTheme.typography.titleMedium)
                                Text("${input.mode.label} · ${preview.documents.size} 份文档 · ${preview.documents.sumOf { it.segments.size }} 段")
                                Text(MATERIAL_COST)
                                Text("发送给模型的问题／指令：")
                                SelectionContainer { Text(input.content) }
                                Text("只有确认后才会发送下面全部原文及上述问题给这个模型；不附加普通草稿、历史、记忆或联网查询。")
                            }
                            preview.documents.forEachIndexed { index, group ->
                                val doc = group.document
                                item(key = "heading-${doc.id}") {
                                    Text("${index + 1}. ${doc.name}", style = MaterialTheme.typography.titleLarge)
                                    Text(doc.scope.inConversation(target.botId, target.sessionId).label)
                                }
                                items(group.segments, key = { "${doc.id}/${it.segment}" }) { segment -> DocumentText(segment) }
                                item(key = "review-${doc.id}") {
                                    val checked = doc.id in reviewedIds
                                    TextButton(onClick = focusedClick {
                                        reviewedIds = if (checked) reviewedIds - doc.id else reviewedIds + doc.id
                                    }, enabled = interactive) {
                                        Text(if (checked) "已确认 · ${index + 1}（点按取消）" else "确认第 ${index + 1} 份文档的上述原文")
                                    }
                                }
                            }
                            item {
                                if (!canSend()) Text("正在同步或回复，或有未确认消息。请先返回聊天处理。")
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(onClick = ::back, enabled = interactive) { Text("取消") }
                                    Button(enabled = canSend() && interactive && reviewedIds.size == preview.documents.size, onClick = {
                                        val live = currentRoute()
                                        if (!canInteract() ||
                                            !canSend() || use != input || live == null ||
                                            preview.documents.any { it.document.id !in reviewedIds } ||
                                            !gate.consume(request, DocumentReview(input, live))) {
                                            invalidatePreview()
                                            error = "预览或发送目标已失效，请重新预览确认。"
                                        } else {
                                            onConfirm(input.content, preview.selection, live)
                                        }
                                    }) { Text("确认发送并生成回复") }
                                }
                            }
                        } else if (input != null) {
                            item {
                                Text("按以下顺序使用所选文档。预览不会调用模型。")
                                input.documents.forEachIndexed { index, doc ->
                                    Text("${index + 1}. ${doc.name} · ${doc.scope.inConversation(target.botId, target.sessionId).label}",
                                        style = MaterialTheme.typography.titleMedium)
                                    if (!input.legacy && input.documents.size > 1) FlowRow {
                                        TextButton(enabled = interactive && index > 0, onClick = focusedClick {
                                            invalidatePreview()
                                            selectedDocuments = moveDocument(input.documents, index, -1)
                                            use = input.copy(documents = selectedDocuments)
                                            error = null
                                        }) { Text("上移第 ${index + 1} 份") }
                                        TextButton(enabled = interactive && index < input.documents.lastIndex, onClick = focusedClick {
                                            invalidatePreview()
                                            selectedDocuments = moveDocument(input.documents, index, 1)
                                            use = input.copy(documents = selectedDocuments)
                                            error = null
                                        }) { Text("下移第 ${index + 1} 份") }
                                    }
                                }
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    DocumentMode.entries.filter { it != DocumentMode.Compare || input.documents.size > 1 }.forEach { mode ->
                                        FilterChip(selected = input.mode == mode, enabled = interactive, onClick = focusedClick {
                                            invalidatePreview()
                                            error = null
                                            if (mode != input.mode) use = input.copy(mode = mode, content = when (mode) {
                                                DocumentMode.Ask -> ""
                                                DocumentMode.Summarize -> SUMMARY_QUESTION
                                                DocumentMode.Compare -> COMPARE_QUESTION
                                            })
                                        }, label = { Text(mode.label) })
                                    }
                                }
                                OutlinedTextField(input.content, { text ->
                                    invalidatePreview()
                                    error = null
                                    use = input.copy(content = text.take(8000))
                                }, modifier = Modifier.fillMaxWidth(), label = {
                                    Text(if (input.mode == DocumentMode.Ask) "关键词问题" else "给模型的指令")
                                }, maxLines = 5, isError = input.content.isNotEmpty() && chatMessageError(input.content) != null)
                                Text(if (input.mode == DocumentMode.Ask) {
                                    "每份文档最多选中 6 个匹配段落。PDF 来源会标明页码。"
                                } else "使用每份解析出的全文。超过材料上限时会拒绝。")
                                Text(MATERIAL_COST)
                                if (!canSend() && !preparing) Text("请先等待聊天同步、回复或核对原消息。")
                                Button(enabled = !preparing && canSend() && interactive && chatMessageError(input.content) == null,
                                    onClick = { requestPreview(input) }) {
                                    Text(if (preparing) "正在核对模型并生成预览…" else "获取预览（不调用模型）")
                                }
                            }
                        } else if (reading != null) {
                            val opened = page.value
                            val problem = readError.value
                            item {
                                Text(opened?.document?.name ?: origin?.source?.name ?: "原文", style = MaterialTheme.typography.titleLarge)
                                Text(reading.scope.label)
                                if (origin != null) Text("来源为这一轮实际入选的文档段落，不表示每一句回复都有原文依据。")
                                when {
                                    problem != null -> {
                                        DocumentProblem(problem)
                                        TextButton(enabled = interactive, onClick = focusedClick { refresh++ }) { Text("重新读取") }
                                    }
                                    opened == null -> Text("正在读取原文…")
                                    else -> {
                                        Text("共 ${opened.document.segmentCount} 段")
                                        if (origin == null) {
                                            Button(enabled = interactive, onClick = focusedClick { use = DocumentUse(listOf(opened.document), DocumentMode.Ask, "", legacy = true); error = null }) {
                                                Text("用这篇文档问答／总结")
                                            }
                                            TextButton(enabled = interactive, onClick = focusedClick {
                                                filter = opened.document
                                                search = null
                                                query = ""
                                                read = null
                                            }) { Text("仅搜索这篇") }
                                            if (reading.scope == target) TextButton(enabled = interactive, onClick = focusedClick {
                                                chooseWrite(DocumentWrite.Copy(opened.document, UUID.randomUUID().toString()))
                                            }) { Text("复制入个人库") }
                                            if (reading.scope == DocumentScope.Library) {
                                                for ((id, name) in listOf("" to "移出文件夹") + folders.map { it.id to "移到 ${it.name}" }) {
                                                    if (id != opened.document.folderId) TextButton(enabled = interactive && !operationsLocked, onClick = {
                                                        changeFolder { client.moveLibraryDocument(token, opened.document, id) }
                                                    }) { Text(name) }
                                                }
                                            }
                                            TextButton(enabled = interactive, onClick = focusedClick { chooseWrite(DocumentWrite.Delete(reading.scope, opened.document)) }) {
                                                Text("删除文档", color = MaterialTheme.colorScheme.error)
                                            }
                                        }
                                    }
                                }
                            }
                            if (opened != null) {
                                items(opened.segments, key = { it.segment }) { segment ->
                                    DocumentText(segment, segment.segment == reading.highlight)
                                }
                                item {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TextButton(enabled = interactive && reading.offset > 0, onClick = focusedClick {
                                            read = reading.copy(offset = (reading.offset - 20).coerceAtLeast(0), highlight = null)
                                        }) { Text("上一页") }
                                        TextButton(enabled = interactive && opened.nextOffset != null, onClick = focusedClick {
                                            opened.nextOffset?.let { read = reading.copy(offset = it, highlight = null) }
                                        }) { Text("下一页") }
                                        if (reading.offset > 0) TextButton(enabled = interactive, onClick = focusedClick {
                                            read = reading.copy(offset = 0, highlight = null)
                                        }) { Text("从头阅读") }
                                    }
                                }
                            }
                        } else {
                            item {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    listOf(target, DocumentScope.Library).forEach { option ->
                                        FilterChip(selected = area == option, onClick = focusedClick {
                                            if (area != option && !operationsLocked) {
                                                area = option; search = null; filter = null; query = ""
                                                error = null; notice = null
                                            }
                                        }, label = { Text(option.label) }, enabled = interactive && !operationsLocked)
                                    }
                                }
                                Text(retention(area, botName, sessionTitle))
                                if (area == DocumentScope.Library) {
                                    Text("个人文件夹")
                                    FilterChip(selected = folderId.isEmpty(), onClick = focusedClick {
                                        folderId = ""; search = null; invalidatePreview()
                                    }, label = { Text("全部文件夹") })
                                    for (folder in folders) {
                                        FilterChip(selected = folderId == folder.id, onClick = focusedClick {
                                            folderId = folder.id; folderName = folder.name; search = null; invalidatePreview()
                                        }, label = { Text(folder.name) }, enabled = !operationsLocked)
                                    }
                                    OutlinedTextField(folderName, { folderName = it.take(60) }, label = { Text("文件夹名称") },
                                        enabled = !operationsLocked)
                                    Row {
                                        TextButton(enabled = folderName.isNotBlank() && !operationsLocked, onClick = {
                                            changeFolder { client.writeDocumentFolder(token, DocumentFolder(UUID.randomUUID().toString(), folderName.trim(), 0)) }
                                        }) { Text("新建文件夹") }
                                        val selected = folders.firstOrNull { it.id == folderId }
                                        if (selected != null) {
                                            TextButton(enabled = folderName.isNotBlank() && !operationsLocked, onClick = {
                                                changeFolder { client.writeDocumentFolder(token, selected.copy(name = folderName.trim())) }
                                            }) { Text("改名") }
                                            TextButton(enabled = !operationsLocked, onClick = {
                                                changeFolder { client.writeDocumentFolder(token, selected, delete = true); folderId = "" }
                                            }) { Text("删除空文件夹") }
                                        }
                                    }
                                }
                                batchReport.forEach { Text(it) }

                                Text("已选 ${selectedDocuments.size} / $MAX_SELECTED_DOCUMENTS，切换范围后保留选择。")
                                selectedDocuments.forEachIndexed { index, doc ->
                                    TextButton(enabled = interactive && !operationsLocked, onClick = focusedClick {
                                        invalidatePreview()
                                        selectedDocuments = selectedDocuments - doc
                                    }) { Text("移除第 ${index + 1} 份 · ${doc.name}") }
                                }
                                Button(enabled = selectedDocuments.isNotEmpty() && interactive && !operationsLocked,
                                    onClick = focusedClick {
                                        invalidatePreview()
                                        use = DocumentUse(selectedDocuments, DocumentMode.Ask, "")
                                        error = null
                                    }) { Text("使用所选文档") }
                                Button(enabled = !operationsLocked && interactive && listError.value == null, onClick = focusedClick {
                                    pickerScope = area
                                    error = null
                                    notice = null
                                    try {
                                        // Some file providers report CSV or Markdown as binary or text/plain.
                                        picker.launch(arrayOf("*/*"))
                                    } catch (_: Exception) {
                                        pickerScope = null
                                        error = "无法打开系统文件选择器。"
                                    }
                                }) { Text(if (staging) "正在读取本地文件…" else "选择文件…（TXT / Markdown / CSV / DOCX / PDF）") }
                                Text("每批最多 8 项，每项最多 4 MiB，逐项显示结果。扫描 PDF 可选本地 OCR。")
                                TextButton(enabled = !operationsLocked && interactive, onClick = focusedClick {
                                    refresh++; search = null; error = null
                                }) { Text("刷新清单") }
                                if (filter != null) TextButton(enabled = interactive, onClick = focusedClick { filter = null; search = null }) {
                                    Text("仅搜索「${filter?.name}」 · 清除")
                                }
                                val validQuery = query.isNotBlank() && query.codePointCount(0, query.length) <= 120 &&
                                    !hasLoneSurrogate(query) && query.none { it.isISOControl() && it !in "\r\n\t" }
                                OutlinedTextField(query, { query = it; search = null }, modifier = Modifier.fillMaxWidth(),
                                    label = { Text("从所选范围按问题检索（1–120 字符）") }, singleLine = true,
                                    enabled = !operationsLocked, isError = query.isNotBlank() && !validQuery)
                                Button(enabled = validQuery && interactive && !operationsLocked, onClick = focusedClick {
                                    search = SearchRequest(area, query, filter, if (area == DocumentScope.Library) folderId else "")
                                }) { Text("搜索原文，不调用模型") }
                            }
                            if (requestedSearch != null) {
                                val result = searchResult.value
                                item {
                                    when {
                                        searchError.value != null -> DocumentProblem(checkNotNull(searchError.value))
                                        result == null -> Text("正在查找…")
                                        result.hits.isEmpty() -> Text("没有匹配的原文；请更换关键词。")
                                        result.more -> Text("只显示前 30 个命中。可缩小关键词或在文档内搜索。")
                                        else -> Text("找到 ${result.hits.size} 处原文。")
                                    }
                                }
                                if (result != null) items(result.hits) { hit ->
                                    Card(Modifier.fillMaxWidth()) {
                                        Column(Modifier.padding(12.dp)) {
                                            Text(hit.source.name)
                                            Text(hit.excerpt)
                                            TextButton(enabled = interactive && !operationsLocked, onClick = focusedClick {
                                                read = DocumentRead(area, hit.source.documentId, hit.source.segment - 1, hit.source.segment)
                                            }) { Text("定位 · ${position(hit.source.segment, hit.source.page)}" + if (hit.source.ocr) " · OCR" else "") }
                                        }
                                    }
                                }
                            }
                            val list = rows.value
                            item {
                                when {
                                    listError.value != null -> DocumentProblem(checkNotNull(listError.value))
                                    list == null -> Text("正在读取清单…")
                                    list.isEmpty() -> Text("这个范围还没有文档。")
                                    else -> Text("${area.label} · ${list.size} 份文档", style = MaterialTheme.typography.titleMedium)
                                }
                            }
                            if (list != null) items(list.filter { area != DocumentScope.Library || folderId.isEmpty() || it.folderId == folderId }, key = { it.id }) { doc ->
                                OutlinedCard(onClick = focusedClick { read = DocumentRead(area, doc.id); error = null; notice = null },
                                    enabled = interactive && !operationsLocked, modifier = Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(12.dp)) {
                                        Text(doc.name, style = MaterialTheme.typography.titleMedium)
                                        Text("${doc.format.uppercase()} · ${doc.segmentCount} 段 · ${doc.textBytes} 字节正文")
                                        val chosen = selectedDocuments.any { it.id == doc.id }
                                        FilterChip(
                                            selected = chosen,
                                            enabled = interactive && !operationsLocked &&
                                                (chosen || selectedDocuments.size < MAX_SELECTED_DOCUMENTS),
                                            onClick = focusedClick {
                                                invalidatePreview()
                                                selectedDocuments = if (chosen) {
                                                    selectedDocuments.filterNot { it.id == doc.id }
                                                } else selectedDocuments + doc
                                            },
                                            label = { Text(if (chosen) "已选入问答" else "选入问答") },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun retention(scope: DocumentScope, botName: String, sessionTitle: String): String =
    if (scope == DocumentScope.Library) "个人库对同一账号的角色、对话和设备可见，清空对话不会删除。"
    else "临时文档只属于「$botName · $sessionTitle」，重启仍保留；清空对话或删除对话、角色、账号会清除。"

internal fun position(segment: Int, page: Int?): String =
    if (page == null) "第 ${segment} 段" else "第 ${page} 页 · 第 ${segment} 段"

@Composable
private fun DocumentText(segment: DocumentSegment, highlighted: Boolean = false) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text((if (highlighted) "原定位 · " else "") + position(segment.segment, segment.page) + if (segment.ocr) " · OCR" else "",
                color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
            SelectionContainer { Text(segment.text) }
        }
    }
}

@Composable
private fun DocumentProblem(message: String) {
    Text(message, color = MaterialTheme.colorScheme.error)
}
