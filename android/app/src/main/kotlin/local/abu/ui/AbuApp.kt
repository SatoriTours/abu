package local.abu.ui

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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import local.abu.BuildConfig
import local.abu.data.AppsClient
import local.abu.data.AuthClient
import local.abu.data.Bot
import local.abu.data.BotsClient
import local.abu.data.ChatClient
import local.abu.data.GeneratedAppsClient
import local.abu.data.HealthClient
import local.abu.data.TaskClient
import local.abu.miniapps.ClientTodoService
import local.abu.miniapps.GeneratedCache
import local.abu.miniapps.TodoCache
import local.abu.miniapps.TodoState
import local.abu.miniapps.todoIdentity
import local.abu.platform.createHealthHttpClient
import local.abu.ui.components.*
import local.abu.ui.model.AuthController
import local.abu.ui.model.BotsState
import local.abu.ui.model.ChatDistillationContext
import local.abu.ui.model.ClientAuthService
import local.abu.ui.model.ConnectionPreference
import local.abu.ui.model.DraftStorage
import local.abu.ui.model.GeneratedOfflineEntries
import local.abu.ui.model.GeneratedRoute
import local.abu.ui.model.GeneratedUiState
import local.abu.ui.model.GenerationAction
import local.abu.ui.model.InMemoryConnectionStorage
import local.abu.ui.model.InMemoryDraftStorage
import local.abu.ui.model.AuthMode
import local.abu.ui.model.PendingSendStore
import local.abu.ui.model.SessionPhase
import local.abu.ui.model.TasksState
import local.abu.ui.model.extractChatDistillationContext
import local.abu.ui.model.serverScopedCacheDir
import local.abu.ui.navigation.AppNavigationState
import local.abu.ui.navigation.ChatScreen
import local.abu.ui.navigation.NavTab
import local.abu.ui.theme.ThemePreference

@Composable
internal fun AbuApp(
    theme: ThemePreference,
    connection: ConnectionPreference = remember {
        ConnectionPreference(InMemoryConnectionStorage(), allowCleartext = BuildConfig.DEBUG)
    },
    drafts: DraftStorage = remember { InMemoryDraftStorage() },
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
            loadTasks = client::listAll,
            createTask = { token, id, text, botId -> client.create(token, id, text, botId) },
            cancelTask = { token, id, botId -> client.cancel(token, id, botId) },
            onUnauthorized = handleUnauthorized,
        )
    }
    val bots = remember(http) {
        val client = BotsClient(http, baseUrl)
        BotsState(
            load = client::list,
            create = { token, bot ->
                client.create(token, bot.id, bot.name, bot.instructions, bot.avatar)
            },
            update = client::update,
            delete = client::delete,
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
        sessionScope.cancel()
        conversations.cancelAll()
        drafts.clearAll()
        purgeDiskMiniAppCaches(previousUrl, previousToken)
        generated.retire()
        bots.resetSession("")
        tasks.resetSession("")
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

    val latestActivateSession by rememberUpdatedState(::activateSessionState)
    val latestClearSession by rememberUpdatedState(::clearActiveSessionState)

    val auth = remember(connection, authClient, health) {
        AuthController(
            connection = connection,
            service = ClientAuthService(authClient),
            checkHealth = { targetUrl -> health.check(overrideBaseUrl = targetUrl) },
            onActivateSession = { url, tok, clearDrafts -> latestActivateSession(url, tok, clearDrafts) },
            onClearSession = { prevUrl, prevTok -> latestClearSession(prevUrl, prevTok) },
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

    // Keep TodoState bound to the active credential across server switches and recreations.
    LaunchedEffect(todo, activeToken, auth.phase) {
        todo.setToken(if (auth.phase == SessionPhase.AUTHENTICATED) activeToken else "")
    }

    DisposableEffect(http) {
        onDispose { http.close() }
    }

    if (auth.phase != SessionPhase.AUTHENTICATED) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                AuthGateScreen(
                    auth = auth,
                    theme = theme,
                    onSubmitAuth = { scope.launch { auth.submitAuth() } },
                    onCheckHealth = { scope.launch { auth.checkServerHealth(auth.serverUrlInput) } },
                    onApplyDevToken = { auth.applyDevToken() },
                    onRetryRestore = { scope.launch { auth.restoreSession() } },
                    onSwitchFromRecovery = { auth.switchAccountFromRecovery() },
                )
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

    BackHandler(enabled = bots.editing || navState.canHandleBack() || todoBack) {
        if (bots.editing) closeEditor()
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
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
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
                                        token = chatToken,
                                        session = conversations,
                                        state = activeChatState,
                                        navState = navState,
                                        bot = bot,
                                        bots = bots.bots,
                                        scope = sessionScope,
                                        onEditBot = { bots.startEdit(bot.id) },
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
                            bots = bots.bots,
                            onRefresh = { sessionScope.launch { tasks.refresh() } },
                            onSubmit = { botId -> sessionScope.launch { tasks.submit(botId) } },
                            onRerun = { id -> sessionScope.launch { tasks.rerun(id) } },
                            onCancel = { id -> sessionScope.launch { tasks.cancel(id) } },
                        )
                    }
                    NavTab.MINIAPPS -> {
                        MiniappsScreen(state = todo, scope = sessionScope, onDirectoryBack = { todoDirectory = false })
                    }
                    NavTab.SETTINGS -> {
                        SettingsScreen(
                            serverUrl = auth.serverUrl,
                            username = auth.username,
                            authMode = auth.authMode,
                            tokenPersisted = auth.tokenPersisted,
                            busy = auth.busy,
                            healthState = auth.healthState,
                            onCheckHealth = { scope.launch { auth.checkServerHealth(auth.serverUrl) } },
                            onLogout = { scope.launch { auth.logout() } },
                            serverUrlInput = auth.serverUrlInput,
                            onServerUrlInputChange = auth::updateServerUrlInput,
                            devTokenInput = auth.devTokenInput,
                            onDevTokenInputChange = auth::updateDevTokenInput,
                            connectionError = auth.authError,
                            onApplyDevToken = { auth.applyDevToken() },
                            allowCleartext = auth.allowCleartext,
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
