package com.uibuilder.claudecodeui.agent.tools

import com.google.gson.JsonObject
import com.uibuilder.claudecodeui.agent.LineDiff
import com.uibuilder.claudecodeui.agent.Workspace
import com.uibuilder.claudecodeui.api.ToolDefinition
import com.uibuilder.claudecodeui.model.FileChangePreview
import com.uibuilder.claudecodeui.model.PermissionCategory
import com.uibuilder.claudecodeui.model.ToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

class ReadFileTool : WorkspaceTool {
    override val definition = ToolDefinition(
        name = "read_file",
        description = "Read a text file from the project. Returns lines prefixed with their 1-based line numbers " +
            "(\"<number>\\t<text>\"); the prefix is not part of the file. Reads up to $DEFAULT_LIMIT lines by default; " +
            "use offset/limit to page through large files. Unsaved editor changes are included.",
        parameters = Schema.obj(
            listOf("path"),
            "path" to Schema.string("File path, relative to the project root (or absolute inside the project)."),
            "offset" to Schema.integer("1-based line number to start reading from. Optional."),
            "limit" to Schema.integer("Maximum number of lines to read. Optional."),
        ),
    )

    override suspend fun prepare(args: JsonObject, workspace: Workspace): PreparedCall {
        val path = workspace.resolve(args.requireString("path"))
        val offset = (args.optInt("offset") ?: 1).coerceAtLeast(1)
        val limit = (args.optInt("limit") ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        return PreparedCall("Read", workspace.relative(path)) {
            val lines = workspace.readText(path).split('\n')
            if (offset > lines.size) {
                return@PreparedCall ToolResult.error("offset $offset is beyond the end of the file (${lines.size} lines)")
            }
            val end = minOf(lines.size, offset - 1 + limit)
            var shownEnd = offset - 1
            val body = buildString {
                for (i in offset - 1 until end) {
                    // Page by size as well as line count so one read cannot flood the context window.
                    if (i > offset - 1 && length > MAX_OUTPUT_CHARS) break
                    val line = lines[i].let { if (it.length > MAX_LINE) it.take(MAX_LINE) + "… [line truncated]" else it }
                    append((i + 1).toString().padStart(6)).append('\t').append(line).append('\n')
                    shownEnd = i + 1
                }
                if (shownEnd < lines.size) append("\n[Showing lines $offset-$shownEnd of ${lines.size}. Use offset=${shownEnd + 1} to continue.]")
            }
            ToolResult(content = body.ifEmpty { "(empty file)" }, summary = "${pluralize(shownEnd - offset + 1, "line")}")
        }
    }

    companion object {
        const val DEFAULT_LIMIT = 2000
        private const val MAX_LIMIT = 5000
        private const val MAX_LINE = 2000
        private const val MAX_OUTPUT_CHARS = 40_000
    }
}

class ListDirectoryTool : WorkspaceTool {
    override val definition = ToolDefinition(
        name = "list_directory",
        description = "List the files and subdirectories of a directory in the project. Directories end with '/'.",
        parameters = Schema.obj(
            emptyList(),
            "path" to Schema.string("Directory path relative to the project root. Defaults to the project root."),
        ),
    )

    override suspend fun prepare(args: JsonObject, workspace: Workspace): PreparedCall {
        val dir = workspace.resolve(args.optString("path"))
        return PreparedCall("List", workspace.relative(dir)) {
            withContext(Dispatchers.IO) {
                if (!dir.exists()) return@withContext ToolResult.error("Directory does not exist: ${workspace.relative(dir)}")
                if (!dir.isDirectory()) return@withContext ToolResult.error("${workspace.relative(dir)} is not a directory")
                val entries = dir.listDirectoryEntries()
                    .sortedWith(compareBy({ !it.isDirectory() }, { it.name.lowercase() }))
                val shown = entries.take(MAX_ENTRIES)
                val text = buildString {
                    for (entry in shown) {
                        if (entry.isDirectory()) {
                            append(entry.name).append('/')
                            if (workspace.isIgnoredDirectory(entry)) append("  (ignored by search)")
                        } else {
                            append(entry.name).append("  (").append(formatSize(runCatching { Files.size(entry) }.getOrDefault(0))).append(')')
                        }
                        append('\n')
                    }
                    if (entries.size > shown.size) append("… and ${entries.size - shown.size} more entries\n")
                }
                ToolResult(content = text.ifEmpty { "(empty directory)" }, summary = pluralize(entries.size, "entry"))
            }
        }
    }

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
    }

    companion object {
        private const val MAX_ENTRIES = 500
    }
}

class WriteFileTool : WorkspaceTool {
    override val definition = ToolDefinition(
        name = "write_file",
        description = "Create a new file or completely overwrite an existing file with the given content. " +
            "Prefer edit_file for changes to existing files. Parent directories are created as needed. Requires user approval.",
        parameters = Schema.obj(
            listOf("path", "content"),
            "path" to Schema.string("File path relative to the project root."),
            "content" to Schema.string("The complete content to write to the file."),
        ),
    )

