package com.uibuilder.claudecodeui.ui

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.icons.AllIcons
import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.HTMLEditorKitBuilder
import com.intellij.util.ui.JBUI
import com.uibuilder.claudecodeui.agent.LineDiff
import com.uibuilder.claudecodeui.model.FileChangePreview
import com.uibuilder.claudecodeui.model.PermissionCategory
import com.uibuilder.claudecodeui.model.PermissionDecision
import com.uibuilder.claudecodeui.model.PermissionRequest
import com.uibuilder.claudecodeui.model.ToolResult
import com.uibuilder.claudecodeui.model.ToolStatus
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
import javax.swing.text.DefaultCaret
import javax.swing.text.html.StyleSheet

/** Compact, collapsible card for a single tool invocation. */
class ToolCallCard(private val project: Project, val toolName: String) : RoundedPanel(BorderLayout()) {
    private val chevron = JBLabel(AllIcons.General.ChevronRight)
    private val toolIcon = JBLabel(iconFor(toolName))
    private val labelText = JBLabel(displayNameFor(toolName)).apply { font = UiTheme.labelFont.deriveFont(java.awt.Font.BOLD) }
    // Shows the model-supplied command/path: never let Swing interpret it as HTML (which could load remote images).
    private val targetText = JBLabel("").apply { foreground = UiTheme.mutedForeground; putClientProperty("html.disable", true) }
    private val summaryText = JBLabel("").apply { font = UiTheme.smallFont; foreground = UiTheme.mutedForeground }
    private val statusIcon = JBLabel(AnimatedIcon.Default.INSTANCE)
    private val body = JPanel(VerticalStackLayout(JBUI.scale(6))).apply {
        isOpaque = false
        border = JBUI.Borders.empty(0, 10, 8, 10)
        isVisible = false
    }
    private var expanded = false
    private var outputArea: JBTextArea? = null
    private var commandShown = false
    private var permissionPanel: JComponent? = null
    private var diffPanel: DiffPreviewPanel? = null
    private var resultShown = false

    var status: ToolStatus = ToolStatus.PENDING
        private set

