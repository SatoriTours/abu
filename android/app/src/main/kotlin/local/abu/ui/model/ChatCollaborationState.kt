package local.abu.ui.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import local.abu.data.Bot
import local.abu.data.ChatException
import local.abu.data.CollaborationRun
import local.abu.data.CollaborationState
import local.abu.data.DEFAULT_BOT_ID
import local.abu.data.DEFAULT_SESSION_ID
import java.io.File
import java.util.UUID

internal const val MAX_COLLAB_TASK_CODE_POINTS = 1600
internal const val MAX_COLLAB_POLL_ATTEMPTS = 45
internal const val COLLAB_POLL_INTERVAL_MS = 2_000L

internal data class PendingCollaborationStart(
    val id: String,
    val task: String,
    val revision: Long,
)

internal fun isValidCollaborationTask(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return false
    if (trimmed.codePoints().noneMatch { !Character.isWhitespace(it) && !Character.isSpaceChar(it) && it != 0x85 }) {
        return false
    }
    if (trimmed.codePoints().anyMatch { it in 0xd800..0xdfff }) return false
    return trimmed.codePointCount(0, trimmed.length) in 1..MAX_COLLAB_TASK_CODE_POINTS
}

internal fun collaborationStatusLabel(status: String): String = when (status) {
    "running" -> "进行中"
    "completed" -> "已完成"
    "failed" -> "失败"
    "cancelled" -> "已取消"
    "interrupted" -> "已中断"
    else -> status
}

internal fun collaborationRunErrorMessage(code: String): String = when (code) {
    "grant_revoked" -> "已撤销本会话协作授权，协作已中止。"
    "time_limit" -> "协作执行超时，已自动停止。"
    "model_failed" -> "模型调用失败，协作未能完成。"
    "invalid_model_output" -> "角色返回内容不符合协作格式。"
    "dispatch_required" -> "发起角色未向其他角色派发具体指令。"
    "invalid_recipient" -> "指定的接收角色不可用。"
    "dispatch_cycle" -> "检测到角色循环派发，已中止。"
    "hop_limit" -> "协作转交超过 3 跳上限，已中止。"
    else -> code
}

internal fun resolveBotDisplayName(botId: String, bots: List<Bot>): String =
    bots.firstOrNull { it.id == botId }?.name?.takeIf { it.isNotBlank() } ?: botId

/**
 * Persists at most one unconfirmed collaboration dispatch per (server, account/token, botId, sessionId)
 * so network timeouts or app reopens verify read-only via GET first and retry only with the original ID.
 */
internal class PendingCollaborationStore(root: File, server: String, username: String, token: String) {
    private val slots = PendingSendStore(root, server, username, token)
    private fun PendingCollaborationStart.record() = PendingSend(id, task, revision.toString())

    fun read(bot: String, session: String) = slots.read(bot, session)?.let {
        PendingCollaborationStart(it.id, it.text, it.draftRevision.toLong().also { value -> require(value >= 0) })
    }

    fun replace(bot: String, session: String, expected: PendingCollaborationStart?, next: PendingCollaborationStart?) =
        slots.replace(bot, session, expected?.record(), next?.record())

    fun removeSession(bot: String, session: String) = slots.removeSession(bot, session)
    fun removeBot(bot: String) = slots.removeBot(bot)
}

