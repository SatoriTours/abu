package local.abu.ui.model

import local.abu.data.GeneratedApp

internal enum class MiniappOpenResult { OPENED, DIRECTORY_MISSING_CLEARED, DIRECTORY_TRANSIENT }

/**
 * Opens a remembered installed tool through the real GeneratedUiState operations. A confirmed
 * missing app or a revoked/permission failure clears the memory; a transient catalog/open failure
 * only falls back to the directory and keeps the id for the next visit.
 */
internal class MiniappLauncher(
    private val apps: () -> List<GeneratedApp>,
    private val refreshCatalog: suspend () -> Boolean,
    private val openApp: suspend (GeneratedApp) -> Boolean,
    private val isDenied: () -> Boolean,
    private val showDirectory: () -> Unit,
) {
    suspend fun open(rememberedId: String, forget: () -> Unit): MiniappOpenResult {
        var app = apps().firstOrNull { it.id == rememberedId }
        var refreshSucceeded = false
        if (app == null) {
            refreshSucceeded = runCatching { refreshCatalog() }.getOrDefault(false)
            app = apps().firstOrNull { it.id == rememberedId }
        }
        if (app == null) {
            showDirectory()
            if (refreshSucceeded) {
                forget()
                return MiniappOpenResult.DIRECTORY_MISSING_CLEARED
            }
            return MiniappOpenResult.DIRECTORY_TRANSIENT
        }
        val opened = runCatching { openApp(app) }.getOrDefault(false)
        if (!opened) {
            showDirectory()
            if (isDenied()) {
                forget()
                return MiniappOpenResult.DIRECTORY_MISSING_CLEARED
            }
            return MiniappOpenResult.DIRECTORY_TRANSIENT
        }
        return MiniappOpenResult.OPENED
    }
}
