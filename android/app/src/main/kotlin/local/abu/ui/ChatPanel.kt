package local.abu.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import local.abu.data.ChatSync
import local.abu.data.ChatClient
import local.abu.data.ChatHistory
import local.abu.data.ChatMessage
import local.abu.data.ChatSessionInfo
import local.abu.data.DEFAULT_BOT_ID
import local.abu.data.DEFAULT_SESSION_ID
import local.abu.ui.model.ChatCollaborationState
import local.abu.ui.model.ChatMemoryState
import local.abu.ui.model.PendingMemoryStore
import local.abu.ui.model.PendingCollaborationStore
import local.abu.ui.model.ChatDraft
import local.abu.ui.model.DraftStorage
import local.abu.ui.model.PendingSend
import local.abu.ui.model.PendingSendStore
import local.abu.data.ChatException
import local.abu.ui.model.detectReminderIntent
import local.abu.ui.model.findMessageSnippet
import local.abu.ui.model.memoryCommandBody
import local.abu.ui.model.newChatTextError
import local.abu.ui.model.sendableChatText
import local.abu.ui.model.InMemoryDraftStorage
import local.abu.ui.model.truncateCodePoints

internal class ChatSession(
    val token: String,
    private val drafts: DraftStorage = InMemoryDraftStorage(),
    private val pendingStore: PendingSendStore? = null,
    private val adoptLegacyDrafts: Boolean = false,
    private val memoryStore: PendingMemoryStore? = null,
    private val collabStore: PendingCollaborationStore? = null,
) {
    private val conversations = mutableStateMapOf<String, Map<String, ChatState>>()
    private val activeSessions = mutableStateMapOf<String, String>()
    private val botSessions = mutableStateMapOf<String, List<ChatSessionInfo>>()

    private val snapshots = mutableStateMapOf<String, ChatSync>()
    private val directoryGeneration = mutableMapOf<String, Long>()
    fun snapshot(botId: String) = snapshots[botId]
    fun hasUnread(botId: String) = snapshot(botId)?.sessions?.values?.any { it.unread } == true

    private fun invalidateDirectory(botId: String) {
        directoryGeneration[botId] = (directoryGeneration[botId] ?: 0L) + 1
    }

    suspend fun refreshDirectory(botId: String, client: ChatClient): Boolean {
        invalidateDirectory(botId)
        val request = directoryGeneration[botId]
        val rows = client.listSessions(token, botId)
        currentCoroutineContext().ensureActive()
        if (request != directoryGeneration[botId]) return false
        setSessions(botId, rows)
        return true
    }

    // Only the selected role owns a long poll. Re-entering the foreground or
    // changing identity starts without a cursor, before any versioned history.
    suspend fun watchChat(botId: String, client: ChatClient, unauthorized: () -> Unit) {
        var cursor: String? = null
        var directory: String? = null
        var backoff = 1_000L
        while (true) {
            try {
                val next = client.syncChat(token, botId, cursor)
                currentCoroutineContext().ensureActive()
                snapshots[botId] = next
                if (directory != next.directory) {
                    if (!refreshDirectory(botId, client)) {
                        delay(500)
                        continue
                    }
                    directory = next.directory
                }
                cursor = next.cursor
                backoff = 1_000L
                delay(250)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                when ((e as? ChatException)?.statusCode) {
                    401 -> { unauthorized(); return }
                    404, 405 -> { snapshots.remove(botId); return }
                }
                cursor = null
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(30_000L)
            }
        }
    }

    fun activeSessionId(botId: String): String = activeSessions[botId] ?: DEFAULT_SESSION_ID

    fun selectSession(botId: String, sessionId: String) {
        invalidateDirectory(botId)
        activeSessions[botId] = sessionId
    }

    fun sessionsForBot(botId: String): List<ChatSessionInfo> = botSessions[botId] ?: listOf(
        ChatSessionInfo(DEFAULT_SESSION_ID, botId, "默认对话", "", ""),
    )

    fun sessionInfo(botId: String, sessionId: String): ChatSessionInfo? =
        botSessions[botId]?.firstOrNull { it.id == sessionId }

    /** Updates exactly one session row (model snapshot) without replacing the directory. */
    fun upsertSession(botId: String, updated: ChatSessionInfo) {
        invalidateDirectory(botId)
        val current = botSessions[botId] ?: listOf(
            ChatSessionInfo(DEFAULT_SESSION_ID, botId, "默认对话", "", ""),
        )
        val index = current.indexOfFirst { it.id == updated.id }
        val next = if (index >= 0) {
            current.toMutableList().also { it[index] = updated }
        } else {
            current + updated
        }
        botSessions[botId] = next
        if (next.none { it.id == activeSessionId(botId) }) {
            activeSessions[botId] = DEFAULT_SESSION_ID
        }
    }

    fun setSessions(botId: String, sessions: List<ChatSessionInfo>) {
        invalidateDirectory(botId)
        botSessions[botId] = sessions
        val ids = sessions.mapTo(HashSet()) { it.id }
        if (activeSessionId(botId) !in ids) {
            activeSessions[botId] = DEFAULT_SESSION_ID
        }
        // Only a complete directory can retire missing histories. Keep local drafts and pending sends.
        val loaded = conversations[botId] ?: return
        val missing = loaded.keys - ids
        if (missing.isEmpty()) return
        conversations[botId] = loaded - missing
        missing.forEach { loaded.getValue(it).retire() }
    }

    // Legacy installs kept one unscoped draft per role/session. Only the restored incumbent
    // may adopt it; a newly signed-in identity never reads another login's untagged text.
    private fun draftBot(botId: String) = pendingStore?.let { "${it.ownerKey}/$botId" } ?: botId

    private fun loadDraft(botId: String, sessionId: String): ChatDraft {
        val key = draftBot(botId)
        val scoped = drafts.load(key, sessionId)
        if (!adoptLegacyDrafts || key == botId || scoped.text.isNotEmpty()) return scoped
        val legacy = drafts.load(botId, sessionId)
        if (legacy.text.isNotEmpty()) {
            drafts.save(key, sessionId, legacy)
            drafts.removeSession(botId, sessionId)
        }
        return legacy
    }

    fun forBot(botId: String): ChatState = forSession(botId, activeSessionId(botId))

    fun forSession(botId: String, sessionId: String): ChatState {
        val loaded = conversations[botId].orEmpty()
        return loaded[sessionId] ?: ChatState(
            botId = botId,
            sessionId = sessionId,
            readPending = pendingStore?.let { store -> { store.read(botId, sessionId) } },
            writePending = { old, next -> pendingStore?.replace(botId, sessionId, old, next) },
            initialDraft = loadDraft(botId, sessionId),
            onDraftChanged = { draft -> drafts.save(draftBot(botId), sessionId, draft) },
            onDraftConfirmed = { revision -> drafts.clearConfirmed(draftBot(botId), sessionId, revision) },
        ).also { conversations[botId] = loaded + (sessionId to it) }
    }

    fun memory(bot: String) = ChatMemoryState(bot,
        readPending = memoryStore?.let { { it.read(bot) } },
        writePending = { old, next -> memoryStore?.replace(bot, old, next) },
    )

    fun collaboration(bot: String, session: String) = ChatCollaborationState(bot, session,
        readPending = collabStore?.let { { it.read(bot, session) } },
        writePending = { old, next -> collabStore?.replace(bot, session, old, next) },
    )

    fun findLoadedSnippet(botId: String, query: String): String? {
        if (query.isBlank()) return null
        val loaded = conversations[botId] ?: return null
        val current = loaded[activeSessionId(botId)]
        if (current != null) findMessageSnippet(current.messages, query)?.let { return it }
        // Preserve reverse loading order, independently of the server directory order.
        if (loaded.size == 1 && current != null) return null
        for (other in loaded.values.reversed()) {
            if (other !== current) findMessageSnippet(other.messages, query)?.let { return it }
        }
        return null
    }

    fun removeSession(botId: String, sessionId: String) {
        invalidateDirectory(botId)
        conversations[botId]?.let { loaded ->
            loaded[sessionId]?.retire()
            conversations[botId] = loaded - sessionId
        }
        collabStore?.removeSession(botId, sessionId)
        pendingStore?.removeSession(botId, sessionId)
        drafts.removeSession(draftBot(botId), sessionId)
        if (adoptLegacyDrafts) drafts.removeSession(botId, sessionId)
        botSessions[botId]?.let { list ->
            botSessions[botId] = list.filterNot { it.id == sessionId }
        }
        if (activeSessionId(botId) == sessionId) {
            activeSessions[botId] = DEFAULT_SESSION_ID
        }
    }

    fun removeBot(botId: String) {
        conversations.remove(botId)?.values?.forEach { it.retire() }
        snapshots.remove(botId)
        invalidateDirectory(botId)
        activeSessions.remove(botId)
        botSessions.remove(botId)
        collabStore?.removeBot(botId)
        memoryStore?.removeBot(botId)
        pendingStore?.removeBot(botId)
        drafts.removeBot(draftBot(botId))
        if (adoptLegacyDrafts) drafts.removeBot(botId)
    }

    fun cancelAll() {
        conversations.values.forEach { loaded -> loaded.values.forEach { it.retire() } }
        conversations.clear()
        snapshots.clear()
        directoryGeneration.clear()
        activeSessions.clear()
        botSessions.clear()
    }
}

