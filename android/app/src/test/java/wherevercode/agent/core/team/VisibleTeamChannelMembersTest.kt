package wherevercode.agent.core.team

import org.junit.Assert.assertEquals
import org.junit.Test

class VisibleTeamChannelMembersTest {
    @Test
    fun hidesOnlyTheLocalAppTransportIdentity() {
        val members = listOf(
            TeamChannelMember(agentId = "app", displayName = "WhereverCode App", isLocalApp = true),
            TeamChannelMember(agentId = "chatgpt", displayName = "ChatGPT", isPlatformAgent = true),
            TeamChannelMember(agentId = "muse", displayName = "Muse"),
        )

        assertEquals(
            listOf("chatgpt", "muse"),
            visibleTeamChannelMembers(members).map { it.agentId },
        )
    }

    @Test
    fun dedupesWebSeatMirrorAliasByStableSeatId() {
        val members = listOf(
            TeamChannelMember(
                agentId = "webseat-claude-web",
                displayName = "Claude（网页版）",
                isPlatformAgent = true,
                stableSeatId = "claude-web",
            ),
            TeamChannelMember(
                agentId = "claude-web",
                displayName = "Claude（网页版）",
                isPlatformAgent = true,
            ),
            TeamChannelMember(agentId = "codex", displayName = "Codex", isPlatformAgent = true),
        )

        assertEquals(
            listOf("webseat-claude-web", "codex"),
            visibleTeamChannelMembers(members).map { it.agentId },
        )
    }
}
