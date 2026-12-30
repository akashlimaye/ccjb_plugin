package com.uibuilder.claudecodeui.model

/** Permission categories; "Allow for Session" is granted per category. */
enum class PermissionCategory(val displayName: String) {
    EDIT("file edits"),
    EXECUTE("terminal commands"),
}

enum class PermissionDecision { ALLOW, DENY, ALLOW_FOR_SESSION }

/** A proposed file change, used for inline diff previews and the IDE diff viewer. */
data class FileChangePreview(
    val path: String,
    val displayPath: String,
    val before: String,
    val after: String,
    val isNewFile: Boolean,
)

/** Data the UI needs to ask the user for approval. */
data class PermissionRequest(
    val toolCallId: String,
    val category: PermissionCategory,
    val title: String,
    val detail: String?,
    val fileChange: FileChangePreview? = null,
)

enum class ToolStatus { PENDING, AWAITING_PERMISSION, RUNNING, SUCCESS, ERROR, DENIED, CANCELLED }

/** Result of executing a workspace tool. [content] is what is sent back to the model. */
data class ToolResult(
    val content: String,
    val isError: Boolean = false,
    /** Short human-readable summary for the tool card header, e.g. "42 lines". */
    val summary: String? = null,
    /** Optional richer output for the UI (e.g. full command output) when it differs from [content]. */
    val displayOutput: String? = null,
    val fileChange: FileChangePreview? = null,
) {
    companion object {
        fun error(message: String) = ToolResult(content = "Error: $message", isError = true, summary = message)
    }
}
