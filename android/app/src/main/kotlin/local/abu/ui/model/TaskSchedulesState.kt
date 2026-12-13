package local.abu.ui.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import local.abu.data.TaskException
import local.abu.data.TaskPlan
import local.abu.data.TaskPlanHistory
import local.abu.data.TaskPlanInput
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID

internal enum class PlanKind(val wire: String, val label: String) {
    REMINDER("reminder", "普通提醒（默认）"),
    AI_TASK("ai_task", "AI 定时任务"),
}

internal enum class PlanFrequency(val wire: String, val label: String) {
    ONCE("once", "单次执行"),
    WEEKLY("weekly", "每周重复"),
}

private val PlanDateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")
private val PlanTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private val PlanDateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
private val PlanIdPattern = Regex("[A-Za-z0-9_-]{1,128}")
private val PlanWallTimePattern = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]")

internal fun defaultIanaTimeZone(zone: ZoneId = ZoneId.systemDefault()): String {
    val id = zone.id
    return if (isValidIanaTimeZone(id)) id else "UTC"
}

internal fun isValidIanaTimeZone(raw: String): Boolean {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed.length > 128 || trimmed == "Local" || trimmed.contains("..")) return false
    return runCatching { ZoneId.of(trimmed) }.isSuccess
}

internal fun formatPlanInstant(rfc3339: String?, timeZone: String): String {
    if (rfc3339.isNullOrBlank()) return "—"
    val instant = parseRfc3339OrNull(rfc3339) ?: return rfc3339
    val zone = runCatching { ZoneId.of(timeZone) }.getOrElse { ZoneId.systemDefault() }
    return PlanDateTimeFormatter.withZone(zone).format(instant)
}

internal fun formatWeekdayLabel(weekday: Int?): String = when (weekday) {
    1 -> "周一"
    2 -> "周二"
    3 -> "周三"
    4 -> "周四"
    5 -> "周五"
    6 -> "周六"
    7 -> "周日"
    else -> "每周"
}

internal fun formatPlanLastStatus(status: String?): String = when (status) {
    "baseline" -> "已建立基线"
    "changed" -> "网页有变化"
    "unchanged" -> "无变化"
    "verification" -> "网页要求验证，保留原基线"
    "failed" -> "检查失败，请核对授权和网址"
    "stopped" -> "已停止"
    "interrupted" -> "已中断"
    "reminded" -> "已提醒"
    "queued" -> "已入队执行"
    "missed" -> "已错过"
    "model_not_configured" -> "未配置模型（已跳过）"
    "task_limit" -> "任务队列已满（已跳过）"
    "id_conflict" -> "编号冲突（已跳过）"
    else -> status.orEmpty()
}

/**
 * Manages family-account scheduled task plans (`list`, `create`, `setPaused`, `delete`) and
 * on-demand finished plan history (`history` with cursor pagination). Strictly disabled outside
 * authenticated family-account sessions, guarded against stale bot/identity responses, and never
 * auto-replays uncertain writes.
 */
