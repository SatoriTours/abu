package local.abu.ui.model

import android.content.Context
import android.content.SharedPreferences
import local.abu.data.DEFAULT_SESSION_ID

internal data class ChatDraft(val text: String = "", val revision: String = "")

internal interface DraftStorage {
    fun load(botId: String, sessionId: String = DEFAULT_SESSION_ID): ChatDraft
    fun save(botId: String, sessionId: String = DEFAULT_SESSION_ID, draft: ChatDraft)
    fun clearConfirmed(botId: String, sessionId: String, revision: String)
    fun removeSession(botId: String, sessionId: String)
    fun removeBot(botId: String)

    /** Clears only entries whose bot id starts with [prefix]; other accounts stay untouched. */
    fun clearScope(prefix: String) {}

    /** One-time move of entries written under the pre-mode identity key. */
    fun migrateScope(from: String, to: String) {}

    fun clearAll()
}

internal class InMemoryDraftStorage : DraftStorage {
    private val entries = mutableMapOf<Pair<String, String>, ChatDraft>()

    override fun load(botId: String, sessionId: String): ChatDraft = entries[botId to sessionId] ?: ChatDraft()

    override fun save(botId: String, sessionId: String, draft: ChatDraft) {
        if (draft.text.isEmpty()) entries.remove(botId to sessionId)
        else entries[botId to sessionId] = draft
    }

    override fun clearConfirmed(botId: String, sessionId: String, revision: String) {
        if (load(botId, sessionId).revision == revision) removeSession(botId, sessionId)
    }

    override fun removeSession(botId: String, sessionId: String) {
        entries.remove(botId to sessionId)
    }

    override fun removeBot(botId: String) {
        entries.keys.removeAll { it.first == botId }
    }

    override fun clearScope(prefix: String) {
        entries.keys.removeAll { it.first.startsWith(prefix) }
    }

    override fun migrateScope(from: String, to: String) {
        val moved = entries.entries.filter { it.key.first.startsWith(from) }
        moved.forEach { (key, value) ->
            entries.remove(key)
            entries[(to + key.first.removePrefix(from)) to key.second] = value
        }
    }

    override fun clearAll() {
        entries.clear()
    }
}

internal class SharedPrefsDraftStorage(context: Context, private val durable: Boolean = false) : DraftStorage {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun write(editor: SharedPreferences.Editor) {
        if (durable) check(editor.commit()) else editor.apply()
    }

    override fun load(botId: String, sessionId: String): ChatDraft {
        val key = keyOf(botId, sessionId)
        return ChatDraft(prefs.getString(key, "").orEmpty(), prefs.getString("$key:revision", "").orEmpty())
    }

    override fun save(botId: String, sessionId: String, draft: ChatDraft) {
        val key = keyOf(botId, sessionId)
        if (draft.text.isEmpty()) removeSession(botId, sessionId)
        else write(prefs.edit().putString(key, draft.text).putString("$key:revision", draft.revision))
    }

    override fun clearConfirmed(botId: String, sessionId: String, revision: String) {
        val key = keyOf(botId, sessionId)
        if (load(botId, sessionId).revision == revision) {
            // Do not release the durable receipt slot while the old composer text is still on disk.
            check(prefs.edit().remove(key).remove("$key:revision").commit())
        }
    }

    override fun removeSession(botId: String, sessionId: String) {
        val key = keyOf(botId, sessionId)
        write(prefs.edit().remove(key).remove("$key:revision"))
    }

    override fun removeBot(botId: String) {
        val prefix = "$botId:"
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith(prefix) }.forEach(editor::remove)
        write(editor)
    }

    override fun clearScope(prefix: String) {
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith(prefix) }.forEach(editor::remove)
        write(editor)
    }

    override fun migrateScope(from: String, to: String) {
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith(from) }.forEach { key ->
            (prefs.all[key] as? String)?.let { value -> editor.putString(to + key.removePrefix(from), value) }
            editor.remove(key)
        }
        write(editor)
    }

    override fun clearAll() {
        prefs.edit().clear().apply()
    }

    private fun keyOf(botId: String, sessionId: String): String = "$botId:$sessionId"

    private companion object {
        const val PREFS_NAME = "abu_chat_drafts"
    }
}

/**
 * Namespaces every draft key by connection account so switching servers or family members keeps
 * each member's unsent drafts exactly where they left them.
 */
internal class AccountScopedDraftStorage(
    private val base: DraftStorage,
    accountKey: String,
    legacyAccountKey: String? = null,
) : DraftStorage {
    private val scope = accountKey + 0.toChar()

    init {
        if (legacyAccountKey != null && legacyAccountKey != accountKey) {
            base.migrateScope(legacyAccountKey + 0.toChar(), scope)
        }
    }

    private fun scoped(botId: String) = scope + botId

    override fun load(botId: String, sessionId: String): ChatDraft = base.load(scoped(botId), sessionId)

    override fun save(botId: String, sessionId: String, draft: ChatDraft) =
        base.save(scoped(botId), sessionId, draft)

    override fun clearConfirmed(botId: String, sessionId: String, revision: String) =
        base.clearConfirmed(scoped(botId), sessionId, revision)

    override fun removeSession(botId: String, sessionId: String) =
        base.removeSession(scoped(botId), sessionId)

    override fun removeBot(botId: String) = base.removeBot(scoped(botId))

    override fun clearScope(prefix: String) = base.clearScope(scope + prefix)

    override fun clearAll() = base.clearScope(scope)
}
