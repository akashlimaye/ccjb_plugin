package com.uibuilder.claudecodeui.auth

import com.google.gson.JsonParser
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.uibuilder.claudecodeui.api.CopilotApiException
import com.uibuilder.claudecodeui.api.CopilotHttp
import com.uibuilder.claudecodeui.api.CopilotHttp.editorHeaders
import com.uibuilder.claudecodeui.api.obj
import com.uibuilder.claudecodeui.api.str
import com.uibuilder.claudecodeui.model.AuthState
import com.uibuilder.claudecodeui.model.GitHubCredential
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** A short-lived Copilot API token plus the endpoint it is valid for. */
data class CopilotSession(
    val token: String,
    val apiBaseUrl: String,
    val expiresAtEpochSeconds: Long,
    val sku: String?,
    val credential: GitHubCredential,
) {
    fun isFresh(nowSeconds: Long = System.currentTimeMillis() / 1000): Boolean = nowSeconds < expiresAtEpochSeconds - 300

    override fun toString(): String = "CopilotSession(api=$apiBaseUrl, expiresAt=$expiresAtEpochSeconds, token=[REDACTED])"
}

class NotSignedInException(message: String) : Exception(message)

/**
 * Application-wide GitHub Copilot authentication.
 *
 * Reuses existing Copilot credentials when present, falls back to a GitHub device-flow sign-in,
 * and exchanges the GitHub OAuth token for short-lived Copilot API tokens, refreshing them before expiry.
 */
@Service(Service.Level.APP)
class CopilotAuthService(private val scope: CoroutineScope) {
    private val _state = MutableStateFlow<AuthState>(AuthState.Unknown)
    val state: StateFlow<AuthState> = _state.asStateFlow()

    private val mutex = Mutex()
    private var session: CopilotSession? = null
    private var signInJob: Job? = null

    /** Discovers credentials (if needed) and validates them by exchanging for a Copilot token. */
    fun refresh() {
        scope.launch {
            runCatching { session(forceRefresh = true) }
        }
    }

    /** Returns a valid Copilot session, refreshing the token if it is close to expiry. */
    suspend fun session(forceRefresh: Boolean = false): CopilotSession = mutex.withLock {
        session?.takeIf { !forceRefresh && it.isFresh() }?.let { return it }
        val previousCredential = session?.credential
        if (_state.value !is AuthState.SignedIn) _state.value = AuthState.Checking
        try {
            val fresh = withContext(Dispatchers.IO) { establishSession(preferred = previousCredential) }
            thisLogger().debug("Copilot session established via ${fresh.credential.source} (api=${fresh.apiBaseUrl})")
            session = fresh
            _state.value = AuthState.SignedIn(fresh.credential.login, fresh.credential.source, fresh.sku)
            fresh
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotSignedInException) {
            session = null
            _state.value = AuthState.SignedOut(e.message)
            throw e
        } catch (e: Exception) {
            thisLogger().warn("Copilot authentication failed", e)
            _state.value = AuthState.Error(e.message ?: e.javaClass.simpleName)
            throw e
        }
    }

    /** Called when the API rejects a token, forcing a re-exchange on the next request. */
    fun invalidateToken() {
        session = session?.copy(expiresAtEpochSeconds = 0)
    }

    fun startDeviceSignIn() {
        if (signInJob?.isActive == true) return
        signInJob = scope.launch {
            val flow = GitHubDeviceFlow()
            try {
                val code = flow.requestCode()
                _state.value = AuthState.AwaitingDeviceCode(code.prompt)
                val token = flow.awaitToken(code)
                val login = flow.fetchLogin(token)
                withContext(Dispatchers.IO) { PluginTokenStore.save(login, token) }
                mutex.withLock { session = null }
                session(forceRefresh = true)
            } catch (e: CancellationException) {
                if (_state.value is AuthState.AwaitingDeviceCode) _state.value = AuthState.SignedOut()
                throw e
            } catch (e: Exception) {
                this@CopilotAuthService.thisLogger().warn("GitHub sign-in failed", e)
                _state.value = AuthState.Error(e.message ?: "Sign-in failed")
            }
        }
    }

    fun cancelDeviceSignIn() {
        signInJob?.cancel()
    }

    /** Forgets the token obtained by this plugin. Shared Copilot credentials are left untouched. */
    fun signOut() {
        scope.launch {
            withContext(Dispatchers.IO) { PluginTokenStore.clear() }
            mutex.withLock { session = null }
            _state.value = AuthState.SignedOut("Signed out of Claude Code. Shared Copilot sign-ins are still used if present.")
        }
    }

    private suspend fun establishSession(preferred: GitHubCredential?): CopilotSession {
        val candidates = buildList {
            preferred?.let { add(it) }
            PluginTokenStore.load()?.let { add(it) }
            addAll(CopilotCredentialLocator().discover())
        }.distinctBy { it.oauthToken }

        if (candidates.isEmpty()) {
            throw NotSignedInException("No GitHub Copilot sign-in found. Sign in to continue.")
        }
        var lastError: Exception? = null
        for (credential in candidates) {
            try {
                return exchange(credential)
            } catch (e: CancellationException) {
                throw e
            } catch (e: CopilotApiException) {
                thisLogger().info("Copilot token exchange failed for ${credential.source}: ${e.message}")
                lastError = e
            }
        }
        val error = lastError
        if (error is CopilotApiException && error.statusCode in setOf(401, 403, 404)) {
            throw NotSignedInException(
                if (error.statusCode == 401) "Your GitHub Copilot sign-in has expired. Sign in again."
                else "GitHub Copilot is not available for this account (${error.message})."
            )
        }
        throw error ?: NotSignedInException("Unable to authenticate with GitHub Copilot.")
    }

    private suspend fun exchange(credential: GitHubCredential): CopilotSession {
        val request = HttpRequest.newBuilder(URI.create("${CopilotHttp.GITHUB_API}/copilot_internal/v2/token"))
            .timeout(Duration.ofSeconds(30))
            .header("Authorization", "token ${credential.oauthToken}")
            .header("Accept", "application/json")
            .editorHeaders()
            .GET().build()
        val response = CopilotHttp.client.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
        if (response.statusCode() != 200) {
            throw CopilotApiException(response.statusCode(), CopilotHttp.errorMessage(response.statusCode(), response.body()))
        }
        val json = JsonParser.parseString(response.body()).asJsonObject
        val token = json.str("token") ?: throw CopilotApiException(500, "Copilot token response missing token")
        val expiresAt = json.get("expires_at")?.asLong ?: (System.currentTimeMillis() / 1000 + 1500)
        val api = json.obj("endpoints")?.str("api")?.trimEnd('/')
            ?.takeIf { runCatching { URI.create(it).scheme == "https" }.getOrDefault(false) }
            ?: CopilotHttp.DEFAULT_COPILOT_API
        return CopilotSession(token, api, expiresAt, json.str("sku"), credential)
    }

    companion object {
        fun getInstance(): CopilotAuthService = service()
    }
}
