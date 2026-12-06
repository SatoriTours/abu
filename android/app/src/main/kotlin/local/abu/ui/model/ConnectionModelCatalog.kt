package local.abu.ui.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import local.abu.data.RoleModel

/** Loads one saved connection's own model catalog with that connection's token. */
internal class ConnectionModelCatalog(
    private val fetch: suspend (SavedConnection) -> List<RoleModel>,
) {
    var accountKey by mutableStateOf<String?>(null)
        private set
    var models by mutableStateOf<List<RoleModel>>(emptyList())
        private set
    var loading by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    suspend fun load(connection: SavedConnection, force: Boolean = false) {
        if (!force && accountKey == connection.accountKey && (loading || models.isNotEmpty() || error != null)) return
        accountKey = connection.accountKey
        loading = true
        error = null
        try {
            val loaded = fetch(connection)
            models = loaded
        } catch (e: Exception) {
            models = emptyList()
            error = "无法读取该服务器的模型目录，请检查连接后重试"
        } finally {
            loading = false
        }
    }

    fun clearError() {
        error = null
    }
}

/** Explainable label for the saved per-connection choice. */
internal fun connectionModelChoiceLabel(choice: ConnectionModelChoice, models: List<RoleModel>): String =
    when (choice.mode) {
        ConnectionModelMode.UNSET -> "未设置（新会话跟随角色）"
        ConnectionModelMode.FOLLOW_SERVER_DEFAULT -> "跟随服务器默认"
        ConnectionModelMode.SELECTED -> models.firstOrNull { it.id == choice.modelId }?.name
            ?: "已下架（" + choice.modelId + "）"
    }
