package com.uibuilder.claudecodeui.agent.tools

import com.google.gson.JsonObject
import com.uibuilder.claudecodeui.agent.Workspace
import com.uibuilder.claudecodeui.api.ToolDefinition
import com.uibuilder.claudecodeui.model.ToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import java.nio.charset.CodingErrorAction
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException
import kotlin.io.path.exists
import kotlin.io.path.isDirectory

/** Matches project-relative paths against a glob; patterns without '/' also match bare file names. */
internal class GlobFilter(pattern: String) {
    private val normalized = pattern.trim().removePrefix("./")
    private val matchers: List<PathMatcher> = buildList {
        val fs = FileSystems.getDefault()
        add(fs.getPathMatcher("glob:$normalized"))
        // Java's "**/" requires at least one directory; also allow a match at the search root.
        if (normalized.startsWith("**/")) add(fs.getPathMatcher("glob:${normalized.removePrefix("**/")}"))
    }
    private val nameOnly = '/' !in normalized

    fun matches(relative: Path): Boolean =
        matchers.any { it.matches(relative) } || (nameOnly && relative.fileName != null && matchers.any { it.matches(relative.fileName) })
}

class GlobTool : WorkspaceTool {
    override val definition = ToolDefinition(
        name = "glob",
        description = "Find files by glob pattern (e.g. \"**/*.kt\", \"src/**/Test*.java\", \"*.gradle.kts\"). " +
            "Patterns without '/' match file names anywhere. Results are sorted by modification time, newest first. " +
            "Build output, VCS and dependency directories are skipped.",
        parameters = Schema.obj(
            listOf("pattern"),
            "pattern" to Schema.string("Glob pattern relative to the search directory."),
            "path" to Schema.string("Directory to search, relative to the project root. Defaults to the project root."),
        ),
    )

    override suspend fun prepare(args: JsonObject, workspace: Workspace): PreparedCall {
        val pattern = args.requireString("pattern")
        val base = workspace.resolve(args.optString("path"))
        val filter = runCatching { GlobFilter(pattern) }.getOrElse { throw ToolInputException("Invalid glob pattern: ${it.message}") }
        val target = if (base == workspace.root) pattern else "$pattern in ${workspace.relative(base)}"
        return PreparedCall("Glob", target) {
            if (!base.isDirectory()) return@PreparedCall ToolResult.error("Not a directory: ${workspace.relative(base)}")
            val matches = mutableListOf<Pair<Path, Long>>()
            workspace.walkFiles(base) { file, attrs ->
                if (filter.matches(base.relativize(file))) matches += file to attrs.lastModifiedTime().toMillis()
                matches.size < MAX_SCAN_MATCHES
            }
            matches.sortByDescending { it.second }
            val shown = matches.take(MAX_RESULTS)
            val text = buildString {
                shown.forEach { append(workspace.relative(it.first)).append('\n') }
                if (matches.size > shown.size) append("… ${matches.size - shown.size} more files; refine the pattern.\n")
            }
            ToolResult(content = text.ifEmpty { "No files matched." }, summary = pluralize(matches.size, "file"))
        }
    }

    companion object {
        private const val MAX_RESULTS = 200
        private const val MAX_SCAN_MATCHES = 5000
    }
}

class GrepTool : WorkspaceTool {
    override val definition = ToolDefinition(
        name = "grep",
        description = "Search file contents with a Java regular expression across the project. " +
            "Returns matching lines as \"path:line: text\" (output_mode=content, default), or just file paths " +
            "(files_with_matches), or per-file counts (count). Binary files, very large files, build output, VCS and " +
            "dependency directories are skipped.",
        parameters = Schema.obj(
            listOf("pattern"),
            "pattern" to Schema.string("Regular expression to search for."),
            "path" to Schema.string("File or directory to search, relative to the project root. Defaults to the project root."),
            "include" to Schema.string("Glob that file paths must match, e.g. \"*.kt\" or \"src/**/*.{ts,tsx}\"."),
            "case_insensitive" to Schema.boolean("Case-insensitive matching. Defaults to false."),
            "context_lines" to Schema.integer("Lines of context to show around each match (0-5). Defaults to 0."),
            "output_mode" to Schema.enum("Output format. Defaults to content.", "content", "files_with_matches", "count"),
        ),
    )

