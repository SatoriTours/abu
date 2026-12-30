package local.abu.data

import io.ktor.client.HttpClient
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.readByteArray
import kotlinx.serialization.json.*
import kotlin.coroutines.cancellation.CancellationException

const val DEFAULT_SESSION_ID = "default"

data class LookupHandoff(
    val id: String, val url: String, val revision: Long, val expires: Long, val opened: Boolean,
)

data class LookupStep(
    val tool: String, val status: String, val sources: List<String>,
    val route: String = "", val handoff: LookupHandoff? = null,
)

internal fun publicSource(raw: String): String {
    require(raw.startsWith("https://") && raw.length <= 2048 && raw.none { it.isWhitespace() || it.isISOControl() || it == '\\' })
    val parsed = Url(raw)
    require(parsed.host.isNotBlank() && parsed.user == null && parsed.password == null && parsed.port == 443 && '#' !in raw)
    return raw
}

data class ChatMessage(
    val id: String, val content: String, val createdAt: String,
    val reply: String = "", val replyStatus: String = "", val botId: String = DEFAULT_BOT_ID,
    val sessionId: String = DEFAULT_SESSION_ID,
    val materialName: String = "", val quoteId: String = "", val reminderPlanId: String = "",
    /** Set on a turn written by a finished scheduled task; rendered as a delivery, not user text. */
    val taskDeliveryId: String = "",
    val runId: String? = null,
    val lookup: List<LookupStep> = emptyList(),
    val usesSource: Boolean = false,
    val documentId: String? = null,
    val documentSources: List<DocumentSource> = emptyList(),
    val documentIds: List<String> = emptyList(),
    val replyModel: String = "",
    val answerId: String = "",
    val answers: List<ChatAnswerLabel> = emptyList(),
    val bookmarked: Boolean = false,
    val routingRevision: String = "",
    val forwarded: Boolean = false,
    val fallbackAllowed: Boolean = false,
    val fallbackFrom: String = "",
) {
    val selectedDocumentIds get() = documentIds.ifEmpty { listOfNotNull(documentId) }
    val isDocumentTurn get() = documentId != null || documentIds.isNotEmpty() || documentSources.isNotEmpty()
}

data class ChatAnswerLabel(val id: String, val model: String)
data class ChatForwardPreview(val target: String, val content: String, val confirmation: String)
data class ReplyFallbackChoices(val original: String, val options: List<RoleModel>)
data class ReplyFallbackPreview(
    val target: RoleModel, val model: String, val question: String, val original: String,
    val confirmation: String, val runId: String, val routingRevision: String,
)

data class ChatSearchFilter(
    val query: String, val botId: String, val sessionId: String? = null,
    val from: String? = null, val to: String? = null, val limit: Int = 20,
    val allRoles: Boolean = false, val bookmarked: Boolean = false,
)

data class ChatSearchHit(
    val messageId: String, val sessionId: String, val createdAt: String, val match: String, val excerpt: String,
    val botId: String = "",
)

data class ChatSearchPage(val hits: List<ChatSearchHit>, val nextCursor: String?)

data class ChatRevision(val version: String, val unread: Boolean)
data class ChatSync(val cursor: String, val directory: String, val sessions: Map<String, ChatRevision>)

data class ChatHistory(
    val messages: List<ChatMessage>, val modelConfigured: Boolean,
    val sessionId: String = DEFAULT_SESSION_ID, val hasMore: Boolean = false, val nextBefore: String? = null,
    val supportsPaging: Boolean = true,
)

/** One named conversation of one role, as reported by the server. */
data class ChatSessionInfo(
    val id: String, val botId: String, val title: String, val createdAt: String, val updatedAt: String,
    /** Empty source means a legacy session that still follows the role model. */
    val modelSource: String = "",
    /** Set only when modelSource is "selected"; "default" means the server default model. */
    val modelId: String = "",
    val routingRevision: String = "",
    val pinned: Boolean = false,
    val favorite: Boolean = false,
    val archived: Boolean = false,
    val aiTitle: Boolean = false,
    val manualTitle: Boolean = false,
    val temporary: Boolean = false,
) {
    val followsRoleModel: Boolean get() = modelSource.isEmpty()
    val followsServerDefault: Boolean get() = modelSource == MODEL_SOURCE_DEFAULT
    val hasSelectedModel: Boolean get() = modelSource == MODEL_SOURCE_SELECTED

    companion object {
        const val MODEL_SOURCE_DEFAULT = "default"
        const val MODEL_SOURCE_SELECTED = "selected"
    }
}

internal expect fun transientHistoryTransport(failure: Exception): Boolean

class ChatException(message: String, val code: String = "http_error", val statusCode: Int? = null) : Exception(message)

