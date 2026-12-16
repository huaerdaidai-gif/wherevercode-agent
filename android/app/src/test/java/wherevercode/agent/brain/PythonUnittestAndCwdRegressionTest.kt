package wherevercode.agent.brain

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import wherevercode.agent.core.device.JvmDeviceAdapter
import wherevercode.agent.core.python.PythonProbe
import wherevercode.agent.core.python.PythonRunRequest
import wherevercode.agent.core.python.PythonRunResult
import wherevercode.agent.core.python.PythonRuntime
import wherevercode.agent.core.security.CommandLimits
import wherevercode.agent.core.security.InMemoryAuditLog
import wherevercode.agent.core.workspace.FileWorkspaceAdapter

/**
 * 回归：Python 脚本的 cwd 相对路径（内嵌 Python 已移除，helper 用例随之删除）。
 * - ToolRegistry 必须以 cwd 为相对脚本路径的基准，同时保留原有
 *   工作区根目录相对路径，并且不能越界。
 */
class PythonUnittestAndCwdRegressionTest {

    private lateinit var tmpDir: File
    private lateinit var workspaceRoot: File
    private lateinit var taskRoot: File
    private lateinit var workspaceAdapter: FileWorkspaceAdapter
    private lateinit var recordingRuntime: RecordingPythonRuntime
    private lateinit var tools: ToolRegistry

    private class AllowGate : ApprovalGate {
        override suspend fun requestApproval(action: Action): Boolean = true
    }

    private class RecordingPythonRuntime : PythonRuntime {
        var lastRequest: PythonRunRequest? = null

        override fun probe(): PythonProbe = PythonProbe(
            available = true,
            label = "test-runtime",
            version = "3.11.6",
        )

        override fun run(request: PythonRunRequest): PythonRunResult {
            lastRequest = request
            return PythonRunResult(
                available = true,
                runtimeLabel = "test-runtime",
                exitCode = 0,
            )
        }
    }

    @Before
    fun setUp() {
        tmpDir = Files.createTempDirectory("python-unittest-cwd").toFile()
        workspaceRoot = File(tmpDir, "workspace").apply { mkdirs() }
        taskRoot = File(tmpDir, "tasks").apply { mkdirs() }
        workspaceAdapter = FileWorkspaceAdapter(workspaceRoot, taskRoot)
        recordingRuntime = RecordingPythonRuntime()
        tools = ToolRegistry(
            deviceAdapter = JvmDeviceAdapter(listOf(workspaceRoot), workspaceAdapter),
            workspaceAdapter = workspaceAdapter,
            limits = CommandLimits(),
            taskStore = FakeTaskStore(),
            auditLog = InMemoryAuditLog(),
            pythonRuntime = recordingRuntime,
        )
    }

    @After
    fun tearDown() {
        tmpDir.deleteRecursively()
    }

    private fun runCommand(
        argv: List<String>,
        cwd: String = "",
        id: String = "run-1",
    ): ToolOutcome {
        val args = mutableMapOf<String, Any?>(
            "argv" to argv,
            "timeout" to 30,
        )
        if (cwd.isNotEmpty()) args["cwd"] = cwd
        return runBlocking {
            tools.execute(
                Action(
                    actionId = id,
                    tool = "run_command",
                    args = args,
                    idempotencyKey = "idem-$id",
                ),
                ToolContext(
                    taskId = "task-1",
                    agentId = "brain",
                    approvalGate = AllowGate(),
                    workspaceRoot = workspaceRoot,
                    deviceId = "local",
                    folder = workspaceRoot.path,
                ),
            )
        }
    }

    @Test
    fun `cwd relative script is found and root relative path stays compatible`() {
        val script = File(workspaceRoot, "agent-test/calculator/test_calculator.py").apply {
            parentFile?.mkdirs()
            writeText("print('calculator tests')\n", Charsets.UTF_8)
        }

        val fromCwd = runCommand(
            argv = listOf("python3", "test_calculator.py"),
            cwd = "agent-test/calculator",
            id = "cwd-relative",
        )
        assertTrue("cwd 相对路径应找到脚本：${fromCwd.summary}", fromCwd.ok)
        assertEquals(script.canonicalFile, recordingRuntime.lastRequest?.script)
        assertEquals(
            File(workspaceRoot, "agent-test/calculator").canonicalFile,
            recordingRuntime.lastRequest?.cwd,
        )

        // cwd 非根时，原有“工作区根目录相对路径”调用仍必须可用。
        val fromRoot = runCommand(
            argv = listOf("python3", "agent-test/calculator/test_calculator.py"),
            cwd = "agent-test/calculator",
            id = "root-relative",
        )
        assertTrue("原根目录相对路径应保持兼容：${fromRoot.summary}", fromRoot.ok)
        assertEquals(script.canonicalFile, recordingRuntime.lastRequest?.script)
    }

    @Test
    fun `cwd relative script cannot escape the workspace`() {
        File(workspaceRoot, "agent-test/calculator").mkdirs()
        File(tmpDir, "outside.py").writeText("print('outside')\n", Charsets.UTF_8)

        val outcome = runCommand(
            argv = listOf("python3", "../../../outside.py"),
            cwd = "agent-test/calculator",
            id = "escape",
        )
        assertFalse("越界路径必须被拒绝：${outcome.summary}", outcome.ok)
        assertEquals("path_not_allowed", outcome.errorCode)
        assertNull("越界路径不得进入 Python 运行时", recordingRuntime.lastRequest)
    }
}
