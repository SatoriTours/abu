package local.abu.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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
import local.abu.R
import local.abu.data.AppsClient
import local.abu.data.AuthClient
import local.abu.data.Bot
import local.abu.data.BotsClient
import local.abu.data.BrowserClient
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
import local.abu.ui.model.AccountScopedDraftStorage
import local.abu.ui.model.AndroidMaterialProcessor
import local.abu.ui.model.AuthController
import local.abu.ui.model.BotsState
import local.abu.ui.model.BrowserState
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
import local.abu.ui.model.SavedConnection
import local.abu.ui.model.SavedConnections
import local.abu.ui.model.SessionPhase
import local.abu.ui.model.accountKeyOf
import local.abu.ui.model.activeSavedConnection
import local.abu.ui.model.InMemorySavedConnectionsStorage
import local.abu.ui.model.ConnectionModelCatalog
import local.abu.ui.model.ConnectionModelChoice
import local.abu.ui.model.ConnectionModelPreferences
import local.abu.ui.model.InMemoryConnectionModelStorage
import local.abu.ui.model.InMemoryMiniappUsageStorage
import local.abu.ui.model.connectionModelChoiceLabel
import local.abu.ui.model.modelSettingsConnection
import local.abu.ui.model.ModelConfigEditor
import local.abu.data.ModelConfigClient
import local.abu.data.normalizeServerBaseUrl
import local.abu.ui.model.effectiveSessionModelId
import local.abu.ui.model.sessionSeed
import local.abu.ui.model.buildProductionMiniappLauncher
import local.abu.ui.model.MiniappUsage
import local.abu.ui.model.NO_MINIAPP_ID
import local.abu.ui.model.TODO_MINIAPP_ID
import local.abu.ui.model.MiniappUsageStorage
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
import local.abu.ui.navigation.SidePage
import local.abu.ui.theme.ThemePreference
import local.abu.update.AbuUpdater
import local.abu.update.UpdatePhase
import java.util.UUID

