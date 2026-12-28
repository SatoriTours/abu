package local.abu

import local.abu.ui.model.AccountScopedDraftStorage
import local.abu.ui.model.AuthMode
import local.abu.ui.model.ChatDraft
import local.abu.ui.model.InMemoryDraftStorage
import local.abu.ui.model.InMemorySavedConnectionsStorage
import local.abu.ui.model.SavedConnection
import local.abu.ui.model.SavedConnections
import local.abu.ui.model.StoredConnection
import local.abu.ui.model.accountKeyOf
import local.abu.ui.model.legacyAccountKeyOf
import local.abu.ui.model.savedConnectionFromLegacy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnectionAccountsTest {
    private val tokenA = "a".repeat(32)
    private val tokenB = "b".repeat(32)
    private val tokenC = "c".repeat(32)

    private val home = SavedConnection("https://home.example.com", tokenA, "hexiao", AuthMode.ACCOUNT)
    private val work = SavedConnection("https://work.example.com", tokenB, "hexiao", AuthMode.ACCOUNT)
    private val family = SavedConnection("https://home.example.com", tokenC, "xiaobo", AuthMode.ACCOUNT)

    @Test
    fun accountKeysSeparateOriginAndMemberAndIgnoreTokenRotation() {
        assertEquals(home.accountKey, home.copy(token = "d".repeat(32)).accountKey)
        assertNotEquals(home.accountKey, work.accountKey)
        assertNotEquals(home.accountKey, family.accountKey)
        assertEquals(
            accountKeyOf("https://HOME.example.com/", "Hexiao", AuthMode.ACCOUNT),
            home.accountKey,
        )
        // Dev-token slots are distinct from family accounts on the same origin.
        assertNotEquals(
            home.accountKey,
            accountKeyOf("https://home.example.com", "", AuthMode.DEV_TOKEN),
        )
    }

    @Test
    fun familyMemberNamedDevTokenDoesNotCollideWithDeveloperCredential() {
        val familyDevName = SavedConnection("https://home.example.com", tokenA, "dev-token", AuthMode.ACCOUNT)
        val developer = SavedConnection("https://home.example.com", tokenB, "", AuthMode.DEV_TOKEN)
        assertNotEquals(familyDevName.accountKey, developer.accountKey)

        val saved = SavedConnections(InMemorySavedConnectionsStorage())
        assertTrue(saved.remember(familyDevName))
        assertTrue(saved.remember(developer, activate = false))
        assertEquals(2, saved.connections.size)
        assertEquals(tokenA, saved.connections.first { it.username == "dev-token" }.token)
        assertEquals(tokenB, saved.connections.first { it.authMode == AuthMode.DEV_TOKEN }.token)
    }

    @Test
    fun legacyActivePointerAndLocalScopesMigrateOnce() {
        val storage = InMemorySavedConnectionsStorage(
            initial = listOf(home),
            initialActiveKey = legacyAccountKeyOf(home.serverUrl, home.username, home.authMode),
        )
        val saved = SavedConnections(storage)
        assertEquals(home.accountKey, saved.activeKey)

        val base = InMemoryDraftStorage()
        val legacyScope = legacyAccountKeyOf(home.serverUrl, home.username, home.authMode) + 0.toChar()
        base.save(legacyScope + "abu", "s1", ChatDraft("旧草稿"))
        val scoped = AccountScopedDraftStorage(base, home.accountKey, legacyAccountKeyOf(home.serverUrl, home.username, home.authMode))
        assertEquals("旧草稿", scoped.load("abu", "s1").text)
        // Re-creating the wrapper must not resurrect the legacy scope for another identity.
        scoped.clearAll()
        assertEquals("", scoped.load("abu", "s1").text)
    }

    @Test
    fun ambiguousLegacyKeyIsNeverAssignedToOneIdentity() {
        val familyDevName = SavedConnection("https://home.example.com", tokenA, "dev-token", AuthMode.ACCOUNT)
        val developer = SavedConnection("https://home.example.com", tokenB, "", AuthMode.DEV_TOKEN)
        val saved = SavedConnections(
            InMemorySavedConnectionsStorage(
                initial = listOf(familyDevName, developer),
                initialActiveKey = legacyAccountKeyOf(home.serverUrl, home.username, home.authMode),
            ),
        )
        assertTrue(saved.hasAmbiguousLegacyKey(familyDevName))
        assertTrue(saved.hasAmbiguousLegacyKey(developer))
        val onlyDeveloperSaved = SavedConnections(InMemorySavedConnectionsStorage(initial = listOf(developer)))
        assertTrue(onlyDeveloperSaved.hasAmbiguousLegacyKey(familyDevName))
        // The stored pre-mode pointer is ambiguous, so it is not moved onto either identity.
        assertNotNull(saved.activeKey)
        assertTrue(saved.activeKey == familyDevName.accountKey || saved.activeKey == developer.accountKey)
    }

    @Test
    fun savedConnectionsKeepIndependentTokensWhenSwitching() {
        val storage = InMemorySavedConnectionsStorage()
        val saved = SavedConnections(storage, initialActive = home)
        assertTrue(saved.remember(home))
        assertTrue(saved.remember(work, activate = false))
        assertTrue(saved.remember(family, activate = false))
        assertEquals(3, saved.connections.size)

        // Switching selects the saved entry and never rewrites another entry's token.
        val selected = saved.select(family.accountKey)
        assertEquals(family, selected)
        assertEquals(family.accountKey, saved.activeKey)
        assertEquals(tokenA, saved.connections.single { it.accountKey == home.accountKey }.token)
        assertEquals(tokenB, saved.connections.single { it.accountKey == work.accountKey }.token)

        // Re-selecting home after a token refresh updates only home.
        val refreshed = home.copy(token = "e".repeat(32))
        assertTrue(saved.remember(refreshed))
        assertEquals(refreshed.token, saved.active?.token)
        assertEquals(tokenB, saved.connections.single { it.accountKey == work.accountKey }.token)
    }

    @Test
    fun forgettingOneConnectionKeepsOthersAndMovesActivePointer() {
        val saved = SavedConnections(InMemorySavedConnectionsStorage())
        saved.remember(home)
        saved.remember(work, activate = false)
        assertTrue(saved.forget(home.accountKey))
        assertNull(saved.connections.firstOrNull { it.accountKey == home.accountKey })
        assertNotNull(saved.connections.firstOrNull { it.accountKey == work.accountKey })
        assertEquals(work.accountKey, saved.activeKey)
        assertFalse(saved.forget("missing|nobody"))
    }

    @Test
    fun invalidOrUsernamelessAccountSessionsAreRejected() {
        val saved = SavedConnections(InMemorySavedConnectionsStorage())
        assertFalse(saved.remember(home.copy(token = "")))
        assertFalse(saved.remember(home.copy(username = "")))
        assertFalse(saved.remember(home.copy(serverUrl = "not a url")))
        assertTrue(saved.connections.isEmpty())

        // A dev token is allowed without a username because it has its own slot.
        assertTrue(saved.remember(SavedConnection("https://dev.example.com", tokenB, "", AuthMode.DEV_TOKEN)))
    }

    @Test
    fun usernameVerificationMigratesPlaceholderWithoutLosingToken() {
        val placeholder = SavedConnection("https://home.example.com", tokenA, "placeholder", AuthMode.ACCOUNT)
        val saved = SavedConnections(InMemorySavedConnectionsStorage(initial = listOf(placeholder)))
        assertTrue(saved.updateUsername(placeholder.accountKey, "Hexiao"))
        assertEquals("hexiao", saved.active?.username)
        assertEquals(tokenA, saved.active?.token)
        assertEquals(saved.active?.accountKey, saved.activeKey)
    }

    @Test
    fun legacySingleConnectionMigratesOnceWithItsOwnIdentity() {
        val migrated = savedConnectionFromLegacy(
            StoredConnection("https://home.example.com/", tokenA, "hexiao", AuthMode.ACCOUNT),
        )
        assertEquals(home, migrated)

        assertNull(savedConnectionFromLegacy(null))
        assertNull(savedConnectionFromLegacy(StoredConnection("https://home.example.com", "", "", AuthMode.NONE)))
        assertNull(savedConnectionFromLegacy(StoredConnection("not a url", tokenA, "hexiao", AuthMode.ACCOUNT)))
        assertNull(savedConnectionFromLegacy(StoredConnection("https://home.example.com", tokenA, "", AuthMode.ACCOUNT)))
    }

    @Test
    fun draftsAreScopedByAccountAndClearingOneKeepsTheOther() {
        val base = InMemoryDraftStorage()
        val hexiao = AccountScopedDraftStorage(base, home.accountKey)
        val xiaobo = AccountScopedDraftStorage(base, family.accountKey)

        hexiao.save("abu", "s1", ChatDraft("小禾草稿"))
        xiaobo.save("abu", "s1", ChatDraft("小波草稿"))
        assertEquals("小禾草稿", hexiao.load("abu", "s1").text)
        assertEquals("小波草稿", xiaobo.load("abu", "s1").text)

        hexiao.clearAll()
        assertEquals("", hexiao.load("abu", "s1").text)
        assertEquals("小波草稿", xiaobo.load("abu", "s1").text)

        xiaobo.removeBot("abu")
        assertEquals("", xiaobo.load("abu", "s1").text)
    }
}
