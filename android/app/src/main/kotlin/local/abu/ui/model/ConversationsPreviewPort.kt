package local.abu.ui.model

import local.abu.data.ChatClient
import local.abu.data.ChatSessionInfo
import local.abu.ui.ChatSession

/** Production adapter over the real conversation collection used by the preview flow. */
internal class ConversationsPreviewPort(
    private val conversations: ChatSession,
    private val chat: ChatClient,
    private val token: () -> String,
    private val onUnauthorized: (String) -> Unit = {},
) : PreviewSessionPort {
    override fun info(botId: String, sessionId: String): ChatSessionInfo? =
        conversations.sessionInfo(botId, sessionId)

    override fun hasMessages(botId: String, sessionId: String): Boolean =
        conversations.forSession(botId, sessionId).messages.isNotEmpty()

    override fun historyLoaded(botId: String, sessionId: String): Boolean =
        conversations.forSession(botId, sessionId).historyLoaded

    override suspend fun loadHistory(botId: String, sessionId: String, isCurrent: () -> Boolean) {
        val captured = token()
        val state = conversations.forSession(botId, sessionId)
        state.refreshHistory(
            onUnauthorized = { onUnauthorized(captured) },
            isStillCurrent = isCurrent,
        ) {
            chat.loadHistory(captured, botId, sessionId = sessionId, limit = 50)
        }
    }

    override fun replaceSessions(botId: String, sessions: List<ChatSessionInfo>) =
        conversations.setSessions(botId, sessions)

    override fun upsertSession(botId: String, updated: ChatSessionInfo) =
        conversations.upsertSession(botId, updated)
}
