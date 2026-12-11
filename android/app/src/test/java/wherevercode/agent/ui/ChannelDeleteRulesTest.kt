package wherevercode.agent.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 机主就是 owner：云端频道删除放行规则（与 iOS 同口径）。 */
class ChannelDeleteRulesTest {

    @Test
    fun `machine owner deletes cloud channel without owner role`() {
        assertTrue(ChannelDeleteRules.canDelete(isMachineOwner = true, role = null, isLocal = false))
        assertTrue(ChannelDeleteRules.canDelete(isMachineOwner = true, role = "member", isLocal = false))
        assertTrue(ChannelDeleteRules.confirmationMessage(isLocal = false).contains("机主可删除云端频道"))
    }

    @Test
    fun `non machine owner still needs owner role for cloud channel`() {
        assertFalse(ChannelDeleteRules.canDelete(isMachineOwner = false, role = null, isLocal = false))
        assertFalse(ChannelDeleteRules.canDelete(isMachineOwner = false, role = "member", isLocal = false))
        assertTrue(ChannelDeleteRules.canDelete(isMachineOwner = false, role = "owner", isLocal = false))
        assertTrue(ChannelDeleteRules.canDelete(isMachineOwner = false, role = null, isLocal = true))
    }

    @Test
    fun `delete requires second confirmation matching channel id`() {
        assertTrue(ChannelDeleteRules.requiresConfirmation())
        assertTrue(ChannelDeleteRules.confirmMatches("chan-1", "chan-1"))
        assertFalse(ChannelDeleteRules.confirmMatches("chan-1", "chan-2"))
        assertFalse(ChannelDeleteRules.confirmMatches("chan-1", null))
        assertFalse(ChannelDeleteRules.confirmMatches("", ""))
    }
}
