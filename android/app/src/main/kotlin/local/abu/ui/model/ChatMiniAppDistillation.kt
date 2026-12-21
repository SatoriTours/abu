package local.abu.ui.model

import local.abu.data.ChatMessage
import local.abu.data.GeneratedDraftPhase
import local.abu.data.GeneratedJob
import local.abu.miniapps.todoIdentity

internal const val GENERATED_REQUEST_MAX_CODE_POINTS = 4000
internal const val GENERATED_NAME_MAX_CODE_POINTS = 80
internal const val GENERATED_REQUEST_EDITOR_MAX_CODE_POINTS = 16000
internal const val GENERATED_NAME_EDITOR_MAX_CODE_POINTS = 160

private val MODEL_HTTP_ERROR_PATTERN = Regex("^model_http_[1-5][0-9]{2}$")
private val GENERIC_SESSION_TITLES = setOf("默认对话", "对话")

internal fun codePointLength(text: String): Int = text.codePointCount(0, text.length)

internal fun hasLoneSurrogate(text: String): Boolean {
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c.isHighSurrogate()) {
            if (i + 1 >= text.length || !text[i + 1].isLowSurrogate()) return true
            i += 2
        } else if (c.isLowSurrogate()) {
            return true
        } else {
            i += 1
        }
    }
    return false
}

/**
 * Truncates [text] to at most [maxCodePoints] Unicode code points without ever splitting a
 * UTF-16 surrogate pair into a half code point.
 */
internal fun truncateToCodePoints(text: String, maxCodePoints: Int, ellipsis: String = ""): String {
    if (maxCodePoints <= 0) return ""
    val total = codePointLength(text)
    if (total <= maxCodePoints) return text
    val ellipsisCp = codePointLength(ellipsis)
    val keep = (maxCodePoints - ellipsisCp).coerceAtLeast(0)
    if (keep == 0) {
        return if (ellipsisCp <= maxCodePoints) ellipsis else ""
    }
    val endIndex = text.offsetByCodePoints(0, keep)
    return text.substring(0, endIndex) + ellipsis
}

internal data class RequestTrimResult(
    val text: String,
    val wasTrimmed: Boolean,
    val originalCodePoints: Int,
    val resultCodePoints: Int,
)

internal fun trimRequestToLimit(
    text: String,
    maxCodePoints: Int = GENERATED_REQUEST_MAX_CODE_POINTS,
): RequestTrimResult {
    val original = codePointLength(text)
    if (original <= maxCodePoints) {
        return RequestTrimResult(text, wasTrimmed = false, originalCodePoints = original, resultCodePoints = original)
    }
    val trimmed = truncateToCodePoints(text, maxCodePoints, ellipsis = "…")
    return RequestTrimResult(
        text = trimmed,
        wasTrimmed = true,
        originalCodePoints = original,
        resultCodePoints = codePointLength(trimmed),
    )
}

internal data class ChatDistillationTurn(
    val messageId: String,
    val question: String,
    val answer: String?,
    val createdAt: String = "",
)

internal data class ChatDistillationContext(
    val identity: String,
    val botId: String,
    val botName: String,
    val sessionId: String,
    val sessionTitle: String,
    val turns: List<ChatDistillationTurn>,
) {
    fun matches(identity: String, botId: String?, sessionId: String? = null): Boolean =
        this.identity.isNotEmpty() &&
            this.identity == identity &&
            this.botId == botId &&
            (sessionId == null || this.sessionId == sessionId)

    val suggestedAppName: String?
        get() {
            val trimmed = sessionTitle.trim()
            if (trimmed.isEmpty() || trimmed in GENERIC_SESSION_TITLES) return null
            if (codePointLength(trimmed) > GENERATED_NAME_MAX_CODE_POINTS || hasLoneSurrogate(trimmed)) return null
            return trimmed
        }
}

/**
 * Extracts only confirmed Q&A turns belonging strictly to the current account token, role, and
 * session. Never includes other sessions, other roles, system instructions, composer drafts,
 * active streaming text, or interrupted/failed replies.
 */
