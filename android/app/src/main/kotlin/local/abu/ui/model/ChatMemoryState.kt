package local.abu.ui.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import local.abu.data.AutoMemoryState
import local.abu.data.BotMemory
import local.abu.data.ChatException
import local.abu.data.ChatMessage
import local.abu.data.DEFAULT_BOT_ID
import java.io.File
import java.util.UUID

internal const val MAX_MEMORY_CODE_POINTS = 512

internal enum class MemoryCommandKind {
    NONE,
    EXPLICIT_SERVER_COMMAND,
    BARE_REMEMBER_PROMPT,
}

internal data class RememberCandidate(
    val key: String,
    val sourceLabel: String,
    val text: String,
    val isAssistantReply: Boolean,
)

internal data class PendingMemoryCreate(
    val id: String,
    val text: String,
    val sourceRef: String = "",
)

private val BARE_TRAILING_PUNCTUATION = setOf('。', '！', '!', '？', '?', '.', '，', ',')

internal fun isValidMemoryText(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return false
    if (trimmed.codePoints().noneMatch { !Character.isWhitespace(it) && !Character.isSpaceChar(it) && it != 0x85 }) {
        return false
    }
    if (trimmed.codePoints().anyMatch { it in 0xd800..0xdfff }) return false
    return trimmed.codePointCount(0, trimmed.length) in 1..MAX_MEMORY_CODE_POINTS
}

/**
 * Classifies only user-authored composer drafts. Assistant replies must never be passed here.
 */
internal fun classifyMemoryCommand(raw: String): MemoryCommandKind {
    if (memoryCommandBody(raw) != null) return MemoryCommandKind.EXPLICIT_SERVER_COMMAND
    val stripped = raw.trimChatSpace().trimEnd { it in BARE_TRAILING_PUNCTUATION }.trimChatSpace()
    return if (stripped == "记住这个" || stripped == "记住") MemoryCommandKind.BARE_REMEMBER_PROMPT
    else MemoryCommandKind.NONE
}

internal fun extractRememberCandidates(
    messages: List<ChatMessage>,
    botName: String,
    limit: Int = 20,
): List<RememberCandidate> {
    val result = ArrayList<RememberCandidate>()
    for (msg in messages.asReversed()) {
        if (msg.isDocumentTurn || msg.usesSource || msg.quoteId.isNotEmpty() || msg.materialName.isNotEmpty() || msg.forwarded) continue
        if (msg.reply.isNotBlank()) {
            result += RememberCandidate(
                key = "reply:${msg.id}",
                sourceLabel = "来自 $botName 的回复",
                text = msg.reply,
                isAssistantReply = true,
            )
            if (result.size >= limit) break
        }
        val userText = msg.content
        if (userText.isNotBlank() && classifyMemoryCommand(userText) != MemoryCommandKind.BARE_REMEMBER_PROMPT) {
            result += RememberCandidate(
                key = "user:${msg.id}",
                sourceLabel = "来自你的消息",
                text = userText,
                isAssistantReply = false,
            )
            if (result.size >= limit) break
        }
    }
    return result
}

/**
 * Persists at most one unconfirmed memory creation per (server, account/token, botId) so
 * network ambiguity or app reopen can verify via GET and retry with the same UUID.
 */
internal class PendingMemoryStore(root: File, server: String, username: String, token: String) {
    private val slots = PendingSendStore(root, server, username, token)
    private fun PendingMemoryCreate.record() = PendingSend(id, text, quoteId = sourceRef)

    // Role-owned, not session-owned. The memory store has a separate root from ordinary sends.
    fun read(bot: String) = slots.read(bot, "memories")?.let { PendingMemoryCreate(it.id, it.text, it.quoteId) }
    fun replace(bot: String, expected: PendingMemoryCreate?, next: PendingMemoryCreate?) =
        slots.replace(bot, "memories", expected?.record(), next?.record())
    fun removeBot(bot: String) = slots.removeBot(bot)
}

