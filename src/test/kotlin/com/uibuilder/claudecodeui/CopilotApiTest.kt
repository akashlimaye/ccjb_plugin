package com.uibuilder.claudecodeui

import com.google.gson.JsonParser
import com.uibuilder.claudecodeui.api.ChatRequest
import com.uibuilder.claudecodeui.api.ChatRequestSerializer
import com.uibuilder.claudecodeui.api.CompletionAccumulator
import com.uibuilder.claudecodeui.api.CopilotStreamDecoder
import com.uibuilder.claudecodeui.api.ModelCatalog
import com.uibuilder.claudecodeui.api.ThinkingConfig
import com.uibuilder.claudecodeui.api.ToolDefinition
import com.uibuilder.claudecodeui.model.ChatMessage
import com.uibuilder.claudecodeui.model.CopilotModel
import com.uibuilder.claudecodeui.model.StreamEvent
import com.uibuilder.claudecodeui.model.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CopilotApiTest {
    // Chunks captured from a real Copilot /chat/completions stream (Claude); tool-call indices start at 1.
    private val stream = listOf(
        """data: {"choices":[{"index":0,"delta":{"content":null,"role":"assistant","reasoning_text":"Let me"}}],"model":"claude-haiku-4.5"}""",
        """data: {"choices":[{"index":0,"delta":{"content":"","role":"assistant","reasoning_opaque":"SIG=="}}]}""",
        """data: {"choices":[{"index":0,"delta":{"content":"I'll read","role":"assistant"}}]}""",
        """data: {"choices":[{"index":0,"delta":{"content":" it.","role":"assistant"}}]}""",
        """data: {"choices":[{"index":0,"delta":{"content":null,"tool_calls":[{"function":{"name":"read_file"},"id":"toolu_01","index":1,"type":"function"}]}}]}""",
        """data: {"choices":[{"index":0,"delta":{"content":null,"tool_calls":[{"function":{"arguments":""},"index":1}]}}]}""",
        """data: {"choices":[{"index":0,"delta":{"content":null,"tool_calls":[{"function":{"arguments":"{\"path\""},"index":1}]}}]}""",
        """data: {"choices":[{"index":0,"delta":{"content":null,"tool_calls":[{"function":{"arguments":": \"README.md\"}"},"index":1}]}}]}""",
        """data: {"choices":[{"finish_reason":"tool_calls","index":0,"delta":{"content":null}}],"usage":{"completion_tokens":64,"prompt_tokens":582,"prompt_tokens_details":{"cached_tokens":12},"total_tokens":646}}""",
        "",
        "data: [DONE]",
    )

    @Test
    fun `decodes a real stream into an assistant message with tool calls and reasoning`() {
        val accumulator = CompletionAccumulator()
        val events = mutableListOf<StreamEvent>()
        for (line in stream) {
            val data = CopilotStreamDecoder.dataPayload(line) ?: continue
            if (data == CopilotStreamDecoder.DONE) break
            CopilotStreamDecoder.decode(data).forEach { events += it; accumulator.accept(it) }
        }
        val result = accumulator.result()
        assertEquals("I'll read it.", result.message.content)
        assertEquals("Let me", result.message.reasoning)
        assertEquals("SIG==", result.message.reasoningOpaque)
        assertEquals(listOf(ToolCall("toolu_01", "read_file", "{\"path\": \"README.md\"}")), result.message.toolCalls)
        assertEquals("tool_calls", result.finishReason)
        assertEquals(582, result.usage?.promptTokens)
        assertEquals(12, result.usage?.cachedTokens)
        assertEquals(1, events.count { it is StreamEvent.ToolCallStart })
    }

    @Test
    fun `ignores non-data SSE lines`() {
        assertNull(CopilotStreamDecoder.dataPayload(": keep-alive"))
        assertNull(CopilotStreamDecoder.dataPayload("event: ping"))
        assertNull(CopilotStreamDecoder.dataPayload("data:"))
    }

    private fun model(
        id: String = "claude-sonnet-5",
        maxThinking: Int? = null,
        efforts: List<String> = emptyList(),
        tools: Boolean = true,
    ) = CopilotModel(id, id, "Anthropic", 64000, 200000, tools, true, false, maxThinking, 1024, efforts)

    private val tool = ToolDefinition("read_file", "Read", JsonParser.parseString("""{"type":"object"}""").asJsonObject)

    @Test
    fun `serializes tool-call turns with null content and echoes the thinking signature`() {
        val assistant = ChatMessage.Assistant("", listOf(ToolCall("t1", "read_file", "{}")), "thought", "SIG")
        val json = ChatRequestSerializer.messageJson(assistant)
        assertTrue(json.get("content").isJsonNull)
        assertEquals("t1", json.getAsJsonArray("tool_calls")[0].asJsonObject.get("id").asString)
        assertEquals("SIG", json.get("reasoning_opaque").asString)
        assertEquals("thought", json.get("reasoning_text").asString)

        val plain = ChatRequestSerializer.messageJson(ChatMessage.Assistant("hi"))
        assertFalse(plain.has("reasoning_opaque"))
        assertFalse(plain.has("tool_calls"))
    }

    @Test
    fun `uses thinking_budget or reasoning_effort depending on model capabilities`() {
        val budgetModel = model("claude-haiku-4.5", maxThinking = 32000)
        val budget = ChatRequestSerializer.toJson(ChatRequest(budgetModel, emptyList(), listOf(tool), ThinkingConfig(true, budgetTokens = 64000), false))
        assertEquals(32000, budget.get("thinking_budget").asInt)
        assertTrue(budget.get("max_tokens").asInt > 32000)
        assertFalse(budget.has("reasoning_effort"))

        val adaptive = model(efforts = listOf("low", "medium", "high"))
        val effort = ChatRequestSerializer.toJson(ChatRequest(adaptive, emptyList(), listOf(tool), ThinkingConfig(true, "high"), false))
        assertEquals("high", effort.get("reasoning_effort").asString)
        assertFalse(effort.has("thinking_budget"))

        val off = ChatRequestSerializer.toJson(ChatRequest(adaptive, emptyList(), listOf(tool), ThinkingConfig(false), false))
        assertFalse(off.has("reasoning_effort"))
        assertEquals(1, off.getAsJsonArray("tools").size())

        val noTools = ChatRequestSerializer.toJson(ChatRequest(model(tools = false), emptyList(), listOf(tool), ThinkingConfig(false), false))
        assertFalse(noTools.has("tools"))
    }

    @Test
    fun `filters and orders Claude models from the catalogue`() {
        val json = """
            {"data":[
              {"id":"gpt-5","name":"GPT-5","vendor":"OpenAI","model_picker_enabled":true,"capabilities":{"type":"chat","supports":{"tool_calls":true}}},
              {"id":"claude-haiku-4.5","name":"Claude Haiku 4.5","vendor":"Anthropic","model_picker_enabled":true,"supported_endpoints":["/chat/completions","/v1/messages"],
               "capabilities":{"type":"chat","limits":{"max_output_tokens":64000,"max_prompt_tokens":136000},"supports":{"tool_calls":true,"max_thinking_budget":32000,"min_thinking_budget":1024}}},
              {"id":"claude-sonnet-4.5","name":"Claude Sonnet 4.5","vendor":"Anthropic","model_picker_enabled":true,"capabilities":{"type":"chat","supports":{"tool_calls":true}}},
              {"id":"claude-sonnet-5","name":"Claude Sonnet 5","vendor":"Anthropic","model_picker_enabled":true,"capabilities":{"type":"chat","supports":{"tool_calls":true,"reasoning_effort":["low","medium","high"]}}},
              {"id":"claude-opus-5.5","name":"Claude Opus 5.5","vendor":"Anthropic","model_picker_enabled":true,"capabilities":{"type":"chat","supports":{"tool_calls":true}}},
              {"id":"claude-opus-4","name":"Claude Opus 4","vendor":"Anthropic","policy":{"state":"disabled"},"capabilities":{"type":"chat","supports":{"tool_calls":true}}},
              {"id":"claude-messages-only","name":"X","vendor":"Anthropic","supported_endpoints":["/v1/messages"],"capabilities":{"type":"chat","supports":{"tool_calls":true}}},
              {"id":"text-embedding-3","name":"Embedding","vendor":"Azure OpenAI","capabilities":{"type":"embeddings"}}
            ]}
        """.trimIndent()
        val models = ModelCatalog.parseClaudeModels(json)
        assertEquals(listOf("claude-opus-5.5", "claude-sonnet-5", "claude-sonnet-4.5", "claude-haiku-4.5"), models.map { it.id })
        assertEquals("claude-sonnet-5", ModelCatalog.defaultModel(models)?.id)
        val haiku = models.last()
        assertEquals(32000, haiku.maxThinkingBudget)
        assertEquals(136000, haiku.maxPromptTokens)
        assertEquals(listOf("low", "medium", "high"), models[1].reasoningEfforts)
    }
}
