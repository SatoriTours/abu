package local.abu.data

import io.ktor.http.HttpMethod
import kotlinx.serialization.json.*

private fun JsonObject.optionalString(key: String) = this[key]?.jsonPrimitive?.contentOrNull

const val MAX_DOCUMENT_UPLOAD_BYTES = 4 * 1024 * 1024

sealed interface DocumentScope {
    data class Temporary(val botId: String, val sessionId: String) : DocumentScope {
        init {
            validateBotId(botId)
            validateBotId(sessionId)
        }
    }
    data object Library : DocumentScope
}

enum class DocumentArea(internal val wire: String) {
    Temporary("temporary"), Library("library");

    fun inConversation(botId: String, sessionId: String): DocumentScope =
        if (this == Library) DocumentScope.Library else DocumentScope.Temporary(botId, sessionId)
}

enum class DocumentMode(internal val wire: String) { Ask("ask"), Summarize("summarize"), Compare("compare") }

data class DocumentInfo(
    val id: String, val name: String, val format: String, val scope: DocumentArea,
    val createdAt: String, val segmentCount: Int, val textBytes: Int, val folderId: String = "",
)

data class DocumentSegment(val segment: Int, val page: Int?, val text: String, val ocr: Boolean = false)
data class DocumentPage(val document: DocumentInfo, val segments: List<DocumentSegment>, val nextOffset: Int?)
data class DocumentSource(val documentId: String, val name: String, val scope: DocumentArea, val segment: Int, val page: Int?, val ocr: Boolean = false)
data class DocumentHit(val source: DocumentSource, val excerpt: String)
data class DocumentSearch(val hits: List<DocumentHit>, val more: Boolean)

/** Opaque server object, bound locally to the request that the user reviewed. Never printed or reconstructed. */
class DocumentSelection internal constructor(
    internal val ids: List<String>,
    private val target: DocumentScope.Temporary,
    private val content: String,
    private val receipt: JsonObject,
    private val isOwner: (ChatClient, String) -> Boolean,
) {
    val documentIds: List<String> get() = ids.toList()

    internal fun wire(client: ChatClient, token: String, botId: String, sessionId: String, message: String): JsonObject {
        if (!isOwner(client, token) || target.botId != botId || target.sessionId != sessionId || content != message) {
            throw ChatException("账号、服务器、问题或目标会话已改变，请重新预览确认", "document_selection_changed")
        }
        return receipt
    }
}

data class DocumentPreview(val selection: DocumentSelection, val document: DocumentInfo, val segments: List<DocumentSegment>)
data class DocumentPreviewGroup(val document: DocumentInfo, val segments: List<DocumentSegment>)
data class GroupedDocumentPreview(val selection: DocumentSelection, val documents: List<DocumentPreviewGroup>)

private const val MAX_SEGMENTS = 512
private const val MAX_DOCUMENT_TEXT_BYTES = 256 * 1024
const val MAX_SELECTED_DOCUMENTS = 4
private const val MAX_PREVIEW_BYTES = 4L * 1024 * 1024
private const val MAX_PREVIEW_RUNES = 524_288
private const val MATERIAL_CHUNK_RUNES = 3_800
private const val MAX_MATERIAL_MESSAGES = 198
private val documentKey = Regex("[A-Za-z0-9_-]{1,128}")
private val selectionKey = Regex("[A-Za-z0-9_-]{46,5600}")
private fun documentId(id: String) = id.also { require(it.length >= 30 && it.startsWith("doc-") && documentKey.matches(it)) }
private fun uploadKey(id: String) = id.also { require(documentKey.matches(it)) }
private fun DocumentScope.query(): List<Pair<String, String>> = when (this) {
    is DocumentScope.Temporary -> listOf("botId" to botId, "sessionId" to sessionId)
    DocumentScope.Library -> listOf("scope" to "library")
}
private val DocumentScope.area: DocumentArea
    get() = if (this == DocumentScope.Library) DocumentArea.Library else DocumentArea.Temporary

