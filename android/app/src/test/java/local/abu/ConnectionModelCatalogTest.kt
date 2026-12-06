package local.abu

import kotlinx.coroutines.test.runTest
import local.abu.data.RoleModel
import local.abu.ui.model.AuthMode
import local.abu.ui.model.ConnectionModelCatalog
import local.abu.ui.model.SavedConnection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnectionModelCatalogTest {
    private val home = SavedConnection("https://home.example.com", "a".repeat(32), "alice", AuthMode.ACCOUNT)
    private val work = SavedConnection("https://work.example.com", "b".repeat(32), "bob", AuthMode.ACCOUNT)

    @Test
    fun eachConnectionLoadsWithItsOwnCredentials() = runTest {
        val seen = mutableListOf<SavedConnection>()
        val catalog = ConnectionModelCatalog { saved ->
            seen += saved
            if (saved.origin.contains("work")) {
                listOf(RoleModel("code", "代码审查", vision = false, destinationId = "w-route"))
            } else {
                listOf(RoleModel("life", "日常整理", vision = false, destinationId = "h-route"))
            }
        }
        catalog.load(home)
        assertEquals("https://home.example.com", seen.single().serverUrl)
        assertEquals("life", catalog.models.single().id)
        assertEquals(home.accountKey, catalog.accountKey)

        catalog.load(work)
        assertEquals("https://work.example.com", seen.last().serverUrl)
        assertEquals(work.token, seen.last().token)
        assertEquals("code", catalog.models.single().id)
        assertEquals(work.accountKey, catalog.accountKey)
    }

    @Test
    fun failureKeepsTheServerChoiceExplainable() = runTest {
        val catalog = ConnectionModelCatalog { throw IllegalStateException("offline") }
        catalog.load(work)
        assertTrue(catalog.models.isEmpty())
        assertNotNull(catalog.error)
        assertEquals(work.accountKey, catalog.accountKey)
        assertNull(catalog.models.firstOrNull())
    }
}
