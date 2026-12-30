package com.uibuilder.claudecodeui.agent

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.application.readAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.uibuilder.claudecodeui.agent.tools.ToolInputException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.charset.Charset
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.name

/** The agent's view of the project: path sandboxing plus IDE-aware file reads and undoable writes. */
class Workspace(val project: Project, root: Path) {
    val root: Path = root.toAbsolutePath().normalize()
    private val realRoot: Path by lazy { runCatching { this.root.toRealPath() }.getOrDefault(this.root) }

    /** Resolves a model-supplied path (relative to the project root or absolute) and keeps it inside the project. */
    fun resolve(path: String?): Path {
        val raw = path?.trim().orEmpty().ifEmpty { "." }
        val candidate = runCatching { Path.of(raw) }.getOrElse { throw ToolInputException("Invalid path: $raw") }
        val resolved = (if (candidate.isAbsolute) candidate else root.resolve(candidate)).normalize()
        if (!resolved.startsWith(root)) {
            throw ToolInputException("Path '$raw' is outside the project root ($root). Only project files can be accessed.")
        }
        if (!staysInsideRealRoot(resolved)) {
            throw ToolInputException("Path '$raw' resolves through a symbolic link to a location outside the project root.")
        }
        return resolved
    }

    /** Lexical checks alone can be bypassed by symlinks inside the project that point elsewhere (e.g. to credential files). */
    private fun staysInsideRealRoot(path: Path): Boolean {
        var existing: Path? = path
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) existing = existing.parent
        if (existing == null) return true
        val real = runCatching { existing.toRealPath() }.getOrElse { return false }
        return real.startsWith(realRoot)
    }

    fun relative(path: Path): String {
        val rel = root.relativize(path.toAbsolutePath().normalize()).toString().replace('\\', '/')
        return rel.ifEmpty { "." }
    }

    /** Reads file text, preferring unsaved editor content. Line separators are normalised to `\n`. */
    suspend fun readText(path: Path): String {
        if (!path.exists()) throw ToolInputException("File does not exist: ${relative(path)}")
        if (path.isDirectory()) throw ToolInputException("${relative(path)} is a directory; use list_directory instead")
        val vFile = LocalFileSystem.getInstance().findFileByNioFile(path)
        if (vFile != null) {
            val cached = readAction { FileDocumentManager.getInstance().getCachedDocument(vFile)?.text }
            if (cached != null) return cached
        }
        return withContext(Dispatchers.IO) {
            val size = Files.size(path)
            if (size > MAX_READ_BYTES) {
                throw ToolInputException("File is too large (${size / 1024} KB). Use grep to locate the relevant region instead.")
            }
            val bytes = Files.readAllBytes(path)
            if (isBinary(bytes)) throw ToolInputException("${relative(path)} appears to be a binary file")
            val charset: Charset = vFile?.charset ?: Charsets.UTF_8
            StringUtil.convertLineSeparators(String(bytes, charset))
        }
    }

    /** Writes text through the IDE document layer so the change is undoable and open editors update immediately. */
    suspend fun writeText(path: Path, text: String) {
        val normalized = StringUtil.convertLineSeparators(text)
        val existing = withContext(Dispatchers.IO) {
            Files.createDirectories(path.parent)
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
        }
        val parentDir = withContext(Dispatchers.IO) { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path.parent) }
            ?: throw IOException("Cannot access directory ${path.parent}")
        withContext(Dispatchers.EDT + ModalityState.nonModal().asContextElement()) {
            WriteCommandAction.writeCommandAction(project)
                .withName("Claude Code: Edit ${path.name}")
                .run<IOException> {
                    val file = existing ?: parentDir.createChildData(this@Workspace, path.name)
                    val document = FileDocumentManager.getInstance().getDocument(file)
                    if (document != null) {
                        document.setText(normalized)
                        FileDocumentManager.getInstance().saveDocument(document)
                    } else {
                        VfsUtil.saveText(file, normalized)
                    }
                }
        }
    }

    /**
     * Walks regular files under [start], skipping VCS/build/dependency directories.
     * Stops early when [visitor] returns false or the calling coroutine is cancelled.
     */
    suspend fun walkFiles(start: Path, visitor: (Path, BasicFileAttributes) -> Boolean) {
        val job: Job = currentCoroutineContext().job
        withContext(Dispatchers.IO) {
            var visited = 0
            Files.walkFileTree(start, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!job.isActive) throw CancellationException()
                    return if (dir != start && isIgnoredDirectory(dir)) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!attrs.isRegularFile) return FileVisitResult.CONTINUE
                    if (++visited > MAX_WALK_FILES) return FileVisitResult.TERMINATE
                    return if (visitor(file, attrs)) FileVisitResult.CONTINUE else FileVisitResult.TERMINATE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
            })
        }
    }

    /**
     * Whether search skips [dir]. VCS, dependency and cache directories are skipped anywhere; generic output names
     * such as `build` only at the project root or next to a build file, so source packages with those names stay searchable.
     */
    fun isIgnoredDirectory(dir: Path): Boolean {
        val name = dir.name
        if (name in ALWAYS_IGNORED) return true
        if (name !in BUILD_OUTPUT_DIRECTORIES) return false
        val parent = dir.parent ?: return false
        return parent.toAbsolutePath().normalize() == root || BUILD_MARKERS.any { Files.exists(parent.resolve(it)) }
    }

    companion object {
        const val MAX_READ_BYTES = 5L * 1024 * 1024
        private const val MAX_WALK_FILES = 200_000

        private val ALWAYS_IGNORED = setOf(
            ".git", ".hg", ".svn", ".idea", ".gradle", ".intellijPlatform", ".kotlin", ".vscode",
            "node_modules", ".next", ".nuxt", ".venv", "venv",
            "__pycache__", ".mypy_cache", ".pytest_cache", ".tox", ".cache", ".terraform",
        )
        private val BUILD_OUTPUT_DIRECTORIES = setOf("build", "out", "target", "dist", "coverage")
        private val BUILD_MARKERS = listOf(
            "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts", "pom.xml", "build.xml",
            "build.sbt", "package.json", "Cargo.toml", "go.mod", "pyproject.toml", "setup.py", "Makefile", "CMakeLists.txt",
        )

        fun isBinary(bytes: ByteArray): Boolean {
            val limit = minOf(bytes.size, 8000)
            for (i in 0 until limit) if (bytes[i] == 0.toByte()) return true
            return false
        }
    }
}
