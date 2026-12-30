package com.uibuilder.claudecodeui.ui

import com.intellij.ide.BrowserUtil
import com.intellij.util.ui.HTMLEditorKitBuilder
import com.intellij.util.ui.JBUI
import java.awt.Dimension
import java.awt.Rectangle
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.event.HyperlinkEvent
import javax.swing.text.DefaultCaret
import javax.swing.text.html.StyleSheet

/** Tooltip markup that always shows [text] literally, even if it looks like HTML. */
fun literalTooltip(text: String): String =
    "<html>" + com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(text).replace("\n", "<br>") + "</html>"

/**
 * Read-only, selectable HTML pane that wraps to its parent's width and reports a matching preferred height,
 * so it can live inside vertical layouts in a scroll pane.
 */
class WrappingHtmlPane(private val linkHandler: (String) -> Boolean = { false }) : JEditorPane() {
    init {
        isEditable = false
        isOpaque = false
        border = JBUI.Borders.empty()
        putClientProperty(HONOR_DISPLAY_PROPERTIES, true)
        (caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
        applyStyle()
        addHyperlinkListener { e ->
            if (e.eventType == HyperlinkEvent.EventType.ACTIVATED) {
                val target = e.description ?: e.url?.toString() ?: return@addHyperlinkListener
                if (!linkHandler(target) && isWebLink(target)) BrowserUtil.browse(target)
            }
        }
    }

    /** Model-written links must not open local files or apps (e.g. `file:///…/script.command`), only web pages. */
    private fun isWebLink(target: String): Boolean =
        listOf("https://", "http://", "mailto:").any { target.startsWith(it, ignoreCase = true) }

    fun applyStyle() {
        val styles = StyleSheet().apply { addRule(HtmlStyles.css()) }
        editorKit = HTMLEditorKitBuilder().withWordWrapViewFactory().withStyleSheet(styles).build()
        font = UiTheme.labelFont
        foreground = UiTheme.foreground
    }

    fun setHtmlBody(body: String) {
        val html = "<html><body>$body</body></html>"
        if (html != lastHtml) {
            lastHtml = html
            text = html
        }
    }

    private var lastHtml: String? = null

    fun refreshTheme() {
        val html = lastHtml
        applyStyle()
        lastHtml = null
        if (html != null) setHtmlBody(html.removePrefix("<html><body>").removeSuffix("</body></html>"))
    }

    override fun getPreferredSize(): Dimension {
        val available = parent?.let { it.width - it.insets.left - it.insets.right } ?: 0
        if (available > 0 && width != available) setSize(available, Short.MAX_VALUE.toInt())
        return super.getPreferredSize().also { if (available > 0) it.width = minOf(it.width, available) }
    }

    override fun getMinimumSize(): Dimension = Dimension(0, super.getMinimumSize().height)
}

/** Panel for scroll panes that always fits the viewport width, forcing text to wrap. */
open class ViewportWidthPanel(layout: java.awt.LayoutManager) : JPanel(layout), Scrollable {
    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int) = JBUI.scale(24)
    override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int) =
        if (orientation == SwingConstants.VERTICAL) visibleRect.height - JBUI.scale(24) else visibleRect.width
    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() = false
}

/**
 * Stacks visible children top-to-bottom in container order, each stretched to the container width at its
 * preferred height. Unlike the platform's VerticalLayout, it honours `add(component, index)`.
 */
class VerticalStackLayout(private val gap: Int) : java.awt.LayoutManager {
    override fun addLayoutComponent(name: String?, comp: java.awt.Component?) = Unit
    override fun removeLayoutComponent(comp: java.awt.Component?) = Unit

    override fun preferredLayoutSize(parent: java.awt.Container): Dimension = size(parent) { it.preferredSize }
    override fun minimumLayoutSize(parent: java.awt.Container): Dimension = size(parent) { it.minimumSize }

    override fun layoutContainer(parent: java.awt.Container) {
        val insets = parent.insets
        val width = (parent.width - insets.left - insets.right).coerceAtLeast(0)
        var y = insets.top
        for (child in parent.components) {
            if (!child.isVisible) continue
            child.setBounds(insets.left, y, width, 0)
            val height = child.preferredSize.height
            child.setBounds(insets.left, y, width, height)
            y += height + gap
        }
    }

    private inline fun size(parent: java.awt.Container, measure: (java.awt.Component) -> Dimension): Dimension {
        val insets = parent.insets
        var width = 0
        var height = 0
        var count = 0
        for (child in parent.components) {
            if (!child.isVisible) continue
            val d = measure(child)
            width = maxOf(width, d.width)
            height += d.height
            count++
        }
        if (count > 1) height += gap * (count - 1)
        return Dimension(width + insets.left + insets.right, height + insets.top + insets.bottom)
    }
}

object HtmlStyles {
    /** Body font comes from the component (HONOR_DISPLAY_PROPERTIES); Swing's CSS parser ignores quoted family names. */
    fun css(): String {
        val muted = UiTheme.html(UiTheme.mutedForeground)
        val link = UiTheme.html(UiTheme.linkForeground)
        val codeBg = UiTheme.html(UiTheme.inlineCodeBackground)
        val border = UiTheme.html(UiTheme.subtleBorder)
        val size = UiTheme.labelFont.size
        val mono = UiTheme.editorFont.family
        return """
            body { margin: 0; padding: 0; }
            p { margin-top: 0; margin-bottom: ${JBUI.scale(6)}px; }
            h1 { font-size: ${size + 5}pt; margin-top: ${JBUI.scale(8)}px; margin-bottom: ${JBUI.scale(4)}px; }
            h2 { font-size: ${size + 3}pt; margin-top: ${JBUI.scale(8)}px; margin-bottom: ${JBUI.scale(4)}px; }
            h3 { font-size: ${size + 1}pt; margin-top: ${JBUI.scale(6)}px; margin-bottom: ${JBUI.scale(3)}px; }
            h4, h5, h6 { margin-top: ${JBUI.scale(6)}px; margin-bottom: ${JBUI.scale(2)}px; }
            ul, ol { margin-top: 0; margin-bottom: ${JBUI.scale(6)}px; margin-left: ${JBUI.scale(18)}px; }
            li { margin-bottom: ${JBUI.scale(2)}px; }
            li p { margin-bottom: 0; }
            a { color: $link; text-decoration: none; }
            code { font-family: $mono; background-color: $codeBg; }
            pre { font-family: $mono; background-color: $codeBg; margin-top: 0; margin-bottom: ${JBUI.scale(6)}px; padding: ${JBUI.scale(6)}px; }
            blockquote { margin-left: ${JBUI.scale(4)}px; padding-left: ${JBUI.scale(8)}px; color: $muted; border-left: ${JBUI.scale(2)}px solid $border; }
            table { border-collapse: collapse; margin-bottom: ${JBUI.scale(6)}px; }
            th, td { border: 1px solid $border; padding: ${JBUI.scale(3)}px ${JBUI.scale(6)}px; }
            th { font-weight: bold; }
            .muted { color: $muted; }
        """.trimIndent()
    }
}
