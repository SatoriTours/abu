package local.abu

import local.abu.ui.model.AccountScopedDraftStorage
import local.abu.ui.model.GroupComposerStore
import local.abu.ui.model.InMemoryDraftStorage
import local.abu.ui.model.PendingSendStore
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GroupComposerStoreTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun restartSwitchAndLateConfirmationUseTheOriginalSlot() {
        val disk = folder.newFolder()
        val drafts = InMemoryDraftStorage()
        fun composer(server: String, user: String, token: String) =
            GroupComposerStore(AccountScopedDraftStorage(drafts, "$server/$user"),
                PendingSendStore(disk, server, user, token))

        val first = composer("https://one.test", "alice", "old-token")
        first.edit("red", "  exact text  ")
        first.edit("blue", "other draft")
        val sent = first.prepare("red")
        assertEquals("exact text", sent.text)

        val restarted = composer("https://one.test", "alice", "refreshed-token")
        assertEquals(sent, restarted.prepare("red"))
        assertEquals("other draft", restarted.draft("blue"))
        assertNull(restarted.ticket("blue"))
        for (other in listOf(composer("https://two.test", "alice", "new"), composer("https://one.test", "bob", "new"))) {
            assertEquals("", other.draft("red"))
            assertNull(other.ticket("red"))
        }
        restarted.finish("red", sent, confirmed = false)
        assertEquals("  exact text  ", restarted.draft("red"))
        restarted.edit("red", "replacement")
        val next = restarted.prepare("red")
        first.finish("red", sent, confirmed = true)
        assertEquals(next, restarted.ticket("red"))
        assertEquals("replacement", restarted.draft("red"))
        restarted.finish("red", next, confirmed = true)
        assertNull(restarted.ticket("red"))
        assertEquals("", restarted.draft("red"))
        assertEquals("other draft", restarted.draft("blue"))
    }

    @Test fun questionTargetSurvivesProcessRestartAndExplicitAbandonKeepsDraft() {
        val root = folder.newFolder()
        val drafts = InMemoryDraftStorage()
        fun composer() = GroupComposerStore(drafts, PendingSendStore(root, "https://fixture.test", "alice", "token"))
        val first = composer()
        first.edit("red", "search the shared notes")
        val pending = first.prepare("red", 42, "file", "abu", "target-before")
        val reopened = composer()
        assertEquals(pending, reopened.prepare("red", 99, "other", "abu", "target-after"))
        assertEquals("target-before", reopened.ticket("red")?.askTarget)
        reopened.finish("red", pending, confirmed = false)
        assertEquals("search the shared notes", reopened.draft("red"))
        assertNull(reopened.ticket("red"))
    }

    @Test fun ephemeralLoginKeepsDraftAndTicketOnlyInItsSession() {
        val composer = GroupComposerStore(InMemoryDraftStorage(), null)
        composer.edit("red", "private")
        assertEquals(composer.prepare("red"), composer.ticket("red"))
        val nextLogin = GroupComposerStore(InMemoryDraftStorage(), null)
        assertNull(nextLogin.ticket("red"))
        assertEquals("", nextLogin.draft("red"))
    }
}
