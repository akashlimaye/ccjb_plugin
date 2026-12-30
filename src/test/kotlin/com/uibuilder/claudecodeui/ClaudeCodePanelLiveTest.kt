package com.uibuilder.claudecodeui

import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import com.uibuilder.claudecodeui.settings.ClaudeCodeSettings
import com.uibuilder.claudecodeui.ui.ClaudeCodePanel
import java.awt.Component
import java.awt.Container
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.JButton

/**
 * Drives the complete tool-window panel against the real GitHub Copilot API: sign-in discovery, model loading,
 * a prompt that edits files and runs a command, approvals via the on-screen buttons, and a rendered snapshot.
 * Opt-in with CLAUDE_CODE_UI_LIVE_TEST=1.
 */
class ClaudeCodePanelLiveTest : BasePlatformTestCase() {

    fun testFullPanelConversation() {
        if (System.getenv("CLAUDE_CODE_UI_LIVE_TEST") != "1") return
        val base = Path.of(project.basePath!!)
        Files.createDirectories(base)
        VfsRootAccess.allowRootAccess(testRootDisposable, base.toString())
        Files.writeString(base.resolve("README.md"), "# Demo project\n\nA tiny demo used by the Claude Code UI live test.\n")
        ClaudeCodeSettings.getInstance().state.selectedModelId = System.getenv("CLAUDE_CODE_UI_LIVE_MODEL") ?: "claude-haiku-4.5"

        val panel = ClaudeCodePanel(project)
        Disposer.register(testRootDisposable, panel)
        panel.setSize(480, 1600)

        val header = UIUtil.findComponentOfType(panel, com.uibuilder.claudecodeui.ui.HeaderPanel::class.java)!!
        PlatformTestUtil.waitWithEventsDispatching("Claude models did not load", { header.selectedModel != null }, 60)
        println("Selected model: ${header.selectedModel?.id}")

        panel.sendPrompt(
            "Create notes/todo.md with a markdown checklist of exactly 3 short items, then run `cat notes/todo.md`. " +
                "Finally reply with a one-sentence summary and a tiny kotlin code block showing how to read the file."
        )
        val clicked = mutableListOf<String>()
        PlatformTestUtil.waitWithEventsDispatching("Agent turn did not finish", {
            UIUtil.uiTraverser(panel).filter(JButton::class.java).firstOrNull { it.isShowingInTree() && it.text.startsWith("Allow") }?.let {
                // Approve edits for the whole session, commands one at a time.
                val target = if (it.text == "Allow") {
                    UIUtil.uiTraverser(it.parent).filter(JButton::class.java).firstOrNull { b -> b.text.startsWith("Allow file edits") } ?: it
                } else it
                clicked += target.text
                target.doClick()
            }
            !panel.isRunning
        }, 240)
        println("Clicked: $clicked")
        assertTrue(Files.readString(base.resolve("notes/todo.md")).contains("- ["))
        assertTrue(clicked.isNotEmpty())

        repeat(10) { PlatformTestUtil.dispatchAllEventsInIdeEventQueue(); Thread.sleep(50) }
        val out = Path.of(System.getProperty("user.dir"), "build", "ui-snapshots").also { Files.createDirectories(it) }
        ImageIO.write(render(panel, 480, 1600), "png", out.resolve("panel-live.png").toFile())
    }

    private fun Component.isShowingInTree(): Boolean {
        var c: Component? = this
        while (c != null) {
            if (!c.isVisible) return false
            c = c.parent
        }
        return true
    }

    private fun render(component: Component, width: Int, height: Int): BufferedImage {
        component.setSize(width, height)
        repeat(3) { layoutTree(component) }
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        g.color = UIUtil.getPanelBackground()
        g.fillRect(0, 0, width, height)
        component.paint(g)
        g.dispose()
        return image
    }

    private fun layoutTree(component: Component) {
        component.doLayout()
        if (component is Container) component.components.forEach { layoutTree(it) }
    }
}