private fun JsonObject.area() = DocumentArea.entries.single { it.wire == string("scope") }
private fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.let { require(!it.isString); it.int }
private fun JsonObject.optionalNumber(key: String) = if (key in this) number(key) else null
private fun JsonObject.flag(key: String) = getValue(key).jsonPrimitive.let { require(!it.isString); it.boolean }
private fun JsonObject.position() = number("segment").also { require(it in 1..MAX_SEGMENTS) }
private fun JsonObject.page() = optionalNumber("page")?.also { require(it > 0) }
private fun String.safeDocumentName() = also {
    require(it.isNotBlank() && it == it.trim() && botCodePoints(it) in 1..120 &&
        it.none { c -> c in "/\\:" || c.isISOControl() || c.category == CharCategory.FORMAT })
}
private fun JsonObject.document(expected: DocumentArea? = null): DocumentInfo = DocumentInfo(
    documentId(string("id")), string("name").safeDocumentName(),
    string("format").also { require(it in setOf("txt", "md", "csv", "docx", "pdf")) },
    area().also { require(expected == null || it == expected) },
    string("createdAt").also { require(it.length in 1..64) },
    number("segmentCount").also { require(it in 1..MAX_SEGMENTS) },
    number("textBytes").also { require(it in 1..MAX_DOCUMENT_TEXT_BYTES) },
    optionalString("folderId").orEmpty(),
)

private fun JsonObject.segments() = getValue("segments").jsonArray.also { require(it.size <= MAX_SEGMENTS) }.map {
    val row = it.jsonObject
    DocumentSegment(row.position(), row.page(), row.string("text").also { text -> require(botCodePoints(text) in 1..1000) }, "ocr" in row && row.flag("ocr"))
}

private fun JsonObject.source() = DocumentSource(
    documentId(string("documentId")), string("name").safeDocumentName(), area(), position(), page(), "ocr" in this && flag("ocr"),
)

internal fun JsonObject.documentSources(): List<DocumentSource> =
    this["documentSources"]?.jsonArray.orEmpty().also { require(it.size <= MAX_SELECTED_DOCUMENTS * MAX_SEGMENTS) }
        .map { it.jsonObject.source() }.also { rows ->
            val groups = rows.groupBy { it.documentId }
            require(groups.size <= MAX_SELECTED_DOCUMENTS)
            require(groups.values.flatten() == rows)
            groups.values.forEach { group ->
                val first = group.first()
                require(group.size <= MAX_SEGMENTS && group.all { it.scope == first.scope && it.name == first.name })
                require(group.zipWithNext().all { (a, b) -> a.segment < b.segment })
            }
        }

internal fun JsonObject.messageDocumentIds(): List<String> =
    this["document"]?.jsonObject?.let { receipt ->
        if ("id" in receipt) {
            require("documentIds" !in receipt)
            listOf(documentId(receipt.string("id")))
        } else receipt.documentIds()
    }.orEmpty()

private fun JsonObject.documentIds() = getValue("documentIds").jsonArray.also {
    require(it.size in 1..MAX_SELECTED_DOCUMENTS)
}.map { value ->
    val id = value.jsonPrimitive
    require(id.isString)
    documentId(id.content)
}.also { require(it.distinct() == it) }

suspend fun ChatClient.importDocument(
    token: String, scope: DocumentScope, name: String, uploadId: String, bytes: ByteArray, folderId: String = "", ocr: String = "",
): DocumentInfo {
    if (bytes.size > MAX_DOCUMENT_UPLOAD_BYTES) throw ChatException("文件超过 4 MiB 上限", "document_limit")
    if (bytes.isEmpty()) throw ChatException("文件没有可读正文", "empty_document")
    return request(token, HttpMethod.Post, "documents", query = scope.query() +
        listOf("name" to name.safeDocumentName(), "uploadId" to uploadKey(uploadId)) +
        folderId.takeIf(String::isNotEmpty)?.let { listOf("folder" to uploadKey(it)) }.orEmpty() +
        ocr.takeIf(String::isNotEmpty)?.let { listOf("ocr" to it) }.orEmpty(), acceptCreated = true, rawBody = bytes) {
        it.document(scope.area).also { doc -> require(doc.name == name) }
    }
}

suspend fun ChatClient.listDocuments(token: String, scope: DocumentScope): List<DocumentInfo> =
    request(token, HttpMethod.Get, "documents", query = scope.query()) {
        it.getValue("documents").jsonArray.also { rows -> require(rows.size <= if (scope == DocumentScope.Library) 32 else 8) }
            .map { row -> row.jsonObject.document(scope.area) }
            .also { rows -> require(rows.distinctBy(DocumentInfo::id).size == rows.size) }
    }

