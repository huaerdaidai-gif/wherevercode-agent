package wherevercode.agent.ui

import wherevercode.agent.core.project.isValidGitBranch
import wherevercode.agent.core.project.isValidLocalWorkspacePath

/**
 * 新建项目统一表单（A10）：与 iOS 新建项目表单同字段、同顺序、
 * 同提示文案——项目名称、Git 仓库地址（可选）、默认分支、
 * 工作区路径。首页（聊天选项目）与项目页双入口、以及本机 /
 * 远程 / git 三种来源共用同一形态，不再各弹各的字段数。
 */
object NewProjectForm {

    /** 四个字段的提示文案（顺序即表单顺序，与 iOS 一字一致）。 */
    val fieldHints: List<String> = listOf(
        "项目名称（如 wherevercode-agent）",
        "Git 仓库地址（可选）",
        "默认分支",
        "工作区路径（如 Documents/workspace）",
    )

    const val DEFAULT_BRANCH: String = "main"

    /** 表单原始输入（未规整）。 */
    data class Input(
        val name: String,
        val repoUrl: String,
        val branch: String,
        val workspacePath: String,
    )

    /** 规整后的可存值；[error] 非空时不可提交，文案直接给用户看。 */
    data class Normalized(
        val name: String,
        val repoUrl: String?,
        val branch: String,
        val workspacePath: String,
        val error: String? = null,
    )

    /**
     * 本机 / 远程来源规整：名称必填，分支空取 main，工作区路径
     * 必填（本机须是工作区内相对路径，远程是设备上文件夹路径）。
     * Git 地址可选，填了原样保留（合法性由各来源既有校验把关）。
     */
    fun normalizeFolderProject(input: Input, local: Boolean): Normalized {
        val name = input.name.trim()
        val branch = input.branch.trim().ifEmpty { DEFAULT_BRANCH }
        val path = input.workspacePath.trim()
        val error = when {
            name.isEmpty() -> "请填写项目名称。"
            !isValidGitBranch(branch) -> "默认分支不合法：请填一个 git 分支名，如 main。"
            path.isEmpty() -> "请填写工作区路径。"
            local && !isValidLocalWorkspacePath(path) ->
                "工作区路径不合法：填本机工作区内的相对路径，不要含 .. 或以 / 开头。"
            else -> null
        }
        return Normalized(
            name = name,
            repoUrl = input.repoUrl.trim().ifEmpty { null },
            branch = branch,
            workspacePath = path,
            error = error,
        )
    }

    /**
     * git 来源规整：Git 地址必填且须是可登记的托管仓库（由调用方
     * 用既有解析判定后传入 [repoValid]）；名称空时取仓库名
     * （[fallbackName]，与旧流程一致）；工作区路径可选，填了须是
     * 本机工作区内相对路径（登记为本机工作区位置），空则只登记
     * git 家、不另建本机位置。
     */
    fun normalizeGitProject(input: Input, fallbackName: String, repoValid: Boolean): Normalized {
        val name = input.name.trim().ifEmpty { fallbackName.trim() }
        val branch = input.branch.trim().ifEmpty { DEFAULT_BRANCH }
        val path = input.workspacePath.trim()
        val error = when {
            !repoValid -> "Git 仓库地址必填，且须是有效的 GitHub / GitLab / Gitee 链接。"
            name.isEmpty() -> "请填写项目名称。"
            !isValidGitBranch(branch) -> "默认分支不合法：请填一个 git 分支名，如 main。"
            path.isNotEmpty() && !isValidLocalWorkspacePath(path) ->
                "工作区路径不合法：填本机工作区内的相对路径，不要含 .. 或以 / 开头；留空则只登记 git 仓库。"
            else -> null
        }
        return Normalized(
            name = name,
            repoUrl = input.repoUrl.trim().ifEmpty { null },
            branch = branch,
            workspacePath = path,
            error = error,
        )
    }
}
