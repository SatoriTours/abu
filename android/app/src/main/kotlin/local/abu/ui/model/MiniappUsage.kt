package local.abu.ui.model

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** The built-in tool id; generated tools use their installed application id. */
internal const val TODO_MINIAPP_ID = "todo"
/** Empty means the member has no remembered tool and should see the directory. */
internal const val NO_MINIAPP_ID = ""

internal interface MiniappUsageStorage {
    fun load(accountKey: String): String
    fun save(accountKey: String, toolId: String): Boolean
}

internal class InMemoryMiniappUsageStorage : MiniappUsageStorage {
    private val entries = mutableMapOf<String, String>()
    override fun load(accountKey: String): String = entries[accountKey].orEmpty()
    override fun save(accountKey: String, toolId: String): Boolean {
        entries[accountKey] = toolId
        return true
    }
}

internal class SharedPrefsMiniappUsageStorage(context: Context) : MiniappUsageStorage {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(accountKey: String): String = prefs.getString(key(accountKey), "").orEmpty()

    override fun save(accountKey: String, toolId: String): Boolean {
        prefs.edit().putString(key(accountKey), toolId).apply()
        return true
    }

    private fun key(accountKey: String) = "last_tool:" + accountKey

    private companion object {
        const val PREFS_NAME = "abu_miniapp_usage"
    }
}

/**
 * Remembers the last opened actual tool id per connection member, so a restart goes straight to
 * that installed tool. An id that is no longer installed or permitted falls back to the directory.
 */
internal class MiniappUsage(
    private val storage: MiniappUsageStorage,
    private val accountKey: String,
) {
    var lastToolId by mutableStateOf(loadInitial())
        private set

    private fun loadInitial(): String {
        val stored = storage.load(accountKey)
        // Old builds stored the category name "generated"; that is not an installed app id.
        return if (stored == "generated" || stored == "todo") {
            if (stored == "todo") TODO_MINIAPP_ID else NO_MINIAPP_ID
        } else {
            stored
        }
    }

    fun remember(toolId: String) {
        if (lastToolId == toolId) return
        lastToolId = toolId
        storage.save(accountKey, toolId)
    }
}
