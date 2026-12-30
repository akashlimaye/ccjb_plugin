package com.uibuilder.claudecodeui.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.editor.colors.EditorColorsListener
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.project.Project
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.uibuilder.claudecodeui.model.FileChangePreview
import com.uibuilder.claudecodeui.model.PermissionDecision
import com.uibuilder.claudecodeui.model.PermissionRequest
import com.uibuilder.claudecodeui.model.ToolResult
import com.uibuilder.claudecodeui.model.ToolStatus
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Component
import java.awt.FlowLayout
import java.awt.GridBagLayout
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
import javax.swing.SwingConstants

/** Scrollable conversation transcript. All methods must be called on the EDT. */
class ChatView(private val project: Project, parentDisposable: Disposable) : JPanel(CardLayout()) {
    private val files = FileReferenceResolver(project)
    private val renderer = MarkdownHtmlRenderer(files)
    private val linkHandler: (String) -> Boolean = { files.open(it) }

    private val content = ViewportWidthPanel(VerticalStackLayout(JBUI.scale(10))).apply {
        border = JBUI.Borders.empty(12, 12, 16, 12)
    }
    private val scroll = JBScrollPane(content).apply {
        border = JBUI.Borders.empty()
        horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        verticalScrollBar.unitIncrement = JBUI.scale(16)
    }
    private val working = WorkingIndicator()
    private val welcome = WelcomePanel(project.name)
    private val cards = HashMap<String, ToolCallCard>()
    private var currentText: MarkdownView? = null
    private var currentReasoning: ReasoningView? = null
    private var stickToBottom = true
    private var lastMaximum = 0

    val isEmpty: Boolean get() = content.componentCount <= 1

    init {
        content.add(working)
        working.isVisible = false
        add(welcome, WELCOME)
        add(scroll, CHAT)
        installAutoScroll()
        val connection = com.intellij.openapi.application.ApplicationManager.getApplication().messageBus.connect(parentDisposable)
        connection.subscribe(LafManagerListener.TOPIC, LafManagerListener { refreshTheme() })
        connection.subscribe(EditorColorsManager.TOPIC, EditorColorsListener { refreshTheme() })
        showCard()
    }

    fun addUserMessage(text: String, contextLabel: String?) {
        finishStreamingViews()
        currentText = null
        currentReasoning = null
        stickToBottom = true
        addBlock(UserMessageView(text, contextLabel))
    }

    fun beginResponse() {
        finishStreamingViews()
        currentText = null
        currentReasoning = null
    }

    fun appendReasoning(text: String) {
        val view = currentReasoning ?: ReasoningView().also {
            addBlock(it)
            currentReasoning = it
        }
        view.append(text)
    }

    fun appendText(text: String) {
        currentReasoning?.finish()
        val view = currentText ?: MarkdownView(project, renderer, linkHandler).also {
            addBlock(it)
            currentText = it
        }
        view.append(text)
    }

    fun startToolCall(id: String, name: String): ToolCallCard {
        cards[id]?.let { return it }
        finishStreamingViews()
        currentText = null
        val card = ToolCallCard(project, name)
        cards[id] = card
        addBlock(card)
        return card
    }

    fun prepareToolCall(id: String, name: String, label: String, target: String, fileChange: FileChangePreview?) {
        startToolCall(id, name).setPrepared(label, target, fileChange)
        relayout()
    }

    fun setToolStatus(id: String, status: ToolStatus, result: ToolResult?) {
        cards[id]?.setStatus(status, result)
        relayout()
    }

    fun appendToolOutput(id: String, chunk: String) {
        cards[id]?.appendOutput(chunk)
        relayout()
    }

    fun showPermission(request: PermissionRequest, onDecision: (PermissionDecision) -> Unit) {
        val card = cards[request.toolCallId] ?: startToolCall(request.toolCallId, "tool")
        card.showPermission(request, onDecision)
        stickToBottom = true
        relayout()
    }

    fun hidePermission(id: String) {
        cards[id]?.hidePermission()
        relayout()
    }

    fun addNotice(message: String, isError: Boolean) {
        finishStreamingViews()
        currentText = null
        addBlock(NoticeView(message, isError))
    }

