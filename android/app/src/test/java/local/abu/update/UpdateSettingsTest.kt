package local.abu.update

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InMemoryPreferenceStore : UpdatePreferenceStore {
    private val values = mutableMapOf<String, String>()
    override fun getString(key: String): String? = values[key]
    override fun putString(key: String, value: String?) {
        if (value == null) values.remove(key) else values[key] = value
    }
}

class UpdateSettingsTest {
    @Test
    fun defaultsAreStableChannelWithAutoCheckOn() {
        val preferences = UpdateSettings(InMemoryPreferenceStore()).load()
        assertEquals(UpdateChannel.STABLE, preferences.channel)
        assertTrue(preferences.autoCheck)
        assertNull(preferences.lastCheckAtMillis)
        assertEquals(0, preferences.consecutiveFailures)
    }

    @Test
    fun channelAndAutoCheckSurviveReload() {
        val store = InMemoryPreferenceStore()
        val settings = UpdateSettings(store)
        settings.saveChannel(UpdateChannel.COMMIT)
        settings.saveAutoCheck(false)
        val reloaded = UpdateSettings(store).load()
        assertEquals(UpdateChannel.COMMIT, reloaded.channel)
        assertFalse(reloaded.autoCheck)
    }

    @Test
    fun failuresCountAndReset() {
        val settings = UpdateSettings(InMemoryPreferenceStore())
        settings.recordCheck(1_000L, false)
        settings.recordCheck(2_000L, false)
        assertEquals(2, settings.load().consecutiveFailures)
        assertEquals(2_000L, settings.load().lastCheckAtMillis)
        settings.recordCheck(3_000L, true)
        assertEquals(0, settings.load().consecutiveFailures)
        assertEquals(true, settings.load().lastCheckSucceeded)
    }

    @Test
    fun successThrottleIsSixHours() {
        val store = InMemoryPreferenceStore()
        val settings = UpdateSettings(store)
        settings.recordCheck(0L, true)
        val preferences = settings.load()
        assertFalse(AutoCheckGate.due(AutoCheckGate.SUCCESS_INTERVAL_MILLIS - 1, preferences))
        assertTrue(AutoCheckGate.due(AutoCheckGate.SUCCESS_INTERVAL_MILLIS, preferences))
    }

    @Test
    fun failureBackoffGrowsAndIsCapped() {
        val store = InMemoryPreferenceStore()
        val settings = UpdateSettings(store)
        val intervals = mutableListOf<Long>()
        repeat(6) {
            settings.recordCheck(0L, false)
            intervals += AutoCheckGate.intervalMillis(settings.load())
        }
        assertEquals(
            listOf(
                AutoCheckGate.FAILURE_BASE_MILLIS,
                2 * AutoCheckGate.FAILURE_BASE_MILLIS,
                4 * AutoCheckGate.FAILURE_BASE_MILLIS,
                8 * AutoCheckGate.FAILURE_BASE_MILLIS,
                AutoCheckGate.FAILURE_MAX_MILLIS,
                AutoCheckGate.FAILURE_MAX_MILLIS,
            ),
            intervals,
        )
    }

    @Test
    fun firstCheckAndBackwardsClockAreDue() {
        assertEquals(true, AutoCheckGate.due(0L, UpdateSettings(InMemoryPreferenceStore()).load()))
        val settings = UpdateSettings(InMemoryPreferenceStore())
        settings.recordCheck(10_000L, true)
        assertTrue(AutoCheckGate.due(1_000L, settings.load()))
    }
}