    override suspend fun prepare(args: JsonObject, workspace: Workspace): PreparedCall {
        val patternText = args.requireString("pattern")
        val base = workspace.resolve(args.optString("path"))
        val include = args.optString("include")?.takeIf { it.isNotBlank() }?.let {
            runCatching { GlobFilter(it) }.getOrElse { e -> throw ToolInputException("Invalid include glob: ${e.message}") }
        }
        val flags = if (args.optBoolean("case_insensitive") == true) Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE else 0
        val regex = try {
            Pattern.compile(patternText, flags)
        } catch (e: PatternSyntaxException) {
            throw ToolInputException("Invalid regular expression: ${e.description}")
        }
        val contextLines = (args.optInt("context_lines") ?: 0).coerceIn(0, 5)
        val mode = args.optString("output_mode") ?: "content"
        val target = buildString {
            append(patternText)
            if (base != workspace.root) append(" in ").append(workspace.relative(base))
            args.optString("include")?.takeIf { it.isNotBlank() }?.let { append(" (").append(it).append(')') }
        }

        return PreparedCall("Search", target) {
            if (!base.exists()) return@PreparedCall ToolResult.error("Path does not exist: ${workspace.relative(base)}")
            val guard = SearchGuard(currentCoroutineContext().job, System.nanoTime() + TIME_BUDGET_SECONDS * 1_000_000_000L)
            val out = StringBuilder()
            var matchLines = 0
            var matchedFiles = 0
            var truncated = false

            val searchRoot = if (base.isDirectory()) base else base.parent
            val visit: (Path) -> Boolean = visit@{ file ->
                if (include != null && !include.matches(searchRoot.relativize(file))) return@visit true
                val lines = readSearchableLines(file) ?: return@visit true
                val hits = lines.indices.filter { matches(regex, lines[it], guard) }
                if (hits.isEmpty()) return@visit true
                matchedFiles++
                val rel = workspace.relative(file)
                when (mode) {
                    "files_with_matches" -> out.append(rel).append('\n')
                    "count" -> out.append(rel).append(": ").append(hits.size).append('\n')
                    else -> {
                        var lastPrinted = -1
                        for (hit in hits) {
                            if (matchLines >= MAX_MATCH_LINES) { truncated = true; break }
                            val from = maxOf(hit - contextLines, lastPrinted + 1)
                            val to = minOf(hit + contextLines, lines.size - 1)
                            if (contextLines > 0 && lastPrinted >= 0 && from > lastPrinted + 1) out.append("--\n")
                            for (i in from..to) {
                                val sep = if (i == hit) ':' else '-'
                                out.append(rel).append(sep).append(i + 1).append(sep).append(' ')
                                    .append(lines[i].let { if (it.length > MAX_LINE) it.take(MAX_LINE) + "…" else it }).append('\n')
                            }
                            lastPrinted = to
                            matchLines++
                        }
                    }
                }
                !truncated && matchedFiles < MAX_FILES
            }

            val timedOut = try {
                if (base.isDirectory()) workspace.walkFiles(base) { file, attrs -> attrs.size() > MAX_FILE_BYTES || visit(file) }
                else visit(base)
                false
            } catch (e: SearchTimeoutException) {
                true
            }

            if (truncated || matchedFiles >= MAX_FILES) out.append("\n[Results truncated; narrow the search with path or include.]")
            if (timedOut) {
                out.append("\n[Search stopped after ${TIME_BUDGET_SECONDS}s, so results are partial. Use a simpler pattern or a narrower path.]")
            }
            val summary = if (mode == "content") "${pluralize(matchLines, "match")} in ${pluralize(matchedFiles, "file")}"
            else pluralize(matchedFiles, "file")
            ToolResult(content = out.toString().ifEmpty { "No matches found." }, summary = summary)
        }
    }

    private fun matches(regex: Pattern, line: String, guard: SearchGuard): Boolean = try {
        regex.matcher(GuardedCharSequence(line, guard)).find()
    } catch (e: StackOverflowError) {
        false
    }

    private fun readSearchableLines(file: Path): List<String>? {
        val bytes = runCatching { Files.readAllBytes(file) }.getOrNull() ?: return null
        if (bytes.size > MAX_FILE_BYTES || Workspace.isBinary(bytes)) return null
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        return decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString().lines()
    }

    companion object {
        private const val MAX_MATCH_LINES = 250
        private const val MAX_FILES = 500
        private const val MAX_LINE = 300
        private const val MAX_FILE_BYTES = 2L * 1024 * 1024
        private const val TIME_BUDGET_SECONDS = 60L
    }
}

private class SearchTimeoutException : RuntimeException()

/** Lets Stop and a time budget interrupt regex matching, which can backtrack for minutes on a single long line. */
private class SearchGuard(private val job: Job, private val deadlineNanos: Long) {
    private var reads = 0

    fun tick() {
        if ((++reads and 0xFFF) != 0) return
        if (!job.isActive) throw CancellationException("Search cancelled")
        if (System.nanoTime() > deadlineNanos) throw SearchTimeoutException()
    }
}

private class GuardedCharSequence(private val text: CharSequence, private val guard: SearchGuard) : CharSequence {
    override val length: Int get() = text.length

    override fun get(index: Int): Char {
        guard.tick()
        return text[index]
    }

    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = GuardedCharSequence(text.subSequence(startIndex, endIndex), guard)

    override fun toString(): String = text.toString()
}
