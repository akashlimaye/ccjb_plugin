package com.uibuilder.claudecodeui.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.thisLogger
import com.uibuilder.claudecodeui.agent.tools.ToolInputException
import com.uibuilder.claudecodeui.agent.tools.truncateMiddle
import com.uibuilder.claudecodeui.api.ChatRequest
import com.uibuilder.claudecodeui.api.ChatBackend
import com.uibuilder.claudecodeui.api.CopilotApiException
import com.uibuilder.claudecodeui.api.ThinkingConfig
import com.uibuilder.claudecodeui.auth.NotSignedInException
import com.uibuilder.claudecodeui.model.ChatMessage
import com.uibuilder.claudecodeui.model.CompletionResult
import com.uibuilder.claudecodeui.model.CopilotModel
import com.uibuilder.claudecodeui.model.PermissionDecision
import com.uibuilder.claudecodeui.model.PermissionRequest
import com.uibuilder.claudecodeui.model.StreamEvent
import com.uibuilder.claudecodeui.model.ToolCall
import com.uibuilder.claudecodeui.model.ToolResult
import com.uibuilder.claudecodeui.model.ToolStatus
import com.uibuilder.claudecodeui.model.Usage
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.net.http.HttpTimeoutException

/**
 * Claude Code–style agent loop: stream a response, execute requested tools (behind the permission gate),
 * feed results back, and repeat until the model answers without tool calls.
 */
