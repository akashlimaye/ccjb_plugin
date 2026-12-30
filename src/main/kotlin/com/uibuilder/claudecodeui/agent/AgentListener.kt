package com.uibuilder.claudecodeui.agent

import com.uibuilder.claudecodeui.model.CopilotModel
import com.uibuilder.claudecodeui.model.FileChangePreview
import com.uibuilder.claudecodeui.model.PermissionDecision
import com.uibuilder.claudecodeui.model.PermissionRequest
import com.uibuilder.claudecodeui.model.ToolResult
import com.uibuilder.claudecodeui.model.ToolStatus
import com.uibuilder.claudecodeui.model.Usage

enum class TurnOutcome { COMPLETED, CANCELLED, FAILED }

/**
 * Receives agent progress. Callbacks are invoked from background threads in stream order;
 * implementations are responsible for marshalling to the UI thread.
 */
interface AgentListener {
    /** A new model request (one step of the agent loop) has started streaming. */
    fun onResponseStarted() {}
    fun onReasoningDelta(text: String) {}
    fun onTextDelta(text: String) {}

    /** The model began emitting a tool call; arguments are still streaming. */
    fun onToolCallStarted(id: String, name: String) {}
    fun onToolCallPrepared(id: String, name: String, label: String, target: String, fileChange: FileChangePreview?) {}
    fun onToolCallStatus(id: String, status: ToolStatus, result: ToolResult? = null) {}
    fun onToolOutput(id: String, chunk: String) {}

    /** Suspends until the user approves or denies the action. */
    suspend fun requestPermission(request: PermissionRequest): PermissionDecision

    fun onUsage(usage: Usage, model: CopilotModel) {}
    fun onError(message: String) {}
    fun onTurnFinished(outcome: TurnOutcome) {}
}