internal data class QuotedSource(
    val id: String,
    val preview: String,
    val materialName: String = "",
)

internal class ChatState(
    val botId: String = DEFAULT_BOT_ID,
    val sessionId: String = DEFAULT_SESSION_ID,
    initialDraft: ChatDraft = ChatDraft(),
    private val readPending: (() -> PendingSend?)? = null,
    private val writePending: (PendingSend?, PendingSend?) -> Unit = { _, _ -> },
    private val onDraftConfirmed: (String) -> Unit = {},
    private val onDraftChanged: (ChatDraft) -> Unit = {},
) {
    private var draftState by mutableStateOf(initialDraft)
    var draft: String
        get() = draftState.text
        set(value) {
            if (draftState.text != value) {
                draftState = ChatDraft(value, java.util.UUID.randomUUID().toString())
                if (value.isBlank()) reminderModeOverride = null
                onDraftChanged(draftState)
            }
        }

    var quotedMessage by mutableStateOf<QuotedSource?>(null)
        private set
    var reminderModeOverride by mutableStateOf<Boolean?>(null)
        private set

    val reminderIntentDetected: Boolean
        get() = quotedMessage == null && detectReminderIntent(draft)

    val isReminderSend: Boolean
        get() = quotedMessage == null && (reminderModeOverride ?: detectReminderIntent(draft))

    fun setQuote(msg: ChatMessage) {
        require(msg.botId == botId && msg.sessionId == sessionId)
        if (msg.isDocumentTurn) return
        val raw = msg.content.replace(Regex("\\s+"), " ").trim()
        val preview = truncateCodePoints(raw, 80)
        quotedMessage = QuotedSource(msg.id, preview, msg.materialName)
        reminderModeOverride = null
    }

    fun clearQuote() {
        quotedMessage = null
    }

    fun setReminderMode(explicit: Boolean?) {
        reminderModeOverride = explicit
        if (explicit == true) quotedMessage = null
    }

    var pending by mutableStateOf<PendingSend?>(null)
        private set
    var receiptNotice by mutableStateOf<String?>(null)
        private set
    var pendingStorageUnavailable by mutableStateOf(false)
        private set

    init { restorePending() }

    fun restorePending() {
        val readPending = readPending ?: return
        try {
            pending = readPending()
            pendingStorageUnavailable = false
        } catch (_: Exception) {
            pendingStorageUnavailable = true
        }
    }

    private fun replacePending(next: PendingSend?) {
        try {
            writePending(pending, next)
            pending = next
        } catch (e: Exception) {
            pendingStorageUnavailable = true
            throw e
        }
    }

    fun forgetPending() {
        if (!busy && pending != null) runCatching { replacePending(null) }
    }

    private fun acknowledge(rows: List<ChatMessage>, notify: Boolean = true) {
        if (rows.any(::matchesDocumentReceipt)) pendingDocumentTurn = null
        val ticket = pending ?: return
        if (rows.any { it.id == ticket.id && it.content == ticket.text && it.botId == botId && it.sessionId == sessionId }) {
            if (draft == ticket.text && draftState.revision == ticket.draftRevision) {
                try {
                    onDraftConfirmed(ticket.draftRevision)
                    draftState = ChatDraft()
                } catch (e: Exception) {
                    pendingStorageUnavailable = true
                    throw e
                }
            }
            replacePending(null)
            if (notify) receiptNotice = "已确认原消息已保存。"
        }
    }

    suspend fun submit(
        retryOriginal: Boolean,
        post: suspend (PendingSend) -> ChatMessage,
        startReply: suspend (String) -> Unit,
        loadReplyHistory: (suspend () -> ChatHistory)? = null,
        isStillCurrent: () -> Boolean = { true },
        routingRevision: String = "",
    ) {
        if (busy || loadingOlder || replyActivity != null || remoteReply != null || pendingStorageUnavailable || !isStillCurrent()) return
        val ticket = if (retryOriginal) {
            val shown = pending ?: return
            restorePending()
            if (pendingStorageUnavailable || pending != shown) return
            shown
        } else {
            if (pending != null) return
            val text = sendableChatText(draft, false) ?: run {
                error = newChatTextError(draft)
                return
            }
            val quoteId = quotedMessage?.id.orEmpty()
            val reminder = isReminderSend
            PendingSend(
                id = java.util.UUID.randomUUID().toString(),
                text = text,
                draftRevision = draftState.revision,
                quoteId = quoteId,
                reminder = reminder,
                routingRevision = routingRevision,
            ).also(::replacePending)
        }
        busy = true
        error = null
        receiptNotice = null
        try {
            val receipt = try {
                post(ticket)
            } catch (e: ChatException) {
                currentCoroutineContext().ensureActive()
                // Definitive pre-persistence rejections from POST /messages.
                // A replay still needs its original server receipt; never clear on local validation alone.
                if (e.code == "source_not_found") {
                    replacePending(null)
                    if (quotedMessage?.id == ticket.quoteId) quotedMessage = null
                    error = "引用的原消息已删除或不属于当前会话，已取消引用，请确认后再发送。"
                    return
                }
                if (e.code == "session_model_changed" || e.code == "session_archived") {
                    replacePending(null)
                    error = e.message
                    return
                }
                if (memoryCommandBody(ticket.text) == null) throw e
                val reason = when {
                    e.statusCode == 400 && e.code == "invalid_memory" -> "记忆未保存，请检查冒号后的正文（1–512 个字符）。"
                    e.statusCode == 409 && e.code == "memory_limit" -> "记忆数量已达上限，消息未保存。请管理角色长期记忆，或改发普通消息。"
                    else -> throw e
                }
                replacePending(null)
                error = reason
                return
            }
            currentCoroutineContext().ensureActive()
            require(receipt.id == ticket.id && receipt.content == ticket.text)
            update(receipt)
            acknowledge(listOf(receipt), notify = retryOriginal)
            if (!retryOriginal) {
                if (quotedMessage?.id == ticket.quoteId) quotedMessage = null
                reminderModeOverride = null
            }
            if (retryOriginal || ticket.reminder || receipt.reminderPlanId.isNotEmpty() ||
                receipt.replyStatus.isNotEmpty() || !isStillCurrent()
            ) return

            // A fresh session can save before its route is known (e.g. the initial history read
            // failed). A previous negative history can also predate a model snapshot or recovery.
            if (!modelConfigured && loadReplyHistory != null) {
                try {
                    if (!readLatestHistory(loadReplyHistory, isStillCurrent)) return
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (!isStillCurrent()) return
                    if (e is ChatException && (e.statusCode == 401 || e.code == "unauthorized")) throw e
                    error = "消息已保存，暂时无法确认模型，请刷新后生成回复。"
                    return
                }
            }
            val latest = messages.lastOrNull()
            if (modelConfigured && isStillCurrent() && latest?.id == receipt.id && latest.replyStatus.isEmpty()) {
                startReply(receipt.id)
            }
        } finally {
            busy = false
        }
    }

    // This receipt slot never shares the ordinary composer's pending send or draft lifecycle.
    private data class PendingDocumentTurn(val id: String, val content: String, val documentIds: List<String>?)
    private var pendingDocumentTurn by mutableStateOf<PendingDocumentTurn?>(null)
    val unconfirmedDocumentTurn get() = pendingDocumentTurn?.id

    private fun matchesDocumentReceipt(message: ChatMessage): Boolean {
        val expected = pendingDocumentTurn ?: return false
        return message.id == expected.id && message.content == expected.content && message.isDocumentTurn &&
            message.botId == botId && message.sessionId == sessionId &&
            (expected.documentIds == null || message.selectedDocumentIds == expected.documentIds)
    }

    val canSendDocumentTurn get() = syncIdle && remoteReply == null && pending == null &&
        !pendingStorageUnavailable && unconfirmedDocumentTurn == null

    suspend fun submitDocumentTurn(
        id: String,
        content: String,
        post: suspend () -> ChatMessage,
        startReply: suspend () -> Unit,
        isStillCurrent: () -> Boolean,
        canGenerate: () -> Boolean = isStillCurrent,
        documentIds: List<String>? = null,
    ) {
        if (!canSendDocumentTurn || !isStillCurrent()) return
        busy = true
        error = null
        pendingDocumentTurn = PendingDocumentTurn(id, content, documentIds?.toList())
        try {
            val receipt = try {
                post()
            } catch (e: ChatException) {
                // An uncertain POST is only checked by ID; never automatically recreate or run it.
                if (e.statusCode in listOf(400, 401, 403, 404, 409, 413, 415, 422, 429) &&
                    e.code !in setOf("invalid_response", "response_too_large")) pendingDocumentTurn = null
                throw e
            }
            currentCoroutineContext().ensureActive()
            if (retired || !isStillCurrent()) return
            require(matchesDocumentReceipt(receipt))
            update(receipt)
            pendingDocumentTurn = null
            if (messages.lastOrNull()?.id == id && receipt.replyStatus.isEmpty()) {
                if (canGenerate()) startReply()
                else receiptNotice = "文档消息已保存；界面或目标已变化，未启动回复。"
            }
        } finally {
            busy = false
        }
    }

    suspend fun reconcileDocumentTurn(
        load: suspend (String) -> ChatMessage,
        isStillCurrent: () -> Boolean,
    ) {
        val id = unconfirmedDocumentTurn ?: return
        if (!syncIdle || !isStillCurrent()) return
        busy = true
        try {
            val receipt = load(id)
            currentCoroutineContext().ensureActive()
            if (retired || !isStillCurrent() || unconfirmedDocumentTurn != id) return
            require(matchesDocumentReceipt(receipt))
            // Do not append a by-ID read at the tail of a potentially newer transcript.
            if (messages.any { it.id == id }) update(receipt)
            pendingDocumentTurn = null
        } finally {
            busy = false
        }
    }

    fun noteDocumentStatus(message: String) {
        receiptNotice = message
    }

    fun dismissMissingDocumentTurn(id: String) {
        if (!busy && unconfirmedDocumentTurn == id) pendingDocumentTurn = null
    }

    var messages by mutableStateOf(emptyList<ChatMessage>())
    private var replyModelAvailable by mutableStateOf<Boolean?>(null)
    val modelConfigured get() = replyModelAvailable == true
    val modelKnownUnavailable get() = replyModelAvailable == false
    fun invalidateReplyModel() {
        historyGeneration++
        replyModelAvailable = null
    }

    private var transcriptRevision = 0L
    private var historyGeneration = 0L
    var historyLoaded by mutableStateOf(false)
    var hasMore by mutableStateOf(false)
    var nextBefore by mutableStateOf<String?>(null)
    var loadingOlder by mutableStateOf(false)
    private var working by mutableStateOf(false)
    var busy: Boolean
        get() = working
        set(value) {
            if (value) historyGeneration++
            working = value
        }
    private var operationError by mutableStateOf<String?>(null)
    var historyError by mutableStateOf<String?>(null)
        private set
    var error: String?
        get() = operationError ?: historyError
        set(value) {
            operationError = value
            historyError = null
        }
    var replyActivity by mutableStateOf<String?>(null)
    var justCompletedReply by mutableStateOf<String?>(null)
    var streamingText by mutableStateOf("")
    var stopping by mutableStateOf(false)

    // Every generation of a reply carries its own run id, so a stop request or a late delta from
    // an earlier attempt can never touch a later retry of the same message.
    var activeReplyRunId by mutableStateOf<String?>(null)
    val remoteReply: ChatMessage?
        get() = if (replyActivity != null) null else messages.lastOrNull { it.replyStatus == "running" }
    var streamingLookup by mutableStateOf(emptyList<local.abu.data.LookupStep>())
        private set
    var autoLookup by mutableStateOf(false)
    internal var activeReplyJob: Job? = null

    suspend fun requestReply(
        client: ChatClient,
        token: String,
        id: String,
        retry: Boolean,
        regenerate: Boolean = false,
        lookup: Boolean = false,
        resumeLookup: String? = null,
        fallback: local.abu.data.ReplyFallbackPreview? = null,
    ) {
        val turn = messages.firstOrNull { it.id == id }
        val documentIds = turn?.let { message ->
            message.selectedDocumentIds.ifEmpty { message.documentSources.map { it.documentId }.distinct() }
        }.orEmpty()
        if (documentIds.isNotEmpty() && (lookup || resumeLookup != null)) {
            throw ChatException("文档回复不使用联网或自动查询", "document_source_conflict")
        }
        val runId = if (fallback == null) startStreaming(id) else startStreaming(id, fallback.runId)
        currentCoroutineContext()[Job]?.let { bindReplyJob(runId, it) }
        try {
            val reply = client.replyStream(
                token, id, retry, botId, runId, regenerate, sessionId, autoLookup = lookup, resumeLookup = resumeLookup,
                onLookup = { if (activeReplyRunId == runId) streamingLookup = it },
                expectedDocumentIds = documentIds,
                routingRevision = fallback?.routingRevision ?: turn?.routingRevision.orEmpty(), fallback = fallback,
            ) { delta -> appendDelta(id, delta, runId) }
            currentCoroutineContext().ensureActive()
            if (activeReplyRunId == runId) acceptReply(reply)
        } finally {
            finishStreaming(runId)
        }
    }

    fun startStreaming(messageId: String, runId: String = java.util.UUID.randomUUID().toString()): String {
        historyGeneration++
        replyActivity = messageId
        activeReplyRunId = runId
        activeReplyJob = null
        streamingText = ""
        streamingLookup = emptyList()
        stopping = false
        return runId
    }

    fun bindReplyJob(runId: String, job: Job) {
        if (activeReplyRunId == runId) activeReplyJob = job
    }

    // Only the active reply may append, so a late delta cannot leak into another message.
    fun appendDelta(messageId: String, delta: String, runId: String? = null) {
        if (replyActivity == messageId && (runId == null || activeReplyRunId == runId) && delta.isNotEmpty()) {
            streamingText += delta
        }
    }

    // Cancels the job of exactly this generation; an outdated run id cancels nothing.
    fun cancelReplyJobIfMatching(runId: String): Boolean {
        if (activeReplyRunId != runId) return false
        val job = activeReplyJob ?: return false
        job.cancel()
        return true
    }

    fun finishStreaming(runId: String? = null) {
        if (runId != null && activeReplyRunId != runId) return
        replyActivity = null
        activeReplyRunId = null
        activeReplyJob = null
        streamingText = ""
        streamingLookup = emptyList()
        stopping = false
    }

    fun removeMessage(messageId: String) {
        transcriptRevision++
        messages = messages.filterNot { it.id == messageId }
        if (quotedMessage?.id == messageId) {
            quotedMessage = null
            receiptNotice = "引用的消息已删除，已自动取消引用。"
        }
    }

    suspend fun clearAfterServerConfirmation(clearOnServer: suspend () -> Unit) {
        clearOnServer()
        currentCoroutineContext().ensureActive()
        clearAll()
    }

    // Clears the transcript while keeping the draft the user is still editing.
    fun clearAll() {
        transcriptRevision++
        messages = emptyList()
        hasMore = false
        nextBefore = null
        error = null
        quotedMessage = null
        pendingDocumentTurn = null
        receiptNotice = null
    }

    fun acceptReply(message: ChatMessage) {
        update(message)
        if (message.replyStatus == "completed") justCompletedReply = java.util.UUID.randomUUID().toString()
    }

    fun update(message: ChatMessage) {
        require(message.botId == botId && message.sessionId == sessionId)
        val index = messages.indexOfFirst { it.id == message.id }
        val replaced = index >= 0 && messages[index] != message
        messages = if (index < 0) messages + message
        else messages.map { if (it.id == message.id) message else it }
        if (replaced || index < 0) {
            transcriptRevision++
        }
    }

    var renderedVersion by mutableStateOf<String?>(null)
        private set

    val syncIdle get() = !retired && !busy && !loadingOlder && !stopping && replyActivity == null

    // Read back the loaded window, not just the newest page: an edit or a
    // deletion may be below the first page. Never confirm a pending send here.
    suspend fun syncHistory(
        version: String?, current: () -> Boolean, load: suspend (String?) -> ChatHistory,
    ): Boolean {
        if (!syncIdle || !current()) return false
        val generation = ++historyGeneration
        val revision = transcriptRevision
        val window = maxOf(50, messages.size)
        val rows = ArrayDeque<ChatMessage>()
        val ids = mutableSetOf<String>()
        var before: String? = null
        var page: ChatHistory
        do {
            page = load(before)
            currentCoroutineContext().ensureActive()
            if (!syncIdle || generation != historyGeneration || revision != transcriptRevision || !current()) return false
            require(page.sessionId == sessionId && page.messages.all {
                it.botId == botId && it.sessionId == sessionId && ids.add(it.id)
            })
            rows.addAll(0, page.messages)
            before = page.nextBefore
            if (page.hasMore) require(before != null && page.messages.isNotEmpty())
        } while (page.hasMore && rows.size < window)
        if (rows.any(::matchesDocumentReceipt)) pendingDocumentTurn = null
        val trimmed = rows.size > window
        while (rows.size > window) rows.removeFirst()
        if (messages != rows) {
            messages = rows.toList()
            transcriptRevision++
        }
        replyModelAvailable = page.modelConfigured
        hasMore = trimmed || page.hasMore
        nextBefore = if (trimmed) rows.first().id else page.nextBefore
        historyLoaded = true
        historyError = null
        if (version != null) renderedVersion = version
        return true
    }

    suspend fun followVersion(
        client: ChatClient, token: String, version: String,
        current: () -> Boolean, unauthorized: () -> Unit,
    ) {
        var backoff = 1_000L
        while (!retired && current() && renderedVersion != version) {
            // Busy can start and finish in one frame, without a new LaunchedEffect.
            if (!syncIdle) {
                snapshotFlow { syncIdle || retired || !current() }.first { it }
                continue
            }
            try {
                if (!historyLoaded && messages.isEmpty()) {
                    // A known revision owns the first page. Keep normal recovery and
                    // pending-send reconciliation, but commit only for this revision.
                    var revoked = false
                    val loaded = refreshHistory(onUnauthorized = {
                        revoked = true
                        unauthorized()
                    }, isStillCurrent = current) {
                        client.loadHistory(token, botId, sessionId, limit = 50)
                    }
                    if (revoked) return
                    if (loaded) {
                        renderedVersion = version
                        return
                    }
                } else if (syncHistory(version, current) { before ->
                    client.loadHistory(token, botId, sessionId, before, limit = 50)
                }) return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (retired || !current()) return
                if ((e as? ChatException)?.statusCode == 401) {
                    unauthorized()
                    return
                }
            }
            if (retired || !current()) return
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(30_000L)
        }
    }

    private var refreshing: Job? = null
    private var retired by mutableStateOf(false)

    fun retire() {
        retired = true
        historyGeneration++
        activeReplyJob?.cancel()
    }

    internal suspend fun refreshHistory(
        onUnauthorized: () -> Unit = {},
        isStillCurrent: () -> Boolean = { true },
        load: suspend () -> ChatHistory,
    ): Boolean {
        // A list prefetch can still be unwinding when the detail effect starts.
        // Wait for that cancelled owner only; never queue behind a live refresh or send.
        refreshing?.takeIf { it.isCancelled }?.join()
        currentCoroutineContext().ensureActive()
        if (retired || busy || loadingOlder || replyActivity != null || !isStillCurrent()) return false
        refreshing = currentCoroutineContext()[Job]
        busy = true
        historyError = null
        return try {
            readLatestHistory(load, isStillCurrent, recoverTransport = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val api = e as? ChatException
            if (api?.statusCode == 401 || api?.code == "unauthorized") {
                error = "登录已失效，请重新登录。"
                onUnauthorized()
            } else {
                historyError = when (api?.code) {
                    "invalid_response" -> "对话记录格式异常，未更新。"
                    "response_too_large" -> "对话记录过大，未更新。"
                    "session_not_found" -> "会话不存在，请刷新会话列表。"
                    "bot_not_found" -> "角色不可用，请刷新角色列表。"
                    else -> if (api?.statusCode != null) "读取对话失败（HTTP ${api.statusCode}）。"
                        else "读取对话失败，请检查连接后刷新。"
                }
            }
            false
        } finally {
            refreshing = null
            busy = false
        }
    }

    internal suspend fun loadOlderHistory(
        onUnauthorized: () -> Unit = {},
        load: suspend (String) -> ChatHistory,
    ): Int {
        val cursor = nextBefore ?: return 0
        if (retired || !hasMore || loadingOlder || busy || replyActivity != null) return 0
        val revision = transcriptRevision
        historyGeneration++
        loadingOlder = true
        error = null
        return try {
            val older = load(cursor)
            currentCoroutineContext().ensureActive()
            if (!retired && revision == transcriptRevision) prependOlderHistory(older) else 0
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (retired || revision != transcriptRevision) return 0
            val unauthorized = (e as? local.abu.data.ChatException)?.let {
                it.statusCode == 401 || it.code == "unauthorized"
            } == true
            if (unauthorized) {
                error = "登录已失效，请重新登录。"
                onUnauthorized()
            } else {
                error = "加载更早消息失败，请重试。"
            }
            0
        } finally {
            loadingOlder = false
        }
    }

    internal fun prependOlderHistory(older: ChatHistory): Int {
        require(older.sessionId == sessionId)
        require(older.messages.all { it.botId == botId && it.sessionId == sessionId })
        acknowledge(older.messages)
        val existingIds = messages.mapTo(HashSet()) { it.id }
        val fresh = older.messages.filterNot { it.id in existingIds }
        if (fresh.isNotEmpty()) {
            transcriptRevision++
            messages = fresh + messages
        }
        hasMore = older.hasMore
        nextBefore = older.nextBefore
        return fresh.size
    }

    suspend fun reload(client: ChatClient, token: String, limit: Int? = 50) {
        readLatestHistory({ client.loadHistory(token, botId, sessionId = sessionId, limit = limit) })
    }

    private suspend fun readLatestHistory(
        load: suspend () -> ChatHistory,
        isStillCurrent: () -> Boolean = { true },
        recoverTransport: Boolean = false,
    ): Boolean {
        val generation = ++historyGeneration
        val revision = transcriptRevision
        suspend fun current(): Boolean {
            currentCoroutineContext().ensureActive()
            return !retired && generation == historyGeneration && revision == transcriptRevision && isStillCurrent()
        }
        if (!current()) return false
        val history = try {
            try {
                load()
            } catch (e: ChatException) {
                if (!recoverTransport || e.code != "history_transport") throw e
                if (!current()) return false
                delay(200)
                if (!current()) return false
                withTimeoutOrNull(5_000) { load() } ?: throw e
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            if (!current()) return false
            throw e
        }
        if (!current()) return false
        require(history.sessionId == sessionId && history.messages.all { it.botId == botId && it.sessionId == sessionId })
        acknowledge(history.messages)
        transcriptRevision++
        messages = history.messages
        replyModelAvailable = history.modelConfigured
        hasMore = history.hasMore
        nextBefore = history.nextBefore
        historyLoaded = true
        return true
    }
}
