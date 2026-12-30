package com.uibuilder.claudecodeui.api

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.uibuilder.claudecodeui.model.ChatMessage
import com.uibuilder.claudecodeui.model.CompletionResult
import com.uibuilder.claudecodeui.model.StreamEvent
import com.uibuilder.claudecodeui.model.ToolCall
import com.uibuilder.claudecodeui.model.Usage

/** Decodes the `data:` payloads of a Copilot chat-completions SSE stream into [StreamEvent]s. */
object CopilotStreamDecoder {
    const val DONE = "[DONE]"

    /** Returns the payload of an SSE `data:` line, or null for comments, blank lines and other fields. */
    fun dataPayload(line: String): String? {
        if (!line.startsWith("data:")) return null
        return line.substring(5).trim().ifEmpty { null }
    }

    fun decode(data: String): List<StreamEvent> {
        val root = JsonParser.parseString(data)
        if (!root.isJsonObject) return emptyList()
        val obj = root.asJsonObject
        obj.obj("error")?.let { throw CopilotApiException(0, it.str("message") ?: it.toString()) }

        val events = mutableListOf<StreamEvent>()
        var finishReason: String? = null
        obj.array("choices")?.forEach { element ->
            val choice = element.asObjectOrNull() ?: return@forEach
            choice.obj("delta")?.let { delta ->
                delta.str("reasoning_text")?.takeIf { it.isNotEmpty() }?.let { events += StreamEvent.ReasoningDelta(it) }
                delta.str("reasoning_opaque")?.takeIf { it.isNotEmpty() }?.let { events += StreamEvent.ReasoningSignature(it) }
                delta.str("content")?.takeIf { it.isNotEmpty() }?.let { events += StreamEvent.TextDelta(it) }
                delta.array("tool_calls")?.forEach { tcElement ->
                    val tc = tcElement.asObjectOrNull() ?: return@forEach
                    val index = tc.int("index") ?: 0
                    val function = tc.obj("function")
                    val id = tc.str("id")
                    val name = function?.str("name")
                    if (!id.isNullOrEmpty() || !name.isNullOrEmpty()) {
                        events += StreamEvent.ToolCallStart(index, id.orEmpty(), name.orEmpty())
                    }
                    function?.str("arguments")?.takeIf { it.isNotEmpty() }?.let {
                        events += StreamEvent.ToolCallArgumentsDelta(index, it)
                    }
                }
            }
            choice.str("finish_reason")?.let { finishReason = it }
        }
        val usage = obj.obj("usage")?.let { u ->
            Usage(
                promptTokens = u.int("prompt_tokens") ?: 0,
                completionTokens = u.int("completion_tokens") ?: 0,
                cachedTokens = u.obj("prompt_tokens_details")?.int("cached_tokens") ?: 0,
            )
        }
        if (finishReason != null || usage != null) events += StreamEvent.Finished(finishReason, usage)
        return events
    }
}

/** Folds [StreamEvent]s into a complete assistant message. Tool calls are keyed by stream index, which may not start at 0. */
class CompletionAccumulator {
    private class PartialToolCall(var id: String, var name: String, val arguments: StringBuilder = StringBuilder())

    private val text = StringBuilder()
    private val reasoning = StringBuilder()
    private var reasoningOpaque: String? = null
    private val toolCalls = sortedMapOf<Int, PartialToolCall>()
    private var finishReason: String? = null
    private var usage: Usage? = null

    val hasContent: Boolean get() = text.isNotEmpty() || toolCalls.isNotEmpty()

    fun accept(event: StreamEvent) {
        when (event) {
            is StreamEvent.TextDelta -> text.append(event.text)
            is StreamEvent.ReasoningDelta -> reasoning.append(event.text)
            is StreamEvent.ReasoningSignature -> reasoningOpaque = event.opaque
            is StreamEvent.ToolCallStart -> {
                val existing = toolCalls[event.index]
                if (existing == null) {
                    toolCalls[event.index] = PartialToolCall(event.id, event.name)
                } else {
                    if (event.id.isNotEmpty()) existing.id = event.id
                    if (event.name.isNotEmpty()) existing.name = event.name
                }
            }
            is StreamEvent.ToolCallArgumentsDelta ->
                toolCalls.getOrPut(event.index) { PartialToolCall("", "") }.arguments.append(event.fragment)
            is StreamEvent.Finished -> {
                event.reason?.let { finishReason = it }
                event.usage?.let { usage = it }
            }
        }
    }

    fun partialText(): String = text.toString()

    fun result(): CompletionResult {
        val calls = toolCalls.entries.map { (index, call) ->
            ToolCall(
                id = call.id.ifEmpty { "call_$index" },
                name = call.name,
                arguments = call.arguments.toString().ifBlank { "{}" },
            )
        }
        return CompletionResult(
            message = ChatMessage.Assistant(text.toString(), calls, reasoning.toString(), reasoningOpaque),
            finishReason = finishReason,
            usage = usage,
        )
    }
}

internal fun JsonElement?.asObjectOrNull(): JsonObject? = if (this != null && this.isJsonObject) this.asJsonObject else null
internal fun JsonObject.obj(key: String): JsonObject? = get(key).asObjectOrNull()
internal fun JsonObject.array(key: String) = get(key)?.takeIf { it.isJsonArray }?.asJsonArray
internal fun JsonObject.str(key: String): String? = get(key)?.takeIf { it.isJsonPrimitive }?.asString
internal fun JsonObject.int(key: String): Int? = get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt
internal fun JsonObject.bool(key: String): Boolean? = get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean
