package com.uibuilder.claudecodeui.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ex.ToolWindowEx
import com.intellij.ui.content.ContentFactory
import com.uibuilder.claudecodeui.auth.CopilotAuthService
import com.uibuilder.claudecodeui.model.AuthState
import com.uibuilder.claudecodeui.settings.ClaudeCodeSettings

class ClaudeCodeToolWindowFactory : ToolWindowFactory, DumbAware {
    companion object {
        const val TOOL_WINDOW_ID = "Claude Code"
    }

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        thisLogger().debug("Creating Claude Code tool window for project '${project.name}'")
        val panel = ClaudeCodePanel(project)
        val content = ContentFactory.getInstance().createContent(panel, null, false).apply {
            preferredFocusableComponent = panel.preferredFocus
            setDisposer(panel)
        }
        toolWindow.contentManager.addContent(content)
        toolWindow.setTitleActions(listOf(NewSessionAction(panel)))
        (toolWindow as? ToolWindowEx)?.setAdditionalGearActions(gearActions(panel))
    }

    private fun gearActions(panel: ClaudeCodePanel) = DefaultActionGroup().apply {
        add(ThinkingToggleAction())
        add(DefaultActionGroup("Thinking Effort", true).apply {
            listOf("low", "medium", "high").forEach { add(EffortAction(it)) }
        })
        add(AttachContextToggleAction(panel))
        add(Separator.getInstance())
        add(DumbAwareAction.create("Reload Claude Models") { panel.reloadModels() })
        add(SignInAction())
        add(SignOutAction())
    }
}

private class NewSessionAction(private val panel: ClaudeCodePanel) :
    DumbAwareAction("New Session", "Start a new conversation with Claude", AllIcons.General.Add) {
    override fun actionPerformed(e: AnActionEvent) = panel.newSession()
}

private class ThinkingToggleAction : DumbAwareToggleAction("Extended Thinking", "Let Claude think before responding when the model supports it", null) {
    override fun isSelected(e: AnActionEvent) = ClaudeCodeSettings.getInstance().state.thinkingEnabled
    override fun setSelected(e: AnActionEvent, state: Boolean) {
        ClaudeCodeSettings.getInstance().state.thinkingEnabled = state
    }
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
}

private class EffortAction(private val effort: String) : DumbAwareToggleAction(effort.replaceFirstChar { it.uppercase() }) {
    override fun isSelected(e: AnActionEvent) = ClaudeCodeSettings.getInstance().state.reasoningEffort == effort
    override fun setSelected(e: AnActionEvent, state: Boolean) {
        if (state) ClaudeCodeSettings.getInstance().state.reasoningEffort = effort
    }
    override fun update(e: AnActionEvent) {
        super.update(e)
        e.presentation.isEnabled = ClaudeCodeSettings.getInstance().state.thinkingEnabled
    }
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
}

private class AttachContextToggleAction(private val panel: ClaudeCodePanel) :
    DumbAwareToggleAction("Attach Editor Context", "Attach the open file or selection to each message", null) {
    override fun isSelected(e: AnActionEvent) = ClaudeCodeSettings.getInstance().state.attachEditorContext
    override fun setSelected(e: AnActionEvent, state: Boolean) {
        ClaudeCodeSettings.getInstance().state.attachEditorContext = state
        panel.refreshContextChip()
    }
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
}

private class SignInAction : DumbAwareAction("Sign In with GitHub…", "Sign in to GitHub Copilot using the device flow", null) {
    override fun actionPerformed(e: AnActionEvent) = CopilotAuthService.getInstance().startDeviceSignIn()
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = CopilotAuthService.getInstance().state.value !is AuthState.AwaitingDeviceCode
    }
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
}

private class SignOutAction : DumbAwareAction("Sign Out", "Forget the GitHub token stored by Claude Code", null) {
    override fun actionPerformed(e: AnActionEvent) = CopilotAuthService.getInstance().signOut()
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
}