    init {
        val left = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(4), 0)).apply {
            isOpaque = false
            add(chevron); add(toolIcon); add(labelText)
        }
        val right = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(summaryText); add(statusIcon)
        }
        val header = JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(6, 6, 6, 10)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            add(left, BorderLayout.WEST)
            add(targetText, BorderLayout.CENTER)
            add(right, BorderLayout.EAST)
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) = setExpanded(!expanded)
            })
        }
        targetText.minimumSize = Dimension(0, 0)
        add(header, BorderLayout.NORTH)
        add(body, BorderLayout.CENTER)
        updateChevron()
    }

    fun setPrepared(label: String, target: String, fileChange: FileChangePreview?) {
        labelText.text = label
        targetText.text = target.replace('\n', ' ')
        targetText.toolTipText = literalTooltip(target)
        if (toolName == "run_command" && !commandShown) {
            commandShown = true
            body.add(monospaceLabel("$ $target"), 0)
            setExpanded(true)
        }
        if (fileChange != null) showDiff(fileChange)
    }

    fun setStatus(status: ToolStatus, result: ToolResult?) {
        this.status = status
        statusIcon.icon = when (status) {
            ToolStatus.PENDING, ToolStatus.RUNNING -> AnimatedIcon.Default.INSTANCE
            ToolStatus.AWAITING_PERMISSION -> AllIcons.General.ShowWarning
            ToolStatus.SUCCESS -> AllIcons.General.InspectionsOK
            ToolStatus.ERROR -> AllIcons.General.Error
            ToolStatus.DENIED -> AllIcons.Actions.Cancel
            ToolStatus.CANCELLED -> AllIcons.Actions.Suspend
        }
        statusIcon.toolTipText = status.name.lowercase().replace('_', ' ')
        if (status != ToolStatus.AWAITING_PERMISSION) hidePermission()
        result?.summary?.let { summaryText.text = it }
        if (result != null) {
            result.fileChange?.let { showDiff(it) }
            if (status == ToolStatus.ERROR || status == ToolStatus.SUCCESS) showResult(result)
            if (status == ToolStatus.ERROR && diffPanel == null) setExpanded(true)
        }
        revalidate()
        repaint()
    }

    fun appendOutput(chunk: String) {
        val area = ensureOutputArea()
        if (area.document.length < MAX_OUTPUT_CHARS) area.append(chunk)
        if (!expanded) setExpanded(true)
        revalidate()
    }

    fun showPermission(request: PermissionRequest, onDecision: (PermissionDecision) -> Unit) {
        hidePermission()
        val question = when (request.category) {
            PermissionCategory.EDIT -> if (request.fileChange?.isNewFile == true) "Allow Claude to create this file?" else "Allow Claude to make this edit?"
            PermissionCategory.EXECUTE -> "Allow Claude to run this command?"
        }
        var decided = false
        // The card can appear while the user is typing or clicking elsewhere; ignore activations until it has been visible briefly.
        val shownAt = System.currentTimeMillis()
        fun decide(decision: PermissionDecision) {
            if (decided || System.currentTimeMillis() - shownAt < PERMISSION_ARM_DELAY_MS) return
            decided = true
            hidePermission()
            onDecision(decision)
        }
        val allow = JButton("Allow").apply {
            putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, true)
            addActionListener { decide(PermissionDecision.ALLOW) }
        }
        val session = JButton("Allow ${request.category.displayName} for session").apply {
            addActionListener { decide(PermissionDecision.ALLOW_FOR_SESSION) }
        }
        val deny = JButton("Deny").apply { addActionListener { decide(PermissionDecision.DENY) } }
        val panel = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(JBLabel(question).apply { border = JBUI.Borders.emptyBottom(4) }, BorderLayout.NORTH)
            add(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
                isOpaque = false
                add(allow); add(javax.swing.Box.createHorizontalStrut(JBUI.scale(6)))
                add(session); add(javax.swing.Box.createHorizontalStrut(JBUI.scale(6)))
                add(deny)
            }, BorderLayout.CENTER)
        }
        permissionPanel = panel
        body.add(panel)
        setExpanded(true)
        revalidate()
        repaint()
    }

    fun hidePermission() {
        permissionPanel?.let { body.remove(it) }
        permissionPanel = null
    }

    fun refreshTheme() {
        diffPanel?.refreshTheme()
        targetText.foreground = UiTheme.mutedForeground
        summaryText.foreground = UiTheme.mutedForeground
        outputArea?.font = UiTheme.editorFont
    }

    private fun showDiff(change: FileChangePreview) {
        val existing = diffPanel
        if (existing != null) {
            existing.update(change)
        } else {
            val panel = DiffPreviewPanel(project, change)
            diffPanel = panel
            body.add(panel, if (permissionPanel != null) body.componentCount - 1 else body.componentCount)
            summaryText.text = LineDiff.stats(change.before, change.after).toString()
            setExpanded(true)
        }
    }

    private fun showResult(result: ToolResult) {
        if (resultShown || diffPanel != null) return
        resultShown = true
        if (toolName == "run_command") {
            if (outputArea == null && result.displayOutput.isNullOrEmpty()) ensureOutputArea().text = "(no output)"
            else if (outputArea == null) ensureOutputArea().text = result.displayOutput
            if (status == ToolStatus.SUCCESS && (outputArea?.lineCount ?: 0) > 12) setExpanded(false)
        } else {
            ensureOutputArea().text = result.content.take(MAX_OUTPUT_CHARS)
            outputArea?.caretPosition = 0
        }
    }

    private fun ensureOutputArea(): JBTextArea {
        outputArea?.let { return it }
        val area = JBTextArea().apply {
            isEditable = false
            isOpaque = false
            lineWrap = false
            font = UiTheme.editorFont
            foreground = UiTheme.foreground
            border = JBUI.Borders.empty(4, 6)
        }
        val scroll = object : JBScrollPane(area) {
            override fun getPreferredSize(): Dimension {
                val pref = super.getPreferredSize()
                return Dimension(pref.width, minOf(pref.height, JBUI.scale(MAX_OUTPUT_HEIGHT)))
            }
        }.apply {
            border = JBUI.Borders.customLine(UiTheme.subtleBorder, 1)
            isOpaque = false
            viewport.isOpaque = false
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED
        }
        outputArea = area
        body.add(scroll, if (permissionPanel != null) body.componentCount - 1 else body.componentCount)
        return area
    }

    private fun monospaceLabel(text: String) = JBTextArea(text).apply {
        isEditable = false
        isOpaque = false
        lineWrap = true
        font = UiTheme.editorFont
        border = JBUI.Borders.empty(2, 2)
    }

    private fun setExpanded(value: Boolean) {
        expanded = value && body.componentCount > 0
        body.isVisible = expanded
        updateChevron()
        revalidate()
        repaint()
    }

    private fun updateChevron() {
        chevron.icon = if (expanded) AllIcons.General.ChevronDown else AllIcons.General.ChevronRight
        chevron.isVisible = body.componentCount > 0
    }

    companion object {
        private const val MAX_OUTPUT_CHARS = 200_000
        private const val MAX_OUTPUT_HEIGHT = 220
        private const val PERMISSION_ARM_DELAY_MS = 400L

        fun iconFor(tool: String): Icon = when (tool) {
            "read_file" -> AllIcons.Actions.Preview
            "list_directory" -> AllIcons.Nodes.Folder
            "glob" -> AllIcons.Actions.ListFiles
            "grep" -> AllIcons.Actions.Search
            "edit_file" -> AllIcons.Actions.Edit
            "write_file" -> AllIcons.Actions.AddFile
            "run_command" -> AllIcons.Nodes.Console
            else -> AllIcons.General.Gear
        }

        fun displayNameFor(tool: String): String = when (tool) {
            "read_file" -> "Read"
            "list_directory" -> "List"
            "glob" -> "Glob"
            "grep" -> "Search"
            "edit_file" -> "Edit"
            "write_file" -> "Write"
            "run_command" -> "Run"
            else -> tool
        }
    }
}

