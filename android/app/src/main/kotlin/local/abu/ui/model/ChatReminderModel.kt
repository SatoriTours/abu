package local.abu.ui.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import local.abu.data.ChatException
import local.abu.data.ReminderDraft
import local.abu.data.TaskException
import local.abu.data.TaskPlan
import local.abu.data.ChatMessage
import local.abu.data.TaskScheduleClient
import local.abu.data.TaskPlanInput
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

private val ReminderDateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")
private val ReminderTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private val ReminderWallTimeRegex = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]")

private val ExplicitCreateReminderRegex = Regex(
    "(?:帮我|请)?(?:设|设置|定|建|新建|创建|加)(?:一个|个)?(?:定时)?提醒",
)
private val ReminderTimeCueRegex = Regex(
    "每(?:周|星期|天)|(?:下|这|本)?(?:周|星期)[一二三四五六日天]|明天|后天|大后天|今天|今晚|今早|明早|明晚|上午|下午|中午|晚上|傍晚|凌晨|半小时|\\d+\\s*(?:点|时|:|：|分钟后?|小时后?|天后?)|\\d{4}[-/年]\\d{1,2}[-/月]\\d{1,2}|\\d{1,2}月\\d{1,2}[日号]",
)
private val ReminderMetaDiscussionRegex = Regex(
    "(?:提醒.*(?:怎么|如何|什么|功能|样式|卡片|原理|逻辑|好不好|好用吗))|(?:(?:谢谢|感谢|多谢).{0,6}提醒)|(?:(?:刚才|刚刚|前面|上面|之前)的?提醒)|(?:提醒我一下.{0,12}(?:刚才|刚刚|前面|上面|说了|聊了|什么))|(?:(?:写|起草|发)(?:一段|一条|个)?提醒(?:大家|别人|用户|客户|同事|注意))",
)
private val ReminderActionVerbAfterSelfRegex = Regex(
    "提醒我(?:去|要|别忘了?|不要忘|记得|买|倒|吃|喝|关|开|交|缴|打|看|做|写|拿|带|还|寄|回|发|约|锁|拔|洗|收|取|领|查|复诊|开会|打卡|体检|续费|出发|起床|睡觉|喂|浇|换|停)",
)

/**
 * Detects explicit user intent to schedule a personal reminder in chat without hijacking
 * ordinary conversation that merely mentions the word "提醒".
 */
internal fun detectReminderIntent(raw: String): Boolean {
    val trimmed = raw.trimChatSpace()
    if (trimmed.isEmpty() || trimmed.codePointCount(0, trimmed.length) > 4000) return false
    if (memoryCommandBody(trimmed) != null) return false
    if (!trimmed.contains("提醒")) return false
    if (ReminderMetaDiscussionRegex.containsMatchIn(trimmed)) return false
    val endsQuestion = trimmed.endsWith("?") || trimmed.endsWith("？")
    if (ExplicitCreateReminderRegex.containsMatchIn(trimmed) && !endsQuestion) return true
    if (trimmed.contains("提醒我")) {
        if (endsQuestion && !ReminderTimeCueRegex.containsMatchIn(trimmed)) return false
        if (ReminderTimeCueRegex.containsMatchIn(trimmed)) return true
        if (ReminderActionVerbAfterSelfRegex.containsMatchIn(trimmed)) return true
    }
    return false
}

internal fun collabReminderPlanId(runId: String): String {
    val safe = runId.filter { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-' }
    val base = if (safe.isEmpty()) "run" else safe
    return ("collab_" + base).take(128)
}

internal fun extractReminderSuggestionContent(rawResult: String): String {
    val cleaned = rawResult.trimChatSpace()
    if (cleaned.isEmpty()) return ""
    val firstParagraph = cleaned.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotEmpty() }
        .orEmpty()
        .ifEmpty { cleaned }
    return truncateCodePoints(firstParagraph, 240)
}

