package local.abu.miniapps

import local.abu.data.AppCatalogEntry
import local.abu.data.AppsException
import local.abu.data.GeneratedApp
import local.abu.data.GeneratedAppsException
import local.abu.data.GeneratedJob
import local.abu.data.GeneratedManifest
import local.abu.data.GeneratedSnapshot
import local.abu.data.GeneratedUpdate
import local.abu.ui.model.GeneratedOfflineEntries
import local.abu.ui.model.OfflineRecoveryScope
import local.abu.ui.model.serverScopedCacheDir
import java.io.File

/**
 * Offline-only [TodoService] used in [local.abu.ui.model.SessionPhase.OFFLINE_RECOVERY].
 * Structurally holds no HttpClient and never performs network IO even if a callback invokes it.
 */
internal object OfflineOnlyTodoService : TodoService {
    override suspend fun catalog(token: String): AppCatalogEntry =
        throw AppsException("offline_recovery_only")

    override suspend fun download(token: String, version: String): TodoBundle =
        throw AppsException("offline_recovery_only")

    override suspend fun connect(token: String): TodoConnection =
        throw AppsException("offline_recovery_only")
}

/**
 * Offline-only [GeneratedRuntimeSource] used in [local.abu.ui.model.SessionPhase.OFFLINE_RECOVERY].
 * Structurally holds no HttpClient and never performs network IO even if a callback invokes it.
 */
internal object OfflineOnlyGeneratedRuntimeSource : GeneratedRuntimeSource {
    override suspend fun currentVersion(appId: String): Int =
        throw GeneratedAppsException("offline_recovery_only")

    override suspend fun manifest(appId: String, version: Int): GeneratedManifest =
        throw GeneratedAppsException("offline_recovery_only")

    override suspend fun asset(manifest: GeneratedManifest, path: String, draft: String?): ByteArray =
        throw GeneratedAppsException("offline_recovery_only")

    override suspend fun job(id: String): GeneratedJob =
        throw GeneratedAppsException("offline_recovery_only")

    override suspend fun read(appId: String): GeneratedSnapshot =
        throw GeneratedAppsException("offline_recovery_only")

    override suspend fun write(appId: String, update: GeneratedUpdate, current: () -> Boolean): GeneratedSnapshot =
        throw GeneratedAppsException("offline_recovery_only")
}

internal data class OfflineGeneratedAppEntry(
    val app: GeneratedApp,
    val version: Int,
    val revision: Long,
    val hasOfflineDraft: Boolean,
    val hasPending: Boolean,
)

internal data class OfflineRecoveryMiniAppsInventory(
    val todoAvailable: Boolean = false,
    val todoRevision: Long? = null,
    val todoHasOfflineDraft: Boolean = false,
    val todoHasPending: Boolean = false,
    val generatedApps: List<OfflineGeneratedAppEntry> = emptyList(),
) {
    val hasAnyApp: Boolean get() = todoAvailable || generatedApps.isNotEmpty()
}

/**
 * Inspects local caches strictly scoped to `(scope.serverUrl, todoIdentity(scope.token))`.
 * Only exposes apps that have BOTH a verified cached resource bundle AND a confirmed snapshot.
 * Never reads or leaks caches belonging to another account, another server, or never-synced apps.
 */
internal fun inspectOfflineRecoveryMiniApps(
    cacheBaseDir: File,
    scope: OfflineRecoveryScope?,
): OfflineRecoveryMiniAppsInventory {
    if (scope == null || scope.serverUrl.isBlank() || scope.token.isBlank() || scope.username.isBlank()) {
        return OfflineRecoveryMiniAppsInventory()
    }
    val identity = todoIdentity(scope.token)

    // 1) Built-in Personal Todo: requires verified bundle + valid journal with confirmed snapshot.
    val todoDir = serverScopedCacheDir(cacheBaseDir, "miniapps", scope.serverUrl)
    val todoCache = TodoCache(todoDir)
    val preferredVersion = runCatching { todoCache.preferred(identity) }.getOrNull()
    val todoBundle = runCatching {
        preferredVersion?.let { todoCache.bundle(identity, it) }
            ?: TodoVersions.asReversed().firstNotNullOfOrNull { todoCache.bundle(identity, it) }
    }.getOrNull()
    val todoJournal = if (todoBundle != null) runCatching { todoCache.data(identity) }.getOrNull() else null
    val todoTimed = todoJournal?.timed
    val todoAvailable = todoBundle != null && todoTimed != null

    // 2) Installed Published Generated Apps: requires verified selected bundle + valid journal with confirmed snapshot.
    val genDir = serverScopedCacheDir(cacheBaseDir, "generated-miniapps", scope.serverUrl)
    val genCache = GeneratedCache(genDir)
    val entries = runCatching { GeneratedOfflineEntries(genDir.resolve("native-directory")).load(identity) }
        .getOrDefault(emptyList())
    val generatedApps = entries.mapNotNull { app ->
        val selectedVersion = runCatching { genCache.selected(identity, app.id) }.getOrNull() ?: return@mapNotNull null
        val verifiedBundle = runCatching { genCache.bundle(identity, app.id, selectedVersion) }.getOrNull()
            ?: return@mapNotNull null
        val journal = runCatching { genCache.journal(identity, app.id) }.getOrNull() ?: return@mapNotNull null
        val confirmed = journal.timed ?: return@mapNotNull null
        OfflineGeneratedAppEntry(
            app = app.copy(currentVersion = verifiedBundle.manifest.version),
            version = verifiedBundle.manifest.version,
            revision = confirmed.snapshot.revision,
            hasOfflineDraft = journal.offlineDraft != null,
            hasPending = journal.pending != null,
        )
    }

    return OfflineRecoveryMiniAppsInventory(
        todoAvailable = todoAvailable,
        todoRevision = todoTimed?.snapshot?.revision,
        todoHasOfflineDraft = todoAvailable && todoJournal.offlineDraft != null,
        todoHasPending = todoAvailable && todoJournal.pending != null,
        generatedApps = generatedApps,
    )
}
