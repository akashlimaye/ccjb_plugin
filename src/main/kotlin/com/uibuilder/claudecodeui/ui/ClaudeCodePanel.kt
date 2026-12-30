package com.uibuilder.claudecodeui.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.util.ui.JBUI
import com.uibuilder.claudecodeui.agent.AgentListener
import com.uibuilder.claudecodeui.agent.ClaudeSessionService
import com.uibuilder.claudecodeui.agent.TurnOutcome
import com.uibuilder.claudecodeui.api.CopilotApiClient
import com.uibuilder.claudecodeui.auth.CopilotAuthService
import com.uibuilder.claudecodeui.model.AuthState
import com.uibuilder.claudecodeui.model.CopilotModel
import com.uibuilder.claudecodeui.model.FileChangePreview
import com.uibuilder.claudecodeui.model.PermissionDecision
import com.uibuilder.claudecodeui.model.PermissionRequest
import com.uibuilder.claudecodeui.model.ToolResult
import com.uibuilder.claudecodeui.model.ToolStatus
import com.uibuilder.claudecodeui.model.Usage
import com.uibuilder.claudecodeui.settings.ClaudeCodeSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.event.KeyEvent
import java.util.concurrent.ConcurrentHashMap
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.KeyStroke

/** Root component of the Claude Code tool window. Owns UI state; delegates conversation work to [ClaudeSessionService]. */
class ClaudeCodePanel(private val project: Project) : JPanel(BorderLayout()), Disposable {
    private val session = ClaudeSessionService.getInstance(project)
    private val auth = CopilotAuthService.getInstance()
    private val settings = ClaudeCodeSettings.getInstance()

    private val header = HeaderPanel { model -> settings.state.selectedModelId = model.id }
    private val banner = AuthBanner(
        onSignIn = { auth.startDeviceSignIn() },
        onCancelSignIn = { auth.cancelDeviceSignIn() },
        onRetry = { auth.refresh() },
    )
    private val bannerWrapper = JPanel(BorderLayout()).apply {
        isOpaque = false
        border = JBUI.Borders.empty(8, 10, 0, 10)
        add(banner, BorderLayout.CENTER)
        isVisible = false
    }
    private val chat = ChatView(project, this)
    private val input = PromptInputPanel(this, ::send, ::stop, ::toggleContext)
    private val tracker = EditorContextTracker(project, this) { updateContextChip() }

    private var models: List<CopilotModel> = emptyList()
    private var modelsJob: Job? = null
    private val jobs = mutableListOf<Job>()
    @Volatile
    private var generation = 0
    private var running = false
    @Volatile
    private var disposed = false

    val preferredFocus: JComponent get() = input.focusComponent

