package wherevercode.agent.core.team

/**
 * Hides the transport-only app row from the channel member list.
 *
 * D02 defense in depth: the visible roster is also deduped by
 * stable seat id, so a mirror alias (`webseat-claude-web`) and the
 * platform id (`claude-web`) can never render as two member rows
 * even if an upstream list still carries both.
 */
fun visibleTeamChannelMembers(members: List<TeamChannelMember>): List<TeamChannelMember> =
    members
        .filterNot { it.agentId == "app" }
        .distinctBy { canonicalSeatId(it.stableSeatId) }
