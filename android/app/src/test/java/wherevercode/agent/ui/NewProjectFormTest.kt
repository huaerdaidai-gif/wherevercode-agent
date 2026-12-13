package wherevercode.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** A10：新建项目统一四字段表单（与 iOS 同字段同序），双入口共用。 */
class NewProjectFormTest {

    @Test
    fun `field hints match iOS four fields in order`() {
        assertEquals(
            listOf(
                "项目名称（如 wherevercode-agent）",
                "Git 仓库地址（可选）",
                "默认分支",
                "工作区路径（如 Documents/workspace）",
            ),
            NewProjectForm.fieldHints,
        )
    }

    @Test
    fun `folder project defaults branch and keeps optional git empty as null`() {
        val n = NewProjectForm.normalizeFolderProject(
            NewProjectForm.Input(" demo ", " ", " ", " demo "),
            local = true,
        )
        assertNull(n.error)
        assertEquals("demo", n.name)
        assertNull(n.repoUrl)
        assertEquals("main", n.branch)
        assertEquals("demo", n.workspacePath)
    }

    @Test
    fun `folder project rejects blank name bad branch and escaping local path`() {
        assertNotNull(
            NewProjectForm.normalizeFolderProject(
                NewProjectForm.Input("", "", "main", "demo"), local = true,
            ).error,
        )
        assertNotNull(
            NewProjectForm.normalizeFolderProject(
                NewProjectForm.Input("demo", "", "bad branch", "demo"), local = true,
            ).error,
        )
        assertNotNull(
            NewProjectForm.normalizeFolderProject(
                NewProjectForm.Input("demo", "", "main", "../escape"), local = true,
            ).error,
        )
        // 远程设备路径是设备上的绝对路径，不按本机相对规则误杀。
        assertNull(
            NewProjectForm.normalizeFolderProject(
                NewProjectForm.Input("demo", "", "dev", "/Users/x/demo"), local = false,
            ).error,
        )
    }

    @Test
    fun `git project requires valid repo, falls back to repo name, path optional`() {
        val ok = NewProjectForm.normalizeGitProject(
            NewProjectForm.Input("", "https://github.com/owner/repo", "", ""),
            fallbackName = "repo",
            repoValid = true,
        )
        assertNull(ok.error)
        assertEquals("repo", ok.name)
        assertEquals("main", ok.branch)
        assertEquals("", ok.workspacePath)

        assertNotNull(
            NewProjectForm.normalizeGitProject(
                NewProjectForm.Input("demo", "", "main", ""),
                fallbackName = "repo",
                repoValid = false,
            ).error,
        )
        assertNotNull(
            NewProjectForm.normalizeGitProject(
                NewProjectForm.Input("demo", "https://github.com/owner/repo", "main", "/abs"),
                fallbackName = "repo",
                repoValid = true,
            ).error,
        )
    }
}
