package com.uibuilder.claudecodeui

import com.google.gson.JsonParser
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.uibuilder.claudecodeui.agent.Workspace
import com.uibuilder.claudecodeui.agent.tools.EditFileTool
import com.uibuilder.claudecodeui.agent.tools.GlobTool
import com.uibuilder.claudecodeui.agent.tools.GrepTool
import com.uibuilder.claudecodeui.agent.tools.ListDirectoryTool
import com.uibuilder.claudecodeui.agent.tools.ReadFileTool
import com.uibuilder.claudecodeui.agent.tools.RunCommandTool
import com.uibuilder.claudecodeui.agent.tools.ToolInputException
import com.uibuilder.claudecodeui.agent.tools.WorkspaceTool
import com.uibuilder.claudecodeui.agent.tools.WriteFileTool
import com.uibuilder.claudecodeui.model.PermissionCategory
import com.uibuilder.claudecodeui.model.ToolResult
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path

class WorkspaceToolsTest : BasePlatformTestCase() {
    private lateinit var root: Path
    private lateinit var workspace: Workspace

    // Tools hop to the EDT for writes, so the test body must not occupy it.
    override fun runInDispatchThread() = false

    override fun setUp() {
        super.setUp()
        root = Files.createTempDirectory("claude-code-ui-tools").toRealPath()
        VfsRootAccess.allowRootAccess(testRootDisposable, root.toString())
        workspace = Workspace(project, root)
    }

