package local.abu.ui.model

import java.util.UUID

internal const val GROUP_DRAFTS = "group-composer"
internal const val GROUP_PENDING = "group-pending"

internal class GroupComposerStore(private val drafts: DraftStorage, private val pending: PendingSendStore?) {
    private val sessionPending = mutableMapOf<String, PendingSend>()

    fun draft(group: String) = drafts.load(GROUP_DRAFTS, group).text

    fun edit(group: String, text: String) =
        drafts.save(GROUP_DRAFTS, group, ChatDraft(text, UUID.randomUUID().toString()))

    fun ticket(group: String) = if (pending == null) sessionPending[group] else pending.read(GROUP_DRAFTS, group)

    fun prepare(group: String, quote: Long = 0, attachment: String = "", ask: String = "", target: String = ""): PendingSend {
        ticket(group)?.let { return it }
        val draft = drafts.load(GROUP_DRAFTS, group)
        val next = PendingSend(UUID.randomUUID().toString(), draft.text.trim(), draft.revision,
            quoteId = if (quote > 0) quote.toString() else "", attachment = attachment, askBot = ask, askTarget = target)
        check(next.text.isNotEmpty() || next.attachment.isNotEmpty())
        if (pending == null) sessionPending[group] = next
        else pending.replace(GROUP_DRAFTS, group, null, next)
        return next
    }

    fun finish(group: String, ticket: PendingSend, confirmed: Boolean) {
        if (ticket(group) != ticket) return
        if (confirmed) drafts.clearConfirmed(GROUP_DRAFTS, group, ticket.draftRevision)
        if (pending == null) sessionPending.remove(group)
        else pending.replace(GROUP_DRAFTS, group, ticket, null)
    }
}