class ChatClient(
    private val client: HttpClient,
    // Resolved per request so a changed setting reaches the client that already exists.
    private val baseUrl: () -> String = { DEFAULT_SERVER_BASE_URL },
) {
    suspend fun modelUsage(token: String, bot: String, session: String): JsonObject =
        request(token, HttpMethod.Get, "model-usage", query = queryOf("botId" to bot, "sessionId" to session),
            limit = 512L * 1024, apiRoot = true) { it }

    suspend fun roleInference(token: String, bot: String, edit: JsonObject? = null): JsonObject =
        request(token, if (edit == null) HttpMethod.Get else HttpMethod.Put, "bots/" + validateBotId(bot) + "/inference",
            edit, apiRoot = true) { it }

    suspend fun compareModels(token: String, bot: String, session: String, id: String, question: String,
        models: List<RoleModel>): JsonObject =
        request(token, HttpMethod.Post, "model-comparison", buildJsonObject {
            put("botId", validateBotId(bot)); put("sessionId", validateSessionId(session))
            put("id", validateRunId(id)); put("question", question); put("confirm", true)
            putJsonArray("targets") { models.forEach { model -> addJsonObject {
                put("id", model.id); put("destinationId", model.destinationId)
            } } }
        }, limit = 512L * 1024) { it }

    suspend fun history(token: String, botId: String? = null, sessionId: String? = null): List<ChatMessage> =
        loadHistory(token, botId, sessionId).messages

    suspend fun loadHistory(
        token: String, botId: String? = null, sessionId: String? = null,
        before: String? = null, limit: Int? = null,
    ): ChatHistory {
        botId?.let(::validateBotId)
        sessionId?.let(::validateSessionId)
        before?.let(::validateMessageId)
        if (limit != null && limit !in 1..MAX_PAGE_LIMIT) {
            throw ChatException("分页条数需为 1 到 " + MAX_PAGE_LIMIT, "invalid_message")
        }
        val scope = botId ?: DEFAULT_BOT_ID
        val sessionScope = sessionId ?: DEFAULT_SESSION_ID
        suspend fun load(pageLimit: Int?): ChatHistory {
            val query = queryOf(
                "botId" to botId, "sessionId" to sessionId, "before" to before, "limit" to pageLimit?.toString(),
            )
            return request(token, HttpMethod.Get, "messages", query = query, limit = 10L * 1024 * 1024) { root ->
                val rows = root.getValue("messages").jsonArray
                require(rows.size <= MAX_PAGE_LIMIT)
                val configured = root.getValue("modelConfigured").jsonPrimitive
                require(!configured.isString)
                val wired = if ("sessionId" in root) validateSessionId(root.string("sessionId")) else DEFAULT_SESSION_ID
                // A page that belongs to another conversation must never be shown as this one.
                require(wired == sessionScope)
                val supportsPaging = "hasMore" in root
                val hasMore = supportsPaging && root.booleanFlag("hasMore")
                val nextBefore = if ("nextBefore" in root) root.string("nextBefore").ifEmpty { null } else null
                if (pageLimit != limit) {
                    require(rows.size <= checkNotNull(pageLimit))
                    if (hasMore) require(nextBefore == rows.first().jsonObject.string("id") && nextBefore != before)
                } else if (hasMore) require(nextBefore != null)
                ChatHistory(rows.map { parse(it.jsonObject, scope, sessionScope) }, configured.boolean, wired, hasMore, nextBefore, supportsPaging)
            }
        }
        var pageLimit = limit
        while (true) {
            try {
                val page = load(pageLimit)
                if (pageLimit != limit && !page.supportsPaging) {
                    throw ChatException("服务未提供历史分页信息，无法确认记录范围", "history_paging_unavailable")
                }
                return page
            } catch (e: ChatException) {
                // Keep the legacy request intact until its response exceeds the byte budget.
                if (e.code != "response_too_large" || e.statusCode != 200 || pageLimit == 1) throw e
                pageLimit = if (pageLimit == null || pageLimit > 8) 8 else 1
            }
        }
    }

    suspend fun searchHistory(token: String, filter: ChatSearchFilter, cursor: String? = null): ChatSearchPage {
        if ((!filter.bookmarked || filter.query.isNotEmpty()) &&
            (filter.query.isBlank() || titleLength(filter.query) !in 1..120 || filter.query.any { it.isISOControl() })) {
            throw ChatException("请输入 1 至 120 个字符的搜索词", "invalid_search")
        }
        validateBotId(filter.botId)
        filter.sessionId?.let(::validateSessionId)
        require(filter.limit in 1..50)
        val previous = cursor?.let(::searchCursor)
        val payload = buildJsonObject {
            put("query", filter.query)
            if (filter.allRoles) put("allRoles", true) else put("botId", filter.botId)
            if (filter.bookmarked) put("bookmarked", true)
            filter.sessionId?.let { put("sessionId", it) }
            filter.from?.let { put("from", it) }
            filter.to?.let { put("to", it) }
            put("limit", filter.limit)
            cursor?.let { put("cursor", it) }
        }
        return request(token, HttpMethod.Post, "search", payload) { root ->
            val responseSession = if ("sessionId" in root) validateSessionId(root.string("sessionId")) else null
            require(responseSession == filter.sessionId)
            val hits = root.getValue("hits").jsonArray.also { require(it.size <= filter.limit) }.map { row ->
                val hit = row.jsonObject
                ChatSearchHit(
                    validateMessageId(hit.string("messageId")),
                    validateSessionId(hit.string("sessionId")),
                    hit.string("createdAt").also { require(it.length in 1..48) },
                    hit.string("match").also { require(it == "content" || it == "reply") },
                    hit.string("excerpt").also { require(titleLength(it) in 1..120) },
                    if (filter.allRoles) validateBotId(hit.string("botId")) else "",
                ).also { require(responseSession == null || it.sessionId == responseSession) }
            }
            require(hits.distinctBy { Triple(it.botId, it.sessionId, it.messageId) }.size == hits.size)
            val next = if ("nextCursor" in root) root.string("nextCursor") else null
            require(root.booleanFlag("hasMore") == (next != null))
            if (next != null) {
                val sequence = searchCursor(next)
                require(hits.isNotEmpty() && (previous == null || sequence < previous))
            }
            ChatSearchPage(hits, next)
        }
    }

    private fun searchCursor(cursor: String): Long =
        cursor.toLongOrNull()?.takeIf { it > 0 && it.toString() == cursor }
            ?: throw ChatException("搜索分页已失效，请重新搜索", "invalid_cursor")

    private fun syncKey(key: String) = key.also {
        require(it.length in 1..128 && it.all { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_' })
    }

    suspend fun syncChat(token: String, botId: String, cursor: String? = null): ChatSync {
        validateBotId(botId)
        val query = queryOf("botId" to botId, "cursor" to cursor?.let(::syncKey))
        return request(token, HttpMethod.Get, "sync", query = query) { root ->
            val rows = root.getValue("sessions").jsonArray
            require(rows.size in 1..MAX_SESSIONS)
            val revisions = rows.associate { element ->
                val row = element.jsonObject
                require(row.string("botId") == botId)
                validateSessionId(row.string("sessionId")) to
                    ChatRevision(syncKey(row.string("version")), row.booleanFlag("unread"))
            }
            require(revisions.size == rows.size && DEFAULT_SESSION_ID in revisions)
            ChatSync(syncKey(root.string("cursor")), syncKey(root.string("directory")), revisions)
        }
    }

    suspend fun readChat(token: String, botId: String, sessionId: String, version: String) {
        validateBotId(botId)
        request(token, HttpMethod.Post, "read", buildJsonObject {
            put("botId", botId)
            put("sessionId", validateSessionId(sessionId))
            put("version", syncKey(version))
        }) { require(it.booleanFlag("read")) }
    }

    suspend fun listSessions(token: String, botId: String? = null): List<ChatSessionInfo> {
        botId?.let(::validateBotId)
        return request(token, HttpMethod.Get, "sessions", query = queryOf("botId" to botId)) { root ->
            val rows = root.getValue("sessions").jsonArray
            require(rows.size in 1..MAX_SESSIONS)
            val sessions = rows.map { parseSession(it.jsonObject) }
            require(sessions.distinctBy { it.id }.size == sessions.size)
            require(sessions.any { it.id == DEFAULT_SESSION_ID })
            require(botId == null || sessions.all { it.botId == botId })
            sessions
        }
    }

    suspend fun createSession(
        token: String, id: String, title: String? = null, botId: String? = null,
        modelSource: String? = null, modelId: String? = null, temporary: Boolean = false,
    ): ChatSessionInfo {
        validateSessionId(id)
        if (id == DEFAULT_SESSION_ID) throw ChatException("默认对话不能新建", "invalid_session")
        val requested = title?.takeIf { it.isNotEmpty() }?.let(::validateTitle)
        botId?.let(::validateBotId)
        validateModelChoice(modelSource, modelId)
        val payload = buildJsonObject {
            put("id", id)
            if (temporary) put("temporary", true)
            if (requested != null) put("title", requested)
            if (botId != null) put("botId", botId)
            if (modelSource != null) put("modelSource", modelSource)
            if (modelId != null) put("modelId", modelId)
        }
        return request(token, HttpMethod.Post, "sessions", payload, acceptCreated = true) { root ->
            parseSession(root).also {
                require(it.id == id && it.temporary == temporary && (botId == null || it.botId == botId))
                require(modelSource == null || (it.modelSource == modelSource && it.modelId == modelId.orEmpty()))
            }
        }
    }

    /** Snapshots the conversation's model choice, including the implicit default session. */
    suspend fun setSessionModel(
        token: String, sessionId: String, modelSource: String, modelId: String = "", botId: String? = null,
        confirmRevision: String? = null, expectedDestination: String = "",
    ): ChatSessionInfo {
        validateSessionId(sessionId)
        botId?.let(::validateBotId)
        validateModelChoice(modelSource, modelId)
        val payload = buildJsonObject {
            put("modelSource", modelSource)
            put("modelId", modelId)
            if (confirmRevision != null) {
                put("confirm", true)
                put("routingRevision", confirmRevision)
                if (expectedDestination.isNotEmpty()) put("destinationId", expectedDestination)
            }
            if (botId != null) put("botId", botId)
        }
        return request(token, HttpMethod.Put,
            "sessions/" + sessionId.encodeURLPathPart() + "/model", payload) { root ->
            parseSession(root).also {
                require(it.id == sessionId && it.modelSource == modelSource && it.modelId == modelId)
            }
        }
    }

    suspend fun updateSession(token: String, botId: String, sessionId: String, field: String, enabled: Boolean): ChatSessionInfo {
        require(field in setOf("pinned", "favorite", "archived", "aiTitle"))
        val body = buildJsonObject { put("botId", validateBotId(botId)); put(field, enabled) }
        return request(token, HttpMethod.Patch, "sessions/" + validateSessionId(sessionId), body) {
            parseSession(it).also { row -> require(row.id == sessionId && row.botId == botId) }
        }
    }

    suspend fun branch(token: String, botId: String, sessionId: String, id: String, messageId: String, part: String, answerId: String = ""): ChatSessionInfo {
        require(part == "question" || part == "answer")
        val body = buildJsonObject {
            put("botId", validateBotId(botId))
            put("id", validateSessionId(id))
            put("messageId", validateMessageId(messageId))
            put("part", part)
            if (answerId.isNotEmpty()) put("answerId", validateRunId(answerId))
        }
        return request(token, HttpMethod.Post, "sessions/" + validateSessionId(sessionId) + "/branch", body, acceptCreated = true) {
            parseSession(it).also { row -> require(row.id == id && row.botId == botId) }
        }
    }

    suspend fun bookmark(token: String, message: ChatMessage): ChatMessage =
        updateTurn(token, message, "bookmark", "bookmarked", JsonPrimitive(!message.bookmarked))

    suspend fun selectAnswer(token: String, message: ChatMessage, answerId: String): ChatMessage =
        updateTurn(token, message, "answer", "answerId", JsonPrimitive(validateRunId(answerId)))

    private suspend fun updateTurn(token: String, message: ChatMessage, path: String, field: String, value: JsonPrimitive): ChatMessage {
        val body = buildJsonObject {
            put("botId", validateBotId(message.botId))
            put("sessionId", validateSessionId(message.sessionId))
            put(field, value)
        }
        return request(token, HttpMethod.Put, "messages/" + validateMessageId(message.id).encodeURLPathPart() + "/" + path,
            body, limit = MESSAGE_RESPONSE_BYTES) { parse(it, message.botId, message.sessionId, message.id) }
    }

    suspend fun forward(
        token: String, botId: String, sessionId: String, id: String, messages: List<String>,
        botTarget: String?, sessionTarget: String?, groupTarget: String?, confirm: String? = null,
    ): ChatForwardPreview? {
        val body = buildJsonObject {
            put("botId", validateBotId(botId))
            put("sessionId", validateSessionId(sessionId))
            put("id", validateSessionId(id))
            put("messages", JsonArray(messages.map { JsonPrimitive(validateMessageId(it)) }))
            botTarget?.let { put("botTarget", validateBotId(it)) }
            sessionTarget?.let { put("sessionTarget", validateSessionId(it)) }
            groupTarget?.let { put("groupTarget", validateSessionId(it)) }
            confirm?.let { put("confirm", it) }
        }
        return request(token, HttpMethod.Post, "forward", body, acceptCreated = true) {
            if (confirm == null) ChatForwardPreview(it.string("target"), it.string("content"), it.string("confirmation"))
            else { require(it.booleanFlag("ok")); null }
        }
    }

    private fun validateModelChoice(source: String?, modelId: String?) {
        if (source == null) {
            require(modelId == null)
            return
        }
        require(source == ChatSessionInfo.MODEL_SOURCE_DEFAULT || source == ChatSessionInfo.MODEL_SOURCE_SELECTED)
        if (source == ChatSessionInfo.MODEL_SOURCE_SELECTED) {
            require(modelId != null && modelId.isNotEmpty() && modelId.length <= 128)
        } else {
            require(modelId == null || modelId.isEmpty())
        }
    }

    suspend fun renameSession(
        token: String, sessionId: String, title: String, botId: String? = null,
    ): ChatSessionInfo {
        validateSessionId(sessionId)
        validateTitle(title)
        botId?.let(::validateBotId)
        val payload = buildJsonObject {
            put("title", title)
            if (botId != null) put("botId", botId)
        }
        return request(token, HttpMethod.Put, "sessions/" + sessionId.encodeURLPathPart(), payload) { root ->
            parseSession(root).also { require(it.id == sessionId) }
        }
    }

    /** Deletes one session and returns how many messages it held. */
    suspend fun deleteSession(token: String, sessionId: String, botId: String? = null): Int {
        validateSessionId(sessionId)
        botId?.let(::validateBotId)
        return request(token, HttpMethod.Delete, "sessions/" + sessionId.encodeURLPathPart(),
            query = queryOf("botId" to botId)) { root ->
            val deleted = root.getValue("deleted").jsonPrimitive
            require(!deleted.isString && deleted.boolean)
            require(root.string("id") == sessionId)
            val removed = root.getValue("deletedMessages").jsonPrimitive
            require(!removed.isString)
            removed.int
        }
    }

    suspend fun send(
        token: String, id: String, content: String, botId: String? = null, sessionId: String? = null,
        material: ChatMaterial? = null, quoteId: String? = null, reminder: Boolean = false,
        document: DocumentSelection? = null, routingRevision: String = "",
    ): ChatMessage {
        val scope = botId?.let(::validateBotId) ?: DEFAULT_BOT_ID
        val sessionScope = sessionId?.let(::validateSessionId)
        if (document != null && (material != null || quoteId != null || reminder)) {
            throw ChatException("文档不能与附件、引用或提醒同时发送", "document_source_conflict")
        }
        val payload = buildJsonObject {
            put("id", id)
            put("content", content)
            if (routingRevision.isNotEmpty()) put("routingRevision", routingRevision)
            document?.let { put("document", it.wire(this@ChatClient, token, scope, sessionScope ?: DEFAULT_SESSION_ID, content)) }
            material?.let { put("material", it.wire()) }
            quoteId?.let { put("quoteId", validateMessageId(it)) }
            if (reminder) put("reminder", true)
            if (botId != null) put("botId", scope)
            if (sessionScope != null) put("sessionId", sessionScope)
        }
        return request(token, HttpMethod.Post, "messages", payload,
            limit = if (document != null) MESSAGE_RESPONSE_BYTES else 64L * 1024) {
            parse(it, scope, sessionScope, id).also { m ->
                require(m.materialName == material?.name.orEmpty() && m.quoteId == quoteId.orEmpty() &&
                    m.routingRevision == routingRevision)
                require(m.reminderPlanId.isNotEmpty() == reminder && m.selectedDocumentIds == document?.ids.orEmpty())
                if (document != null) require(m.usesSource && m.content == content)
            }
        }
    }

    suspend fun reply(
        token: String, messageId: String, retry: Boolean, botId: String? = null, runId: String? = null,
        regenerate: Boolean = false, sessionId: String? = null, routingRevision: String = "",
    ): ChatMessage {
        val scope = botId?.let(::validateBotId) ?: DEFAULT_BOT_ID
        val payload = replyBody(messageId, retry, botId, scope, runId, regenerate,
            sessionId?.let(::validateSessionId), routingRevision = routingRevision)
        return request(token, HttpMethod.Post, "replies", payload, limit = MESSAGE_RESPONSE_BYTES) { parse(it, scope, sessionId, messageId) }
    }

    /** Shared request body; `regenerate` asks for a fresh answer instead of the stored one. */
    private fun replyBody(
        messageId: String, retry: Boolean, botId: String?, scope: String, runId: String?,
        regenerate: Boolean, sessionId: String?, autoLookup: Boolean = false, resumeLookup: String? = null,
        routingRevision: String = "", fallback: ReplyFallbackPreview? = null,
    ) = buildJsonObject {
        put("messageId", messageId)
        put("retry", retry)
        if (routingRevision.isNotEmpty()) put("routingRevision", routingRevision)
        if (regenerate) put("regenerate", true)
        if (autoLookup) put("autoLookup", true)
        if (resumeLookup != null) {
            require(autoLookup && regenerate && runId != null)
            put("resumeLookup", validateRunId(resumeLookup))
        }
        if (botId != null) put("botId", scope)
        if (runId != null) put("runId", validateRunId(runId))
        if (sessionId != null) put("sessionId", sessionId)
        if (fallback != null) put("fallback", fallbackTarget(fallback.target, fallback.confirmation))
    }

    private fun fallbackTarget(target: RoleModel?, confirmation: String? = null) = buildJsonObject {
        if (target != null) {
            put("modelId", target.id)
            put("destinationId", target.destinationId)
        }
        if (confirmation != null) put("confirm", confirmation)
    }

    private suspend fun fallbackPreview(
        token: String, message: ChatMessage, run: String, revision: String, target: RoleModel?,
    ): JsonObject {
        val body = buildJsonObject {
            put("botId", validateBotId(message.botId))
            put("sessionId", validateSessionId(message.sessionId))
            put("messageId", validateMessageId(message.id))
            put("runId", validateRunId(run))
            put("routingRevision", revision)
            put("fallback", fallbackTarget(target))
        }
        return request(token, HttpMethod.Post, "replies/fallback", body) { it }
    }

    suspend fun fallbackChoices(token: String, message: ChatMessage, run: String, revision: String): ReplyFallbackChoices =
        fallbackPreview(token, message, run, revision, null).let { result ->
            ReplyFallbackChoices(result.string("original"), result.getValue("models").jsonArray
                .also { require(it.size <= 17) }.map { item ->
                    val row = item.jsonObject
                    RoleModel(row.string("id"), row.string("name"), row.booleanFlag("vision"), row.string("destinationId"))
                })
        }

    suspend fun previewFallback(
        token: String, message: ChatMessage, run: String, revision: String, target: RoleModel,
    ): ReplyFallbackPreview = fallbackPreview(token, message, run, revision, target).let { result ->
        val confirmation = result.string("confirm")
        if (result.string("scope") != "question_only" || result.string("question") != message.content ||
            result.booleanFlag("vision") != target.vision || !confirmation.matches(Regex("[0-9a-f]{64}"))) {
            throw ChatException("备用模型预览已变化，请刷新并重新核对", "reply_fallback_preview_changed")
        }
        ReplyFallbackPreview(target, result.string("model"), message.content, result.string("original"),
            confirmation, run, revision)
    }

    suspend fun handoff(
        token: String, botId: String, sessionId: String, messageId: String, ticket: String, cancel: Boolean,
    ): ChatMessage {
        val body = buildJsonObject {
            put("botId", validateBotId(botId))
            put("sessionId", validateSessionId(sessionId))
            put("messageId", validateMessageId(messageId))
            put("ticket", validateRunId(ticket))
            put("action", if (cancel) "cancel" else "open")
        }
        return request(token, HttpMethod.Post, "replies/handoff", body, limit = 256L * 1024) {
            val msg = parse(it, botId, sessionId, messageId)
            val handoff = msg.lookup.lastOrNull()?.handoff
            require(if (cancel) handoff == null else handoff?.id == ticket && handoff.opened)
            msg
        }
    }

    suspend fun getMessage(token: String, id: String, botId: String, sessionId: String): ChatMessage =
        request(token, HttpMethod.Get, "messages/" + validateMessageId(id).encodeURLPathPart(),
            query = queryOf("botId" to validateBotId(botId), "sessionId" to validateSessionId(sessionId)),
            limit = MESSAGE_RESPONSE_BYTES) {
            parse(it, botId, sessionId, id)
        }

    /** Rewrites the newest turn of one session and clears its stored reply. */
    suspend fun editMessage(
        token: String, messageId: String, content: String, botId: String? = null, sessionId: String? = null,
    ): ChatMessage {
        val scope = botId?.let(::validateBotId) ?: DEFAULT_BOT_ID
        val sessionScope = sessionId?.let(::validateSessionId)
        validateMessageId(messageId)
        val payload = buildJsonObject {
            put("content", content)
            if (botId != null) put("botId", scope)
            if (sessionScope != null) put("sessionId", sessionScope)
        }
        return request(token, HttpMethod.Put, "messages/" + messageId.encodeURLPathPart(), payload) {
            parse(it, scope, sessionScope, messageId)
        }
    }

    /**
     * Streams one reply. Deltas are delivered as they arrive; a normal end returns the stored
     * message. Any interrupted or failing stream throws so the caller never shows a truncated
     * reply as complete.
     */
    suspend fun replyStream(
        token: String, messageId: String, retry: Boolean, botId: String? = null, runId: String? = null,
        regenerate: Boolean = false, sessionId: String? = null, autoLookup: Boolean = false,
        resumeLookup: String? = null, onLookup: (List<LookupStep>) -> Unit = {},
        expectedDocumentId: String? = null, expectedDocumentIds: List<String> = listOfNotNull(expectedDocumentId),
        routingRevision: String = "", fallback: ReplyFallbackPreview? = null, onDelta: (String) -> Unit,
    ): ChatMessage {
        val scope = botId?.let(::validateBotId) ?: DEFAULT_BOT_ID
        val payload = replyBody(messageId, retry, botId, scope, runId, regenerate,
            sessionId?.let(::validateSessionId), autoLookup, resumeLookup, routingRevision, fallback)
        if (expectedDocumentIds.isNotEmpty() && (autoLookup || resumeLookup != null)) {
            throw ChatException("文档回复不使用联网或自动查询", "document_source_conflict")
        }
        // Once the response is a 200 the reply stream is open: everything that happens while
        // reading it, including a failing body cleanup, is a broken stream and not a failed
        // connection.
        var streaming = false
        return try {
            client.prepareRequest(endpoint() + "replies/stream") {
                method = HttpMethod.Post
                expectSuccess = false
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                accept(ContentType.Text.EventStream)
                setBody(payload.toString())
            }.execute { response ->
                val status = response.status.value
                if (status != 200) {
                    val bytes = try {
                        response.bodyAsChannel().readBuffer(4096).readByteArray()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        ByteArray(0)
                    }
                    val code = try {
                        Json.parseToJsonElement(bytes.decodeToString()).jsonObject.string("error")
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    fail(status, code?.takeIf { it in serverErrors } ?: "http_error")
                }
                streaming = true
                try {
                    readEventStream(response.bodyAsChannel(), scope, sessionId, messageId, expectedDocumentIds, onLookup, onDelta)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: ChatException) {
                    throw failure
                } catch (_: Exception) {
                    throw streamInterrupted()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ChatException) {
            throw failure
        } catch (_: Exception) {
            throw if (streaming) streamInterrupted() else ChatException("无法连接聊天服务，请重试", "connection_failed")
        }
    }

    private fun streamInterrupted() = ChatException("回复流异常中断，请刷新历史", "stream_interrupted")

    suspend fun cancelReply(
        token: String, messageId: String, botId: String? = null, runId: String? = null,
        sessionId: String? = null,
    ): Boolean {
        val scope = botId?.let(::validateBotId) ?: DEFAULT_BOT_ID
        val payload = buildJsonObject {
            put("messageId", messageId)
            if (botId != null) put("botId", scope)
            if (runId != null) put("runId", validateRunId(runId))
            if (sessionId != null) put("sessionId", validateSessionId(sessionId))
        }
        return request(token, HttpMethod.Post, "replies/cancel", payload) {
            it.getValue("cancelled").jsonPrimitive.boolean
        }
    }

    suspend fun deleteMessage(
        token: String, messageId: String, botId: String? = null, sessionId: String? = null,
    ) {
        botId?.let(::validateBotId)
        sessionId?.let(::validateSessionId)
        validateMessageId(messageId)
        request(token, HttpMethod.Delete, "messages/" + messageId.encodeURLPathPart(),
            query = queryOf("botId" to botId, "sessionId" to sessionId)) { }
    }

    suspend fun clearMessages(token: String, botId: String? = null, sessionId: String? = null): Int {
        botId?.let(::validateBotId)
        sessionId?.let(::validateSessionId)
        return request(token, HttpMethod.Delete, "messages",
            query = queryOf("botId" to botId, "sessionId" to sessionId)) {
            it.getValue("deletedCount").jsonPrimitive.int
        }
    }

    internal fun endpoint(): String = baseUrl().trimEnd('/') + "/api/chat/"

    private fun queryOf(vararg entries: Pair<String, String?>): List<Pair<String, String>> {
        val result = ArrayList<Pair<String, String>>(entries.size)
        for ((name, value) in entries) {
            if (value != null) result.add(name to value)
        }
        return result
    }

    private fun validateSessionId(id: String): String {
        if (!sessionIdPattern.matches(id)) throw ChatException("会话标识不合法", "invalid_session_id")
        return id
    }

    private fun validateMessageId(id: String): String {
        val unsafe = id.any {
            it == '/' || it == '?' || it == '#' || it.isWhitespace() || it.code < 0x20 || it.code == 0x7f
        }
        if (id.isEmpty() || id.length > 128 || id == "." || id == ".." || unsafe) {
            throw ChatException("消息标识不合法", "invalid_message")
        }
        return id
    }

    // A round id is shared with the server so a late cancel cannot stop a newer retry.
    private fun validateRunId(runId: String): String {
        val safe = runId.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-' }
        if (runId.isEmpty() || runId.length > 128 || !safe) {
            throw ChatException("回复轮次标识不合法", "invalid_reply_request")
        }
        return runId
    }

    private fun validateTitle(title: String): String {
        if (title.isBlank() || titleLength(title) !in 1..MAX_TITLE_LENGTH) {
            throw ChatException("会话标题需为 1 到 " + MAX_TITLE_LENGTH + " 个字符", "invalid_session")
        }
        return title
    }

    // Count code points so a surrogate pair counts as the one character the server counts.
    private fun titleLength(text: String): Int {
        var count = 0
        var i = 0
        while (i < text.length) {
            val c = text[i++]
            if (c.isHighSurrogate()) {
                if (i == text.length || !text[i++].isLowSurrogate()) return -1
            } else if (c.isLowSurrogate()) {
                return -1
            }
            count++
        }
        return count
    }

    private fun parseSession(value: JsonObject): ChatSessionInfo {
        val allowed = setOf("id", "botId", "title", "createdAt", "updatedAt", "modelSource", "modelId",
            "routingRevision", "pinned", "favorite", "archived", "aiTitle", "manualTitle", "titleAttempted", "branchKey", "temporary")
        require(value.keys.all { it in allowed })
        val id = validateSessionId(value.string("id"))
        val botId = validateBotId(value.string("botId"))
        val title = validateTitle(value.string("title"))
        val modelSource = value.optionalString("modelSource") ?: ""
        val modelId = value.optionalString("modelId") ?: ""
        require(modelSource in setOf("", ChatSessionInfo.MODEL_SOURCE_DEFAULT, ChatSessionInfo.MODEL_SOURCE_SELECTED))
        if (modelSource == ChatSessionInfo.MODEL_SOURCE_SELECTED) {
            require(modelId.isNotEmpty() && modelId.length <= 128)
        } else {
            require(modelId.isEmpty())
        }
        return ChatSessionInfo(
            id, botId, title, value.string("createdAt"), value.string("updatedAt"), modelSource, modelId,
            value.optionalString("routingRevision").orEmpty(),
            "pinned" in value && value.booleanFlag("pinned"),
            "favorite" in value && value.booleanFlag("favorite"),
            "archived" in value && value.booleanFlag("archived"),
            "aiTitle" in value && value.booleanFlag("aiTitle"),
            "manualTitle" in value && value.booleanFlag("manualTitle"),
            "temporary" in value && value.booleanFlag("temporary"),
        )
    }

    private fun JsonObject.optionalString(key: String): String? =
        this[key]?.jsonPrimitive?.let { require(it.isString); it.content }

    // Maps any unexpected payload shape to one protocol error instead of leaking parser details.
    private inline fun <T> requireProtocol(block: () -> T): T = try {
        block()
    } catch (failure: ChatException) {
        throw failure
    } catch (_: Exception) {
        throw ChatException("聊天响应不符合协议", "invalid_response")
    }

    private fun requireElement(payload: String): JsonElement =
        runCatching { Json.parseToJsonElement(payload) }.getOrElse {
            throw ChatException("聊天响应不符合协议", "invalid_response")
        }

    private suspend fun readEventStream(
        channel: ByteReadChannel, scope: String, session: String?, id: String, expectedDocumentIds: List<String>,
        onLookup: (List<LookupStep>) -> Unit, onDelta: (String) -> Unit,
    ): ChatMessage {
        var event = ""
        val data = StringBuilder()
        var bytes = 0L
        var message: ChatMessage? = null
        fun dispatch() {
            if (event.isEmpty() && data.isEmpty()) return
            val payload = data.toString()
            when (event) {
                "lookup" -> onLookup(requireProtocol {
                    require(expectedDocumentIds.isEmpty())
                    parseLookup(requireElement(payload))
                })
                "delta" -> {
                    val delta = requireProtocol { requireElement(payload).jsonObject.string("delta") }
                    if (delta.isNotEmpty()) onDelta(delta)
                }
                "done" -> message = requireProtocol {
                    parse(requireElement(payload).jsonObject, scope, session, id).also { result ->
                        if (expectedDocumentIds.isNotEmpty()) {
                            val cited = result.documentSources.map { it.documentId }.distinct()
                            require(result.selectedDocumentIds.ifEmpty { cited } == expectedDocumentIds &&
                                (result.replyStatus != "completed" || cited == expectedDocumentIds))
                        }
                    }
                }
                "error" -> {
                    val code = runCatching { requireElement(payload).jsonObject.string("error") }.getOrNull()
                    fail(if (code == "reply_storage_failed") 500 else 502, code ?: "http_error")
                }
            }
            event = ""
            data.clear()
        }
        while (message == null) {
            val line = channel.readUTF8Line(MESSAGE_RESPONSE_BYTES.toInt()) ?: break
            bytes += line.encodeToByteArray().size.toLong() + 1
            if (bytes > 4L * 1024 * 1024) throw ChatException("回复流过大", "response_too_large")
            if (line.isEmpty()) {
                dispatch()
                continue
            }
            if (line.startsWith(":")) continue
            val colon = line.indexOf(':')
            val name = if (colon < 0) line else line.substring(0, colon)
            val value = if (colon < 0) "" else line.substring(colon + 1).removePrefix(" ")
            when (name) {
                "event" -> event = value
                "data" -> {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(value)
                }
            }
        }
        if (message == null) dispatch()
        return message ?: throw ChatException("回复流提前中断，请刷新历史", "stream_interrupted")
    }

    internal suspend fun <T> request(
        token: String, method: HttpMethod, path: String, body: JsonObject? = null,
        query: List<Pair<String, String>> = emptyList(), limit: Long = 64L * 1024,
        acceptCreated: Boolean = false, rawBody: ByteArray? = null, apiRoot: Boolean = false, parse: (JsonObject) -> T,
    ): T = try {
        val server = if (apiRoot) endpoint().removeSuffix("chat/") else endpoint()
        val summaryRead = method == HttpMethod.Get && path == "summary"
        val searchRead = path == "search" || method == HttpMethod.Get && path.startsWith("messages/")
        val statement = client.prepareRequest(server + path) {
            this.method = method
            expectSuccess = false
            bearerAuth(token)
            header("Abu-Chat-Workflows","1")
            header("Abu-Chat-Organization", "1")
            header("Abu-Chat-Knowledge", "1")
            for ((name, value) in query) parameter(name, value)
            if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            } else if (rawBody != null) {
                contentType(ContentType.Application.OctetStream)
                setBody(rawBody)
            }
        }
        suspend fun readResponse(response: HttpResponse): T {
            val status = response.status.value
            val success = status == 200 ||
                (method == HttpMethod.Post && status == 201 && (path == "messages" || acceptCreated))
            val bound = if (success) limit else 4096L
            val packet = try {
                response.bodyAsChannel().readBuffer(bound + 1)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // A lost error body must not turn a known rejection (especially 401) into a retry.
                if (!success && (path.startsWith("documents") || searchRead || method == HttpMethod.Get && path == "messages")) {
                    fail(status, errorCode(status, path, null))
                }
                throw failure
            }
            if (packet.size > bound) {
                if (!success && (path.startsWith("documents") || searchRead)) fail(status, errorCode(status, path, null))
                throw ChatException("聊天响应过大", "response_too_large", status)
            }
            val bytes = packet.readByteArray()
            if (!success) {
                val code = runCatching { Json.parseToJsonElement(bytes.decodeToString()).jsonObject.string("error") }.getOrNull()
                fail(status, errorCode(status, path, code))
            }
            return try {
                parse(parseAppJson(bytes))
            } catch (_: Exception) {
                throw ChatException("聊天响应不符合协议", "invalid_response", status)
            }
        }
        suspend fun execute(): T {
            var rejection: Int? = null
            return try {
                statement.execute { response ->
                    if ((summaryRead || searchRead) && response.status.value != 200) rejection = response.status.value
                    readResponse(response)
                }
            } catch (failure: Exception) {
                // Ktor can surface a truncated body when finishing execute, outside the body read.
                // An observed HTTP rejection is authoritative on either attempt.
                val status = rejection ?: throw failure
                if (failure is CancellationException) throw failure
                currentCoroutineContext().ensureActive()
                if (failure is ChatException) throw failure
                fail(status, errorCode(status, path, null))
            }
        }
        try {
            execute()
        } catch (failure: Exception) {
            if (!summaryRead || !transientHistoryTransport(failure)) throw failure
            currentCoroutineContext().ensureActive()
            if (endpoint() != server) throw failure
            // Reuse the prepared GET so credentials, origin and conversation cannot change.
            execute()
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: ChatException) {
        throw failure
    } catch (failure: Exception) {
        val lostRead = method == HttpMethod.Get && path == "messages" && transientHistoryTransport(failure)
        throw ChatException("无法连接聊天服务，请重试", if (lostRead) "history_transport" else "connection_failed")
    }

    private fun parseLookup(value: JsonElement): List<LookupStep> =
        value.jsonArray.also { require(it.size <= 8) }.map {
            val step = it.jsonObject
            val tool = step.string("tool").also { name -> require(name in setOf("history", "search", "read", "browse", "open", "back")) }
            val status = step.string("status").also { code -> require(code in setOf("ok", "verification", "manual", "empty", "unavailable")) }
            val links = step["sources"]?.jsonArray.orEmpty().map { link -> publicSource(link.jsonPrimitive.content) }
            require(when {
                status != "ok" || tool == "history" -> links.isEmpty()
                tool == "search" -> links.size in 1..4
                else -> links.size == 1
            })
            val route = step["route"]?.let { step.string("route") }.orEmpty()
            require(route in setOf("", "http", "render", "google", "chromium"))
            val handoff = step["handoff"]?.jsonObject?.let { obj ->
                require(status in setOf("verification", "manual") && tool != "history")
                LookupHandoff(
                    validateRunId(obj.string("id")), publicSource(obj.string("url")),
                    obj.getValue("revision").jsonPrimitive.long.also { require(it > 0) },
                    obj.getValue("expires").jsonPrimitive.long.also { require(it > 0) },
                    "opened" in obj && obj.booleanFlag("opened"),
                )
            }
            LookupStep(tool, status, links, route, handoff)
        }

    private fun parse(value: JsonObject, scope: String, session: String?, id: String? = null): ChatMessage {
        val documentIds = value.messageDocumentIds()
        return ChatMessage(value.string("id"), value.string("content"), value.string("createdAt"),
            if ("reply" in value) value.string("reply") else "",
            if ("replyStatus" in value) value.string("replyStatus") else "",
            value.responseBotId(scope),
            if ("sessionId" in value) validateSessionId(value.string("sessionId")) else DEFAULT_SESSION_ID,
            value["materialName"]?.let { value.string("materialName") } ?: "", value["quoteId"]?.let { value.string("quoteId") } ?: "",
            value["reminderPlanId"]?.let { validateBotId(value.string("reminderPlanId")) } ?: "",
            value["taskDeliveryId"]?.let { validateBotId(value.string("taskDeliveryId")) } ?: "",
            value["runId"]?.let { validateRunId(value.string("runId")) },
            value["lookup"]?.let(::parseLookup).orEmpty(),
            "usesSource" in value && value.booleanFlag("usesSource"),
            documentIds.singleOrNull(),
            value.documentSources(),
            if (value["document"]?.jsonObject?.containsKey("documentIds") == true) documentIds else emptyList(),
            value.optionalString("replyModel").orEmpty(),
            value.optionalString("answerId").orEmpty(),
            value["answers"]?.jsonArray?.also { require(it.size <= 32) }?.map { answer ->
                val row = answer.jsonObject
                ChatAnswerLabel(validateRunId(row.string("id")), row.optionalString("model").orEmpty())
            }.orEmpty(),
            "bookmarked" in value && value.booleanFlag("bookmarked"),
            value.optionalString("routingRevision").orEmpty(),
            "forwarded" in value && value.booleanFlag("forwarded"),
            "fallbackAllowed" in value && value.booleanFlag("fallbackAllowed"),
            value.optionalString("fallbackFrom").orEmpty(),
        ).also { m ->
            require(m.sessionId == (session ?: DEFAULT_SESSION_ID) && (id == null || m.id == id))
            if (m.isDocumentTurn) require(m.usesSource && m.lookup.isEmpty() && m.materialName.isEmpty() &&
                m.quoteId.isEmpty() && m.reminderPlanId.isEmpty() &&
                (documentIds.isEmpty() || m.documentSources.map { it.documentId }.distinct().let { cited ->
                    documentIds.filter { it in cited } == cited
                }))
        }
    }

    private fun JsonObject.booleanFlag(key: String): Boolean =
        getValue(key).jsonPrimitive.let {
            require(!it.isString)
            it.boolean
        }

    private fun errorCode(status: Int, path: String, code: String?): String = when {
        code in serverErrors -> checkNotNull(code)
        path == "search" && status in setOf(404, 405, 501) -> "search_unavailable"
        path.startsWith("documents") && status in setOf(404, 405, 501) -> "documents_unavailable"
        path.startsWith("documents") && status == 413 -> "document_limit"
        else -> "http_error"
    }

    private fun fail(status: Int, code: String): Nothing = throw ChatException(documentErrorMessage(code) ?: when (code) {
        "session_model_changed", "reply_model_changed" -> "会话模型已变化，请刷新后核对发送内容。原消息不会改投。"
        "reply_fallback_unavailable" -> "此消息目前不能用备用模型重试，请刷新核对"
        "reply_fallback_target_changed", "reply_fallback_preview_changed" -> "备用模型目标或消息状态已变化，请重新预览"
        "session_archived" -> "请先恢复已归档的会话"
        "manual_title_in_use" -> "正使用手动标题"
        "chat_forward_changed" -> "原消息或目标已变化，请重新预览"
        "chat_forward_too_long" -> "合并内容超出目标长度限制，请减少所选消息"
        "message_cannot_be_forwarded", "message_cannot_be_bookmarked" -> "该消息有受限来源或仍在生成"
        "answer_version_limit" -> "此消息的回答版本已达上限"
        "answer_not_available" -> "所选回答已不可用"
        "group_not_found" -> "群聊不可用或已退出"
        "stale_lookup_handoff" -> "接管请求已过期、已取消或角色授权已变更，请刷新会话"
        "reply_limit" -> "当前账号正在生成的回复过多，请稍候再试"
        "material_limit" -> "账号的聊天材料已满，请先删除不再需要的材料消息"
        "vision_not_supported" -> "该角色的模型不能读取图片"
        "model_unavailable" -> "角色所选模型已不可用，请重新选择"
        "session_model_unavailable" -> "对话所选模型已不可用，请更换会话模型并重新预览"
        "material_model_changed" -> "材料的目标模型已改变，请重新预览后发送"
        "source_not_found" -> "来源消息已失效或不属于当前会话"
        "invalid_material" -> "材料超出限制、损坏或类型不支持"
        "invalid_plan" -> "提醒的事项、时间或时区不合法"
        "storage_unavailable", "storage_failed" -> "存储不可用，修改未确认；请刷新核对"
        "revision_conflict", "id_conflict" -> "记录有变化，请刷新核对"
        "collaboration_disabled" -> "此会话未授权角色协作"
        "no_recipient" -> "请先添加其他角色"
        "collaboration_busy" -> "有协作任务仍在运行"
        "collaboration_limit", "memory_limit" -> "已到记录数量上限"
        "bot_not_found", "invalid_bot_id" -> "角色不可用，请刷新角色列表"
        "message_not_found" -> "此角色下未找到消息，请刷新历史"
        "not_latest_message" -> "仅支持编辑当前角色的最新一条消息"
        "search_unavailable" -> "当前服务版本不支持全历史搜索，请升级服务端，或使用已加载消息搜索。"
        "invalid_search" -> "搜索词、时间范围或分页参数无效"
        "invalid_cursor" -> "搜索分页已失效，请重新搜索"
        "invalid_session" -> "会话参数不合法"
        "invalid_session_id" -> "会话标识不合法"
        "session_not_found" -> "会话不存在，请刷新会话列表"
        "session_limit" -> "会话数量已达上限，请先删除不用的会话"
        "cannot_delete_default_session" -> "默认对话不能删除"
        else -> when (status) {
            401 -> "登录已失效或凭证无效，请重新登录"
            404 -> "后端未启用聊天记录，请配置 ABU_DEV_TOKEN"
            409 -> "操作冲突：可能正在回复、需要明确重试或已达记录上限，请刷新历史"
            502 -> "模型回复失败，消息已保存；可明确重试（可能再次计费）"
            503 -> "后端尚未配置模型"
            else -> "服务暂不可用（HTTP " + status + "），请重试"
        }
    }, code, status)

    private companion object {
        // A full summary can cite 512 segments, each repeating the escaped file name.
        const val MESSAGE_RESPONSE_BYTES = 4L * 1024 * 1024
        const val MAX_PAGE_LIMIT = 200
        const val MAX_SESSIONS = 50
        const val MAX_TITLE_LENGTH = 60
        val sessionIdPattern = Regex("[A-Za-z0-9_-]{1,128}")
        val serverErrors = setOf("session_model_changed", "reply_model_changed", "session_archived", "manual_title_in_use",
            "reply_fallback_unavailable", "reply_fallback_target_changed", "reply_fallback_preview_changed",
            "chat_forward_changed", "chat_forward_too_long", "message_cannot_be_forwarded", "message_cannot_be_bookmarked",
            "answer_version_limit", "answer_not_available", "group_not_found", "reply_limit","material_limit","vision_not_supported","model_unavailable","session_model_unavailable","material_model_changed","invalid_material","source_not_found","invalid_plan","unauthorized", "invalid_bot_id", "bot_not_found", "invalid_message",
            "stale_lookup_handoff", "invalid_reply_request", "message_not_found", "id_conflict", "reply_in_progress", "history_limit",
            "invalid_memory", "invalid_request", "memory_not_found", "memory_limit", "storage_unavailable",
            "revision_conflict", "collaboration_disabled", "no_recipient", "collaboration_busy",
            "collaboration_limit", "run_not_found", "storage_failed", "model_not_configured", "reply_in_progress_or_not_latest", "explicit_retry_required",
            "reply_storage_failed", "model_reply_failed", "not_latest_message", "invalid_session",
            "invalid_search", "invalid_cursor", "invalid_session_id", "session_not_found", "session_limit", "cannot_delete_default_session") + documentErrors
    }
}
