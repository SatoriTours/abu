package local.abu

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import local.abu.data.BrowserCredential
import local.abu.data.BrowserException
import local.abu.data.BrowserIdentity
import local.abu.data.BrowserInput
import local.abu.data.BrowserService
import local.abu.data.BrowserSession
import local.abu.data.BrowserStatus
import local.abu.data.BrowserTaskRecord
import local.abu.ui.model.BrowserState
import kotlin.test.*

class BrowserStateTest {
    private class FakeBrowserService : BrowserService {
        var statusResult = BrowserStatus(true, "", 6, listOf(BrowserIdentity("default", "默认", listOf("abu"), null)))
        var opened = BrowserSession("default", true, 2, "manual", "https://app.example.org/", "", 0, false, "tok")
        var claimed = opened.copy(generation = 5, token = "fresh")
        var released = opened.copy(generation = 3, holder = "none", token = "")
        var tasks = emptyList<BrowserTaskRecord>()
        var credentials = emptyList<BrowserCredential>()
        var inputFailure: BrowserException? = null
        var screenGate: CompletableDeferred<Unit>? = null
        var screenFailureForToken: String? = null
        var screenBytes = byteArrayOf(1, 2, 3)
        var shareFailure: BrowserException? = null
        var lastShareRevision: Long = -1
        val calls = mutableListOf<String>()
        var lastTaskBot = ""
        var lastTaskKind = ""
        var openedURL: String? = null

        override suspend fun status(token: String): BrowserStatus {
            calls += "status"
            return statusResult
        }
        override suspend fun createIdentity(token: String, id: String, name: String): BrowserIdentity {
            calls += "createIdentity"
            return BrowserIdentity(id, name, emptyList(), null)
        }
        override suspend fun ensureBotIdentity(token: String, botId: String): BrowserIdentity {
            calls += "ensureBotIdentity"
            return BrowserIdentity("bot-" + botId, botId + " 专属", listOf(botId), null, botId, 1)
        }

        override suspend fun setGrant(token: String, identityId: String, botId: String, granted: Boolean, confirmShare: Boolean, expectedRevision: Long): BrowserIdentity {
            calls += if (confirmShare) "shareGrant" else "setGrant"
            lastShareRevision = expectedRevision
            shareFailure?.let { throw it }
            return BrowserIdentity(identityId, "默认", if (granted) listOf(botId) else emptyList(), null, "", expectedRevision + 1)
        }
        override suspend fun openSession(token: String, identityId: String, url: String?): BrowserSession {
            calls += "open"
            openedURL = url
            return opened
        }
        override suspend fun claimSession(token: String, identityId: String, generation: Long, controlToken: String, force: Boolean): BrowserSession {
            calls += "claim"
            return claimed
        }
        override suspend fun releaseSession(token: String, identityId: String, generation: Long, controlToken: String): BrowserSession {
            calls += "release"
            return released
        }
        override suspend fun closeSession(token: String, identityId: String, generation: Long, controlToken: String) { calls += "close" }
        override suspend fun screen(token: String, identityId: String, generation: Long, controlToken: String): ByteArray {
            calls += "screen"
            screenGate?.await()
            if (screenFailureForToken == controlToken) throw BrowserException("stale_generation", 409)
            return screenBytes
        }
        override suspend fun input(token: String, identityId: String, generation: Long, controlToken: String, input: BrowserInput): BrowserSession {
            calls += "input"
            inputFailure?.let { throw it }
            return opened.copy(generation = generation, token = controlToken)
        }
        override suspend fun createTask(token: String, identityId: String, id: String, botId: String, content: String, sessionId: String, kind: String): BrowserTaskRecord {
            calls += "createTask"
            lastTaskBot = botId
            lastTaskKind = kind
            return BrowserTaskRecord(id, identityId, botId, content, "queued", "", "", 0, 1, "now", "now")
        }
        override suspend fun listTasks(token: String, identityId: String): List<BrowserTaskRecord> = tasks
        override suspend fun cancelTask(token: String, taskId: String): BrowserTaskRecord {
            calls += "cancelTask"
            return tasks.first { it.id == taskId }.copy(status = "cancelled")
        }
        override suspend fun resumeTask(token: String, taskId: String, generation: Long, controlToken: String): BrowserTaskRecord = tasks.first { it.id == taskId }
        override suspend fun listCredentials(token: String, identityId: String): List<BrowserCredential> = credentials
        override suspend fun saveCredential(token: String, identityId: String, name: String, url: String, username: String, password: String, bots: List<String>): BrowserCredential {
            calls += "saveCredential"
            return BrowserCredential(identityId, name, "https://app.example.org", url, username, bots)
        }
        override suspend fun deleteCredential(token: String, identityId: String, name: String) { calls += "deleteCredential" }
        override suspend fun submitCredentialLogin(token: String, identityId: String, name: String, generation: Long, controlToken: String, confirm: Boolean) {
            calls += if (confirm) "submit-login" else "login-without-confirm"
        }
        override suspend fun clearLogin(token: String, identityId: String, generation: Long, controlToken: String): BrowserSession {
            calls += "clearLogin"
            return opened.copy(generation = generation + 1, token = "after-clear")
        }
    }

