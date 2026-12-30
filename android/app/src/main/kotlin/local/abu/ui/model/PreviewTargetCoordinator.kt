package local.abu.ui.model

import local.abu.data.Bot
import local.abu.data.ChatClient
import local.abu.data.ChatException
import local.abu.data.ChatSessionInfo
import local.abu.data.DEFAULT_SESSION_ID
import local.abu.data.RoleModel

/** Production session port; tests provide the same contract over a fake HTTP client and store. */
internal interface PreviewSessionPort {
    fun info(botId: String, sessionId: String): ChatSessionInfo?
    fun hasMessages(botId: String, sessionId: String): Boolean
    fun historyLoaded(botId: String, sessionId: String): Boolean
    suspend fun loadHistory(botId: String, sessionId: String, isCurrent: () -> Boolean)
    /** Whole-directory replace; only for a validated listSessions response. */
    fun replaceSessions(botId: String, sessions: List<ChatSessionInfo>)
    /** Single-session model snapshot update; never replaces the directory. */
    fun upsertSession(botId: String, updated: ChatSessionInfo)
}

internal sealed interface PreviewSessionsResult {
    data class Loaded(val sessions: List<ChatSessionInfo>) : PreviewSessionsResult
    data class Failed(val message: String, val unauthorized: Boolean = false) : PreviewSessionsResult
    data object Stale : PreviewSessionsResult
}

internal sealed interface PreviewSendResult {
    data class Sent(val receipt: local.abu.data.ChatMessage, val stillCurrent: Boolean) : PreviewSendResult
    data class Failed(val message: String, val code: String? = null) : PreviewSendResult
    data object Stale : PreviewSendResult
}

internal sealed interface PreviewPrepareResult {
    data class Ready(val frozen: FrozenRouteTarget, val currentModelId: String) : PreviewPrepareResult
    data class Failed(val message: String) : PreviewPrepareResult
    data object Stale : PreviewPrepareResult
}

/**
 * Immutable preview target = account/connection epoch + role + session + local selection generation.
 * Every suspension return, every PUT and the final send re-checks all four. A session merely still
 * appearing in the catalog is never enough after the user selected another target.
 */
