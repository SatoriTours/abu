package local.abu.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.abu.BuildConfig
import local.abu.data.AppsClient
import local.abu.data.AuthClient
import local.abu.data.Bot
import local.abu.data.BotsClient
import local.abu.data.ChatClient
import local.abu.data.ChatException
import local.abu.data.DEFAULT_BOT_ID
import local.abu.data.DEFAULT_SESSION_ID
import local.abu.data.GeneratedAppsClient
import local.abu.data.GmailClient
import local.abu.data.HealthClient
import local.abu.data.TaskClient
import local.abu.data.TaskScheduleClient
import local.abu.miniapps.ClientTodoService
import local.abu.miniapps.GeneratedCache
import local.abu.miniapps.TodoCache
import local.abu.miniapps.TodoState
import local.abu.miniapps.inspectOfflineRecoveryMiniApps
import local.abu.miniapps.todoIdentity
import local.abu.notifications.AndroidTaskNotificationDispatcher
import local.abu.notifications.NotificationRoute
import local.abu.notifications.ScheduleNotificationsController
import local.abu.notifications.SharedPrefsScheduleNotificationStore
import local.abu.notifications.WorkManagerScheduleWorkScheduler
import local.abu.notifications.notificationOwnerKey
import local.abu.platform.createHealthHttpClient
import local.abu.ui.components.*
import local.abu.ui.model.AndroidMaterialProcessor
import local.abu.ui.model.AuthController
import local.abu.ui.model.BotsState
import local.abu.ui.model.ChatDistillationContext
import local.abu.ui.model.ClientAuthService
import local.abu.ui.model.ClientGmailService
import local.abu.ui.model.ConnectionPreference
import local.abu.ui.model.DraftStorage
import local.abu.ui.model.GeneratedOfflineEntries
import local.abu.ui.model.GeneratedRoute
import local.abu.ui.model.GeneratedUiState
import local.abu.ui.model.GenerationAction
import local.abu.ui.model.GmailState
import local.abu.ui.model.IncomingShareRequest
import local.abu.ui.model.InMemoryConnectionStorage
import local.abu.ui.model.InMemoryDraftStorage
import local.abu.ui.model.AuthMode
import local.abu.ui.model.MaterialPrepareResult
import local.abu.ui.model.MaterialSendSlot
import local.abu.ui.model.PendingSendStore
import local.abu.ui.model.RouteBlockReason
import local.abu.ui.model.SessionPhase
import local.abu.ui.model.StagedMaterial
import local.abu.ui.model.TaskSchedulesState
import local.abu.ui.model.TasksState
import local.abu.ui.model.evaluateRouteGate
import local.abu.ui.model.extractChatDistillationContext
import local.abu.ui.model.freezeRouteTarget
import local.abu.ui.model.purgeAccountPendingStores
import local.abu.ui.model.routeBlockUserMessage
import local.abu.ui.model.serverScopedCacheDir
import local.abu.ui.model.workflowChatErrorMessage
import local.abu.ui.navigation.AppNavigationState
import local.abu.ui.navigation.ChatScreen
import local.abu.ui.navigation.NavTab
import local.abu.ui.theme.ThemePreference
import java.util.UUID