/** Inline unified diff of a proposed file change, with a link to the IDE's full diff viewer. */
class DiffPreviewPanel(private val project: Project, private var change: FileChangePreview) : JPanel(BorderLayout()) {
    private val pane = JEditorPane().apply {
        isEditable = false
        isOpaque = false
        (caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
    }
    private val scroll = object : JBScrollPane(pane) {
        override fun getPreferredSize(): Dimension {
            val pref = super.getPreferredSize()
            return Dimension(pref.width, minOf(pref.height, JBUI.scale(MAX_HEIGHT)))
        }
    }.apply {
        border = JBUI.Borders.customLine(UiTheme.subtleBorder, 1)
        isOpaque = false
        viewport.isOpaque = false
    }

    init {
        isOpaque = false
        val openLink = ActionLink("Open in diff viewer") { openDiff() }.apply {
            icon = AllIcons.Actions.Diff
            font = UiTheme.smallFont
        }
        add(scroll, BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
            isOpaque = false
            border = JBUI.Borders.emptyTop(4)
            add(openLink)
        }, BorderLayout.SOUTH)
        render()
    }

    fun update(change: FileChangePreview) {
        if (change == this.change) return
        this.change = change
        render()
    }

    fun refreshTheme() = render()

    private fun render() {
        pane.editorKit = HTMLEditorKitBuilder().withStyleSheet(StyleSheet().apply {
            addRule(
                "body { margin: 0; } " +
                    "div { padding-left: 6px; padding-right: 6px; } " +
                    ".a { background-color: ${UiTheme.html(UiTheme.addedBackground)}; } " +
                    ".r { background-color: ${UiTheme.html(UiTheme.removedBackground)}; } " +
                    ".h { color: ${UiTheme.html(UiTheme.mutedForeground)}; }"
            )
        }).build()
        pane.putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, true)
        pane.font = UiTheme.editorFont
        pane.foreground = UiTheme.foreground
        val lines = LineDiff.unified(change.before, change.after)
        val html = StringBuilder("<html><body>")
        if (lines.isEmpty()) html.append("<div class='h'>No changes</div>")
        for (line in lines.take(MAX_LINES)) {
            val (cls, prefix) = when (line.kind) {
                LineDiff.Kind.HUNK -> "h" to ""
                LineDiff.Kind.ADDED -> "a" to "+ "
                LineDiff.Kind.REMOVED -> "r" to "- "
                LineDiff.Kind.CONTEXT -> "c" to "  "
            }
            html.append("<div class='").append(cls).append("'>").append(escapePreformatted(prefix + line.text)).append("</div>")
        }
        if (lines.size > MAX_LINES) html.append("<div class='h'>… ${lines.size - MAX_LINES} more lines — open the diff viewer to see all</div>")
        html.append("</body></html>")
        pane.text = html.toString()
        pane.caretPosition = 0
    }

    private fun openDiff() {
        val factory = DiffContentFactory.getInstance()
        val fileType = FileTypeManager.getInstance().getFileTypeByFileName(change.displayPath.substringAfterLast('/'))
        val request = SimpleDiffRequest(
            "Claude: ${change.displayPath}",
            factory.create(project, change.before, fileType),
            factory.create(project, change.after, fileType),
            if (change.isNewFile) "(new file)" else "Before",
            "After",
        )
        DiffManager.getInstance().showDiff(project, request)
    }

    companion object {
        private const val MAX_LINES = 400
        private const val MAX_HEIGHT = 320

        /** Swing's HTML renderer collapses whitespace, so spaces and tabs are made non-breaking. */
        fun escapePreformatted(text: String): String {
            val escaped = StringUtil.escapeXmlEntities(text.replace("\t", "    "))
            return if (escaped.isEmpty()) "&nbsp;" else escaped.replace(" ", "&nbsp;")
        }
    }
}
