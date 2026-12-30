package com.uibuilder.claudecodeui.ui

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Color
import java.awt.Font

/** Theme-derived colours and fonts. Values are read on every call so they follow LAF / scheme changes. */
object UiTheme {
    val accent: Color = JBColor(0xD97757, 0xD97757) // Claude's signature coral

    val border: Color get() = JBColor.namedColor("Borders.ContrastBorderColor", JBColor(0xD0D3D9, 0x43454A))
    val subtleBorder: Color get() = JBColor.namedColor("Borders.color", JBColor(0xE3E5E8, 0x393B40))
    val panelBackground: Color get() = UIUtil.getPanelBackground()
    val foreground: Color get() = UIUtil.getLabelForeground()
    val mutedForeground: Color get() = UIUtil.getContextHelpForeground()
    val linkForeground: Color get() = JBUI.CurrentTheme.Link.Foreground.ENABLED
    val errorForeground: Color get() = JBColor.namedColor("Label.errorForeground", JBColor(0xC7222D, 0xFF5261))
    val successForeground: Color get() = JBColor.namedColor("Label.successForeground", JBColor(0x208A3C, 0x5FB865))

    /** Slightly raised surface used for user prompts, cards and the input box. */
    val surface: Color
        get() = if (JBColor.isBright()) ColorUtil.darker(panelBackground, 1).let { blend(panelBackground, it, 0.6) }
        else ColorUtil.brighter(panelBackground, 1).let { blend(panelBackground, it, 0.6) }

    val codeBackground: Color
        get() = EditorColorsManager.getInstance().globalScheme.defaultBackground

    val inlineCodeBackground: Color
        get() = if (JBColor.isBright()) blend(panelBackground, Color.BLACK, 0.06) else blend(panelBackground, Color.WHITE, 0.08)

    val addedBackground: Color get() = JBColor(0xDAFBE1, 0x253B2C)

    val removedBackground: Color get() = JBColor(0xFFEBE9, 0x4A2C2C)

    val labelFont: Font get() = JBFont.label()
    val smallFont: Font get() = JBFont.small()

    val editorFont: Font
        get() {
            val scheme = EditorColorsManager.getInstance().globalScheme
            val font = scheme.getFont(EditorFontType.PLAIN)
            return font.deriveFont(JBFont.label().size2D.coerceAtLeast(font.size2D - 1f))
        }

    fun html(color: Color): String = "#" + ColorUtil.toHex(color)

    fun blend(a: Color, b: Color, ratio: Double): Color {
        val r = ratio.coerceIn(0.0, 1.0)
        return Color(
            (a.red * (1 - r) + b.red * r).toInt(),
            (a.green * (1 - r) + b.green * r).toInt(),
            (a.blue * (1 - r) + b.blue * r).toInt(),
        )
    }
}
