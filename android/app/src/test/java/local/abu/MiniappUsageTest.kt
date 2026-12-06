package local.abu

import local.abu.ui.model.InMemoryMiniappUsageStorage
import local.abu.ui.model.MiniappUsage
import local.abu.ui.model.NO_MINIAPP_ID
import local.abu.ui.model.TODO_MINIAPP_ID
import kotlin.test.Test
import kotlin.test.assertEquals

class MiniappUsageTest {
    @Test
    fun lastToolIsAnInstalledIdPerMember() {
        val storage = InMemoryMiniappUsageStorage()
        val alice = MiniappUsage(storage, "https://home.example.com|account|alice")
        val bob = MiniappUsage(storage, "https://home.example.com|account|bob")

        assertEquals(NO_MINIAPP_ID, alice.lastToolId)
        alice.remember(TODO_MINIAPP_ID)
        assertEquals(TODO_MINIAPP_ID, alice.lastToolId)
        alice.remember("app-weather")
        assertEquals("app-weather", alice.lastToolId)
        // Another member on the same server keeps their own tool.
        assertEquals(NO_MINIAPP_ID, bob.lastToolId)

        val reopened = MiniappUsage(storage, "https://home.example.com|account|alice")
        assertEquals("app-weather", reopened.lastToolId)
    }

    @Test
    fun legacyCategoryIsNotTreatedAsInstalledTool() {
        val storage = InMemoryMiniappUsageStorage()
        storage.save("https://home.example.com|account|alice", "generated")
        val usage = MiniappUsage(storage, "https://home.example.com|account|alice")
        assertEquals(NO_MINIAPP_ID, usage.lastToolId)
    }
}
