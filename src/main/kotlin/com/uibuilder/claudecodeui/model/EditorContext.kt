package com.uibuilder.claudecodeui.model

/** Snapshot of the active editor, captured on the UI thread when a prompt is sent. */
data class EditorContext(
    /** Path relative to the project root (or absolute if outside it). */
    val displayPath: String,
    val languageId: String?,
    val selection: SelectionContext?,
    /** Full file text when small enough to attach, otherwise null. */
    val fileText: String?,
    val lineCount: Int,
) {
    data class SelectionContext(val text: String, val startLine: Int, val endLine: Int)

    val badgeLabel: String
        get() {
            val name = displayPath.substringAfterLast('/')
            return if (selection != null) {
                if (selection.startLine == selection.endLine) "$name:${selection.startLine}" else "$name:${selection.startLine}-${selection.endLine}"
            } else name
        }
}
