package com.uibuilder.claudecodeui

import com.intellij.ide.ui.laf.darcula.DarculaLaf
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.JBColor
import javax.swing.UIManager
import com.uibuilder.claudecodeui.model.FileChangePreview
import com.uibuilder.claudecodeui.model.PermissionCategory
import com.uibuilder.claudecodeui.model.PermissionRequest
import com.uibuilder.claudecodeui.model.ToolResult
import com.uibuilder.claudecodeui.model.ToolStatus
import com.uibuilder.claudecodeui.ui.ChatView
import java.awt.Component
import java.awt.Container
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

/** Renders a scripted conversation headlessly; writes PNGs to build/ui-snapshots for visual review. */
class ChatViewRenderTest : BasePlatformTestCase() {

    fun testRendersAScriptedConversation() {
        snapshot("chat-view.png")
    }

    fun testRendersInDarkTheme() {
        val previousLaf = UIManager.getLookAndFeel()
        val colors = EditorColorsManager.getInstance()
        val previousScheme = colors.globalScheme
        try {
            JBColor.setDark(true)
            UIManager.setLookAndFeel(DarculaLaf())
            colors.getScheme("Darcula")?.let { colors.setGlobalScheme(it) }
            snapshot("chat-view-dark.png")
        } finally {
            JBColor.setDark(false)
            UIManager.setLookAndFeel(previousLaf)
            colors.setGlobalScheme(previousScheme)
        }
    }

    private fun snapshot(fileName: String) {
        val chat = ChatView(project, testRootDisposable)
        chat.addUserMessage("Add a greet function to Hello.kt and run the tests", "Hello.kt:1-3")
        chat.beginResponse()
        chat.appendReasoning("The user wants a greet function. I should read the file first.")
        chat.appendText("I'll look at the file first.")
        chat.startToolCall("t1", "read_file")
        chat.prepareToolCall("t1", "read_file", "Read", "src/Hello.kt", null)
        chat.setToolStatus("t1", ToolStatus.SUCCESS, ToolResult("     1\tfun main() {}", summary = "3 lines"))
        chat.beginResponse()
        val change = FileChangePreview(
            "/p/src/Hello.kt", "src/Hello.kt",
            "fun main() {\n    println(\"hi\")\n}\n",
            "fun greet(name: String) = \"Hello, \$name!\"\n\nfun main() {\n    println(greet(\"world\"))\n}\n",
            isNewFile = false,
        )
        chat.startToolCall("t2", "edit_file")
        chat.prepareToolCall("t2", "edit_file", "Edit", "src/Hello.kt", change)
        chat.setToolStatus("t2", ToolStatus.AWAITING_PERMISSION, null)
        chat.showPermission(PermissionRequest("t2", PermissionCategory.EDIT, "Edit src/Hello.kt", null, change)) {}
        chat.startToolCall("t3", "run_command")
        chat.prepareToolCall("t3", "run_command", "Run", "./gradlew test --console=plain", null)
        chat.appendToolOutput("t3", "> Task :compileKotlin\n> Task :test\n\nBUILD SUCCESSFUL in 4s\n")
        chat.setToolStatus("t3", ToolStatus.SUCCESS, ToolResult("Exit code: 0", summary = "exit 0"))
        chat.beginResponse()
        chat.appendText(
            "Done! I added `greet` in `src/Hello.kt:1`:\n\n```kotlin\nfun greet(name: String) = \"Hello, \$name!\"\n```\n\n" +
                "## Summary\n- **Added** a greeting helper\n- Updated `main` to use it\n\n| Step | Result |\n|---|---|\n| Tests | ✅ passed |\n"
        )
        chat.beginResponse()
        chat.addNotice("Copilot request failed: HTTP 429: rate limited", isError = true)
        chat.setWorking(true)

        val image = render(chat, 480, 1700)
        val out = Path.of(System.getProperty("user.dir"), "build", "ui-snapshots").also { Files.createDirectories(it) }
        ImageIO.write(image, "png", out.resolve(fileName).toFile())
        assertTrue(chat.componentCount > 0)
    }

    private fun render(component: Component, width: Int, height: Int): BufferedImage {
        component.setSize(width, height)
        repeat(3) { layoutTree(component) }
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        g.color = com.intellij.util.ui.UIUtil.getPanelBackground()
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
