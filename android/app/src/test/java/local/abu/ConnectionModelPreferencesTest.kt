package local.abu

import local.abu.data.Bot
import local.abu.data.ChatSessionInfo
import local.abu.ui.model.ConnectionModelChoice
import local.abu.ui.model.ConnectionModelMode
import local.abu.ui.model.ConnectionModelPreferences
import local.abu.ui.model.InMemoryConnectionModelStorage
import local.abu.ui.model.SessionModelSeed
import local.abu.ui.model.SessionEnsureResult
import local.abu.ui.model.SessionRequestState
import local.abu.ui.model.SessionSnapshotGate
import local.abu.ui.model.ensureSessionForRequest
import local.abu.ui.model.sessionSnapshotGate
import local.abu.ui.model.effectiveSessionModelId
import local.abu.ui.model.sessionSeed
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnectionModelPreferencesTest {
    private val homeKey = "https://home.example.com|account|alice"
    private val workKey = "https://work.example.com|account|bob"

    @Test
    fun choicesAreIsolatedPerConnectionAndPersist() {
        val storage = InMemoryConnectionModelStorage()
        val prefs = ConnectionModelPreferences(storage)
        assertEquals(ConnectionModelMode.UNSET, prefs.choice(homeKey).mode)

        assertTrue(prefs.set(homeKey, ConnectionModelChoice(ConnectionModelMode.SELECTED, "fast")))
        assertEquals(ConnectionModelChoice(ConnectionModelMode.SELECTED, "fast"), prefs.choice(homeKey))
        // Work server keeps its own default and is never changed by the home choice.
        assertEquals(ConnectionModelMode.UNSET, prefs.choice(workKey).mode)
        assertTrue(prefs.set(workKey, ConnectionModelChoice(ConnectionModelMode.FOLLOW_SERVER_DEFAULT)))

        val reopened = ConnectionModelPreferences(storage)
        assertEquals("fast", reopened.choice(homeKey).modelId)
        assertEquals(ConnectionModelMode.FOLLOW_SERVER_DEFAULT, reopened.choice(workKey).mode)
    }

    @Test
    fun legacyModelChoiceMigratesToTheModeAwareKey() {
        val storage = InMemoryConnectionModelStorage()
        val legacyKey = "https://home.example.com|alice"
        assertTrue(storage.save(legacyKey, ConnectionModelChoice(ConnectionModelMode.SELECTED, "fast")))
        val prefs = ConnectionModelPreferences(storage)
        assertEquals("fast", prefs.choice(homeKey).modelId)
    }

    @Test
    fun invalidChoicesAreRejectedAndOldEntrySurvives() {
        val storage = InMemoryConnectionModelStorage()
        val prefs = ConnectionModelPreferences(storage)
        assertTrue(prefs.set(homeKey, ConnectionModelChoice(ConnectionModelMode.SELECTED, "fast")))
        assertFalse(prefs.set(homeKey, ConnectionModelChoice(ConnectionModelMode.SELECTED, "")))
        assertFalse(prefs.set(homeKey, ConnectionModelChoice(ConnectionModelMode.FOLLOW_SERVER_DEFAULT, "fast")))
        assertEquals("fast", prefs.choice(homeKey).modelId)
    }

    @Test
    fun sessionSeedDistinguishesUnsetFollowDefaultAndExplicit() {
        val unset = ConnectionModelChoice()
        assertNull(unset.sessionSeed().source)
        assertNull(unset.sessionSeed().modelId)

        val follow = ConnectionModelChoice(ConnectionModelMode.FOLLOW_SERVER_DEFAULT)
        assertEquals(ChatSessionInfo.MODEL_SOURCE_DEFAULT, follow.sessionSeed().source)
        assertEquals("", follow.sessionSeed().modelId)

        val pinned = ConnectionModelChoice(ConnectionModelMode.SELECTED, "deep")
        assertEquals(ChatSessionInfo.MODEL_SOURCE_SELECTED, pinned.sessionSeed().source)
        assertEquals("deep", pinned.sessionSeed().modelId)
    }

    @Test
    fun firstSendRequiresSnapshotOnlyForFreshUnsetSession() {
        val seed = ConnectionModelChoice(ConnectionModelMode.SELECTED, "fast").sessionSeed()
        val legacy = ChatSessionInfo("default", "abu", "默认对话", "", "")
        assertTrue(local.abu.ui.model.needsSessionModelSnapshot(seed, legacy, hasMessages = false))
        assertFalse(local.abu.ui.model.needsSessionModelSnapshot(seed, legacy, hasMessages = true))
        assertFalse(
            local.abu.ui.model.needsSessionModelSnapshot(
                seed,
                legacy.copy(modelSource = ChatSessionInfo.MODEL_SOURCE_SELECTED, modelId = "fast"),
                hasMessages = false,
            ),
        )
        assertFalse(
            local.abu.ui.model.needsSessionModelSnapshot(
                SessionModelSeed(null, null), legacy, hasMessages = false,
            ),
        )
    }

    @Test
    fun snapshotGateWaitsForHistoryAndNeverNeedsLegacySessions() {
        val seed = ConnectionModelChoice(ConnectionModelMode.SELECTED, "fast").sessionSeed()
        val legacy = ChatSessionInfo("default", "abu", "默认对话", "", "")
        assertEquals(
            SessionSnapshotGate.WAIT_HISTORY,
            sessionSnapshotGate(seed, legacy, hasMessages = false, historyLoaded = false),
        )
        assertEquals(
            SessionSnapshotGate.NEEDED,
            sessionSnapshotGate(seed, legacy, hasMessages = false, historyLoaded = true),
        )
        assertEquals(
            SessionSnapshotGate.NOT_NEEDED,
            sessionSnapshotGate(seed, legacy, hasMessages = true, historyLoaded = true),
        )
        assertEquals(
            SessionSnapshotGate.NOT_NEEDED,
            sessionSnapshotGate(SessionModelSeed(null, null), legacy, hasMessages = false, historyLoaded = true),
        )
    }

    @Test
    fun existingEmptySessionsKeepTheirRoleModel() = runTest {
        val seed = ConnectionModelChoice(ConnectionModelMode.SELECTED, "fast").sessionSeed()
        val existing = ChatSessionInfo("custom", "abu", "旧对话", "2026-12-28T00:00:00Z", "")
        assertEquals(SessionSnapshotGate.NOT_NEEDED, sessionSnapshotGate(seed, existing, false, true))
        val result = ensureSessionForRequest(
            seed = seed,
            state = { SessionRequestState(null, false, true) },
            loadHistory = { error("history is already loaded") },
            writeSnapshot = { _, _ -> error("existing empty default session must remain unchanged") },
            isStillCurrent = { true },
            loadSessionInfo = { existing.copy(id = "default") },
        )
        assertEquals(SessionEnsureResult.NotNeeded, result)
    }

    @Test
    fun ensureLoadsColdHistoryThenWritesSnapshotBeforePost() = runTest {
        var loaded = false
        var hasMessages = false
        var info: ChatSessionInfo? = ChatSessionInfo("default", "abu", "默认对话", "", "")
        val order = mutableListOf<String>()
        val seed = ConnectionModelChoice(ConnectionModelMode.SELECTED, "fast").sessionSeed()
        val result = ensureSessionForRequest(
            seed = seed,
            state = { SessionRequestState(info, hasMessages, loaded) },
            loadHistory = {
                order += "load"
                loaded = true
            },
            writeSnapshot = { source, modelId ->
                order += "write:" + source + ":" + modelId
                info = info!!.copy(modelSource = ChatSessionInfo.MODEL_SOURCE_SELECTED, modelId = modelId)
            },
            isStillCurrent = { true },
        )
        assertEquals(SessionEnsureResult.Ready, result)
        assertEquals(listOf("load", "write:selected:fast"), order)
        order += "post"
        assertEquals(listOf("load", "write:selected:fast", "post"), order)
    }

    @Test
    fun ensureSkipsWriteForLegacyConversationWithHistory() = runTest {
        var loaded = false
        var hasMessages = false
        var wrote = false
        val seed = ConnectionModelChoice(ConnectionModelMode.SELECTED, "fast").sessionSeed()
        val result = ensureSessionForRequest(
            seed = seed,
            state = { SessionRequestState(null, hasMessages, loaded) },
            loadHistory = {
                loaded = true
                hasMessages = true
            },
            writeSnapshot = { _, _ -> wrote = true },
            isStillCurrent = { true },
        )
        assertEquals(SessionEnsureResult.NotNeeded, result)
        assertFalse(wrote)
    }

    @Test
    fun ensureBlocksOn401AndOnTargetChangeWithoutWritingWrongModel() = runTest {
        val seed = ConnectionModelChoice(ConnectionModelMode.SELECTED, "fast").sessionSeed()
        var current = true
        var wrote = false
        val unauthorized = ensureSessionForRequest(
            seed = seed,
            state = { SessionRequestState(ChatSessionInfo("default", "abu", "默认", "", ""), false, true) },
            loadHistory = {},
            writeSnapshot = { _, _ -> throw IllegalStateException("unauthorized") },
            isStillCurrent = { true },
            isUnauthorized = { it.message == "unauthorized" },
        )
        assertTrue(unauthorized is SessionEnsureResult.Blocked)
        assertFalse(wrote)

        val changed = ensureSessionForRequest(
            seed = seed,
            state = { SessionRequestState(null, false, false) },
            loadHistory = { current = false },
            writeSnapshot = { _, _ -> wrote = true },
            isStillCurrent = { current },
        )
        assertEquals(SessionEnsureResult.ChangedTarget, changed)
        assertFalse(wrote)
    }

    @Test
    fun ensureBlocksWhenHistoryCannotBeLoaded() = runTest {
        val seed = ConnectionModelChoice(ConnectionModelMode.SELECTED, "fast").sessionSeed()
        val result = ensureSessionForRequest(
            seed = seed,
            state = { SessionRequestState(null, false, false) },
            loadHistory = { throw IllegalStateException("network") },
            writeSnapshot = { _, _ -> error("must not write") },
            isStillCurrent = { true },
        )
        assertTrue(result is SessionEnsureResult.Blocked)
    }

    @Test
    fun effectiveModelPrefersSessionSnapshotThenRole() {
        val bot = Bot("abu", "阿布", "", local.abu.data.BotAvatar.ABU, 1, "role-model")
        val legacy = ChatSessionInfo("default", "abu", "默认对话", "", "")
        assertEquals("role-model", effectiveSessionModelId(bot, legacy))
        assertEquals("role-model", effectiveSessionModelId(bot, null))

        val follow = legacy.copy(modelSource = ChatSessionInfo.MODEL_SOURCE_DEFAULT)
        assertEquals("", effectiveSessionModelId(bot, follow))

        val pinned = legacy.copy(modelSource = ChatSessionInfo.MODEL_SOURCE_SELECTED, modelId = "fast")
        assertEquals("fast", effectiveSessionModelId(bot, pinned))
    }
}
