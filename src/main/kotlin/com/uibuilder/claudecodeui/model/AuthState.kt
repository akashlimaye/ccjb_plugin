package com.uibuilder.claudecodeui.model

/** Where a GitHub OAuth token was discovered. */
enum class CredentialSource(val displayName: String) {
    PLUGIN("Claude Code sign-in"),
    COPILOT_AUTH_DB("GitHub Copilot"),
    COPILOT_APPS_JSON("GitHub Copilot"),
    COPILOT_HOSTS_JSON("GitHub Copilot"),
}

/** A GitHub OAuth token that may be exchanged for a Copilot API token. */
data class GitHubCredential(
    val oauthToken: String,
    val login: String?,
    val source: CredentialSource,
) {
    override fun toString(): String = "GitHubCredential(login=$login, source=$source, token=[REDACTED])"
}

/** Device-flow prompt shown to the user while signing in. */
data class DeviceCodePrompt(
    val userCode: String,
    val verificationUri: String,
    val expiresInSeconds: Int,
)

sealed interface AuthState {
    data object Unknown : AuthState
    data object Checking : AuthState
    data class SignedIn(val login: String?, val source: CredentialSource, val sku: String?) : AuthState
    data class AwaitingDeviceCode(val prompt: DeviceCodePrompt) : AuthState
    data class SignedOut(val reason: String? = null) : AuthState
    data class Error(val message: String) : AuthState
}
