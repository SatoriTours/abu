package local.abu

import local.abu.ui.components.ChatVoicePermission
import local.abu.ui.components.ChatVoicePermission.Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatVoicePermissionTest {
    @Test
    fun denialDeliveredOnceAfterResume() {
        val permission = ChatVoicePermission()
        val owner = Any()
        assertTrue(permission.request(owner))
        permission.complete(false)
        permission.complete(true)
        assertNull(permission.take(owner, resumed = false))
        assertEquals(Result.Denied, permission.take(owner, resumed = true))
        assertNull(permission.take(owner, resumed = true))
    }

    @Test
    fun aLateResultCannotStartCaptureOrNotifyAnotherAccount() {
        val permission = ChatVoicePermission()
        val former = Any()
        val current = Any()
        assertTrue(permission.request(former))
        permission.invalidate(former)
        assertFalse(permission.request(current))
        permission.complete(true)
        assertNull(permission.take(former, resumed = true))
        assertNull(permission.take(current, resumed = true))
        assertTrue(permission.request(current))
        permission.complete(false)
        assertEquals(Result.Denied, permission.take(current, resumed = true))
    }

    @Test
    fun stoppingBeforeOrAfterGrantPreservesTheDecisionWithoutStartingCapture() {
        val owner = Any()
        for (beforeResult in listOf(true, false)) {
            val permission = ChatVoicePermission()
            assertTrue(permission.request(owner))
            if (beforeResult) permission.stopCapture(owner)
            permission.complete(true)
            if (!beforeResult) permission.stopCapture(owner)
            assertNull(permission.take(owner, resumed = false))
            assertEquals(Result.Stopped, permission.take(owner, resumed = true))
        }
        val permission = ChatVoicePermission()
        assertTrue(permission.request(owner))
        permission.stopCapture(owner)
        permission.complete(false)
        assertEquals(Result.Denied, permission.take(owner, resumed = true))
    }
}