    override fun tearDown() {
        try {
            root.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun json(text: String) = JsonParser.parseString(text).asJsonObject

    private fun run(tool: WorkspaceTool, args: String, output: StringBuilder = StringBuilder()): ToolResult = runBlocking {
        tool.prepare(json(args), workspace).execute { output.append(it) }
    }

    fun testWriteEditReadThroughTheIde() {
        val created = run(WriteFileTool(), """{"path":"src/Hello.kt","content":"fun main() {\n    println(\"hi\")\n}\n"}""")
        assertFalse(created.content, created.isError)
        assertEquals("fun main() {\n    println(\"hi\")\n}\n", Files.readString(root.resolve("src/Hello.kt")))

        val prepared = runBlocking { EditFileTool().prepare(json("""{"path":"src/Hello.kt","old_string":"\"hi\"","new_string":"\"hello\""}"""), workspace) }
        assertEquals(PermissionCategory.EDIT, prepared.permission)
        assertEquals("Edit", prepared.label)
        assertEquals("src/Hello.kt", prepared.target)
        assertTrue(prepared.fileChange!!.after.contains("\"hello\""))
        assertFalse(prepared.fileChange.isNewFile)
        val edited = runBlocking { prepared.execute { } }
        assertFalse(edited.content, edited.isError)
        assertEquals("+1 −1", edited.summary)
        assertTrue(Files.readString(root.resolve("src/Hello.kt")).contains("println(\"hello\")"))

        // The open document reflects the edit, so editors and undo stay in sync.
        val vFile = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root.resolve("src/Hello.kt"))!!
        val docText = com.intellij.openapi.application.runReadAction { FileDocumentManager.getInstance().getDocument(vFile)!!.text }
        assertTrue(docText.contains("\"hello\""))

        val read = run(ReadFileTool(), """{"path":"src/Hello.kt","offset":2,"limit":1}""")
        assertEquals("     2\t    println(\"hello\")\n\n[Showing lines 2-2 of 4. Use offset=3 to continue.]", read.content)

        val missing = runCatching { runBlocking { EditFileTool().prepare(json("""{"path":"src/Hello.kt","old_string":"nope","new_string":"x"}"""), workspace) } }
        assertTrue(missing.exceptionOrNull() is ToolInputException)
    }

    fun testSearchAndListTools() {
        Files.createDirectories(root.resolve("src/main"))
        Files.writeString(root.resolve("src/main/App.kt"), "class App {\n  fun start() = TODO()\n}\n")
        Files.writeString(root.resolve("README.md"), "# Demo\nTODO: docs\n")
        Files.createDirectories(root.resolve("build"))
        Files.writeString(root.resolve("build/Generated.kt"), "// TODO generated\n")

        val grep = run(GrepTool(), """{"pattern":"TODO","include":"*.kt"}""")
        assertEquals("src/main/App.kt:2:   fun start() = TODO()\n", grep.content)
        assertEquals("1 match in 1 file", grep.summary)

        val files = run(GrepTool(), """{"pattern":"todo","case_insensitive":true,"output_mode":"files_with_matches"}""")
        assertEquals(setOf("src/main/App.kt", "README.md"), files.content.trim().lines().toSet())

        val glob = run(GlobTool(), """{"pattern":"**/*.kt"}""")
        assertEquals("src/main/App.kt", glob.content.trim())

        val list = run(ListDirectoryTool(), "{}")
        assertTrue(list.content, list.content.startsWith("build/  (ignored by search)\nsrc/\nREADME.md"))

        // A source package named "build" is not build output, so it stays searchable.
        Files.createDirectories(root.resolve("src/main/build"))
        Files.writeString(root.resolve("src/main/build/Builder.kt"), "// TODO builder\n")
        val nested = run(GrepTool(), """{"pattern":"TODO builder"}""")
        assertEquals("src/main/build/Builder.kt:1: // TODO builder\n", nested.content)

        val badGlob = runCatching { runBlocking { GrepTool().prepare(json("""{"pattern":"x","include":"*.{ts,tsx"}"""), workspace) } }
        assertTrue(badGlob.exceptionOrNull() is ToolInputException)
    }

    fun testRunCommandCapturesOutputExitCodeAndTimeout() {
        val live = StringBuilder()
        val prepared = runBlocking { RunCommandTool().prepare(json("""{"command":"echo out && echo err 1>&2 && pwd && exit 3"}"""), workspace) }
        assertEquals(PermissionCategory.EXECUTE, prepared.permission)
        val result = runBlocking { prepared.execute { live.append(it) } }
        assertTrue(result.isError)
        assertEquals("exit 3", result.summary)
        assertTrue(result.content, result.content.startsWith("Exit code: 3\n"))
        assertTrue(result.content.contains("out") && result.content.contains("err"))
        assertTrue(result.content.contains(root.toString()))
        assertTrue(live.contains("out"))

        val timedOut = run(RunCommandTool(), """{"command":"sleep 10","timeout_seconds":1}""")
        assertTrue(timedOut.isError)
        assertEquals("timed out after 1s", timedOut.summary)
    }

    fun testPathsOutsideTheProjectAreRejected() {
        val error = runCatching { runBlocking { ReadFileTool().prepare(json("""{"path":"../outside.txt"}"""), workspace) } }.exceptionOrNull()
        assertTrue(error is ToolInputException)
        assertTrue(error!!.message!!.contains("outside the project"))
        val absolute = runCatching { runBlocking { WriteFileTool().prepare(json("""{"path":"/etc/hosts","content":"x"}"""), workspace) } }.exceptionOrNull()
        assertTrue(absolute is ToolInputException)
    }

    fun testSymlinksPointingOutsideTheProjectAreRejected() {
        val outside = Files.createTempDirectory("claude-code-ui-outside").toRealPath()
        try {
            Files.writeString(outside.resolve("secret.json"), "{\"oauth_token\":\"not-a-real-token\"}")
            Files.createSymbolicLink(root.resolve("linked"), outside)
            Files.createDirectories(root.resolve("inner"))
            Files.createSymbolicLink(root.resolve("inner-link"), root.resolve("inner"))

            for (args in listOf("""{"path":"linked/secret.json"}""", """{"path":"linked/new.txt"}""")) {
                val error = runCatching { runBlocking { ReadFileTool().prepare(json(args), workspace) } }.exceptionOrNull()
                assertTrue(args, error is ToolInputException && error.message!!.contains("symbolic link"))
            }
            val write = runCatching { runBlocking { WriteFileTool().prepare(json("""{"path":"linked/new.txt","content":"x"}"""), workspace) } }
            assertTrue(write.exceptionOrNull() is ToolInputException)
            assertEquals(root.resolve("inner-link/a.txt"), workspace.resolve("inner-link/a.txt"))
        } finally {
            outside.toFile().deleteRecursively()
        }
    }
}