    fun setWorking(active: Boolean) {
        if (active) working.start() else working.stop()
        if (!active) {
            finishStreamingViews()
            cards.values.filter { it.status == ToolStatus.PENDING || it.status == ToolStatus.RUNNING || it.status == ToolStatus.AWAITING_PERMISSION }
                .forEach { it.setStatus(ToolStatus.CANCELLED, null) }
        }
        relayout()
    }

    fun clear() {
        content.removeAll()
        content.add(working)
        working.stop()
        cards.clear()
        currentText = null
        currentReasoning = null
        stickToBottom = true
        showCard()
        relayout()
    }

    private fun finishStreamingViews() {
        currentText?.flush()
        currentReasoning?.finish()
    }

    private fun addBlock(component: Component) {
        content.add(component, content.componentCount - 1)
        showCard()
        relayout()
    }

    private fun relayout() {
        content.revalidate()
        content.repaint()
    }

    private fun showCard() {
        (layout as CardLayout).show(this, if (isEmpty) WELCOME else CHAT)
    }

    /** Follows new output while the user is at the bottom; stops following once they scroll up. */
    private fun installAutoScroll() {
        val model = scroll.verticalScrollBar.model
        model.addChangeListener {
            if (model.maximum != lastMaximum) {
                lastMaximum = model.maximum
                if (stickToBottom) model.value = model.maximum - model.extent
                return@addChangeListener
            }
            stickToBottom = model.value + model.extent >= model.maximum - JBUI.scale(24)
        }
    }

    private fun refreshTheme() {
        for (component in content.components) {
            when (component) {
                is MarkdownView -> component.refreshTheme()
                is UserMessageView -> component.refreshTheme()
                is ReasoningView -> component.refreshTheme()
                is ToolCallCard -> component.refreshTheme()
            }
        }
        welcome.refreshTheme()
        relayout()
    }

    companion object {
        private const val WELCOME = "welcome"
        private const val CHAT = "chat"
    }
}

/** Animated "Claude is working" line shown at the bottom of the transcript during a turn. */
private class WorkingIndicator : JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)) {
    private val label = JBLabel("", AnimatedIcon.Default.INSTANCE, SwingConstants.LEFT).apply { foreground = UiTheme.accent }
    private val hint = JBLabel("esc to interrupt").apply {
        font = UiTheme.smallFont
        foreground = UiTheme.mutedForeground
    }

    init {
        isOpaque = false
        add(label)
        add(hint)
    }

    fun start() {
        label.text = VERBS.random() + "…"
        isVisible = true
    }

    fun stop() {
        isVisible = false
    }

    companion object {
        private val VERBS = listOf("Thinking", "Working", "Pondering", "Crafting", "Reasoning", "Clauding", "Tinkering")
    }
}

private class WelcomePanel(projectName: String) : JPanel(GridBagLayout()) {
    private val title = JBLabel("✻  Claude Code").apply {
        font = JBFont.h2().asBold()
        foreground = UiTheme.accent
        horizontalAlignment = SwingConstants.CENTER
    }
    private val subtitle = JBLabel("Claude models via GitHub Copilot").apply {
        foreground = UiTheme.mutedForeground
        horizontalAlignment = SwingConstants.CENTER
    }
    private val tips = listOf(
        AllIcons.Actions.Lightning to "Ask Claude to explain, change or test code in $projectName",
        AllIcons.Actions.Attach to "The open file or selected code is attached as context",
        AllIcons.General.ShowWarning to "Claude asks before editing files or running commands",
    ).map { (icon, text) ->
        JBLabel(text, icon, SwingConstants.LEFT).apply { foreground = UiTheme.mutedForeground }
    }

    init {
        isOpaque = false
        val column = JPanel(VerticalLayout(JBUI.scale(8), SwingConstants.CENTER)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(16)
            add(title)
            add(subtitle)
            add(JPanel().apply { isOpaque = false; preferredSize = JBUI.size(1, 8) })
            val tipColumn = JPanel(VerticalLayout(JBUI.scale(6))).apply {
                isOpaque = false
                tips.forEach { add(it) }
            }
            add(tipColumn)
        }
        add(column)
    }

    fun refreshTheme() {
        subtitle.foreground = UiTheme.mutedForeground
        tips.forEach { it.foreground = UiTheme.mutedForeground }
    }
}
