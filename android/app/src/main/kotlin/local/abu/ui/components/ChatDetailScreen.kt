package local.abu.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import androidx.lifecycle.Lifecycle.State
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import local.abu.R
import local.abu.data.Bot
import local.abu.data.ChatClient
import local.abu.data.ChatException
import local.abu.data.ChatMessage
import local.abu.data.ChatSessionInfo
import local.abu.data.CollaborationRun
import local.abu.data.DEFAULT_SESSION_ID
import local.abu.data.TaskScheduleClient
import local.abu.data.reminderDraft
import local.abu.data.summary
import local.abu.ui.ChatSession
import local.abu.ui.ChatState
import local.abu.ui.model.BotsState
import local.abu.ui.model.ChatReminderCoordinator
import local.abu.ui.model.MemoryCommandKind
import local.abu.ui.model.classifyMemoryCommand
import local.abu.ui.model.collabReminderPlanId
import local.abu.ui.model.collaborationStatusLabel
import local.abu.ui.model.extractReminderSuggestionContent
import local.abu.ui.model.RememberCandidate
import local.abu.ui.model.formatChatDayHeader
import local.abu.ui.model.formatRelativeChatTime
import local.abu.ui.model.formatShortClock
import local.abu.ui.model.chatMessageError
import local.abu.ui.model.newChatTextError
import local.abu.ui.model.shouldShowTimeHeader
import local.abu.ui.model.truncateCodePoints
import local.abu.ui.model.workflowChatErrorMessage
import local.abu.ui.navigation.AppNavigationState
import java.util.UUID