internal data class ReminderConfirmForm(
    val content: String = "",
    val frequency: PlanFrequency? = null,
    val onceDate: String = "",
    val onceTime: String = "",
    val weekday: Int? = null,
    val weeklyTime: String = "",
    val timeZone: String = defaultIanaTimeZone(),
    val editing: Boolean = false,
    val kind: PlanKind = PlanKind.REMINDER,
    val sessionId: String? = null,
) {
    fun missingOrInvalidReasons(now: Instant = Instant.now()): List<String> {
        val reasons = mutableListOf<String>()
        if (content.trimChatSpace().isEmpty()) {
            reasons += if (kind == PlanKind.AI_TASK) "请填写要执行的内容" else "请填写提醒事项"
        } else if (content.codePointCount(0, content.length) > TaskTextLimit) {
            reasons += "提醒事项最多 $TaskTextLimit 字符"
        }
        if (!isValidIanaTimeZone(timeZone)) {
            reasons += "请填写有效的 IANA 时区（如 Asia/Shanghai）"
        }
        when (frequency) {
            null -> reasons += "请选择单次或每周频率"
            PlanFrequency.ONCE -> {
                val date = runCatching { LocalDate.parse(onceDate.trim(), ReminderDateFormatter) }.getOrNull()
                val time = runCatching { LocalTime.parse(onceTime.trim(), ReminderTimeFormatter) }.getOrNull()
                if (date == null) reasons += "请补充执行日期（YYYY-MM-DD）"
                if (time == null) reasons += "请补充执行时间（HH:mm）"
                if (date != null && time != null && isValidIanaTimeZone(timeZone)) {
                    val instant = ZonedDateTime.of(date, time, ZoneId.of(timeZone.trim())).toInstant()
                        .truncatedTo(ChronoUnit.SECONDS)
                    if (!instant.isAfter(now)) {
                        reasons += "单次提醒时间必须晚于当前时刻"
                    }
                }
            }
            PlanFrequency.WEEKLY -> {
                if (weekday !in 1..7) reasons += "请选择每周几（周一至周日）"
                if (!ReminderWallTimeRegex.matches(weeklyTime.trim())) reasons += "请补充每周提醒时间（HH:mm）"
            }
        }
        return reasons
    }

    fun buildPlanInput(planId: String, botId: String, now: Instant = Instant.now()): Pair<TaskPlanInput?, String?> {
        val issues = missingOrInvalidReasons(now)
        if (issues.isNotEmpty()) return null to issues.first()
        val tz = timeZone.trim()
        val zone = ZoneId.of(tz)
        val trimmedContent = content.trimChatSpace()
        return when (requireNotNull(frequency)) {
            PlanFrequency.ONCE -> {
                val date = LocalDate.parse(onceDate.trim(), ReminderDateFormatter)
                val time = LocalTime.parse(onceTime.trim(), ReminderTimeFormatter)
                val instant = ZonedDateTime.of(date, time, zone).toInstant().truncatedTo(ChronoUnit.SECONDS)
                TaskPlanInput(
                    id = planId,
                    botId = botId,
                    content = trimmedContent,
                    kind = kind.wire,
                    sessionId = sessionId,
                    frequency = PlanFrequency.ONCE.wire,
                    timeZone = tz,
                    runAt = instant.toString(),
                    weekday = null,
                    localTime = null,
                ) to null
            }
            PlanFrequency.WEEKLY -> TaskPlanInput(
                id = planId,
                botId = botId,
                content = trimmedContent,
                kind = kind.wire,
                sessionId = sessionId,
                frequency = PlanFrequency.WEEKLY.wire,
                timeZone = tz,
                runAt = null,
                weekday = weekday,
                localTime = weeklyTime.trim(),
            ) to null
        }
    }

    companion object {
        fun fromDraft(
            draft: ReminderDraft,
            timeZone: String,
            now: Instant = Instant.now(),
            sessionId: String? = null,
        ): ReminderConfirmForm {
            val tz = timeZone.takeIf(::isValidIanaTimeZone) ?: defaultIanaTimeZone()
            val zone = ZoneId.of(tz)
            val freq = when (draft.frequency) {
                PlanFrequency.ONCE.wire -> PlanFrequency.ONCE
                PlanFrequency.WEEKLY.wire -> PlanFrequency.WEEKLY
                else -> null
            }
            var onceDate = ""
            var onceTime = ""
            if (draft.runAt != null) {
                runCatching { Instant.parse(draft.runAt).atZone(zone) }.getOrNull()?.let { zdt ->
                    onceDate = ReminderDateFormatter.format(zdt)
                    onceTime = ReminderTimeFormatter.format(zdt)
                }
            }
            val weeklyTime = draft.localTime?.takeIf { ReminderWallTimeRegex.matches(it) }.orEmpty()
            val weekday = draft.weekday?.takeIf { it in 1..7 }
            val initial = ReminderConfirmForm(
                content = draft.content,
                frequency = freq,
                onceDate = onceDate,
                onceTime = onceTime,
                weekday = weekday,
                weeklyTime = weeklyTime,
                timeZone = tz,
                editing = false,
                sessionId = sessionId,
            )
            // Automatically open inline editing when any required field is ambiguous or incomplete.
            return initial.copy(editing = initial.missingOrInvalidReasons(now).isNotEmpty())
        }
    }
}