internal class TaskSchedulesState(
    private val listPlans: suspend (token: String, botId: String) -> List<TaskPlan>,
    private val listPlansScoped: (suspend (String, String, String?, Boolean) -> List<TaskPlan>)? = null,
    private val loadPlanHistoryScoped: (suspend (String, String, String?, String?, Boolean) -> TaskPlanHistory)? = null,
    private val loadHistory: suspend (token: String, botId: String, before: String?) -> TaskPlanHistory,
    private val createPlan: suspend (token: String, input: TaskPlanInput) -> TaskPlan,
    private val setPlanPaused: suspend (token: String, botId: String, id: String, paused: Boolean, sessionId: String?) -> TaskPlan,
    private val deletePlan: suspend (token: String, botId: String, id: String, sessionId: String?) -> Unit,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val clock: () -> Instant = { Instant.now() },
    private val onUnauthorized: (String) -> Unit = {},
) {
    private var activeServerUrl = ""
    private var activeUsername = ""
    private var activeToken = ""
    private var activeAuthMode by mutableStateOf(AuthMode.NONE)
    private var generation = 0L
    private var scopeGeneration = 0L
    private val visitedHistoryCursors = mutableSetOf<String>()

    var selectedBotId by mutableStateOf<String?>(null)
        private set
    /** Non-null when the page was opened from one conversation; new plans inherit it. */
    var sessionContextId by mutableStateOf<String?>(null)
        private set
    var legacyOnly by mutableStateOf(false)
        private set
    var plans by mutableStateOf<List<TaskPlan>>(emptyList())
        private set
    var loaded by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var notice by mutableStateOf<String?>(null)
        private set
    var mutatingPlanId by mutableStateOf<String?>(null)
        private set

    // On-demand finished plan history (never merged into active/paused list or auto-fetched).
    var historyExpanded by mutableStateOf(false)
        private set
    var historyPlans by mutableStateOf<List<TaskPlan>>(emptyList())
        private set
    var historyLoaded by mutableStateOf(false)
        private set
    var historyLoading by mutableStateOf(false)
        private set
    var historyNextBefore by mutableStateOf<String?>(null)
        private set
    var historyError by mutableStateOf<String?>(null)
        private set

    // Create plan form (in-memory only).
    var createMonitor by mutableStateOf(false)
    var monitorUrl by mutableStateOf("")
    var monitorReview by mutableStateOf<TaskPlanInput?>(null)
        private set
    var createBotId by mutableStateOf("")
    var createKind by mutableStateOf(PlanKind.REMINDER)
    var createFrequency by mutableStateOf(PlanFrequency.ONCE)
    var createContent by mutableStateOf("")
    var createTimeZone by mutableStateOf(defaultIanaTimeZone())
    var createOnceDate by mutableStateOf("")
    var createOnceTime by mutableStateOf("")
    var createWeekday by mutableStateOf(1)
    var createWeeklyTime by mutableStateOf("09:00")
    var pendingCreate by mutableStateOf<TaskPlanInput?>(null)
        private set
    var createBusy by mutableStateOf(false)
        private set
    var createError by mutableStateOf<String?>(null)
        private set

    val familyAccountEnabled: Boolean
        get() = activeAuthMode == AuthMode.ACCOUNT &&
            activeToken.isNotBlank() &&
            activeUsername.isNotBlank() &&
            activeServerUrl.isNotBlank()

    val canLoadMoreHistory: Boolean
        get() = familyAccountEnabled && selectedBotId != null && !historyLoading && historyNextBefore != null

    fun setSession(serverUrl: String, username: String, token: String, authMode: AuthMode) {
        val validAccount = authMode == AuthMode.ACCOUNT &&
            serverUrl.isNotBlank() &&
            username.isNotBlank() &&
            token.isNotBlank()
        if (!validAccount) {
            resetSession()
            return
        }
        if (activeServerUrl == serverUrl &&
            activeUsername == username &&
            activeToken == token &&
            activeAuthMode == AuthMode.ACCOUNT
        ) {
            return
        }
        resetSession()
        activeServerUrl = serverUrl
        activeUsername = username
        activeToken = token
        activeAuthMode = AuthMode.ACCOUNT
    }

    fun resetSession() {
        generation++
        scopeGeneration++
        activeServerUrl = ""
        activeUsername = ""
        activeToken = ""
        activeAuthMode = AuthMode.NONE
        plans = emptyList()
        loaded = false
        busy = false
        error = null
        notice = null
        mutatingPlanId = null
        resetHistoryState()
        pendingCreate = null
        createBusy = false
        createError = null
        createContent = ""
        monitorUrl = ""
        createMonitor = false
        monitorReview = null
    }

    /** Invalidates every in-flight plan/history request for a fresh page instance. */
    fun resetScope() {
        scopeGeneration++
        plans = emptyList()
        loaded = false
        busy = false
        error = null
        notice = null
        mutatingPlanId = null
        resetHistoryState()
    }

    fun setSessionContext(sessionId: String?) {
        if (sessionContextId == sessionId && !legacyOnly) return
        monitorReview = null
        sessionContextId = sessionId
        legacyOnly = false
        scopeGeneration++
        plans = emptyList()
        loaded = false
        busy = false
        error = null
        notice = null
        mutatingPlanId = null
        resetHistoryState()
    }

    fun setLegacyView(legacy: Boolean) {
        if (legacyOnly == legacy) return
        legacyOnly = legacy
        scopeGeneration++
        plans = emptyList()
        loaded = false
        busy = false
        error = null
        notice = null
        mutatingPlanId = null
        resetHistoryState()
    }

    private fun matchesPlanScope(plan: TaskPlan, botId: String): Boolean {
        if (plan.input.botId != botId) return false
        return when {
            sessionContextId != null -> plan.input.sessionId == sessionContextId
            legacyOnly -> plan.input.sessionId.isNullOrEmpty()
            else -> true
        }
    }

    private fun scopedFilter(): Boolean = sessionContextId != null || legacyOnly

    fun selectBot(botId: String?): Boolean {
        if (selectedBotId == botId) return false
        selectedBotId = botId
        scopeGeneration++
        plans = emptyList()
        loaded = false
        busy = false
        error = null
        notice = null
        mutatingPlanId = null
        resetHistoryState()
        return true
    }

    private fun resetHistoryState() {
        historyExpanded = false
        historyPlans = emptyList()
        historyLoaded = false
        historyLoading = false
        historyNextBefore = null
        historyError = null
        visitedHistoryCursors.clear()
    }

    fun prepareCreateForm(defaultBotId: String?, now: Instant = clock()) {
        val zoneId = defaultIanaTimeZone()
        val zone = ZoneId.of(zoneId)
        val suggested = now.plus(10, ChronoUnit.MINUTES).atZone(zone)
        createBotId = defaultBotId?.takeIf { it.isNotBlank() } ?: selectedBotId.orEmpty()
        createKind = PlanKind.REMINDER
        createFrequency = PlanFrequency.ONCE
        createContent = ""
        monitorUrl = ""
        createMonitor = false
        monitorReview = null
        createTimeZone = zoneId
        createOnceDate = PlanDateFormatter.format(suggested)
        createOnceTime = PlanTimeFormatter.format(suggested)
        createWeekday = suggested.dayOfWeek.value
        createWeeklyTime = "09:00"
        pendingCreate = null
        createError = null
    }

    fun abandonPendingCreate() {
        if (createBusy) return
        pendingCreate = null
        createError = null
    }

    fun toggleHistoryExpanded(): Boolean {
        if (!familyAccountEnabled || selectedBotId == null) return false
        historyExpanded = !historyExpanded
        return historyExpanded && !historyLoaded && !historyLoading
    }

    suspend fun refresh() {
        if (!familyAccountEnabled || busy) return
        val botId = selectedBotId ?: return
        val gen = generation
        val scope = scopeGeneration
        val tok = activeToken
        busy = true
        error = null
        try {
            val rows = if (scopedFilter() && listPlansScoped != null) {
                listPlansScoped(tok, botId, sessionContextId, legacyOnly)
            } else {
                listPlans(tok, botId)
            }
            currentCoroutineContext().ensureActive()
            if (gen != generation || scope != scopeGeneration) return
            if (rows.any { !matchesPlanScope(it, botId) || it.status == "finished" }) {
                error = "计划列表响应不符合协议，请稍后刷新。"
                return
            }
            plans = rows.distinctBy { it.input.id }
            loaded = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: TaskException) {
            currentCoroutineContext().ensureActive()
            handleFailure(gen, scope, tok, failure) { msg -> error = msg }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (gen == generation && scope == scopeGeneration) {
                error = "无法连接定时计划服务，请检查网络后刷新。"
            }
        } finally {
            if (gen == generation && scope == scopeGeneration) busy = false
        }
    }

    suspend fun loadHistory(refresh: Boolean = false) {
        if (!familyAccountEnabled || historyLoading) return
        val botId = selectedBotId ?: return
        if (!refresh && historyLoaded) return
        val gen = generation
        val scope = scopeGeneration
        val tok = activeToken
        historyLoading = true
        historyError = null
        try {
            val page = if (scopedFilter() && loadPlanHistoryScoped != null) {
                loadPlanHistoryScoped(tok, botId, sessionContextId, null, legacyOnly)
            } else {
                loadHistory(tok, botId, null)
            }
            currentCoroutineContext().ensureActive()
            if (gen != generation || scope != scopeGeneration) return
            if (page.plans.any { !matchesPlanScope(it, botId) || it.status != "finished" }) {
                historyError = "历史计划响应不符合协议，请稍后重试。"
                return
            }
            visitedHistoryCursors.clear()
            historyPlans = page.plans.distinctBy { it.input.id }
            historyNextBefore = page.nextBefore
            historyLoaded = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: TaskException) {
            currentCoroutineContext().ensureActive()
            handleFailure(gen, scope, tok, failure) { msg -> historyError = msg }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (gen == generation && scope == scopeGeneration) {
                historyError = "无法读取已完成计划历史，请稍后重试。"
            }
        } finally {
            if (gen == generation && scope == scopeGeneration) historyLoading = false
        }
    }

    suspend fun loadOlderHistory() {
        if (!familyAccountEnabled || historyLoading) return
        val botId = selectedBotId ?: return
        val cursor = historyNextBefore ?: return
        val gen = generation
        val scope = scopeGeneration
        val tok = activeToken
        historyLoading = true
        historyError = null
        try {
            val page = if (scopedFilter() && loadPlanHistoryScoped != null) {
                loadPlanHistoryScoped(tok, botId, sessionContextId, cursor, legacyOnly)
            } else {
                loadHistory(tok, botId, cursor)
            }
            currentCoroutineContext().ensureActive()
            if (gen != generation || scope != scopeGeneration) return
            if (page.plans.any { !matchesPlanScope(it, botId) || it.status != "finished" }) {
                historyError = "历史计划响应不符合协议，请稍后重试。"
                return
            }
            visitedHistoryCursors.add(cursor)
            val existing = historyPlans.mapTo(HashSet()) { it.input.id }
            val fresh = page.plans.filter { it.input.id !in existing }.distinctBy { it.input.id }
            if (fresh.isNotEmpty()) {
                // Server returns newest-to-oldest within each page; older pages append to the tail.
                historyPlans = historyPlans + fresh
            }
            val candidateNext = page.nextBefore
            val prevNum = cursor.toLongOrNull()
            val nextNum = candidateNext?.toLongOrNull()
            val advanced = candidateNext != null &&
                candidateNext != cursor &&
                candidateNext !in visitedHistoryCursors &&
                (prevNum == null || nextNum == null || nextNum < prevNum)
            historyNextBefore = if (fresh.isEmpty() || !advanced) null else candidateNext
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: TaskException) {
            currentCoroutineContext().ensureActive()
            // Preserve retryable historyNextBefore cursor on error!
            handleFailure(gen, scope, tok, failure) { msg -> historyError = msg }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (gen == generation && scope == scopeGeneration) {
                historyError = "加载更早历史失败，已保留当前分页位置，可点击重试。"
            }
        } finally {
            if (gen == generation && scope == scopeGeneration) historyLoading = false
        }
    }

    fun buildValidatedPlanInput(now: Instant = clock()): Pair<TaskPlanInput?, String?> {
        val botId = createBotId.trim()
        if (!PlanIdPattern.matches(botId)) return null to "请先选择所属角色。"
        val content = createContent
        if (content.isBlank()) return null to "请输入计划内容。"
        if (content.codePointCount(0, content.length) > TaskTextLimit || content.length > 8000) {
            return null to "计划内容最多 $TaskTextLimit 字符，请缩短后再提交。"
        }
        val tz = createTimeZone.trim()
        if (!isValidIanaTimeZone(tz)) {
            return null to "请填写有效的 IANA 时区（例如 Asia/Shanghai 或 UTC）。"
        }
        val zone = ZoneId.of(tz)
        return when (createFrequency) {
            PlanFrequency.ONCE -> {
                val date = runCatching { LocalDate.parse(createOnceDate.trim(), PlanDateFormatter) }.getOrNull()
                    ?: return null to "请按 YYYY-MM-DD 格式填写单次执行日期。"
                val time = runCatching { LocalTime.parse(createOnceTime.trim(), PlanTimeFormatter) }.getOrNull()
                    ?: return null to "请按 HH:mm 格式填写单次执行时间（24 小时制）。"
                val instant = ZonedDateTime.of(date, time, zone).toInstant().truncatedTo(ChronoUnit.SECONDS)
                if (!instant.isAfter(now)) {
                    return null to "单次计划时间必须晚于当前时刻。"
                }
                TaskPlanInput(
                    id = newId(),
                    botId = botId,
                    content = content,
                    kind = createKind.wire,
                    frequency = PlanFrequency.ONCE.wire,
                    timeZone = tz,
                    runAt = instant.toString(),
                    weekday = null,
                    localTime = null,
                    sessionId = sessionContextId,
                ) to null
            }
            PlanFrequency.WEEKLY -> {
                if (createWeekday !in 1..7) return null to "请选择周一至周日中的一天。"
                val wallTime = createWeeklyTime.trim()
                if (!PlanWallTimePattern.matches(wallTime)) {
                    return null to "请按 HH:mm 格式填写每周执行时间（00:00–23:59）。"
                }
                TaskPlanInput(
                    id = newId(),
                    botId = botId,
                    content = content,
                    kind = createKind.wire,
                    frequency = PlanFrequency.WEEKLY.wire,
                    timeZone = tz,
                    runAt = null,
                    weekday = createWeekday,
                    localTime = wallTime,
                    sessionId = sessionContextId,
                ) to null
            }
        }
    }

    fun dismissReview() { monitorReview = null }

    fun reviewMonitor() {
        monitorReview = null
        val url = monitorUrl.trim()
        val time = createWeeklyTime.trim()
        val zone = createTimeZone.trim()
        createError = when {
            !createMonitor || sessionContextId == null || legacyOnly || createBotId != selectedBotId ->
                "请从目标对话的「计划与网页监控」进入。"
            !PlanWallTimePattern.matches(time) || !isValidIanaTimeZone(zone) -> "请核对每天执行的时间和时区。"
            createContent.isBlank() || createContent.codePointCount(0, createContent.length) > 300 ->
                "请填写 1–300 字的变化分析范围。"
            !runCatching {
                val uri = java.net.URI(url)
                url.length <= 2048 && uri.scheme == "https" && uri.host != null && uri.userInfo == null &&
                    uri.fragment == null && uri.port in setOf(-1, 443)
            }.getOrDefault(false) -> "请填写不含账号、口令或片段的公开 HTTPS 地址。"
            else -> null
        }
        if (createError == null) {
            monitorReview = TaskPlanInput(
                newId(), createBotId, createContent.trim(), "web_monitor", "daily", zone,
                localTime = time, sessionId = sessionContextId, targetUrl = url,
            )
        }
    }

    /**
     * Submits a new scheduled plan with client-generated ID idempotency.
     * Never auto-replays on network or storage uncertainty; retains `pendingCreate` so an explicit
     * manual retry reuses the same ID without creating duplicates.
     */
    suspend fun submitCreate(): Boolean {
        if (!familyAccountEnabled || createBusy) return false
        val input = pendingCreate ?: (if (createMonitor) monitorReview ?: return false else run {
            val (validated, validationError) = buildValidatedPlanInput()
            if (validated == null) {
                createError = validationError
                return false
            }
            validated
        })
        if (input.kind == "web_monitor" && (input.sessionId != sessionContextId || input.botId != selectedBotId || legacyOnly)) {
            createError = "请回到原对话核对监控计划。"
            return false
        }
        monitorReview = null
        val gen = generation
        val tok = activeToken
        pendingCreate = input
        createBusy = true
        createError = null
        notice = null
        return try {
            val created = createPlan(tok, input)
            currentCoroutineContext().ensureActive()
            if (gen != generation) return false
            pendingCreate = null
            createContent = ""
            createError = null
            if (selectedBotId == created.input.botId && matchesPlanScope(created, created.input.botId)) {
                plans = listOf(created) + plans.filterNot { it.input == created.input }
                loaded = true
            }
            notice = if (created.input.kind == "web_monitor") {
                "已创建每日网页监控，首次成功读取时建立基线。"
            } else if (created.input.kind == PlanKind.AI_TASK.wire) {
                "已创建 AI 定时任务计划。"
            } else {
                "已创建普通提醒计划（不调用模型）。"
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: TaskException) {
            currentCoroutineContext().ensureActive()
            val unauthorized = failure.code == "unauthorized" || failure.statusCode == 401
            if (unauthorized && gen == generation) {
                resetSession()
                onUnauthorized(tok)
            } else if (gen == generation) {
                val uncertain = failure.code in setOf(
                    "connection_failed",
                    "storage_unavailable",
                    "invalid_response",
                    "response_too_large",
                    "http_error",
                )
                if (!uncertain) {
                    pendingCreate = null
                }
                createError = if (uncertain) {
                    "网络或服务回执不明，无法确认计划是否已创建（未自动重试）。请先刷新列表核对，或点击「用同一编号重试」避免重复创建。"
                } else {
                    failure.scheduleUserMessage()
                }
            }
            false
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (gen == generation) {
                createError = "网络回执不明，无法确认计划是否已创建（未自动重试）。请先刷新列表核对，或点击「用同一编号重试」避免重复创建。"
            }
            false
        } finally {
            if (gen == generation) createBusy = false
        }
    }

    suspend fun setPaused(plan: TaskPlan, paused: Boolean): Boolean {
        if (!familyAccountEnabled || mutatingPlanId != null || busy || plan.status == "finished") return false
        val gen = generation
        val scope = scopeGeneration
        val tok = activeToken
        mutatingPlanId = plan.input.id
        error = null
        notice = null
        return try {
            val updated = setPlanPaused(tok, plan.input.botId, plan.input.id, paused, plan.input.sessionId)
            currentCoroutineContext().ensureActive()
            if (gen != generation || scope != scopeGeneration) return false
            plans = plans.map { if (it.input == plan.input) updated else it }
            notice = if (paused) "已暂停该定时计划。" else "已恢复该定时计划。"
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: TaskException) {
            currentCoroutineContext().ensureActive()
            handleFailure(gen, scope, tok, failure) { msg ->
                if (failure.code == "plan_finished" || failure.code == "plan_not_found") {
                    plans = plans.filterNot { it.input == plan.input }
                }
                error = msg
            }
            false
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (gen == generation && scope == scopeGeneration) {
                error = "网络回执不明，无法确认计划状态是否已更新（未自动重试），请刷新核对。"
            }
            false
        } finally {
            if (gen == generation && scope == scopeGeneration && mutatingPlanId == plan.input.id) {
                mutatingPlanId = null
            }
        }
    }

    suspend fun deletePlan(plan: TaskPlan): Boolean {
        if (!familyAccountEnabled || mutatingPlanId != null || busy) return false
        val gen = generation
        val scope = scopeGeneration
        val tok = activeToken
        mutatingPlanId = plan.input.id
        error = null
        notice = null
        return try {
            deletePlan(tok, plan.input.botId, plan.input.id, plan.input.sessionId)
            currentCoroutineContext().ensureActive()
            if (gen != generation || scope != scopeGeneration) return false
            plans = plans.filterNot { it.input == plan.input }
            notice = "已删除该定时计划。"
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: TaskException) {
            currentCoroutineContext().ensureActive()
            handleFailure(gen, scope, tok, failure) { msg ->
                if (failure.code == "plan_not_found") {
                    plans = plans.filterNot { it.input == plan.input }
                }
                error = msg
            }
            false
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (gen == generation && scope == scopeGeneration) {
                error = "网络回执不明，无法确认计划是否已删除（未自动重试），请刷新核对。"
            }
            false
        } finally {
            if (gen == generation && scope == scopeGeneration && mutatingPlanId == plan.input.id) {
                mutatingPlanId = null
            }
        }
    }

    private fun handleFailure(
        gen: Long,
        scope: Long,
        tok: String,
        failure: TaskException,
        assignError: (String) -> Unit,
    ) {
        val unauthorized = failure.code == "unauthorized" || failure.statusCode == 401
        if (unauthorized && gen == generation) {
            resetSession()
            onUnauthorized(tok)
        } else if (gen == generation && scope == scopeGeneration) {
            assignError(failure.scheduleUserMessage())
        }
    }
}

private fun TaskException.scheduleUserMessage(): String = when (code) {
    "unauthorized" -> "登录已失效，请重新登录。"
    "browser_disabled" -> "服务端浏览器未启用。"
    "browser_not_authorized" -> "该角色没有浏览器授权，请核对后重新创建。"
    "browser_url_not_allowed" -> "网址不在允许范围内，或包含敏感参数。"
    "invalid_plan" -> "定时计划参数无效，请核对时间、时区或内容。"
    "invalid_cursor" -> "历史分页游标无效，请重新展开刷新。"
    "plan_limit" -> "当前角色在用计划已达 100 条上限，请删除或等待部分计划结束后再新建。"
    "plan_finished" -> "该计划已结束，无法暂停或恢复；可在已完成历史中查看。"
    "plan_not_found" -> "找不到该定时计划，可能已被删除，请刷新列表。"
    "bot_not_found", "invalid_bot_id" -> "所选角色不可用，请刷新角色列表后重试。"
    "id_conflict" -> "计划编号与服务端记录冲突，请刷新核对后再新建。"
    "model_not_configured" -> "后台未配置模型，暂不能创建或恢复 AI 定时任务；普通提醒不受影响。"
    "storage_unavailable" -> "后台存储暂不可用，请稍后手动重试。"
    "body_too_large" -> "计划内容过长，请缩短后重试。"
    "connection_failed" -> "无法连接定时计划服务，请检查网络后手动刷新或重试（未自动重试）。"
    "invalid_response", "response_too_large" -> "服务响应不符合协议，请稍后刷新核对。"
    else -> "定时计划操作暂不可用（${statusCode ?: code}），请刷新后重试。"
}
