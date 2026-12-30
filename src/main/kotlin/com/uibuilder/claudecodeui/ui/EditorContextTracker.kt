package com.uibuilder.claudecodeui.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Computable
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.SelectionEvent
import com.intellij.openapi.editor.event.SelectionListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.uibuilder.claudecodeui.model.EditorContext
import javax.swing.Icon
import javax.swing.Timer

/** Tracks the active editor file and selection so they can be attached to prompts. EDT only. */
class EditorContextTracker(private val project: Project, parent: Disposable, private val onChange: () -> Unit) {
    private val debounce = Timer(150) { onChange() }.apply { isRepeats = false }

    init {
        project.messageBus.connect(parent).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun selectionChanged(event: FileEditorManagerEvent) = debounce.restart()
                override fun fileClosed(source: FileEditorManager, file: VirtualFile) = debounce.restart()
                override fun fileOpened(source: FileEditorManager, file: VirtualFile) = debounce.restart()
            },
        )
        EditorFactory.getInstance().eventMulticaster.addSelectionListener(object : SelectionListener {
            override fun selectionChanged(e: SelectionEvent) {
                if (e.editor.project == project) debounce.restart()
            }
        }, parent)
    }

    fun currentFileIcon(): Icon? = currentFile()?.fileType?.icon

    fun snapshot(): EditorContext? {
        val editor = FileEditorManager.getInstance(project).selectedTextEditor ?: return null
        val file = FileDocumentManager.getInstance().getFile(editor.document) ?: return null
        if (!file.isInLocalFileSystem) return null
        return ApplicationManager.getApplication().runReadAction(Computable {
            val document = editor.document
            val basePath = project.basePath
            val displayPath = if (basePath != null && file.path.startsWith("$basePath/")) file.path.removePrefix("$basePath/") else file.path
            val selectionModel = editor.selectionModel
            val selectedText = selectionModel.selectedText
            val selection = if (selectionModel.hasSelection() && !selectedText.isNullOrBlank()) {
                val start = selectionModel.selectionStart
                var end = selectionModel.selectionEnd
                // A selection ending at column 0 doesn't include that line.
                if (end > start && end == document.getLineStartOffset(document.getLineNumber(end))) end--
                EditorContext.SelectionContext(
                    text = selectedText.take(MAX_SELECTION_CHARS),
                    startLine = document.getLineNumber(start) + 1,
                    endLine = document.getLineNumber(end) + 1,
                )
            } else null
            EditorContext(
                displayPath = displayPath,
                languageId = file.extension,
                selection = selection,
                fileText = if (document.textLength <= MAX_ATTACHED_FILE_CHARS) document.text else null,
                lineCount = document.lineCount,
            )
        })
    }

    private fun currentFile(): VirtualFile? =
        FileEditorManager.getInstance(project).selectedTextEditor?.let { FileDocumentManager.getInstance().getFile(it.document) }

    companion object {
        /** Files up to this size are attached in full; larger files are referenced by path only. */
        const val MAX_ATTACHED_FILE_CHARS = 20_000
        private const val MAX_SELECTION_CHARS = 50_000
    }
}