internal sealed class ReminderCardPhase {
    data object Loading : ReminderCardPhase()
    data class DraftReady(val form: ReminderConfirmForm) : ReminderCardPhase()
    data class Confirmed(val plan: TaskPlan) : ReminderCardPhase() {
        val isAiTask: Boolean get() = plan.input.kind == PlanKind.AI_TASK.wire
        val title: String get() = if (isAiTask) PlanKind.AI_TASK.label else "定时提醒"
    }
    data object Deleted : ReminderCardPhase()
    data class FamilyAccountRequired(val message: String) : ReminderCardPhase()
    data class Error(val message: String, val allowManualDraft: Boolean = false) : ReminderCardPhase()
}

internal data class ReminderCardEntry(
    val planId: String,
    val phase: ReminderCardPhase = ReminderCardPhase.Loading,
    val busy: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
    val uncertainCreateReceipt: Boolean = false,
)

/**
 * Coordinates inline reminder cards in a single chat session (and standalone reminder confirmation
 * from collaboration suggestions). Always verifies existing state via `getPlan` before drafting or
 * retrying, reuses the fixed `planId` for idempotency, and never creates without explicit user confirmation.
 */
internal class ChatReminderCoordinator(
    private val familyAccountEnabled: () -> Boolean,
    private val getPlan: suspend (token: String, botId: String, planId: String) -> TaskPlan?,
    private val fetchDraft: suspend (token: String, botId: String, sessionId: String, messageId: String, timeZone: String) -> ReminderDraft,
    private val createPlan: suspend (token: String, input: TaskPlanInput) -> TaskPlan,
    private val deletePlan: suspend (token: String, botId: String, planId: String) -> Unit,
    private val clock: () -> Instant = { Instant.now() },
    private val defaultTimeZone: () -> String = { defaultIanaTimeZone() },
    private val onUnauthorized: () -> Unit = {},
    private val currentSessionId: () -> String? = { null },
) {
    private val entries = mutableStateMapOf<String, ReminderCardEntry>()
    private var generation = 0L
    private var lastDeliveryId = ""
    private val checkedPlans = mutableSetOf<String>()

    suspend fun reconcileDelivery(
        token: String,
        botId: String,
        sessionId: String,
        delivery: ChatMessage,
        schedules: TaskScheduleClient,
    ) {
        if (token.isBlank() || !familyAccountEnabled() || delivery.taskDeliveryId.isEmpty() ||
            delivery.botId != botId || delivery.sessionId != sessionId
        ) return
        val deliveredAt = parseRfc3339OrNull(delivery.createdAt) ?: return
        if (lastDeliveryId != delivery.taskDeliveryId) {
            lastDeliveryId = delivery.taskDeliveryId
            checkedPlans.clear()
        }
        val gen = generation
        // A delivery only signals that a due plan may have advanced. The exact scoped GET
        // is authoritative; an active weekly plan need not finish when a result arrives.
        for (entry in entries.values.toList()) {
            if (generation != gen || lastDeliveryId != delivery.taskDeliveryId) return
            val before = (entry.phase as? ReminderCardPhase.Confirmed)?.plan ?: continue
            val next = parseRfc3339OrNull(before.nextAt.orEmpty()) ?: continue
            if (entry.busy || before.status != "active" || before.input.kind != PlanKind.AI_TASK.wire ||
                before.input.botId != botId || before.input.sessionId != sessionId || next > deliveredAt
            ) continue
            fun sameDelivery() = generation == gen && lastDeliveryId == delivery.taskDeliveryId
            fun current() = sameDelivery() && entries[entry.planId] === entry
            fun releaseCheck() {
                if (sameDelivery()) checkedPlans.remove(entry.planId)
            }
            if (!current() || !checkedPlans.add(entry.planId)) continue
            try {
                val updated = schedules.get(token, botId, entry.planId, sessionId)
                currentCoroutineContext().ensureActive()
                if (!current()) {
                    releaseCheck()
                    continue
                }
                if (updated?.input != before.input) {
                    entries[entry.planId] = entry.copy(error = "未能核对原定时计划，请刷新卡片。")
                } else if (updated != before) {
                    entries[entry.planId] = entry.copy(
                        phase = ReminderCardPhase.Confirmed(updated), notice = null, error = null,
                    )
                }
            } catch (e: CancellationException) {
                releaseCheck()
                throw e
            } catch (e: TaskException) {
                currentCoroutineContext().ensureActive()
                if (!current()) {
                    releaseCheck()
                    continue
                }
                when {
                    e.statusCode == 401 || e.code == "unauthorized" -> {
                        onUnauthorized()
                        return
                    }
                    e.code == "plan_deleted" -> entries[entry.planId] = ReminderCardEntry(
                        entry.planId, ReminderCardPhase.Deleted,
                    )
                    else -> entries[entry.planId] = entry.copy(error = "暂时无法自动核对计划，请刷新卡片。")
                }
            }
        }
    }

    fun entryOf(planId: String): ReminderCardEntry = entries[planId] ?: ReminderCardEntry(planId)

    fun invalidate() {
        generation++
        lastDeliveryId = ""
        checkedPlans.clear()
        entries.clear()
    }

    suspend fun loadIfNeeded(token: String, botId: String, sessionId: String, messageId: String, planId: String) {
        if (entries.containsKey(planId)) return
        refresh(token, botId, sessionId, messageId, planId)
    }

    suspend fun refresh(
        token: String,
        botId: String,
        sessionId: String,
        messageId: String?,
        planId: String,
        fallbackContent: String = "",
    ) {
        if (!familyAccountEnabled()) {
            entries[planId] = ReminderCardEntry(
                planId = planId,
                phase = ReminderCardPhase.FamilyAccountRequired(
                    "定时提醒计划仅支持家庭账号，当前为开发令牌模式；请登录家庭账号后使用提醒与通知。",
                ),
            )
            return
        }
        val gen = generation
        val prev = entries[planId]
        entries[planId] = (prev ?: ReminderCardEntry(planId)).copy(
            phase = if (prev == null || prev.phase is ReminderCardPhase.Error) ReminderCardPhase.Loading else prev.phase,
            busy = true,
            error = null,
            notice = null,
        )
        try {
            val existing = getPlan(token, botId, planId)
            currentCoroutineContext().ensureActive()
            if (gen != generation) return
            if (existing != null) {
                entries[planId] = ReminderCardEntry(
                    planId = planId,
                    phase = ReminderCardPhase.Confirmed(existing),
                    notice = if (prev?.uncertainCreateReceipt == true) "已核对：该提醒计划已在服务端生效。" else null,
                )
                return
            }
            // Plan does not exist yet: keep user's edited draft if we already have one, else load draft.
            if (prev?.phase is ReminderCardPhase.DraftReady) {
                entries[planId] = prev.copy(
                    busy = false,
                    error = null,
                    uncertainCreateReceipt = false,
                    notice = if (prev.uncertainCreateReceipt) "已核对：服务端尚未创建该提醒，可确认创建。" else null,
                )
                return
            }
            val tz = defaultTimeZone()
            val form = if (messageId != null) {
                val draft = fetchDraft(token, botId, sessionId, messageId, tz)
                currentCoroutineContext().ensureActive()
                if (gen != generation) return
                ReminderConfirmForm.fromDraft(draft, tz, clock(), sessionId)
            } else {
                ReminderConfirmForm(
                    content = fallbackContent,
                    frequency = null,
                    timeZone = tz,
                    editing = true,
                    sessionId = sessionId,
                )
            }
            entries[planId] = ReminderCardEntry(
                planId = planId,
                phase = ReminderCardPhase.DraftReady(form),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: TaskException) {
            currentCoroutineContext().ensureActive()
            if (gen != generation) return
            if (e.code == "plan_deleted") {
                entries[planId] = ReminderCardEntry(planId = planId, phase = ReminderCardPhase.Deleted)
                return
            }
            if (e.code == "unauthorized" || e.statusCode == 401) {
                onUnauthorized()
                entries[planId] = ReminderCardEntry(planId, ReminderCardPhase.Error("登录已失效，请重新登录。"))
                return
            }
            entries[planId] = (prev ?: ReminderCardEntry(planId)).copy(
                phase = prev?.phase?.takeUnless { it is ReminderCardPhase.Loading }
                    ?: ReminderCardPhase.Error("无法查询提醒状态，请检查网络后重试。"),
                busy = false,
                error = taskReminderErrorMessage(e),
            )
        } catch (e: ChatException) {
            currentCoroutineContext().ensureActive()
            if (gen != generation) return
            if (e.code == "unauthorized" || e.statusCode == 401) {
                onUnauthorized()
                entries[planId] = ReminderCardEntry(planId, ReminderCardPhase.Error("登录已失效，请重新登录。"))
                return
            }
            entries[planId] = ReminderCardEntry(
                planId = planId,
                phase = ReminderCardPhase.Error(
                    e.message?.takeIf { it.isNotBlank() } ?: "解析提醒草稿失败，可重试或手动补全提醒内容。",
                    allowManualDraft = true,
                ),
            )
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (gen != generation) return
            entries[planId] = (prev ?: ReminderCardEntry(planId)).copy(
                phase = prev?.phase?.takeUnless { it is ReminderCardPhase.Loading }
                    ?: ReminderCardPhase.Error("无法加载提醒卡片，请检查连接后重试。", allowManualDraft = true),
                busy = false,
                error = "网络异常，请重试。",
            )
        }
    }

    fun openManualDraft(planId: String, initialContent: String, sessionId: String? = currentSessionId()) {
        entries[planId] = ReminderCardEntry(
            planId = planId,
            phase = ReminderCardPhase.DraftReady(
                ReminderConfirmForm(
                    content = initialContent,
                    frequency = PlanFrequency.ONCE,
                    timeZone = defaultTimeZone(),
                    editing = true,
                    sessionId = sessionId,
                ),
            ),
        )
    }

    fun updateForm(planId: String, transform: (ReminderConfirmForm) -> ReminderConfirmForm) {
        val current = entries[planId] ?: return
        val phase = current.phase as? ReminderCardPhase.DraftReady ?: return
        if (current.busy) return
        entries[planId] = current.copy(
            phase = ReminderCardPhase.DraftReady(transform(phase.form)),
            error = null,
        )
    }

    suspend fun confirmCreate(token: String, botId: String, planId: String): TaskPlan? {
        val current = entries[planId] ?: return null
        val phase = current.phase as? ReminderCardPhase.DraftReady ?: return null
        if (current.busy) return null
        if (!familyAccountEnabled()) {
            entries[planId] = current.copy(
                phase = ReminderCardPhase.FamilyAccountRequired(
                    "定时提醒计划仅支持家庭账号，当前为开发令牌模式；请登录家庭账号后使用提醒与通知。",
                ),
            )
            return null
        }
        val (input, validationError) = phase.form.buildPlanInput(planId, botId, clock())
        if (input == null) {
            entries[planId] = current.copy(
                phase = ReminderCardPhase.DraftReady(phase.form.copy(editing = true)),
                error = validationError,
            )
            return null
        }
        val gen = generation
        entries[planId] = current.copy(busy = true, error = null, notice = null)
        return try {
            val created = createPlan(token, input)
            currentCoroutineContext().ensureActive()
            if (gen != generation) return null
            val confirmed = ReminderCardPhase.Confirmed(created)
            entries[planId] = ReminderCardEntry(
                planId = planId,
                phase = confirmed,
                notice = if (confirmed.isAiTask) "AI 定时任务已创建，到点执行并把成功结果发回本会话。"
                else "提醒已创建，到点将记录提醒并支持系统通知。",
            )
            created
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: TaskException) {
            currentCoroutineContext().ensureActive()
            if (gen != generation) return null
            if (e.code == "unauthorized" || e.statusCode == 401) {
                onUnauthorized()
                entries[planId] = current.copy(busy = false, error = "登录已失效，请重新登录。")
                return null
            }
            if (e.code == "id_conflict") {
                // Reconcile read-only with server: the plan may already exist or have been deleted.
                reconcileAfterConflict(token, botId, planId, gen, current)
                return (entries[planId]?.phase as? ReminderCardPhase.Confirmed)?.plan
            }
            val uncertain = e.code in UNCERTAIN_TASK_CODES
            entries[planId] = current.copy(
                busy = false,
                uncertainCreateReceipt = uncertain,
                error = if (uncertain) {
                    "创建回执未确认（未自动重试）。请先「核对状态」确认是否已创建，或用同一编号重试避免重复。"
                } else {
                    taskReminderErrorMessage(e)
                },
            )
            null
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (gen != generation) return null
            entries[planId] = current.copy(
                busy = false,
                uncertainCreateReceipt = true,
                error = "网络回执不明（未自动重试）。请先「核对状态」，或用同一编号重试避免重复创建。",
            )
            null
        }
    }

    private suspend fun reconcileAfterConflict(
        token: String,
        botId: String,
        planId: String,
        gen: Long,
        fallback: ReminderCardEntry,
    ) {
        try {
            val existing = getPlan(token, botId, planId)
            currentCoroutineContext().ensureActive()
            if (gen != generation) return
            entries[planId] = if (existing != null) {
                ReminderCardEntry(
                    planId = planId,
                    phase = ReminderCardPhase.Confirmed(existing),
                    notice = "该计划已存在，未重复创建。",
                )
            } else {
                fallback.copy(busy = false, error = "提醒编号冲突，请刷新核对。")
            }
        } catch (e: TaskException) {
            if (gen != generation) return
            if (e.code == "plan_deleted") {
                entries[planId] = ReminderCardEntry(planId = planId, phase = ReminderCardPhase.Deleted)
            } else {
                entries[planId] = fallback.copy(busy = false, error = "提醒编号冲突，且核对状态失败，请刷新重试。")
            }
        } catch (_: Exception) {
            if (gen != generation) return
            entries[planId] = fallback.copy(busy = false, error = "提醒编号冲突，且核对状态失败，请刷新重试。")
        }
    }

    suspend fun cancelPlan(token: String, botId: String, planId: String): Boolean {
        val current = entries[planId] ?: return false
        val confirmed = current.phase as? ReminderCardPhase.Confirmed ?: return false
        if (current.busy) return false
        val gen = generation
        entries[planId] = current.copy(busy = true, error = null, notice = null)
        return try {
            deletePlan(token, botId, confirmed.plan.input.id)
            currentCoroutineContext().ensureActive()
            if (gen != generation) return false
            entries[planId] = ReminderCardEntry(
                planId = planId,
                phase = ReminderCardPhase.Deleted,
                notice = "已取消该计划。",
            )
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: TaskException) {
            currentCoroutineContext().ensureActive()
            if (gen != generation) return false
            if (e.code == "unauthorized" || e.statusCode == 401) {
                onUnauthorized()
                entries[planId] = current.copy(busy = false, error = "登录已失效，请重新登录。")
                return false
            }
            if (e.code == "plan_not_found" || e.code == "plan_deleted") {
                entries[planId] = ReminderCardEntry(planId = planId, phase = ReminderCardPhase.Deleted)
                return true
            }
            entries[planId] = current.copy(busy = false, error = taskReminderErrorMessage(e))
            false
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (gen != generation) return false
            entries[planId] = current.copy(busy = false, error = "取消回执不明，请点击刷新核对状态。")
            false
        }
    }

    private companion object {
        val UNCERTAIN_TASK_CODES = setOf(
            "connection_failed",
            "storage_unavailable",
            "invalid_response",
            "response_too_large",
            "http_error",
        )
    }
}

internal fun taskReminderErrorMessage(e: TaskException): String = when (e.code) {
    "unauthorized" -> "登录已失效，请重新登录。"
    "invalid_plan" -> "提醒事项、时间或时区不合法，请修改后再确认。"
    "plan_limit" -> "当前角色有效定时计划已达上限，请先清理部分计划。"
    "plan_deleted" -> "该提醒已取消。"
    "plan_not_found" -> "未找到该提醒计划。"
    "bot_not_found", "invalid_bot_id" -> "角色不可用，请刷新角色列表。"
    "storage_unavailable" -> "后台存储暂不可用，请稍后重试。"
    "connection_failed" -> "无法连接提醒服务，请检查网络后重试。"
    else -> "提醒操作暂不可用（${e.statusCode ?: e.code}），请重试。"
}
