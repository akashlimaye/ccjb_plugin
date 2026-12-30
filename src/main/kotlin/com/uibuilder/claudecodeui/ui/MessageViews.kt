package com.uibuilder.claudecodeui.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.HTMLEditorKitBuilder
import com.intellij.util.ui.JBUI
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.LayoutManager
import java.awt.RenderingHints
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseWheelEvent
import java.awt.geom.RoundRectangle2D
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.text.DefaultCaret
import javax.swing.text.html.StyleSheet

/** Panel with a rounded, theme-aware background and border. Colours are suppliers so they follow theme changes. */
open class RoundedPanel(
    layout: LayoutManager,
    private val background: () -> Color? = { UiTheme.surface },
    private val borderColor: () -> Color? = { UiTheme.subtleBorder },
    private val arc: Int = 10,
) : JPanel(layout) {
    init {
        isOpaque = false
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val a = JBUI.scale(arc).toFloat()
            val shape = RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, a, a)
            background()?.let { g2.color = it; g2.fill(shape) }
            borderColor()?.let { g2.color = it; g2.stroke = BasicStroke(1f); g2.draw(shape) }
        } finally {
            g2.dispose()
        }
        super.paintComponent(g)
    }
}

/** A fenced code block: language label, Copy button and a horizontally scrollable, highlighted body. */
class CodeBlockView(private val project: Project) : RoundedPanel(BorderLayout(), { UiTheme.codeBackground }) {
    private var language = ""
    private var code = ""
    private var highlighted = false
    private val languageLabel = JBLabel().apply {
        font = UiTheme.smallFont
        foreground = UiTheme.mutedForeground
        putClientProperty("html.disable", true)
    }
    private val copyLink = ActionLink("Copy") { copy() }.apply {
        icon = AllIcons.Actions.Copy
        font = UiTheme.smallFont
        autoHideOnDisable = false
    }
    private val codePane = JEditorPane().apply {
        isEditable = false
        isOpaque = false
        border = JBUI.Borders.empty(2, 10, 8, 10)
        (caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
        applyKit()
    }
    private val scroll = object : JBScrollPane(codePane, VERTICAL_SCROLLBAR_NEVER, HORIZONTAL_SCROLLBAR_AS_NEEDED) {
        override fun getPreferredSize(): Dimension {
            val view = codePane.preferredSize
            val needsHorizontal = width > 0 && view.width > viewport.width
            val extra = if (needsHorizontal) horizontalScrollBar.preferredSize.height else 0
            return Dimension(view.width, view.height + extra + insets.top + insets.bottom)
        }

        override fun getMinimumSize(): Dimension = Dimension(0, preferredSize.height)
    }.apply {
        border = JBUI.Borders.empty()
        isOpaque = false
        viewport.isOpaque = false
        forwardVerticalWheel(this)
    }

    init {
        val header = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(4, 10, 0, 8)
            add(languageLabel, BorderLayout.WEST)
            add(copyLink, BorderLayout.EAST)
        }
        add(header, BorderLayout.NORTH)
        add(scroll, BorderLayout.CENTER)
    }

    /** [highlight] is false while the block is still streaming: re-lexing it on every tick would stall the EDT. */
    fun update(language: String, code: String, highlight: Boolean = true) {
        if (language == this.language && code == this.code && highlight == this.highlighted) return
        this.language = language
        this.code = code
        this.highlighted = highlight
        languageLabel.text = language.ifBlank { "code" }
        render()
    }

    fun refreshTheme() {
        codePane.applyKit()
        render()
    }

    private fun render() {
        val html = if (highlighted) CodeHighlighter.highlight(project, language, code)
        else com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(code)
        codePane.text = "<html><body><pre>$html</pre></body></html>"
        revalidate()
        repaint()
    }

    private fun JEditorPane.applyKit() {
        val css = StyleSheet().apply {
            addRule("body { margin: 0; } pre { margin: 0; font-family: ${UiTheme.editorFont.family}; }")
        }
        editorKit = HTMLEditorKitBuilder().withStyleSheet(css).build()
        putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, true)
        font = UiTheme.editorFont
        foreground = UiTheme.foreground
    }

    private fun copy() {
        CopyPasteManager.getInstance().setContents(StringSelection(code))
        copyLink.text = "Copied"
        copyLink.icon = AllIcons.Actions.Checked
        Timer(1500) {
            copyLink.text = "Copy"
            copyLink.icon = AllIcons.Actions.Copy
        }.apply { isRepeats = false }.start()
    }
}

/**
 * Lets a nested horizontal scroll pane keep horizontal (shift/trackpad) scrolling while passing vertical
 * wheel scrolling to the enclosing chat scroll pane.
 */
fun forwardVerticalWheel(scroll: JScrollPane) {
    scroll.isWheelScrollingEnabled = false
    scroll.addMouseWheelListener { e: MouseWheelEvent ->
        if (e.isShiftDown) {
            val bar = scroll.horizontalScrollBar
            bar.value += e.unitsToScroll * bar.unitIncrement.coerceAtLeast(JBUI.scale(8))
        } else {
            val outer = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, scroll) ?: return@addMouseWheelListener
            outer.dispatchEvent(SwingUtilities.convertMouseEvent(scroll, e, outer))
        }
    }
}