suspend fun ChatClient.readDocument(
    token: String, scope: DocumentScope, id: String, offset: Int = 0, limit: Int = 20,
): DocumentPage {
    require(offset in 0..MAX_SEGMENTS && limit in 1..50)
    return request(token, HttpMethod.Get, "documents/${documentId(id)}",
        query = scope.query() + listOf("offset" to offset.toString(), "limit" to limit.toString()), limit = 384L * 1024) { root ->
        val doc = root.document(scope.area)
        val segments = root.segments()
        val end = minOf(offset + limit, doc.segmentCount)
        val next = root.optionalNumber("nextOffset")
        require(doc.id == id && segments.size == end - minOf(offset, doc.segmentCount))
        require(segments.withIndex().all { (i, segment) -> segment.segment == offset + i + 1 })
        require(next == end.takeIf { it < doc.segmentCount })
        DocumentPage(doc, segments, next)
    }
}

suspend fun ChatClient.searchDocuments(
    token: String, scope: DocumentScope, query: String, id: String? = null, byQuestion: Boolean = false, folderId: String = "",
): DocumentSearch {
    require(query.isNotBlank() && botCodePoints(query) in 1..120 &&
        query.none { it.isISOControl() && it !in "\r\n\t" })
    val filter = id?.let { listOf("documentId" to documentId(it)) }.orEmpty()
    return request(token, HttpMethod.Get, "documents/search", query = scope.query() + ("q" to query) + filter +
        (if (byQuestion) listOf("mode" to "question") else emptyList()) +
        folderId.takeIf(String::isNotEmpty)?.let { listOf("folder" to uploadKey(it)) }.orEmpty(),
        limit = 256L * 1024) {
        val hits = it.getValue("hits").jsonArray.also { rows -> require(rows.size <= 30) }.map { row ->
            val hit = row.jsonObject
            val source = hit.source()
            require(source.scope == scope.area && (id == null || source.documentId == id))
            DocumentHit(source, hit.string("excerpt").also { s -> require(botCodePoints(s) in 1..1000) })
        }
        DocumentSearch(hits, it.flag("more"))
    }
}

suspend fun ChatClient.copyDocumentToLibrary(
    token: String, source: DocumentScope.Temporary, id: String, uploadId: String,
): DocumentInfo = request(token, HttpMethod.Post, "documents/${documentId(id)}/library",
    query = source.query() + ("uploadId" to uploadKey(uploadId)), acceptCreated = true) {
    it.document(DocumentArea.Library).also { doc -> require(doc.id != id) }
}

suspend fun ChatClient.deleteDocument(token: String, scope: DocumentScope, id: String) {
    request(token, HttpMethod.Delete, "documents/${documentId(id)}", query = scope.query()) {
        require(it.string("id") == id && it.flag("deleted"))
    }
}

suspend fun ChatClient.previewDocument(
    token: String, target: DocumentScope.Temporary, id: String, mode: DocumentMode,
    content: String, modelId: String, destinationId: String,
): DocumentPreview {
    require(mode != DocumentMode.Compare)
    val grouped = previewSelection(token, target, listOf(id), mode, content, modelId, destinationId, legacy = true)
    val group = grouped.documents.single()
    return DocumentPreview(grouped.selection, group.document, group.segments)
}

suspend fun ChatClient.previewDocuments(
    token: String, target: DocumentScope.Temporary, ids: List<String>, mode: DocumentMode,
    content: String, modelId: String, destinationId: String,
): GroupedDocumentPreview =
    previewSelection(token, target, ids.toList(), mode, content, modelId, destinationId, legacy = false)