@Composable
internal fun AbuApp(
    theme: ThemePreference,
    connection: ConnectionPreference = remember {
        ConnectionPreference(InMemoryConnectionStorage(), allowCleartext = BuildConfig.DEBUG)
    },
    drafts: DraftStorage = remember { InMemoryDraftStorage() },
    miniappUsageStorage: MiniappUsageStorage = remember { InMemoryMiniappUsageStorage() },
    connectionModels: ConnectionModelPreferences = remember {
        ConnectionModelPreferences(InMemoryConnectionModelStorage())
    },
    savedConnections: SavedConnections = remember(connection) {
        SavedConnections(
            storage = InMemorySavedConnectionsStorage(),
            initialActive = activeSavedConnection(connection),
        )
    },
    notificationRoute: NotificationRoute? = null,
    onConsumeNotificationRoute: () -> Unit = {},
    incomingShare: IncomingShareRequest? = null,
    onConsumeIncomingShare: () -> Unit = {},
) {
    val navState = remember { AppNavigationState() }
    val scope = rememberCoroutineScope()
    val http = remember { createHealthHttpClient() }
    val context = LocalContext.current.applicationContext

    val updater = remember(context, scope) { AbuUpdater.create(context, scope) }
    val updateState by updater.state.collectAsState()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val updateRelease = (updateState.phase as? UpdatePhase.Available)?.release
    var updatePageOpen by remember { mutableStateOf(false) }
    var announcedUpdate by remember { mutableStateOf<Pair<String, Long>?>(null) }
    var showUpdateNotice by remember { mutableStateOf(false) }
    LaunchedEffect(lifecycle) {
        if (!updateState.supported) return@LaunchedEffect
        if (lifecycle == Lifecycle.State.RESUMED) {
            updater.refreshInstalled()
            updater.onAppForeground()
        } else updater.onAppBackground()
    }
    LaunchedEffect(updateRelease, lifecycle) {
        if (lifecycle == Lifecycle.State.RESUMED && updateRelease != null) {
            val key = updateRelease.channel.key to updateRelease.versionCode
            if (announcedUpdate != key) {
                announcedUpdate = key
                showUpdateNotice = !updatePageOpen
            }
        }
        if (showUpdateNotice) {
            kotlinx.coroutines.delay(8_000)
            showUpdateNotice = false
        }
    }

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
    val groupsClient = remember(sessionEpoch, activeServerUrl, activeToken) {
        if (activeToken.isNotEmpty() && connection.authMode == AuthMode.ACCOUNT) {
            runCatching { local.abu.data.GroupsClient(http, activeServerUrl, local.abu.BuildConfig.DEBUG) }.getOrNull()
        } else null
    }
    var groupsOpen by remember(sessionEpoch, groupsClient) { mutableStateOf(false) }
    var groupSeed by remember(sessionEpoch, groupsClient) { mutableStateOf<Bot?>(null) }
    var initialGroup by remember(sessionEpoch, groupsClient) { mutableStateOf("") }
    var groupNoticeNavigation by remember { mutableIntStateOf(0) }
    var groupRows by remember(sessionEpoch, groupsClient) { mutableStateOf(emptyList<local.abu.data.GroupItem>()) }

    val tasks = remember(http) {
        val client = TaskClient(http, baseUrl)
        TasksState(
            loadTasks = { token, botId, before ->
                if (botId == null) client.listAllPage(token, before)
                else client.listPage(token, botId, before)
            },
            createTask = { token, id, text, botId -> client.create(token, id, text, botId) },
            cancelTask = { token, id, botId -> client.cancel(token, id, botId) },
            loadScopedTasks = { token, botId, sessionId, legacy, before ->
                client.listPage(token, botId, before, sessionId, legacy)
            },
            createTaskScoped = { token, id, text, botId, sessionId ->
                client.create(token, id, text, botId, sessionId)
            },
            onUnauthorized = handleUnauthorized,
            findTask = client::detail,
        )
    }
    val browserClient = remember(http) { BrowserClient(http, baseUrl) }
    val browser = remember(sessionEpoch, activeServerUrl, activeToken, browserClient) {
        BrowserState(browserClient)
    }
    var lookupTurn by remember(browser) { mutableStateOf<local.abu.data.ChatMessage?>(null) }
    val scheduleClient = remember(http) { TaskScheduleClient(http, baseUrl) }
    val schedules = remember(scheduleClient) {
        TaskSchedulesState(
            listPlans = scheduleClient::list,
            listPlansScoped = { token, botId, sessionId, legacy ->
                scheduleClient.list(token, botId, sessionId, legacy)
            },
            loadPlanHistoryScoped = { token, botId, sessionId, before, legacy ->
                scheduleClient.history(token, botId, before, sessionId, legacy)
            },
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

    val generatedClient = remember(http, activeServerUrl) {
        val server = activeServerUrl
        GeneratedAppsClient(http) { server }
    }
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
            repairStore = PendingSendStore(context.noBackupFilesDir.resolve("generated-repair-pending"),
                activeServerUrl, if (connection.authMode == AuthMode.ACCOUNT) connection.username else "", activeToken),
        )
    }
    DisposableEffect(generated) { onDispose { generated.retire() } }

    var authorShortcut by remember(sessionEpoch) { mutableStateOf<Bot?>(null) }
    var chatDistillation by remember(sessionEpoch) { mutableStateOf<ChatDistillationContext?>(null) }
    var focusedHistory by remember(sessionEpoch) { mutableStateOf<local.abu.data.ChatMessage?>(null) }
    var todoDirectory by remember(sessionEpoch) { mutableStateOf(false) }
    val activeAccountKey = savedConnections.activeKey ?: accountKeyOf(activeServerUrl, connection.username, connection.authMode)
    val miniAppUsage = remember(sessionEpoch, activeAccountKey, miniappUsageStorage) {
        MiniappUsage(miniappUsageStorage, activeAccountKey)
    }
    fun modelChoice(target: SavedConnection): ConnectionModelChoice =
        connectionModels.choice(
            target.accountKey,
            allowLegacyMigration = !savedConnections.hasAmbiguousLegacyKey(target),
        )

    fun currentModelChoice() = activeSavedConnection(connection)?.let(::modelChoice) ?: ConnectionModelChoice()

    fun openInstalledMiniApp(id: String): Boolean {
        scope.launch {
            buildProductionMiniappLauncher(
                generated = generated,
                showDirectory = { runCatching { generated.center() } },
            ).open(id) { miniAppUsage.remember(NO_MINIAPP_ID) }
        }
        return true
    }

    val sessionScope = remember(sessionEpoch, scope) {
        CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    }
    DisposableEffect(sessionScope) { onDispose { sessionScope.cancel() } }

    fun openTodoMiniapp() {
        todoDirectory = true
        if (todo.viewing) {
            miniAppUsage.remember(TODO_MINIAPP_ID)
        } else {
            // Claim the opening state before the directory can launch its own catalog refresh.
            sessionScope.launch(start = CoroutineStart.UNDISPATCHED) { todo.open() }
        }
    }

    // The mini-apps tab opens the actual installed tool this member used last. Missing or
    // unauthorised tools fall back to the directory instead of guessing a category.
    LaunchedEffect(navState.currentTab, sessionEpoch, miniAppUsage.lastToolId) {
        if (navState.currentTab == NavTab.MINIAPPS && authorShortcut == null) {
            when (val id = miniAppUsage.lastToolId) {
                TODO_MINIAPP_ID -> openTodoMiniapp()
                NO_MINIAPP_ID -> todoDirectory = false
                else -> {
                    todoDirectory = false
                    openInstalledMiniApp(id)
                }
            }
        }
    }
    LaunchedEffect(generated.route, todo.viewing) {
        // A generated draft preview is not installed yet. Remembering its app id here
        // makes the mini-app tab launcher immediately try to reopen it as an installed
        // app, which sends the generated route back to the center and destroys the
        // preview WebView. Only persist usage for published/installed views.
        (generated.route as? GeneratedRoute.View)
            ?.takeIf { it.previewJob == null }
            ?.let { view -> miniAppUsage.remember(view.appId) }
        if (todo.viewing) miniAppUsage.remember(TODO_MINIAPP_ID)
    }
    fun accountDrafts(url: String, username: String, mode: AuthMode): DraftStorage =
        AccountScopedDraftStorage(
            drafts,
            accountKeyOf(url, username, mode),
            legacyAccountKey = if (
                savedConnections.hasAmbiguousLegacyKey(
                    local.abu.ui.model.SavedConnection(url, "", username, mode),
                )
            ) null else local.abu.ui.model.legacyAccountKeyOf(url, username, mode),
        )

    val durableGroupDrafts = remember(context) { local.abu.ui.model.SharedPrefsDraftStorage(context, durable = true) }
    fun groupDrafts(url: String, user: String): DraftStorage =
        AccountScopedDraftStorage(durableGroupDrafts, accountKeyOf(url, user, AuthMode.ACCOUNT))

    val groupComposer = remember(groupsClient, connection.persisted) {
        val storage = if (connection.persisted) groupDrafts(activeServerUrl, connection.username)
            else InMemoryDraftStorage()
        local.abu.ui.model.GroupComposerStore(storage, if (groupsClient != null && connection.persisted)
            PendingSendStore(context.noBackupFilesDir.resolve(local.abu.ui.model.GROUP_PENDING),
                activeServerUrl, connection.username, activeToken) else null)
    }

    fun clearGroupChat(url: String, user: String, token: String) {
        runCatching { groupDrafts(url, user).removeBot(local.abu.ui.model.GROUP_DRAFTS) }
        PendingSendStore(context.noBackupFilesDir.resolve(local.abu.ui.model.GROUP_PENDING), url, user, token).clearAll()
    }

    fun newChatSession(url: String, token: String, adoptLegacyDrafts: Boolean): ChatSession {
        val username = if (connection.authMode == AuthMode.ACCOUNT) connection.username else ""
        val store = if (token.isBlank()) null else PendingSendStore(
            context.noBackupFilesDir.resolve("chat-pending"), url, username, token,
        )
        val scopedDrafts = accountDrafts(url, username, connection.authMode)
        return ChatSession(token, scopedDrafts, store, adoptLegacyDrafts,
            memoryStore = local.abu.ui.model.PendingMemoryStore(context.noBackupFilesDir.resolve("memory-pending"), url, username, token),
            collabStore = local.abu.ui.model.PendingCollaborationStore(context.noBackupFilesDir.resolve("collaboration-pending"), url, username, token),
        )
    }
    var conversations by remember { mutableStateOf(newChatSession(activeServerUrl, activeToken, adoptLegacyDrafts = true)) }
    fun sessionModelId(botId: String, sessionId: String): String? {
        val bot = bots.bots.firstOrNull { it.id == botId } ?: return null
        return effectiveSessionModelId(bot, conversations.sessionInfo(botId, sessionId))
    }

    fun freezeForSession(botId: String, sessionId: String) =
        freezeRouteTarget(botId, bots.bots, bots.models, sessionModelId(botId, sessionId))

    val previewCoordinator = remember(chat, conversations, bots) {
        local.abu.ui.model.PreviewTargetCoordinator(
            chat = chat,
            token = { activeToken },
            identityEpoch = { sessionEpoch },
            choice = ::currentModelChoice,
            sessions = local.abu.ui.model.ConversationsPreviewPort(
                conversations, chat, { activeToken }, handleUnauthorized,
            ),
            bots = { bots.bots },
            models = { bots.models },
        )
    }

    var selectedChat by remember { mutableStateOf<String?>(null) }
    val watchGroupRows = !groupsOpen && navState.currentTab == NavTab.CHAT &&
        navState.sidePage == null && selectedChat == null && lifecycle == Lifecycle.State.RESUMED
    LaunchedEffect(groupsClient, watchGroupRows) {
        val client = groupsClient ?: return@LaunchedEffect
        if (!watchGroupRows) return@LaunchedEffect
        val token = activeToken
        while (true) {
            try {
                groupRows = client.directory(token).groups
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                groupRows = emptyList()
                val status = (e as? local.abu.data.GroupRequestException)?.status
                if (status == 401) handleUnauthorized(token)
                if (status in setOf(401, 404, 405)) break
            }
            kotlinx.coroutines.delay(3_000)
        }
    }
    var chatRefreshTick by remember { mutableIntStateOf(0) }
    var discardBotEditor by remember { mutableStateOf(false) }
    var materialPreview by remember { mutableStateOf<MaterialPreviewUiState?>(null) }
    var materialPreviewJob by remember { mutableStateOf<Job?>(null) }
    fun preparePreviewTarget(generation: Long) {
        sessionScope.launch {
            val result = previewCoordinator.prepare(generation)
            if (!previewCoordinator.isCurrent(generation)) return@launch
            val live = materialPreview ?: return@launch
            materialPreview = when (result) {
                is local.abu.ui.model.PreviewPrepareResult.Ready -> live.copy(
                    frozenTarget = result.frozen,
                    currentModelId = result.currentModelId,
                    routePreparing = false,
                    sendError = null,
                    showRefreshBotsAction = false,
                )
                is local.abu.ui.model.PreviewPrepareResult.Failed -> live.copy(
                    frozenTarget = null,
                    routePreparing = false,
                    sendError = result.message,
                    showRefreshBotsAction = result.message.contains("目录"),
                )
                local.abu.ui.model.PreviewPrepareResult.Stale -> live
            }
        }
    }



    fun closeMaterialPreview() {
        previewCoordinator.invalidate()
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
        purgeDiskMiniAppCaches(previousUrl, previousToken)
        generated.retire()
        bots.resetSession("")
        tasks.resetSession("")
        schedules.resetSession()
        gmail.resetSession()
        notifications.clearIdentity(previousUrl, "")
        todo.setToken("")
        conversations = ChatSession("", accountDrafts(previousUrl, "", AuthMode.NONE))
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
            val nextUsername = if (connection.authMode == AuthMode.ACCOUNT) connection.username else ""
            accountDrafts(nextUrl, nextUsername, connection.authMode).clearAll()
        }
        generated.retire()
        activeServerUrl = nextUrl
        activeToken = nextToken
        bots.resetSession(nextToken)
        val taskUsername = if (connection.authMode == AuthMode.ACCOUNT) connection.username else ""
        tasks.resetSession(nextToken, PendingSendStore(context.noBackupFilesDir.resolve("task-pending"),
            nextUrl, taskUsername, nextToken))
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
        clearGroupChat(previousUrl, previousUsername, previousToken)
        notifications.clearIdentity(previousUrl, previousUsername)
    }

    val latestActivateSession by rememberUpdatedState(::activateSessionState)
    val latestClearSession by rememberUpdatedState(::clearActiveSessionState)
    val latestPurgeAccountData by rememberUpdatedState(::purgeAccountLocalResiduals)

    val latestClearGroupChat by rememberUpdatedState(::clearGroupChat)
    val auth = remember(connection, authClient, health) {
        AuthController(
            connection = connection,
            service = ClientAuthService(authClient),
            checkHealth = { targetUrl -> health.check(overrideBaseUrl = targetUrl) },
            onActivateSession = { url, tok, clearDrafts -> latestActivateSession(url, tok, clearDrafts) },
            onClearSession = { prevUrl, prevTok -> latestClearSession(prevUrl, prevTok) },
            onClearGroupChat = { url, user, tok -> latestClearGroupChat(url, user, tok) },
            onPurgeAccountLocalData = { url, user, tok -> latestPurgeAccountData(url, user, tok) },
            savedConnections = savedConnections,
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
                    val taskUsername = if (auth.authMode == AuthMode.ACCOUNT) auth.username else ""
                    tasks.resetSession(auth.token, PendingSendStore(context.noBackupFilesDir.resolve("task-pending"),
                        auth.serverUrl, taskUsername, auth.token))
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
                    val group = route.groupId
                    if (group != null) {
                        val client = groupsClient
                        val token = activeToken
                        val authorized = if (client == null) false else try {
                            client.directory(token).groups.any { it.id == group }
                        } catch (e: kotlinx.coroutines.CancellationException) { throw e
                        } catch (_: Exception) { false }
                        if (authorized && token == activeToken &&
                            notificationOwnerKey(auth.serverUrl, auth.username) == route.ownerKey) {
                            navState.resetToHome()
                            selectedChat = null
                            groupSeed = null
                            initialGroup = group
                            groupNoticeNavigation++
                            groupsOpen = true
                        }
                    } else {
                        navState.openTasks(route.botId)
                        route.botId?.let { botId ->
                            tasks.selectBot(botId)
                            schedules.selectBot(botId)
                        }
                        sessionScope.launch { tasks.refresh() }
                        if (schedules.selectedBotId != null) {
                            sessionScope.launch { schedules.refresh() }
                        }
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

    if (updatePageOpen && updateState.supported) {
        BackHandler { updatePageOpen = false }
        Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
            AppUpdatesPage(updater, updateState) { updatePageOpen = false }
        }
        return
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
                        if (showUpdateNotice && updateRelease != null) {
                            AppUpdateNotice(updateRelease.versionName, onDismiss = { showUpdateNotice = false }) {
                                showUpdateNotice = false
                                updatePageOpen = true
                            }
                        } else if (updateState.supported) {
                            TextButton(onClick = { updatePageOpen = true }, modifier = Modifier.align(Alignment.End)) {
                                Text("应用更新")
                            }
                        }
                        SavedConnectionWarning(savedConnections)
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
                                onReturnSaved = { saved -> scope.launch { auth.switchToSavedAccount(saved) } },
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

    val todoBack = navState.currentTab == NavTab.MINIAPPS && todoDirectory && navState.sidePage == null
    val generatedVisible = authorShortcut != null || navState.currentTab == NavTab.MINIAPPS && !todoDirectory
    val activeModelConnection = activeSavedConnection(connection)
    val modelTarget = when (navState.sidePage) {
        SidePage.CONNECTION_DETAIL, SidePage.DEFAULT_MODEL -> navState.sidePageContext?.let { key ->
            modelSettingsConnection(activeModelConnection, savedConnections.connections, key)
        }
        null -> activeModelConnection.takeIf { navState.currentTab == NavTab.SETTINGS }
        else -> null
    }
    var modelRefresh by remember(sessionEpoch, modelTarget) { mutableIntStateOf(0) }
    val modelCatalog = remember(http, sessionEpoch, modelTarget, modelRefresh) {
        modelTarget?.let { target ->
            ConnectionModelCatalog(target) { saved -> BotsClient(http) { saved.serverUrl }.models(saved.token) }
        }
    }
    LaunchedEffect(modelCatalog) { modelCatalog?.load() }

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
            (navState.currentTab == NavTab.CHAT || navState.sidePage == SidePage.TASKS ||
                navState.currentTab == NavTab.MINIAPPS)
        ) {
            bots.refresh()
        }
    }
    val syncBot = if (lifecycle == Lifecycle.State.RESUMED && navState.currentTab == NavTab.CHAT &&
        navState.sidePage == null && materialPreview == null && !bots.editing && activeToken.isNotBlank()
    ) bots.bots.firstOrNull { it.id == selectedChat }?.id ?: bots.bots.firstOrNull()?.id else null
    if (syncBot != null) {
        val owner = conversations
        LaunchedEffect(sessionEpoch, owner, chat, syncBot) {
            owner.watchChat(syncBot, chat) { if (owner === conversations) handleUnauthorized(owner.token) }
        }
        // List previews may read the tail, but must never send a read receipt.
        if (navState.chatScreen == ChatScreen.LIST) {
            val current = owner.forBot(syncBot)
            val version = owner.snapshot(syncBot)?.sessions?.get(current.sessionId)?.version
            LaunchedEffect(owner, current, version) {
                if (version != null && version != current.renderedVersion) {
                    current.followVersion(chat, owner.token, version, {
                        owner === conversations && owner.activeSessionId(syncBot) == current.sessionId &&
                            owner.snapshot(syncBot)?.sessions?.get(current.sessionId)?.version == version
                    }) { if (owner === conversations) handleUnauthorized(owner.token) }
                }
            }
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
                        val followsVersion = bot.id == syncBot &&
                            session.snapshot(bot.id)?.sessions?.get(current.sessionId) != null
                        if (!followsVersion && !current.historyLoaded && !current.busy) {
                            current.refreshHistory(
                                onUnauthorized = { handleUnauthorized(session.token) },
                                isStillCurrent = {
                                    conversations === session && navState.chatScreen == ChatScreen.LIST &&
                                        session.activeSessionId(bot.id) == current.sessionId
                                },
                            ) {
                                chat.loadHistory(session.token, bot.id, sessionId = current.sessionId, limit = 50)
                            }
                        }
                    }
                }
            }
        }
    }

    fun refreshPreviewSessions(
        botId: String,
        token: String,
        firstSession: String = conversations.activeSessionId(botId),
    ) {
        if (token.isBlank() || botId.isBlank() || materialPreview == null) return
        val firstGeneration = previewCoordinator.begin(botId, firstSession)
        materialPreview = materialPreview?.copy(
            targetBotId = botId,
            targetSessionId = firstSession,
            targetGeneration = firstGeneration,
            routePreparing = true,
            currentModelId = null,
            sessions = conversations.sessionsForBot(botId),
            loadingSessions = true,
            frozenTarget = null,
            pendingSendSlot = null,
            serverModelChanged = false,
            sendError = null,
            showRefreshBotsAction = false,
        )
        sessionScope.launch {
            val loaded = previewCoordinator.loadSessions(firstGeneration, botId)
            if (!previewCoordinator.isCurrent(firstGeneration)) return@launch
            when (loaded) {
                local.abu.ui.model.PreviewSessionsResult.Stale -> return@launch
                is local.abu.ui.model.PreviewSessionsResult.Failed -> {
                    if (loaded.unauthorized) {
                        closeMaterialPreview()
                        handleUnauthorized(token)
                    } else {
                        materialPreview = materialPreview?.takeIf { it.targetBotId == botId }?.copy(
                            loadingSessions = false,
                            routePreparing = false,
                            sendError = loaded.message,
                            showRefreshBotsAction = true,
                        )
                    }
                    return@launch
                }
                is local.abu.ui.model.PreviewSessionsResult.Loaded -> {
                    val current = materialPreview
                    if (current == null || current.targetBotId != botId) return@launch
                    val chosenSession = current.targetSessionId.takeIf { id ->
                        loaded.sessions.any { it.id == id }
                    } ?: conversations.activeSessionId(botId)
                    val generation = previewCoordinator.begin(botId, chosenSession)
                    materialPreview = current.copy(
                        sessions = loaded.sessions,
                        targetSessionId = chosenSession,
                        targetGeneration = generation,
                        loadingSessions = false,
                        routePreparing = true,
                        frozenTarget = null,
                        currentModelId = null,
                        sendError = null,
                    )
                    preparePreviewTarget(generation)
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
            when (prepared) {
                is MaterialPrepareResult.Ready -> {
                    materialPreview = (materialPreview ?: MaterialPreviewUiState()).copy(
                        preparing = false,
                        prepareError = null,
                        staged = prepared.value,
                    )
                    refreshPreviewSessions(resolvedBot, tok)
                }
                is MaterialPrepareResult.Error -> {
                    materialPreview = (materialPreview ?: MaterialPreviewUiState()).copy(
                        preparing = false,
                        prepareError = prepared.message,
                        staged = null,
                        frozenTarget = null,
                        routePreparing = false,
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
        if (current.routePreparing || !previewCoordinator.isCurrent(current.targetGeneration)) {
            materialPreview = current.copy(sendError = "正在准备目标会话的模型，请稍候。", pendingSendSlot = null)
            return
        }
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
            currentModelId = current.currentModelId,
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
            routingRevision = frozen.routingRevision,
        )
        if (slot.destinationId.isBlank() || slot.destinationId != frozen.destinationId ||
            slot.modelId != frozen.modelId || slot.routingRevision != frozen.routingRevision) {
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
        val targetGeneration = current.targetGeneration
        sessionScope.launch {
            try {
                val chatMaterial = staged.toChatMaterial(slot.modelId, slot.destinationId)
                val sent = previewCoordinator.confirmAndSend(
                    targetGeneration = targetGeneration,
                    messageId = slot.messageId,
                    prompt = slot.prompt,
                    expectedModelId = slot.modelId,
                    expectedDestinationId = slot.destinationId,
                    material = chatMaterial,
                    expectedRoutingRevision = slot.routingRevision,
                )
                if (!previewCoordinator.isCurrent(targetGeneration)) return@launch
                val receipt = when (sent) {
                    local.abu.ui.model.PreviewSendResult.Stale -> return@launch
                    is local.abu.ui.model.PreviewSendResult.Failed -> {
                        val unauthorized = (sent.code == "unauthorized")
                        if (unauthorized) {
                            closeMaterialPreview()
                            handleUnauthorized(tok)
                        } else {
                            materialPreview = materialPreview?.copy(
                                sending = false,
                                pendingSendSlot = null,
                                sendError = sent.message,
                                showRefreshBotsAction = sent.message.contains("目录") || sent.message.contains("路由"),
                            )
                        }
                        return@launch
                    }
                    is local.abu.ui.model.PreviewSendResult.Sent -> {
                        if (!sent.stillCurrent) return@launch
                        sent.receipt
                    }
                }
                currentCoroutineContext().ensureActive()
                if (conversations !== chatOwner || sessionEpoch != ownerEpoch ||
                    !previewCoordinator.isCurrent(targetGeneration)
                ) {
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
                                routingRevision = receipt.routingRevision,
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
                        val live = materialPreview ?: return@MaterialPreviewScreen
                        if (live.loadingSessions || live.sessions.none { it.id == sessId }) return@MaterialPreviewScreen
                        val generation = previewCoordinator.begin(live.targetBotId, sessId)
                        materialPreview = live.copy(
                            targetSessionId = sessId,
                            targetGeneration = generation,
                            routePreparing = true,
                            frozenTarget = null,
                            currentModelId = null,
                            pendingSendSlot = null,
                            sendError = null,
                        )
                        preparePreviewTarget(generation)
                    },
                    onSelectPdfPage = ::switchPreviewPdfPage,
                    onPromptChange = { text ->
                        materialPreview = materialPreview?.copy(prompt = text, sendError = null)
                    },
                    onRefreshBots = {
                        val generation = materialPreview?.targetGeneration
                        sessionScope.launch {
                            bots.refresh()
                            bots.refreshModels()
                            val live = materialPreview ?: return@launch
                            if (live.targetGeneration != generation || !previewCoordinator.isCurrent(live.targetGeneration)) {
                                return@launch
                            }
                            refreshPreviewSessions(live.targetBotId, activeToken, live.targetSessionId)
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
            if (showUpdateNotice && updateRelease != null) {
                AppUpdateNotice(updateRelease.versionName, onDismiss = { showUpdateNotice = false }) {
                    showUpdateNotice = false
                    updatePageOpen = true
                }
            }
            SavedConnectionWarning(savedConnections)
            if (navState.currentTab == NavTab.MINIAPPS && navState.sidePage == null && authorShortcut == null) {
                Box(Modifier.fillMaxWidth().padding(end = 8.dp), contentAlignment = Alignment.CenterEnd) {
                    IconButton(onClick = { navState.openSidePage(SidePage.MINIAPP_SWITCHER) }) {
                        Icon(painterResource(R.drawable.ic_more), contentDescription = "切换小程序")
                    }
                }
            }
            Box(Modifier.weight(1f)) {
                val sidePage = navState.sidePage
                if (groupsOpen && groupsClient != null) {
                    key(groupsClient, initialGroup, groupNoticeNavigation) {
                        local.abu.ui.components.GroupsScreen(groupsClient, activeToken, connection.username,
                            bots.bots, groupSeed, initialGroup, groupComposer,
                            lifecycle == Lifecycle.State.RESUMED, handleUnauthorized,
                            onNoticeCleared = { group ->
                                runCatching {
                                    AndroidTaskNotificationDispatcher(context)
                                        .cancelGroupNotification(notificationOwnerKey(activeServerUrl, connection.username), group)
                                }
                            },
                            onClose = { groupRows = emptyList(); groupsOpen = false; groupSeed = null; initialGroup = "" })
                    }
                } else if (sidePage == SidePage.BROWSER) {
                    val browserContext = navState.sidePageContext.orEmpty()
                    val browserBot = browserContext.substringBefore("|").takeIf { it.isNotBlank() }
                    val browserSession = browserContext.substringAfter("|", "").takeIf { it.isNotBlank() && it != browserContext }
                    key(activeServerUrl, activeToken) {
                        BrowserScreen(
                            state = browser,
                            token = activeToken,
                            bots = bots.bots,
                            initialBotId = browserBot.orEmpty(),
                            sessionId = browserSession.orEmpty(),
                            lookupTicket = lookupTurn?.takeIf {
                                it.botId == browserBot && it.sessionId == browserSession
                            }?.lookup?.lastOrNull()?.handoff,
                            onBack = { navState.closeSidePage() },
                            onUnauthorized = { handleUnauthorized(activeToken) },
                            scope = sessionScope,
                        )
                    }
                } else if (sidePage == SidePage.TASKS) {
                    val tasksContext = navState.sidePageContext
                    TasksSidePage(
                        tasks = tasks,
                        schedules = schedules,
                        notifications = notifications,
                        bots = bots.bots,
                        sessionScope = sessionScope,
                        scope = scope,
                        sessionContext = tasksContext,
                        sessionTitle = tasksContext?.let { ctx ->
                            val botId = ctx.substringBefore("|")
                            val sid = ctx.substringAfter("|", "")
                            if (sid.isNotBlank() && sid != ctx) {
                                conversations.sessionsForBot(botId).firstOrNull { it.id == sid }?.title ?: sid
                            } else null
                        },
                        onBack = {
                            navState.closeSidePage()
                            chatRefreshTick++
                        },
                    )
                } else if (sidePage == SidePage.MINIAPP_SWITCHER) {
                    MiniAppSwitcherScreen(
                        activeId = miniAppUsage.lastToolId,
                        installed = buildList {
                            add(InstalledMiniApp(TODO_MINIAPP_ID, "个人待办", "本机离线草稿与后台同步"))
                            generated.apps.forEach { app ->
                                add(InstalledMiniApp(app.id, app.name, "已安装 · 版本 " + app.currentVersion))
                            }
                        },
                        onBack = { navState.closeSidePage() },
                        onSelect = { toolId ->
                            navState.closeSidePage()
                            if (toolId == TODO_MINIAPP_ID) {
                                openTodoMiniapp()
                            } else {
                                miniAppUsage.remember(toolId)
                                todoDirectory = false
                                sessionScope.launch { openInstalledMiniApp(toolId) }
                            }
                        },
                    )
                } else if (sidePage == SidePage.CONNECTIONS) {
                    SavedConnectionsScreen(
                        connections = savedConnections.connections,
                        activeKey = savedConnections.activeKey,
                        activeServerUrl = auth.serverUrl,
                        switching = auth.busy,
                        notice = auth.authError ?: auth.sessionNotice,
                        onBack = { navState.closeSidePage() },
                        onAdd = { auth.beginAddConnection() },
                        onSwitch = { saved -> sessionScope.launch { auth.switchToSavedAccount(saved) } },
                        onOpenDetail = { saved -> navState.pushSidePage(SidePage.CONNECTION_DETAIL, saved.accountKey) },
                    )
                } else if (sidePage == SidePage.CONNECTION_DETAIL) {
                    val key = navState.sidePageContext
                    val saved = savedConnections.connections.firstOrNull { it.accountKey == key }
                    if (saved != null) {
                        ConnectionDetailScreen(
                            connection = saved,
                            activeKey = savedConnections.activeKey,
                            choice = modelChoice(saved),
                            models = modelCatalog?.models,
                            switching = auth.busy,
                            notice = auth.authError ?: auth.sessionNotice,
                            onBack = { navState.closeSidePage() },
                            onOpenDefaultModel = {
                                navState.pushSidePage(SidePage.DEFAULT_MODEL, saved.accountKey)
                            },
                            onOpenAccountSecurity = {
                                navState.pushSidePage(SidePage.SETTINGS_SECURITY, saved.accountKey)
                            },
                            onSwitch = {
                                sessionScope.launch {
                                    if (auth.switchToSavedAccount(saved)) {
                                        navState.selectTab(NavTab.CHAT)
                                    }
                                }
                            },
                            onForget = {
                                auth.forgetSavedConnection(saved.accountKey)
                                navState.closeSidePage()
                            },
                        )
                    }
                } else if (sidePage == SidePage.SETTINGS_SECURITY) {
                    val key = navState.sidePageContext
                    val saved = savedConnections.connections.firstOrNull { it.accountKey == key }
                    if (saved != null) {
                        ConnectionSecurityScreen(
                            auth = auth,
                            connection = saved,
                            isActive = saved.accountKey == savedConnections.activeKey,
                            onBack = { navState.closeSidePage() },
                            onSwitch = {
                                sessionScope.launch {
                                    if (auth.switchToSavedAccount(saved)) {
                                        navState.closeSidePage()
                                        navState.selectTab(NavTab.CHAT)
                                    }
                                }
                            },
                            onLogout = { scope.launch { auth.logout() } },
                            onLoadSessions = { scope.launch { auth.loadSessions() } },
                            onSubmitChangePassword = { scope.launch { auth.submitChangePassword() } },
                            onRevokeSession = { target -> scope.launch { auth.revokeSession(target) } },
                            onSubmitDeleteAccount = { scope.launch { auth.submitDeleteAccount() } },
                        )
                    }
                } else if (sidePage == SidePage.DEFAULT_MODEL) {
                    if (modelTarget != null && modelCatalog != null) {
                        val adminTarget = modelTarget.takeIf {
                            it == activeModelConnection && auth.canManageFamilyAccount &&
                                it.token == auth.token && it.serverUrl == auth.serverUrl && it.username == auth.username &&
                                normalizeServerBaseUrl(it.serverUrl, allowCleartext = false) != null
                        }
                        val editor = remember(adminTarget, http, sessionEpoch) {
                            adminTarget?.let { target ->
                                val epoch = sessionEpoch
                                ModelConfigEditor(
                                    ModelConfigClient(http, target.serverUrl),
                                    target.token,
                                    isCurrent = {
                                        sessionEpoch == epoch && auth.canManageFamilyAccount &&
                                            activeSavedConnection(connection) == target &&
                                            navState.sidePage == SidePage.DEFAULT_MODEL &&
                                            navState.sidePageContext == target.accountKey
                                    },
                                    onUnauthorized = { auth.handleApiUnauthorized(target.token) },
                                )
                            }
                        }
                        var adminOpen by remember(editor) { mutableStateOf(false) }
                        LaunchedEffect(editor) { editor?.load() }
                        if (editor?.config != null && adminOpen) {
                            ModelConfigScreen(editor, onBack = { adminOpen = false }, onSaved = {
                                modelRefresh++
                                sessionScope.launch { bots.refreshModels() }
                            })
                        } else {
                            DefaultModelScreen(
                                connection = modelTarget,
                                models = modelCatalog.models,
                                choice = modelChoice(modelTarget),
                                loading = modelCatalog.loading,
                                error = modelCatalog.error,
                                onBack = { navState.closeSidePage() },
                                onRefresh = { modelRefresh++ },
                                onSelect = { choice -> connectionModels.set(modelTarget.accountKey, choice) },
                                sharedSettings = if (editor != null) ({
                                    ModelConfigAccess(editor, onOpen = { adminOpen = true })
                                }) else if (modelTarget == activeModelConnection && auth.canManageFamilyAccount) ({
                                    Text("使用 HTTPS 连接 Abu 服务器后可管理全局模型设置。", style = MaterialTheme.typography.bodySmall)
                                }) else null,
                            )
                        }
                    } else {
                        SettingsPageHeader("模型设置", onBack = { navState.closeSidePage() })
                    }
                } else if (generatedVisible) {
                    LaunchedEffect(navState.currentTab, authorShortcut, generated.route) {
                        // Selecting the directory itself is not an installed tool; the remembered
                        // id is only replaced by a confirmed open or a verified missing tool.
                    }
                    GeneratedCenter(
                        state = generated,
                        bots = bots.bots,
                        scope = sessionScope,
                        author = authorShortcut,
                        chatContext = if (authorShortcut != null) chatDistillation else null,
                        onTodo = if (authorShortcut == null) ::openTodoMiniapp else null,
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
                                val chatOwnerEpoch = sessionEpoch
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
                                        loadForwardGroups = groupsClient?.let { groupClient ->
                                            { groupClient.directory(chatToken).groups }
                                        },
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
                                        onOpenBrowser = { turn ->
                                            if (conversations === chatOwner && activeToken == chatToken) {
                                                lookupTurn = turn
                                                navState.openSidePage(SidePage.BROWSER, bot.id + "|" + activeSessionId)
                                            }
                                        },
                                        onOpenTasksForBot = { targetBotId ->
                                            navState.openTasks(targetBotId + "|" + activeSessionId)
                                            tasks.selectBot(targetBotId)
                                            schedules.selectBot(targetBotId)
                                            sessionScope.launch { tasks.refresh() }
                                            if (schedules.familyAccountEnabled) {
                                                sessionScope.launch { schedules.refresh() }
                                            }
                                        },
                                        onPlanChanged = {
                                            chatRefreshTick++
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
                                        refreshSignal = chatRefreshTick,
                                        isDocumentOwnerCurrent = {
                                            sessionEpoch == chatOwnerEpoch && conversations === chatOwner &&
                                                activeToken == chatToken && selectedChat == bot.id &&
                                                navState.currentTab == NavTab.CHAT && navState.chatScreen == ChatScreen.DETAIL &&
                                                navState.sidePage == null && !bots.editing && materialPreview == null &&
                                                authorShortcut == null
                                        },
                                        onLocateHistory = { message ->
                                            if (conversations === chatOwner && sessionEpoch == chatOwnerEpoch &&
                                                activeToken == chatToken && bots.bots.any { it.id == message.botId }
                                            ) {
                                                focusedHistory = message
                                                conversations.selectSession(message.botId, message.sessionId)
                                                selectedChat = message.botId
                                                navState.openChatDetail()
                                            }
                                        },
                                        focusedHistory = focusedHistory,
                                        onCloseFocusedHistory = { focusedHistory = null },
                                        sessionModelSeed = { currentModelChoice().sessionSeed() },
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
                                groups = groupRows,
                                onGroup = { id -> groupSeed = null; initialGroup = id; groupsOpen = true },
                                onGroups = groupsClient?.let { { groupSeed = null; initialGroup = ""; groupsOpen = true } },
                                onInviteGroup = groupsClient?.let { { bot -> groupSeed = bot; initialGroup = ""; groupsOpen = true } },
                            )
                        }
                    }
                    NavTab.MINIAPPS -> {
                        MiniappsScreen(state = todo, scope = sessionScope, onDirectoryBack = { todoDirectory = false })
                    }
                    NavTab.SETTINGS -> {
                        SettingsScreen(
                            auth = auth,
                            gmail = gmail,
                            connections = savedConnections.connections,
                            activeConnectionKey = savedConnections.activeKey,
                            onOpenUpdates = if (updateState.supported) ({ updatePageOpen = true }) else null,
                            onOpenConnections = { navState.openSidePage(SidePage.CONNECTIONS) },
                            modelChoiceLabel = activeModelConnection?.let {
                                connectionModelChoiceLabel(modelChoice(it), modelCatalog?.models)
                            },
                            onOpenModelSettings = {
                                activeModelConnection?.let { navState.openSidePage(SidePage.DEFAULT_MODEL, it.accountKey) }
                            },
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
            if (!groupsOpen && !bots.editing && authorShortcut == null &&
                (navState.currentTab != NavTab.MINIAPPS || !todoDirectory && generated.route == GeneratedRoute.Center) &&
                navState.showsBottomBar(todo.viewing)
            ) {
                AbuBottomBar(navState.currentTab, navState::selectTab)
            }
        }
    }
}

@Composable
private fun TasksSidePage(
    tasks: TasksState,
    schedules: TaskSchedulesState,
    notifications: ScheduleNotificationsController,
    bots: List<Bot>,
    sessionScope: CoroutineScope,
    scope: CoroutineScope,
    onBack: () -> Unit,
    sessionContext: String? = null,
    sessionTitle: String? = null,
) {
    val botId = sessionContext?.substringBefore("|")?.takeIf { it.isNotBlank() }
    val sessionId = sessionContext?.substringAfter("|", "")?.takeIf { it.isNotBlank() && it != sessionContext }
    var scopeReady by remember(sessionContext) { mutableStateOf(false) }
    LaunchedEffect(sessionContext) {
        // Install role + conversation before the first task/plan request is allowed to start.
        tasks.resetScope()
        schedules.resetScope()
        if (botId != null) {
            tasks.selectBot(botId)
            schedules.selectBot(botId)
        }
        tasks.applySessionFilter(sessionId)
        schedules.setSessionContext(sessionId)
        scopeReady = true
    }
    if (!scopeReady) {
        Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center) {
            Text("正在准备本会话的任务…", style = MaterialTheme.typography.bodyMedium)
        }
        return
    }
    TasksScreen(
        state = tasks,
        schedules = schedules,
        notifications = notifications,
        bots = bots,
        onBack = {
            tasks.applySessionFilter(null)
            schedules.setSessionContext(null)
            onBack()
        },
        sessionTitle = sessionTitle,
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
            if (tasksChanged) sessionScope.launch { tasks.refresh() }
            if (schedulesChanged && schedules.familyAccountEnabled && botId != null) {
                sessionScope.launch { schedules.refresh() }
            }
        },
        onLoadOlder = { sessionScope.launch { tasks.loadOlder() } },
        onSubmit = { botId -> sessionScope.launch { tasks.submit(botId) } },
        onVerifyPending = { sessionScope.launch { tasks.verifyPending() } },
        onRerun = { id -> sessionScope.launch { tasks.rerun(id) } },
        onCancel = { id -> sessionScope.launch { tasks.cancel(id) } },
        onSubmitPlan = { onCreated ->
            sessionScope.launch { if (schedules.submitCreate()) onCreated() }
        },
        onTogglePlanPaused = { plan, paused -> sessionScope.launch { schedules.setPaused(plan, paused) } },
        onDeletePlan = { plan -> sessionScope.launch { schedules.deletePlan(plan) } },
        onLoadPlanHistory = { refresh -> sessionScope.launch { schedules.loadHistory(refresh = refresh) } },
        onLoadOlderPlanHistory = { sessionScope.launch { schedules.loadOlderHistory() } },
        onEnableNotifications = { scope.launch { notifications.enableNotifications() } },
        onDisableNotifications = { notifications.disableNotifications() },
        onLegacyView = { legacy ->
            tasks.applySessionFilter(sessionId, legacy)
            schedules.setLegacyView(legacy)
            sessionScope.launch { tasks.refresh() }
            if (schedules.familyAccountEnabled && schedules.selectedBotId != null) {
                sessionScope.launch { schedules.refresh() }
            }
        },
    )
}

@Composable
private fun SavedConnectionWarning(saved: SavedConnections) {
    saved.storageWarning?.let { message ->
        Text(
            message,
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
}
