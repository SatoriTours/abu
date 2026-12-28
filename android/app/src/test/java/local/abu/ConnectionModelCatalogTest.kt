package local.abu

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import local.abu.data.RoleModel
import local.abu.ui.model.AuthMode
import local.abu.ui.model.ConnectionModelCatalog
import local.abu.ui.model.ConnectionModelChoice
import local.abu.ui.model.ConnectionModelMode
import local.abu.ui.model.SavedConnection
import local.abu.ui.model.connectionModelChoiceLabel
import local.abu.ui.model.modelSettingsConnection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ConnectionModelCatalogTest {
    private val home = SavedConnection("https://home.example.com", "a".repeat(32), "alice", AuthMode.ACCOUNT)
    private val work = SavedConnection("https://work.example.com", "b".repeat(32), "bob", AuthMode.ACCOUNT)

    @Test
    fun eachConnectionLoadsWithItsOwnCredentials() = runTest {
        val seen = mutableListOf<SavedConnection>()
        val fetch: suspend (SavedConnection) -> List<RoleModel> = { saved ->
            seen += saved
            if (saved.origin.contains("work")) {
                listOf(RoleModel("code", "代码审查", vision = false, destinationId = "w-route"))
            } else {
                listOf(RoleModel("life", "日常整理", vision = false, destinationId = "h-route"))
            }
        }
        val homeCatalog = ConnectionModelCatalog(home, fetch)
        homeCatalog.load()
        assertEquals("https://home.example.com", seen.single().serverUrl)
        assertEquals("life", homeCatalog.models?.single()?.id)

        val workCatalog = ConnectionModelCatalog(work, fetch)
        workCatalog.load()
        assertEquals("https://work.example.com", seen.last().serverUrl)
        assertEquals(work.token, seen.last().token)
        assertEquals("code", workCatalog.models?.single()?.id)
        assertEquals("life", homeCatalog.models?.single()?.id)
    }

    @Test
    fun activeLoginWorksWithoutASavedRecordAndTakesPriorityOverAnOldToken() {
        val older = home.copy(token = "o".repeat(32))
        assertEquals(home, modelSettingsConnection(home, listOf(work), home.accountKey))
        assertEquals(home, modelSettingsConnection(home, listOf(older, work), home.accountKey))
        assertEquals(work, modelSettingsConnection(home, listOf(work), work.accountKey))
        assertNull(modelSettingsConnection(work, emptyList(), home.accountKey))
    }

    @Test
    fun refreshDistinguishesFailureEmptyAndRestoredCatalog() = runTest {
        val model = RoleModel("code", "代码审查", vision = false)
        var response: List<RoleModel>? = null
        val catalog = ConnectionModelCatalog(work) { response ?: error("offline") }
        val choice = ConnectionModelChoice(ConnectionModelMode.SELECTED, model.id)
        catalog.load()
        assertNull(catalog.models)
        assertNotNull(catalog.error)
        assertEquals("指定模型 · code", connectionModelChoiceLabel(choice, catalog.models))
        response = emptyList()
        catalog.load()
        assertEquals(emptyList(), catalog.models)
        assertNull(catalog.error)
        assertEquals("指定模型不可用 · code", connectionModelChoiceLabel(choice, catalog.models))
        response = listOf(model)
        catalog.load()
        assertEquals("指定模型 · 代码审查", connectionModelChoiceLabel(choice, catalog.models))
    }

    @Test
    fun cancellationDoesNotBecomeACatalogError() = runTest {
        val started = CompletableDeferred<Unit>()
        val catalog = ConnectionModelCatalog(home) {
            started.complete(Unit)
            CompletableDeferred<List<RoleModel>>().await()
        }
        val pending = launch { catalog.load() }
        started.await()
        pending.cancelAndJoin()
        assertNull(catalog.error)
        assertNull(catalog.models)
    }
}
