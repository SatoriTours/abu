package local.abu.ui.model

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import local.abu.data.ModelConfig
import local.abu.data.ModelConfigClient
import local.abu.data.ModelConfigError
import local.abu.data.ModelConfigException

internal class ModelConfigEditor(
    private val client: ModelConfigClient,
    private val token: String,
    private val isCurrent: () -> Boolean,
    private val onUnauthorized: () -> Unit,
) {
    var config by mutableStateOf<ModelConfig?>(null)
        private set
    var error by mutableStateOf<ModelConfigError?>(null)
        private set
    var busy by mutableStateOf(false)
        private set

    suspend fun load() = runRequest { client.load(token) }

    suspend fun save(edit: ModelConfig, apiKey: String, providerKeys: Map<String, String> = emptyMap()): Boolean {
        val original = config ?: return false
        if (error == ModelConfigError.CONFLICT) return false
        return runRequest { client.save(token, original, edit, apiKey, providerKeys) }
    }

    private suspend fun runRequest(request: suspend () -> ModelConfig): Boolean {
        if (busy || !isCurrent()) return false
        busy = true
        val previousError = error
        try {
            val result = request()
            currentCoroutineContext().ensureActive()
            if (!isCurrent()) return false
            config = result
            error = null
            return true
        } catch (e: ModelConfigException) {
            currentCoroutineContext().ensureActive()
            if (!isCurrent()) return false
            when (e.error) {
                ModelConfigError.UNAUTHORIZED, ModelConfigError.FORBIDDEN, ModelConfigError.UNSUPPORTED -> {
                    config = null
                    error = e.error
                    if (e.error == ModelConfigError.UNAUTHORIZED) onUnauthorized()
                }
                else -> error = if (previousError == ModelConfigError.CONFLICT) previousError else e.error
            }
            return false
        } finally {
            busy = false
        }
    }
}
