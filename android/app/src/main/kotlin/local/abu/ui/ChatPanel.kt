package local.abu.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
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

    fun sessionInfo(botId: String, sessionId: String): ChatSessionInfo? =
        botSessions[botId]?.firstOrNull { it.id == sessionId }

    /** Updates exactly one session row (model snapshot) without replacing the directory. */
    fun upsertSession(botId: String, updated: ChatSessionInfo) {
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
        conversations.remove(botId to sessionId)?.retire()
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
        keys.forEach { key -> conversations.remove(key)?.retire() }
        activeSessions.remove(botId)
        botSessions.remove(botId)
        collabStore?.removeBot(botId)
        memoryStore?.removeBot(botId)
        pendingStore?.removeBot(botId)
        drafts.removeBot(draftBot(botId))
        if (adoptLegacyDrafts) drafts.removeBot(botId)
    }

    fun cancelAll() {
        conversations.values.forEach { it.retire() }
        conversations.clear()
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

    var summaryExpanded by mutableStateOf(false)
    var summaryText by mutableStateOf<String?>(null)
        private set
    var summaryLoaded by mutableStateOf(false)
        private set
    var summaryLoading by mutableStateOf(false)
        private set
    var summaryError by mutableStateOf<String?>(null)
        private set
    private var summaryGeneration = 0L

    fun invalidateSummary() {
        summaryGeneration++
        summaryText = null
        summaryLoaded = false
        summaryLoading = false
        summaryError = null
    }

    suspend fun loadSummary(
        force: Boolean = false,
        onUnauthorized: () -> Unit = {},
        fetch: suspend () -> String,
    ) {
        if (summaryLoading) return
        if (!force && summaryLoaded) return
        val gen = ++summaryGeneration
        summaryLoading = true
        summaryError = null
        try {
            val loaded = fetch()
            currentCoroutineContext().ensureActive()
            if (gen == summaryGeneration) {
                summaryText = loaded
                summaryLoaded = true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (gen == summaryGeneration) {
                val apiError = e as? ChatException
                val unauthorized = apiError?.statusCode == 401 || apiError?.code == "unauthorized"
                if (unauthorized) {
                    summaryError = "登录已失效，请重新登录。"
                    onUnauthorized()
                } else {
                    summaryError = apiError?.message?.takeIf { it.isNotBlank() } ?: "读取会话摘要失败，请稍后重试。"
                }
            }
        } finally {
            if (gen == summaryGeneration) summaryLoading = false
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
        loadReplyHistory: (suspend () -> ChatHistory)? = null,
        isStillCurrent: () -> Boolean = { true },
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
    var busy by mutableStateOf(false)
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
    ) {
        val runId = startStreaming(id)
        currentCoroutineContext()[Job]?.let { bindReplyJob(runId, it) }
        try {
            val reply = client.replyStream(
                token, id, retry, botId, runId, regenerate, sessionId, autoLookup = lookup, resumeLookup = resumeLookup,
                onLookup = { if (activeReplyRunId == runId) streamingLookup = it },
            ) { delta -> appendDelta(id, delta, runId) }
            currentCoroutineContext().ensureActive()
            if (activeReplyRunId == runId) acceptReply(reply)
        } finally {
            finishStreaming(runId)
        }
    }

    fun startStreaming(messageId: String, runId: String = java.util.UUID.randomUUID().toString()): String {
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
        invalidateSummary()
    }

    // Clears the transcript while keeping the draft the user is still editing.
    fun clearAll() {
        transcriptRevision++
        messages = emptyList()
        hasMore = false
        nextBefore = null
        error = null
        quotedMessage = null
        invalidateSummary()
    }

    fun acceptReply(message: ChatMessage) {
        update(message)
        invalidateSummary()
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
            invalidateSummary()
        }
    }

    private var refreshing: Job? = null
    private var retired = false

    fun retire() {
        retired = true
        historyGeneration++
        activeReplyJob?.cancel()
    }

    internal suspend fun refreshHistory(
        onUnauthorized: () -> Unit = {},
        isStillCurrent: () -> Boolean = { true },
        load: suspend () -> ChatHistory,
    ) {
        // A list prefetch can still be unwinding when the detail effect starts.
        // Wait for that cancelled owner only; never queue behind a live refresh or send.
        refreshing?.takeIf { it.isCancelled }?.join()
        currentCoroutineContext().ensureActive()
        if (retired || busy || loadingOlder || replyActivity != null || !isStillCurrent()) return
        refreshing = currentCoroutineContext()[Job]
        busy = true
        historyError = null
        try {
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