internal class ChatMemoryState(
    val botId: String = DEFAULT_BOT_ID,
    private val readPending: (() -> PendingMemoryCreate?)? = null,
    private val writePending: (PendingMemoryCreate?, PendingMemoryCreate?) -> Unit = { _, _ -> },
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    var memories by mutableStateOf(emptyList<BotMemory>())
        private set
    var loaded by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var notice by mutableStateOf<String?>(null)
        private set
    var pendingCreate by mutableStateOf<PendingMemoryCreate?>(null)
        private set
    var pendingStorageUnavailable by mutableStateOf(false)
        private set

    var editingTarget by mutableStateOf<BotMemory?>(null)
        private set
    var editDraft by mutableStateOf("")
        private set
    var editConflict by mutableStateOf(false)
        private set
    var conflictLatest by mutableStateOf<BotMemory?>(null)
        private set

    var autoMemory by mutableStateOf<AutoMemoryState?>(null)
        private set
    var autoMemoryLoaded by mutableStateOf(false)
        private set
    var autoMemoryBusy by mutableStateOf(false)
        private set
    var autoMemoryError by mutableStateOf<String?>(null)
        private set
    var autoMemoryNotice by mutableStateOf<String?>(null)
        private set

    private var generation = 0

    init {
        restorePending()
    }

    fun invalidate() {
        generation++
        busy = false
        autoMemoryBusy = false
        clearEditState()
    }

    fun restorePending() {
        val reader = readPending ?: return
        try {
            pendingCreate = reader()
            pendingStorageUnavailable = false
        } catch (_: Exception) {
            pendingStorageUnavailable = true
        }
    }

    private fun replacePending(next: PendingMemoryCreate?) {
        try {
            writePending(pendingCreate, next)
            pendingCreate = next
        } catch (e: Exception) {
            pendingStorageUnavailable = true
            throw e
        }
    }

    fun forgetPendingCreate() {
        if (!busy && pendingCreate != null) {
            runCatching { replacePending(null) }
            error = null
            notice = null
        }
    }

    fun startEdit(memory: BotMemory) {
        if (busy || memory.botId != botId) return
        editingTarget = memory
        editDraft = memory.text
        editConflict = false
        conflictLatest = null
        error = null
        notice = null
    }

    fun updateEditDraft(value: String) {
        if (editingTarget != null && !busy) {
            editDraft = value
        }
    }

    fun dismissEdit() {
        if (!busy) clearEditState()
    }

    fun useServerVersionInEdit() {
        val latest = conflictLatest ?: return
        if (busy || latest.botId != botId) return
        editingTarget = latest
        editDraft = latest.text
        editConflict = false
        conflictLatest = null
        error = null
    }

    fun adoptConflictRevisionForRetry() {
        val latest = conflictLatest ?: return
        if (busy || latest.botId != botId) return
        editingTarget = latest
        editConflict = false
        conflictLatest = null
        error = null
    }

    private fun clearEditState() {
        editingTarget = null
        editDraft = ""
        editConflict = false
        conflictLatest = null
    }

    private fun reconcilePending(list: List<BotMemory>) {
        val ticket = pendingCreate ?: return
        val match = list.firstOrNull { it.id == ticket.id && it.botId == botId } ?: return
        if (match.text == ticket.text) {
            runCatching { replacePending(null) }
            notice = "已确认长期记忆已保存。"
        } else {
            error = "同编号的记忆正文已变化；可用原编号核对创建回执，或放弃本机记录。"
        }
    }

    suspend fun refresh(
        onUnauthorized: () -> Unit = {},
        load: suspend () -> List<BotMemory>,
    ): Boolean {
        if (busy) return false
        val session = generation
        busy = true
        error = null
        return try {
            val list = load()
            currentCoroutineContext().ensureActive()
            if (session != generation) return false
            require(list.all { it.botId == botId })
            memories = list
            loaded = true
            reconcilePending(list)
            if (editConflict) {
                val targetId = editingTarget?.id
                conflictLatest = if (targetId != null) list.firstOrNull { it.id == targetId } else null
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (session == generation) {
                handleFailure(e, onUnauthorized, fallback = "读取长期记忆失败，请检查连接后刷新。")
            }
            false
        } finally {
            if (session == generation) busy = false
        }
    }

    suspend fun create(
        rawText: String = "",
        retryOriginal: Boolean = false,
        onUnauthorized: () -> Unit = {},
        sourceRef: String = "",
        post: suspend (PendingMemoryCreate) -> BotMemory,
    ): Boolean {
        if (busy || pendingStorageUnavailable) return false
        val ticket = if (retryOriginal) {
            if (!loaded) return false
            val shown = pendingCreate ?: return false
            restorePending()
            if (pendingStorageUnavailable || pendingCreate != shown) return false
            shown
        } else {
            if (pendingCreate != null) return false
            val trimmed = rawText.trim()
            if (!isValidMemoryText(trimmed)) {
                error = "记忆内容不能为空，且最多 $MAX_MEMORY_CODE_POINTS 个字符。"
                return false
            }
            try {
                PendingMemoryCreate(newId(), trimmed, sourceRef).also(::replacePending)
            } catch (_: Exception) {
                error = "无法写入本机待确认记录，已暂停保存。"
                return false
            }
        }

        val session = generation
        busy = true
        error = null
        notice = null
        return try {
            val created = post(ticket)
            currentCoroutineContext().ensureActive()
            if (session != generation) return false
            require(created.id == ticket.id && created.botId == botId && (created.text == ticket.text || created.revision > 1))
            upsert(created)
            loaded = true
            replacePending(null)
            notice = if (retryOriginal) "已确认长期记忆已保存。" else "已保存为私有长期记忆。"
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (session == generation) {
                val apiError = e as? ChatException
                if (apiError != null && apiError.code in DEFINITIVE_CREATE_REJECTIONS) {
                    runCatching { replacePending(null) }
                }
                if (pendingCreate != null) loaded = false
                handleFailure(
                    e,
                    onUnauthorized,
                    fallback = "保存未确认，请先刷新核对，再决定是否原 ID 重试。",
                )
            }
            false
        } finally {
            if (session == generation) busy = false
        }
    }

    suspend fun saveEdit(
        onUnauthorized: () -> Unit = {},
        put: suspend (BotMemory) -> BotMemory,
        load: suspend () -> List<BotMemory>,
    ): Boolean {
        val target = editingTarget ?: return false
        if (busy || editConflict || target.botId != botId) return false
        val trimmed = editDraft.trim()
        if (!isValidMemoryText(trimmed)) {
            error = "记忆内容不能为空，且最多 $MAX_MEMORY_CODE_POINTS 个字符。"
            return false
        }
        val session = generation
        busy = true
        error = null
        notice = null
        return try {
            val updated = put(target.copy(text = trimmed))
            currentCoroutineContext().ensureActive()
            if (session != generation) return false
            require(updated.id == target.id && updated.botId == botId)
            upsert(updated)
            clearEditState()
            notice = "已更新长期记忆。"
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (session == generation) {
                val apiError = e as? ChatException
                if (apiError?.code == "revision_conflict" || apiError?.statusCode == 409 && apiError.code != "memory_limit") {
                    editConflict = true
                    conflictLatest = null
                    error = "该记忆已被其他操作修改，已保留你的草稿；请核对服务器最新版本后再决定。"
                    val latestList = try { load() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                    currentCoroutineContext().ensureActive()
                    if (session == generation && latestList != null && latestList.all { it.botId == botId }) {
                        memories = latestList
                        loaded = true
                        conflictLatest = latestList.firstOrNull { it.id == target.id }
                        if (conflictLatest == null) {
                            error = "该记忆已在服务器被删除，请复制保留你的草稿。"
                        }
                    }
                } else {
                    handleFailure(e, onUnauthorized, fallback = "更新记忆失败，请检查连接后重试。")
                }
            }
            false
        } finally {
            if (session == generation) busy = false
        }
    }

    suspend fun toggleShared(
        memory: BotMemory,
        shared: Boolean,
        onUnauthorized: () -> Unit = {},
        put: suspend (BotMemory) -> BotMemory,
        load: suspend () -> List<BotMemory>,
    ): Boolean {
        if (busy || memory.botId != botId) return false
        val session = generation
        busy = true
        error = null
        notice = null
        return try {
            val updated = put(memory.copy(shared = shared))
            currentCoroutineContext().ensureActive()
            if (session != generation) return false
            require(updated.id == memory.id && updated.botId == botId)
            upsert(updated)
            notice = if (updated.shared) "已共享给同账号所有角色用于普通回复。" else "已撤回共享，恢复为仅当前角色私有。"
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (session == generation) {
                val apiError = e as? ChatException
                if (apiError?.code == "revision_conflict" || apiError?.statusCode == 409) {
                    refreshSilently(session, load)
                    error = "记忆状态已变更，请核对最新列表后再操作。"
                } else if (apiError?.code == "memory_not_found") {
                    refreshSilently(session, load)
                    error = "该记忆已不存在，请核对列表。"
                } else {
                    handleFailure(e, onUnauthorized, fallback = "更新共享状态失败，请刷新核对。")
                }
            }
            false
        } finally {
            if (session == generation) busy = false
        }
    }

    suspend fun delete(
        memory: BotMemory,
        onUnauthorized: () -> Unit = {},
        remove: suspend (BotMemory) -> Unit,
        load: suspend () -> List<BotMemory>,
    ): Boolean {
        if (busy || memory.botId != botId) return false
        val session = generation
        busy = true
        error = null
        notice = null
        return try {
            remove(memory)
            currentCoroutineContext().ensureActive()
            if (session != generation) return false
            memories = memories.filterNot { it.id == memory.id }
            if (editingTarget?.id == memory.id) clearEditState()
            notice = "已删除长期记忆。"
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (session == generation) {
                val apiError = e as? ChatException
                when {
                    apiError?.code == "revision_conflict" || apiError?.statusCode == 409 -> {
                        refreshSilently(session, load)
                        error = "该记忆已被修改，请核对最新内容后再删除。"
                    }
                    apiError?.code == "memory_not_found" -> {
                        refreshSilently(session, load)
                        notice = "该记忆已不存在，请核对列表。"
                    }
                    else -> handleFailure(e, onUnauthorized, fallback = "删除记忆失败，请刷新核对。")
                }
            }
            false
        } finally {
            if (session == generation) busy = false
        }
    }

    suspend fun refreshAutoMemory(
        onUnauthorized: () -> Unit = {},
        load: suspend () -> AutoMemoryState,
    ): Boolean {
        if (autoMemoryBusy) return false
        val session = generation
        autoMemoryBusy = true
        autoMemoryError = null
        return try {
            val result = load()
            currentCoroutineContext().ensureActive()
            if (session != generation) return false
            require(result.botId == botId)
            autoMemory = result
            autoMemoryLoaded = true
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (session == generation) {
                handleAutoMemoryFailure(e, onUnauthorized, fallback = "读取自动记忆设置失败，请检查连接后刷新。")
            }
            false
        } finally {
            if (session == generation) autoMemoryBusy = false
        }
    }

    suspend fun setAutoMemory(
        enabled: Boolean,
        onUnauthorized: () -> Unit = {},
        put: suspend (Boolean, Long) -> AutoMemoryState,
        load: suspend () -> AutoMemoryState,
    ): Boolean {
        val current = autoMemory ?: return false
        if (autoMemoryBusy || !autoMemoryLoaded || current.botId != botId) return false
        if (current.enabled == enabled) return false
        val session = generation
        autoMemoryBusy = true
        autoMemoryError = null
        autoMemoryNotice = null
        return try {
            val updated = put(enabled, current.revision)
            currentCoroutineContext().ensureActive()
            if (session != generation) return false
            require(updated.botId == botId)
            autoMemory = updated
            autoMemoryLoaded = true
            autoMemoryNotice = if (updated.enabled) {
                "已开启自动长期记忆：新发送的普通聊天成功回复后按规则尝试提炼低敏感偏好，默认私有，不回溯历史。"
            } else {
                "已关闭自动长期记忆：不会撤回已发出的模型提炼请求，但后续不再自动落库；已有记录仍保留并可查看或删除。"
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (session == generation) {
                val apiError = e as? ChatException
                if (apiError?.code == "revision_conflict" || apiError?.statusCode == 409) {
                    // Immediately invalidate stale local revision so writes stay blocked until verified readback succeeds.
                    autoMemoryLoaded = false
                    var reloadFailure: Exception? = null
                    val latest = try {
                        load()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (err: Exception) {
                        reloadFailure = err
                        null
                    }
                    currentCoroutineContext().ensureActive()
                    if (session != generation) return false
                    if (latest != null && latest.botId == botId) {
                        autoMemory = latest
                        autoMemoryLoaded = true
                        autoMemoryError = "自动记忆开关状态已被其他操作修改，已重新读取最新状态，请核对后再操作。"
                    } else {
                        autoMemoryLoaded = false
                        val reloadApi = reloadFailure as? ChatException
                        val reloadUnauthorized = reloadApi?.statusCode == 401 || reloadApi?.code == "unauthorized"
                        if (reloadUnauthorized) {
                            autoMemory = null
                            handleAutoMemoryFailure(reloadFailure, onUnauthorized, fallback = "登录已失效，请重新登录。")
                        } else {
                            autoMemoryError = "自动记忆开关发生版本冲突，但未能读取服务器最新状态；当前显示可能已过时，请先点击「重读开关状态」核实后再操作。"
                        }
                    }
                } else {
                    handleAutoMemoryFailure(e, onUnauthorized, fallback = "更新自动记忆设置失败，请刷新状态后重试。")
                }
            }
            false
        } finally {
            if (session == generation) autoMemoryBusy = false
        }
    }

    private fun handleAutoMemoryFailure(e: Exception, onUnauthorized: () -> Unit, fallback: String) {
        val apiError = e as? ChatException
        val unauthorized = apiError?.statusCode == 401 || apiError?.code == "unauthorized"
        autoMemoryError = when {
            unauthorized -> "登录已失效，请重新登录。"
            apiError != null -> when (apiError.code) {
                "revision_conflict" -> "自动记忆开关版本冲突，请刷新后核对。"
                "bot_not_found", "invalid_bot_id" -> "角色不可用，请刷新角色列表。"
                "storage_unavailable" -> "后台存储暂不可用，请稍后重试。"
                "connection_failed" -> fallback
                else -> apiError.message?.takeIf { it.isNotBlank() } ?: fallback
            }
            else -> fallback
        }
        if (unauthorized) onUnauthorized()
    }

    private suspend fun refreshSilently(session: Int, load: suspend () -> List<BotMemory>) {
        val latest = try { load() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        currentCoroutineContext().ensureActive()
        if (session == generation && latest != null && latest.all { it.botId == botId }) {
            memories = latest
            loaded = true
            reconcilePending(latest)
        }
    }

    private fun upsert(memory: BotMemory) {
        val index = memories.indexOfFirst { it.id == memory.id }
        memories = if (index < 0) memories + memory
        else memories.map { if (it.id == memory.id) memory else it }
    }

    private fun handleFailure(e: Exception, onUnauthorized: () -> Unit, fallback: String) {
        val apiError = e as? ChatException
        val unauthorized = apiError?.statusCode == 401 || apiError?.code == "unauthorized"
        error = when {
            unauthorized -> "登录已失效，请重新登录。"
            apiError != null -> when (apiError.code) {
                "invalid_memory", "invalid_request" -> "记忆内容不符合限制（1–$MAX_MEMORY_CODE_POINTS 字符）。"
                "memory_limit" -> "角色记忆或账号创建记录已达上限。"
                "id_conflict" -> "记忆编号冲突，请刷新列表核对。"
                "revision_conflict" -> "记忆版本冲突，请刷新后核对。"
                "memory_not_found" -> "未找到该记忆，请刷新列表。"
                "bot_not_found", "invalid_bot_id" -> "角色不可用，请刷新角色列表。"
                "storage_unavailable" -> "后台存储暂不可用，请稍后重试。"
                "connection_failed" -> fallback
                else -> apiError.message?.takeIf { it.isNotBlank() } ?: fallback
            }
            else -> fallback
        }
        if (unauthorized) onUnauthorized()
    }

    private companion object {
        val DEFINITIVE_CREATE_REJECTIONS = setOf(
            "invalid_memory",
            "invalid_request",
            "invalid_bot_id",
            "bot_not_found",
            "memory_limit",
        )
    }
}
