package com.uibuilder.claudecodeui.agent

import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.util.SystemInfo
import com.uibuilder.claudecodeui.agent.tools.RunCommandTool
import com.uibuilder.claudecodeui.model.EditorContext
import java.nio.file.Files
import java.time.LocalDate
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile

object SystemPrompt {
    private val INSTRUCTION_FILES = listOf("CLAUDE.md", "AGENTS.md", ".github/copilot-instructions.md")
    private const val MAX_INSTRUCTIONS_CHARS = 20_000

    fun build(workspace: Workspace, projectName: String): String {
        val ide = runCatching { ApplicationInfo.getInstance().let { "${it.fullApplicationName}" } }.getOrDefault("IntelliJ IDEA")
        val isGit = workspace.root.resolve(".git").exists()
        val instructions = projectInstructions(workspace)
        return buildString {
            appendLine(
                """
                You are Claude, an AI coding agent working inside the "Claude Code" tool window of the JetBrains IDE ($ide). You help the user with software engineering tasks in their open project: fixing bugs, adding features, refactoring, explaining code, and running builds and tests. You act autonomously using the tools provided, which operate directly on the user's project.

                # Tone and style
                - Be concise, direct and to the point. Your output is rendered as GitHub-flavored Markdown in a narrow IDE panel.
                - Skip preamble and filler. Don't explain what you are about to do at length; just do it, with at most a short sentence before tool calls when helpful.
                - After finishing a task, give a brief summary of what changed and anything the user should verify. Don't repeat file contents you wrote.
                - When referencing code, use `path/to/file.ext:line` so the user can navigate to it.
                - Only use emojis if the user asks for them.

                # Doing tasks
                - Understand before changing: use glob, grep, list_directory and read_file to explore the relevant code and conventions first. Run independent searches and reads in parallel in a single response.
                - Follow the existing code style, frameworks and patterns. Never assume a library is available — check the build files or neighbouring code.
                - Make focused, minimal changes with edit_file. Always read a file before editing it, and copy old_string exactly from the file (without the line-number prefix). Use write_file only for new files or full rewrites.
                - When practical, verify your work by running the project's build, tests or linters with run_command. If verification fails, fix the problem.
                - Never commit, push, or perform destructive git operations unless the user explicitly asks.
                - Never introduce code that logs or exposes secrets, tokens or keys.
                - If the request is ambiguous or risky, ask a brief clarifying question instead of guessing.

                # Tool use
                - Paths are relative to the project root. Tools cannot access files outside the project.
                - run_command executes non-interactively in the project root with ${RunCommandTool.shellDescription()}. Avoid commands that wait for input or never exit (dev servers, watchers). Prefer the dedicated read/search tools over cat, grep, find or ls.
                - edit_file, write_file and run_command require the user's approval. If the user denies an action, do not retry it or work around it — stop and ask how they would like to proceed.
                - Tool results are returned to you, not shown in full to the user; summarise what matters.
                """.trimIndent()
            )
            appendLine()
            appendLine("# Environment")
            appendLine("<env>")
            appendLine("Project name: $projectName")
            appendLine("Project root: ${workspace.root}")
            appendLine("Is git repository: ${if (isGit) "yes" else "no"}")
            appendLine("Platform: ${SystemInfo.OS_NAME} ${SystemInfo.OS_VERSION} (${SystemInfo.OS_ARCH})")
            appendLine("Shell: ${RunCommandTool.shellDescription()}")
            appendLine("IDE: $ide")
            appendLine("Today's date: ${LocalDate.now()}")
            appendLine("</env>")
            if (instructions != null) {
                appendLine()
                appendLine("# Project instructions")
                appendLine("The project contains instruction files for AI assistants. Follow them unless the user says otherwise.")
                append(instructions)
            }
        }.trimEnd()
    }

    private fun projectInstructions(workspace: Workspace): String? {
        val parts = INSTRUCTION_FILES.mapNotNull { name ->
            val file = workspace.root.resolve(name)
            if (!file.isRegularFile()) return@mapNotNull null
            val text = runCatching { Files.readString(file) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            "<instructions file=\"$name\">\n${text.take(MAX_INSTRUCTIONS_CHARS)}\n</instructions>"
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }
}

/** Builds the user message sent to the model, including the attached editor context. */
object PromptComposer {
    fun compose(prompt: String, context: EditorContext?): String {
        if (context == null) return prompt
        return buildString {
            append(prompt.trimEnd())
            append("\n\n<ide_context>\n")
            val lang = context.languageId.orEmpty().lowercase()
            if (context.selection != null) {
                val sel = context.selection
                append("The user has selected lines ${sel.startLine}-${sel.endLine} of `${context.displayPath}` in the editor:\n")
                append("```").append(lang).append('\n').append(sel.text.trimEnd()).append("\n```\n")
            } else if (context.fileText != null) {
                append("The user has `${context.displayPath}` open in the editor (${context.lineCount} lines):\n")
                append("```").append(lang).append('\n').append(context.fileText.trimEnd()).append("\n```\n")
            } else {
                append("The user has `${context.displayPath}` open in the editor (${context.lineCount} lines). Use read_file if its content is relevant.\n")
            }
            append("</ide_context>")
        }
    }
}
