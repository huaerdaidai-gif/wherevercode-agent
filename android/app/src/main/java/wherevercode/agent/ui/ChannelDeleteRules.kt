package wherevercode.agent.ui

/**
 * 频道删除规则（安卓与 iOS 同口径）：机主就是 owner。
 * App 本机机主身份删频道放行 owner 门——本地频道删本地记录，
 * 云端频道也不被角色查不到挡住；非机主身份仍仅频道 owner 可删。
 * 纯 JVM，可直接单测。
 */
object ChannelDeleteRules {

    fun canDelete(isMachineOwner: Boolean, role: String?, isLocal: Boolean): Boolean =
        isMachineOwner || isLocal || role == "owner"

    fun confirmationMessage(isLocal: Boolean): String =
        if (isLocal) "删除只清本机记录，无法撤销。"
        else "机主可删除云端频道，删除无法撤销，连同消息与成员记录一起删除。"

    /** 二次确认（安全升级）：删除一律二次确认，确认串须与频道 id 一致。 */
    fun requiresConfirmation(): Boolean = true

    fun confirmMatches(channelId: String, confirmChannelId: String?): Boolean =
        channelId.isNotBlank() && confirmChannelId == channelId

    fun infoLine(isLocal: Boolean): String =
        if (isLocal) "本地频道删除只清本机记录。"
        else "机主可删除云端频道。"
}