    init {
        add(header, BorderLayout.NORTH)
        add(JPanel(BorderLayout()).apply {
            isOpaque = false
            add(bannerWrapper, BorderLayout.NORTH)
            add(chat, BorderLayout.CENTER)
        }, BorderLayout.CENTER)
        add(input, BorderLayout.SOUTH)

        object : DumbAwareAction() {
            override fun actionPerformed(e: AnActionEvent) = stop()
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = running
            }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        }.registerCustomShortcutSet(CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0)), this, this)

        jobs += session.coroutineScope.launch(Dispatchers.EDT) {
            auth.state.collect { onAuthState(it) }
        }
        if (auth.state.value is AuthState.Unknown) auth.refresh()
        updateContextChip()
    }

    fun newSession() {
        session.newSession()
        generation++
        setRunning(false)
        chat.clear()
        input.clearUsage()
        input.focusInput()
    }

    fun reloadModels() {
        models = emptyList()
        if (auth.state.value is AuthState.SignedIn) loadModels() else auth.refresh()
    }

    fun refreshContextChip() = updateContextChip()

    val isRunning: Boolean get() = running

    /** Sends [text] as if the user typed it (used by actions and tests). */
    fun sendPrompt(text: String) = send(text)

    private fun onAuthState(state: AuthState) {
        if (disposed) return
        header.setAuthState(state)
        banner.setAuthState(state)
        bannerWrapper.isVisible = banner.isVisible
        if (state is AuthState.SignedIn && models.isEmpty() && modelsJob?.isActive != true) loadModels()
        revalidate()
        repaint()
    }

    private fun loadModels() {
        header.setModelsLoading()
        modelsJob = session.coroutineScope.launch(Dispatchers.EDT) {
            try {
                val list = CopilotApiClient().listClaudeModels()
                this@ClaudeCodePanel.thisLogger().debug("Loaded Claude models: ${list.joinToString { it.id }}")
                models = list
                header.setModels(list, settings.state.selectedModelId)
                if (list.isEmpty()) {
                    chat.addNotice(
                        "No Claude models are enabled for your GitHub Copilot account. " +
                            "Your Copilot administrator may need to enable Anthropic models in the Copilot policy settings.",
                        isError = true,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                header.setModels(emptyList(), null)
                chat.addNotice("Couldn't load Claude models from GitHub Copilot: ${e.message}", isError = true)
            }
        }.also { jobs += it }
    }

    private fun send(text: String) {
        if (handleSlashCommand(text)) return
        val model = header.selectedModel
        if (model == null) {
            input.setText(text)
            val reason = if (auth.state.value is AuthState.SignedIn) "Claude models are still loading — try again in a moment."
            else "Sign in to GitHub Copilot to start chatting."
            chat.addNotice(reason, isError = true)
            return
        }
        val context = if (settings.state.attachEditorContext) tracker.snapshot() else null
        generation++
        chat.addUserMessage(text, context?.badgeLabel)
        if (session.submit(text, context, model, UiAgentListener(generation))) {
            setRunning(true)
        }
    }

    private fun handleSlashCommand(text: String): Boolean {
        if (!text.startsWith("/")) return false
        when (text.substringBefore(' ').lowercase()) {
            "/clear", "/new" -> newSession()
            "/help" -> chat.addNotice(
                "Commands: /clear or /new — start a new session · /help — show this help.\n" +
                    "Enter sends, Shift+Enter inserts a newline, Esc stops Claude. " +
                    "Select code in the editor to attach it to your message.",
                isError = false,
            )
            else -> return false
        }
        return true
    }

    private fun stop() {
        if (running) session.cancel()
    }

    private fun toggleContext() {
        settings.state.attachEditorContext = !settings.state.attachEditorContext
        updateContextChip()
    }

    private fun updateContextChip() {
        if (disposed) return
        input.setContext(tracker.snapshot(), tracker.currentFileIcon(), settings.state.attachEditorContext)
    }

    private fun setRunning(value: Boolean) {
        running = value
        input.setRunning(value)
        chat.setWorking(value)
    }

    /** An approval request would otherwise wait unseen while the tool window is hidden. Does not steal focus. */
    private fun revealToolWindow() {
        val window = ToolWindowManager.getInstance(project).getToolWindow(ClaudeCodeToolWindowFactory.TOOL_WINDOW_ID) ?: return
        if (!window.isVisible) window.show()
    }

    override fun dispose() {
        disposed = true
        jobs.forEach { it.cancel() }
    }

    /** Bridges agent callbacks (background threads) to the EDT, ignoring events from superseded sessions. */
    private inner class UiAgentListener(private val turn: Int) : AgentListener {
        private val pendingOutput = ConcurrentHashMap<String, StringBuffer>()

        private fun ui(block: () -> Unit) {
            ApplicationManager.getApplication().invokeLater({
                if (!disposed && turn == generation) block()
            }, ModalityState.any())
        }

        override fun onResponseStarted() = ui { chat.beginResponse() }
        override fun onReasoningDelta(text: String) = ui { chat.appendReasoning(text) }
        override fun onTextDelta(text: String) = ui { chat.appendText(text) }
        override fun onToolCallStarted(id: String, name: String) = ui { chat.startToolCall(id, name) }

        override fun onToolCallPrepared(id: String, name: String, label: String, target: String, fileChange: FileChangePreview?) =
            ui { chat.prepareToolCall(id, name, label, target, fileChange) }

        override fun onToolCallStatus(id: String, status: ToolStatus, result: ToolResult?) {
            flushOutput(id)
            ui { chat.setToolStatus(id, status, result) }
        }

        override fun onToolOutput(id: String, chunk: String) {
            // A command that outlives its turn (e.g. ignoring SIGINT) must not grow a buffer nobody flushes.
            if (disposed || turn != generation) return
            val buffer = pendingOutput.computeIfAbsent(id) { StringBuffer() }
            val scheduleFlush = synchronized(buffer) {
                val wasEmpty = buffer.isEmpty()
                buffer.append(chunk)
                wasEmpty
            }
            if (scheduleFlush) flushOutput(id)
        }

        private fun flushOutput(id: String) {
            val buffer = pendingOutput[id] ?: return
            ui {
                val text = synchronized(buffer) { buffer.toString().also { buffer.setLength(0) } }
                if (text.isNotEmpty()) chat.appendToolOutput(id, text)
            }
        }

        override suspend fun requestPermission(request: PermissionRequest): PermissionDecision {
            val decision = CompletableDeferred<PermissionDecision>()
            ui {
                revealToolWindow()
                chat.showPermission(request) { decision.complete(it) }
            }
            try {
                return decision.await()
            } finally {
                if (!decision.isCompleted) ui { chat.hidePermission(request.toolCallId) }
            }
        }

        override fun onUsage(usage: Usage, model: CopilotModel) = ui { input.setUsage(usage, model) }
        override fun onError(message: String) = ui { chat.addNotice(message, isError = true) }

        override fun onTurnFinished(outcome: TurnOutcome) = ui {
            setRunning(false)
            if (outcome == TurnOutcome.CANCELLED) chat.addNotice("Interrupted. What should Claude do instead?", isError = false)
        }
    }
}
