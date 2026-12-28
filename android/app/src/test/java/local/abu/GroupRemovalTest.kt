package local.abu

import local.abu.ui.components.groupRemovalMessage
import org.junit.Assert.assertEquals
import org.junit.Test

class GroupRemovalTest {
    @Test fun onlyRemovingTheOwnerMembershipDissolvesTheRoom() {
        assertEquals("解散后所有成员将无法打开这个群聊。", groupRemovalMessage("members", "alice", "alice"))
        assertEquals("移除后，该 BOT 不再参与此群聊。", groupRemovalMessage("bots", "alice", "alice"))
        assertEquals("保存后立即生效。", groupRemovalMessage("members", "bob", "alice"))
        assertEquals("撤销后，对方无法使用这条邀请加入群聊。", groupRemovalMessage("invites", "alice", "alice"))
    }
}
