package com.uibuilder.claudecodeui.auth

import com.google.gson.JsonParser
import com.uibuilder.claudecodeui.api.CopilotApiException
import com.uibuilder.claudecodeui.api.CopilotHttp
import com.uibuilder.claudecodeui.api.CopilotHttp.editorHeaders
import com.uibuilder.claudecodeui.api.int
import com.uibuilder.claudecodeui.api.str
import com.uibuilder.claudecodeui.model.DeviceCodePrompt
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** GitHub OAuth device flow, used as a fallback when no existing Copilot sign-in is found. */
class GitHubDeviceFlow(private val clientId: String = COPILOT_CLIENT_ID) {

    data class DeviceCode(val deviceCode: String, val prompt: DeviceCodePrompt, val intervalSeconds: Int)

    suspend fun requestCode(): DeviceCode {
        val json = postForm("https://github.com/login/device/code", mapOf("client_id" to clientId, "scope" to "read:user"))
        val deviceCode = json.str("device_code") ?: throw CopilotApiException(0, "GitHub did not return a device code")
        return DeviceCode(
            deviceCode = deviceCode,
            prompt = DeviceCodePrompt(
                userCode = json.str("user_code").orEmpty(),
                verificationUri = json.str("verification_uri")?.takeIf { it.startsWith("https://") } ?: "https://github.com/login/device",
                expiresInSeconds = json.int("expires_in") ?: 900,
            ),
            intervalSeconds = json.int("interval") ?: 5,
        )
    }

    /** Polls until the user authorises the device; returns the GitHub OAuth token. Cancellable. */
    suspend fun awaitToken(code: DeviceCode): String {
        var interval = code.intervalSeconds.coerceAtLeast(1)
        val deadline = System.currentTimeMillis() + code.prompt.expiresInSeconds * 1000L
        while (System.currentTimeMillis() < deadline) {
            delay(interval * 1000L)
            val json = postForm(
                "https://github.com/login/oauth/access_token",
                mapOf(
                    "client_id" to clientId,
                    "device_code" to code.deviceCode,
                    "grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
                ),
            )
            json.str("access_token")?.let { return it }
            when (val error = json.str("error")) {
                "authorization_pending", null -> Unit
                "slow_down" -> interval = json.int("interval") ?: (interval + 5)
                "expired_token" -> throw CopilotApiException(0, "The sign-in code expired. Please try again.")
                "access_denied" -> throw CopilotApiException(0, "Sign-in was cancelled on GitHub.")
                else -> throw CopilotApiException(0, json.str("error_description") ?: error)
            }
        }
        throw CopilotApiException(0, "The sign-in code expired. Please try again.")
    }

    suspend fun fetchLogin(oauthToken: String): String? {
        val request = HttpRequest.newBuilder(URI.create("${CopilotHttp.GITHUB_API}/user"))
            .timeout(Duration.ofSeconds(30))
            .header("Authorization", "token $oauthToken")
            .header("Accept", "application/json")
            .editorHeaders()
            .GET().build()
        val response = CopilotHttp.client.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
        if (response.statusCode() != 200) return null
        return runCatching { JsonParser.parseString(response.body()).asJsonObject.str("login") }.getOrNull()
    }

    private suspend fun postForm(url: String, form: Map<String, String>): com.google.gson.JsonObject {
        val body = form.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, Charsets.UTF_8)}=${URLEncoder.encode(v, Charsets.UTF_8)}"
        }
        val request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(30))
            .header("Accept", "application/json")
            .header("Content-Type", "application/x-www-form-urlencoded")
            .editorHeaders()
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = CopilotHttp.client.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
        if (response.statusCode() !in 200..299) {
            throw CopilotApiException(response.statusCode(), CopilotHttp.errorMessage(response.statusCode(), response.body()))
        }
        return JsonParser.parseString(response.body()).asJsonObject
    }

    companion object {
        /** OAuth client id of the GitHub Copilot editor integrations, required for Copilot token exchange. */
        const val COPILOT_CLIENT_ID = "Iv1.b507a08c87ecfe98"
    }
}