@Composable
internal fun AbuApp(
    theme: ThemePreference,
    connection: ConnectionPreference = remember {
        ConnectionPreference(InMemoryConnectionStorage(), allowCleartext = BuildConfig.DEBUG)
    },
    drafts: DraftStorage = remember { InMemoryDraftStorage() },
    notificationRoute: NotificationRoute? = null,
    onConsumeNotificationRoute: () -> Unit = {},
    incomingShare: IncomingShareRequest? = null,
    onConsumeIncomingShare: () -> Unit = {},
) {
    val navState = remember { AppNavigationState() }
    val scope = rememberCoroutineScope()
    val http = remember { createHealthHttpClient() }
    val context = LocalContext.current.applicationContext

    var activeServerUrl by remember { mutableStateOf(connection.serverUrl) }
    var activeToken by remember { mutableStateOf(connection.token) }
    var sessionEpoch by remember { mutableLongStateOf(0L) }

    val baseUrl: () -> String = remember { { activeServerUrl } }
    val health = remember(http) { HealthClient(http, baseUrl) }
    val authClient = remember(http) { AuthClient(http, baseUrl) }
    val chat = remember(http, activeServerUrl) {
        val server = activeServerUrl
        ChatClient(http) { server }
    }

    var onUnauthorizedRef by remember { mutableStateOf<(String) -> Unit>({}) }
    val handleUnauthorized: (String) -> Unit = remember { { failedToken -> onUnauthorizedRef(failedToken) } }

    val tasks = remember(http) {
        val client = TaskClient(http, baseUrl)
        TasksState(
            loadTasks = { token, botId, before ->
                if (botId == null) client.listAllPage(token, before)
                else client.listPage(token, botId, before)
            },
            createTask = { token, id, text, botId -> client.create(token, id, text, botId) },
            cancelTask = { token, id, botId -> client.cancel(token, id, botId) },
            onUnauthorized = handleUnauthorized,
        )
    }
    val scheduleClient = remember(http) { TaskScheduleClient(http, baseUrl) }
    val schedules = remember(scheduleClient) {
        TaskSchedulesState(
            listPlans = scheduleClient::list,
            loadHistory = scheduleClient::history,
            createPlan = scheduleClient::create,
            setPlanPaused = scheduleClient::setPaused,
            deletePlan = scheduleClient::delete,
            onUnauthorized = handleUnauthorized,
        )
    }
    val notifications = remember(context, scheduleClient) {
        ScheduleNotificationsController(
            store = SharedPrefsScheduleNotificationStore(context),
            dispatcher = AndroidTaskNotificationDispatcher(context),
            scheduler = WorkManagerScheduleWorkScheduler(context),
            fetchEvents = scheduleClient::events,
            onUnauthorized = handleUnauthorized,
        )
    }
    val gmailClient = remember(http) { GmailClient(http, baseUrl) }
    val gmail = remember(context, gmailClient) {
        GmailState(
            service = ClientGmailService(gmailClient),
            openSystemBrowser = { url ->
                if (!url.startsWith("https://accounts.google.com/o/oauth2/v2/auth?")) {
                    false
                } else {
                    runCatching {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                            addCategory(Intent.CATEGORY_BROWSABLE)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(intent)
                        true
                    }.getOrDefault(false)
                }
            },
            onUnauthorized = handleUnauthorized,
        )
    }
    val bots = remember(http) {
        val client = BotsClient(http, baseUrl)
        BotsState(
            load = client::list,
            create = { token, bot ->
                client.create(token, bot.id, bot.name, bot.instructions, bot.avatar, bot.modelId)
            },
            update = client::update,
            delete = client::delete,
            loadModels = client::models,
            onUnauthorized = handleUnauthorized,
        )
    }

    val todoCacheRoot = remember(context, activeServerUrl) {
        serverScopedCacheDir(context.noBackupFilesDir, "miniapps", activeServerUrl)
    }
    val todo = remember(http, todoCacheRoot) {
        TodoState(
            cache = TodoCache(todoCacheRoot),
            service = ClientTodoService(AppsClient(http, baseUrl)),
            onUnauthorized = handleUnauthorized,
        )
    }
    DisposableEffect(todo) { onDispose { todo.close() } }

    val generatedClient = remember(http) { GeneratedAppsClient(http, baseUrl) }
    val generatedRoot = remember(context, activeServerUrl) {
        serverScopedCacheDir(context.noBackupFilesDir, "generated-miniapps", activeServerUrl)
    }
    val offlineEntries = remember(generatedRoot) {
        GeneratedOfflineEntries(generatedRoot.resolve("native-directory"))
    }
    val generated = remember(sessionEpoch, activeServerUrl, activeToken, generatedClient, generatedRoot) {
        GeneratedUiState(
            client = generatedClient,
            token = activeToken,
            root = generatedRoot,
            offlineEntries = offlineEntries,
            onUnauthorized = handleUnauthorized,
        )
    }
    DisposableEffect(generated) { onDispose { generated.retire() } }

    var authorShortcut by remember(sessionEpoch) { mutableStateOf<Bot?>(null) }
    var chatDistillation by remember(sessionEpoch) { mutableStateOf<ChatDistillationContext?>(null) }
    var todoDirectory by remember(sessionEpoch) { mutableStateOf(false) }
    fun newChatSession(url: String, token: String, adoptLegacyDrafts: Boolean): ChatSession {
        val username = if (connection.authMode == AuthMode.ACCOUNT) connection.username else ""
        val store = if (token.isBlank()) null else PendingSendStore(
            context.noBackupFilesDir.resolve("chat-pending"), url, username, token,
        )
        return ChatSession(token, drafts, store, adoptLegacyDrafts,
            memoryStore = local.abu.ui.model.PendingMemoryStore(context.noBackupFilesDir.resolve("memory-pending"), url, username, token),
            collabStore = local.abu.ui.model.PendingCollaborationStore(context.noBackupFilesDir.resolve("collaboration-pending"), url, username, token),
        )
    }
    var conversations by remember { mutableStateOf(newChatSession(activeServerUrl, activeToken, adoptLegacyDrafts = true)) }
    val sessionScope = remember(sessionEpoch, scope) {
        CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    }
    DisposableEffect(sessionScope) { onDispose { sessionScope.cancel() } }
    var selectedChat by remember { mutableStateOf<String?>(null) }
    var discardBotEditor by remember { mutableStateOf(false) }
    var materialPreview by remember { mutableStateOf<MaterialPreviewUiState?>(null) }
    var materialPreviewJob by remember { mutableStateOf<Job?>(null) }

    fun closeMaterialPreview() {
        materialPreviewJob?.cancel()
        materialPreviewJob = null
        materialPreview?.staged?.cleanup()
        materialPreview = null
        AndroidMaterialProcessor.cleanupAllStaging(context)
    }
    DisposableEffect(Unit) { onDispose { closeMaterialPreview() } }

    fun purgeDiskMiniAppCaches(previousUrl: String, previousToken: String) {
        if (previousToken.isBlank()) return
        val identity = todoIdentity(previousToken)
        runCatching {
            TodoCache(serverScopedCacheDir(context.noBackupFilesDir, "miniapps", previousUrl))
                .clearIdentity(identity)
        }
        runCatching {
            val genDir = serverScopedCacheDir(context.noBackupFilesDir, "generated-miniapps", previousUrl)
            GeneratedCache(genDir).clearIdentity(identity)
            GeneratedOfflineEntries(genDir.resolve("native-directory")).clearIdentity(identity)
        }
    }

    fun clearActiveSessionState(previousUrl: String, previousToken: String) {
        closeMaterialPreview()
        sessionScope.cancel()
        conversations.cancelAll()
        drafts.clearAll()
        purgeDiskMiniAppCaches(previousUrl, previousToken)
        generated.retire()
        bots.resetSession("")
        tasks.resetSession("")
        schedules.resetSession()
        gmail.resetSession()
        notifications.clearIdentity(previousUrl, "")
        todo.setToken("")
        conversations = ChatSession("", drafts)
        selectedChat = null
        authorShortcut = null
        chatDistillation = null
        todoDirectory = false
        discardBotEditor = false
        navState.resetToHome()
        activeToken = ""
        sessionEpoch++
    }

    fun activateSessionState(nextUrl: String, nextToken: String, clearSavedDrafts: Boolean) {
        closeMaterialPreview()
        sessionScope.cancel()
        conversations.cancelAll()
        if (clearSavedDrafts) {
            drafts.clearAll()
        }
        generated.retire()
        activeServerUrl = nextUrl
        activeToken = nextToken
        bots.resetSession(nextToken)
        tasks.resetSession(nextToken)
        schedules.resetSession()
        gmail.resetSession()
        todo.setToken(nextToken)
        conversations = newChatSession(nextUrl, nextToken, adoptLegacyDrafts = !clearSavedDrafts)
        selectedChat = null
        authorShortcut = null
        chatDistillation = null
        todoDirectory = false
        discardBotEditor = false
        navState.resetToHome()
        sessionEpoch++
    }

    fun purgeAccountLocalResiduals(previousUrl: String, previousUsername: String, previousToken: String) {
        purgeDiskMiniAppCaches(previousUrl, previousToken)
        purgeAccountPendingStores(context.noBackupFilesDir, previousUrl, previousUsername, previousToken)
        notifications.clearIdentity(previousUrl, previousUsername)
    }

    val latestActivateSession by rememberUpdatedState(::activateSessionState)
    val latestClearSession by rememberUpdatedState(::clearActiveSessionState)
    val latestPurgeAccountData by rememberUpdatedState(::purgeAccountLocalResiduals)

    val auth = remember(connection, authClient, health) {
        AuthController(
            connection = connection,
            service = ClientAuthService(authClient),
            checkHealth = { targetUrl -> health.check(overrideBaseUrl = targetUrl) },
            onActivateSession = { url, tok, clearDrafts -> latestActivateSession(url, tok, clearDrafts) },
            onClearSession = { prevUrl, prevTok -> latestClearSession(prevUrl, prevTok) },
            onPurgeAccountLocalData = { url, user, tok -> latestPurgeAccountData(url, user, tok) },
        )
    }

    SideEffect {
        onUnauthorizedRef = { failedToken -> auth.handleApiUnauthorized(failedToken) }
    }

    // Verify restored account session via GET /api/auth/me on startup.
    LaunchedEffect(auth) {
        when (auth.phase) {
            SessionPhase.RESTORING -> auth.restoreSession()
            SessionPhase.AUTHENTICATED -> {
                if (auth.token.isNotBlank()) {
                    activeServerUrl = auth.serverUrl
                    activeToken = auth.token
                    bots.setToken(auth.token)
                    tasks.setToken(auth.token)
                    todo.setToken(auth.token)
                }
            }
            SessionPhase.UNAUTHENTICATED, SessionPhase.OFFLINE_RECOVERY -> {
                activeToken = ""
                bots.resetSession("")
                tasks.resetSession("")
                todo.setToken("")
            }
        }
    }

    // Keep TodoState, TaskSchedulesState, and ScheduleNotificationsController bound to the active session.
    LaunchedEffect(todo, activeToken, auth.phase) {
        todo.setToken(if (auth.phase == SessionPhase.AUTHENTICATED) activeToken else "")
    }
    LaunchedEffect(auth.phase, auth.authMode, auth.serverUrl, auth.username, auth.token) {
        if (auth.canManageFamilyAccount) {
            schedules.setSession(auth.serverUrl, auth.username, auth.token, auth.authMode)
            notifications.bindSession(auth.serverUrl, auth.username, auth.token, auth.authMode)
            gmail.bindSession(auth.serverUrl, auth.username, auth.token, auth.authMode)
        } else {
            schedules.resetSession()
            notifications.bindSession("", "", "", AuthMode.NONE)
            gmail.resetSession()
        }
    }

    // Safely route notification taps ONLY for the authenticated matching family account (never bypasses auth).
    LaunchedEffect(notificationRoute, auth.phase, auth.authMode, auth.serverUrl, auth.username) {
        val route = notificationRoute ?: return@LaunchedEffect
        when (auth.phase) {
            SessionPhase.UNAUTHENTICATED -> onConsumeNotificationRoute()
            SessionPhase.RESTORING, SessionPhase.OFFLINE_RECOVERY -> Unit
            SessionPhase.AUTHENTICATED -> {
                if (auth.canManageFamilyAccount &&
                    notificationOwnerKey(auth.serverUrl, auth.username) == route.ownerKey
                ) {
                    navState.selectTab(NavTab.TASKS)
                    route.botId?.let { botId ->
                        tasks.selectBot(botId)
                        schedules.selectBot(botId)
                    }
                    sessionScope.launch { tasks.refresh() }
                    if (schedules.selectedBotId != null) {
                        sessionScope.launch { schedules.refresh() }
                    }
                }
                onConsumeNotificationRoute()
            }
        }
    }

    DisposableEffect(http) {
        onDispose { http.close() }
    }

    var recoveryMiniAppsOpen by remember { mutableStateOf(false) }
    val recoveryScope = auth.offlineRecoveryScope
    LaunchedEffect(auth.phase, recoveryScope) {
        if (auth.phase != SessionPhase.OFFLINE_RECOVERY || recoveryScope == null) {
            recoveryMiniAppsOpen = false
        }
    }

    if (auth.phase != SessionPhase.AUTHENTICATED) {
        val recoveryInventory = remember(context, recoveryScope, recoveryMiniAppsOpen) {
            inspectOfflineRecoveryMiniApps(context.noBackupFilesDir, recoveryScope)
        }
        val canOpenOfflineMiniApps = recoveryScope != null && recoveryInventory.hasAnyApp
        LaunchedEffect(canOpenOfflineMiniApps) {
            if (!canOpenOfflineMiniApps) recoveryMiniAppsOpen = false
        }
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                if (recoveryMiniAppsOpen && recoveryScope != null && recoveryInventory.hasAnyApp) {
                    OfflineRecoveryMiniAppsScreen(
                        scope = recoveryScope,
                        onBackToRecovery = { recoveryMiniAppsOpen = false },
                    )
                } else {
                    Column(Modifier.fillMaxSize()) {
                        if (incomingShare != null) {
                            Surface(
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        "收到系统分享材料，请先登录后选择目标角色确认发送。",
                                        Modifier.weight(1f),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    )
                                    TextButton(onClick = onConsumeIncomingShare) { Text("取消分享") }
                                }
                            }
                        }
                        Box(Modifier.weight(1f)) {
                            AuthGateScreen(
                                auth = auth,
                                theme = theme,
                                onSubmitAuth = { scope.launch { auth.submitAuth() } },
                                onCheckHealth = { scope.launch { auth.checkServerHealth(auth.serverUrlInput) } },
                                onApplyDevToken = { auth.applyDevToken() },
                                onRetryRestore = {
                                    recoveryMiniAppsOpen = false
                                    scope.launch { auth.restoreSession() }
                                },
                                onSwitchFromRecovery = {
                                    recoveryMiniAppsOpen = false
                                    auth.switchAccountFromRecovery()
                                },
                                canOpenOfflineMiniApps = canOpenOfflineMiniApps,
                                onOpenOfflineMiniApps = {
                                    if (canOpenOfflineMiniApps) recoveryMiniAppsOpen = true
                                },
                            )
                        }
                    }
                }
            }
        }
        return
    }

    val todoBack = navState.currentTab == NavTab.MINIAPPS && todoDirectory
    val generatedVisible = authorShortcut != null || navState.currentTab == NavTab.MINIAPPS && !todoDirectory
    fun closeEditor() {
        if (bots.busy) return
        if (bots.dirty || bots.pendingCreate != null) discardBotEditor = true else bots.discardEditor()
    }

    BackHandler(enabled = materialPreview != null || bots.editing || navState.canHandleBack() || todoBack) {
        if (materialPreview != null) {
            if (materialPreview?.sending != true) closeMaterialPreview()
        } else if (bots.editing) closeEditor()
        else if (todoBack) {
            if (todo.viewing) todo.close() else todoDirectory = false
        } else navState.handleBackPressed()
    }

    LaunchedEffect(sessionEpoch, activeServerUrl, activeToken, navState.currentTab) {
        if (!bots.loaded && activeToken.isNotBlank() && activeServerUrl.isNotBlank() &&
            (navState.currentTab == NavTab.CHAT || navState.currentTab == NavTab.TASKS ||
                navState.currentTab == NavTab.MINIAPPS)
        ) {
            bots.refresh()
        }
    }
    LaunchedEffect(sessionEpoch, conversations, bots.bots.map { it.id }, navState.currentTab, navState.chatScreen, bots.editing) {
        if (navState.currentTab != NavTab.CHAT || navState.chatScreen != ChatScreen.LIST ||
            conversations.token.isBlank() || bots.editing
        ) return@LaunchedEffect
        val session = conversations
        bots.bots.chunked(4).forEach { group ->
            coroutineScope {
                group.forEach { bot ->
                    launch {
                        val current = session.forBot(bot.id)
                        if (!current.historyLoaded && !current.busy) {
                            current.refreshHistory(onUnauthorized = { handleUnauthorized(session.token) }) {
                                chat.loadHistory(session.token, bot.id, sessionId = current.sessionId, limit = 50)
                            }
                        }
                    }
                }
            }
        }
    }

    fun refreshPreviewSessions(botId: String, token: String) {
        if (token.isBlank() || botId.isBlank()) return
        val frozen = freezeRouteTarget(botId, bots.bots, bots.models)
        materialPreview = materialPreview?.copy(
            targetBotId = botId,
            targetSessionId = conversations.activeSessionId(botId),
            sessions = conversations.sessionsForBot(botId),
            loadingSessions = true,
            frozenTarget = frozen,
            pendingSendSlot = null,
            serverModelChanged = false,
            sendError = null,
            showRefreshBotsAction = false,
        )
        sessionScope.launch {
            try {
                val loaded = chat.listSessions(token, botId)
                currentCoroutineContext().ensureActive()
                conversations.setSessions(botId, loaded)
                val current = materialPreview
                if (current != null && current.targetBotId == botId) {
                    val chosenSession = current.targetSessionId.takeIf { id -> loaded.any { it.id == id } }
                        ?: conversations.activeSessionId(botId)
                    materialPreview = current.copy(
                        sessions = loaded,
                        targetSessionId = chosenSession,
                        loadingSessions = false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if ((e as? ChatException)?.let { it.statusCode == 401 || it.code == "unauthorized" } == true) {
                    closeMaterialPreview()
                    handleUnauthorized(token)
                } else {
                    materialPreview = materialPreview?.takeIf { it.targetBotId == botId }?.copy(loadingSessions = false)
                }
            }
        }
    }

    fun startMaterialPreview(
        sourceLabel: String,
        prepare: suspend () -> MaterialPrepareResult<StagedMaterial>,
    ) {
        val tok = activeToken
        if (tok.isBlank() || auth.phase != SessionPhase.AUTHENTICATED) return
        closeMaterialPreview()
        val initialBot = selectedChat?.takeIf { id -> bots.bots.any { it.id == id } }
            ?: bots.bots.firstOrNull()?.id
            ?: DEFAULT_BOT_ID
        val initialSession = conversations.activeSessionId(initialBot)
        materialPreview = MaterialPreviewUiState(
            sourceLabel = sourceLabel,
            preparing = true,
            targetBotId = initialBot,
            targetSessionId = initialSession,
            sessions = conversations.sessionsForBot(initialBot),
        )
        materialPreviewJob = sessionScope.launch {
            if (!bots.loaded) bots.refresh()
            if (!bots.modelsLoaded) bots.refreshModels()
            val prepared = withContext(Dispatchers.IO) { prepare() }
            currentCoroutineContext().ensureActive()
            val resolvedBot = materialPreview?.targetBotId?.takeIf { id -> bots.bots.any { it.id == id } }
                ?: bots.bots.firstOrNull()?.id
                ?: DEFAULT_BOT_ID
            val resolvedSession = conversations.activeSessionId(resolvedBot)
            val frozen = freezeRouteTarget(resolvedBot, bots.bots, bots.models)
            when (prepared) {
                is MaterialPrepareResult.Ready -> {
                    materialPreview = (materialPreview ?: MaterialPreviewUiState()).copy(
                        preparing = false,
                        prepareError = null,
                        staged = prepared.value,
                        targetBotId = resolvedBot,
                        targetSessionId = resolvedSession,
                        sessions = conversations.sessionsForBot(resolvedBot),
                        frozenTarget = frozen,
                        pendingSendSlot = null,
                        serverModelChanged = false,
                    )
                    refreshPreviewSessions(resolvedBot, tok)
                }
                is MaterialPrepareResult.Error -> {
                    materialPreview = (materialPreview ?: MaterialPreviewUiState()).copy(
                        preparing = false,
                        prepareError = prepared.message,
                        staged = null,
                        frozenTarget = null,
                        pendingSendSlot = null,
                    )
                }
            }
        }
    }

    fun switchPreviewPdfPage(pageIndex: Int) {
        val current = materialPreview ?: return
        val pdf = current.staged as? StagedMaterial.Pdf ?: return
        if (current.switchingPdfPage || current.sending || pageIndex == pdf.selectedPageIndex) return
        materialPreview = current.copy(switchingPdfPage = true, sendError = null)
        sessionScope.launch {
            val rendered = withContext(Dispatchers.IO) {
                AndroidMaterialProcessor.renderPdfPage(pdf.tempFile, pageIndex)
            }
            currentCoroutineContext().ensureActive()
            val live = materialPreview ?: return@launch
            val livePdf = live.staged as? StagedMaterial.Pdf ?: return@launch
            when (rendered) {
                is MaterialPrepareResult.Ready -> {
                    materialPreview = live.copy(
                        staged = livePdf.copy(selectedPageIndex = pageIndex, renderedPage = rendered.value),
                        switchingPdfPage = false,
                        sendError = null,
                    )
                }
                is MaterialPrepareResult.Error -> {
                    materialPreview = live.copy(
                        switchingPdfPage = false,
                        sendError = rendered.message,
                    )
                }
            }
        }
    }

    fun confirmSendMaterial() {
        val current = materialPreview ?: return
        val staged = current.staged ?: return
        val tok = activeToken
        if (tok.isBlank() || auth.phase != SessionPhase.AUTHENTICATED || current.sending || current.switchingPdfPage) return
        val frozen = current.frozenTarget
        val targetBotName = frozen?.botName
            ?: bots.bots.firstOrNull { it.id == current.targetBotId }?.name
            ?: current.targetBotId
        val routeBlock = evaluateRouteGate(
            frozen = frozen,
            bots = bots.bots,
            models = bots.models,
            requiresVision = staged.isVisual,
            serverModelChanged = current.serverModelChanged,
        )
        if (routeBlock != RouteBlockReason.NONE || frozen == null) {
            materialPreview = current.copy(
                pendingSendSlot = null,
                sendError = routeBlockUserMessage(routeBlock, frozen, targetBotName),
                showRefreshBotsAction = routeBlock != RouteBlockReason.VISION_UNSUPPORTED,
            )
            return
        }
        // Preserve the originally confirmed retry slot (messageId + modelId + destinationId);
        // never overwrite it with live catalog values on click/retry.
        val slot = current.pendingSendSlot ?: MaterialSendSlot(
            messageId = UUID.randomUUID().toString(),
            prompt = current.prompt,
            botId = frozen.botId,
            sessionId = current.targetSessionId.ifBlank { DEFAULT_SESSION_ID },
            modelId = frozen.modelId,
            destinationId = frozen.destinationId,
        )
        if (slot.destinationId.isBlank() || slot.destinationId != frozen.destinationId || slot.modelId != frozen.modelId) {
            materialPreview = current.copy(
                pendingSendSlot = null,
                sendError = routeBlockUserMessage(RouteBlockReason.ROUTE_CHANGED, frozen, targetBotName),
                showRefreshBotsAction = true,
            )
            return
        }
        materialPreview = current.copy(
            pendingSendSlot = slot,
            sending = true,
            sendError = null,
            showRefreshBotsAction = false,
        )
        val chatOwner = conversations
        val ownerEpoch = sessionEpoch
        sessionScope.launch {
            try {
                val chatMaterial = staged.toChatMaterial(slot.modelId, slot.destinationId)
                val receipt = chat.send(
                    token = tok,
                    id = slot.messageId,
                    content = slot.prompt,
                    botId = slot.botId,
                    sessionId = slot.sessionId,
                    material = chatMaterial,
                )
                currentCoroutineContext().ensureActive()
                if (conversations !== chatOwner || sessionEpoch != ownerEpoch) {
                    closeMaterialPreview()
                    return@launch
                }
                val targetState = chatOwner.forSession(slot.botId, slot.sessionId)
                targetState.update(receipt)
                closeMaterialPreview()
                chatOwner.selectSession(slot.botId, slot.sessionId)
                selectedChat = slot.botId
                authorShortcut = null
                todoDirectory = false
                navState.selectTab(NavTab.CHAT)
                navState.openChatDetail()
                if (receipt.replyStatus.isEmpty()) {
                    val runId = targetState.startStreaming(receipt.id)
                    val replyJob = sessionScope.launch {
                        try {
                            val reply = chat.replyStream(
                                token = tok,
                                messageId = receipt.id,
                                retry = false,
                                botId = slot.botId,
                                runId = runId,
                                sessionId = slot.sessionId,
                            ) { delta ->
                                targetState.appendDelta(receipt.id, delta, runId)
                            }
                            currentCoroutineContext().ensureActive()
                            targetState.acceptReply(reply)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            val unauth = (e as? ChatException)?.let { it.statusCode == 401 || it.code == "unauthorized" } == true
                            if (unauth) {
                                handleUnauthorized(tok)
                            } else {
                                targetState.error = (e as? ChatException)?.let {
                                    workflowChatErrorMessage(it, "材料已发送，回复未确认；请刷新历史")
                                } ?: "材料已发送，回复未确认；请刷新历史"
                                runCatching { targetState.reload(chat, tok, limit = 50) }
                            }
                        } finally {
                            targetState.finishStreaming(runId)
                        }
                    }
                    targetState.bindReplyJob(runId, replyJob)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (conversations !== chatOwner || sessionEpoch != ownerEpoch) {
                    closeMaterialPreview()
                    return@launch
                }
                val apiError = e as? ChatException
                val unauth = apiError?.let { it.statusCode == 401 || it.code == "unauthorized" } == true
                if (unauth) {
                    closeMaterialPreview()
                    handleUnauthorized(tok)
                    return@launch
                }
                val code = apiError?.code
                val isModelChanged = code == "material_model_changed"
                val definitiveReject = code in setOf(
                    "material_model_changed",
                    "model_unavailable",
                    "vision_not_supported",
                    "invalid_material",
                    "source_not_found",
                    "bot_not_found",
                    "session_not_found",
                    "model_not_configured",
                )
                val message = if (apiError != null) {
                    workflowChatErrorMessage(apiError, "发送材料失败，请重试。")
                } else {
                    "发送材料未确认（未自动重试）。点击重试将沿用原确认编号与已锁定路由。"
                }
                val needsRefresh = code in setOf("material_model_changed", "model_unavailable", "vision_not_supported")
                materialPreview = materialPreview?.copy(
                    sending = false,
                    pendingSendSlot = if (definitiveReject) null else slot,
                    serverModelChanged = isModelChanged,
                    sendError = message,
                    showRefreshBotsAction = needsRefresh,
                )
            }
        }
    }

    LaunchedEffect(auth.phase, incomingShare?.id) {
        val req = incomingShare ?: return@LaunchedEffect
        if (auth.phase != SessionPhase.AUTHENTICATED) return@LaunchedEffect
        onConsumeIncomingShare()
        startMaterialPreview("系统分享") {
            val uri = req.streamUri
            if (uri != null) {
                AndroidMaterialProcessor.prepareFromUri(context, uri, req.mimeType)
            } else {
                AndroidMaterialProcessor.prepareFromSharedText(req.subject, req.text.orEmpty())
            }
        }
    }

    if (discardBotEditor) {
        AlertDialog(
            onDismissRequest = { discardBotEditor = false },
            title = { Text("放弃角色编辑？") },
            text = {
                Text(
                    if (bots.pendingCreate != null) "创建可能已在后台完成；放弃后请刷新列表核对，不要重复创建。"
                    else "尚未保存的角色草稿将丢失。",
                )
            },
            dismissButton = { TextButton(onClick = { discardBotEditor = false }) { Text("继续编辑") } },
            confirmButton = {
                TextButton(
                    onClick = {
                        discardBotEditor = false
                        bots.discardEditor()
                    },
                ) { Text("确认放弃") }
            },
        )
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        val activePreview = materialPreview
        if (activePreview != null) {
            Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                MaterialPreviewScreen(
                    ui = activePreview,
                    botsState = bots,
                    onSelectBot = { botId -> refreshPreviewSessions(botId, activeToken) },
                    onSelectSession = { sessId ->
                        materialPreview = materialPreview?.copy(targetSessionId = sessId, sendError = null)
                    },
                    onSelectPdfPage = ::switchPreviewPdfPage,
                    onPromptChange = { text ->
                        materialPreview = materialPreview?.copy(prompt = text, sendError = null)
                    },
                    onRefreshBots = {
                        sessionScope.launch {
                            bots.refresh()
                            bots.refreshModels()
                            materialPreview?.let { live ->
                                val refreshedFrozen = freezeRouteTarget(live.targetBotId, bots.bots, bots.models)
                                materialPreview = live.copy(
                                    frozenTarget = refreshedFrozen,
                                    pendingSendSlot = null,
                                    serverModelChanged = false,
                                    sendError = null,
                                    showRefreshBotsAction = false,
                                )
                            }
                        }
                    },
                    onAbandonRetrySlot = {
                        materialPreview = materialPreview?.copy(
                            pendingSendSlot = null,
                            sendError = null,
                        )
                    },
                    onConfirmSend = ::confirmSendMaterial,
                    onCancel = ::closeMaterialPreview,
                )
            }
        } else Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Box(Modifier.weight(1f)) {
                if (generatedVisible) {
                    GeneratedCenter(
                        state = generated,
                        bots = bots.bots,
                        scope = sessionScope,
                        author = authorShortcut,
                        chatContext = if (authorShortcut != null) chatDistillation else null,
                        onTodo = if (authorShortcut == null) ({ todoDirectory = true }) else null,
                        onBack = {
                            if (generated.route == GeneratedRoute.Center && authorShortcut != null) {
                                authorShortcut = null
                                chatDistillation = null
                            } else {
                                generated.back()
                            }
                        },
                    )
                } else when (navState.currentTab) {
                    NavTab.CHAT -> {
                        val bot = bots.bots.firstOrNull { it.id == selectedChat }
                        when {
                            bots.editing -> BotEditorScreen(
                                bots,
                                onBack = ::closeEditor,
                                onSave = { sessionScope.launch { bots.save() } },
                                onRefreshConflict = { sessionScope.launch { bots.refreshConflict() } },
                                onRefreshModels = { sessionScope.launch { bots.refreshModels() } },
                                onDelete = {
                                    sessionScope.launch {
                                        val deletedId = bots.deleteEditing()
                                        if (deletedId != null) {
                                            runCatching { conversations.removeBot(deletedId) }.onFailure {
                                                android.widget.Toast.makeText(context, "角色已删除，本机记录清理失败。", android.widget.Toast.LENGTH_LONG).show()
                                            }
                                            if (selectedChat == deletedId) {
                                                selectedChat = null
                                                navState.backToList()
                                            }
                                        }
                                    }
                                },
                            )
                            navState.chatScreen == ChatScreen.DETAIL && bot != null -> {
                                val activeSessionId = conversations.activeSessionId(bot.id)
                                val activeSessionTitle = conversations.sessionsForBot(bot.id)
                                    .firstOrNull { it.id == activeSessionId }?.title
                                    ?: if (activeSessionId == local.abu.data.DEFAULT_SESSION_ID) "默认对话" else "对话"
                                val chatOwner = conversations
                                val chatToken = chatOwner.token
                                val activeChatState = conversations.forSession(bot.id, activeSessionId)
                                fun currentSessionDistillation(): ChatDistillationContext =
                                    extractChatDistillationContext(
                                        token = conversations.token,
                                        botId = bot.id,
                                        botName = bot.name,
                                        sessionId = activeSessionId,
                                        sessionTitle = activeSessionTitle,
                                        messages = activeChatState.messages,
                                        activeStreamingMessageId = activeChatState.replyActivity,
                                    )
                                key(sessionEpoch, conversations, bot.id, activeSessionId) {
                                    ChatDetailScreen(
                                        client = chat,
                                        scheduleClient = scheduleClient,
                                        token = chatToken,
                                        session = conversations,
                                        state = activeChatState,
                                        navState = navState,
                                        bot = bot,
                                        bots = bots.bots,
                                        botsState = bots,
                                        scope = sessionScope,
                                        familyAccountEnabled = auth.canManageFamilyAccount,
                                        notificationsEnabled = notifications.enabled,
                                        notificationsSystemAllowed = notifications.systemAllowed,
                                        onEditBot = { bots.startEdit(bot.id) },
                                        onRefreshBots = {
                                            bots.refresh()
                                            bots.refreshModels()
                                        },
                                        onOpenTasksForBot = { targetBotId ->
                                            navState.selectTab(NavTab.TASKS)
                                            tasks.selectBot(targetBotId)
                                            schedules.selectBot(targetBotId)
                                            sessionScope.launch { tasks.refresh() }
                                            if (schedules.familyAccountEnabled) {
                                                sessionScope.launch { schedules.refresh() }
                                            }
                                        },
                                        onPlanChanged = {
                                            if (schedules.familyAccountEnabled && schedules.selectedBotId == bot.id) {
                                                sessionScope.launch { schedules.refresh() }
                                            }
                                        },
                                        onOpenMaterialUri = { uri, mimeHint ->
                                            startMaterialPreview("本地附件") {
                                                AndroidMaterialProcessor.prepareFromUri(context, uri, mimeHint)
                                            }
                                        },
                                        onUnauthorized = { if (conversations === chatOwner) handleUnauthorized(chatToken) },
                                        onDistillMiniApp = { focusedMessageId ->
                                            val ctx = currentSessionDistillation()
                                            chatDistillation = ctx
                                            authorShortcut = bot
                                            generated.start(
                                                GenerationAction.NEW,
                                                bot.id,
                                                chatContext = ctx,
                                                focusedMessageId = focusedMessageId,
                                            )
                                        },
                                    ) {
                                        chatDistillation = currentSessionDistillation()
                                        generated.center()
                                        authorShortcut = bot
                                    }
                                }
                            }
                            else -> ConversationListScreen(
                                navState,
                                bots,
                                conversations,
                                onRefresh = { sessionScope.launch { bots.refresh() } },
                                onChat = { id -> selectedChat = id; navState.openChatDetail() },
                            )
                        }
                    }
                    NavTab.TASKS -> {
                        TasksScreen(
                            state = tasks,
                            schedules = schedules,
                            notifications = notifications,
                            bots = bots.bots,
                            onRefresh = {
                                sessionScope.launch { tasks.refresh() }
                                if (schedules.familyAccountEnabled && schedules.selectedBotId != null) {
                                    sessionScope.launch { schedules.refresh() }
                                }
                                if (notifications.familyAccountEnabled) {
                                    notifications.refreshLocalStatus()
                                }
                            },
                            onSelectBot = { botId ->
                                val tasksChanged = tasks.selectBot(botId)
                                val schedulesChanged = schedules.selectBot(botId)
                                if (tasksChanged) {
                                    sessionScope.launch { tasks.refresh() }
                                }
                                if (schedulesChanged && schedules.familyAccountEnabled && botId != null) {
                                    sessionScope.launch { schedules.refresh() }
                                }
                            },
                            onLoadOlder = { sessionScope.launch { tasks.loadOlder() } },
                            onSubmit = { botId -> sessionScope.launch { tasks.submit(botId) } },
                            onRerun = { id -> sessionScope.launch { tasks.rerun(id) } },
                            onCancel = { id -> sessionScope.launch { tasks.cancel(id) } },
                            onSubmitPlan = { onCreated ->
                                sessionScope.launch {
                                    if (schedules.submitCreate()) onCreated()
                                }
                            },
                            onTogglePlanPaused = { plan, paused ->
                                sessionScope.launch { schedules.setPaused(plan, paused) }
                            },
                            onDeletePlan = { plan ->
                                sessionScope.launch { schedules.deletePlan(plan) }
                            },
                            onLoadPlanHistory = { refresh ->
                                sessionScope.launch { schedules.loadHistory(refresh = refresh) }
                            },
                            onLoadOlderPlanHistory = {
                                sessionScope.launch { schedules.loadOlderHistory() }
                            },
                            onEnableNotifications = {
                                scope.launch { notifications.enableNotifications() }
                            },
                            onDisableNotifications = {
                                notifications.disableNotifications()
                            },
                        )
                    }
                    NavTab.MINIAPPS -> {
                        MiniappsScreen(state = todo, scope = sessionScope, onDirectoryBack = { todoDirectory = false })
                    }
                    NavTab.SETTINGS -> {
                        SettingsScreen(
                            auth = auth,
                            gmail = gmail,
                            onCheckHealth = { scope.launch { auth.checkServerHealth(auth.serverUrl) } },
                            onLogout = { scope.launch { auth.logout() } },
                            onApplyDevToken = { auth.applyDevToken() },
                            onLoadSessions = { scope.launch { auth.loadSessions() } },
                            onSubmitChangePassword = { scope.launch { auth.submitChangePassword() } },
                            onRevokeSession = { session -> scope.launch { auth.revokeSession(session) } },
                            onSubmitDeleteAccount = { scope.launch { auth.submitDeleteAccount() } },
                            onRefreshGmailStatus = { sessionScope.launch { gmail.refreshStatus() } },
                            onStartGmailConnect = { sessionScope.launch { gmail.startConnect() } },
                            onConfirmGmailConnect = { sessionScope.launch { gmail.confirmConnect() } },
                            onCancelGmailConnect = { sessionScope.launch { gmail.cancelConnect() } },
                            onLoadGmailInbox = { sessionScope.launch { gmail.loadInbox() } },
                            onLoadMoreGmailInbox = { sessionScope.launch { gmail.loadMoreInbox() } },
                            onOpenGmailMessage = { id -> sessionScope.launch { gmail.openMessage(id) } },
                            onDisconnectGmail = { sessionScope.launch { gmail.disconnect() } },
                            theme = theme,
                        )
                    }
                }
            }
            if (!bots.editing && authorShortcut == null &&
                (navState.currentTab != NavTab.MINIAPPS || !todoDirectory && generated.route == GeneratedRoute.Center) &&
                navState.showsBottomBar(todo.viewing)
            ) {
                AbuBottomBar(navState.currentTab, navState::selectTab)
            }
        }
    }
}