internal fun extractChatDistillationContext(
    token: String,
    botId: String,
    botName: String,
    sessionId: String,
    sessionTitle: String,
    messages: List<ChatMessage>,
    activeStreamingMessageId: String? = null,
): ChatDistillationContext {
    if (token.isBlank() || botId.isBlank() || sessionId.isBlank()) {
        return ChatDistillationContext("", botId, botName, sessionId, sessionTitle, emptyList())
    }
    val identity = todoIdentity(token)
    val turns = messages.mapNotNull { msg ->
        if (msg.botId != botId || msg.sessionId != sessionId || msg.isDocumentTurn) return@mapNotNull null
        if (msg.id == activeStreamingMessageId || msg.replyStatus == "running") return@mapNotNull null
        val question = msg.content.trim()
        if (question.isEmpty()) return@mapNotNull null
        val answer = if (msg.replyStatus == "completed") {
            msg.reply.trim().takeIf { it.isNotEmpty() }
        } else {
            null
        }
        ChatDistillationTurn(
            messageId = msg.id,
            question = question,
            answer = answer,
            createdAt = msg.createdAt,
        )
    }
    return ChatDistillationContext(
        identity = identity,
        botId = botId,
        botName = botName.ifBlank { botId },
        sessionId = sessionId,
        sessionTitle = sessionTitle.ifBlank { "对话" },
        turns = turns,
    )
}

internal fun composeDistilledRequest(
    context: ChatDistillationContext,
    selectedTurnIds: Set<String>,
    action: GenerationAction,
    targetAppName: String?,
): String {
    val chosen = context.turns.filter { it.messageId in selectedTurnIds }
    if (chosen.isEmpty()) return ""
    val header = when (action) {
        GenerationAction.UPDATE -> {
            val appLabel = targetAppName?.trim().orEmpty()
            if (appLabel.isNotEmpty()) {
                "请基于以下当前对话中已确认的讨论内容，为小程序「$appLabel」生成新版本："
            } else {
                "请基于以下当前对话中已确认的讨论内容，为已选小程序生成新版本："
            }
        }
        else -> "请根据以下当前对话中已确认的讨论内容，生成一个可独立长期使用的小程序："
    }
    val body = chosen.joinToString("\n\n") { turn ->
        if (turn.answer != null) {
            "用户：\n${turn.question}\n${context.botName}：\n${turn.answer}"
        } else {
            "用户：\n${turn.question}"
        }
    }
    return "$header\n\n$body"
}

internal fun selectInitialDistillationTurnIds(
    context: ChatDistillationContext,
    action: GenerationAction,
    targetAppName: String?,
    focusedMessageId: String? = null,
): Set<String> {
    if (context.turns.isEmpty()) return emptySet()
    if (focusedMessageId != null && context.turns.any { it.messageId == focusedMessageId }) {
        return setOf(focusedMessageId)
    }
    val selected = LinkedHashSet<String>()
    for (turn in context.turns.asReversed()) {
        val candidate = selected + turn.messageId
        val composed = composeDistilledRequest(context, candidate, action, targetAppName)
        if (codePointLength(composed) <= GENERATED_REQUEST_MAX_CODE_POINTS) {
            selected.add(turn.messageId)
        } else if (selected.isEmpty()) {
            // Keep the newest turn visible even when over 4000 code points so overflow and trim controls are explicit.
            selected.add(turn.messageId)
            break
        } else {
            break
        }
    }
    return selected
}

internal enum class GeneratedJobFailureCategory {
    TIMEOUT,
    INVALID_OUTPUT,
    SERVICE_UNAVAILABLE,
    STORAGE_LIMIT,
    INTERRUPTED,
    CANCELLED,
}

internal data class GeneratedJobFailureInfo(
    val category: GeneratedJobFailureCategory,
    val title: String,
    val detail: String,
    val nextStepHint: String,
)

/**
 * Classifies a non-ready generation job using only fixed, sanitized backend error codes.
 * Raw model text, upstream response bodies, and unknown error strings are never echoed.
 */
