package com.uibuilder.claudecodeui.ui

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleListCellRenderer
import javax.swing.JList
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.uibuilder.claudecodeui.model.AuthState
import com.uibuilder.claudecodeui.model.CopilotModel
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.datatransfer.StringSelection
import javax.swing.DefaultComboBoxModel
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JPanel

/** Top bar: Copilot connection status and the Claude model selector. */
class HeaderPanel(private val onModelSelected: (CopilotModel) -> Unit) : JPanel(BorderLayout()) {
    private val statusLabel = JBLabel("Connecting…", DotIcon { JBColor.GRAY }, JBLabel.LEFT).apply {
        font = UiTheme.smallFont
        foreground = UiTheme.mutedForeground
    }
    private val modelModel = DefaultComboBoxModel<CopilotModel>()
    private var placeholder = "Loading models…"
    private val modelCombo = ComboBox(modelModel).apply {
        renderer = object : SimpleListCellRenderer<CopilotModel>() {
            override fun customize(list: JList<out CopilotModel>, model: CopilotModel?, index: Int, selected: Boolean, hasFocus: Boolean) {
                text = when {
                    model == null -> placeholder
                    model.preview -> "${model.name} (Preview)"
                    else -> model.name
                }
            }
        }
        isEnabled = false
        toolTipText = "Claude model (via GitHub Copilot)"
    }
    private var suppressEvents = false

    val selectedModel: CopilotModel? get() = modelCombo.selectedItem as? CopilotModel

    init {
        isOpaque = false
        border = JBUI.Borders.compound(
            JBUI.Borders.customLineBottom(UiTheme.subtleBorder),
            JBUI.Borders.empty(4, 10, 4, 6),
        )
        add(statusLabel, BorderLayout.CENTER)
        add(modelCombo, BorderLayout.EAST)
        modelCombo.addActionListener {
            if (!suppressEvents) selectedModel?.let(onModelSelected)
        }
    }

    fun setAuthState(state: AuthState) {
        val (text, color) = when (state) {
            AuthState.Unknown, AuthState.Checking -> "Connecting to GitHub Copilot…" to JBColor.GRAY
            is AuthState.SignedIn -> buildString {
                append("Copilot")
                state.login?.let { append(" · ").append(it) }
            } to UiTheme.successForeground
            is AuthState.AwaitingDeviceCode -> "Waiting for GitHub sign-in…" to JBColor.ORANGE
            is AuthState.SignedOut -> "Not signed in" to JBColor.GRAY
            is AuthState.Error -> "Copilot unavailable" to UiTheme.errorForeground
        }
        statusLabel.text = text
        statusLabel.icon = DotIcon { color }
        statusLabel.toolTipText = when (state) {
            is AuthState.SignedIn -> "Signed in via ${state.source.displayName}" + (state.sku?.let { " ($it)" } ?: "")
            is AuthState.Error -> state.message
            is AuthState.SignedOut -> state.reason
            else -> null
        }
    }

    fun setModels(models: List<CopilotModel>, selectedId: String?) {
        suppressEvents = true
        try {
            modelModel.removeAllElements()
            models.forEach { modelModel.addElement(it) }
            val selected = models.firstOrNull { it.id == selectedId } ?: com.uibuilder.claudecodeui.api.ModelCatalog.defaultModel(models)
            modelModel.selectedItem = selected
            modelCombo.isEnabled = models.isNotEmpty()
            placeholder = "No Claude models"
        } finally {
            suppressEvents = false
        }
    }

    fun setModelsLoading() {
        suppressEvents = true
        placeholder = "Loading models…"
        modelModel.removeAllElements()
        modelCombo.isEnabled = false
        suppressEvents = false
    }

    fun refreshTheme() {
        statusLabel.foreground = UiTheme.mutedForeground
        border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(UiTheme.subtleBorder), JBUI.Borders.empty(4, 10, 4, 6))
    }
}

/** Banner shown above the conversation while not signed in, signing in, or when Copilot is unavailable. */
class AuthBanner(
    private val onSignIn: () -> Unit,
    private val onCancelSignIn: () -> Unit,
    private val onRetry: () -> Unit,
) : RoundedPanel(BorderLayout()) {
    private val message = WrappingHtmlPane()
    private val actions = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { isOpaque = false }

    init {
        border = JBUI.Borders.empty(10, 12)
        add(message, BorderLayout.CENTER)
        add(actions, BorderLayout.SOUTH)
        isVisible = false
    }

    fun setAuthState(state: AuthState) {
        actions.removeAll()
        isVisible = true
        when (state) {
            is AuthState.SignedIn -> isVisible = false
            AuthState.Unknown, AuthState.Checking -> {
                message.setHtmlBody("Looking for your GitHub Copilot sign-in…")
                actions.add(JBLabel(AnimatedIcon.Default.INSTANCE))
            }
            is AuthState.SignedOut -> {
                message.setHtmlBody(
                    "<b>Sign in to GitHub Copilot</b><br>" + escape(state.reason ?: "Claude Code uses your GitHub Copilot subscription.") +
                        "<br><span class='muted'>If you're signed in to the GitHub Copilot plugin, that sign-in is reused automatically.</span>"
                )
                actions.add(primaryButton("Sign in with GitHub", onSignIn))
                actions.add(spacer())
                actions.add(ActionLink("Retry") { onRetry() })
            }
            is AuthState.AwaitingDeviceCode -> {
                val prompt = state.prompt
                message.setHtmlBody(
                    "Enter this code on GitHub to authorise Claude Code:<br>" +
                        "<span style='font-size: 150%'><b>${escape(prompt.userCode)}</b></span><br>" +
                        "<span class='muted'>${escape(prompt.verificationUri)}</span>"
                )
                actions.add(primaryButton("Copy Code and Open GitHub") {
                    CopyPasteManager.getInstance().setContents(StringSelection(prompt.userCode))
                    BrowserUtil.browse(prompt.verificationUri)
                })
                actions.add(spacer())
                actions.add(ActionLink("Cancel") { onCancelSignIn() })
            }
            is AuthState.Error -> {
                message.setHtmlBody("<b>Couldn't connect to GitHub Copilot</b><br>${escape(state.message)}")
                actions.add(primaryButton("Retry", onRetry))
                actions.add(spacer())
                actions.add(ActionLink("Sign in with GitHub") { onSignIn() })
            }
        }
        revalidate()
        repaint()
    }

    fun refreshTheme() = message.refreshTheme()

    private fun primaryButton(text: String, action: () -> Unit) = JButton(text).apply {
        putClientProperty(com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI.DEFAULT_STYLE_KEY, true)
        addActionListener { action() }
    }

    private fun spacer() = javax.swing.Box.createHorizontalStrut(JBUI.scale(10))

    private fun escape(text: String) = com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(text)
}

/** Small filled circle used as a connection-status indicator. */
private class DotIcon(private val color: () -> Color) : Icon {
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = color()
            val size = JBUI.scale(7)
            g2.fillOval(x + (iconWidth - size) / 2, y + (iconHeight - size) / 2, size, size)
        } finally {
            g2.dispose()
        }
    }

    override fun getIconWidth() = JBUI.scale(10)
    override fun getIconHeight() = JBUI.scale(10)
}
