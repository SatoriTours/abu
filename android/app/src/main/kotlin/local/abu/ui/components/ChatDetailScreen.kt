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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import androidx.lifecycle.Lifecycle.State
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.compose.ui.platform.LocalWindowInfo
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
import local.abu.data.DocumentScope
import local.abu.data.DocumentSelection
import local.abu.data.ReplyFallbackPreview
import local.abu.data.TaskScheduleClient
import local.abu.data.reminderDraft
import local.abu.data.summary
import local.abu.ui.ChatSession
import local.abu.ui.ChatState
import local.abu.ui.model.BotsState
import local.abu.ui.model.FrozenRouteTarget
import local.abu.ui.model.effectiveSessionModelId
import local.abu.ui.model.freezeRouteTarget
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
import local.abu.ui.theme.LocalAbuDark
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
    isDocumentOwnerCurrent: () -> Boolean = { true },
    onLocateHistory: (ChatMessage) -> Unit = {},
    focusedHistory: ChatMessage? = null,
    onCloseFocusedHistory: () -> Unit = {},
    loadForwardGroups: (suspend () -> List<local.abu.data.GroupItem>)? = null,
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
    var bookmarksOpen by remember { mutableStateOf(false) }
    var forwardMessage by remember { mutableStateOf<String?>(null) }
    var branchPoint by remember { mutableStateOf<Pair<ChatMessage, String>?>(null) }
    var versionMessage by remember { mutableStateOf<ChatMessage?>(null) }
    var modelPicker by remember { mutableStateOf(false) }
    var modelChoice by remember { mutableStateOf<local.abu.data.RoleModel?>(null) }
    var titlePermission by remember { mutableStateOf(false) }
    var modelTool by remember { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<ChatMessage?>(null) }
    var editingMessage by remember { mutableStateOf<ChatMessage?>(null) }
    var editDraft by remember { mutableStateOf("") }
    var searchOpen by remember { mutableStateOf(false) }
    var historySearchOpen by remember { mutableStateOf(false) }
    var exportRequested by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var searchCursor by remember { mutableIntStateOf(0) }
    var copiedKey by remember { mutableStateOf<String?>(null) }
    var showSessionList by remember { mutableStateOf(false) }
    var showActions by remember { mutableStateOf(false) }
    var showEarlySummary by remember(state, client, token) { mutableStateOf(false) }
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

    var showDocuments by remember { mutableStateOf(false) }
    var documentOrigin by remember { mutableStateOf<DocumentLocation?>(null) }
    var documentSourcesFor by remember { mutableStateOf<String?>(null) }
    var missingDocumentTurn by remember { mutableStateOf<String?>(null) }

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
    val sessionRow = sessions.firstOrNull { it.id == state.sessionId }
    val archivedSession = sessionRow?.archived == true
    val routingRevision = sessionRow?.routingRevision.orEmpty()
    val temporaryChat = sessionRow?.temporary == true
    var promptLibrary by remember(state, token) { mutableStateOf(false) }
    var confirmTemporary by remember(state, token) { mutableStateOf(false) }
    fun appendChatDraft(text: String) {
        val updated = listOf(state.draft, text).filter { it.isNotEmpty() }.joinToString("\n")
        if (updated.codePointCount(0, updated.length) <= 4000) state.draft = updated
        else state.error = "加入后草稿超过 4000 字，请先缩短草稿。"
    }
    var voiceNotice by remember(state, token) { mutableStateOf<String?>(null) }
    val (voice, listenToDraft) = useChatVoice(state, token, ::appendChatDraft) { voiceNotice = it }
    if (promptLibrary) ChatPromptDialog(client, token, ::appendChatDraft) { promptLibrary = false }

    var fallbackMessage by remember(state, token, routingRevision) { mutableStateOf<ChatMessage?>(null) }
    val revisions = session.snapshot(bot.id)?.sessions
    val unread = revisions.orEmpty().filterValues { it.unread }.keys
    val revision = revisions?.get(state.sessionId)
    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycle by lifecycleOwner.lifecycle.currentStateAsState()
    val foreground = lifecycle == State.RESUMED
    fun documentOwnerCurrent() = isCurrentConversation() && isDocumentOwnerCurrent()
    fun documentForeground() = lifecycleOwner.lifecycle.currentState == State.RESUMED
    LaunchedEffect(foreground) {
        if (!foreground) showEarlySummary = false
    }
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
    memoryPage?.takeUnless { temporaryChat }?.let { page ->
        val memory = remember(session, state) { session.memory(bot.id) }
        ChatMemoryDialog(client, token, bot, state.sessionId, state.messages, memory, page, onUnauthorized, onSaved = {
            if (rememberPrompt != null && state.draft == rememberPrompt) state.draft = ""
            rememberPrompt = null
        }) { memoryPage = null; rememberPrompt = null }
    }
    if (historySearchOpen || bookmarksOpen) {
        ChatHistorySearch(
            client, token, bot, bots, state.sessionId, searchQuery,
            sessionTitle = { role, id ->
                session.sessionsForBot(role).firstOrNull { it.id == id }?.title ?: fallbackHistorySessionTitle(id)
            },
            isCurrent = ::documentOwnerCurrent,
            onUnauthorized = onUnauthorized,
            onLocate = { original ->
                historySearchOpen = false
                bookmarksOpen = false
                searchOpen = false
                searchQuery = ""
                onLocateHistory(original)
            },
            bookmarks = bookmarksOpen,
        ) { historySearchOpen = false; bookmarksOpen = false }
    }
    forwardMessage?.let { id ->
        ChatForwardDialog(client, token, bot, state.sessionId, state.messages, id, bots, loadForwardGroups,
            ::documentOwnerCurrent, onUnauthorized) { sent ->
            forwardMessage = null
            if (sent) state.noteDocumentStatus("已合并转发")
        }
    }
    ChatExportAction(exportRequested, client, token, bot.id, state.sessionId, activeSessionTitle,
        ::documentOwnerCurrent, onUnauthorized) { exportRequested = false }
    focusedHistory?.takeIf { it.botId == bot.id && it.sessionId == state.sessionId }?.let { original ->
        val jump = state.messages.indexOfFirst { it.id == original.id }.takeIf { it >= 0 }
        FocusedHistoryMessage(original, activeSessionTitle, onCloseFocusedHistory, jump?.let { index ->
            {
                onCloseFocusedHistory()
                scope.launch { listState.scrollToItem(chatMessageItemIndex(index, hasMore = state.hasMore, temporary = temporaryChat)) }
            }
        })
    }
    fun messageItemIndex(index: Int) = chatMessageItemIndex(index, hasMore = state.hasMore, temporary = temporaryChat)
    val headerOffset = chatMessageStartIndex(hasMore = state.hasMore, temporary = temporaryChat)

    val matchingIndices = remember(state.messages, searchQuery, searchOpen) {
        val needle = searchQuery.trim()
        if (!searchOpen || needle.isEmpty()) emptyList()
        else state.messages.indices.filter { idx ->
            val msg = state.messages[idx]
            msg.content.contains(needle, ignoreCase = true) ||
                msg.reply.contains(needle, ignoreCase = true) ||
                msg.materialName.contains(needle, ignoreCase = true)
        }
    }
    LaunchedEffect(matchingIndices, headerOffset) {
        if (matchingIndices.isNotEmpty()) {
            searchCursor = matchingIndices.lastIndex
            listState.scrollToItem(messageItemIndex(matchingIndices[searchCursor]))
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
        val needsHistory = if (state.historyLoaded) refreshSignal != 0 || revisions == null
            else !foreground || revision == null // Otherwise followVersion owns the first page.
        if (needsHistory || refresh != 0 || historyRetry != 0) {
            refreshVisibleHistory()
        }
    }

    LaunchedEffect(session, bot.id, token, refresh) {
        if (token.isBlank()) return@LaunchedEffect
        try {
            if (refresh != 0 || revisions == null) session.refreshDirectory(bot.id, client)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            reportIfUnauthorized(e)
        }
    }

    var followTail by remember { mutableStateOf(true) }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to listState.canScrollForward }.collect { (moving, more) ->
            if (moving || !more) followTail = !more
        }
    }
    val lastMessageId = state.messages.lastOrNull()?.id
    LaunchedEffect(lastMessageId) {
        if (state.messages.isNotEmpty() && followTail && !searchOpen && !listState.isScrollInProgress) {
            listState.scrollToItem(messageItemIndex(state.messages.lastIndex))
        }
    }

    LaunchedEffect(state, token, foreground, revision?.version) {
        if (!foreground || revision == null || revision.version == state.renderedVersion) return@LaunchedEffect
        state.followVersion(client, token, revision.version, {
            isCurrentConversation() && session.snapshot(bot.id)?.sessions?.get(state.sessionId)?.version == revision.version
        }, onUnauthorized)
        if (state.renderedVersion == revision.version && isCurrentConversation()) {
            state.messages.lastOrNull { it.taskDeliveryId.isNotEmpty() }?.let { delivery ->
                reminders.reconcileDelivery(token, bot.id, state.sessionId, delivery, scheduleClient)
            }
        }
    }

    val visibleDetail = foreground && LocalWindowInfo.current.isWindowFocused &&
        !showSessionList && !showActions && !searchOpen && !historySearchOpen &&
        !exportRequested && focusedHistory == null && !showCollaboration && collabReminderTarget == null &&
        memoryPage == null && editingMessage == null && pendingDelete == null && !confirmClear &&
        !showDocuments && documentSourcesFor == null && missingDocumentTurn == null &&
        distillConfirmMessageId == null && !menuOpen && !composerMenuOpen && messageMenuId == null && replyMenuId == null
    val showJumpToLatest by remember(state.messages.isNotEmpty(), searchOpen) {
        derivedStateOf {
            state.messages.isNotEmpty() && !searchOpen && listState.canScrollForward && !listState.isScrollInProgress
        }
    }
    val latestVisible by remember(lastMessageId) {
        derivedStateOf {
            val layout = listState.layoutInfo
            val item = layout.visibleItemsInfo.lastOrNull { it.key == lastMessageId }
            item != null && !listState.isScrollInProgress && item.offset + item.size <= layout.viewportEndOffset
        }
    }
    val seen = revision?.takeIf {
        visibleDetail && latestVisible && state.syncIdle && it.unread && it.version == state.renderedVersion
    }
    val detailIsVisible by rememberUpdatedState(visibleDetail)
    LaunchedEffect(state, token, seen) {
        if (seen == null) return@LaunchedEffect
        // Wait for layout of this version, not the previous bubble with the same key.
        delay(250)
        var backoff = 1_000L
        while (isCurrentConversation() && detailIsVisible && !showDocuments && documentSourcesFor == null &&
            latestVisible && state.syncIdle &&
            session.snapshot(bot.id)?.sessions?.get(state.sessionId) == seen) {
            try {
                client.readChat(token, bot.id, state.sessionId, seen.version)
                return@LaunchedEffect
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (reportIfUnauthorized(e) || (e as? ChatException)?.statusCode in listOf(404, 405, 409)) return@LaunchedEffect
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(30_000L)
            }
        }
    }

    // Legacy servers without /sync still need the original foreground recovery loop.
    val remote = state.remoteReply
    LaunchedEffect(state, token, remote?.id, remote?.runId, foreground, revisions == null) {
        while (foreground && revisions == null) {
            delay(if (remote != null) 1_500L else 15_000L)
            if (token.isBlank() || state.busy || state.replyActivity != null || state.historyError != null) continue
            refreshVisibleHistory()
        }
    }

    // Follow small deltas only at the tail. Jumping to the item start hides long answers.
    LaunchedEffect(state.streamingText.length) {
        if (state.streamingText.isEmpty() || listState.isScrollInProgress || searchOpen) return@LaunchedEffect
        val layout = listState.layoutInfo
        val tail = layout.visibleItemsInfo.lastOrNull() ?: return@LaunchedEffect
        if (tail.index != messageItemIndex(state.messages.lastIndex)) return@LaunchedEffect
        val overflow = tail.offset + tail.size - layout.viewportEndOffset + layout.afterContentPadding
        if (overflow in 1..(layout.viewportSize.height / 4)) listState.scrollBy(overflow.toFloat())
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
                listState.scrollToItem(
                    chatLoadOlderScrollIndex(
                        added = added,
                        hasMore = state.hasMore,
                        temporary = temporaryChat,
                        lastMessageIndex = state.messages.lastIndex,
                    ),
                )
            }
        }
    }

    suspend fun scrollToLatestBottom() {
        val target = listState.layoutInfo.totalItemsCount - 1
        if (target < 0) return
        listState.scrollToItem(target)
        repeat(4) {
            val layout = listState.layoutInfo
            val item = layout.visibleItemsInfo.lastOrNull { it.index == target } ?: return
            val overflow = item.offset + item.size - layout.viewportEndOffset + layout.afterContentPadding
            if (overflow <= 0 || !listState.canScrollForward) return
            listState.scrollBy(overflow.toFloat())
        }
    }

    suspend fun ensureSessionModelSnapshot(): String? {
        val capturedToken = token
        val capturedState = state
        val capturedSession = capturedState.sessionId
        if (capturedSession != DEFAULT_SESSION_ID) return null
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
                    info = session.sessionInfo(bot.id, capturedSession),
                    hasMessages = capturedState.messages.isNotEmpty(),
                    historyLoaded = capturedState.historyLoaded,
                )
            },
            loadHistory = { loadHistory() },
            writeSnapshot = { source, modelId -> writeSnapshot(source, modelId) },
            loadSessionInfo = {
                try {
                    session.refreshDirectory(bot.id, client)
                    checkNotNull(session.sessionInfo(bot.id, capturedSession))
                } catch (e: Exception) {
                    reportIfUnauthorized(e)
                    throw e
                }
            },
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

    fun openDocuments() {
        if (!documentOwnerCurrent() || token.isBlank()) return
        keyboard?.hide()
        composerMenuOpen = false
        documentOrigin = null
        showDocuments = true
    }

    fun documentRoute(): FrozenRouteTarget? {
        if (!documentOwnerCurrent() || botsState.modelsLoading || botsState.modelsError != null) return null
        val currentBot = botsState.bots.firstOrNull { it.id == state.botId } ?: return null
        val info = session.sessionsForBot(state.botId).firstOrNull { it.id == state.sessionId } ?: return null
        return freezeRouteTarget(state.botId, botsState.bots, botsState.models, effectiveSessionModelId(currentBot, info))
            ?.copy(routingRevision = info.routingRevision)
    }

    suspend fun prepareDocumentRoute(): FrozenRouteTarget {
        if (!documentOwnerCurrent() || !documentForeground()) throw CancellationException()
        if (!session.refreshDirectory(state.botId, client)) {
            throw ChatException("对话目录正在同步，请重新获取预览。", "document_scope_changed")
        }
        if (!documentOwnerCurrent() || !documentForeground()) throw CancellationException()
        ensureSessionModelSnapshot()?.let { throw ChatException(it, "document_scope_changed") }
        if (!documentOwnerCurrent() || !documentForeground()) throw CancellationException()
        onRefreshBots()
        currentCoroutineContext().ensureActive()
        if (!documentOwnerCurrent() || !documentForeground()) throw CancellationException()
        return documentRoute() ?: throw ChatException("有效模型或路由不可用，请刷新模型目录后重新预览。", "material_model_changed")
    }

    suspend fun refreshDocumentHistory() {
        try {
            state.syncHistory(null, ::documentOwnerCurrent) { before ->
                client.loadHistory(token, state.botId, sessionId = state.sessionId, before = before, limit = CHAT_PAGE_LIMIT)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (documentOwnerCurrent()) reportIfUnauthorized(e)
        }
    }

    fun submitReviewedDocument(content: String, selection: DocumentSelection, route: FrozenRouteTarget) {
        if (!showDocuments || !documentOwnerCurrent() || !documentForeground() ||
            documentRoute() != route || !state.canSendDocumentTurn || archivedSession) return
        val id = UUID.randomUUID().toString()
        showDocuments = false
        documentOrigin = null
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var replyStarted = false
            try {
                state.submitDocumentTurn(
                    id, content,
                    post = { client.send(token, id, content, state.botId, state.sessionId, document = selection, routingRevision = route.routingRevision) },
                    startReply = {
                        replyStarted = true
                        state.requestReply(client, token, id, retry = false)
                    },
                    isStillCurrent = ::documentOwnerCurrent,
                    // The focused dialog consumed the confirmation before handing off. Its normal
                    // dismissal must not gate the accepted reply on either window's focus.
                    canGenerate = { documentOwnerCurrent() && documentForeground() && documentRoute() == route },
                    documentIds = selection.documentIds,
                )
            } catch (e: CancellationException) {
                if (replyStarted && scope.isActive && documentOwnerCurrent()) scope.launch { refreshDocumentHistory() }
                throw e
            } catch (e: Exception) {
                if (!documentOwnerCurrent() || reportIfUnauthorized(e)) return@launch
                val api = e as? ChatException
                state.error = when {
                    state.unconfirmedDocumentTurn == id -> "文档消息保存未确认。请按原消息核对；不会自动补发或生成回复。"
                    else -> (api?.message ?: "文档操作未确认，请刷新历史后再操作。") +
                        if (replyStarted) "（文档消息已保存；不会自动重试回复。）" else ""
                }
                if (replyStarted) refreshDocumentHistory()
            }
        }
    }

    fun checkDocumentSend() {
        val id = state.unconfirmedDocumentTurn ?: return
        if (!documentOwnerCurrent() || !documentForeground() || !state.syncIdle) return
        scope.launch {
            try {
                state.reconcileDocumentTurn(
                    load = { client.getMessage(token, it, state.botId, state.sessionId) },
                    isStillCurrent = ::documentOwnerCurrent,
                )
                if (documentOwnerCurrent() && state.unconfirmedDocumentTurn == null) {
                    state.error = null
                    state.noteDocumentStatus("已确认文档消息保存；未自动启动回复。")
                    refreshDocumentHistory()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!documentOwnerCurrent() || reportIfUnauthorized(e)) return@launch
                if ((e as? ChatException)?.code == "message_not_found" && state.unconfirmedDocumentTurn == id) {
                    missingDocumentTurn = id
                } else state.error = "未能核对文档消息，可稍后重试核对。"
            }
        }
    }

    fun send(retryOriginal: Boolean = false) {
        if (token.isBlank() || archivedSession || sessionBusy) return
        if (!retryOriginal && temporaryChat && classifyMemoryCommand(state.draft) != MemoryCommandKind.NONE) {
            state.error = "临时聊天禁用长期记忆。"
            return
        }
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
                            routingRevision = pending.routingRevision,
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
                    routingRevision = routingRevision,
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

    fun retryReply(msg: ChatMessage, regenerate: Boolean = false, resume: String? = null, fallback: ReplyFallbackPreview? = null) {
        if (state.busy || token.isBlank() || archivedSession || state.messages.lastOrNull() != msg) return
        if ((fallback?.routingRevision ?: msg.routingRevision) != routingRevision) return
        if (msg.isDocumentTurn && (resume != null || !documentOwnerCurrent() || !documentForeground() ||
                !state.syncIdle || state.remoteReply != null)) return
        state.busy = true
        state.error = null
        scope.launch {
            var recoverDocument = false
            try {
                if (msg.isDocumentTurn) {
                    // Check the stored run first. A lost done frame must not make a stale button charge again.
                    val latest = client.getMessage(token, msg.id, state.botId, state.sessionId)
                    currentCoroutineContext().ensureActive()
                    if (!documentOwnerCurrent() || !documentForeground() || state.messages.lastOrNull() != msg) return@launch
                    if (latest != msg) {
                        state.update(latest)
                        state.noteDocumentStatus("文档回复状态已更新，请核对后再操作。")
                        return@launch
                    }
                }
                state.requestReply(
                    client, token, msg.id, retry = !regenerate && msg.replyStatus.isNotEmpty(),
                    regenerate = regenerate, lookup = resume != null, resumeLookup = resume,
                    fallback = fallback,
                )
            } catch (e: CancellationException) {
                if (scope.isActive) {
                    scope.launch { if (msg.isDocumentTurn) refreshDocumentHistory() else refreshAfterError() }
                }
                throw e
            } catch (e: Exception) {
                if ((msg.isDocumentTurn && !documentOwnerCurrent()) || reportIfUnauthorized(e)) return@launch
                state.error = (e as? ChatException)?.message ?: "回复未确认，请刷新历史后再操作"
                if (msg.isDocumentTurn) recoverDocument = true else refreshAfterError()
            } finally {
                state.busy = false
            }
            if (recoverDocument) refreshDocumentHistory()
        }
    }

    fallbackMessage?.takeIf { !archivedSession && it == state.messages.lastOrNull() }?.let { message ->
        ReplyFallbackDialog(client, token, message, routingRevision, ::reportIfUnauthorized,
            close = { fallbackMessage = null },
            confirm = { preview ->
                fallbackMessage = null
                retryReply(message, fallback = preview)
            })
    }

    fun editAndResend(msg: ChatMessage, updatedText: String) {
        if (msg.isDocumentTurn || msg.forwarded || archivedSession || msg.routingRevision != routingRevision || state.busy || token.isBlank()) return
        val content = updatedText.takeIf { chatMessageError(it) == null } ?: return
        if (temporaryChat && classifyMemoryCommand(content) != MemoryCommandKind.NONE) {
            state.error = "临时聊天禁用长期记忆。"
            return
        }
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
                state.clearAfterServerConfirmation {
                    client.clearMessages(token, state.botId, sessionId = state.sessionId)
                }
                missingDocumentTurn = null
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

    suspend fun refreshAfterSessionWrite() {
        // Keep the committed row on network failure. An older directory request
        // must never replace a more recent selection or a newer sync result.
        try {
            session.refreshDirectory(bot.id, client)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            reportIfUnauthorized(e)
        }
    }

    fun createNewSession(rawTitle: String? = null, temporary: Boolean = false) {
        if (token.isBlank() || sessionBusy) return
        val raw = rawTitle ?: newSessionTitle
        sessionTitleError(raw)?.let {
            sessionError = it
            return
        }
        val title = raw.trim().takeIf { it.isNotEmpty() }
        sessionBusy = true
        sessionError = null
        scope.launch {
            try {
                val seed = sessionModelSeed()
                val created = client.createSession(
                    token, UUID.randomUUID().toString(), title, bot.id, seed.source, seed.modelId, temporary = temporary,
                )
                currentCoroutineContext().ensureActive()
                session.upsertSession(bot.id, created)
                if (isCurrentConversation()) {
                    newSessionTitle = ""
                    showSessionList = false
                    session.selectSession(bot.id, created.id)
                }
                refreshAfterSessionWrite()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (reportIfUnauthorized(e)) return@launch
                sessionError = local.abu.ui.model.newSessionModelError(e, "新建会话失败，请重试")
            } finally {
                sessionBusy = false
            }
        }
    }

    if (confirmTemporary) AlertDialog(onDismissRequest = { confirmTemporary = false },
        title = { Text("新建临时聊天") },
        text = { Text("本会话不使用或保存长期记忆，也不自动提炼。聊天、草稿和附件按普通历史保存，直至你删除相应记录。") },
        confirmButton = { TextButton(onClick = { confirmTemporary = false; createNewSession("临时聊天", true) }) { Text("创建临时聊天") } },
        dismissButton = { TextButton(onClick = { confirmTemporary = false }) { Text("取消") } })
    fun commitRenameSession(target: ChatSessionInfo, rawTitle: String) {
        val title = rawTitle.trim()
        if (token.isBlank() || sessionBusy || title.isEmpty() || title.codePointCount(0, title.length) > 60) return
        sessionBusy = true
        sessionError = null
        scope.launch {
            try {
                val updated = client.renameSession(token, target.id, title, bot.id)
                currentCoroutineContext().ensureActive()
                session.upsertSession(bot.id, updated)
                renamingSession = null
                refreshAfterSessionWrite()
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

    fun organize(target: ChatSessionInfo, field: String, enabled: Boolean) {
        if (sessionBusy || token.isBlank()) return
        sessionBusy = true
        sessionError = null
        scope.launch {
            try {
                val updated = client.updateSession(token, bot.id, target.id, field, enabled)
                if (isCurrentConversation()) session.upsertSession(bot.id, updated)
                refreshAfterSessionWrite()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!reportIfUnauthorized(e)) sessionError = (e as? ChatException)?.message ?: "会话更新失败"
            } finally {
                sessionBusy = false
            }
        }
    }

    fun changeTurn(operation: suspend () -> ChatMessage) {
        if (state.busy || token.isBlank() || !isCurrentConversation()) return
        state.busy = true
        scope.launch {
            try {
                val updated = operation()
                if (isCurrentConversation()) state.update(updated)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!reportIfUnauthorized(e)) state.error = (e as? ChatException)?.message ?: "消息更新失败"
            } finally {
                state.busy = false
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
    val headerSubtitle = when {
        state.sessionId != DEFAULT_SESSION_ID -> activeSessionTitle
        activeSessionTitle.isNotBlank() && activeSessionTitle.trim() != "默认对话" -> activeSessionTitle
        state.stopping -> "正在停止…"
        isStreaming -> "正在生成回复…"
        else -> null
    }
    branchPoint?.let { (message, part) ->
        val id = remember(message.id, part) { UUID.randomUUID().toString() }
        AlertDialog(onDismissRequest = { if (!sessionBusy) branchPoint = null },
            title = { Text("从此" + if (part == "answer") "回答建立分支" else "提问建立分支") },
            text = { Text("分支使用截至所选位置的普通文字和已选回答。附件、受限消息及协作权限需要在分支中重新选择。") },
            confirmButton = {
                TextButton(enabled = !sessionBusy, onClick = {
                    sessionBusy = true
                    scope.launch {
                        try {
                            val row = client.branch(token, bot.id, state.sessionId, id, message.id, part, message.answerId.takeIf { part == "answer" }.orEmpty())
                            if (isCurrentConversation()) {
                                branchPoint = null
                                session.upsertSession(bot.id, row)
                                session.selectSession(bot.id, row.id)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (!reportIfUnauthorized(e)) state.error = (e as? ChatException)?.message ?: "无法创建分支"
                            branchPoint = null
                        } finally {
                            sessionBusy = false
                        }
                    }
                }) { Text("建立分支") }
            },
            dismissButton = { TextButton(enabled = !sessionBusy, onClick = { branchPoint = null }) { Text("取消") } },
        )
    }
    versionMessage?.let { message ->
        AlertDialog(onDismissRequest = { versionMessage = null },
            title = { Text("回答版本") },
            text = {
                LazyColumn(Modifier.heightIn(max = 330.dp)) {
                    item { Text("选定的回答用于后续对话。已有消息保留。") }
                    itemsIndexed(message.answers) { index, answer ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(message.answerId == answer.id, {
                                versionMessage = null
                                changeTurn { client.selectAnswer(token, message, answer.id) }
                            })
                            val model = answer.model
                            Text(if (model.isBlank()) "版本 " + (index + 1) else "版本 " + (index + 1) + " · " + model)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { versionMessage = null }) { Text("关闭") } },
        )
    }
    when (modelTool) {
        "usage" -> ModelUsageDialog(client, token, bot.id, state.sessionId) { modelTool = "" }
        "inference" -> RoleInferenceDialog(client, token, bot.id) { modelTool = "" }
        "compare" -> ModelComparisonDialog(client, token, bot.id, state.sessionId, botsState.models) { modelTool = "" }
    }
    if (modelPicker) {
        AlertDialog(onDismissRequest = { if (!sessionBusy) modelPicker = false },
            title = { Text("切换会话模型") },
            text = {
                LazyColumn(Modifier.heightIn(max = 330.dp)) {
                    item { Text("后续新消息使用选定模型。现有文字上下文继续使用。旧问题、材料和部分回答需由你重新确认。") }
                    items(botsState.models) { choice ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(modelChoice == choice, { modelChoice = choice }, enabled = !sessionBusy)
                            Text(choice.name + if (choice.vision) " · 支持图文" else " · 文字")
                        }
                    }
                    sessionError?.let { item { Text(it, color = colors.error) } }
                }
            },
            confirmButton = {
                TextButton(enabled = modelChoice != null && !sessionBusy && !state.busy && state.pending == null,
                    onClick = {
                        val choice = modelChoice ?: return@TextButton
                        sessionBusy = true
                        sessionError = null
                        scope.launch {
                            try {
                                val updated = client.setSessionModel(token, state.sessionId,
                                    if (choice.id.isEmpty()) "default" else "selected", choice.id, bot.id, routingRevision, choice.destinationId)
                                if (isCurrentConversation()) {
                                    session.upsertSession(bot.id, updated)
                                    state.invalidateReplyModel()
                                    modelPicker = false
                                    refreshAfterSessionWrite()
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                if (!reportIfUnauthorized(e)) sessionError = (e as? ChatException)?.message ?: "切换模型失败"
                            } finally {
                                sessionBusy = false
                            }
                        }
                    }) { Text("确认切换") }
            },
            dismissButton = { TextButton(enabled = !sessionBusy, onClick = { modelPicker = false }) { Text("取消") } },
        )
    }
    if (titlePermission && sessionRow != null) {
        AlertDialog(onDismissRequest = { titlePermission = false },
            title = { Text("开启本会话的 AI 标题") },
            text = { Text("一次成功的普通文字回复后，当前模型会收到该提问的前 240 字来生成标题。额外调用一次，可能计费。可随时关闭，手动标题优先。") },
            confirmButton = { TextButton(onClick = { titlePermission = false; organize(sessionRow, "aiTitle", true) }) { Text("开启") } },
            dismissButton = { TextButton(onClick = { titlePermission = false }) { Text("取消") } },
        )
    }
    val canMutateHistory = token.isNotBlank() && !state.busy && !isStreaming

    ChatViewport { availableHeight ->
        BoxWithConstraints(
            Modifier
                .fillMaxWidth()
                .background(colors.background),
        ) {
            val headerFontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
            val compactHeader = maxWidth < 360.dp * headerFontScale
            val extremeHeader = maxWidth < 220.dp * headerFontScale
            val headerHorizontalPadding = if (extremeHeader) 8.dp else 12.dp
            val headerVerticalPadding = if (extremeHeader) 4.dp else 8.dp
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = headerHorizontalPadding, vertical = headerVerticalPadding),
                verticalAlignment = Alignment.CenterVertically,
            ) {
            IconButton(onClick = { keyboard?.hide(); navState.backToList() }) {
                Icon(painterResource(R.drawable.ic_arrow_back), "返回对话列表")
            }
            fun openHistory() {
                keyboard?.hide()
                sessionError = null
                showSessionList = true
            }
            if (!compactHeader) {
                BotAvatar(size = 32.dp, avatar = bot.avatar)
                Spacer(Modifier.width(6.dp))
            }
            Column(
                Modifier.weight(1f)
                    .clickable(enabled = token.isNotBlank(), onClickLabel = "切换会话", onClick = ::openHistory)
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 4.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    bot.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (headerSubtitle != null) {
                    Text(
                        headerSubtitle,
                        style = if (extremeHeader) {
                            MaterialTheme.typography.bodySmall.copy(lineBreak = LineBreak.Heading)
                        } else {
                            MaterialTheme.typography.bodySmall
                        },
                        color = colors.onSurfaceVariant,
                        maxLines = if (extremeHeader) 2 else 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (compactHeader) {
                Row(
                    Modifier
                        .heightIn(min = 48.dp)
                        .widthIn(min = 48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(
                            enabled = token.isNotBlank(),
                            onClickLabel = "切换会话",
                            role = Role.Button,
                            onClick = ::openHistory,
                        )
                        .semantics(mergeDescendants = true) {
                            contentDescription = if (unread.isEmpty()) "历史" else "历史 · 未读"
                        }
                        .padding(horizontal = if (extremeHeader) 4.dp else 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Text(
                        "历史",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (token.isNotBlank()) colors.primary else colors.onSurface.copy(alpha = 0.38f),
                        maxLines = 1,
                    )
                    if (unread.isNotEmpty()) {
                        Spacer(Modifier.width(if (extremeHeader) 2.dp else 4.dp))
                        Box(
                            Modifier
                                .size(8.dp)
                                .background(colors.error, CircleShape)
                                .testTag("historyUnreadDot"),
                        )
                    }
                }
            } else {
                TextButton(
                    onClick = ::openHistory,
                    enabled = token.isNotBlank(),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .widthIn(min = 48.dp)
                        .semantics {
                            contentDescription = if (unread.isEmpty()) "历史" else "历史 · 未读"
                        },
                ) {
                    Text(if (unread.isEmpty()) "历史" else "历史 · 未读")
                }
            }
            IconButton(onClick = { keyboard?.hide(); showActions = true }, enabled = token.isNotBlank()) {
                Icon(
                    painterResource(R.drawable.ic_more),
                    "会话详情与更多操作",
                    tint = colors.onSurfaceVariant,
                )
            }
            }
        }
        HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant.copy(alpha = 0.65f))

        if (searchOpen) {
            Row(
                Modifier.fillMaxWidth().background(colors.surface).padding(horizontal = 14.dp, vertical = 4.dp),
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
                TextButton(
                    onClick = {
                        keyboard?.hide()
                        searchOpen = false
                        searchQuery = ""
                    },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                ) { Text("关闭") }
            }
            TextButton(onClick = { keyboard?.hide(); historySearchOpen = true }, enabled = token.isNotBlank()) {
                Text("搜索全历史")
            }
            if (matchingIndices.isNotEmpty()) Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(enabled = matchingIndices.getOrNull(searchCursor)?.let { !state.messages[it].isDocumentTurn } == true, onClick = {
                    matchingIndices.getOrNull(searchCursor)?.let { state.setQuote(state.messages[it]) }
                }) { Text("引用命中") }
                if (matchingIndices.size > 1) {
                    TextButton(
                        onClick = {
                            searchCursor = if (searchCursor <= 0) matchingIndices.lastIndex else searchCursor - 1
                            scope.launch { listState.scrollToItem(messageItemIndex(matchingIndices[searchCursor])) }
                        },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    ) { Text("上一条") }
                    TextButton(
                        onClick = {
                            searchCursor = if (searchCursor >= matchingIndices.lastIndex) 0 else searchCursor + 1
                            scope.launch { listState.scrollToItem(messageItemIndex(matchingIndices[searchCursor])) }
                        },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    ) { Text("下一条") }
                }
            }
            HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant.copy(alpha = 0.7f))
        }

        Box(Modifier.weight(1f).fillMaxWidth()) {
        LazyColumn(
            state = listState, modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (temporaryChat) item(key = "__temporary") { Text("临时聊天 · 不使用长期记忆 · 历史保留至手动删除") }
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
                Column(itemModifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (dayHeader.isNotEmpty()) {
                        Text(
                            dayHeader,
                            Modifier.align(Alignment.CenterHorizontally).padding(bottom = 8.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                        val bubbleMaxWidth = minOf(maxWidth - 24.dp, maxWidth * 0.90f, 520.dp)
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
                                            if (quotedIdx >= 0) Modifier.clickable(onClickLabel = "定位原消息") {
                                                scope.launch { listState.scrollToItem(messageItemIndex(quotedIdx)) }
                                            }.heightIn(min = 48.dp) else Modifier,
                                        )
                                        .padding(horizontal = 12.dp, vertical = 12.dp),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (msg.materialName.isNotEmpty()) {
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = colors.secondaryContainer,
                                ) {
                                    Row(
                                        Modifier.padding(start = 12.dp, end = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Icon(painterResource(R.drawable.ic_attach), "附件", Modifier.size(18.dp), tint = colors.primary)
                                        Text(
                                            msg.materialName,
                                            Modifier.weight(1f),
                                            style = MaterialTheme.typography.bodySmall,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        TextButton(
                                            enabled = token.isNotBlank(),
                                            onClick = {
                                                keyboard?.hide()
                                                handoffSourceMessage = msg
                                                showCollaboration = true
                                            },
                                        ) { Text("转交角色") }
                                    }
                                }
                            }
                            if (msg.isDocumentTurn) {
                                Text("文档问答／总结 · 不随普通对话继续使用", style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant)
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
                                        .background(colors.primaryContainer, RoundedCornerShape(18.dp, 18.dp, 6.dp, 18.dp))
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                    color = colors.onPrimaryContainer,
                                    style = MaterialTheme.typography.bodyLarge.copy(lineBreak = LineBreak.Paragraph),
                                )
                            }
                        }
                    }
                    Row(
                        Modifier.align(Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        val copied = copiedKey == userCopyKey
                        Text(
                            when {
                                copied -> "已复制"
                                !showDayHeader && clock.isNotEmpty() -> clock
                                else -> "已发送"
                            },
                            color = if (copied) colors.primary else colors.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall,
                        )
                        Box {
                            IconButton(
                                onClick = { messageMenuId = msg.id },
                                modifier = Modifier.size(48.dp),
                            ) {
                                Icon(
                                    painterResource(R.drawable.ic_more),
                                    contentDescription = "消息操作",
                                    modifier = Modifier.size(19.dp),
                                    tint = colors.onSurfaceVariant,
                                )
                            }
                            DropdownMenu(
                                expanded = messageMenuId == msg.id,
                                onDismissRequest = { messageMenuId = null },
                            ) {
                                DropdownMenuItem(text = { Text(if (msg.bookmarked) "取消收藏消息" else "收藏消息") },
                                    enabled = canMutateHistory && (msg.bookmarked || msg.canShareText()),
                                    onClick = { messageMenuId = null; changeTurn { client.bookmark(token, msg) } })
                                DropdownMenuItem(text = { Text("从提问建立分支…") }, enabled = canMutateHistory,
                                    onClick = { messageMenuId = null; branchPoint = msg to "question" })
                                if (msg.replyStatus == "completed") DropdownMenuItem(text = { Text("从回答建立分支…") },
                                    enabled = canMutateHistory, onClick = { messageMenuId = null; branchPoint = msg to "answer" })
                                if (msg.answers.size > 1) DropdownMenuItem(text = { Text("选择回答版本…") },
                                    enabled = canMutateHistory, onClick = { messageMenuId = null; versionMessage = msg })
                                DropdownMenuItem(text = { Text("合并转发…") }, enabled = canMutateHistory && msg.canShareText(),
                                    onClick = { messageMenuId = null; forwardMessage = msg.id })
                                if (!msg.isDocumentTurn) DropdownMenuItem(
                                    text = { Text("引用此消息") },
                                    onClick = {
                                        messageMenuId = null
                                        state.setQuote(msg)
                                    },
                                )
                                if (!msg.isDocumentTurn) DropdownMenuItem(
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
                                if (!temporaryChat && !msg.isDocumentTurn && !msg.usesSource && msg.quoteId.isEmpty() && msg.materialName.isEmpty()) DropdownMenuItem(text = { Text("保存消息为长期记忆") }, onClick = {
                                    messageMenuId = null
                                    memoryPage = MemoryPage.Compose(RememberCandidate("user:${msg.id}", "来自你的消息", msg.content, false))
                                })
                                if (!temporaryChat && !msg.isDocumentTurn && !msg.usesSource && msg.reply.isNotBlank()) DropdownMenuItem(text = { Text("保存回复为长期记忆") }, onClick = {
                                    messageMenuId = null
                                    memoryPage = MemoryPage.Compose(RememberCandidate("reply:${msg.id}", "来自 ${bot.name} 的回复", msg.reply, true))
                                })
                                if (!archivedSession && !msg.forwarded && !msg.isDocumentTurn && msg.routingRevision == routingRevision && canMutateHistory && index == state.messages.lastIndex) {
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

                    if (msg.documentSources.isNotEmpty()) {
                        TextButton(onClick = { keyboard?.hide(); documentSourcesFor = msg.id }) {
                            Text("回看文档来源（${msg.documentSources.size} 段）")
                        }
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
                                if (msg.isDocumentTurn) Text(state.streamingText) else MarkdownContent(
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
                            if (msg.isDocumentTurn) Text(msg.reply.ifBlank { "${bot.name}正在生成回复…" }) else MarkdownContent(
                                msg.reply.ifBlank { "${bot.name}正在生成回复…" },
                                onCopyCode = { copyText(it) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        msg.replyStatus == "completed" -> {
                            ReplyHeading(bot, badge = msg.replyModel.ifBlank { null })
                            if (msg.isDocumentTurn) Text(msg.reply) else MarkdownContent(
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
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) { Text("收起原文", style = MaterialTheme.typography.labelSmall) }
                            }
                            val replyCopyKey = "reply:" + msg.id
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                ReplyCopyButton(
                                    copied = copiedKey == replyCopyKey,
                                    onClick = { copyText(msg.reply, replyCopyKey) },
                                )
                                if (!msg.isDocumentTurn) TextButton(
                                    onClick = { state.setQuote(msg) },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text("引用", style = MaterialTheme.typography.labelSmall)
                                }
                                Box {
                                    val moreEnabled = token.isNotBlank() && !state.busy
                                    IconButton(
                                        enabled = moreEnabled,
                                        onClick = { replyMenuId = msg.id },
                                        modifier = Modifier.size(48.dp),
                                    ) {
                                        Icon(
                                            painterResource(R.drawable.ic_more),
                                            "更多回复操作",
                                            modifier = Modifier.size(19.dp),
                                            tint = if (moreEnabled) colors.onSurfaceVariant else colors.onSurfaceVariant.copy(alpha = 0.38f),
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
                                        if (!msg.isDocumentTurn) DropdownMenuItem(
                                            text = { Text("沉淀为小程序") },
                                            onClick = {
                                                replyMenuId = null
                                                keyboard?.hide()
                                                distillConfirmMessageId = msg.id
                                            },
                                        )
                                        if (state.modelConfigured && index == state.messages.lastIndex) DropdownMenuItem(
                                            text = { Text("重新生成回复") },
                                            enabled = !state.busy,
                                            onClick = {
                                                replyMenuId = null
                                                retryReply(msg, regenerate = true)
                                            },
                                        )
                                    }
                                }
                            }
                        }

                        msg.replyStatus == "interrupted" && msg.reply.isNotBlank() -> {
                            ReplyHeading(bot, badge = "已停止")
                            if (msg.isDocumentTurn) Text(msg.reply) else MarkdownContent(
                                text = msg.reply,
                                onCopyCode = { copyText(it) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            val replyCopyKey = "reply:" + msg.id
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                ReplyCopyButton(
                                    copied = copiedKey == replyCopyKey,
                                    onClick = { copyText(msg.reply, replyCopyKey) },
                                )
                                if (state.modelConfigured && index == state.messages.lastIndex) {
                                    val retryEnabled = !state.busy
                                    IconButton(
                                        enabled = retryEnabled,
                                        onClick = { retryReply(msg) },
                                        modifier = Modifier.size(48.dp),
                                    ) {
                                        Icon(
                                            painterResource(R.drawable.ic_refresh),
                                            contentDescription = "重试回复",
                                            modifier = Modifier.size(19.dp),
                                            tint = if (retryEnabled) colors.onSurfaceVariant else colors.onSurfaceVariant.copy(alpha = 0.38f),
                                        )
                                    }
                                }
                            }
                            if (state.modelConfigured && index == state.messages.lastIndex) {
                                Text(
                                    "已停止生成；重试将重新生成并可能再次计费。",
                                    color = colors.onSurfaceVariant,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }

                        state.modelConfigured && !archivedSession && !msg.forwarded && msg.routingRevision == routingRevision &&
                            msg.reminderPlanId.isEmpty() && index == state.messages.lastIndex -> {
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
                    if (msg.fallbackFrom.isNotEmpty()) {
                        Text("原回复失败 · ${msg.fallbackFrom}", color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall)
                    }
                    if (msg.fallbackAllowed && !archivedSession && index == state.messages.lastIndex) {
                        TextButton(enabled = !state.busy, onClick = { fallbackMessage = msg }) {
                            Text("用备用模型重试…")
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
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        BotAvatar(size = 52.dp, avatar = bot.avatar)
                        Text(
                            bot.name,
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            when {
                                token.isBlank() -> "请先登录家庭账号，再开始对话。"
                                state.busy -> "正在读取对话…"
                                state.historyError != null -> "暂时读不到对话记录"
                                state.historyLoaded -> subtitle
                                else -> "正在连接…"
                            },
                            maxLines = 3,
                            textAlign = TextAlign.Center,
                            overflow = TextOverflow.Ellipsis,
                            color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
            if (state.modelKnownUnavailable) {
                item { Text("后台未配置模型。可以保存文字，暂不生成回复。", color = colors.onSurfaceVariant) }
            }
        }
            if (showJumpToLatest) {
                FilledIconButton(
                    onClick = {
                        followTail = true
                        scope.launch {
                            scrollToLatestBottom()
                            followTail = true
                        }
                    },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 12.dp, bottom = 12.dp)
                        .size(48.dp),
                    shape = CircleShape,
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = colors.primary,
                        contentColor = colors.onPrimary,
                    ),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_arrow_up),
                        contentDescription = "回到最新",
                        modifier = Modifier.size(20.dp).rotate(180f),
                    )
                }
            }
        }

        val draftError = remember(state.draft) { newChatTextError(state.draft) }
        val compact = availableHeight < 520.dp
        // Keep warnings and options reachable without pushing Send/Stop below the IME.
        Column(
            Modifier.fillMaxWidth().heightIn(max = availableHeight * 0.35f)
                .background(colors.background)
                .verticalScroll(rememberScrollState()),
        ) {
            state.error?.let { message ->
                Row(
                    Modifier.fillMaxWidth().background(colors.errorContainer)
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(message, Modifier.weight(1f), color = colors.onErrorContainer, style = MaterialTheme.typography.bodyMedium)
                    if (state.historyError != null) TextButton(
                        onClick = { historyRetry++ },
                        enabled = !state.busy && !state.loadingOlder && state.replyActivity == null,
                    ) { Text("重试读取") }
                }
            }

            sessionRow?.takeIf { archivedSession }?.let { archivedRow ->
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    shape = RoundedCornerShape(16.dp),
                    color = colors.secondaryContainer,
                    border = BorderStroke(0.75.dp, colors.primary.copy(alpha = 0.45f)),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text(
                                "此会话已归档",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSecondaryContainer,
                            )
                            Text(
                                "恢复后才能继续发送消息。",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSecondaryContainer,
                            )
                        }
                        TextButton(
                            onClick = { organize(archivedRow, "archived", false) },
                            enabled = !sessionBusy && token.isNotBlank(),
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text(if (sessionBusy) "正在恢复…" else "恢复会话") }
                    }
                }
            }
            sessionError?.takeIf { it.isNotBlank() }?.let { message ->
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        message,
                        Modifier.weight(1f),
                        color = colors.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (!sessionBusy) TextButton(onClick = { sessionError = null }) { Text("关闭") }
                }
            }

            if (state.unconfirmedDocumentTurn != null) {
                Text("请先核对原文档消息。仍可发送普通消息，但旧文档问题可能无法再生成回复；不会自动补发或生成。",
                    Modifier.padding(horizontal = 16.dp), color = colors.error)
                TextButton(onClick = ::checkDocumentSend, enabled = state.syncIdle) { Text("核对原文档消息") }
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
                    FlowRow {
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
                            modifier = Modifier.size(48.dp),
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

            if (voice.listening || voice.speaking) {
                TextButton(onClick = { voice.stop() }) { Text("停止本地语音") }
            }
            // Documents, task monitoring and automatic lookup stay available from the
            // composer menu so the reading surface remains calm by default.
            val draftCodePoints = state.draft.codePointCount(0, state.draft.length)
            if ((draftError != null && state.draft.isNotEmpty()) || draftCodePoints > 3600) {
                Text(
                    draftError ?: "$draftCodePoints / 4000",
                    Modifier.padding(horizontal = 20.dp, vertical = 2.dp),
                    color = if (draftError != null) colors.error else colors.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }

        voiceNotice?.let { notice ->
            Row(
                Modifier.fillMaxWidth().background(colors.errorContainer).padding(start = 16.dp, end = 6.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(notice, Modifier.weight(1f), color = colors.onErrorContainer, style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = { voiceNotice = null }) { Text("关闭") }
            }
        }

        val canSend = token.isNotBlank() && !archivedSession && !sessionBusy && state.pending == null && !state.pendingStorageUnavailable &&
            !state.loadingOlder && !state.busy && !isStreaming && draftError == null
        var focused by remember { mutableStateOf(false) }
        val composerShape = RoundedCornerShape(26.dp)
        val dark = LocalAbuDark.current
        val composerBackground = if (dark) colors.surface else Color.White
        val composerOutline = if (dark) colors.outlineVariant else Color(0xFFE7E7E7)
        val composerFocusOutline = if (dark) colors.primary else Color(0xFFB29AD7)
        val composerSecondary = if (dark) Color(0xFFBDBDBD) else Color(0xFF666666)
        val disabledSendBackground = if (dark) colors.surfaceVariant else Color(0xFFEDEDED)
        Row(
            Modifier
                .padding(horizontal = 12.dp)
                .padding(top = 2.dp, bottom = if (compact) 6.dp else 12.dp)
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .clip(composerShape)
                .background(composerBackground)
                .border(
                    width = if (focused) 1.dp else 0.7.dp,
                    color = if (focused) composerFocusOutline else composerOutline,
                    shape = composerShape,
                )
                .padding(start = 2.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            Box {
                IconButton(
                    onClick = { keyboard?.hide(); composerMenuOpen = true },
                    enabled = token.isNotBlank() && !state.busy,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_add_bot),
                        contentDescription = "附件与更多操作",
                        modifier = Modifier.size(20.dp),
                        tint = if (token.isNotBlank() && !state.busy) composerSecondary else composerSecondary.copy(alpha = 0.4f),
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
                        text = { Text("文档与知识库") },
                        enabled = token.isNotBlank(),
                        onClick = ::openDocuments,
                    )
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text(if (state.autoLookup) "关闭自动查询" else "开启自动查询") },
                        enabled = !isStreaming && !state.busy && !state.isReminderSend && state.quotedMessage == null &&
                            classifyMemoryCommand(state.draft) == MemoryCommandKind.NONE,
                        onClick = {
                            composerMenuOpen = false
                            state.autoLookup = !state.autoLookup
                        },
                    )
                    if (familyAccountEnabled) DropdownMenuItem(
                        text = { Text("任务与网页监控") },
                        onClick = {
                            composerMenuOpen = false
                            keyboard?.hide()
                            onOpenTasksForBot(bot.id)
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
                    .onFocusChanged { focused = it.isFocused }
                    .padding(vertical = 12.dp, horizontal = 2.dp)
                    .semantics { contentDescription = "消息正文" },
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                singleLine = false,
                minLines = 1,
                maxLines = when {
                    availableHeight < 320.dp -> 1
                    compact -> 2
                    else -> 5
                },
                enabled = !state.busy && token.isNotBlank(),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
                decorationBox = { field ->
                    Box {
                        if (state.draft.isEmpty()) {
                            Text(
                                "和${bot.name}说点什么…",
                                color = composerSecondary,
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
                    modifier = Modifier.size(48.dp),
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
                            contentDescription = if (state.stopping) "正在停止" else "停止生成",
                            modifier = Modifier.size(16.dp),
                            tint = if (state.stopping) colors.onSurfaceVariant else colors.onErrorContainer,
                        )
                    }
                }
            } else if (state.busy) {
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(
                        Modifier.size(22.dp).semantics { contentDescription = "正在处理" },
                        strokeWidth = 2.dp,
                    )
                }
            } else {
                IconButton(onClick = { send() }, enabled = canSend, modifier = Modifier.size(48.dp)) {
                    Box(
                        Modifier
                            .size(34.dp)
                            .background(
                                if (canSend) colors.primary else disabledSendBackground,
                                CircleShape,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_arrow_up),
                            contentDescription = "发送",
                            modifier = Modifier.size(19.dp),
                            tint = if (canSend) colors.onPrimary else composerSecondary,
                        )
                    }
                }
            }
        }
    }
    val sourceTurn = documentSourcesFor?.let { id -> state.messages.firstOrNull { it.id == id } }
    if (documentSourcesFor != null) {
        AlertDialog(
            onDismissRequest = { documentSourcesFor = null },
            title = { Text("回看文档来源") },
            text = {
                val sources = sourceTurn?.documentSources.orEmpty()
                if (sources.isEmpty()) Text("该条消息的来源已不可用。")
                else LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    sources.groupBy { it.documentId }.values.forEachIndexed { index, group ->
                        val first = group.first()
                        item(key = first.documentId) {
                            val label = if (first.scope == local.abu.data.DocumentArea.Library) "个人库" else "会话临时"
                            Text("${index + 1}. ${first.name} · $label")
                        }
                        items(group, key = { it.documentId + "/" + it.segment }) { source ->
                            TextButton(onClick = {
                                if (documentOwnerCurrent() && sourceTurn != null) {
                                    documentOrigin = DocumentLocation(source, sourceTurn.botId, sourceTurn.sessionId)
                                    documentSourcesFor = null
                                    showDocuments = true
                                }
                            }) { Text(position(source.segment, source.page)) }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { documentSourcesFor = null }) { Text("关闭") } },
        )
    }
    if (showDocuments && token.isNotBlank()) {
        ChatDocumentsDialog(
            client, token, DocumentScope.Temporary(state.botId, state.sessionId), bot.name, activeSessionTitle,
            origin = documentOrigin, isCurrent = ::documentOwnerCurrent, canSend = { !archivedSession && state.canSendDocumentTurn },
            currentRoute = ::documentRoute, prepareRoute = ::prepareDocumentRoute,
            onUnauthorized = { if (documentOwnerCurrent()) onUnauthorized() },
            onClose = { showDocuments = false; documentOrigin = null },
            onConfirm = ::submitReviewedDocument,
        )
    }
    missingDocumentTurn?.let { id ->
        AlertDialog(
            onDismissRequest = { missingDocumentTurn = null },
            title = { Text("服务器暂未找到原文档消息") },
            text = { Text("原请求仍可能稍后落盘。可保留记录稍后核对；放弃记录不是重发，也不会删除消息。") },
            dismissButton = { TextButton(onClick = { missingDocumentTurn = null }) { Text("保留核对") } },
            confirmButton = { TextButton(onClick = {
                state.dismissMissingDocumentTurn(id)
                missingDocumentTurn = null
                if (state.unconfirmedDocumentTurn == null) state.error = null
            }) { Text("放弃核对") } },
        )
    }
    BackHandler(enabled = showSessionList || showActions || searchOpen) {
        when {
            showSessionList -> showSessionList = false
            showActions -> showActions = false
            else -> {
                keyboard?.hide()
                searchOpen = false
                searchQuery = ""
            }
        }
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
                unread = unread,
                models = botsState.models,
                busy = sessionBusy,
                error = sessionError,
                onClearError = { sessionError = null },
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
                onOrganize = ::organize,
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
                actions = listOfNotNull(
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
                    ChatDetailAction(label = "新建临时聊天", enabled = token.isNotBlank(), onClick = {
                        showActions = false; confirmTemporary = true
                    }),
                    ChatDetailAction(label = if (voice.listening) "停止语音输入" else "本地语音输入到草稿",
                        secondary = "仅用系统离线识别，文字可编辑", enabled = !archivedSession, onClick = {
                            showActions = false
                            voiceNotice = null
                            listenToDraft()
                        }),
                    ChatDetailAction(label = if (voice.speaking) "停止朗读" else "本地朗读当前回答",
                        enabled = voice.speaking || state.messages.lastOrNull()?.reply?.isNotBlank() == true, onClick = {
                            showActions = false
                            voiceNotice = null
                            if (voice.speaking) voice.stop()
                            else state.messages.lastOrNull()?.reply?.let { voice.read(context.applicationContext, it) { error -> voiceNotice = error } }
                        }),
                    ChatDetailAction(label = "常用提示词与快捷指令", enabled = token.isNotBlank() && !archivedSession,
                        onClick = { showActions = false; promptLibrary = true }),
                    ChatDetailAction(label = "切换会话模型", enabled = token.isNotBlank() && !archivedSession &&
                        !sessionBusy && !state.busy && state.pending == null, onClick = {
                        showActions = false
                        modelChoice = null
                        sessionError = null
                        modelPicker = true
                        scope.launch { botsState.refreshModels() }
                    }),
                    ChatDetailAction(label = "模型用量与上下文", enabled = token.isNotBlank(), onClick = {
                        showActions = false; modelTool = "usage"
                    }),
                    ChatDetailAction(label = "角色推理参数", enabled = token.isNotBlank(), onClick = {
                        showActions = false; modelTool = "inference"
                    }),
                    ChatDetailAction(label = "多模型对比", enabled = token.isNotBlank() && !state.busy, onClick = {
                        showActions = false; modelTool = "compare"; scope.launch { botsState.refreshModels() }
                    }),
                    ChatDetailAction(label = "消息收藏夹", enabled = token.isNotBlank(), onClick = {
                        showActions = false
                        bookmarksOpen = true
                    }),
                    if (sessionRow != null) ChatDetailAction(
                        label = if (sessionRow.aiTitle) "关闭 AI 标题" else "开启 AI 标题",
                        secondary = if (sessionRow.manualTitle) "使用手动标题" else "仅当前会话",
                        enabled = !sessionBusy && !sessionRow.manualTitle && !archivedSession,
                        onClick = {
                            if (sessionRow.aiTitle) organize(sessionRow, "aiTitle", false) else titlePermission = true
                        },
                    ) else null,
                    if (archivedSession && sessionRow != null) ChatDetailAction(label = "恢复已归档会话",
                        enabled = !sessionBusy, onClick = { organize(sessionRow, "archived", false) }) else null,
                    if (familyAccountEnabled) ChatDetailAction(
                        label = "任务与网页监控",
                        secondary = "本会话的任务、提醒与每日计划",
                        enabled = token.isNotBlank(),
                        onClick = {
                            showActions = false
                            onOpenTasksForBot(bot.id)
                        },
                    ) else null,
                    ChatDetailAction(
                        label = "角色长期记忆",
                        secondary = if (temporaryChat) "临时聊天禁用长期记忆" else "查看与管理这个角色跨会话的记忆",
                        enabled = !temporaryChat,
                        onClick = {
                            showActions = false
                            keyboard?.hide()
                            memoryPage = MemoryPage.Library
                        },
                    ),
                    ChatDetailAction(
                        label = "会话协作与材料交接",
                        secondary = "只在本会话内授权其他角色协作",
                        enabled = !temporaryChat,
                        onClick = {
                            showActions = false
                            keyboard?.hide()
                            showCollaboration = true
                        },
                    ),
                    ChatDetailAction(
                        label = if (searchOpen) "关闭搜索" else "搜索消息",
                        secondary = "查找已加载的正文、回复与材料名",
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
                        label = "全历史搜索",
                        secondary = "按角色、会话和时间查找服务端消息",
                        enabled = token.isNotBlank(),
                        onClick = {
                            showActions = false
                            keyboard?.hide()
                            historySearchOpen = true
                        },
                    ),
                    ChatDetailAction(
                        label = "查看早期摘要",
                        secondary = "只读查看当前会话的早期摘录",
                        enabled = token.isNotBlank(),
                        onClick = {
                            keyboard?.hide()
                            showEarlySummary = true
                        },
                    ),
                    ChatDetailAction(
                        label = "导出当前会话",
                        secondary = "将完整历史保存为本地文本",
                        enabled = token.isNotBlank(),
                        onClick = {
                            showActions = false
                            keyboard?.hide()
                            exportRequested = true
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
    if (showActions && showEarlySummary && foreground) {
        val summaryVersion = revision?.version
        key(state, client, token) {
            ChatEarlySummaryDialog(
                sessionTitle = activeSessionTitle,
                version = summaryVersion,
                isCurrent = {
                    showActions && showEarlySummary && documentForeground() && documentOwnerCurrent() &&
                        session.snapshot(bot.id)?.sessions?.get(state.sessionId)?.version == summaryVersion
                },
                onUnauthorized = onUnauthorized,
                onClose = { showEarlySummary = false },
                load = { client.summary(token, bot.id, state.sessionId) },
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

internal fun chatMessageStartIndex(hasMore: Boolean, temporary: Boolean): Int =
    (if (temporary) 1 else 0) + (if (hasMore) 1 else 0)

internal fun chatMessageItemIndex(messageIndex: Int, hasMore: Boolean, temporary: Boolean): Int =
    chatMessageStartIndex(hasMore, temporary) + messageIndex

internal fun chatLoadOlderScrollIndex(
    added: Int,
    hasMore: Boolean,
    temporary: Boolean,
    lastMessageIndex: Int,
): Int {
    val offset = chatMessageStartIndex(hasMore, temporary)
    return (added + offset).coerceAtMost(lastMessageIndex + offset)
}

@Composable
private fun ChatViewport(content: @Composable ColumnScope.(Dp) -> Unit) {
    BoxWithConstraints(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).imePadding(),
        contentAlignment = Alignment.TopCenter,
    ) {
        val height = maxHeight
        Surface(
            Modifier.widthIn(max = 760.dp).fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column { content(height) }
        }
    }
}

@Composable
private fun ReplyHeading(bot: Bot, badge: String? = null) {
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        BotAvatar(size = 20.dp, avatar = bot.avatar)
        Text(
            bot.name,
            Modifier.weight(1f, fill = false),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = colors.onSurfaceVariant,
        )
        if (!badge.isNullOrBlank()) {
            Text(
                badge,
                Modifier
                    .widthIn(max = 120.dp)
                    .background(colors.surfaceVariant, RoundedCornerShape(99.dp))
                    .padding(horizontal = 7.dp, vertical = 1.dp),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ReplyCopyButton(copied: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
        IconButton(onClick = onClick, modifier = Modifier.size(48.dp)) {
            Icon(
                painterResource(R.drawable.ic_copy),
                contentDescription = if (copied) "已复制回复" else "复制回复",
                modifier = Modifier.size(19.dp),
                tint = if (copied) colors.primary else colors.onSurfaceVariant,
            )
        }
        if (copied) {
            Text(
                "已复制",
                Modifier
                    .clip(RoundedCornerShape(99.dp))
                    .background(colors.surfaceVariant)
                    .padding(horizontal = 5.dp, vertical = 1.dp)
                    .clearAndSetSemantics {},
                style = MaterialTheme.typography.labelSmall,
                color = colors.primary,
                maxLines = 1,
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