/** Assistant markdown that re-renders incrementally while streaming. */
class MarkdownView(
    private val project: Project,
    private val renderer: MarkdownHtmlRenderer,
    private val linkHandler: (String) -> Boolean,
) : JPanel(VerticalStackLayout(JBUI.scale(6))) {
    private val buffer = StringBuilder()
    private val renderedText = HashMap<Int, String>()
    private val timer = Timer(RENDER_DELAY_MS) { render() }.apply { isRepeats = false }

    init {
        isOpaque = false
    }

    val markdown: String get() = buffer.toString()

    fun append(text: String) {
        buffer.append(text)
        if (!timer.isRunning) {
            // Each render re-parses the whole message, so back off as it grows.
            timer.initialDelay = (RENDER_DELAY_MS + buffer.length / 500).coerceAtMost(MAX_RENDER_DELAY_MS)
            timer.start()
        }
    }

    fun flush() {
        timer.stop()
        render(final = true)
    }

    fun refreshTheme() {
        renderedText.clear()
        components.forEach {
            when (it) {
                is WrappingHtmlPane -> it.applyStyle()
                is CodeBlockView -> it.refreshTheme()
            }
        }
        render()
    }

    private fun render(final: Boolean = false) {
        val segments = MarkdownSegments.split(buffer.toString())
        segments.forEachIndexed { index, segment ->
            val existing = if (index < componentCount) getComponent(index) else null
            when (segment) {
                is MarkdownSegments.Segment.Text -> {
                    val pane = existing as? WrappingHtmlPane ?: replaceAt(index, WrappingHtmlPane(linkHandler))
                    if (renderedText[index] != segment.markdown) {
                        renderedText[index] = segment.markdown
                        pane.setHtmlBody(renderer.toHtml(segment.markdown))
                    }
                }
                is MarkdownSegments.Segment.Code -> {
                    val view = existing as? CodeBlockView ?: replaceAt(index, CodeBlockView(project))
                    renderedText.remove(index)
                    view.update(segment.language, segment.code, highlight = segment.closed || final)
                }
            }
        }
        while (componentCount > segments.size) remove(componentCount - 1)
        revalidate()
        repaint()
    }

    private fun <T : java.awt.Component> replaceAt(index: Int, component: T): T {
        if (index < componentCount) remove(index)
        add(component, index)
        renderedText.remove(index)
        return component
    }

    companion object {
        private const val RENDER_DELAY_MS = 40
        private const val MAX_RENDER_DELAY_MS = 250
    }
}

/** The user's prompt, shown in a rounded bubble with an optional attached-context chip. */
class UserMessageView(text: String, contextLabel: String?) : RoundedPanel(BorderLayout()) {
    private val pane = WrappingHtmlPane()

    init {
        border = JBUI.Borders.empty(8, 12)
        pane.setHtmlBody(StringUtil.escapeAndBreak(text))
        add(pane, BorderLayout.CENTER)
        if (contextLabel != null) {
            add(JBLabel(contextLabel, AllIcons.Actions.Attach, JBLabel.LEFT).apply {
                font = UiTheme.smallFont
                foreground = UiTheme.mutedForeground
                border = JBUI.Borders.emptyTop(4)
            }, BorderLayout.SOUTH)
        }
    }

    fun refreshTheme() = pane.refreshTheme()

    private object StringUtil {
        fun escapeAndBreak(text: String) =
            com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(text.trim()).replace("\n", "<br>")
    }
}

/** Collapsible "Thinking" section showing the model's streamed reasoning. */
class ReasoningView : JPanel(BorderLayout()) {
    private val buffer = StringBuilder()
    private val started = System.currentTimeMillis()
    private var expanded = false
    private var finished = false
    private val header = ActionLink("Thinking…") { toggle() }.apply {
        font = UiTheme.smallFont
        setIcon(AllIcons.General.ChevronRight, false)
        foreground = UiTheme.mutedForeground
    }
    private val body = WrappingHtmlPane().apply {
        border = JBUI.Borders.empty(4, 14, 0, 0)
        isVisible = false
    }
    private val timer = Timer(80) { renderBody() }.apply { isRepeats = false }

    init {
        isOpaque = false
        add(JPanel(BorderLayout()).apply { isOpaque = false; add(header, BorderLayout.WEST) }, BorderLayout.NORTH)
        add(body, BorderLayout.CENTER)
    }

    fun append(text: String) {
        buffer.append(text)
        if (expanded && !timer.isRunning) timer.start()
    }

    fun finish() {
        if (finished) return
        finished = true
        val seconds = ((System.currentTimeMillis() - started) / 1000).coerceAtLeast(1)
        header.text = "Thought for ${seconds}s"
        renderBody()
    }

    fun refreshTheme() = body.refreshTheme()

    private fun toggle() {
        expanded = !expanded
        header.setIcon(if (expanded) AllIcons.General.ChevronDown else AllIcons.General.ChevronRight, false)
        body.isVisible = expanded
        renderBody()
    }

    private fun renderBody() {
        if (!expanded) return
        val escaped = com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(buffer.toString().trim()).replace("\n", "<br>")
        body.setHtmlBody("<span class='muted'><i>$escaped</i></span>")
        revalidate()
        repaint()
    }
}

/** An inline info / error line in the conversation. */
class NoticeView(message: String, isError: Boolean) : JPanel(BorderLayout()) {
    private val pane = WrappingHtmlPane()

    init {
        isOpaque = false
        val icon = JBLabel(if (isError) AllIcons.General.Error else AllIcons.General.Information).apply {
            border = JBUI.Borders.emptyRight(6)
            verticalAlignment = JBLabel.TOP
        }
        val color = if (isError) UiTheme.errorForeground else UiTheme.mutedForeground
        pane.setHtmlBody(
            "<span style='color:${UiTheme.html(color)}'>" +
                com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(message).replace("\n", "<br>") + "</span>"
        )
        add(icon, BorderLayout.WEST)
        add(pane, BorderLayout.CENTER)
    }
}