class AgentOrchestrator(
    private val workspace: Workspace,
    private val api: ChatBackend,
    private val registry: ToolRegistry,
    private val permissions: PermissionManager,
    private val systemPrompt: String,
) {
    private enum class CallOutcome { DONE, DENIED }

    /** Characters per prompt token, calibrated from the usage Copilot reports; starts conservative. */
    private var charsPerToken = INITIAL_CHARS_PER_TOKEN
    private var lastRequestChars = 0L
    private val fixedRequestChars: Long by lazy {
        systemPrompt.length.toLong() + registry.definitions.sumOf { it.name.length + it.description.length + it.parameters.toString().length }
    }

    suspend fun runTurn(
        conversation: MutableList<ChatMessage>,
        userContent: String,
        model: CopilotModel,
        thinking: ThinkingConfig,
        listener: AgentListener,
    ) {
        conversation += ChatMessage.User(userContent)
        var followUp = false
        var truncatedSteps = 0
        var partialText = StringBuilder()
        try {
            repeat(MAX_STEPS) {
                partialText = StringBuilder()
                val streamedText = partialText
                listener.onResponseStarted()
                val uiIdsByIndex = sortedMapOf<Int, String>()
                val result = stream(conversation, model, thinking, followUp) { event ->
                    when (event) {
                        is StreamEvent.TextDelta -> {
                            streamedText.append(event.text)
                            listener.onTextDelta(event.text)
                        }
                        is StreamEvent.ReasoningDelta -> listener.onReasoningDelta(event.text)
                        is StreamEvent.ToolCallStart -> if (event.index !in uiIdsByIndex) {
                            val id = event.id.ifEmpty { "call_${event.index}" }
                            uiIdsByIndex[event.index] = id
                            listener.onToolCallStarted(id, event.name)
                        }
                        else -> Unit
                    }
                }
                val message = result.message
                conversation += message
                result.usage?.let {
                    listener.onUsage(it, model)
                    calibrate(it)
                }
                if (result.finishReason == "content_filter") listener.onError("GitHub Copilot's content filter stopped this response.")
                if (message.toolCalls.isEmpty()) {
                    if (result.finishReason == "length") listener.onError("The response was cut off at the output token limit.")
                    if (message.content.isBlank() && message.reasoning.isBlank()) listener.onError("The model returned an empty response.")
                    listener.onTurnFinished(TurnOutcome.COMPLETED)
                    return
                }
                // Map final tool-call ids back to the ids the UI saw while streaming (same index order).
                val streamedIds = uiIdsByIndex.values.toList()
                val uiIds = if (streamedIds.size == message.toolCalls.size) {
                    message.toolCalls.zip(streamedIds).associate { (call, uiId) -> call.id to uiId }
                } else emptyMap()

                if (result.finishReason == "length") {
                    // Arguments may be cut off mid-JSON (typically a large write); never execute a truncated call.
                    rejectTruncatedToolCalls(conversation, message.toolCalls, uiIds, listener)
                    if (++truncatedSteps >= MAX_TRUNCATED_STEPS) {
                        listener.onError("Claude's responses keep hitting the output token limit. Ask for the change in smaller steps.")
                        listener.onTurnFinished(TurnOutcome.COMPLETED)
                        return
                    }
                    followUp = true
                    return@repeat
                }
                if (!executeToolCalls(conversation, message.toolCalls, uiIds, listener)) {
                    listener.onTurnFinished(TurnOutcome.COMPLETED)
                    return
                }
                followUp = true
            }
            listener.onError("Stopped after $MAX_STEPS agent steps. Send a message to let Claude continue.")
            listener.onTurnFinished(TurnOutcome.COMPLETED)
        } catch (e: CancellationException) {
            repairAfterInterruption(conversation, partialText.toString(), "[Interrupted by user]")
            listener.onTurnFinished(TurnOutcome.CANCELLED)
            throw e
        } catch (e: Throwable) {
            // Includes Errors (e.g. StackOverflowError) so the UI never stays stuck in the running state.
            thisLogger().warn("Agent turn failed", e)
            repairAfterInterruption(conversation, partialText.toString(), "[Request failed: ${e.message}]")
            listener.onError(describe(e))
            listener.onTurnFinished(TurnOutcome.FAILED)
        }
    }

    /**
     * Sends one request, compacting history first if it is likely to exceed the context window.
     * If Copilot still rejects the prompt as too long, compacts aggressively and retries once.
     */
    private suspend fun stream(
        conversation: MutableList<ChatMessage>,
        model: CopilotModel,
        thinking: ThinkingConfig,
        followUp: Boolean,
        onEvent: (StreamEvent) -> Unit,
    ): CompletionResult {
        compactIfNeeded(conversation, model)
        var retried = false
        while (true) {
            val request = ChatRequest(
                model = model,
                messages = listOf(ChatMessage.System(systemPrompt)) + conversation,
                tools = registry.definitions,
                thinking = thinking,
                isAgentFollowUp = followUp,
            )
            lastRequestChars = requestChars(conversation)
            try {
                return api.streamChat(request, onEvent)
            } catch (e: CopilotApiException) {
                if (retried || !isContextOverflow(e) || !compact(conversation, aggressive = true)) throw e
                thisLogger().info("Prompt exceeded the context window; retrying after aggressive compaction")
                retried = true
            }
        }
    }

    /** Executes calls in order. Returns false if the user denied an action, which ends the turn. */
    private suspend fun executeToolCalls(
        conversation: MutableList<ChatMessage>,
        calls: List<ToolCall>,
        uiIds: Map<String, String>,
        listener: AgentListener,
    ): Boolean {
        var denied = false
        for (call in calls) {
            val uiId = uiIds[call.id] ?: call.id
            if (denied) {
                conversation += ChatMessage.Tool(call.id, "Skipped: the user denied a previous action in this step.")
                listener.onToolCallStatus(uiId, ToolStatus.CANCELLED, ToolResult("Skipped", summary = "skipped"))
                continue
            }
            if (executeToolCall(conversation, call, uiId, listener) == CallOutcome.DENIED) denied = true
        }
        return !denied
    }

    private suspend fun executeToolCall(
        conversation: MutableList<ChatMessage>,
        call: ToolCall,
        uiId: String,
        listener: AgentListener,
    ): CallOutcome {
        fun fail(message: String): CallOutcome {
            val result = ToolResult.error(message)
            conversation += ChatMessage.Tool(call.id, result.content)
            listener.onToolCallStatus(uiId, ToolStatus.ERROR, result)
            return CallOutcome.DONE
        }

        val tool = registry[call.name] ?: return fail("Unknown tool '${call.name}'")
        val args: JsonObject = try {
            JsonParser.parseString(call.arguments).asJsonObject
        } catch (e: Exception) {
            return fail("Invalid JSON arguments for ${call.name}: ${e.message}")
        }
        val prepared = try {
            tool.prepare(args, workspace)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Bad input and unexpected failures (I/O errors, invalid patterns) go back to the model instead of ending the turn.
            if (e !is ToolInputException) thisLogger().warn("Preparing ${call.name} failed", e)
            listener.onToolCallPrepared(uiId, call.name, call.name, args.toString().take(120), null)
            return fail(e.message ?: e.javaClass.simpleName)
        }
        listener.onToolCallPrepared(uiId, call.name, prepared.label, prepared.target, prepared.fileChange)

        val category = prepared.permission
        if (category != null && !permissions.isGranted(category)) {
            listener.onToolCallStatus(uiId, ToolStatus.AWAITING_PERMISSION)
            val request = PermissionRequest(uiId, category, "${prepared.label} ${prepared.target}", null, prepared.fileChange)
            when (listener.requestPermission(request)) {
                PermissionDecision.ALLOW -> Unit
                PermissionDecision.ALLOW_FOR_SESSION -> permissions.grantForSession(category)
                PermissionDecision.DENY -> {
                    conversation += ChatMessage.Tool(
                        call.id,
                        "The user denied permission for this action. It was not performed. " +
                            "Do not retry it; stop and wait for the user to explain how to proceed.",
                    )
                    listener.onToolCallStatus(uiId, ToolStatus.DENIED, ToolResult("Denied by user", summary = "denied"))
                    return CallOutcome.DENIED
                }
            }
        }

        listener.onToolCallStatus(uiId, ToolStatus.RUNNING)
        val result = try {
            prepared.execute { chunk -> listener.onToolOutput(uiId, chunk) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ToolInputException) {
            ToolResult.error(e.message ?: "Invalid input")
        } catch (e: StackOverflowError) {
            ToolResult.error("${call.name} failed: the operation was too complex (for example a regular expression with heavy backtracking).")
        } catch (e: Exception) {
            thisLogger().warn("Tool ${call.name} failed", e)
            ToolResult.error(e.message ?: e.javaClass.simpleName)
        }
        conversation += ChatMessage.Tool(call.id, capForModel(result.content))
        listener.onToolCallStatus(uiId, if (result.isError) ToolStatus.ERROR else ToolStatus.SUCCESS, result)
        return CallOutcome.DONE
    }

    private fun rejectTruncatedToolCalls(
        conversation: MutableList<ChatMessage>,
        calls: List<ToolCall>,
        uiIds: Map<String, String>,
        listener: AgentListener,
    ) {
        val result = ToolResult.error(
            "Not executed: your response reached the output token limit, so this tool call may be incomplete. " +
                "Retry in smaller steps, e.g. several edit_file calls instead of one large write_file.",
        )
        for (call in calls) {
            conversation += ChatMessage.Tool(call.id, result.content)
            listener.onToolCallStatus(uiIds[call.id] ?: call.id, ToolStatus.ERROR, result)
        }
    }

    /** Keeps the history well-formed after an interruption: every tool call gets a result and the turn gets a reply. */
    private fun repairAfterInterruption(conversation: MutableList<ChatMessage>, partialText: String, marker: String) {
        val lastAssistant = conversation.indexOfLast { it is ChatMessage.Assistant }
        val lastUser = conversation.indexOfLast { it is ChatMessage.User }
        if (lastAssistant > lastUser) {
            val assistant = conversation[lastAssistant] as ChatMessage.Assistant
            val answered = conversation.drop(lastAssistant + 1).filterIsInstance<ChatMessage.Tool>().map { it.toolCallId }.toSet()
            assistant.toolCalls.filter { it.id !in answered }.forEach {
                conversation += ChatMessage.Tool(it.id, "Not executed: $marker")
            }
        }
        if (conversation.lastOrNull() !is ChatMessage.Assistant) {
            val text = if (partialText.isBlank()) marker else "${partialText.trimEnd()}\n\n$marker"
            conversation += ChatMessage.Assistant(text)
        }
    }

    private fun calibrate(usage: Usage) {
        if (usage.promptTokens > 0 && lastRequestChars > 0) {
            charsPerToken = (lastRequestChars.toDouble() / usage.promptTokens).coerceIn(1.0, 8.0)
        }
    }

    private fun requestChars(conversation: List<ChatMessage>): Long = fixedRequestChars + conversation.sumOf { message ->
        when (message) {
            is ChatMessage.System -> message.content.length.toLong()
            is ChatMessage.User -> message.content.length.toLong()
            is ChatMessage.Tool -> message.content.length.toLong()
            is ChatMessage.Assistant -> message.content.length.toLong() + message.reasoning.length +
                message.toolCalls.sumOf { it.name.length + it.arguments.length }
        }
    }

    private fun estimatedTokens(conversation: List<ChatMessage>): Long = (requestChars(conversation) / charsPerToken).toLong()

    /** Compacts history before a request that would approach the model's context limit. */
    private fun compactIfNeeded(conversation: MutableList<ChatMessage>, model: CopilotModel) {
        val limit = model.maxPromptTokens.takeIf { it > 0 } ?: return
        if (estimatedTokens(conversation) < limit * COMPACT_THRESHOLD) return
        compact(conversation, aggressive = false)
        if (estimatedTokens(conversation) >= limit * AGGRESSIVE_COMPACT_THRESHOLD) compact(conversation, aggressive = true)
    }

    /**
     * Replaces older tool outputs with a placeholder. The aggressive pass also keeps only the latest tool result,
     * shrinks large arguments of earlier tool calls, drops reasoning from earlier turns and removes old editor context.
     * Returns whether anything changed.
     */
    private fun compact(conversation: MutableList<ChatMessage>, aggressive: Boolean): Boolean {
        var changed = false
        val keep = if (aggressive) 1 else KEEP_RECENT_TOOL_RESULTS
        val toolIndices = conversation.indices.filter { conversation[it] is ChatMessage.Tool }
        for (i in toolIndices.dropLast(keep)) {
            val tool = conversation[i] as ChatMessage.Tool
            if (tool.content.length > 300) {
                conversation[i] = tool.copy(content = REMOVED_OUTPUT)
                changed = true
            }
        }
        if (!aggressive) return changed
        val lastUser = conversation.indexOfLast { it is ChatMessage.User }
        val lastAssistant = conversation.indexOfLast { it is ChatMessage.Assistant }
        for (i in conversation.indices) {
            val updated = when (val message = conversation[i]) {
                is ChatMessage.Assistant -> if (i == lastAssistant) message else message.copy(
                    toolCalls = message.toolCalls.map { it.copy(arguments = shrinkArguments(it.arguments)) },
                    reasoning = if (i < lastUser) "" else message.reasoning,
                    reasoningOpaque = if (i < lastUser) null else message.reasoningOpaque,
                )
                is ChatMessage.User -> if (i < lastUser) message.copy(content = IDE_CONTEXT.replace(message.content, REMOVED_CONTEXT)) else message
                else -> message
            }
            if (updated != conversation[i]) {
                conversation[i] = updated
                changed = true
            }
        }
        return changed
    }

    private fun shrinkArguments(arguments: String): String {
        if (arguments.length <= 1000) return arguments
        val obj = runCatching { JsonParser.parseString(arguments).asJsonObject }.getOrNull() ?: return arguments
        var changed = false
        for ((key, value) in obj.entrySet().toList()) {
            if (value.isJsonPrimitive && value.asJsonPrimitive.isString && value.asString.length > 500) {
                obj.addProperty(key, "[${value.asString.length} characters removed to save context]")
                changed = true
            }
        }
        return if (changed) obj.toString() else arguments
    }

    private fun capForModel(content: String): String =
        if (content.length <= MAX_TOOL_RESULT_CHARS) content
        else truncateMiddle(content, MAX_TOOL_RESULT_CHARS) +
            "\n\n[Output truncated to $MAX_TOOL_RESULT_CHARS characters. Use offset/limit, a narrower path or a more specific pattern.]"

    private fun describe(e: Throwable): String = when (e) {
        is NotSignedInException -> e.message ?: "Not signed in to GitHub Copilot."
        is CopilotApiException -> when {
            isContextOverflow(e) -> "The conversation no longer fits in the model's context window. Start a new session (/clear). (${e.message})"
            e.statusCode == 401 -> "GitHub Copilot rejected the credentials (${e.message}). Try signing in again."
            e.statusCode == 403 -> "Access denied by GitHub Copilot: ${e.message}"
            e.statusCode == 429 -> "Rate limited by GitHub Copilot. Wait a moment and try again. (${e.message})"
            else -> "Copilot request failed: ${e.message}"
        }
        is HttpTimeoutException -> "The request to GitHub Copilot timed out."
        is IOException -> "Network error: ${e.message ?: e.javaClass.simpleName}"
        else -> e.message ?: e.javaClass.simpleName
    }

    companion object {
        const val MAX_STEPS = 60
        private const val MAX_TRUNCATED_STEPS = 2
        private const val COMPACT_THRESHOLD = 0.75
        private const val AGGRESSIVE_COMPACT_THRESHOLD = 0.9
        private const val KEEP_RECENT_TOOL_RESULTS = 8
        private const val MAX_TOOL_RESULT_CHARS = 50_000
        private const val INITIAL_CHARS_PER_TOKEN = 3.0
        private const val REMOVED_OUTPUT = "[Earlier tool output removed to save context. Re-run the tool if it is needed again.]"
        private const val REMOVED_CONTEXT = "<ide_context>[Earlier editor context removed to save context.]</ide_context>"
        private val IDE_CONTEXT = Regex("<ide_context>[\\s\\S]*?</ide_context>")
        private val CONTEXT_OVERFLOW = Regex(
            "(?i)(context|prompt|input|token)[^.]{0,80}(exceed|too long|too large|too many|maximum|limit)|max_prompt_tokens",
        )

        internal fun isContextOverflow(e: CopilotApiException): Boolean {
            val message = e.message.orEmpty()
            return e.statusCode in setOf(0, 400, 413) && CONTEXT_OVERFLOW.containsMatchIn(message) &&
                !message.contains("rate limit", ignoreCase = true)
        }
    }
}
