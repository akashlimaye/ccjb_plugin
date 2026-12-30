package com.uibuilder.claudecodeui.settings

import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service

class ClaudeCodeSettingsState : BaseState() {
    var selectedModelId by string()
    var thinkingEnabled by property(true)
    var reasoningEffort by string("medium")
    var attachEditorContext by property(true)
}

@Service(Service.Level.APP)
@State(name = "ClaudeCodeUiSettings", storages = [Storage("claude-code-ui.xml")])
class ClaudeCodeSettings : SimplePersistentStateComponent<ClaudeCodeSettingsState>(ClaudeCodeSettingsState()) {
    companion object {
        fun getInstance(): ClaudeCodeSettings = service()
    }
}
