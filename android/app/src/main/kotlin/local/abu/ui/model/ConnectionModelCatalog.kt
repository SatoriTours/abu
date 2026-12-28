package local.abu.ui.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import local.abu.data.BotsException
import local.abu.data.RoleModel

/** Prefer the live login for its own account, even if saving that login failed. */
internal fun modelSettingsConnection(active: SavedConnection?, saved: List<SavedConnection>, accountKey: String): SavedConnection? =
    active?.takeIf { it.accountKey == accountKey } ?: saved.firstOrNull { it.accountKey == accountKey }

/** A catalog belongs to one connection for the lifetime of the settings destination. */
internal class ConnectionModelCatalog(
    private val connection: SavedConnection,
    private val fetch: suspend (SavedConnection) -> List<RoleModel>,
) {
    var models by mutableStateOf<List<RoleModel>?>(null)
        private set
    var loading by mutableStateOf(true)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    suspend fun load() {
        loading = true
        error = null
        models = null
        try {
            val loaded = fetch(connection)
            currentCoroutineContext().ensureActive()
            models = loaded
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            error = if ((e as? BotsException)?.statusCode == 401) {
                "该连接的登录已失效，请重新登录后刷新模型目录。"
            } else {
                "无法读取该服务器的模型目录，请检查连接后重试。"
            }
        } finally {
            loading = false
        }
    }
}

/** A selected model can only be declared missing after a successful catalog load. */
internal fun connectionModelChoiceLabel(choice: ConnectionModelChoice, models: List<RoleModel>?): String =
    when (choice.mode) {
        ConnectionModelMode.UNSET -> "跟随角色"
        ConnectionModelMode.FOLLOW_SERVER_DEFAULT -> "跟随服务器默认"
        ConnectionModelMode.SELECTED -> models?.firstOrNull { it.id == choice.modelId }?.name?.let { "指定模型 · $it" }
            ?: if (models == null) "指定模型 · ${choice.modelId}" else "指定模型不可用 · ${choice.modelId}"
    }