private suspend fun ChatClient.previewSelection(
    token: String, target: DocumentScope.Temporary, ids: List<String>, mode: DocumentMode,
    content: String, modelId: String, destinationId: String, legacy: Boolean,
): GroupedDocumentPreview {
    require(ids.size in 1..MAX_SELECTED_DOCUMENTS && ids.distinct() == ids)
    ids.forEach(::documentId)
    require(mode != DocumentMode.Compare || ids.size >= 2)
    require(content.isNotBlank() && botCodePoints(content) in 1..4000)
    if (modelId.isNotEmpty()) validateBotId(modelId)
    requirePreviewDestination(destinationId)
    val body = buildJsonObject {
        put("botId", target.botId)
        put("sessionId", target.sessionId)
        if (!legacy) put("documentIds", buildJsonArray { ids.forEach { add(it) } })
        put("mode", mode.wire)
        put("content", content)
        put("modelId", modelId)
        put("destinationId", destinationId)
    }
    val previewEndpoint = endpoint()
    val path = if (legacy) "documents/${ids.single()}/preview" else "documents/preview"
    return request(token, HttpMethod.Post, path, body, limit = MAX_PREVIEW_BYTES) { root ->
        val receipt = root.getValue("selection").jsonObject
        val idField = if (legacy) "id" else "documentIds"
        require(receipt.keys == setOf(idField, "mode", "modelId", "destinationId", "selectionId"))
        val receivedIds = if (legacy) listOf(receipt.string("id")) else receipt.documentIds()
        require(receivedIds == ids && receipt.string("mode") == mode.wire &&
            receipt.string("modelId") == modelId && receipt.string("destinationId") == destinationId &&
            selectionKey.matches(receipt.string("selectionId")))
        val maxReceiptBytes = 32 + if (legacy) MAX_SEGMENTS * 2 else (MAX_SEGMENTS + 1) * 2 * ids.size
        require(receipt.string("selectionId").length <= (maxReceiptBytes * 4 + 2) / 3)
        val groups = if (legacy) listOf(root) else root.getValue("documents").jsonArray.also {
            require(it.size == ids.size)
        }.map { it.jsonObject }
        val documents = groups.map { group ->
            val doc = group.getValue("document").jsonObject.document()
            val segments = group.segments()
            require(segments.isNotEmpty() && segments.all {
                it.segment <= doc.segmentCount && (it.page != null) == (doc.format == "pdf")
            } && segments.zipWithNext().all { (a, b) ->
                a.segment < b.segment && (a.page ?: 0) <= (b.page ?: 0)
            })
            require(segments.sumOf { it.text.encodeToByteArray().size } <= doc.textBytes)
            require(if (mode == DocumentMode.Ask) segments.size <= 6 else segments.size == doc.segmentCount)
            DocumentPreviewGroup(doc, segments)
        }
        require(documents.map { it.document.id } == ids)
        validateMaterialBudget(documents)
        val selection = DocumentSelection(ids, target, content, receipt) { client, liveToken ->
            client === this && token == liveToken && client.endpoint() == previewEndpoint
        }
        GroupedDocumentPreview(selection, documents)
    }
}

private fun validateMaterialBudget(documents: List<DocumentPreviewGroup>) {
    var runes = 0
    var chunkRunes = 0
    var chunks = 1
    documents.forEachIndexed { index, group ->
        for (part in group.segments) {
            val page = part.page?.let { "（第 $it 页）" }.orEmpty()
            val header = "\n资料 ${index + 1}：${group.document.name}，第 ${part.segment} 段$page\n"
            val length = botCodePoints(header) + botCodePoints(part.text)
            runes += length
            require(runes <= MAX_PREVIEW_RUNES && length <= MATERIAL_CHUNK_RUNES)
            if (chunkRunes + length > MATERIAL_CHUNK_RUNES) {
                require(++chunks <= MAX_MATERIAL_MESSAGES)
                chunkRunes = 0
            }
            chunkRunes += length
        }
    }
}

internal val documentErrors = setOf(
    "invalid_document", "empty_document", "pdf_encrypted", "pdf_no_text", "pdf_ocr_unavailable", "pdf_ocr_failed", "pdf_ocr_limit", "pdf_ocr_no_text", "document_folder_in_use", "pdf_extraction_timeout", "unsafe_document", "unsupported_document_format", "pdf_extraction_unavailable",
    "invalid_document_name", "invalid_document_upload_id", "invalid_document_query", "invalid_document_scope",
    "invalid_document_id", "invalid_document_page", "invalid_document_copy", "invalid_document_search", "invalid_document_preview",
    "document_limit", "document_quota", "document_busy", "document_no_match", "document_summary_limit",
    "document_upload_conflict", "document_not_found", "document_scope_changed", "document_selection_changed",
    "document_in_use", "document_repreview_required", "document_source_conflict", "invalid_document_selection",
)

