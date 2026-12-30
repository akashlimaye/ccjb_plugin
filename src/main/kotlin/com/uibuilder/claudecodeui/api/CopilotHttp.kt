package com.uibuilder.claudecodeui.api

import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.util.net.JdkProxyProvider
import com.intellij.util.net.ssl.CertificateManager
import java.io.IOException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.time.Duration

const val PLUGIN_ID = "com.uibuilder.claudecodeui.claude-code-ui"

class CopilotApiException(val statusCode: Int, message: String) : IOException(message)

/** Shared HTTP plumbing: one client honouring the IDE's proxy and trusted-certificate settings. */
object CopilotHttp {
    const val INTEGRATION_ID = "jetbrains-chat"
    const val GITHUB_API = "https://api.github.com"
    const val DEFAULT_COPILOT_API = "https://api.githubcopilot.com"

    val client: HttpClient by lazy {
        val builder = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            // None of the GitHub/Copilot endpoints redirect; never replay Authorization headers to another host.
            .followRedirects(HttpClient.Redirect.NEVER)
        runCatching { builder.sslContext(CertificateManager.getInstance().sslContext) }
            .onFailure { thisLogger().warn("Falling back to default SSL context", it) }
        runCatching {
            val proxies = JdkProxyProvider.getInstance()
            builder.proxy(proxies.proxySelector)
            builder.authenticator(proxies.authenticator)
        }.onFailure { thisLogger().warn("Falling back to direct connection", it) }
        builder.build()
    }

    /** Read from this plugin's own build-patched descriptor; the plugin-manager lookups are internal API. */
    val pluginVersion: String by lazy {
        runCatching {
            CopilotHttp::class.java.classLoader.getResources("META-INF/plugin.xml").asSequence()
                .map { url -> url.openStream().use { it.readBytes().toString(Charsets.UTF_8) } }
                .firstOrNull { "<id>$PLUGIN_ID</id>" in it }
                ?.let { VERSION_TAG.find(it)?.groupValues?.get(1)?.trim() }
        }.getOrNull() ?: "dev"
    }
    private val VERSION_TAG = Regex("<version>([^<]+)</version>")

    val editorVersion: String by lazy {
        runCatching {
            val info = ApplicationInfo.getInstance()
            "JetBrains-${info.build.productCode}/${info.fullVersion}"
        }.getOrNull() ?: "JetBrains-IC/unknown"
    }

    val userAgent: String get() = "claude-code-ui/$pluginVersion"

    fun HttpRequest.Builder.editorHeaders(): HttpRequest.Builder = this
        .header("Editor-Version", editorVersion)
        .header("Editor-Plugin-Version", "claude-code-ui/$pluginVersion")
        .header("User-Agent", userAgent)

    /** Extracts a concise message from an error body, which may be JSON or plain text. */
    fun errorMessage(status: Int, body: String): String {
        val detail = runCatching {
            val obj = com.google.gson.JsonParser.parseString(body).asJsonObject
            val err = obj.get("error")
            when {
                err != null && err.isJsonObject -> err.asJsonObject.get("message")?.asString
                err != null && err.isJsonPrimitive -> err.asString
                else -> obj.get("message")?.asString ?: obj.get("error_details")?.toString()
            }
        }.getOrNull() ?: body.take(300).ifBlank { null }
        return "HTTP $status" + (detail?.let { ": $it" } ?: "")
    }
}
