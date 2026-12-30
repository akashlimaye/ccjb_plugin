package com.uibuilder.claudecodeui.agent.tools

import com.google.gson.JsonObject
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.KillableProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.SystemInfo
import com.uibuilder.claudecodeui.agent.Workspace
import com.uibuilder.claudecodeui.api.ToolDefinition
import com.uibuilder.claudecodeui.model.PermissionCategory
import com.uibuilder.claudecodeui.model.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.charset.StandardCharsets

class RunCommandTool : WorkspaceTool {
    override val definition = ToolDefinition(
        name = "run_command",
        description = "Run a shell command in the project root (via ${shellDescription()}) and return its exit code and " +
            "combined stdout/stderr. Use for builds, tests, linters, git and similar. Do not start interactive programs or " +
            "long-running servers. Prefer read_file/grep/glob over cat/grep/find. Requires user approval.",
        parameters = Schema.obj(
            listOf("command"),
            "command" to Schema.string("The command line to execute."),
            "description" to Schema.string("A short (5-10 word) description of what the command does."),
            "timeout_seconds" to Schema.integer("Timeout in seconds (default $DEFAULT_TIMEOUT, max $MAX_TIMEOUT)."),
        ),
    )

    override suspend fun prepare(args: JsonObject, workspace: Workspace): PreparedCall {
        val command = args.requireString("command").trim()
        if (command.isEmpty()) throw ToolInputException("command must not be empty")
        val timeout = (args.optInt("timeout_seconds") ?: DEFAULT_TIMEOUT).coerceIn(1, MAX_TIMEOUT)
        return PreparedCall("Run", command, PermissionCategory.EXECUTE) { sink -> run(command, timeout, workspace, sink) }
    }

    private suspend fun run(command: String, timeoutSeconds: Int, workspace: Workspace, sink: ToolOutputSink): ToolResult {
        val commandLine = shellCommandLine(command)
            .withWorkingDirectory(workspace.root)
            .withCharset(StandardCharsets.UTF_8)
            .withEnvironment(
                mapOf(
                    "PAGER" to "cat", "GIT_PAGER" to "cat", "GIT_TERMINAL_PROMPT" to "0", "GIT_EDITOR" to "true",
                    "TERM" to "dumb", "NO_COLOR" to "1", "CLICOLOR" to "0",
                )
            )
        val handler = KillableProcessHandler(commandLine)
        val output = HeadTailBuffer(HEAD_CAPTURE, TAIL_CAPTURE)
        val exit = CompletableDeferred<Int>()
        handler.addProcessListener(object : ProcessListener {
            override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                if (outputType == ProcessOutputTypes.SYSTEM) return
                val text = stripAnsi(event.text)
                output.append(text)
                sink.append(text)
            }

            override fun processTerminated(event: ProcessEvent) {
                exit.complete(event.exitCode)
            }
        })
        handler.startNotify()
        runCatching { handler.processInput?.close() }

        val exitCode = try {
            withTimeoutOrNull(timeoutSeconds * 1000L) { exit.await() }
        } finally {
            if (!handler.isProcessTerminated) {
                // destroyProcess() only sends SIGINT on Unix; escalate for processes that ignore it.
                handler.destroyProcess()
                withContext(NonCancellable + Dispatchers.IO) {
                    if (!handler.waitFor(KILL_GRACE_MS)) handler.killProcess()
                }
            }
        }
        val captured = output.toString().trimEnd()
        val body = truncateMiddle(captured, MAX_RESULT_CHARS)
        return if (exitCode == null) {
            ToolResult(
                content = "Command timed out after ${timeoutSeconds}s and was terminated.\n$body",
                isError = true,
                summary = "timed out after ${timeoutSeconds}s",
                displayOutput = captured,
            )
        } else {
            ToolResult(
                content = "Exit code: $exitCode\n" + body.ifEmpty { "(no output)" },
                isError = exitCode != 0,
                summary = "exit $exitCode",
                displayOutput = captured,
            )
        }
    }

    companion object {
        private const val DEFAULT_TIMEOUT = 120
        private const val MAX_TIMEOUT = 600
        private const val MAX_RESULT_CHARS = 30_000
        private const val HEAD_CAPTURE = 200_000
        private const val TAIL_CAPTURE = 800_000
        private const val KILL_GRACE_MS = 3_000L
        private val ANSI = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]|\u001B\\][^\u0007]*\u0007")

        fun stripAnsi(text: String): String = ANSI.replace(text, "")

        private fun unixShell(): String = listOf("/bin/bash", "/usr/bin/bash", "/bin/zsh").firstOrNull { File(it).canExecute() } ?: "/bin/sh"

        fun shellDescription(): String = if (SystemInfo.isWindows) "cmd.exe" else unixShell()

        fun shellCommandLine(command: String): GeneralCommandLine =
            if (SystemInfo.isWindows) GeneralCommandLine("cmd.exe", "/d", "/s", "/c", command)
            else GeneralCommandLine(unixShell(), "-c", command)
    }
}

/**
 * Bounded capture that keeps the beginning and the most recent output of a long-running command,
 * since build and test failures are usually summarised at the end.
 */
internal class HeadTailBuffer(private val headLimit: Int, private val tailLimit: Int) {
    private val head = StringBuilder()
    private val tail = StringBuilder()
    private var omitted = 0L

    @Synchronized
    fun append(text: String) {
        var rest = text
        if (head.length < headLimit) {
            val take = minOf(headLimit - head.length, rest.length)
            head.append(rest, 0, take)
            rest = rest.substring(take)
        }
        if (rest.isEmpty()) return
        tail.append(rest)
        // Trim with slack so the cost stays amortised for chatty commands.
        if (tail.length > tailLimit + tailLimit / 2) {
            val excess = tail.length - tailLimit
            tail.delete(0, excess)
            omitted += excess
        }
    }

    @Synchronized
    override fun toString(): String =
        if (omitted == 0L) head.toString() + tail
        else "$head\n\n… [$omitted characters of output omitted] …\n\n$tail"
}
