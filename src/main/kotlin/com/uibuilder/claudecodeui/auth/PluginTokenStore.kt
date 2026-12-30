package com.uibuilder.claudecodeui.auth

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.uibuilder.claudecodeui.model.CredentialSource
import com.uibuilder.claudecodeui.model.GitHubCredential

/** Persists the GitHub OAuth token obtained by this plugin's own device-flow sign-in in the IDE password safe. */
object PluginTokenStore {
    private val attributes = CredentialAttributes(generateServiceName("Claude Code UI", "github-oauth"))

    /** Must not be called on the EDT: the OS keychain may block. */
    fun load(): GitHubCredential? {
        val credentials = PasswordSafe.instance.get(attributes) ?: return null
        val token = credentials.getPasswordAsString()?.takeIf { it.isNotBlank() } ?: return null
        return GitHubCredential(token, credentials.userName, CredentialSource.PLUGIN)
    }

    fun save(login: String?, token: String) {
        PasswordSafe.instance.set(attributes, Credentials(login, token))
    }

    fun clear() {
        PasswordSafe.instance.set(attributes, null)
    }
}