    @Test fun chatHandoffChecksIdentityAndRevisionBeforeOpeningOriginalUrl() = runBlocking {
        val service = FakeBrowserService()
        service.statusResult = service.statusResult.copy(
            identities = listOf(BrowserIdentity("bot-abu", "专属", listOf("abu"), null, "abu", 2)),
        )
        service.opened = service.opened.copy(identityId = "bot-abu")
        val state = BrowserState(service)
        state.ensureBotIdentity("t", "abu")
        val ticket = local.abu.data.LookupHandoff("manual-1", "https://go.dev/blog/", 2, Long.MAX_VALUE, true)
        state.openLookup("t", "writer", ticket)
        state.openLookup("t", "abu", ticket.copy(revision = 1))
        state.openLookup("t", "abu", ticket.copy(expires = 1))
        assertNull(service.openedURL)
        state.openLookup("t", "abu", ticket)
        assertEquals(ticket.url, service.openedURL)
        assertEquals(1, service.calls.count { it == "open" })
        assertFalse(service.calls.any { it in listOf("claim", "submit-login", "createTask") })
    }

    @Test fun ensureBotIdentitySelectsDedicatedAndDoesNotInherit() = runBlocking {
        val service = FakeBrowserService()
        service.statusResult = service.statusResult.copy(
            identities = listOf(
                BrowserIdentity("bot-abu", "阿布 专属", listOf("abu"), null, "abu", 1),
                BrowserIdentity("bot-writer", "Writer 专属", listOf("writer"), null, "writer", 1),
            ),
        )
        val state = BrowserState(service)
        state.refresh("tok")
        state.ensureBotIdentity("tok", "abu")
        assertEquals("bot-abu", state.selectedIdentityId)
        assertEquals("abu", state.selectedBotId)
        state.ensureBotIdentity("tok", "writer")
        assertEquals("bot-writer", state.selectedIdentityId)
        assertEquals("writer", state.selectedBotId)
        assertTrue(service.calls.count { it == "ensureBotIdentity" } == 2)
    }

    @Test fun shareIdentityUsesExplicitZeroRevisionAndSurfacesConflict() = runBlocking {
        val service = FakeBrowserService()
        service.statusResult = service.statusResult.copy(
            identities = listOf(BrowserIdentity("shared", "共享身份", listOf("abu"), null, "", 0)),
        )
        val state = BrowserState(service)
        state.refresh("tok")
        val before = state.selectedIdentityId
        service.shareFailure = BrowserException("stale_identity", 409)
        state.shareIdentity("tok", "shared", "writer", 0)
        assertEquals(0, service.lastShareRevision)
        assertTrue(state.error?.contains("刷新") == true)
        assertEquals(before, state.selectedIdentityId)
        assertEquals(1, service.calls.count { it == "shareGrant" })
    }

    @Test fun shareIdentityCallsConfirmedGrant() = runBlocking {
        val service = FakeBrowserService()
        service.statusResult = service.statusResult.copy(
            identities = listOf(BrowserIdentity("shared", "共享身份", listOf("abu"), null, "", 3)),
        )
        val state = BrowserState(service)
        state.refresh("tok")
        state.shareIdentity("tok", "shared", "writer", 3)
        assertTrue(service.calls.contains("shareGrant"))
        assertTrue(state.notice?.contains("共享") == true)
    }

    @Test fun refreshKeepsControlTokenAcrossPolling() = runBlocking {
        val service = FakeBrowserService()
        val state = BrowserState(service)
        state.refresh("tok")
        state.open("tok")
        assertEquals("tok", state.session?.token)
        service.statusResult = service.statusResult.copy(
            identities = listOf(BrowserIdentity("default", "默认", listOf("abu"), BrowserSession("default", true, 2, "manual", "https://app.example.org/", "", 0, false, ""))),
        )
        state.refresh("tok")
        assertEquals("tok", state.session?.token)
        assertTrue(state.isHolder)
    }

    @Test fun lateFrameFromReleasedGenerationIsDropped() = runBlocking {
        val service = FakeBrowserService()
        val state = BrowserState(service)
        state.open("tok")
        val gate = CompletableDeferred<Unit>()
        service.screenGate = gate
        service.screenBytes = byteArrayOf(9, 9, 9)
        val late = async(start = CoroutineStart.UNDISPATCHED) { state.refreshFrame("tok") }
        state.release("tok")
        gate.complete(Unit)
        late.await()
        assertFalse(state.frame?.contentEquals(byteArrayOf(9, 9, 9)) == true)
    }

    @Test fun staleInputStopsAndDropsControlWithoutRetry() = runBlocking {
        val service = FakeBrowserService()
        val state = BrowserState(service)
        state.open("tok")
        service.inputFailure = BrowserException("stale_generation", 409)
        state.input("tok", BrowserInput("type", text = "hello"))
        assertEquals("", state.session?.token)
        assertFalse(state.isHolder)
        assertTrue(state.error?.contains("重新接管") == true)
        assertEquals(1, service.calls.count { it == "input" })
    }

