package com.uibuilder.claudecodeui.api

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.uibuilder.claudecodeui.model.ChatMessage
import com.uibuilder.claudecodeui.model.CopilotModel

/** A function tool exposed to the model; [parameters] is a JSON Schema object. */
data class ToolDefinition(
    val name: String,
    val description: String,
    val parameters: JsonObject,
)

/** Extended-thinking configuration applied when the selected model supports it. */
data class ThinkingConfig(val enabled: Boolean, val effort: String = "medium", val budgetTokens: Int = 8000)

data class ChatRequest(
    val model: CopilotModel,
    val messages: List<ChatMessage>,
    val tools: List<ToolDefinition>,
    val thinking: ThinkingConfig,
    /** True for follow-up requests inside an agent tool loop (reported as `X-Initiator: agent`). */
    val isAgentFollowUp: Boolean,
)

/** Serialises chat requests to the OpenAI-compatible JSON accepted by the Copilot API. */
object ChatRequestSerializer {
    private const val DEFAULT_MAX_TOKENS = 16_000
    private const val MAX_TOKENS_CAP = 32_000

    fun toJson(request: ChatRequest): JsonObject {
        val model = request.model
        val body = JsonObject()
        body.addProperty("model", model.id)
        body.addProperty("stream", true)
        body.add("messages", JsonArray().apply { request.messages.forEach { add(messageJson(it)) } })

        var maxTokens = if (model.maxOutputTokens > 0) minOf(model.maxOutputTokens, MAX_TOKENS_CAP) else DEFAULT_MAX_TOKENS
        if (request.thinking.enabled) {
            if (model.maxThinkingBudget != null) {
                val budget = request.thinking.budgetTokens
                    .coerceAtMost(model.maxThinkingBudget)
                    .coerceAtLeast(model.minThinkingBudget ?: 1024)
                body.addProperty("thinking_budget", budget)
                maxTokens = maxOf(maxTokens, budget + 4_000)
            } else if (model.reasoningEfforts.isNotEmpty()) {
                val effort = request.thinking.effort.takeIf { it in model.reasoningEfforts }
                    ?: "medium".takeIf { it in model.reasoningEfforts }
                    ?: model.reasoningEfforts.first()
                body.addProperty("reasoning_effort", effort)
            }
        }
        body.addProperty("max_tokens", maxTokens)

        if (request.tools.isNotEmpty() && model.supportsTools) {
            body.add("tools", JsonArray().apply { request.tools.forEach { add(toolJson(it)) } })
        }
        return body
    }

    fun messageJson(message: ChatMessage): JsonObject = JsonObject().apply {
        when (message) {
            is ChatMessage.System -> {
                addProperty("role", "system")
                addProperty("content", message.content)
            }
            is ChatMessage.User -> {
                addProperty("role", "user")
                addProperty("content", message.content)
            }
            is ChatMessage.Assistant -> {
                addProperty("role", "assistant")
                if (message.content.isEmpty() && message.toolCalls.isNotEmpty()) add("content", JsonNull.INSTANCE)
                else addProperty("content", message.content)
                if (message.toolCalls.isNotEmpty()) {
                    add("tool_calls", JsonArray().apply {
                        message.toolCalls.forEach { call ->
                            add(JsonObject().apply {
                                addProperty("id", call.id)
                                addProperty("type", "function")
                                add("function", JsonObject().apply {
                                    addProperty("name", call.name)
                                    addProperty("arguments", call.arguments)
                                })
                            })
                        }
                    })
                }
                if (message.reasoningOpaque != null) {
                    addProperty("reasoning_text", message.reasoning)
                    addProperty("reasoning_opaque", message.reasoningOpaque)
                }
            }
            is ChatMessage.Tool -> {
                addProperty("role", "tool")
                addProperty("tool_call_id", message.toolCallId)
                addProperty("content", message.content)
            }
        }
    }

    private fun toolJson(tool: ToolDefinition) = JsonObject().apply {
        addProperty("type", "function")
        add("function", JsonObject().apply {
            addProperty("name", tool.name)
            addProperty("description", tool.description)
            add("parameters", tool.parameters)
        })
    }
}
