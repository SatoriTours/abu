package local.abu.ui.model

import android.content.Context
import local.abu.data.DEFAULT_SESSION_ID

internal data class ChatDraft(val text: String = "", val revision: String = "")

internal interface DraftStorage {
    fun load(botId: String, sessionId: String = DEFAULT_SESSION_ID): ChatDraft
    fun save(botId: String, sessionId: String = DEFAULT_SESSION_ID, draft: ChatDraft)
    fun clearConfirmed(botId: String, sessionId: String, revision: String)
    fun removeSession(botId: String, sessionId: String)
    fun removeBot(botId: String)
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

    override fun clearAll() {
        entries.clear()
    }
}

internal class SharedPrefsDraftStorage(context: Context) : DraftStorage {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(botId: String, sessionId: String): ChatDraft {
        val key = keyOf(botId, sessionId)
        return ChatDraft(prefs.getString(key, "").orEmpty(), prefs.getString("$key:revision", "").orEmpty())
    }

    override fun save(botId: String, sessionId: String, draft: ChatDraft) {
        val key = keyOf(botId, sessionId)
        if (draft.text.isEmpty()) removeSession(botId, sessionId)
        else prefs.edit().putString(key, draft.text).putString("$key:revision", draft.revision).apply()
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
        prefs.edit().remove(key).remove("$key:revision").apply()
    }

    override fun removeBot(botId: String) {
        val prefix = "$botId:"
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith(prefix) }.forEach(editor::remove)
        editor.apply()
    }

    override fun clearAll() {
        prefs.edit().clear().apply()
    }

    private fun keyOf(botId: String, sessionId: String): String = "$botId:$sessionId"

    private companion object {
        const val PREFS_NAME = "abu_chat_drafts"
    }
}
