package local.abu.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
import local.abu.ui.model.memoryCommandBody
import local.abu.ui.model.newChatTextError
import local.abu.ui.model.sendableChatText
import local.abu.ui.model.InMemoryDraftStorage

internal class ChatSession(
    val token: String,
    private val drafts: DraftStorage = InMemoryDraftStorage(),
    private val pendingStore: PendingSendStore? = null,
    private val adoptLegacyDrafts: Boolean = false,
    private val memoryStore: PendingMemoryStore? = null,
    private val collabStore: PendingCollaborationStore? = null,
) {
    private val conversations = mutableMapOf<Pair<String, String>, ChatState>()
    private val activeSessions = mutableStateMapOf<String, String>()
    private val botSessions = mutableStateMapOf<String, List<ChatSessionInfo>>()

    fun activeSessionId(botId: String): String = activeSessions[botId] ?: DEFAULT_SESSION_ID

    fun selectSession(botId: String, sessionId: String) {
        activeSessions[botId] = sessionId
    }

    fun sessionsForBot(botId: String): List<ChatSessionInfo> = botSessions[botId] ?: listOf(
        ChatSessionInfo(DEFAULT_SESSION_ID, botId, "默认对话", "", ""),
    )

    fun setSessions(botId: String, sessions: List<ChatSessionInfo>) {
        botSessions[botId] = sessions
        val current = activeSessionId(botId)
        if (sessions.none { it.id == current }) {
            activeSessions[botId] = DEFAULT_SESSION_ID
        }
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

    fun forSession(botId: String, sessionId: String): ChatState =
        conversations.getOrPut(botId to sessionId) {
            ChatState(
                botId = botId,
                sessionId = sessionId,
                readPending = pendingStore?.let { store -> { store.read(botId, sessionId) } },
                writePending = { old, next -> pendingStore?.replace(botId, sessionId, old, next) },
                initialDraft = loadDraft(botId, sessionId),
                onDraftChanged = { draft -> drafts.save(draftBot(botId), sessionId, draft) },
                onDraftConfirmed = { revision -> drafts.clearConfirmed(draftBot(botId), sessionId, revision) },
            )
        }

    fun memory(bot: String) = ChatMemoryState(bot,
        readPending = memoryStore?.let { { it.read(bot) } },
        writePending = { old, next -> memoryStore?.replace(bot, old, next) },
    )

    fun collaboration(bot: String, session: String) = ChatCollaborationState(bot, session,
        readPending = collabStore?.let { { it.read(bot, session) } },
        writePending = { old, next -> collabStore?.replace(bot, session, old, next) },
    )

    fun allLoadedMessagesForBot(botId: String): List<ChatMessage> {
        val currentId = activeSessionId(botId)
        val merged = mutableListOf<ChatMessage>()
        conversations.forEach { (key, state) ->
            if (key.first == botId && key.second != currentId) {
                merged += state.messages
            }
        }
        conversations[botId to currentId]?.let { merged += it.messages }
        return merged
    }

    fun removeSession(botId: String, sessionId: String) {
        conversations.remove(botId to sessionId)?.activeReplyJob?.cancel()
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
        val keys = conversations.keys.filter { it.first == botId }
        keys.forEach { key -> conversations.remove(key)?.activeReplyJob?.cancel() }
        activeSessions.remove(botId)
        botSessions.remove(botId)
        collabStore?.removeBot(botId)
        memoryStore?.removeBot(botId)
        pendingStore?.removeBot(botId)
        drafts.removeBot(draftBot(botId))
        if (adoptLegacyDrafts) drafts.removeBot(botId)
    }

    fun cancelAll() {
        conversations.values.forEach { it.activeReplyJob?.cancel() }
        conversations.clear()
        activeSessions.clear()
        botSessions.clear()
    }
}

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
                onDraftChanged(draftState)
            }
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
    ) {
        if (busy || loadingOlder || pendingStorageUnavailable) return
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
            PendingSend(java.util.UUID.randomUUID().toString(), text, draftState.revision).also(::replacePending)
        }
        busy = true
        error = null
        receiptNotice = null
        try {
            val receipt = try {
                post(ticket)
            } catch (e: ChatException) {
                currentCoroutineContext().ensureActive()
                // Only these command rejections from POST /messages precede message persistence.
                // A replay still needs its original server receipt; never clear on local validation alone.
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
            if (!retryOriginal && modelConfigured && receipt.replyStatus.isEmpty()) startReply(receipt.id)
        } finally {
            busy = false
        }
    }

    var messages by mutableStateOf(emptyList<ChatMessage>())
    var modelConfigured by mutableStateOf(false)
    var historyLoaded by mutableStateOf(false)
    var hasMore by mutableStateOf(false)
    var nextBefore by mutableStateOf<String?>(null)
    var loadingOlder by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var replyActivity by mutableStateOf<String?>(null)
    var justCompletedReply by mutableStateOf<String?>(null)
    var streamingText by mutableStateOf("")
    var stopping by mutableStateOf(false)

    // Every generation of a reply carries its own run id, so a stop request or a late delta from
    // an earlier attempt can never touch a later retry of the same message.
    var activeReplyRunId by mutableStateOf<String?>(null)
    internal var activeReplyJob: Job? = null

    fun startStreaming(messageId: String, runId: String = java.util.UUID.randomUUID().toString()): String {
        replyActivity = messageId
        activeReplyRunId = runId
        activeReplyJob = null
        streamingText = ""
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
        stopping = false
    }

    fun removeMessage(messageId: String) {
        messages = messages.filterNot { it.id == messageId }
    }

    // Clears the transcript while keeping the draft the user is still editing.
    fun clearAll() {
        messages = emptyList()
        hasMore = false
        nextBefore = null
        error = null
    }

    fun acceptReply(message: ChatMessage) {
        update(message)
        if (message.replyStatus == "completed") justCompletedReply = java.util.UUID.randomUUID().toString()
    }

    fun update(message: ChatMessage) {
        require(message.botId == botId && message.sessionId == sessionId)
        val index = messages.indexOfFirst { it.id == message.id }
        messages = if (index < 0) messages + message
        else messages.map { if (it.id == message.id) message else it }
    }

    internal suspend fun refreshHistory(
        onUnauthorized: () -> Unit = {},
        load: suspend () -> ChatHistory,
    ) {
        busy = true
        error = null
        try {
            applyHistory(load())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val unauthorized = (e as? local.abu.data.ChatException)?.let {
                it.statusCode == 401 || it.code == "unauthorized"
            } == true
            if (unauthorized) {
                error = "登录已失效，请重新登录。"
                onUnauthorized()
            } else {
                error = "读取对话失败，请检查连接后刷新。"
            }
        } finally {
            busy = false
        }
    }

    internal suspend fun loadOlderHistory(
        onUnauthorized: () -> Unit = {},
        load: suspend (String) -> ChatHistory,
    ): Int {
        val cursor = nextBefore ?: return 0
        if (!hasMore || loadingOlder || busy) return 0
        loadingOlder = true
        error = null
        return try {
            val older = load(cursor)
            currentCoroutineContext().ensureActive()
            prependOlderHistory(older)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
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
            messages = fresh + messages
        }
        modelConfigured = older.modelConfigured
        hasMore = older.hasMore
        nextBefore = older.nextBefore
        return fresh.size
    }

    suspend fun reload(client: ChatClient, token: String, limit: Int? = 50) {
        applyHistory(client.loadHistory(token, botId, sessionId = sessionId, limit = limit))
    }

    private suspend fun applyHistory(history: ChatHistory) {
        currentCoroutineContext().ensureActive()
        require(history.sessionId == sessionId && history.messages.all { it.botId == botId && it.sessionId == sessionId })
        acknowledge(history.messages)
        messages = history.messages
        modelConfigured = history.modelConfigured
        hasMore = history.hasMore
        nextBefore = history.nextBefore
        historyLoaded = true
    }
}
