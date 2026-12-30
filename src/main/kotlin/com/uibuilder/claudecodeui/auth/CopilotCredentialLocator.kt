package com.uibuilder.claudecodeui.auth

import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.util.SystemInfo
import com.uibuilder.claudecodeui.model.CredentialSource
import com.uibuilder.claudecodeui.model.GitHubCredential
import org.sqlite.SQLiteConfig
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.sql.DriverManager
import java.util.Properties
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText

/**
 * Discovers GitHub OAuth tokens written by the official GitHub Copilot editor plugins.
 *
 * Sources, in order of preference:
 *  1. `auth.db` — the shared SQLite credential store used by current Copilot plugins (plaintext schema v0 only).
 *  2. `apps.json` / `hosts.json` — legacy JSON files used by older Copilot plugins, copilot.vim, etc.
 */
class CopilotCredentialLocator(private val configDirs: List<Path> = defaultConfigDirs()) {

    fun discover(): List<GitHubCredential> {
        val found = mutableListOf<GitHubCredential>()
        for (dir in configDirs.filter { it.exists() }) {
            found += runCatching { readAuthDb(dir.resolve("auth.db")) }
                .onFailure { thisLogger().info("Could not read Copilot auth.db in $dir: ${it.message}") }
                .getOrDefault(emptyList())
            found += readJsonTokens(dir.resolve("apps.json"), CredentialSource.COPILOT_APPS_JSON)
            found += readJsonTokens(dir.resolve("hosts.json"), CredentialSource.COPILOT_HOSTS_JSON)
        }
        return found.distinctBy { it.oauthToken }
    }

    internal fun readAuthDb(db: Path): List<GitHubCredential> {
        if (!db.isRegularFile()) return emptyList()
        return try {
            queryAuthDb(db, readOnly = true)
        } catch (e: Exception) {
            // A WAL database can be unreadable in read-only mode (e.g. missing -shm); query a private snapshot instead.
            thisLogger().debug("Direct auth.db read failed, retrying on a copy", e)
            val tmp = createPrivateTempDirectory()
            try {
                for (suffix in listOf("", "-wal", "-shm")) {
                    val src = db.resolveSibling(db.fileName.toString() + suffix)
                    if (src.exists()) Files.copy(src, tmp.resolve("auth.db$suffix"), StandardCopyOption.REPLACE_EXISTING)
                }
                queryAuthDb(tmp.resolve("auth.db"), readOnly = false)
            } finally {
                tmp.toFile().deleteRecursively()
            }
        }
    }

    /** The snapshot holds OAuth tokens, so keep it owner-only on POSIX systems. */
    private fun createPrivateTempDirectory(): Path =
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            Files.createTempDirectory(
                "claude-code-ui-auth",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")),
            )
        } else {
            Files.createTempDirectory("claude-code-ui-auth")
        }

    private fun queryAuthDb(db: Path, readOnly: Boolean): List<GitHubCredential> {
        val props: Properties = SQLiteConfig().apply {
            setReadOnly(readOnly)
            busyTimeout = 2000
        }.toProperties()
        // Use the driver directly: DriverManager does not see drivers loaded by plugin class loaders.
        val connection = sqliteDriver.connect("jdbc:sqlite:${db.toAbsolutePath()}", props)
            ?: error("sqlite driver refused $db")
        connection.use { conn ->
            val sql = """
                SELECT t.user_login, t.token_ciphertext, t.token_schema_version,
                       (SELECT COUNT(*) FROM active_sessions s WHERE s.token_id = t.token_id AND s.editor_id = 'intellij') AS intellij_active,
                       COALESCE((SELECT MAX(s.activated_at) FROM active_sessions s WHERE s.token_id = t.token_id), 0) AS activated_at,
                       t.last_used_at
                FROM oauth_tokens t
                WHERE t.auth_authority = 'github.com'
                ORDER BY intellij_active DESC, activated_at DESC, t.last_used_at DESC
            """.trimIndent()
            conn.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    val result = mutableListOf<GitHubCredential>()
                    while (rs.next()) {
                        val schemaVersion = rs.getInt("token_schema_version")
                        if (schemaVersion != 0) {
                            thisLogger().info("Skipping encrypted Copilot token (schema v$schemaVersion)")
                            continue
                        }
                        val token = rs.getBytes("token_ciphertext")?.toString(Charsets.UTF_8)?.trim() ?: continue
                        if (!looksLikeGitHubToken(token)) continue
                        result += GitHubCredential(token, rs.getString("user_login"), CredentialSource.COPILOT_AUTH_DB)
                    }
                    return result
                }
            }
        }
    }

    internal fun readJsonTokens(file: Path, source: CredentialSource): List<GitHubCredential> {
        if (!file.isRegularFile()) return emptyList()
        return runCatching {
            val root = JsonParser.parseString(file.readText()).asJsonObject
            root.entrySet().mapNotNull { (key, value) ->
                // Keys are "github.com" or "github.com:<client id>"; a bare prefix match would also accept
                // enterprise hosts such as github.company.com and send their tokens to api.github.com.
                if ((key != "github.com" && !key.startsWith("github.com:")) || !value.isJsonObject) return@mapNotNull null
                val obj = value.asJsonObject
                val token = obj.get("oauth_token")?.takeIf { it.isJsonPrimitive }?.asString ?: return@mapNotNull null
                if (!looksLikeGitHubToken(token)) return@mapNotNull null
                GitHubCredential(token, obj.get("user")?.takeIf { it.isJsonPrimitive }?.asString, source)
            }
        }.onFailure { thisLogger().info("Could not parse $file: ${it.message}") }.getOrDefault(emptyList())
    }

    companion object {
        private val TOKEN_PATTERN = Regex("^(gh[a-z]_[A-Za-z0-9_]{16,}|github_pat_[A-Za-z0-9_]{20,}|[0-9a-f]{40})$")

        /**
         * Loading org.sqlite.JDBC registers it with the JVM-wide DriverManager, which would pin this plugin's
         * class loader and prevent dynamic unload. The driver is used directly, so undo that registration.
         */
        private val sqliteDriver: java.sql.Driver by lazy {
            val driver = org.sqlite.JDBC()
            DriverManager.getDrivers().toList()
                .filter { it.javaClass.classLoader === driver.javaClass.classLoader }
                .forEach { runCatching { DriverManager.deregisterDriver(it) } }
            driver
        }

        fun looksLikeGitHubToken(value: String): Boolean = TOKEN_PATTERN.matches(value)

        fun defaultConfigDirs(): List<Path> {
            val home = Paths.get(System.getProperty("user.home"))
            val dirs = mutableListOf<Path>()
            System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() }?.let { dirs.add(Paths.get(it, "github-copilot")) }
            if (SystemInfo.isWindows) {
                System.getenv("LOCALAPPDATA")?.let { dirs.add(Paths.get(it, "github-copilot")) }
                System.getenv("APPDATA")?.let { dirs.add(Paths.get(it, "github-copilot")) }
            }
            dirs.add(home.resolve(".config").resolve("github-copilot"))
            return dirs.distinct()
        }
    }
}