private const val CHAT_PAGE_LIMIT = 50

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatDetailScreen(
    client: ChatClient,
    scheduleClient: TaskScheduleClient,
    token: String,
    session: ChatSession,
    state: ChatState,
    navState: AppNavigationState,
    bot: Bot,
    bots: List<Bot>,
    botsState: BotsState,
    scope: CoroutineScope,
    familyAccountEnabled: Boolean = false,
    notificationsEnabled: Boolean = false,
    notificationsSystemAllowed: Boolean = true,
    onEditBot: () -> Unit = {},
    onRefreshBots: suspend () -> Unit = {},
    onOpenTasksForBot: (String) -> Unit = {},
    onOpenBrowser: (ChatMessage?) -> Unit = {},
    onPlanChanged: () -> Unit = {},
    onOpenMaterialUri: (Uri, String?) -> Unit = { _, _ -> },
    onUnauthorized: () -> Unit = {},
    refreshSignal: Int = 0,
    onDistillMiniApp: (String?) -> Unit = {},
    sessionModelSeed: () -> local.abu.ui.model.SessionModelSeed = {
        local.abu.ui.model.SessionModelSeed(null, null)
    },
    onApps: () -> Unit,
) {
    val listState = rememberLazyListState()
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    var refresh by remember { mutableIntStateOf(0) }
    var historyRetry by remember { mutableIntStateOf(0) }
    var menuOpen by remember { mutableStateOf(false) }
    var composerMenuOpen by remember { mutableStateOf(false) }
    var pendingPickerMimeHint by remember { mutableStateOf<String?>(null) }
    var messageMenuId by remember { mutableStateOf<String?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<ChatMessage?>(null) }
    var editingMessage by remember { mutableStateOf<ChatMessage?>(null) }
    var editDraft by remember { mutableStateOf("") }
    var searchOpen by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var searchCursor by remember { mutableIntStateOf(0) }
    var copiedKey by remember { mutableStateOf<String?>(null) }
    var showSessionList by remember { mutableStateOf(false) }
    var showActions by remember { mutableStateOf(false) }
    var replyMenuId by remember { mutableStateOf<String?>(null) }
    var distillConfirmMessageId by remember { mutableStateOf<String?>(null) }
    var expandedReplyId by remember { mutableStateOf<String?>(null) }
    var newSessionTitle by remember { mutableStateOf("") }
    var sessionBusy by remember { mutableStateOf(false) }
    var sessionError by remember { mutableStateOf<String?>(null) }
    var renamingSession by remember { mutableStateOf<ChatSessionInfo?>(null) }
    var renameDraft by remember { mutableStateOf("") }
    var deletingSession by remember { mutableStateOf<ChatSessionInfo?>(null) }
    var handoffSourceMessage by remember { mutableStateOf<ChatMessage?>(null) }
    var collabReminderTarget by remember { mutableStateOf<CollaborationRun?>(null) }

    val materialPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val hint = pendingPickerMimeHint
        pendingPickerMimeHint = null
        if (uri != null) {
            onOpenMaterialUri(uri, hint)
        }
    }

    val reminders = remember(session, state, scheduleClient, token) {
        ChatReminderCoordinator(
            familyAccountEnabled = { familyAccountEnabled },
            getPlan = scheduleClient::get,
            fetchDraft = { tok, bId, sId, msgId, tz -> client.reminderDraft(tok, bId, sId, msgId, tz) },
            createPlan = scheduleClient::create,
            deletePlan = scheduleClient::delete,
            onUnauthorized = onUnauthorized,
            currentSessionId = { state.sessionId },
        )
    }
    var attached by remember(state, token) { mutableStateOf(false) }
    DisposableEffect(reminders) {
        attached = true
        onDispose {
            attached = false
            reminders.invalidate()
        }
    }
    fun isCurrentConversation() = attached && session.activeSessionId(bot.id) == state.sessionId

    val sessions = session.sessionsForBot(bot.id)
    val activeSessionTitle = sessions.firstOrNull { it.id == state.sessionId }?.title
        ?: if (state.sessionId == DEFAULT_SESSION_ID) "默认对话" else "对话"
    var memoryPage by remember { mutableStateOf<MemoryPage?>(null) }
    var rememberPrompt by remember { mutableStateOf<String?>(null) }
    var showCollaboration by remember { mutableStateOf(false) }
    val collaboration = remember(session, state) { session.collaboration(bot.id, state.sessionId) }
    SessionCollaboration(
        client = client,
        token = token,
        state = collaboration,
        title = activeSessionTitle,
        bots = bots,
        botsState = botsState,
        messages = state.messages,
        show = showCollaboration,
        initialSourceMessage = handoffSourceMessage,
        onConsumeInitialSource = { handoffSourceMessage = null },
        onRefreshBots = onRefreshBots,
        onContinueInChat = { run ->
            val targetName = if (run.targetBotId.isNotEmpty()) {
                local.abu.ui.model.resolveBotDisplayName(run.targetBotId, bots)
            } else {
                "协作角色"
            }
            val excerpt = truncateCodePoints(run.result.trim(), 500)
            state.setReminderMode(null)
            state.draft = "基于「$targetName」的协作结果继续：\n$excerpt\n\n下一步请帮我："
        },
        onConvertToReminder = { run ->
            collabReminderTarget = run
        },
        close = { showCollaboration = false },
        onUnauthorized = onUnauthorized,
    )
    collabReminderTarget?.let { run ->
        StandaloneReminderConfirmDialog(
            title = "将协作建议转为待确认提醒",
            planId = collabReminderPlanId(run.id),
            initialContent = extractReminderSuggestionContent(run.result),
            token = token,
            botId = bot.id,
            sessionId = state.sessionId,
            coordinator = reminders,
            scope = scope,
            notificationsEnabled = notificationsEnabled,
            notificationsSystemAllowed = notificationsSystemAllowed,
            onOpenTasks = { onOpenTasksForBot(bot.id) },
            onPlanChanged = onPlanChanged,
            onDismiss = { collabReminderTarget = null },
        )
    }
    memoryPage?.let { page ->
        val memory = remember(session, state) { session.memory(bot.id) }
        ChatMemoryDialog(client, token, bot, state.messages, memory, page, onUnauthorized, onSaved = {
            if (rememberPrompt != null && state.draft == rememberPrompt) state.draft = ""
            rememberPrompt = null
        }) { memoryPage = null; rememberPrompt = null }
    }
    val hasSummaryHeader = state.messages.isNotEmpty()
    val headerOffset = (if (state.hasMore) 1 else 0) + (if (hasSummaryHeader) 1 else 0)

    val matchingIndices = remember(state.messages, searchQuery, searchOpen) {
        val needle = searchQuery.trim()
        if (!searchOpen || needle.isEmpty()) emptyList()
        else state.messages.indices.filter { idx ->
            val msg = state.messages[idx]
            msg.content.contains(needle, ignoreCase = true) ||
                msg.reply.contains(needle, ignoreCase = true)
        }
    }
    LaunchedEffect(matchingIndices, headerOffset) {
        if (matchingIndices.isNotEmpty()) {
            searchCursor = matchingIndices.lastIndex
            listState.scrollToItem(matchingIndices[searchCursor] + headerOffset)
        } else {
            searchCursor = 0
        }
    }

    fun copyText(text: String, feedbackKey: String? = null) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("abu-chat", text))
        if (feedbackKey != null) copiedKey = feedbackKey
    }

    LaunchedEffect(copiedKey) {
        if (copiedKey != null) {
            delay(1_500)
            copiedKey = null
        }
    }

    fun reportIfUnauthorized(e: Exception): Boolean {
        val unauth = (e as? ChatException)?.let { it.statusCode == 401 || it.code == "unauthorized" } == true
        if (unauth) onUnauthorized()
        return unauth
    }

    suspend fun refreshVisibleHistory() {
        state.refreshHistory(onUnauthorized = onUnauthorized, isStillCurrent = ::isCurrentConversation) {
            client.loadHistory(token, state.botId, sessionId = state.sessionId, limit = CHAT_PAGE_LIMIT)
        }
        if (!isCurrentConversation() || state.historyError != null) return
        state.messages.lastOrNull { it.taskDeliveryId.isNotEmpty() }?.let { delivery ->
            reminders.reconcileDelivery(token, bot.id, state.sessionId, delivery, scheduleClient)
        }
    }

    LaunchedEffect(state, token, refresh, refreshSignal, historyRetry) {
        if (token.isBlank()) return@LaunchedEffect
        refreshVisibleHistory()
    }

    LaunchedEffect(session, bot.id, token, refresh) {
        if (token.isBlank()) return@LaunchedEffect
        try {
            val loaded = client.listSessions(token, bot.id)
            currentCoroutineContext().ensureActive()
            session.setSessions(bot.id, loaded)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            reportIfUnauthorized(e)
        }
    }

    val lastMessageId = state.messages.lastOrNull()?.id
    LaunchedEffect(lastMessageId) {
        if (state.messages.isNotEmpty()) {
            listState.scrollToItem(state.messages.lastIndex + headerOffset)
        }
    }

    // Foreground-only reconciliation for late scheduled results. No background service: the loop
    // runs only while this conversation is visible and paused work resumes on the next tick.
    val lifecycleOwner = LocalLifecycleOwner.current
    val remote = state.remoteReply
    LaunchedEffect(state, token, remote?.id, remote?.runId) {
        while (true) {
            delay(if (remote != null) 1_500L else 15_000L)
            if (!lifecycleOwner.lifecycle.currentState.isAtLeast(State.RESUMED)) continue
            if (token.isBlank() || state.busy || state.replyActivity != null || state.historyError != null) continue
            refreshVisibleHistory()
        }
    }

    LaunchedEffect(state.streamingText.length) {
        if (state.streamingText.isNotEmpty() && state.messages.isNotEmpty()) {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            val bottomIndex = state.messages.lastIndex + headerOffset
            if (lastVisible >= bottomIndex - 1) {
                listState.scrollToItem(bottomIndex)
            }
        }
    }

    suspend fun refreshAfterError() {
        try {
            state.reload(client, token, limit = CHAT_PAGE_LIMIT)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    suspend fun requestReply(id: String, retry: Boolean, regenerate: Boolean = false) {
        state.requestReply(client, token, id, retry, regenerate)
    }

    fun stopReply() {
        val activeId = state.replyActivity ?: remote?.id ?: return
        val runId = state.activeReplyRunId ?: remote?.runId
        if (state.stopping || token.isBlank()) return
        state.stopping = true
        scope.launch {
            val cancelledRemotely = try {
                withTimeoutOrNull(3_000) {
                    client.cancelReply(token, activeId, state.botId, runId = runId, sessionId = state.sessionId)
                } ?: false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (runId == null || state.activeReplyRunId != runId) {
                state.stopping = false
                if (isCurrentConversation()) refreshVisibleHistory()
                if (!cancelledRemotely && state.remoteReply?.id == activeId) {
                    state.error = "未确认停止，仍在同步服务端进度。"
                }
            } else if (!cancelledRemotely) {
                // Network dropped, timed out, or server no longer active: abort only this exact run.
                state.cancelReplyJobIfMatching(runId)
            } else {
                // Give the server a short window to flush the final `done` frame with partial text.
                delay(2_500)
                state.cancelReplyJobIfMatching(runId)
            }
        }
    }

    fun loadOlder() {
        if (token.isBlank() || !state.hasMore || state.loadingOlder || state.busy) return
        scope.launch {
            val added = state.loadOlderHistory(onUnauthorized = onUnauthorized) { beforeId ->
                client.loadHistory(
                    token = token,
                    botId = state.botId,
                    sessionId = state.sessionId,
                    before = beforeId,
                    limit = CHAT_PAGE_LIMIT,
                )
            }
            if (added > 0) {
                val nextOffset = (if (state.hasMore) 1 else 0) + (if (state.messages.isNotEmpty()) 1 else 0)
                listState.scrollToItem((added + nextOffset).coerceAtMost(state.messages.lastIndex + nextOffset))
            }
        }
    }

    suspend fun ensureSessionModelSnapshot(): String? {
        val capturedToken = token
        val capturedState = state
        val capturedSession = capturedState.sessionId
        val seed = sessionModelSeed()
        suspend fun loadHistory() = capturedState.refreshHistory(onUnauthorized = onUnauthorized, isStillCurrent = ::isCurrentConversation) {
            client.loadHistory(capturedToken, bot.id, sessionId = capturedSession, limit = CHAT_PAGE_LIMIT)
        }
        suspend fun writeSnapshot(source: String, modelId: String) {
            try {
                val updated = client.setSessionModel(capturedToken, capturedSession, source, modelId, bot.id)
                currentCoroutineContext().ensureActive()
                if (isCurrentConversation()) {
                    session.upsertSession(bot.id, updated)
                    capturedState.invalidateReplyModel()
                }
            } catch (e: Exception) {
                if ((e as? ChatException)?.let { it.statusCode == 401 || it.code == "unauthorized" } == true) {
                    onUnauthorized()
                }
                throw e
            }
        }
        val result = local.abu.ui.model.ensureSessionForRequest(
            seed = seed,
            state = {
                local.abu.ui.model.SessionRequestState(
                    info = session.sessionsForBot(bot.id).firstOrNull { it.id == capturedSession },
                    hasMessages = capturedState.messages.isNotEmpty(),
                    historyLoaded = capturedState.historyLoaded,
                )
            },
            loadHistory = { loadHistory() },
            writeSnapshot = { source, modelId -> writeSnapshot(source, modelId) },
            isStillCurrent = ::isCurrentConversation,
            isUnauthorized = {
                (it as? ChatException)?.let { e -> e.statusCode == 401 || e.code == "unauthorized" } == true
            },
        )
        return when (result) {
            local.abu.ui.model.SessionEnsureResult.Ready,
            local.abu.ui.model.SessionEnsureResult.NotNeeded -> null
            is local.abu.ui.model.SessionEnsureResult.Blocked -> result.message
            local.abu.ui.model.SessionEnsureResult.ChangedTarget -> "会话已切换，消息未发送。"
        }
    }

    fun send(retryOriginal: Boolean = false) {
        if (token.isBlank()) return
        if (!retryOriginal && classifyMemoryCommand(state.draft) == MemoryCommandKind.BARE_REMEMBER_PROMPT) {
            keyboard?.hide()
            rememberPrompt = state.draft
            memoryPage = MemoryPage.Choose
            return
        }
        val lookup = state.autoLookup && !retryOriginal && !state.isReminderSend &&
            state.quotedMessage == null && classifyMemoryCommand(state.draft) == MemoryCommandKind.NONE
        scope.launch {
            var replyStarted = false
            try {
                if (!isCurrentConversation()) return@launch
                val snapshotError = ensureSessionModelSnapshot()
                if (!isCurrentConversation()) return@launch
                if (snapshotError != null) {
                    state.error = snapshotError
                    return@launch
                }
                state.submit(
                    retryOriginal = retryOriginal,
                    post = { pending ->
                        client.send(
                            token = token,
                            id = pending.id,
                            content = pending.text,
                            botId = state.botId,
                            sessionId = state.sessionId,
                            quoteId = pending.quoteId.ifEmpty { null },
                            reminder = pending.reminder,
                        )
                    },
                    startReply = { id ->
                        replyStarted = true
                        state.requestReply(client, token, id, retry = false, lookup = lookup)
                    },
                    loadReplyHistory = {
                        client.loadHistory(token, state.botId, sessionId = state.sessionId, limit = CHAT_PAGE_LIMIT)
                    },
                    isStillCurrent = ::isCurrentConversation,
                )
            } catch (e: CancellationException) {
                if (replyStarted && scope.isActive) scope.launch { refreshAfterError() }
                throw e
            } catch (e: Exception) {
                if (reportIfUnauthorized(e)) return@launch
                state.error = (e as? ChatException)?.let {
                    workflowChatErrorMessage(
                        it,
                        if (replyStarted) "消息已保存，回复未确认；请刷新历史" else "发送未确认，请查看历史后再操作。",
                    )
                } ?: if (replyStarted) {
                    "消息已保存，回复未确认；请刷新历史"
                } else {
                    "发送未确认，请查看历史后再操作。"
                }
                if (replyStarted) refreshAfterError()
            }
        }
    }

    fun toggleSummary() {
        val next = !state.summaryExpanded
        state.summaryExpanded = next
        if (next && !state.summaryLoaded && token.isNotBlank()) {
            scope.launch {
                state.loadSummary(force = false, onUnauthorized = onUnauthorized) {
                    client.summary(token, state.botId, state.sessionId)
                }
            }
        }
    }

    fun refreshSummary() {
        if (token.isBlank()) return
        scope.launch {
            state.loadSummary(force = true, onUnauthorized = onUnauthorized) {
                client.summary(token, state.botId, state.sessionId)
            }
        }
    }

    fun handleLookup(msg: ChatMessage, ticket: local.abu.data.LookupHandoff, cancel: Boolean) {
        if (state.busy || token.isBlank()) return
        state.busy = true
        state.error = null
        scope.launch {
            try {
                val updated = client.handoff(token, bot.id, state.sessionId, msg.id, ticket.id, cancel)
                if (state.messages.lastOrNull() != msg) return@launch
                state.update(updated)
                if (!cancel) onOpenBrowser(updated)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!reportIfUnauthorized(e)) {
                    state.error = (e as? ChatException)?.message ?: "未能确认接管状态，请刷新会话"
                    refreshAfterError()
                }
            } finally {
                state.busy = false
            }
        }
    }

    fun retryReply(msg: ChatMessage, regenerate: Boolean = false, resume: String? = null) {
        if (state.busy || token.isBlank()) return
        state.busy = true
        state.error = null
        scope.launch {
            try {
                state.requestReply(
                    client, token, msg.id, retry = !regenerate && msg.replyStatus.isNotEmpty(),
                    regenerate = regenerate, lookup = resume != null, resumeLookup = resume,
                )
            } catch (e: CancellationException) {
                if (scope.isActive) {
                    scope.launch { refreshAfterError() }
                }
                throw e
            } catch (e: Exception) {
                if (reportIfUnauthorized(e)) return@launch
                state.error = (e as? ChatException)?.message ?: "回复未确认，请刷新历史后再操作"
                refreshAfterError()
            } finally {
                state.busy = false
            }
        }
    }

    fun editAndResend(msg: ChatMessage, updatedText: String) {
        if (state.busy || token.isBlank()) return
        val content = updatedText.takeIf { chatMessageError(it) == null } ?: return
        if (classifyMemoryCommand(content) == MemoryCommandKind.BARE_REMEMBER_PROMPT) {
            keyboard?.hide()
            memoryPage = MemoryPage.Choose
            return
        }
        state.busy = true
        state.error = null
        scope.launch {
            var edited = false
            try {
                val updated = client.editMessage(token, msg.id, content, state.botId, sessionId = state.sessionId)
                currentCoroutineContext().ensureActive()
                state.update(updated)
                edited = true
                if (state.modelConfigured) requestReply(updated.id, retry = false)
            } catch (e: CancellationException) {
                if (edited && scope.isActive) {
                    scope.launch { refreshAfterError() }
                }
                throw e
            } catch (e: Exception) {
                if (reportIfUnauthorized(e)) return@launch
                state.error = (e as? ChatException)?.message
                    ?: if (edited) "消息已修改，回复未确认；请刷新历史" else "修改消息失败，请重试"
                if (edited) refreshAfterError()
            } finally {
                state.busy = false
            }
        }
    }

    fun deleteMessage(msg: ChatMessage) {
        if (state.busy || token.isBlank()) return
        state.busy = true
        state.error = null
        scope.launch {
            try {
                client.deleteMessage(token, msg.id, state.botId, sessionId = state.sessionId)
                currentCoroutineContext().ensureActive()
                state.removeMessage(msg.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (reportIfUnauthorized(e)) return@launch
                state.error = (e as? ChatException)?.message ?: "删除失败，请重试"
            } finally {
                state.busy = false
            }
        }
    }

    fun clearConversation() {
        if (state.busy || token.isBlank()) return
        state.busy = true
        state.error = null
        scope.launch {
            try {
                client.clearMessages(token, state.botId, sessionId = state.sessionId)
                currentCoroutineContext().ensureActive()
                state.clearAll()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (reportIfUnauthorized(e)) return@launch
                state.error = (e as? ChatException)?.message ?: "清空对话失败，请重试"
            } finally {
                state.busy = false
            }
        }
    }

    fun createNewSession(rawTitle: String? = null) {
        if (token.isBlank() || sessionBusy) return
        val title = (rawTitle ?: newSessionTitle).trim().takeIf { it.isNotEmpty() }
        if (title != null && title.codePointCount(0, title.length) > 60) {
            sessionError = "会话标题最多 60 个字符"
            return
        }
        sessionBusy = true
        sessionError = null
        scope.launch {
            try {
                val seed = sessionModelSeed()
                val created = client.createSession(
                    token, UUID.randomUUID().toString(), title, bot.id, seed.source, seed.modelId,
                )
                val latest = runCatching { client.listSessions(token, bot.id) }.getOrElse { sessions + created }
                currentCoroutineContext().ensureActive()
                session.setSessions(bot.id, latest)
                newSessionTitle = ""
                showSessionList = false
                session.selectSession(bot.id, created.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (reportIfUnauthorized(e)) return@launch
                sessionError = (e as? ChatException)?.message ?: "新建会话失败，请重试"
            } finally {
                sessionBusy = false
            }
        }
    }

    fun commitRenameSession(target: ChatSessionInfo, rawTitle: String) {
        val title = rawTitle.trim()
        if (token.isBlank() || sessionBusy || title.isEmpty() || title.codePointCount(0, title.length) > 60) return
        sessionBusy = true
        sessionError = null
        scope.launch {
            try {
                val updated = client.renameSession(token, target.id, title, bot.id)
                val latest = runCatching { client.listSessions(token, bot.id) }
                    .getOrElse { sessions.map { if (it.id == updated.id) updated else it } }
                currentCoroutineContext().ensureActive()
                session.setSessions(bot.id, latest)
                renamingSession = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (reportIfUnauthorized(e)) return@launch
                sessionError = (e as? ChatException)?.message ?: "重命名失败，请重试"
            } finally {
                sessionBusy = false
            }
        }
    }

    fun confirmDeleteSession(target: ChatSessionInfo) {
        if (token.isBlank() || sessionBusy || target.id == DEFAULT_SESSION_ID) return
        sessionBusy = true
        sessionError = null
        scope.launch {
            try {
                client.deleteSession(token, target.id, bot.id)
                currentCoroutineContext().ensureActive()
                session.removeSession(bot.id, target.id)
                deletingSession = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (reportIfUnauthorized(e)) return@launch
                sessionError = (e as? ChatException)?.message ?: "删除会话失败，请重试"
            } finally {
                sessionBusy = false
            }
        }
    }

    renamingSession?.let { target ->
        val cp = renameDraft.trim().codePointCount(0, renameDraft.trim().length)
        AlertDialog(
            onDismissRequest = { if (!sessionBusy) renamingSession = null },
            containerColor = colors.surface,
            shape = RoundedCornerShape(22.dp),
            title = { Text("重命名会话", fontWeight = FontWeight.SemiBold) },
            text = {
                AbuTextField(
                    value = renameDraft,
                    onValueChange = { if (it.length <= 120) renameDraft = it },
                    placeholder = "输入新会话名称",
                    singleLine = true,
                    isError = cp > 60,
                    supportingText = "$cp / 60",
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            dismissButton = { TextButton(enabled = !sessionBusy, onClick = { renamingSession = null }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    enabled = !sessionBusy && cp in 1..60,
                    onClick = { commitRenameSession(target, renameDraft) },
                ) { Text("保存") }
            },
        )
    }

    deletingSession?.let { target ->
        AlertDialog(
            onDismissRequest = { if (!sessionBusy) deletingSession = null },
            containerColor = colors.surface,
            shape = RoundedCornerShape(22.dp),
            title = { Text("删除会话「${target.title}」？", fontWeight = FontWeight.SemiBold) },
            text = { Text("将删除该会话中的全部消息、本地草稿及协作授权和记录，且无法恢复。", color = colors.onSurfaceVariant) },
            dismissButton = { TextButton(enabled = !sessionBusy, onClick = { deletingSession = null }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    enabled = !sessionBusy,
                    onClick = { confirmDeleteSession(target) },
                ) { Text("确认删除", color = colors.error) }
            },
        )
    }

    editingMessage?.let { target ->
        val editCodePoints = editDraft.codePointCount(0, editDraft.length)
        val canConfirmEdit = !state.busy && chatMessageError(editDraft) == null
        AlertDialog(
            onDismissRequest = { editingMessage = null },
            containerColor = colors.surface,
            shape = RoundedCornerShape(22.dp),
            title = { Text("编辑并重发", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AbuTextField(
                        value = editDraft,
                        onValueChange = { incoming ->
                            val cp = incoming.codePointCount(0, incoming.length)
                            editDraft = if (cp <= 4_500) incoming else incoming.substring(0, incoming.offsetByCodePoints(0, 4_500))
                        },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = false,
                        minLines = 2,
                        maxLines = 6,
                        isError = editCodePoints > 4000,
                        supportingText = if (editCodePoints > 4000) "最多 4000 字符（当前 $editCodePoints）"
                        else "$editCodePoints / 4000",
                    )
                    Text(
                        if (state.modelConfigured) "保存后会清空原回复并重新生成（可能再次计费）。"
                        else "保存后会更新这条消息内容。",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            },
            dismissButton = { TextButton(onClick = { editingMessage = null }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    enabled = canConfirmEdit,
                    onClick = {
                        val next = editDraft
                        editingMessage = null
                        editAndResend(target, next)
                    },
                ) { Text(if (state.modelConfigured) "保存并重发" else "保存") }
            },
        )
    }

    pendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            containerColor = colors.surface,
            shape = RoundedCornerShape(22.dp),
            title = { Text("删除这条消息？", fontWeight = FontWeight.SemiBold) },
            text = { Text("将从当前角色的对话记录中删除该消息及其回复，删除后无法恢复。", color = colors.onSurfaceVariant) },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDelete = null
                        deleteMessage(target)
                    },
                ) { Text("确认删除", color = colors.error) }
            },
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            containerColor = colors.surface,
            shape = RoundedCornerShape(22.dp),
            title = { Text("清空与「${bot.name}」的对话？", fontWeight = FontWeight.SemiBold) },
            text = { Text("仅清空当前角色的聊天记录，不影响其他角色、未发送草稿和后台任务。", color = colors.onSurfaceVariant) },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClear = false
                        clearConversation()
                    },
                ) { Text("确认清空", color = colors.error) }
            },
        )
    }

    val subtitle = remember(bot.instructions) {
        bot.instructions.trim().lineSequence().firstOrNull()?.takeIf { it.isNotBlank() } ?: "你的日常小搭子"
    }
    val isStreaming = state.replyActivity != null || remote != null
    val canMutateHistory = token.isNotBlank() && !state.busy && !isStreaming

    Column(Modifier.fillMaxSize().background(colors.background).imePadding()) {
        Row(
            Modifier
                .fillMaxWidth()
                .background(colors.surface)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { keyboard?.hide(); navState.backToList() }) {
                Icon(painterResource(R.drawable.ic_arrow_back), "返回对话列表")
            }
            BotAvatar(
                size = 40.dp, avatar = bot.avatar, animate = true,
                working = isStreaming,
                completed = state.justCompletedReply,
            )
            Column(
                Modifier
                    .weight(1f)
                    .padding(start = 8.dp)
                    .clickable(enabled = token.isNotBlank()) {
                        sessionError = null
                        showSessionList = true
                    },
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        bot.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "$activeSessionTitle ▾",
                        Modifier
                            .clip(RoundedCornerShape(99.dp))
                            .background(colors.surfaceVariant.copy(alpha = 0.72f))
                            .border(0.6.dp, colors.outlineVariant.copy(alpha = 0.7f), RoundedCornerShape(99.dp))
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Box(
                        Modifier
                            .size(5.dp)
                            .clip(CircleShape)
                            .background(colors.primary),
                    )
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            IconButton(onClick = { showActions = true }, enabled = token.isNotBlank()) {
                Icon(
                    painterResource(R.drawable.ic_more),
                    "会话详情与更多操作",
                    tint = colors.onSurfaceVariant,
                )
            }
        }
        HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant.copy(alpha = 0.55f))

        if (searchOpen) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(colors.surface)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AbuSearchPill(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = "搜索本对话内容…",
                    contentDescription = "搜索本对话消息",
                    modifier = Modifier.weight(1f),
                    trailing = if (searchQuery.isNotBlank()) ({
                        Text(
                            if (matchingIndices.isEmpty()) "0/0" else "${searchCursor + 1}/${matchingIndices.size}",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                        )
                    }) else null,
                )
                if (matchingIndices.isNotEmpty()) {
                    TextButton(
                        onClick = {
                            val hit = state.messages.getOrNull(matchingIndices[searchCursor]) ?: return@TextButton
                            state.setQuote(hit)
                        },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    ) { Text("引用命中") }
                }
                if (matchingIndices.size > 1) {
                    TextButton(
                        onClick = {
                            searchCursor = if (searchCursor <= 0) matchingIndices.lastIndex else searchCursor - 1
                            scope.launch { listState.scrollToItem(matchingIndices[searchCursor] + headerOffset) }
                        },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    ) { Text("上一条") }
                    TextButton(
                        onClick = {
                            searchCursor = if (searchCursor >= matchingIndices.lastIndex) 0 else searchCursor + 1
                            scope.launch { listState.scrollToItem(matchingIndices[searchCursor] + headerOffset) }
                        },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    ) { Text("下一条") }
                }
                TextButton(
                    onClick = {
                        searchOpen = false
                        searchQuery = ""
                    },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                ) { Text("关闭") }
            }
            HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant.copy(alpha = 0.7f))
        }

        LazyColumn(
            state = listState, modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            if (state.hasMore) {
                item(key = "__load_older__") {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        TextButton(
                            enabled = !state.loadingOlder && !state.busy && token.isNotBlank(),
                            onClick = ::loadOlder,
                        ) {
                            Text(if (state.loadingOlder) "正在加载更早消息…" else "加载更早消息")
                        }
                    }
                }
            }
            if (hasSummaryHeader) {
                item(key = "__session_summary__") {
                    SessionSummaryCard(
                        expanded = state.summaryExpanded,
                        loading = state.summaryLoading,
                        loaded = state.summaryLoaded,
                        summary = state.summaryText,
                        error = state.summaryError,
                        enabled = token.isNotBlank(),
                        onToggle = ::toggleSummary,
                        onRefresh = ::refreshSummary,
                    )
                }
            }
            itemsIndexed(state.messages, key = { _, msg -> msg.id }) { index, msg ->
                val prevCreatedAt = state.messages.getOrNull(index - 1)?.createdAt
                val showDayHeader = shouldShowTimeHeader(prevCreatedAt, msg.createdAt)
                val dayHeader = if (showDayHeader) formatChatDayHeader(msg.createdAt) else ""
                val clock = formatShortClock(msg.createdAt)
                val userCopyKey = "user:${msg.id}"
                val isSearchHit = matchingIndices.getOrNull(searchCursor) == index
                val itemModifier = if (isSearchHit) {
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(colors.secondaryContainer.copy(alpha = 0.52f))
                        .padding(horizontal = 10.dp, vertical = 8.dp)
                } else {
                    Modifier.fillMaxWidth()
                }
                Column(itemModifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (dayHeader.isNotEmpty()) {
                        Text(
                            dayHeader,
                            Modifier.align(Alignment.CenterHorizontally).padding(vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant.copy(alpha = 0.72f),
                        )
                    }
                    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                        val bubbleMaxWidth = maxWidth * 0.82f
                        Column(
                            Modifier.widthIn(max = bubbleMaxWidth),
                            horizontalAlignment = Alignment.End,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (msg.quoteId.isNotEmpty()) {
                                val quotedIdx = state.messages.indexOfFirst { it.id == msg.quoteId }
                                val quotedTarget = state.messages.getOrNull(quotedIdx)
                                val quoteLabel = when {
                                    quotedTarget != null -> {
                                        val snippet = truncateCodePoints(
                                            quotedTarget.content.replace(Regex("\\s+"), " ").trim(),
                                            40,
                                        )
                                        "引用：$snippet"
                                    }
                                    state.hasMore -> "引用了更早消息（加载更早历史后可定位）"
                                    else -> "引用的原消息已删除或不可用"
                                }
                                Text(
                                    quoteLabel,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(colors.surfaceVariant.copy(alpha = 0.72f))
                                        .then(
                                            if (quotedIdx >= 0) Modifier.clickable {
                                                scope.launch { listState.scrollToItem(quotedIdx + headerOffset) }
                                            } else Modifier,
                                        )
                                        .padding(horizontal = 10.dp, vertical = 5.dp),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (msg.materialName.isNotEmpty()) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        "材料：${msg.materialName}",
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(colors.secondaryContainer)
                                            .border(0.5.dp, colors.outlineVariant, RoundedCornerShape(10.dp))
                                            .padding(horizontal = 9.dp, vertical = 4.dp),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Medium,
                                        color = colors.onSecondaryContainer,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        "交给其他角色",
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(colors.surface)
                                            .border(0.6.dp, colors.primary.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                                            .clickable(enabled = token.isNotBlank()) {
                                                keyboard?.hide()
                                                handoffSourceMessage = msg
                                                showCollaboration = true
                                            }
                                            .padding(horizontal = 8.dp, vertical = 4.dp),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.primary,
                                    )
                                }
                            }
                            if (msg.taskDeliveryId.isNotEmpty()) {
                                Text(
                                    "定时任务结果",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.primary,
                                    modifier = Modifier.padding(bottom = 2.dp),
                                )
                            }
                            SelectionContainer {
                                Text(
                                    msg.content,
                                    Modifier
                                        .background(colors.primaryContainer, RoundedCornerShape(18.dp, 18.dp, 5.dp, 18.dp))
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                    color = colors.onPrimaryContainer,
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                            }
                        }
                    }
                    Row(
                        Modifier.align(Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        val meta = if (clock.isNotEmpty()) "$clock · 已发送" else "已发送"
                        Text(
                            meta,
                            color = colors.onSurfaceVariant.copy(alpha = 0.72f),
                            style = MaterialTheme.typography.labelSmall,
                        )
                        if (copiedKey == userCopyKey) {
                            Text(
                                "· 已复制",
                                color = colors.primary,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                        Box {
                            IconButton(
                                onClick = { messageMenuId = msg.id },
                                modifier = Modifier.size(26.dp),
                            ) {
                                Icon(
                                    painterResource(R.drawable.ic_more),
                                    contentDescription = "消息操作",
                                    modifier = Modifier.size(14.dp),
                                    tint = colors.onSurfaceVariant.copy(alpha = 0.62f),
                                )
                            }
                            DropdownMenu(
                                expanded = messageMenuId == msg.id,
                                onDismissRequest = { messageMenuId = null },
                            ) {
                                DropdownMenuItem(
                                    text = { Text("引用此消息") },
                                    onClick = {
                                        messageMenuId = null
                                        state.setQuote(msg)
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("交给其他角色处理") },
                                    enabled = token.isNotBlank(),
                                    onClick = {
                                        messageMenuId = null
                                        keyboard?.hide()
                                        handoffSourceMessage = msg
                                        showCollaboration = true
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("复制消息") },
                                    onClick = {
                                        messageMenuId = null
                                        copyText(msg.content, userCopyKey)
                                    },
                                )
                                DropdownMenuItem(text = { Text("保存消息为长期记忆") }, onClick = {
                                    messageMenuId = null
                                    memoryPage = MemoryPage.Compose(RememberCandidate("user:${msg.id}", "来自你的消息", msg.content, false))
                                })
                                if (msg.reply.isNotBlank()) DropdownMenuItem(text = { Text("保存回复为长期记忆") }, onClick = {
                                    messageMenuId = null
                                    memoryPage = MemoryPage.Compose(RememberCandidate("reply:${msg.id}", "来自 ${bot.name} 的回复", msg.reply, true))
                                })
                                if (canMutateHistory && index == state.messages.lastIndex) {
                                    DropdownMenuItem(
                                        text = { Text("编辑并重发") },
                                        onClick = {
                                            messageMenuId = null
                                            editDraft = msg.content
                                            editingMessage = msg
                                        },
                                    )
                                }
                                if (canMutateHistory) {
                                    DropdownMenuItem(
                                        text = { Text("删除消息", color = colors.error) },
                                        onClick = {
                                            messageMenuId = null
                                            pendingDelete = msg
                                        },
                                    )
                                }
                            }
                        }
                    }

                    if (msg.reminderPlanId.isNotEmpty()) {
                        ChatReminderInlineCard(
                            msg = msg,
                            token = token,
                            botId = bot.id,
                            sessionId = state.sessionId,
                            coordinator = reminders,
                            scope = scope,
                            notificationsEnabled = notificationsEnabled,
                            notificationsSystemAllowed = notificationsSystemAllowed,
                            onOpenTasks = { onOpenTasksForBot(bot.id) },
                            onPlanChanged = onPlanChanged,
                        )
                    }

                    val steps = if (state.replyActivity == msg.id) state.streamingLookup else msg.lookup
                    if (steps.isNotEmpty()) LookupTrail(steps)
                    val ticket = steps.lastOrNull()?.handoff
                    if (ticket != null && index == state.messages.lastIndex && msg.replyStatus == "completed" &&
                        state.replyActivity == null
                    ) {
                        Text("需人工处理 · ${ticket.url}", style = MaterialTheme.typography.bodySmall)
                        Text(
                            "请核对网址后在专属浏览器手动操作。返回后只能匿名复查公开内容，不会使用你的登录状态。",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Row {
                            TextButton(enabled = !state.busy, onClick = { handleLookup(msg, ticket, false) }) {
                                Text("人工接管")
                            }
                            TextButton(enabled = !state.busy, onClick = { handleLookup(msg, ticket, true) }) {
                                Text("取消接管")
                            }
                        }
                        if (ticket.opened) {
                            OutlinedButton(
                                enabled = !state.busy,
                                onClick = { retryReply(msg, regenerate = true, resume = ticket.id) },
                            ) { Text("已处理，确认匿名重试") }
                        }
                    }

                    when {
                        state.replyActivity == msg.id -> {
                            ReplyHeading(bot, badge = if (state.stopping) "正在停止…" else "生成中…")
                            if (state.streamingText.isNotEmpty()) {
                                MarkdownContent(
                                    text = state.streamingText,
                                    onCopyCode = { copyText(it) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            } else {
                                Text(
                                    "${bot.name}正在思考…",
                                    color = colors.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }

                        msg.replyStatus == "running" -> {
                            ReplyHeading(bot, badge = if (state.stopping) "正在停止…" else "正在同步…")
                            Text(
                                msg.reply.ifBlank { "${bot.name}正在生成回复…" },
                                color = colors.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }

                        msg.replyStatus == "completed" -> {
                            ReplyHeading(bot)
                            MarkdownContent(
                                text = msg.reply,
                                onCopyCode = { copyText(it) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            if (expandedReplyId == msg.id) {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = colors.surfaceVariant.copy(alpha = 0.55f),
                                ) {
                                    SelectionContainer {
                                        Text(
                                            msg.reply,
                                            Modifier.padding(10.dp),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onSurface,
                                        )
                                    }
                                }
                                TextButton(
                                    onClick = { expandedReplyId = null },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                    modifier = Modifier.height(28.dp),
                                ) { Text("收起原文", style = MaterialTheme.typography.labelSmall) }
                            }
                            val replyCopyKey = "reply:${msg.id}"
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                IconButton(
                                    onClick = { copyText(msg.reply, replyCopyKey) },
                                    modifier = Modifier.size(30.dp),
                                ) {
                                    Icon(
                                        painterResource(R.drawable.ic_copy),
                                        contentDescription = if (copiedKey == replyCopyKey) "已复制回复" else "复制回复",
                                        modifier = Modifier.size(15.dp),
                                        tint = if (copiedKey == replyCopyKey) colors.primary else colors.onSurfaceVariant.copy(alpha = 0.68f),
                                    )
                                }
                                if (copiedKey == replyCopyKey) {
                                    Text(
                                        "已复制",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.primary,
                                    )
                                }
                                if (state.modelConfigured && index == state.messages.lastIndex) {
                                    IconButton(
                                        enabled = !state.busy,
                                        onClick = { retryReply(msg, regenerate = true) },
                                        modifier = Modifier.size(30.dp),
                                    ) {
                                        Icon(
                                            painterResource(R.drawable.ic_refresh),
                                            contentDescription = "重新生成回复",
                                            modifier = Modifier.size(15.dp),
                                            tint = colors.onSurfaceVariant.copy(alpha = 0.68f),
                                        )
                                    }
                                }
                                TextButton(
                                    onClick = { state.setQuote(msg) },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                    modifier = Modifier.height(30.dp),
                                ) {
                                    Text("引用", style = MaterialTheme.typography.labelSmall)
                                }
                                Box {
                                    IconButton(
                                        enabled = token.isNotBlank() && !state.busy,
                                        onClick = { replyMenuId = msg.id },
                                        modifier = Modifier.size(30.dp),
                                    ) {
                                        Icon(
                                            painterResource(R.drawable.ic_more),
                                            "更多回复操作",
                                            modifier = Modifier.size(15.dp),
                                            tint = colors.onSurfaceVariant.copy(alpha = 0.68f),
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = replyMenuId == msg.id,
                                        onDismissRequest = { replyMenuId = null },
                                    ) {
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    if (expandedReplyId == msg.id) "收起原文" else "展开原文复制",
                                                )
                                            },
                                            onClick = {
                                                replyMenuId = null
                                                expandedReplyId = if (expandedReplyId == msg.id) null else msg.id
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text("沉淀为小程序") },
                                            onClick = {
                                                replyMenuId = null
                                                keyboard?.hide()
                                                distillConfirmMessageId = msg.id
                                            },
                                        )
                                    }
                                }
                            }
                        }

                        msg.replyStatus == "interrupted" && msg.reply.isNotBlank() -> {
                            ReplyHeading(bot, badge = "已停止")
                            MarkdownContent(
                                text = msg.reply,
                                onCopyCode = { copyText(it) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            val replyCopyKey = "reply:${msg.id}"
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                IconButton(
                                    onClick = { copyText(msg.reply, replyCopyKey) },
                                    modifier = Modifier.size(30.dp),
                                ) {
                                    Icon(
                                        painterResource(R.drawable.ic_copy),
                                        contentDescription = if (copiedKey == replyCopyKey) "已复制回复" else "复制回复",
                                        modifier = Modifier.size(15.dp),
                                        tint = if (copiedKey == replyCopyKey) colors.primary else colors.onSurfaceVariant.copy(alpha = 0.68f),
                                    )
                                }
                                if (copiedKey == replyCopyKey) {
                                    Text(
                                        "已复制",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.primary,
                                    )
                                }
                                if (state.modelConfigured && index == state.messages.lastIndex) {
                                    IconButton(
                                        enabled = !state.busy,
                                        onClick = { retryReply(msg) },
                                        modifier = Modifier.size(30.dp),
                                    ) {
                                        Icon(
                                            painterResource(R.drawable.ic_refresh),
                                            contentDescription = "重试回复",
                                            modifier = Modifier.size(15.dp),
                                            tint = colors.onSurfaceVariant.copy(alpha = 0.68f),
                                        )
                                    }
                                }
                            }
                            if (state.modelConfigured && index == state.messages.lastIndex) {
                                Text(
                                    "已停止生成；重试将重新生成并可能再次计费。",
                                    color = colors.onSurfaceVariant.copy(alpha = 0.78f),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }

                        state.modelConfigured && msg.reminderPlanId.isEmpty() && index == state.messages.lastIndex -> {
                            if (msg.replyStatus.isNotEmpty()) {
                                Text(
                                    "上次回复失败或中断；重试可能再次计费。",
                                    color = colors.error,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                            TextButton(
                                enabled = !state.busy,
                                onClick = { retryReply(msg) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) { Text(if (msg.replyStatus.isEmpty()) "生成回复" else "重试回复") }
                        }
                    }
                }
            }

            if (collaboration.runs.isNotEmpty() || collaboration.pendingStart != null) item {
                val latest = collaboration.runs.lastOrNull()
                OutlinedCard(onClick = { showCollaboration = true }, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text("查看本会话协作", style = MaterialTheme.typography.titleSmall)
                        Text(if (collaboration.pendingStart != null) "有待核对的派发回执"
                            else "${collaborationStatusLabel(latest!!.status)} · ${latest.task}", maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (state.messages.isEmpty()) {
                item {
                    Text(
                        when {
                            token.isBlank() -> "请先登录家庭账号，再开始对话。"
                            state.busy -> "正在读取对话…"
                            state.historyLoaded -> "还没有对话，和${bot.name}说点什么吧。"
                            else -> "连接后台后才能读取对话。"
                        },
                        color = colors.onSurfaceVariant,
                    )
                }
            }
            if (state.modelKnownUnavailable) {
                item { Text("后台未配置模型。可以保存文字，暂不生成回复。", color = colors.onSurfaceVariant) }
            }
            if (state.historyError == null) state.error?.let { message ->
                item { Text(message, color = colors.error, style = MaterialTheme.typography.bodyMedium) }
            }
        }
        state.historyError?.let { message ->
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(message, Modifier.weight(1f), color = colors.error, style = MaterialTheme.typography.bodySmall)
                TextButton(
                    onClick = { historyRetry++ },
                    enabled = !state.busy && !state.loadingOlder && state.replyActivity == null,
                ) { Text("重试读取") }
            }
        }

        if (state.pendingStorageUnavailable) {
            Text("无法读写本机发送记录，已暂停发送。", Modifier.padding(horizontal = 16.dp), color = colors.error)
            TextButton(onClick = state::restorePending, enabled = !state.busy) { Text("重新读取本机记录") }
        } else state.pending?.let { pending ->
            var forgetting by remember(pending.id) { mutableStateOf(false) }
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                Text("待确认消息：${pending.text}", maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    if (state.hasMore) "可加载更早消息核对；重试只保存原消息。"
                    else "先查历史；重试只保存原消息，不生成回复。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row {
                    TextButton(onClick = { refresh++ }, enabled = !state.busy && !state.loadingOlder) { Text("查历史") }
                    TextButton(onClick = { send(true) }, enabled = !state.busy && !state.loadingOlder) { Text("重试原消息") }
                    TextButton(onClick = { forgetting = true }, enabled = !state.busy) { Text("放弃记录") }
                }
            }
            if (forgetting) AlertDialog(
                onDismissRequest = { forgetting = false },
                title = { Text("放弃本机待确认记录？") },
                text = { Text("服务器可能已保存此消息。放弃不会删除历史，之后再发送将作为新消息。") },
                dismissButton = { TextButton(onClick = { forgetting = false }) { Text("保留记录") } },
                confirmButton = { TextButton(onClick = { forgetting = false; state.forgetPending() }) { Text("确认放弃") } },
            )
        }

        state.receiptNotice?.let { Text(it, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall) }

        state.quotedMessage?.let { quoted ->
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 3.dp),
                shape = RoundedCornerShape(14.dp),
                color = colors.secondaryContainer.copy(alpha = 0.72f),
                border = BorderStroke(0.6.dp, colors.outlineVariant),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        Modifier
                            .width(3.dp)
                            .height(22.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(colors.primary),
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (quoted.materialName.isNotEmpty()) "引用 · 材料：${quoted.materialName}" else "引用前文",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            quoted.preview,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSecondaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(
                        onClick = state::clearQuote,
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_close),
                            contentDescription = "取消引用",
                            modifier = Modifier.size(16.dp),
                            tint = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        if (state.isReminderSend) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 3.dp),
                shape = RoundedCornerShape(14.dp),
                color = colors.secondaryContainer.copy(alpha = 0.78f),
                border = BorderStroke(0.6.dp, colors.primary.copy(alpha = 0.35f)),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 12.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_reminder),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = colors.primary,
                    )
                    Text(
                        if (familyAccountEnabled) "将按定时提醒发送（不调用模型，发送后先核对再创建）"
                        else "定时提醒仅支持家庭账号；当前开发令牌模式可改发普通消息",
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSecondaryContainer,
                    )
                    TextButton(
                        onClick = { state.setReminderMode(false) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    ) { Text("改发普通消息", style = MaterialTheme.typography.labelSmall) }
                }
            }
        }

        val allowLookup = !state.isReminderSend && state.quotedMessage == null &&
            classifyMemoryCommand(state.draft) == MemoryCommandKind.NONE
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FilterChip(
                selected = state.autoLookup && allowLookup,
                onClick = { state.autoLookup = !state.autoLookup },
                enabled = allowLookup && !isStreaming && !state.busy,
                label = { Text("自动查询 · " + if (state.autoLookup && allowLookup) "开" else "关") },
            )
            if (familyAccountEnabled) {
                TextButton(onClick = { keyboard?.hide(); onOpenTasksForBot(bot.id) }) { Text("计划与网页监控") }
            }
        }
        if (state.autoLookup && allowLookup) {
            Text(
                "普通消息可查本角色历史，或搜索并匿名读网页、浏览支持的列表和详情。可能多次调用模型，不自动交易。",
                Modifier.padding(horizontal = 18.dp), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
            )
        }

        val draftCodePoints = state.draft.codePointCount(0, state.draft.length)
        val draftError = remember(state.draft) { newChatTextError(state.draft) }
        if ((draftError != null && state.draft.isNotEmpty()) || draftCodePoints > 3600) {
            Text(
                draftError ?: "$draftCodePoints / 4000",
                Modifier.padding(horizontal = 20.dp, vertical = 2.dp),
                color = if (draftError != null) colors.error else colors.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium,
            )
        }

        val canSend = token.isNotBlank() && state.pending == null && !state.pendingStorageUnavailable &&
            !state.loadingOlder && !state.busy && !isStreaming && draftError == null
        val composerShape = RoundedCornerShape(26.dp)
        Row(
            Modifier
                .padding(horizontal = 14.dp, vertical = 8.dp)
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(composerShape)
                .background(colors.surface)
                .border(0.75.dp, colors.outlineVariant.copy(alpha = 0.9f), composerShape)
                .padding(start = 4.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            Box {
                IconButton(
                    onClick = { keyboard?.hide(); composerMenuOpen = true },
                    enabled = token.isNotBlank() && !state.busy,
                    modifier = Modifier.size(44.dp),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_add_bot),
                        contentDescription = "附件与更多操作",
                        modifier = Modifier.size(20.dp),
                        tint = if (token.isNotBlank() && !state.busy) colors.onSurfaceVariant else colors.onSurfaceVariant.copy(alpha = 0.4f),
                    )
                }
                DropdownMenu(
                    expanded = composerMenuOpen,
                    onDismissRequest = { composerMenuOpen = false },
                ) {
                    DropdownMenuItem(
                        text = { Text("发送图片 / 截图") },
                        onClick = {
                            composerMenuOpen = false
                            pendingPickerMimeHint = "image/*"
                            materialPicker.launch(arrayOf("image/jpeg", "image/png", "image/webp"))
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("发送文本文件（≤ 3600 字）") },
                        onClick = {
                            composerMenuOpen = false
                            pendingPickerMimeHint = "text/plain"
                            materialPicker.launch(arrayOf("text/plain"))
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("发送 PDF（选单页转图）") },
                        onClick = {
                            composerMenuOpen = false
                            pendingPickerMimeHint = "application/pdf"
                            materialPicker.launch(arrayOf("application/pdf"))
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(if (state.isReminderSend) "切回普通消息" else "按定时提醒发送") },
                        onClick = {
                            composerMenuOpen = false
                            state.setReminderMode(!state.isReminderSend)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("此角色的小程序") },
                        onClick = {
                            composerMenuOpen = false
                            onApps()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("浏览器（受控画面/读取网页）") },
                        onClick = {
                            composerMenuOpen = false
                            onOpenBrowser(null)
                        },
                    )
                }
            }
            BasicTextField(
                value = state.draft,
                onValueChange = { incoming ->
                    val cp = incoming.codePointCount(0, incoming.length)
                    state.draft = if (cp <= 4_500) incoming else incoming.substring(0, incoming.offsetByCodePoints(0, 4_500))
                },
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = 11.dp, horizontal = 2.dp)
                    .semantics { contentDescription = "消息正文" },
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                singleLine = false,
                minLines = 1,
                maxLines = 5,
                enabled = !state.busy && token.isNotBlank(),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
                decorationBox = { field ->
                    Box {
                        if (state.draft.isEmpty()) {
                            Text(
                                "和${bot.name}说点什么…",
                                color = colors.onSurfaceVariant.copy(alpha = 0.78f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        field()
                    }
                },
            )
            if (isStreaming) {
                IconButton(
                    onClick = ::stopReply,
                    enabled = !state.stopping,
                    modifier = Modifier.size(44.dp),
                ) {
                    Box(
                        Modifier
                            .size(34.dp)
                            .background(
                                if (state.stopping) colors.outlineVariant else colors.errorContainer,
                                CircleShape,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_stop),
                            contentDescription = "停止生成",
                            modifier = Modifier.size(16.dp),
                            tint = if (state.stopping) colors.onSurfaceVariant else colors.onErrorContainer,
                        )
                    }
                }
            } else {
                IconButton(onClick = { send() }, enabled = canSend, modifier = Modifier.size(44.dp)) {
                    Box(
                        Modifier
                            .size(34.dp)
                            .background(
                                if (canSend) colors.primary else colors.outlineVariant.copy(alpha = 0.75f),
                                CircleShape,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_arrow_up),
                            contentDescription = "发送",
                            modifier = Modifier.size(19.dp),
                            tint = if (canSend) colors.onPrimary else colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
    BackHandler(enabled = showSessionList || showActions) {
        if (showSessionList) showSessionList = false else showActions = false
    }
    AnimatedVisibility(
        visible = showSessionList,
        enter = slideInHorizontally { -it } + fadeIn(),
        exit = slideOutHorizontally { -it } + fadeOut(),
    ) {
        Surface(Modifier.fillMaxSize(), color = colors.background) {
            ChatSessionListPage(
                botName = bot.name,
                sessions = sessions,
                currentId = state.sessionId,
                models = botsState.models,
                busy = sessionBusy,
                error = sessionError,
                onBack = { showSessionList = false },
                onSelect = { item ->
                    showSessionList = false
                    session.selectSession(bot.id, item.id)
                },
                onCreate = { title -> createNewSession(title) },
                onRename = { item ->
                    renameDraft = item.title
                    renamingSession = item
                },
                onDelete = { item -> deletingSession = item },
            )
        }
    }
    AnimatedVisibility(
        visible = showActions,
        enter = slideInHorizontally { it } + fadeIn(),
        exit = slideOutHorizontally { it } + fadeOut(),
    ) {
        Surface(Modifier.fillMaxSize(), color = colors.background) {
            ChatDetailActionsPage(
                botName = bot.name,
                sessionTitle = activeSessionTitle,
                onBack = { showActions = false },
                actions = listOf(
                    ChatDetailAction(
                        label = "切换 / 管理会话",
                        secondary = "查看本角色的所有会话，新建、改名或删除",
                        enabled = token.isNotBlank(),
                        onClick = {
                            showActions = false
                            sessionError = null
                            showSessionList = true
                        },
                    ),
                    ChatDetailAction(
                        label = "角色长期记忆",
                        secondary = "查看与管理这个角色跨会话的记忆",
                        onClick = {
                            showActions = false
                            keyboard?.hide()
                            memoryPage = MemoryPage.Library
                        },
                    ),
                    ChatDetailAction(
                        label = "会话协作与材料交接",
                        secondary = "只在本会话内授权其他角色协作",
                        onClick = {
                            showActions = false
                            keyboard?.hide()
                            showCollaboration = true
                        },
                    ),
                    ChatDetailAction(
                        label = if (state.summaryExpanded) "收起会话摘要" else "查看会话摘要",
                        enabled = token.isNotBlank() && state.messages.isNotEmpty(),
                        onClick = {
                            showActions = false
                            keyboard?.hide()
                            toggleSummary()
                            if (state.summaryExpanded) {
                                scope.launch { listState.scrollToItem(if (state.hasMore) 1 else 0) }
                            }
                        },
                    ),
                    ChatDetailAction(
                        label = if (searchOpen) "关闭搜索" else "搜索消息",
                        secondary = "只在当前会话内查找",
                        enabled = state.messages.isNotEmpty() || searchOpen,
                        onClick = {
                            showActions = false
                            if (searchOpen) {
                                searchOpen = false
                                searchQuery = ""
                            } else {
                                searchOpen = true
                            }
                        },
                    ),
                    ChatDetailAction(
                        label = "刷新对话",
                        enabled = token.isNotBlank() && !state.busy,
                        onClick = {
                            showActions = false
                            refresh++
                        },
                    ),
                    ChatDetailAction(
                        label = "编辑角色",
                        enabled = token.isNotBlank() && !state.busy,
                        onClick = {
                            showActions = false
                            keyboard?.hide()
                            onEditBot()
                        },
                    ),
                    ChatDetailAction(
                        label = "沉淀讨论为小程序",
                        secondary = "把当前会话整理为可复用小程序",
                        enabled = token.isNotBlank() && !state.busy,
                        onClick = {
                            showActions = false
                            keyboard?.hide()
                            onDistillMiniApp(null)
                        },
                    ),
                    ChatDetailAction(
                        label = "此角色的小程序",
                        enabled = token.isNotBlank(),
                        onClick = {
                            showActions = false
                            keyboard?.hide()
                            onApps()
                        },
                    ),
                    ChatDetailAction(
                        label = "清空对话",
                        secondary = "只清空当前会话，不删除角色或其他会话",
                        enabled = canMutateHistory && state.messages.isNotEmpty(),
                        destructive = true,
                        onClick = {
                            showActions = false
                            confirmClear = true
                        },
                    ),
                ),
            )
        }
    }
    distillConfirmMessageId?.let { target ->
        AlertDialog(
            onDismissRequest = { distillConfirmMessageId = null },
            containerColor = colors.surface,
            shape = RoundedCornerShape(22.dp),
            title = { Text("沉淀为小程序？", fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    "将把本会话的讨论整理为可复用的小程序资源，会调用一次模型生成；不会上传令牌或改动已有对话。",
                    color = colors.onSurfaceVariant,
                )
            },
            dismissButton = {
                TextButton(onClick = { distillConfirmMessageId = null }) { Text("取消") }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        distillConfirmMessageId = null
                        onDistillMiniApp(target)
                    },
                ) { Text("确认沉淀") }
            },
        )
    }
}

@Composable
private fun SessionSummaryCard(
    expanded: Boolean,
    loading: Boolean,
    loaded: Boolean,
    summary: String?,
    error: String?,
    enabled: Boolean,
    onToggle: () -> Unit,
    onRefresh: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = colors.surface,
        border = BorderStroke(0.6.dp, colors.outlineVariant),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(enabled = enabled, onClick = onToggle),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        "会话摘要",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                    )
                    Text(
                        "仅本会话 · 非长期记忆",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                Text(
                    if (expanded) "收起 ▴" else "展开 ▾",
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.primary,
                )
            }
            if (expanded) {
                HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)
                when {
                    loading -> Text("正在读取本会话摘要…", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    error != null -> {
                        Text(error, style = MaterialTheme.typography.bodySmall, color = colors.error)
                        TextButton(
                            onClick = onRefresh,
                            enabled = enabled,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        ) { Text("重试") }
                    }
                    loaded && summary.isNullOrBlank() -> Text(
                        "当前会话内容较少，暂未生成摘要。",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                    !summary.isNullOrBlank() -> {
                        SelectionContainer {
                            Text(
                                summary,
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurface,
                            )
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "删除或修改消息后会刷新，不保留旧内容。",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = onRefresh,
                                enabled = enabled && !loading,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) { Text("刷新") }
                        }
                    }
                }
            }
        }
    }


}

@Composable
private fun ReplyHeading(bot: Bot, badge: String? = null) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        BotAvatar(size = 26.dp, avatar = bot.avatar)
        Text(
            bot.name,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!badge.isNullOrBlank()) {
            Text(
                badge,
                Modifier
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(99.dp))
                    .padding(horizontal = 7.dp, vertical = 1.dp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LookupTrail(steps: List<local.abu.data.LookupStep>) {
    var pendingLink by remember { mutableStateOf<String?>(null) }
    pendingLink?.let { url -> ExternalLinkDialog(url) { pendingLink = null } }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        steps.forEachIndexed { index, step ->
            val name = when (step.tool) {
                "history" -> "检索角色历史"
                "read" -> "阅读网页"
                "browse" -> "开始主动浏览"
                "open" -> "打开页面"
                "back" -> "返回上页"
                else -> "搜索公开网页"
            }
            val result = when (step.status) {
                "ok" -> "已获取"
                "empty" -> "无资料"
                "verification" -> "需要验证"
                "manual" -> "仅可人工处理"
                else -> "查询失败"
            }
            val route = when (step.route) {
                "http" -> " · HTTP 直读"
                "render" -> " · HTTP → Chromium 渲染"
                "google" -> " · Google"
                "chromium" -> " · Chromium"
                else -> ""
            }
            Text("${index + 1}. $name$route · $result", style = MaterialTheme.typography.labelMedium)
            step.sources.forEach { link ->
                Text(
                    link, Modifier.clickable { pendingLink = link }.padding(vertical = 6.dp),
                    color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}