internal class PreviewTargetCoordinator(
    private val chat: ChatClient,
    private val token: () -> String,
    private val identityEpoch: () -> Long,
    private val choice: () -> ConnectionModelChoice,
    private val sessions: PreviewSessionPort,
    private val bots: () -> List<Bot>,
    private val models: () -> List<RoleModel>,
) {
    private var generation = 0L
    private var botId = ""
    private var sessionId = ""

    fun begin(targetBotId: String, targetSessionId: String): Long {
        generation++
        botId = targetBotId
        sessionId = targetSessionId
        return generation
    }

    fun isCurrent(targetGeneration: Long): Boolean = targetGeneration == generation && botId.isNotEmpty()

    /** Closing/replacing a preview makes every in-flight response stale immediately. */
    fun invalidate() {
        generation++
        botId = ""
        sessionId = ""
    }

    suspend fun loadSessions(targetGeneration: Long, targetBotId: String): PreviewSessionsResult {
        if (!isCurrent(targetGeneration)) return PreviewSessionsResult.Stale
        val capturedToken = token()
        val capturedEpoch = identityEpoch()
        fun current() = isCurrent(targetGeneration) && token() == capturedToken && identityEpoch() == capturedEpoch
        val loaded = try {
            chat.listSessions(capturedToken, targetBotId)
        } catch (e: Exception) {
            if (!current()) return PreviewSessionsResult.Stale
            val unauthorized = (e as? ChatException)?.let { it.statusCode == 401 || it.code == "unauthorized" } == true
            return PreviewSessionsResult.Failed(
                (e as? ChatException)?.message?.takeIf { it.isNotBlank() } ?: "无法加载该角色的会话列表。",
                unauthorized,
            )
        }
        if (!current()) return PreviewSessionsResult.Stale
        sessions.replaceSessions(targetBotId, loaded)
        return PreviewSessionsResult.Loaded(loaded)
    }

    fun currentTarget(): Pair<String, String> = botId to sessionId

    suspend fun prepare(targetGeneration: Long): PreviewPrepareResult {
        if (!isCurrent(targetGeneration)) return PreviewPrepareResult.Stale
        val capturedToken = token()
        val capturedEpoch = identityEpoch()
        val targetBot = botId
        val targetSession = sessionId
        fun current(): Boolean =
            isCurrent(targetGeneration) && targetBot == botId && targetSession == sessionId &&
                token() == capturedToken && identityEpoch() == capturedEpoch

        if (!current()) return PreviewPrepareResult.Stale
        suspend fun loadHistory() = sessions.loadHistory(targetBot, targetSession, ::current)
        suspend fun writeSnapshot(source: String, modelId: String) {
            try {
                val updated = chat.setSessionModel(capturedToken, targetSession, source, modelId, targetBot)
                if (!current()) throw PreviewTargetChanged()
                sessions.upsertSession(targetBot, updated)
            } catch (e: Exception) {
                if (!current()) throw PreviewTargetChanged()
                throw e
            }
        }

        val ensured = try {
            ensureSessionForRequest(
                seed = if (targetSession == DEFAULT_SESSION_ID) choice().sessionSeed() else SessionModelSeed(null, null),
                state = {
                    SessionRequestState(
                        info = sessions.info(targetBot, targetSession),
                        hasMessages = sessions.hasMessages(targetBot, targetSession),
                        historyLoaded = sessions.historyLoaded(targetBot, targetSession),
                    )
                },
                loadHistory = { loadHistory() },
                writeSnapshot = { source, modelId -> writeSnapshot(source, modelId) },
                isStillCurrent = { current() },
                isUnauthorized = {
                    (it as? ChatException)?.let { e -> e.statusCode == 401 || e.code == "unauthorized" } == true
                },
                loadSessionInfo = {
                    val loaded = chat.listSessions(capturedToken, targetBot)
                    if (!current()) throw PreviewTargetChanged()
                    val info = loaded.first { it.id == targetSession }
                    sessions.upsertSession(targetBot, info)
                    info
                },
            )
        } catch (_: PreviewTargetChanged) {
            return PreviewPrepareResult.Stale
        } catch (e: Exception) {
            if (!current()) return PreviewPrepareResult.Stale
            return PreviewPrepareResult.Failed(
                (e as? ChatException)?.message?.takeIf { it.isNotBlank() } ?: "无法准备该会话的模型，材料未发送。",
            )
        }
        if (!current()) return PreviewPrepareResult.Stale
        when (ensured) {
            SessionEnsureResult.ChangedTarget -> return PreviewPrepareResult.Stale
            is SessionEnsureResult.Blocked -> return PreviewPrepareResult.Failed(ensured.message)
            SessionEnsureResult.Ready, SessionEnsureResult.NotNeeded -> Unit
        }
        if (!current()) return PreviewPrepareResult.Stale
        val bot = bots().firstOrNull { it.id == targetBot }
            ?: return PreviewPrepareResult.Failed("目标角色已不可用，请刷新后重试。")
        val info = sessions.info(targetBot, targetSession)
        if (info?.archived == true) return PreviewPrepareResult.Failed("目标会话已归档，请恢复后重新预览。")
        val effectiveId = effectiveSessionModelId(bot, info)
        val frozen = freezeRouteTarget(targetBot, bots(), models(), effectiveId)
            ?.copy(routingRevision = info?.routingRevision.orEmpty())
            ?: return PreviewPrepareResult.Failed("该会话的模型不在服务器目录或缺少路由指纹，不能发送材料。")
        if (!current()) return PreviewPrepareResult.Stale
        return PreviewPrepareResult.Ready(frozen, effectiveId)
    }

    suspend fun confirmAndSend(
        targetGeneration: Long,
        messageId: String,
        prompt: String,
        expectedModelId: String,
        expectedDestinationId: String,
        material: local.abu.data.ChatMaterial?,
        expectedRoutingRevision: String = "",
    ): PreviewSendResult {
        if (!isCurrent(targetGeneration)) return PreviewSendResult.Stale
        val prepared = prepare(targetGeneration)
        when (prepared) {
            PreviewPrepareResult.Stale -> return PreviewSendResult.Stale
            is PreviewPrepareResult.Failed -> return PreviewSendResult.Failed(prepared.message)
            is PreviewPrepareResult.Ready -> {
                if (prepared.frozen.modelId != expectedModelId ||
                    prepared.frozen.destinationId != expectedDestinationId ||
                    prepared.frozen.routingRevision != expectedRoutingRevision
                ) {
                    return PreviewSendResult.Failed("该会话的模型已确定或路由已变化，材料未发送；请重新预览确认。")
                }
            }
        }
        if (!isCurrent(targetGeneration)) return PreviewSendResult.Stale
        return try {
            val receipt = chat.send(
                token = token(),
                id = messageId,
                content = prompt,
                botId = botId,
                sessionId = sessionId,
                material = material,
                routingRevision = expectedRoutingRevision,
            )
            PreviewSendResult.Sent(receipt, isCurrent(targetGeneration))
        } catch (e: Exception) {
            if (!isCurrent(targetGeneration)) return PreviewSendResult.Stale
            PreviewSendResult.Failed(
                (e as? ChatException)?.message?.takeIf { it.isNotBlank() } ?: "材料发送未确认。",
                (e as? ChatException)?.code,
            )
        }
    }
}

private class PreviewTargetChanged : Exception()