internal fun documentErrorMessage(code: String): String? = when (code) {
    "pdf_extraction_unavailable" -> "服务器暂不支持整本 PDF 导入；可在旧附件入口选择单页发送"
    "documents_unavailable" -> "当前服务器不支持文档与知识库（请更新服务器）；旧附件功能不受影响"
    "invalid_document_name" -> "文件名不合法，请重命名后重新选择"
    "unsupported_document_format" -> "只支持 TXT、Markdown、CSV、DOCX 和 PDF"
    "pdf_encrypted" -> "PDF 已加密，无法提取正文。"
    "pdf_no_text" -> "PDF 有无法提取文字的页。可重选文件并明确开启本地 OCR。"
    "pdf_ocr_unavailable" -> "服务器没有可用的 Tesseract 或当前语言包，请安装后按原回执重试。"
    "pdf_ocr_no_text" -> "至少一页没有识别到文字，整份文件未入库，请检查扫描质量或语言。"
    "pdf_ocr_limit" -> "OCR 最多处理 12 个扫描页，请拆分文件再导入。"
    "pdf_ocr_failed" -> "本地 OCR 失败，整份文件未入库。"
    "document_folder_in_use" -> "请先移出文件夹内的文档。"
    "pdf_extraction_timeout" -> "服务器未能完整提取 PDF 正文，请拆分后重试。"
    "document_limit" -> "文件或解析正文超过文档上限，未导入；请拆分后再试"
    "invalid_document" -> "文件损坏、格式不符或不是有效的 UTF-8 文本"
    "empty_document" -> "文件没有可读正文"
    "unsafe_document" -> "文档结构不安全或超出解压限制，未导入"
    "document_quota" -> "已达文档或操作额度；文档额度可通过删除腾出，操作回执额度不会随删除恢复"
    "document_busy" -> "文档服务繁忙；稍后可重试同一操作"
    "document_no_match" -> "至少一份所选文档没有实质命中；请换更明确的关键词（未调用模型）"
    "document_summary_limit" -> "所选全文超出材料上限，未截断也未调用模型；可改用关键词提问"
    "document_upload_conflict" -> "原操作与当前内容或范围不一致，也可能已删除；请刷新核对，不会复活原文档"
    "document_not_found" -> "原文档已删除或在原范围不可用"
    "document_in_use" -> "该文档正在生成回复；请等待或取消该轮后再删除"
    "document_scope_changed", "document_selection_changed", "document_repreview_required" -> "文档或预览已失效，请刷新并重新预览确认"
    "document_source_conflict" -> "文档问答轮次不支持引用或用于定向协作"
    in documentErrors -> "文档参数无效，请重新选择或预览"
    else -> null
}

data class DocumentFolder(val id: String, val name: String, val revision: Long)
suspend fun ChatClient.documentFolders(token: String): List<DocumentFolder> =
    request(token, HttpMethod.Get, "documents/folders") { result ->
        result.getValue("folders").jsonArray.map { element ->
            val row = element.jsonObject
            DocumentFolder(uploadKey(row.string("id")), row.string("name"), row.getValue("revision").jsonPrimitive.long)
        }
    }

suspend fun ChatClient.writeDocumentFolder(token: String, folder: DocumentFolder, delete: Boolean = false) {
    val method = if (delete) HttpMethod.Delete else if (folder.revision == 0L) HttpMethod.Post else HttpMethod.Put
    val path = "documents/folders" + if (method == HttpMethod.Post) "" else "/" + uploadKey(folder.id)
    request(token, method, path, buildJsonObject {
        put("id",folder.id); put("name",folder.name); put("revision",folder.revision)
    }, acceptCreated = true) { Unit }
}

suspend fun ChatClient.moveLibraryDocument(token: String, doc: DocumentInfo, folder: String): DocumentInfo =
    request(token, HttpMethod.Put, "documents/folder-moves/${documentId(doc.id)}", buildJsonObject {
        put("folderId", folder); put("previous", doc.folderId)
    }) { it.document(DocumentArea.Library) }