internal fun classifyGeneratedJobFailure(job: GeneratedJob): GeneratedJobFailureInfo {
    if (job.summary.status == "cancelled") {
        return GeneratedJobFailureInfo(
            category = GeneratedJobFailureCategory.CANCELLED,
            title = "任务已取消",
            detail = "本次任务已取消，没有生成可用清单，也不能发布。",
            nextStepHint = "「刷新原任务」仅查询此记录，不会调用 AI；如需重试，请点击「用原需求新建任务（再次请求 AI）」。",
        )
    }
    if (job.summary.status == "interrupted" || job.error == "interrupted") {
        return GeneratedJobFailureInfo(
            category = GeneratedJobFailureCategory.INTERRUPTED,
            title = "任务已中断",
            detail = "后台重启或关闭中断了此任务，系统未自动重发模型请求，也没有可用清单。",
            nextStepHint = "「刷新原任务」仅查看当前状态，不会调用 AI；如需继续，请点击「用原需求新建任务（再次请求 AI）」。",
        )
    }
    return when (val code = job.error) {
        "model_timeout" -> GeneratedJobFailureInfo(
            category = GeneratedJobFailureCategory.TIMEOUT,
            title = "等待模型超时",
            detail = "模型在限定时间内未返回完整结果。本次任务没有可用清单、不可发布，也不会自动重发。",
            nextStepHint = "「刷新原任务」仅查询当前状态，不会调用 AI；如需重试，请点击「用原需求新建任务（再次请求 AI）」。",
        )
        "invalid_generated_output",
        "model_output_truncated",
        "model_incomplete_output",
        "model_invalid_response",
        -> GeneratedJobFailureInfo(
            category = GeneratedJobFailureCategory.INVALID_OUTPUT,
            title = "返回内容未通过校验",
            detail = "模型返回内容不完整或不符合安全与格式要求，已拒绝生成清单且不可发布。",
            nextStepHint = "「刷新原任务」不会调用 AI；请点击「用原需求新建任务（再次请求 AI）」，可精简或修改需求后再提交。",
        )
        "generated_storage_limit" -> GeneratedJobFailureInfo(
            category = GeneratedJobFailureCategory.STORAGE_LIMIT,
            title = "后台存储空间已达上限",
            detail = "后台生成任务存储空间已满，无法保存本次结果。",
            nextStepHint = "「刷新原任务」仅查询状态；请先检查后台存储后再决定是否新建任务。",
        )
        "model_connection_failed",
        "model_failed",
        -> serviceUnavailableFailure()
        else -> {
            if (code != null && MODEL_HTTP_ERROR_PATTERN.matches(code)) {
                serviceUnavailableFailure()
            } else {
                serviceUnavailableFailure()
            }
        }
    }
}

private fun serviceUnavailableFailure() = GeneratedJobFailureInfo(
    category = GeneratedJobFailureCategory.SERVICE_UNAVAILABLE,
    title = "服务暂不可用",
    detail = "模型服务当前不可用或连接中断。本次任务没有可用清单、不可发布，也不会自动重发。",
    nextStepHint = "「刷新原任务」仅查询此任务状态，不会调用 AI；稍后可点击「用原需求新建任务（再次请求 AI）」。",
)

internal sealed interface PendingFormReplace {
    data class ToggleTurn(val messageId: String) : PendingFormReplace
    data object SelectAll : PendingFormReplace
    data object ClearSelection : PendingFormReplace
    data object RestoreSelected : PendingFormReplace
    data object TrimToLimit : PendingFormReplace
    data class SwitchMode(val action: GenerationAction, val target: local.abu.data.GeneratedApp?) : PendingFormReplace
}

internal data class FormReplacePrompt(
    val title: String,
    val message: String,
    val confirmLabel: String,
)