    override suspend fun prepare(args: JsonObject, workspace: Workspace): PreparedCall {
        val path = workspace.resolve(args.requireString("path"))
        val content = args.requireString("content")
        if (path.isDirectory()) throw ToolInputException("${workspace.relative(path)} is a directory")
        val isNew = !path.exists()
        val before = if (isNew) "" else workspace.readText(path)
        val rel = workspace.relative(path)
        val change = FileChangePreview(path.toString(), rel, before, content.replace("\r\n", "\n"), isNew)
        return PreparedCall(if (isNew) "Create" else "Write", rel, PermissionCategory.EDIT, change) {
            workspace.writeText(path, content)
            val lineCount = if (content.isEmpty()) 0 else content.removeSuffix("\n").split('\n').size
            ToolResult(
                content = if (isNew) "Created $rel ($lineCount lines)." else "Overwrote $rel ($lineCount lines).",
                summary = if (isNew) "new file, ${pluralize(lineCount, "line")}" else LineDiff.stats(before, content).toString(),
                fileChange = change,
            )
        }
    }
}

class EditFileTool : WorkspaceTool {
    override val definition = ToolDefinition(
        name = "edit_file",
        description = "Make a targeted edit by replacing an exact string in a file. old_string must match the file " +
            "content exactly (including indentation, without read_file line-number prefixes) and must be unique unless " +
            "replace_all is true; include surrounding lines to make it unique. To create a new file, use an empty old_string. " +
            "Requires user approval.",
        parameters = Schema.obj(
            listOf("path", "old_string", "new_string"),
            "path" to Schema.string("File path relative to the project root."),
            "old_string" to Schema.string("Exact text to replace."),
            "new_string" to Schema.string("Replacement text (must differ from old_string)."),
            "replace_all" to Schema.boolean("Replace every occurrence of old_string. Defaults to false."),
        ),
    )

    override suspend fun prepare(args: JsonObject, workspace: Workspace): PreparedCall {
        val path = workspace.resolve(args.requireString("path"))
        val oldString = args.requireString("old_string").replace("\r\n", "\n")
        val newString = args.requireString("new_string").replace("\r\n", "\n")
        val replaceAll = args.optBoolean("replace_all") ?: false
        val rel = workspace.relative(path)
        if (oldString == newString) throw ToolInputException("old_string and new_string are identical; nothing to change")

        val isNew = !path.exists()
        if (isNew && oldString.isNotEmpty()) throw ToolInputException("File does not exist: $rel")
        val before = if (isNew) "" else workspace.readText(path)
        val (after, count) = applyEdit(before, oldString, newString, replaceAll, rel)
        val change = FileChangePreview(path.toString(), rel, before, after, isNew)

        return PreparedCall(if (isNew) "Create" else "Edit", rel, PermissionCategory.EDIT, change) {
            // Re-apply against the current content in case the file changed while awaiting approval.
            val current = if (path.exists()) workspace.readText(path) else ""
            val (finalText, finalCount) = if (current == before) after to count
            else applyEdit(current, oldString, newString, replaceAll, rel)
            workspace.writeText(path, finalText)
            ToolResult(
                content = "Edited $rel (${pluralize(finalCount, "replacement")}).\n" + snippetAround(finalText, newString),
                summary = diffSummary(current, finalText),
                fileChange = change.copy(before = current, after = finalText),
            )
        }
    }

    companion object {
        /** Returns the edited text and number of replacements, or throws [ToolInputException] with guidance. */
        fun applyEdit(text: String, oldString: String, newString: String, replaceAll: Boolean, rel: String): Pair<String, Int> {
            if (oldString.isEmpty()) {
                if (text.isNotEmpty()) throw ToolInputException("old_string is empty but $rel already has content; provide the text to replace")
                return newString to 1
            }
            val count = countOccurrences(text, oldString)
            return when {
                count == 0 -> throw ToolInputException(
                    "old_string was not found in $rel. Read the file again and copy the text exactly, including whitespace."
                )
                count > 1 && !replaceAll -> throw ToolInputException(
                    "old_string matches $count locations in $rel. Add more surrounding context to make it unique, or set replace_all=true."
                )
                replaceAll -> text.replace(oldString, newString) to count
                else -> {
                    val index = text.indexOf(oldString)
                    (text.substring(0, index) + newString + text.substring(index + oldString.length)) to 1
                }
            }
        }

        fun countOccurrences(text: String, needle: String): Int {
            var count = 0
            var from = 0
            while (true) {
                val index = text.indexOf(needle, from)
                if (index < 0) return count
                count++
                from = index + needle.length
            }
        }

        private fun snippetAround(text: String, newString: String): String {
            val index = text.indexOf(newString).takeIf { it >= 0 && newString.isNotEmpty() } ?: return ""
            val lines = text.split('\n')
            val startLine = text.substring(0, index).count { it == '\n' }
            val endLine = startLine + newString.count { it == '\n' }
            val from = (startLine - 3).coerceAtLeast(0)
            val to = (endLine + 3).coerceAtMost(lines.size - 1)
            if (to - from > 60) return ""
            return buildString {
                append("Updated region:\n")
                for (i in from..to) append((i + 1).toString().padStart(6)).append('\t').append(lines[i]).append('\n')
            }
        }

        fun diffSummary(before: String, after: String): String = LineDiff.stats(before, after).toString()
    }
}
