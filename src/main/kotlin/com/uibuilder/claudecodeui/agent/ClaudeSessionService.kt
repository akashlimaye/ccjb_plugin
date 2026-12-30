package com.uibuilder.claudecodeui.agent

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.uibuilder.claudecodeui.api.CopilotApiClient
import com.uibuilder.claudecodeui.api.ThinkingConfig
import com.uibuilder.claudecodeui.model.ChatMessage
import com.uibuilder.claudecodeui.model.CopilotModel
import com.uibuilder.claudecodeui.model.EditorContext
import com.uibuilder.claudecodeui.settings.ClaudeCodeSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.nio.file.Path

/** Per-project chat session: conversation history, permission grants and the running agent turn. */
@Service(Service.Level.PROJECT)
class ClaudeSessionService(private val project: Project, private val scope: CoroutineScope) {
    private val api by lazy { CopilotApiClient() }
    private val registry = ToolRegistry()

    // Replaced (not cleared) on a new session so a still-cancelling turn cannot touch the new history.
    private var conversation = mutableListOf<ChatMessage>()
    private var permissions = PermissionManager()
    private var systemPrompt: String? = null
    private var job: Job? = null

    val isRunning: Boolean get() = job?.isActive == true

    /** Service-lifetime scope (cancelled when the project closes), also used by the tool window UI. */
    val coroutineScope: CoroutineScope get() = scope

    /** Starts an agent turn. Returns false if a turn is already running or the project has no base directory. */
    fun submit(prompt: String, context: EditorContext?, model: CopilotModel, listener: AgentListener): Boolean {
        if (isRunning) return false
        val basePath = project.basePath ?: run {
            listener.onError("This project has no base directory, so Claude cannot access its files.")
            return false
        }
        val workspace = Workspace(project, Path.of(basePath))
        val history = conversation
        val grants = permissions
        val settings = ClaudeCodeSettings.getInstance().state
        val thinking = ThinkingConfig(settings.thinkingEnabled, settings.reasoningEffort ?: "medium")
        val content = PromptComposer.compose(prompt, context)
        job = scope.launch(Dispatchers.Default) {
            val tracked = FinishTrackingListener(listener)
            try {
                val system = systemPrompt ?: SystemPrompt.build(workspace, project.name).also { systemPrompt = it }
                AgentOrchestrator(workspace, api, registry, grants, system).runTurn(history, content, model, thinking, tracked)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                thisLogger().warn("Claude turn failed before it started", e)
                listener.onError(e.message ?: e.javaClass.simpleName)
            } finally {
                // The UI leaves its running state only on onTurnFinished, so it must always be delivered.
                if (!tracked.finished) {
                    listener.onTurnFinished(if (coroutineContext[Job]?.isCancelled == true) TurnOutcome.CANCELLED else TurnOutcome.FAILED)
                }
            }
        }
        return true
    }

    private class FinishTrackingListener(private val delegate: AgentListener) : AgentListener by delegate {
        @Volatile
        var finished = false

        override fun onTurnFinished(outcome: TurnOutcome) {
            finished = true
            delegate.onTurnFinished(outcome)
        }
    }

    fun cancel() {
        job?.cancel()
    }

    fun newSession() {
        job?.cancel()
        conversation = mutableListOf()
        permissions = PermissionManager()
        systemPrompt = null
    }

    companion object {
        fun getInstance(project: Project): ClaudeSessionService = project.service()
    }
}
