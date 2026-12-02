package local.abu.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import local.abu.data.GeneratedApp
import local.abu.miniapps.OfflineOnlyTodoService
import local.abu.miniapps.TodoCache
import local.abu.miniapps.TodoState
import local.abu.miniapps.inspectOfflineRecoveryMiniApps
import local.abu.ui.model.GeneratedOfflineEntries
import local.abu.ui.model.GeneratedRoute
import local.abu.ui.model.GeneratedUiState
import local.abu.ui.model.OfflineRecoveryScope
import local.abu.ui.model.serverScopedCacheDir

private sealed interface RecoveryMiniAppView {
    data object List : RecoveryMiniAppView
    data object Todo : RecoveryMiniAppView
    data class Generated(val app: GeneratedApp) : RecoveryMiniAppView
}

/**
 * Isolated offline-only MiniApps host reachable ONLY from [local.abu.ui.model.SessionPhase.OFFLINE_RECOVERY].
 *
 * Lifecycle & security invariants:
 * - Strictly keyed by [scope] (serverUrl, username, token, authGeneration). Any scope change or exit
 *   immediately disposes TodoState, GeneratedUiState, and cancels its isolated CoroutineScope.
 * - Uses [OfflineOnlyTodoService] and `GeneratedUiState(client = null, offlineOnly = true)`: structurally
 *   holds no HttpClient reference and makes 0 GET/PUT/POST/model calls even if callbacks fire.
 * - Only lists verified cached bundles that already have a confirmed snapshot for this exact identity & server.
 */
@Composable
internal fun OfflineRecoveryMiniAppsScreen(
    scope: OfflineRecoveryScope,
    onBackToRecovery: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val parentScope = rememberCoroutineScope()

    key(scope) {
        val recoveryCoroutineScope = remember(scope, parentScope) {
            CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
        }
        DisposableEffect(recoveryCoroutineScope) {
            onDispose { recoveryCoroutineScope.cancel() }
        }

        val todoRoot = remember(context, scope.serverUrl) {
            serverScopedCacheDir(context.noBackupFilesDir, "miniapps", scope.serverUrl)
        }
        val genRoot = remember(context, scope.serverUrl) {
            serverScopedCacheDir(context.noBackupFilesDir, "generated-miniapps", scope.serverUrl)
        }
        val genEntries = remember(genRoot) {
            GeneratedOfflineEntries(genRoot.resolve("native-directory"))
        }

        val offlineTodo = remember(scope, todoRoot) {
            TodoState(
                cache = TodoCache(todoRoot),
                service = OfflineOnlyTodoService,
                offlineOnly = true,
            ).also { it.setToken(scope.token) }
        }
        DisposableEffect(offlineTodo) {
            onDispose {
                offlineTodo.close()
                offlineTodo.setToken("")
            }
        }

        val offlineGenerated = remember(scope, genRoot, genEntries) {
            GeneratedUiState(
                client = null,
                token = scope.token,
                root = genRoot,
                offlineEntries = genEntries,
                offlineOnly = true,
            )
        }
        DisposableEffect(offlineGenerated) {
            onDispose { offlineGenerated.retire() }
        }

        var view by remember(scope) { mutableStateOf<RecoveryMiniAppView>(RecoveryMiniAppView.List) }
        var inventoryTick by remember(scope) { mutableIntStateOf(0) }
        val inventory = remember(context, scope, inventoryTick) {
            inspectOfflineRecoveryMiniApps(context.noBackupFilesDir, scope)
        }

        fun returnToList() {
            offlineTodo.close()
            offlineGenerated.back()
            view = RecoveryMiniAppView.List
            inventoryTick++
        }

        BackHandler {
            when (view) {
                RecoveryMiniAppView.List -> onBackToRecovery()
                RecoveryMiniAppView.Todo, is RecoveryMiniAppView.Generated -> returnToList()
            }
        }

        when (val active = view) {
            RecoveryMiniAppView.Todo -> {
                MiniappsScreen(
                    state = offlineTodo,
                    scope = recoveryCoroutineScope,
                    onDirectoryBack = ::returnToList,
                    offlineOnly = true,
                )
            }
            is RecoveryMiniAppView.Generated -> {
                val route = (offlineGenerated.route as? GeneratedRoute.View)
                    ?: GeneratedRoute.View(active.app.id, active.app.name, cached = true)
                GeneratedPageScreen(
                    state = offlineGenerated,
                    route = route,
                    scope = recoveryCoroutineScope,
                    back = ::returnToList,
                )
            }
            RecoveryMiniAppView.List -> {
                val colors = MaterialTheme.colorScheme
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(colors.background)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        TextButton(onClick = onBackToRecovery) { Text("← 返回恢复页") }
                        Text(
                            text = "仅本机离线",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant,
                        )
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "本机离线小程序",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            color = colors.onSurface,
                        )
                        Text(
                            text = "@${scope.username} · ${scope.serverUrl}",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = colors.surfaceVariant.copy(alpha = 0.65f),
                        border = BorderStroke(0.6.dp, colors.outlineVariant),
                    ) {
                        Text(
                            text = "当前处于离线恢复模式（尚未联网重新核验登录，无法实时确认账号撤权）。仅展示当前账号在当前服务下已验证且有确认快照的小程序，不会发起任何网络请求；返回恢复页重试连接成功后，再从正常入口核对同步或处理冲突。",
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }

                    if (!inventory.hasAnyApp) {
                        Text(
                            text = "当前账号在本机没有可离线打开的已验证小程序缓存。请返回恢复页重试连接。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                        )
                    }

                    if (inventory.todoAvailable) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(20.dp),
                            color = colors.surface,
                            border = BorderStroke(0.75.dp, colors.outlineVariant),
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = "个人待办（内置）",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.onSurface,
                                )
                                Text(
                                    text = buildString {
                                        append("已确认修订 ${inventory.todoRevision ?: 0}")
                                        if (inventory.todoHasOfflineDraft) append(" · 有未同步本机草稿")
                                        if (inventory.todoHasPending) append(" · 有待核对提交")
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                                Button(
                                    enabled = !offlineTodo.busy,
                                    onClick = {
                                        view = RecoveryMiniAppView.Todo
                                        recoveryCoroutineScope.launch { offlineTodo.open() }
                                    },
                                    shape = RoundedCornerShape(12.dp),
                                ) {
                                    Text(if (inventory.todoHasOfflineDraft) "打开并继续离线草稿" else "离线打开")
                                }
                            }
                        }
                    }

                    inventory.generatedApps.forEach { entry ->
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(20.dp),
                            color = colors.surface,
                            border = BorderStroke(0.75.dp, colors.outlineVariant),
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = entry.app.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = buildString {
                                        append("已验证资源 v${entry.version} · 已确认修订 ${entry.revision}")
                                        if (entry.hasOfflineDraft) append(" · 有未同步本机草稿")
                                        if (entry.hasPending) append(" · 有待核对提交")
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                                Button(
                                    enabled = !offlineGenerated.busy,
                                    onClick = {
                                        view = RecoveryMiniAppView.Generated(entry.app)
                                        recoveryCoroutineScope.launch { offlineGenerated.open(entry.app, offline = true) }
                                    },
                                    shape = RoundedCornerShape(12.dp),
                                ) {
                                    Text(if (entry.hasOfflineDraft) "打开并继续离线草稿" else "离线打开")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
