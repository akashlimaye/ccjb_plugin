package com.uibuilder.claudecodeui.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.uibuilder.claudecodeui.model.CopilotModel
import com.uibuilder.claudecodeui.model.EditorContext
import com.uibuilder.claudecodeui.model.Usage
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.Icon
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.text.DefaultEditorKit

/** Multi-line prompt box with context chip, Send / Stop controls and a status line. */
class PromptInputPanel(
    parentDisposable: Disposable,
    private val onSend: (String) -> Unit,
    private val onStop: () -> Unit,
    private val onToggleContext: () -> Unit,
) : JPanel(BorderLayout()) {
    private var running = false
    private var focused = false

    private val textArea = JBTextArea().apply {
        lineWrap = true
        wrapStyleWord = true
        isOpaque = false
        border = JBUI.Borders.empty(2, 2)
        font = UiTheme.labelFont
        emptyText.text = "Ask Claude to edit, explain or run something…"
    }

    private val scroll = object : JBScrollPane(textArea) {
        override fun getPreferredSize(): Dimension {
            val lineHeight = textArea.getFontMetrics(textArea.font).height
            val insetsHeight = textArea.insets.top + textArea.insets.bottom
            val height = textArea.preferredSize.height.coerceIn(lineHeight * MIN_ROWS + insetsHeight, lineHeight * MAX_ROWS + insetsHeight)
            return Dimension(super.getPreferredSize().width, height)
        }
    }.apply {
        border = JBUI.Borders.empty()
        isOpaque = false
        viewport.isOpaque = false
        horizontalScrollBarPolicy = javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
    }

    private val contextChip = ContextChip { onToggleContext() }
    private val hintLabel = JBLabel(IDLE_HINT).apply {
        font = UiTheme.smallFont
        foreground = UiTheme.mutedForeground
    }
    private val usageLabel = JBLabel("").apply {
        font = UiTheme.smallFont
        foreground = UiTheme.mutedForeground
    }

    private val sendAction = object : DumbAwareAction("Send", "Send message (Enter)", AllIcons.General.ArrowUp) {
        override fun actionPerformed(e: AnActionEvent) = submit()
        override fun update(e: AnActionEvent) {
            e.presentation.isVisible = !running
            e.presentation.isEnabled = textArea.text.isNotBlank()
        }
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
    }

    private val stopAction = object : DumbAwareAction("Stop", "Stop generation (Esc)", AllIcons.Actions.Suspend) {
        override fun actionPerformed(e: AnActionEvent) = onStop()
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabledAndVisible = running
        }
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
    }

    private val toolbar: ActionToolbar = ActionManager.getInstance()
        .createActionToolbar("ClaudeCodeInput", DefaultActionGroup(sendAction, stopAction), true).apply {
            targetComponent = textArea
            component.isOpaque = false
            component.border = JBUI.Borders.empty()
        }

    private val box = object : RoundedPanel(BorderLayout(), { UiTheme.surface }, { if (focused) UiTheme.accent else UiTheme.border }) {}

    init {
        isOpaque = false
        border = JBUI.Borders.empty(4, 10, 8, 10)

        box.border = JBUI.Borders.empty(6, 10, 4, 6)
        box.add(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
            isOpaque = false
            border = JBUI.Borders.emptyBottom(4)
            add(contextChip)
        }, BorderLayout.NORTH)
        box.add(scroll, BorderLayout.CENTER)
        box.add(JPanel(BorderLayout()).apply {
            isOpaque = false
            add(hintLabel, BorderLayout.WEST)
            add(toolbar.component, BorderLayout.EAST)
        }, BorderLayout.SOUTH)
        add(box, BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0)).apply {
            isOpaque = false
            border = JBUI.Borders.emptyTop(3)
            add(usageLabel)
        }, BorderLayout.SOUTH)

        textArea.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = changed()
            override fun removeUpdate(e: DocumentEvent) = changed()
            override fun changedUpdate(e: DocumentEvent) = changed()
        })
        textArea.addFocusListener(object : FocusAdapter() {
            override fun focusGained(e: FocusEvent) { focused = true; box.repaint() }
            override fun focusLost(e: FocusEvent) { focused = false; box.repaint() }
        })
        textArea.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.SHIFT_DOWN_MASK), DefaultEditorKit.insertBreakAction)
        DumbAwareAction.create { submit() }
            .registerCustomShortcutSet(CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0)), textArea, parentDisposable)
    }

    val focusComponent: javax.swing.JComponent get() = textArea

    fun setRunning(value: Boolean) {
        running = value
        hintLabel.text = if (value) "Claude is working… Esc to stop" else IDLE_HINT
        toolbar.updateActionsAsync()
    }

    fun setContext(context: EditorContext?, icon: Icon?, enabled: Boolean) = contextChip.update(context, icon, enabled)

    fun setUsage(usage: Usage, model: CopilotModel) {
        val limit = model.maxPromptTokens
        usageLabel.text = if (limit > 0) "${formatTokens(usage.promptTokens)} / ${formatTokens(limit)} context" else "${formatTokens(usage.promptTokens)} tokens"
        usageLabel.toolTipText = "Prompt: ${usage.promptTokens} tokens (cached ${usage.cachedTokens}) · Output: ${usage.completionTokens} tokens"
    }

    fun clearUsage() {
        usageLabel.text = ""
    }

    fun focusInput() {
        textArea.requestFocusInWindow()
    }

    fun setText(text: String) {
        textArea.text = text
    }

    private fun submit() {
        if (running) return
        val text = textArea.text.trim()
        if (text.isEmpty()) return
        textArea.text = ""
        onSend(text)
    }

    private fun changed() {
        scroll.revalidate()
        revalidate()
        toolbar.updateActionsAsync()
    }

    private fun formatTokens(tokens: Int): String = if (tokens >= 1000) String.format("%.1fk", tokens / 1000.0) else tokens.toString()

    companion object {
        private const val MIN_ROWS = 2
        private const val MAX_ROWS = 10
        private const val IDLE_HINT = "Enter to send · Shift+Enter for newline"
    }
}

/** Shows which file/selection will be attached; clicking toggles attachment. */
private class ContextChip(private val onToggle: () -> Unit) : RoundedPanel(BorderLayout(), { UiTheme.inlineCodeBackground }, { null }, 8) {
    private val label = JBLabel().apply { font = UiTheme.smallFont }

    init {
        border = JBUI.Borders.empty(2, 6)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        add(label, BorderLayout.CENTER)
        isVisible = false
        val listener = object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) = onToggle()
        }
        addMouseListener(listener)
        label.addMouseListener(listener)
    }

    fun update(context: EditorContext?, icon: Icon?, enabled: Boolean) {
        if (context == null) {
            isVisible = false
            return
        }
        isVisible = true
        label.icon = icon ?: AllIcons.FileTypes.Text
        val text = context.badgeLabel
        label.text = if (enabled) text else "<html><s>${StringUtil.escapeXmlEntities(text)}</s></html>"
        label.foreground = if (enabled) UiTheme.foreground else UiTheme.mutedForeground
        label.toolTipText = buildString {
            append(context.displayPath)
            context.selection?.let { append(" (lines ${it.startLine}-${it.endLine} selected)") }
            append(if (enabled) " — attached to your next message. Click to exclude." else " — not attached. Click to include.")
        }
        revalidate()
        repaint()
    }
}
