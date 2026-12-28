package local.abu

import kotlinx.coroutines.test.runTest
import local.abu.data.Bot
import local.abu.data.BotAvatar
import local.abu.data.BotsException
import local.abu.data.RoleModel
import local.abu.data.decodeBotShare
import local.abu.ui.model.BotsState
import kotlin.test.*

class BotShareImportTest {
    private val text = """ABU-BOT-1:{"name":"读书助手","avatar":"leaf","instructions":"请用中文摘要","modelId":"vision"}"""
    private val existing = Bot("abu", "阿布", "", BotAvatar.ABU, 1)

    @Test
    fun previewDoesNotCreateAndUnavailableModelRequiresExplicitChoice() = runTest {
        val created = mutableListOf<Bot>()
        val state = BotsState(
            load = { listOf(existing) },
            create = { token, bot -> assertEquals("current-account", token); created += bot; bot },
            update = { _, _ -> error("import cannot update an existing role") },
            newId = { "new-role" },
        )
        state.setToken("current-account")
        state.refresh()
        state.startCreate()
        state.previewImport(decodeBotShare(text))
        assertTrue(state.importedDraft)
        assertEquals("vision", state.fields.modelId)
        assertEquals("读书助手", state.fields.name)
        assertEquals(BotAvatar.LEAF, state.fields.avatar)
        assertEquals("请用中文摘要", state.fields.instructions)
        assertFalse(state.canSave)
        state.save()
        assertTrue(created.isEmpty())

        state.editFields(state.fields.copy(modelId = ""))
        assertTrue(state.canSave)
        state.save()
        assertEquals(Bot("new-role", "读书助手", "请用中文摘要", BotAvatar.LEAF, 1), created.single())
        assertEquals(listOf(existing, created.single()), state.bots)
        assertFalse(state.importedDraft)
    }

    @Test
    fun staleModelRejectionAllowsCorrectionAndSwitchingClearsPreview() = runTest {
        val state = BotsState(
            load = { listOf(existing) },
            create = { _, _ -> throw BotsException("model_unavailable", 409) },
            update = { _, _ -> error("import cannot update an existing role") },
            loadModels = { listOf(RoleModel("vision", "读图", true)) },
            newId = { "new-role" },
        )
        state.setToken("first-account")
        state.refresh()
        state.startCreate()
        state.previewImport(decodeBotShare(text))
        assertTrue(state.canSave)
        state.save()
        assertContains(assertNotNull(state.error), "不可用")
        assertNull(state.pendingCreate)
        state.editFields(state.fields.copy(modelId = ""))
        assertTrue(state.canSave)
        state.resetSession("second-account")
        assertFalse(state.importedDraft)
        assertFalse(state.editing)
        assertEquals("", state.fields.instructions)
        assertEquals("", state.fields.modelId)
    }
}
