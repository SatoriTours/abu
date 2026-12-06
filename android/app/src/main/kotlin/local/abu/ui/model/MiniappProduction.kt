package local.abu.ui.model

import local.abu.data.GeneratedApp

/**
 * Production assembly used by AbuApp: the same GeneratedUiState instance that renders the center
 * decides whether a refresh is authoritative and whether an open actually reached the app.
 */
internal fun buildProductionMiniappLauncher(
    generated: GeneratedUiState,
    showDirectory: () -> Unit,
): MiniappLauncher = MiniappLauncher(
    apps = { generated.apps },
    refreshCatalog = { generated.refreshCenter() is CatalogRefreshResult.Authoritative },
    openApp = { app: GeneratedApp ->
        val result = generated.open(app)
        result != null && (generated.route as? GeneratedRoute.View)?.appId == app.id
    },
    isDenied = { generated.denial },
    showDirectory = showDirectory,
)
