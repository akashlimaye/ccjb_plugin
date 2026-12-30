package com.uibuilder.claudecodeui.model

/** A single function/tool invocation requested by the model. [arguments] is the raw JSON string. */
data class ToolCall(
    val id: String,
    val name: String,
    val arguments: String,
)

/** Conversation messages in OpenAI chat-completions shape, as accepted by the Copilot API. */
sealed interface ChatMessage {
    data class System(val content: String) : ChatMessage

    data class User(val content: String) : ChatMessage

    data class Assistant(
        val content: String,
        val toolCalls: List<ToolCall> = emptyList(),
        val reasoning: String = "",
        /** Opaque thinking signature that must be echoed back in multi-turn tool loops. */
        val reasoningOpaque: String? = null,
    ) : ChatMessage

    data class Tool(val toolCallId: String, val content: String) : ChatMessage
}

/** Token usage reported in the final chunk of a completion stream. */
data class Usage(
    val promptTokens: Int,
    val completionTokens: Int,
    val cachedTokens: Int = 0,
)

/** Low-level streaming events decoded from the Copilot SSE stream. */
sealed interface StreamEvent {
    data class TextDelta(val text: String) : StreamEvent
    data class ReasoningDelta(val text: String) : StreamEvent
    data class ReasoningSignature(val opaque: String) : StreamEvent

    /** A tool call started (first chunk carrying id + name), keyed by the stream's block [index]. */
    data class ToolCallStart(val index: Int, val id: String, val name: String) : StreamEvent
    data class ToolCallArgumentsDelta(val index: Int, val fragment: String) : StreamEvent
    data class Finished(val reason: String?, val usage: Usage?) : StreamEvent
}

/** A fully-accumulated assistant turn produced by one streaming request. */
data class CompletionResult(
    val message: ChatMessage.Assistant,
    val finishReason: String?,
    val usage: Usage?,
)

/** A chat model exposed through GitHub Copilot. */
data class CopilotModel(
    val id: String,
    val name: String,
    val vendor: String,
    val maxOutputTokens: Int,
    val maxPromptTokens: Int,
    val supportsTools: Boolean,
    val supportsVision: Boolean,
    val preview: Boolean,
    /** Present when the model accepts an explicit `thinking_budget`. */
    val maxThinkingBudget: Int?,
    val minThinkingBudget: Int?,
    /** Present when the model accepts `reasoning_effort` (adaptive thinking). */
    val reasoningEfforts: List<String>,
) {
    val isClaude: Boolean get() = vendor.equals("Anthropic", ignoreCase = true) || id.contains("claude", ignoreCase = true)
    val supportsThinking: Boolean get() = maxThinkingBudget != null || reasoningEfforts.isNotEmpty()

    override fun toString(): String = name
}