    @Test fun queuedAndWaitingTasksAreVisible() = runBlocking {
        val service = FakeBrowserService()
        val state = BrowserState(service)
        state.open("tok")
        service.tasks = listOf(
            BrowserTaskRecord("t1", "default", "abu", "first", "running", "", "", 1, 0, "now", "now"),
            BrowserTaskRecord("t2", "default", "abu", "second", "queued", "", "", 0, 1, "now", "now"),
            BrowserTaskRecord("t3", "default", "abu", "third", "waiting_handover", "handover: Submit", "", 2, 0, "now", "now"),
        )
        state.refreshTasks("tok")
        assertEquals(3, state.queuedCount)
        assertEquals(listOf("running", "queued", "waiting_handover"), state.tasks.map { it.status })
        assertEquals(1, state.tasks[1].queuePosition)
    }

    @Test fun publicPageReadDoesNotRequireModelTaskPath() = runBlocking {
        val service = FakeBrowserService()
        val state = BrowserState(service)
        state.open("tok")
        state.submitPublicPageRead("tok", "https://app.example.org/public")
        assertEquals("public_page_read", service.lastTaskKind)
        assertTrue(service.calls.contains("createTask"))
    }

    @Test fun publicPageReadWorksWithoutOpeningManualPage() = runBlocking {
        val service = FakeBrowserService()
        service.statusResult = service.statusResult.copy(identities = listOf(BrowserIdentity("default", "默认", listOf("abu"), null)))
        val state = BrowserState(service)
        state.refresh("tok")
        assertNull(state.session)
        state.submitPublicPageRead("tok", "https://app.example.org/public")
        assertEquals("public_page_read", service.lastTaskKind)
        assertTrue(service.calls.contains("createTask"))
    }

    @Test fun forcedClaimRotatesGenerationAndToken() = runBlocking {
        val service = FakeBrowserService()
        val state = BrowserState(service)
        state.open("tok")
        state.claim("tok", force = true)
        assertEquals(5, state.session?.generation)
        assertEquals("fresh", state.session?.token)
        assertTrue(service.calls.contains("claim"))
    }

    @Test fun staleFrameFromOlderTokenCannotClearFreshClaim() = runBlocking {
        val service = FakeBrowserService()
        service.opened = BrowserSession("default", true, 2, "manual", "https://app.example.org/", "", 0, false, "old")
        service.claimed = service.opened.copy(generation = 2, token = "fresh")
        val state = BrowserState(service)
        state.open("tok")
        val gate = CompletableDeferred<Unit>()
        service.screenGate = gate
        service.screenFailureForToken = "old"
        val late = async(start = CoroutineStart.UNDISPATCHED) { state.refreshFrame("tok") }
        service.screenGate = null
        state.claim("tok", force = true)
        gate.complete(Unit)
        late.await()
        assertEquals(2, state.session?.generation)
        assertEquals("fresh", state.session?.token)
        assertTrue(state.isHolder)
    }

    @Test fun staleFrameForCurrentControlClearsControlAndStopsPolling() = runBlocking {
        val service = FakeBrowserService()
        service.opened = BrowserSession("default", true, 2, "manual", "https://app.example.org/", "", 0, false, "old")
        val state = BrowserState(service)
        state.open("tok")
        service.screenFailureForToken = "old"
        state.refreshFrame("tok")
        assertEquals("", state.session?.token)
        assertFalse(state.isHolder)
        assertTrue(state.error?.contains("重新接管") == true)
    }

    @Test fun releaseKeepsPageOpenButDropsControl() = runBlocking {
        val service = FakeBrowserService()
        val state = BrowserState(service)
        state.open("tok")
        state.release("tok")
        assertTrue(state.session?.open == true)
        assertEquals("none", state.session?.holder)
        assertFalse(state.isHolder)
    }

    @Test fun botTaskUsesSelectedBot() = runBlocking {
        val service = FakeBrowserService()
        val state = BrowserState(service)
        state.open("tok")
        state.selectBot("writer")
        state.submitBotTask("tok", "fill in the form")
        assertEquals("writer", service.lastTaskBot)
        assertTrue(state.notice?.contains("排队") == true)
    }

    @Test fun submitGoogleTaskUsesReadOnlyKind() = runBlocking {
        val service = FakeBrowserService()
        val state = BrowserState(service)
        state.open("tok")
        state.submitGoogleTask("tok", "site:iana.org/help/example-domains IANA Example Domains")
        assertEquals("google_first_result", service.lastTaskKind)
        assertTrue(state.notice?.contains("Google") == true)
    }

    @Test fun clearLoginKeepsSavedPasswordList() = runBlocking {
        val service = FakeBrowserService()
        service.credentials = listOf(BrowserCredential("default", "work", "https://app.example.org", "https://app.example.org/login", "me", listOf("abu")))
        val state = BrowserState(service)
        state.refresh("tok")
        state.open("tok")
        val before = state.credentials
        state.clearLogin("tok")
        assertEquals(before, state.credentials)
        assertEquals("after-clear", state.session?.token)
        assertTrue(state.notice?.contains("密码仍保留") == true)
    }
}