internal fun describeFormReplace(action: PendingFormReplace, form: GenerationForm): FormReplacePrompt {
    val blankManual = form.request.isBlank()
    return when (action) {
        is PendingFormReplace.ToggleTurn -> {
            val removing = action.messageId in form.selectedTurnIds
            FormReplacePrompt(
                title = if (blankManual) "重新填充已清空的需求？" else "替换当前手工需求？",
                message = if (blankManual) {
                    "当前「需求说明」已被你手工清空；调整引用问答后将按新勾选重新填充内容。取消将保留当前空稿、勾选和模式，不会调用 AI。"
                } else if (removing) {
                    "取消勾选这条问答后，将按剩余已选问答重新生成「需求说明」，覆盖你当前手工编辑的内容。取消将保留当前原文、勾选和模式，不会调用 AI。"
                } else {
                    "勾选这条问答后，将按新的已选问答重新生成「需求说明」，覆盖你当前手工编辑的内容。取消将保留当前原文、勾选和模式，不会调用 AI。"
                },
                confirmLabel = if (blankManual) "确认重新填充" else "确认替换",
            )
        }
        PendingFormReplace.SelectAll -> FormReplacePrompt(
            title = if (blankManual) "重新填充已清空的需求？" else "替换当前手工需求？",
            message = if (blankManual) {
                "当前「需求说明」已被你手工清空；全选会话问答后将重新填充内容。取消将保留当前空稿、勾选和模式，不会调用 AI。"
            } else {
                "全选当前会话问答后，将重新生成「需求说明」，覆盖你当前手工编辑的内容。取消将保留当前原文、勾选和模式，不会调用 AI。"
            },
            confirmLabel = if (blankManual) "确认重新填充" else "确认替换",
        )
        PendingFormReplace.ClearSelection -> FormReplacePrompt(
            title = if (blankManual) "清空已选引用？" else "清空引用并清空手工需求？",
            message = if (blankManual) {
                "清空引用将取消已选问答并重置需求为空。取消将保留当前空稿、勾选和模式，不会调用 AI。"
            } else {
                "清空引用会同时移除已选问答与当前手工编辑的「需求说明」。取消将保留当前原文、勾选和模式，不会调用 AI。"
            },
            confirmLabel = "确认清空",
        )
        PendingFormReplace.RestoreSelected -> FormReplacePrompt(
            title = "重置为已选问答？",
            message = if (blankManual) {
                "当前「需求说明」已被你手工清空；确认后将按当前已选问答重新填充内容。取消将保留当前空稿、勾选和模式，不会调用 AI。"
            } else {
                "将按当前已选问答重新生成「需求说明」，覆盖你当前手工编辑的内容。取消将保留当前原文、勾选和模式，不会调用 AI。"
            },
            confirmLabel = "确认重置",
        )
        PendingFormReplace.TrimToLimit -> FormReplacePrompt(
            title = "裁剪当前手工需求？",
            message = "将按 $GENERATED_REQUEST_MAX_CODE_POINTS 字符上限保留前段内容并截去超出部分（不截断单个字符）。取消将保留当前完整原文，不会调用 AI。",
            confirmLabel = "确认裁剪",
        )
        is PendingFormReplace.SwitchMode -> {
            val destination = when (action.action) {
                GenerationAction.NEW -> "新建小程序"
                GenerationAction.UPDATE -> action.target?.let { "更新「${it.name}」" } ?: "更新已选应用"
                GenerationAction.SUGGEST -> "AI 数据建议"
            }
            val hasQuotes = form.chatContext != null && form.selectedTurnIds.isNotEmpty()
            FormReplacePrompt(
                title = "切换为$destination？",
                message = when {
                    blankManual && hasQuotes ->
                        "当前「需求说明」已被你手工清空；确认切换为$destination 后将按已选问答为新目标重新填充内容。取消将保留原模式、名称和当前空稿，不会调用 AI。"
                    blankManual ->
                        "当前「需求说明」已被你手工清空；确认切换为$destination 后仍保持为空稿，提交前需填写需求。取消将保留原模式、名称和当前空稿，不会调用 AI。"
                    hasQuotes ->
                        "当前「需求说明」包含手工编辑，直接切换可能把旧模式或旧目标的表述带给新目标。确认后将切换为$destination，并按已选问答为新目标重新生成需求说明；取消将保留原模式、名称和手写需求，不会调用 AI。"
                    else ->
                        "当前「需求说明」包含手工编辑，请确认是否切换为$destination，并在提交前核对需求说明中不含旧模式或旧目标的表述。取消将保留原模式、名称和手写需求，不会调用 AI。"
                },
                confirmLabel = if (hasQuotes) "切换并重建需求" else "确认切换",
            )
        }
    }
}

