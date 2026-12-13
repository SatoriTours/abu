package local.abu.ui.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import local.abu.data.TaskDetail
import local.abu.data.TaskException
import local.abu.data.TaskList
import local.abu.data.TaskRecord
import local.abu.data.TaskStatus
import java.util.UUID

internal const val TaskTextLimit = 4000

internal data class TaskKey(val botId: String, val id: String)
internal val TaskRecord.key get() = TaskKey(botId, id)

internal class TasksState(
    private val loadTasks: suspend (token: String, botId: String?, before: String?) -> TaskList,
    private val createTask: suspend (String, String, String, String) -> TaskDetail,
    private val loadScopedTasks: (suspend (String, String?, String?, Boolean, String?) -> TaskList)? = null,
    private val createTaskScoped: (suspend (String, String, String, String, String?) -> TaskDetail)? = null,
    private val cancelTask: suspend (String, String, String) -> TaskDetail,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val onUnauthorized: (String) -> Unit = {},
) {
    data class Submission(val id: String, val content: String, val botId: String, val fromDraft: Boolean)
    enum class Operation { REFRESH, LOAD_OLDER, SUBMIT, CANCEL }

    private var activeToken by mutableStateOf("")
    private var generation = 0
    private var scopeGeneration = 0
    private var refreshRequested = false
    private val visitedCursors = mutableSetOf<String>()

    var tasks by mutableStateOf(emptyList<TaskRecord>())
        private set
    var nextBefore by mutableStateOf<String?>(null)
        private set
    var loaded by mutableStateOf(false)
        private set
    private val drafts = mutableStateMapOf<String, String>()
    var selectedBotId by mutableStateOf<String?>(null)
        private set
    val draft get() = drafts[selectedBotId].orEmpty()
    /** Non-null when a conversation-scoped task page is open; other sessions must stay invisible. */
    var sessionFilter by mutableStateOf<String?>(null)
        private set
    var legacyOnly by mutableStateOf(false)
        private set
    val visibleTasks get() = tasks.filter { task ->
        (selectedBotId == null || task.botId == selectedBotId) &&
            when {
                sessionFilter != null -> task.sessionId == sessionFilter
                legacyOnly -> task.sessionId.isEmpty()
                else -> true
            }
    }
    /** Legacy tasks without a conversation remain reachable from their own history entry. */
    val legacyTasks get() = tasks.filter { task ->
        (selectedBotId == null || task.botId == selectedBotId) && task.sessionId.isEmpty()
    }

    /** Invalidates every in-flight request even when the same filter is re-opened. */
    fun resetScope() {
        scopeGeneration++
        tasks = emptyList()
        nextBefore = null
        visitedCursors.clear()
        loaded = false
        refreshRequested = false
        operation = null
        error = null
        loadOlderError = null
    }

    fun applySessionFilter(sessionId: String?, legacy: Boolean = false) {
        if (sessionFilter == sessionId && legacyOnly == legacy) return
        sessionFilter = sessionId
        legacyOnly = legacy
        scopeGeneration++
        tasks = emptyList()
        nextBefore = null
        visitedCursors.clear()
        loaded = false
        refreshRequested = false
        operation = null
        error = null
        loadOlderError = null
    }
    var pending by mutableStateOf<Submission?>(null)
        private set
    var operation by mutableStateOf<Operation?>(null)
        private set
    var modelConfigured by mutableStateOf<Boolean?>(null)
        private set
    var storageAvailable by mutableStateOf<Boolean?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var loadOlderError by mutableStateOf<String?>(null)
        private set

    val hasToken get() = activeToken.isNotBlank()
    val busy get() = operation != null
    val hasMore get() = nextBefore != null
    val canLoadOlder get() = hasToken && !busy && hasMore
    val draftLength get() = draft.codePointCount(0, draft.length)
    private val canWrite get() = hasToken && !busy && storageAvailable == true
    private val canCreate get() = canWrite && modelConfigured == true
    val canSubmit get() = selectedBotId?.let(::canSubmitFor) == true
    fun canSubmitFor(botId: String): Boolean {
        if (!canCreate) return false
        pending?.let { return it.botId == botId }
        if (selectedBotId != botId) return false
        val value = drafts[botId].orEmpty()
        return value.isNotBlank() && value.codePointCount(0, value.length) <= TaskTextLimit
    }

    fun selectBot(botId: String?): Boolean {
        if (selectedBotId == botId) return false
        selectedBotId = botId
        scopeGeneration++
        refreshRequested = false
        tasks = emptyList()
        nextBefore = null
        visitedCursors.clear()
        loaded = false
        error = null
        loadOlderError = null
        if (operation == Operation.REFRESH || operation == Operation.LOAD_OLDER) {
            operation = null
        }
        return true
    }

    fun setToken(value: String) {
        if (activeToken == value) return
        activeToken = value
        resetSessionState()
    }

    fun resetSession(nextToken: String = "") {
        activeToken = nextToken
        resetSessionState()
    }

    private fun resetSessionState() {
        // A→B→A also starts a new session; a late reply belongs only to its original session.
        generation++
        scopeGeneration++
        refreshRequested = false
        tasks = emptyList()
        nextBefore = null
        visitedCursors.clear()
        loaded = false
        drafts.clear()
        selectedBotId = null
        pending = null
        operation = null
        modelConfigured = null
        storageAvailable = null
        error = null
        loadOlderError = null
    }

    fun edit(value: String) {
        val botId = selectedBotId ?: return
        if (!busy && (pending == null || pending?.botId != botId)) drafts[botId] = value
    }

    fun abandon() {
        if (busy || pending == null) return
        pending = null
        error = null
    }

    fun canCancel(task: TaskRecord) =
        !task.webMonitor && canWrite && (task.status == TaskStatus.QUEUED || task.status == TaskStatus.RUNNING)

    fun canRerun(task: TaskRecord) =
        !task.webMonitor && canCreate && pending == null && when (task.status) {
            TaskStatus.FAILED, TaskStatus.INTERRUPTED, TaskStatus.CANCELLED -> true
            else -> false
        }

    private fun matchesBot(task: TaskRecord, botId: String?): Boolean =
        botId == null || task.botId == botId

    private fun matchesScope(task: TaskRecord, botId: String?): Boolean {
        if (!matchesBot(task, botId)) return false
        return when {
            sessionFilter != null -> task.sessionId == sessionFilter
            legacyOnly -> task.sessionId.isEmpty()
            else -> true
        }
    }

    suspend fun refresh() {
        if (!hasToken) return
        if (busy) {
            if (operation != Operation.REFRESH && operation != Operation.LOAD_OLDER) refreshRequested = true
            return
        }
        refreshRequested = false
        val scopeBot = selectedBotId
        var serverFiltered = false
        perform(Operation.REFRESH, scoped = true, request = { token ->
            if ((sessionFilter != null || legacyOnly) && loadScopedTasks != null) {
                serverFiltered = true
                loadScopedTasks(token, scopeBot, sessionFilter, legacyOnly, null)
            } else {
                loadTasks(token, scopeBot, null)
            }
        }) { response ->
            if (response.tasks.any { if (serverFiltered) !matchesScope(it, scopeBot) else !matchesBot(it, scopeBot) }) {
                throw TaskException("invalid_response")
            }
            tasks = response.tasks.distinctBy { it.key }
            nextBefore = response.nextBefore
            visitedCursors.clear()
            loaded = true
            modelConfigured = response.modelConfigured
            storageAvailable = response.storageAvailable
        }
    }

    suspend fun loadOlder() {
        if (!hasToken || busy) return
        val cursor = nextBefore ?: return
        val scopeBot = selectedBotId
        var serverFiltered = false
        perform(Operation.LOAD_OLDER, scoped = true, request = { token ->
            if ((sessionFilter != null || legacyOnly) && loadScopedTasks != null) {
                serverFiltered = true
                loadScopedTasks(token, scopeBot, sessionFilter, legacyOnly, cursor)
            } else {
                loadTasks(token, scopeBot, cursor)
            }
        }) { response ->
            if (response.tasks.any { if (serverFiltered) !matchesScope(it, scopeBot) else !matchesBot(it, scopeBot) }) {
                throw TaskException("invalid_response")
            }
            visitedCursors.add(cursor)
            val existingKeys = tasks.mapTo(HashSet()) { it.key }
            val fresh = response.tasks.filter { it.key !in existingKeys }.distinctBy { it.key }
            if (fresh.isNotEmpty()) {
                tasks = fresh + tasks
            }
            modelConfigured = response.modelConfigured
            storageAvailable = response.storageAvailable
            val candidateNext = response.nextBefore
            val prevSeq = cursor.toLongOrNull()
            val nextSeq = candidateNext?.toLongOrNull()
            val advanced = candidateNext != null &&
                candidateNext != cursor &&
                candidateNext !in visitedCursors &&
                (prevSeq == null || nextSeq == null || nextSeq < prevSeq)
            nextBefore = if (fresh.isEmpty() || !advanced) null else candidateNext
        }
    }

    suspend fun submit(botId: String) {
        if (!canSubmitFor(botId)) return
        submit(pending ?: Submission(newId(), drafts[botId].orEmpty(), botId, fromDraft = true))
    }

    suspend fun rerun(key: TaskKey) {
        val task = tasks.firstOrNull { it.key == key } ?: return
        if (!canRerun(task)) return
        submit(Submission(newId(), task.content, task.botId, fromDraft = false))
    }

    private suspend fun submit(submission: Submission) {
        pending = submission
        val session = sessionFilter.takeUnless { legacyOnly }
        perform(Operation.SUBMIT, scoped = true, request = {
            if (session != null && createTaskScoped != null) {
                createTaskScoped(it, submission.id, submission.content, submission.botId, session)
            } else {
                createTask(it, submission.id, submission.content, submission.botId)
            }
        }) { response ->
            if (response.task.key != TaskKey(submission.botId, submission.id) || response.task.content != submission.content ||
                !matchesScope(response.task, submission.botId)
            ) {
                throw TaskException("invalid_response")
            }
            update(response)
            if (submission.fromDraft) drafts.remove(submission.botId)
            pending = null
        }
    }

    suspend fun cancel(key: TaskKey) {
        val task = tasks.firstOrNull { it.key == key } ?: return
        if (!canCancel(task)) return
        perform(Operation.CANCEL, scoped = true, request = { cancelTask(it, key.id, key.botId) }) { response ->
            if (response.task.key != key || !matchesScope(response.task, selectedBotId)) {
                throw TaskException("invalid_response")
            }
            update(response)
        }
    }

    private fun update(response: TaskDetail) {
        modelConfigured = response.modelConfigured
        storageAvailable = response.storageAvailable
        if (selectedBotId != null && response.task.botId != selectedBotId) return
        val index = tasks.indexOfFirst { it.key == response.task.key }
        tasks = if (index == -1) {
            tasks + response.task
        } else {
            tasks.toMutableList().apply { this[index] = response.task }
        }
    }

    private suspend fun <T> perform(
        kind: Operation,
        scoped: Boolean,
        request: suspend (String) -> T,
        apply: (T) -> Unit,
    ) {
        val session = generation
        val scope = scopeGeneration
        val currentToken = activeToken
        fun stillValid() = session == generation && (!scoped || scope == scopeGeneration)
        operation = kind
        error = null
        loadOlderError = null
        try {
            val response = request(currentToken)
            currentCoroutineContext().ensureActive()
            if (stillValid()) apply(response)
        } catch (failure: TaskException) {
            currentCoroutineContext().ensureActive()
            val unauthorized = failure.code == "unauthorized" || failure.statusCode == 401
            if (unauthorized && session == generation) {
                tasks = emptyList()
                nextBefore = null
                visitedCursors.clear()
                loaded = false
                modelConfigured = null
                storageAvailable = null
                error = failure.userMessage()
                onUnauthorized(currentToken)
            } else if (stillValid()) {
                when (failure.code) {
                    "model_not_configured" -> modelConfigured = false
                    "storage_unavailable" -> storageAvailable = false
                }
                val message = failure.userMessage()
                error = message
                if (kind == Operation.LOAD_OLDER) loadOlderError = message
            }
        } finally {
            if (stillValid() && operation == kind) operation = null
        }
        if (stillValid() && refreshRequested) refresh()
    }
}

private fun TaskException.userMessage(): String = when (code) {
    "unauthorized" -> "登录已失效或凭证无效，请重新登录。"
    "invalid_task", "body_too_large" -> "服务没有接受这段文字，请核对任务正文。"
    "task_not_found" -> "找不到这条任务，请刷新记录。"
    "bot_not_found", "invalid_bot_id" -> "所选角色不可用，请刷新角色列表或切换范围。"
    "id_conflict" -> "任务编号与服务器记录冲突，请先刷新核对。"
    "task_limit" -> "排队或执行中的任务已达服务上限，请等待部分任务完成或取消后再试。"
    "model_not_configured" -> "后台未配置模型，暂不能执行任务。"
    "storage_unavailable" -> "任务存储不可写，请修复后台存储后刷新。"
    "shutting_down" -> "后台正在关闭，恢复后请刷新。"
    "connection_failed" -> "无法连接任务服务，请检查后台与设备连接后重试。"
    "invalid_response", "response_too_large" -> "无法读取任务服务的响应，请刷新或重试。"
    else -> "任务服务暂不可用，请刷新或重试。"
}