internal class ChatCollaborationState(
    val botId: String = DEFAULT_BOT_ID,
    val sessionId: String = DEFAULT_SESSION_ID,
    private val readPending: (() -> PendingCollaborationStart?)? = null,
    private val writePending: (PendingCollaborationStart?, PendingCollaborationStart?) -> Unit = { _, _ -> },
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    var enabled by mutableStateOf(false)
        private set
    var revision by mutableStateOf(0L)
        private set
    var runs by mutableStateOf(emptyList<CollaborationRun>())
        private set
    var nextBefore by mutableStateOf<String?>(null)
        private set
    var loaded by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var loadingOlder by mutableStateOf(false)
        private set
    var pollExhausted by mutableStateOf(false)
        private set
    var taskDraft by mutableStateOf("")
    var pendingStart by mutableStateOf<PendingCollaborationStart?>(null)
        private set
    var pendingStorageUnavailable by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var loadOlderError by mutableStateOf<String?>(null)
        private set
    var notice by mutableStateOf<String?>(null)
        private set

    val hasRunning: Boolean
        get() = runs.any { it.status == "running" }

    val hasMore: Boolean
        get() = nextBefore != null

    val canLoadOlder: Boolean
        get() = loaded && !busy && hasMore

    val canSubmitNewTask: Boolean
        get() = loaded && enabled && !busy && !hasRunning && pendingStart == null && !pendingStorageUnavailable &&
            isValidCollaborationTask(taskDraft)

    private var generation = 0
    private var historyExplored = false
    private val visitedCursors = mutableSetOf<String>()

    init {
        restorePending()
    }

    fun invalidate() {
        generation++
        busy = false
        loadingOlder = false
        pollExhausted = false
    }

    fun markPollExhausted() {
        if (hasRunning) pollExhausted = true
    }

    fun clearPollExhausted() {
        pollExhausted = false
    }

    fun restorePending() {
        val reader = readPending ?: return
        try {
            pendingStart = reader()
            pendingStorageUnavailable = false
        } catch (_: Exception) {
            pendingStorageUnavailable = true
        }
    }

    private fun replacePending(next: PendingCollaborationStart?) {
        try {
            writePending(pendingStart, next)
            pendingStart = next
        } catch (e: Exception) {
            pendingStorageUnavailable = true
            throw e
        }
    }

    fun forgetPendingStart() {
        if (!busy && pendingStart != null) {
            runCatching { replacePending(null) }
            error = null
            notice = null
        }
    }

    private fun applyState(state: CollaborationState, preserveOlder: Boolean = false) {
        require(state.botId == botId && state.sessionId == sessionId)
        require(state.runs.all { it.botId == botId && it.sessionId == sessionId })
        enabled = state.enabled
        revision = state.revision
        val latestIds = state.runs.mapTo(HashSet()) { it.id }
        val hasOverlap = preserveOlder && historyExplored && runs.any { it.id in latestIds }
        if (hasOverlap) {
            val preservedOlder = runs.filterNot { it.id in latestIds }
            runs = preservedOlder + state.runs
        } else {
            runs = state.runs
            nextBefore = state.nextBefore
            historyExplored = false
            visitedCursors.clear()
        }
        loaded = true
        if (!hasRunning) pollExhausted = false
        reconcilePending(state.runs)
    }

    private fun reconcilePending(list: List<CollaborationRun>) {
        val ticket = pendingStart ?: return
        val match = list.firstOrNull { it.id == ticket.id && it.botId == botId && it.sessionId == sessionId } ?: return
        if (match.task == ticket.task) {
            runCatching { replacePending(null) }
            if (taskDraft.trim() == ticket.task) taskDraft = ""
            notice = "已确认原协作任务已在当前会话记录。"
        } else {
            error = "原协作任务编号在服务器上对应其他任务，请核对后放弃待确认记录。"
        }
    }

    suspend fun refresh(
        silent: Boolean = false,
        preserveOlder: Boolean = silent,
        onUnauthorized: () -> Unit = {},
        load: suspend () -> CollaborationState,
    ): Boolean {
        if (busy) return false
        val session = if (silent) generation else ++generation
        if (!silent) {
            busy = true
            error = null
            loadOlderError = null
        }
        return try {
            val state = load()
            currentCoroutineContext().ensureActive()
            if (session != generation) return false
            applyState(state, preserveOlder = preserveOlder)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (session == generation) {
                if (silent) markPollExhausted()
                val apiError = e as? ChatException
                val unauthorized = apiError?.statusCode == 401 || apiError?.code == "unauthorized"
                if (unauthorized || !silent) {
                    handleFailure(e, onUnauthorized, fallback = "读取协作状态失败，请检查连接后刷新。")
                }
            }
            false
        } finally {
            if (!silent && session == generation) busy = false
        }
    }

    suspend fun loadOlder(
        onUnauthorized: () -> Unit = {},
        load: suspend (String) -> CollaborationState,
    ): Int {
        val cursor = nextBefore ?: return 0
        if (!loaded || busy) return 0
        val session = ++generation
        busy = true
        loadingOlder = true
        error = null
        loadOlderError = null
        notice = null
        return try {
            val page = load(cursor)
            currentCoroutineContext().ensureActive()
            if (session != generation) return 0
            require(page.botId == botId && page.sessionId == sessionId)
            require(page.runs.all { it.botId == botId && it.sessionId == sessionId })
            visitedCursors.add(cursor)
            historyExplored = true
            enabled = page.enabled
            revision = page.revision
            val existingIds = runs.mapTo(HashSet()) { it.id }
            val fresh = page.runs.filter { it.id !in existingIds }.distinctBy { it.id }
            if (fresh.isNotEmpty()) {
                runs = fresh + runs
            }
            reconcilePending(page.runs)
            val candidateNext = page.nextBefore
            nextBefore = if (fresh.isEmpty() || candidateNext == null || candidateNext == cursor || candidateNext in visitedCursors) {
                null
            } else {
                candidateNext
            }
            fresh.size
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (session == generation) {
                handleFailure(e, onUnauthorized, fallback = "加载更早协作记录失败，请重试。")
                loadOlderError = error
            }
            0
        } finally {
            if (session == generation) {
                loadingOlder = false
                busy = false
            }
        }
    }

    suspend fun setEnabled(
        targetEnabled: Boolean,
        onUnauthorized: () -> Unit = {},
        put: suspend (Boolean, Long) -> CollaborationState,
        load: suspend () -> CollaborationState,
    ): Boolean {
        if (busy || !loaded) return false
        val session = ++generation
        busy = true
        error = null
        loadOlderError = null
        notice = null
        return try {
            val updated = put(targetEnabled, revision)
            currentCoroutineContext().ensureActive()
            if (session != generation) return false
            applyState(updated, preserveOlder = historyExplored)
            notice = if (updated.enabled) {
                "已允许当前会话进行多角色协作。"
            } else {
                "已撤销当前会话的协作授权，进行中的协作已中止。"
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (session == generation) {
                loaded = false // A lost PUT response is not evidence that the old grant still applies.
                val apiError = e as? ChatException
                if (apiError?.code == "revision_conflict" || apiError?.statusCode == 409) {
                    refreshSilently(session, load)
                    if (session != generation) return false
                    error = if (loaded) "协作授权已变更，已刷新；请核对后再操作。"
                            else "协作授权已变更，最新状态读取失败；请先只读刷新。"
                } else {
                    handleFailure(e, onUnauthorized, fallback = "更新协作授权失败，请先刷新确认当前状态。")
                }
            }
            false
        } finally {
            if (session == generation) busy = false
        }
    }

    suspend fun startTask(
        retryOriginal: Boolean = false,
        onUnauthorized: () -> Unit = {},
        post: suspend (PendingCollaborationStart) -> CollaborationRun,
        load: suspend () -> CollaborationState,
    ): Boolean {
        if (busy || pendingStorageUnavailable) return false
        val ticket = if (retryOriginal) {
            if (!loaded || !enabled) return false
            val shown = pendingStart ?: return false
            restorePending()
            if (pendingStorageUnavailable || pendingStart != shown) return false
            shown
        } else {
            if (!loaded || !enabled || hasRunning || pendingStart != null) return false
            val trimmed = taskDraft.trim()
            if (!isValidCollaborationTask(trimmed)) {
                error = "协作任务不能为空，且最多 $MAX_COLLAB_TASK_CODE_POINTS 个字符。"
                return false
            }
            try {
                PendingCollaborationStart(newId(), trimmed, revision).also(::replacePending)
            } catch (_: Exception) {
                error = "无法写入本机待确认记录，已暂停派发。"
                return false
            }
        }

        val session = ++generation
        busy = true
        error = null
        loadOlderError = null
        notice = null
        return try {
            val run = post(ticket)
            currentCoroutineContext().ensureActive()
            if (session != generation) return false
            require(run.id == ticket.id && run.botId == botId && run.sessionId == sessionId && run.task == ticket.task)
            upsertRun(run)
            replacePending(null)
            if (taskDraft.trim() == ticket.task) {
                taskDraft = ""
            }
            pollExhausted = false
            notice = if (retryOriginal) "已确认原协作任务状态。" else "已派发协作任务。"
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (session == generation) {
                val apiError = e as? ChatException
                if (apiError != null && apiError.code in DEFINITIVE_START_REJECTIONS) {
                    runCatching { replacePending(null) }
                    if (apiError.code == "collaboration_disabled" || apiError.code == "revision_conflict") {
                        loaded = false
                        refreshSilently(session, load)
                    }
                } else if (apiError?.code == "id_conflict") {
                    refreshSilently(session, load)
                }
                if (session != generation) return false
                if (pendingStart != null) loaded = false
                handleFailure(
                    e,
                    onUnauthorized,
                    fallback = "协作派发未确认，请先只读查回当前会话状态，再决定是否原 ID 重试。",
                )
            }
            false
        } finally {
            if (session == generation) busy = false
        }
    }

    suspend fun cancelRun(
        runId: String,
        onUnauthorized: () -> Unit = {},
        cancel: suspend (String) -> CollaborationRun,
        load: suspend () -> CollaborationState,
    ): Boolean {
        if (busy) return false
        val session = ++generation
        busy = true
        error = null
        loadOlderError = null
        notice = null
        return try {
            val updated = cancel(runId)
            currentCoroutineContext().ensureActive()
            if (session != generation) return false
            require(updated.id == runId && updated.botId == botId && updated.sessionId == sessionId)
            upsertRun(updated)
            if (!hasRunning) pollExhausted = false
            notice = "服务器当前状态：" + collaborationStatusLabel(updated.status)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (session == generation) {
                val apiError = e as? ChatException
                if (apiError?.code == "run_not_found") {
                    refreshSilently(session, load)
                }
                if (session != generation) return false
                handleFailure(e, onUnauthorized, fallback = "中止协作未确认，请刷新当前会话状态。")
            }
            false
        } finally {
            if (session == generation) busy = false
        }
    }

    private suspend fun refreshSilently(session: Int, load: suspend () -> CollaborationState) {
        val latest = try { load() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        currentCoroutineContext().ensureActive()
        if (session == generation && latest != null && latest.botId == botId && latest.sessionId == sessionId &&
            latest.runs.all { it.botId == botId && it.sessionId == sessionId }
        ) {
            applyState(latest, preserveOlder = historyExplored)
        }
    }

    private fun upsertRun(run: CollaborationRun) {
        val index = runs.indexOfFirst { it.id == run.id }
        runs = if (index < 0) runs + run
        else runs.map { if (it.id == run.id) run else it }
    }

    private fun handleFailure(e: Exception, onUnauthorized: () -> Unit, fallback: String) {
        val apiError = e as? ChatException
        val unauthorized = apiError?.statusCode == 401 || apiError?.code == "unauthorized"
        error = when {
            unauthorized -> "登录已失效，请重新登录。"
            apiError != null -> when (apiError.code) {
                "collaboration_disabled" -> "当前会话未开启协作授权，请先开启后再派发。"
                "revision_conflict" -> "当前会话协作授权已变更，请核对授权状态后再操作。"
                "no_recipient" -> "当前账号至少需要 2 个角色才能进行协作，请先新建其他角色。"
                "collaboration_busy" -> "已有协作任务正在执行，请等待完成或中止后再派发。"
                "collaboration_limit" -> "当前会话或账号的协作记录已达上限。"
                "model_not_configured" -> "后台未配置模型，暂不能启动协作任务。"
                "id_conflict" -> "任务编号冲突，请先只读查回当前会话记录。"
                "run_not_found" -> "未找到该协作记录，请核对列表。"
                "session_not_found" -> "当前会话已不存在，请刷新会话列表。"
                "bot_not_found", "invalid_bot_id" -> "角色不可用，请刷新角色列表。"
                "invalid_request" -> "协作任务内容不符合限制（1–$MAX_COLLAB_TASK_CODE_POINTS 字符）。"
                "storage_unavailable" -> "后台存储暂不可用，请稍后刷新核对。"
                "connection_failed" -> fallback
                else -> apiError.message?.takeIf { it.isNotBlank() } ?: fallback
            }
            else -> fallback
        }
        if (unauthorized) onUnauthorized()
    }

    private companion object {
        // Server checks existing run id BEFORE these rejections, so none of these can leave an unrecorded run.
        val DEFINITIVE_START_REJECTIONS = setOf(
            "invalid_request",
            "invalid_bot_id",
            "invalid_session_id",
            "bot_not_found",
            "session_not_found",
            "collaboration_disabled",
            "revision_conflict",
            "model_not_configured",
            "no_recipient",
            "collaboration_busy",
            "collaboration_limit",
        )
    }
}
