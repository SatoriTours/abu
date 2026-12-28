package local.abu.ui.model

import android.content.Context
import androidx.compose.runtime.mutableStateMapOf
import local.abu.data.Bot
import local.abu.data.ChatException
import local.abu.data.ChatSessionInfo
import local.abu.data.DEFAULT_SESSION_ID
import local.abu.data.RoleModel

internal enum class ConnectionModelMode(val wire: String) {
    /** No preference saved: new sessions omit the model fields and keep the legacy role behavior. */
    UNSET("unset"),

    /** New sessions snapshot the server default model. */
    FOLLOW_SERVER_DEFAULT("default"),

    /** New sessions snapshot one explicit catalog model. */
    SELECTED("selected");

    companion object {
        fun fromWire(value: String?): ConnectionModelMode? = entries.firstOrNull { it.wire == value }
    }
}

internal data class ConnectionModelChoice(
    val mode: ConnectionModelMode = ConnectionModelMode.UNSET,
    val modelId: String = "",
) {
    val isValid: Boolean
        get() = when (mode) {
            ConnectionModelMode.SELECTED -> modelId.isNotBlank() && modelId.length <= 128
            else -> modelId.isEmpty()
        }

    /** Null means "send no model fields", preserving legacy sessions that follow the role model. */
    val sessionSource: String?
        get() = when (mode) {
            ConnectionModelMode.UNSET -> null
            ConnectionModelMode.FOLLOW_SERVER_DEFAULT -> ChatSessionInfo.MODEL_SOURCE_DEFAULT
            ConnectionModelMode.SELECTED -> ChatSessionInfo.MODEL_SOURCE_SELECTED
        }

    val sessionModelId: String?
        get() = when (mode) {
            ConnectionModelMode.UNSET -> null
            ConnectionModelMode.FOLLOW_SERVER_DEFAULT -> ""
            ConnectionModelMode.SELECTED -> modelId
        }
}

internal data class SessionModelSeed(val source: String?, val modelId: String?)

/**
 * True when the first turn of a fresh conversation must persist its model snapshot before the
 * message request, so routing never silently falls back for that turn.
 */
internal fun needsSessionModelSnapshot(
    seed: SessionModelSeed,
    session: ChatSessionInfo?,
    hasMessages: Boolean,
): Boolean = seed.source != null && !hasMessages && (session == null ||
    session.id == DEFAULT_SESSION_ID && session.createdAt.isEmpty() && session.followsRoleModel)

internal enum class SessionSnapshotGate { NOT_NEEDED, NEEDED, WAIT_HISTORY }

/** Fail-closed decision used before the first text or material request of a conversation. */
internal fun sessionSnapshotGate(
    seed: SessionModelSeed,
    session: ChatSessionInfo?,
    hasMessages: Boolean,
    historyLoaded: Boolean,
): SessionSnapshotGate = when {
    !needsSessionModelSnapshot(seed, session, hasMessages) -> SessionSnapshotGate.NOT_NEEDED
    !historyLoaded -> SessionSnapshotGate.WAIT_HISTORY
    else -> SessionSnapshotGate.NEEDED
}

/** Snapshot used when creating a new conversation in this account. */
internal fun ConnectionModelChoice.sessionSeed(): SessionModelSeed =
    SessionModelSeed(sessionSource, sessionModelId)

/**
 * Model id actually used by one conversation: its own snapshot when present, otherwise the role
 * model. The empty id is the server default entry in the catalog.
 */
internal fun effectiveSessionModelId(bot: Bot, session: ChatSessionInfo?): String = when {
    session == null -> bot.modelId
    session.hasSelectedModel -> session.modelId
    session.followsServerDefault -> ""
    else -> bot.modelId
}

/** Explainable label for one conversation's immutable model snapshot. */
internal fun sessionModelSnapshotLabel(session: ChatSessionInfo, models: List<RoleModel>): String = when {
    session.hasSelectedModel -> models.firstOrNull { it.id == session.modelId }?.name
        ?: "已下架（" + session.modelId + "）"
    session.followsServerDefault -> "跟随服务器默认"
    else -> "跟随角色"
}

internal interface ConnectionModelStorage {
    fun load(accountKey: String, legacyAccountKey: String? = null): ConnectionModelChoice
    fun save(accountKey: String, choice: ConnectionModelChoice): Boolean
}

internal class InMemoryConnectionModelStorage : ConnectionModelStorage {
    private val entries = mutableMapOf<String, ConnectionModelChoice>()
    override fun load(accountKey: String, legacyAccountKey: String?): ConnectionModelChoice {
        val current = entries[accountKey]
        if (current != null) return current
        val legacy = legacyAccountKey?.let { entries[it] } ?: return ConnectionModelChoice()
        entries[accountKey] = legacy
        return legacy
    }

    override fun save(accountKey: String, choice: ConnectionModelChoice): Boolean {
        entries[accountKey] = choice
        return true
    }
}

internal class SharedPrefsConnectionModelStorage(context: Context) : ConnectionModelStorage {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(accountKey: String, legacyAccountKey: String?): ConnectionModelChoice {
        val direct = read(accountKey)
        if (direct != null) return direct
        if (legacyAccountKey == null || legacyAccountKey == accountKey) return ConnectionModelChoice()
        val migrated = read(legacyAccountKey) ?: return ConnectionModelChoice()
        save(accountKey, migrated)
        prefs.edit()
            .remove(key(legacyAccountKey, "mode"))
            .remove(key(legacyAccountKey, "model"))
            .apply()
        return migrated
    }