internal enum class DraftProgressStreamStatus {
    IDLE,
    CONNECTING,
    LIVE,
    ENDED_TERMINAL,
    UNSUPPORTED,
    DISCONNECTED,
}

internal data class DraftProgressState(
    val jobId: String,
    val phase: GeneratedDraftPhase? = null,
    val streamStatus: DraftProgressStreamStatus = DraftProgressStreamStatus.IDLE,
    val verifyingTerminal: Boolean = false,
)

internal data class DraftProgressPresentation(
    val title: String,
    val detail: String,
    val connectionNote: String?,
)

/**
 * Formats only real observed draft phases and stream states without synthetic percentages or
 * partial generated content.
 */
internal fun describeDraftProgress(state: DraftProgressState): DraftProgressPresentation {
    val (title, detail) = when (state.phase) {
        GeneratedDraftPhase.QUEUED ->
            "排队中" to "任务已进入后台队列，等待开始执行。"
        GeneratedDraftPhase.WAITING ->
            "等待模型返回正文" to "已向模型发出请求，正在等待首段有效正文，暂未收到代码内容。"
        GeneratedDraftPhase.RECEIVING ->
            "正在接收代码" to "已收到模型返回的首段有效正文，正在持续接收完整内容；未通过校验前不会渲染半成品。"
        GeneratedDraftPhase.VALIDATING ->
            "正在校验生成结果" to "模型已返回完整回复，后台正在校验三文件格式与安全边界，暂不可预览。"
        GeneratedDraftPhase.READY -> when {
            state.verifyingTerminal ->
                "生成就绪，正在核对清单" to "后台已落盘，正在读取任务详情核实资源指纹与清单，核实后才可预览。"
            state.streamStatus == DraftProgressStreamStatus.DISCONNECTED ->
                "生成已就绪，待核实清单" to "任务已到达就绪阶段，但核实详情失败；请点击「刷新原任务」核实清单后再预览。"
            else ->
                "已就绪" to "草稿已通过校验并核实清单，可点击「预览草稿」查看。"
        }
        GeneratedDraftPhase.FAILED -> if (state.verifyingTerminal) {
            "生成失败，正在读取原因" to "任务已失败，正在读取安全失败分类说明。"
        } else {
            "生成失败" to "本次任务未生成通过校验的清单，不可发布。"
        }
        GeneratedDraftPhase.CANCELLED ->
            "已取消" to "本次生成任务已取消，未产生可用草稿。"
        GeneratedDraftPhase.INTERRUPTED ->
            "已中断" to "后台重启或关闭中断了此任务，未自动重发模型请求。"
        null -> when (state.streamStatus) {
            DraftProgressStreamStatus.CONNECTING ->
                "正在获取实时阶段" to "正在连接后台只读阶段更新，不会触发或重发生成。"
            DraftProgressStreamStatus.UNSUPPORTED ->
                "实时阶段暂不可用" to "当前后台版本不支持实时阶段推送，可点击「刷新原任务」查看状态。"
            DraftProgressStreamStatus.DISCONNECTED ->
                "实时阶段已断开" to "只读阶段连接已断开且不会自动重连，请点击「刷新原任务」查看最新状态。"
            else ->
                "等待读取任务状态" to "可点击「刷新原任务」核对后台最新状态。"
        }
    }
    val connectionNote = when (state.streamStatus) {
        DraftProgressStreamStatus.CONNECTING -> "只读连接中，可随时取消生成、手动刷新或离开页面。"
        DraftProgressStreamStatus.LIVE -> "只读实时阶段跟踪中；离开或切到后台会自动断开，不影响后台任务。"
        DraftProgressStreamStatus.UNSUPPORTED -> "当前后台不支持实时阶段流，已保留手动刷新。"
        DraftProgressStreamStatus.DISCONNECTED -> "实时阶段连接已断开（不自动重连），请使用「刷新原任务」。"
        DraftProgressStreamStatus.ENDED_TERMINAL,
        DraftProgressStreamStatus.IDLE,
        -> null
    }
    return DraftProgressPresentation(title = title, detail = detail, connectionNote = connectionNote)
}
