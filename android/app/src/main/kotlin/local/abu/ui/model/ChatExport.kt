package local.abu.ui.model

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import local.abu.data.ChatException
import local.abu.data.ChatHistory
import local.abu.data.DocumentPage
import local.abu.data.DocumentScope
import local.abu.data.DocumentSource
import java.io.Writer

internal suspend fun writeChatExport(
    output: Writer,
    botId: String,
    sessionId: String,
    title: String,
    credential: String,
    history: suspend (before: String?) -> ChatHistory,
    readDocument: suspend (scope: DocumentScope, id: String, offset: Int, limit: Int) -> DocumentPage,
) {
    fun line(text: String = "") {
        output.write(if (credential.isEmpty()) text else text.replace(credential, "[凭证已省略]"))
        output.write("\n")
    }

    line("Abu 会话导出 · $title")
    line("角色 $botId · 会话 $sessionId")
    line("按服务端记录从新到旧导出。引用通过本文件中的消息 ID 对照。")
    line("附件只包含服务历史提供的名称，文档来源包含可读取的引用段落。")
    var before: String? = null
    val seenCursors = mutableSetOf<String>()
    val seenMessages = mutableSetOf<String>()
    do {
        currentCoroutineContext().ensureActive()
        val page = history(before)
        if (!page.supportsPaging) throw ChatException("当前服务不支持完整历史分页，请升级服务后导出。", "export_paging_unavailable")
        require(page.sessionId == sessionId && page.messages.all { it.botId == botId && it.sessionId == sessionId })
        require(!page.hasMore || page.messages.isNotEmpty())
        for (message in page.messages.asReversed()) {
            currentCoroutineContext().ensureActive()
            require(seenMessages.add(message.id))
            line()
            line("── ${message.createdAt} · 消息 ${message.id} ──")
            line(message.content)
            if (message.reply.isNotEmpty() || message.replyStatus.isNotEmpty()) {
                line("回复" + message.replyStatus.takeIf(String::isNotEmpty)?.let { "（$it）" }.orEmpty())
                line(message.reply)
            }
            if (message.materialName.isNotEmpty()) line("附件 · ${message.materialName}（历史接口仅提供文件名）")
            if (message.quoteId.isNotEmpty()) line("引用消息 · ${message.quoteId}（原文见对应消息，删除后无法读取）")
            if (message.reminderPlanId.isNotEmpty()) line("关联提醒 · ${message.reminderPlanId}")
            if (message.taskDeliveryId.isNotEmpty()) line("任务投递 · ${message.taskDeliveryId}")
            if (message.documentSources.isEmpty()) {
                message.selectedDocumentIds.forEach { line("关联文档 · $it（历史未提供引用段落位置）") }
            }
            val citations = ExportCitationPages(botId, sessionId, readDocument)
            for (source in message.documentSources.distinct()) {
                currentCoroutineContext().ensureActive()
                val area = if (source.scope.inConversation(botId, sessionId) == DocumentScope.Library) "个人库" else "当前会话"
                val pageLabel = source.page?.let { " · 第 ${it} 页" }.orEmpty()
                line("文档来源 · $area · ${source.name} · ${source.documentId} · 段 ${source.segment}$pageLabel")
                line(citations.read(source))
            }
            for (step in message.lookup) {
                line("查询来源 · ${step.tool} · ${step.status}")
                step.sources.forEach { line(it.substringBefore('?')) }
            }
        }
        before = if (page.hasMore) {
            checkNotNull(page.nextBefore).also { require(it == page.messages.first().id && seenCursors.add(it)) }
        } else null
    } while (before != null)
}

private const val EXPORT_DOCUMENT_PAGE_SIZE = 50

/** Holds one page of the current message, never caches text across turns or exports. */
private class ExportCitationPages(
    private val botId: String,
    private val sessionId: String,
    private val readDocument: suspend (DocumentScope, String, Int, Int) -> DocumentPage,
) {
    private data class DocumentKey(val scope: DocumentScope, val id: String)
    private var document: DocumentKey? = null
    private var offset = -1
    private var page: DocumentPage? = null
    private var missing: String? = null

    suspend fun read(source: DocumentSource): String {
        val key = DocumentKey(source.scope.inConversation(botId, sessionId), source.documentId)
        if (document != key) {
            document = key
            offset = -1
            page = null
            missing = null
        }
        missing?.let { return it }
        val requested = (source.segment - 1) / EXPORT_DOCUMENT_PAGE_SIZE * EXPORT_DOCUMENT_PAGE_SIZE
        if (requested != offset) {
            page = try {
                readDocument(key.scope, key.id, requested, EXPORT_DOCUMENT_PAGE_SIZE)
            } catch (e: ChatException) {
                currentCoroutineContext().ensureActive()
                val explanation = when {
                    e.code == "document_not_found" || e.code == "session_not_found" ->
                        "原文不可用（来源已删除或不再属于原范围）"
                    e.code == "documents_unavailable" || e.statusCode == 404 ->
                        "原文不可用（服务未提供此来源）"
                    else -> throw e
                }
                missing = explanation
                return explanation
            }
            currentCoroutineContext().ensureActive()
            offset = requested
        }
        val found = checkNotNull(page)
        val segment = found.segments.getOrNull(source.segment - 1 - requested)
        return if (found.document.id == key.id && found.document.scope == source.scope &&
            found.document.name == source.name && segment?.segment == source.segment && segment.page == source.page
        ) segment.text else "原文不可用（文档或段落定位已变化）"
    }
}