    private fun read(accountKey: String): ConnectionModelChoice? {
        val mode = ConnectionModelMode.fromWire(prefs.getString(key(accountKey, "mode"), null)) ?: return null
        val modelId = prefs.getString(key(accountKey, "model"), "").orEmpty()
        return ConnectionModelChoice(mode, modelId).takeIf { it.isValid }
    }

    override fun save(accountKey: String, choice: ConnectionModelChoice): Boolean {
        if (!choice.isValid) return false
        prefs.edit()
            .putString(key(accountKey, "mode"), choice.mode.wire)
            .putString(key(accountKey, "model"), choice.modelId)
            .apply()
        return true
    }

    private fun key(accountKey: String, field: String) = "model:" + accountKey + ":" + field

    private companion object {
        const val PREFS_NAME = "abu_connection_models"
    }
}

/**
 * Per-connection, per-member default model for new conversations. Only this account's entry is
 * read or written, so editing connection B never changes connection A's choice.
 */
internal class ConnectionModelPreferences(private val storage: ConnectionModelStorage) {
    private val cache = mutableStateMapOf<String, ConnectionModelChoice>()

    fun choice(accountKey: String, allowLegacyMigration: Boolean = true): ConnectionModelChoice =
        cache.getOrPut(accountKey) {
            storage.load(
                accountKey,
                if (allowLegacyMigration) legacyAccountKeyOfKey(accountKey) else null,
            )
        }

    fun set(accountKey: String, choice: ConnectionModelChoice): Boolean {
        if (!choice.isValid) return false
        val saved = storage.save(accountKey, choice)
        cache[accountKey] = choice
        return saved
    }
}

internal data class SessionRequestState(
    val info: ChatSessionInfo?,
    val hasMessages: Boolean,
    val historyLoaded: Boolean,
)

internal fun newSessionModelError(error: Throwable, fallback: String): String {
    val chatError = error as? ChatException
    if (chatError?.code == "model_unavailable") return "新会话所选模型已不可用，请到设置 → 模型设置重新选择。"
    return chatError?.message?.takeIf { it.isNotBlank() } ?: fallback
}

internal sealed interface SessionEnsureResult {
    data object Ready : SessionEnsureResult
    data object NotNeeded : SessionEnsureResult
    data class Blocked(val message: String) : SessionEnsureResult
    data object ChangedTarget : SessionEnsureResult
}

/**
 * Shared first-request gate: load the target conversation on demand, decide the snapshot only
 * after the real history is known, write it once, and discard everything if the account, role or
 * conversation changed while the request was in flight. A blocked result means the caller must not
 * POST the message/material.
 */
internal suspend fun ensureSessionForRequest(
    seed: SessionModelSeed,
    state: () -> SessionRequestState,
    loadHistory: suspend () -> Unit,
    writeSnapshot: suspend (source: String, modelId: String) -> Unit,
    isStillCurrent: () -> Boolean,
    isUnauthorized: (Throwable) -> Boolean = { false },
    loadSessionInfo: (suspend () -> ChatSessionInfo)? = null,
): SessionEnsureResult {
    var current = state()
    var gate = sessionSnapshotGate(seed, current.info, current.hasMessages, current.historyLoaded)
    if (gate == SessionSnapshotGate.NOT_NEEDED) return SessionEnsureResult.NotNeeded
    if (gate == SessionSnapshotGate.WAIT_HISTORY) {
        try {
            loadHistory()
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (isUnauthorized(e)) return SessionEnsureResult.Blocked("登录已失效，未发送。")
            return SessionEnsureResult.Blocked("无法加载该会话的历史，未发送；草稿已保留。")
        }
        if (!isStillCurrent()) return SessionEnsureResult.ChangedTarget
        current = state()
        gate = sessionSnapshotGate(seed, current.info, current.hasMessages, current.historyLoaded)
        if (gate == SessionSnapshotGate.NOT_NEEDED) return SessionEnsureResult.NotNeeded
        if (gate == SessionSnapshotGate.WAIT_HISTORY) {
            return SessionEnsureResult.Blocked("会话历史尚不可用，未发送；草稿已保留。")
        }
    }
    val source = seed.source ?: return SessionEnsureResult.NotNeeded
    return try {
        if (current.info == null && loadSessionInfo != null) {
            val info = loadSessionInfo()
            if (!isStillCurrent()) return SessionEnsureResult.ChangedTarget
            if (!needsSessionModelSnapshot(seed, info, state().hasMessages)) return SessionEnsureResult.NotNeeded
        }
        writeSnapshot(source, seed.modelId.orEmpty())
        if (!isStillCurrent()) SessionEnsureResult.ChangedTarget else SessionEnsureResult.Ready
    } catch (e: Throwable) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        if (isUnauthorized(e)) {
            SessionEnsureResult.Blocked("登录已失效，未发送。")
        } else {
            SessionEnsureResult.Blocked(newSessionModelError(e, "无法确定本会话的模型，未发送。"))
        }
    }
}
