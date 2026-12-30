package com.uibuilder.claudecodeui

import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.uibuilder.claudecodeui.agent.AgentListener
import com.uibuilder.claudecodeui.agent.AgentOrchestrator
import com.uibuilder.claudecodeui.agent.PermissionManager
import com.uibuilder.claudecodeui.agent.ToolRegistry
import com.uibuilder.claudecodeui.agent.TurnOutcome
import com.uibuilder.claudecodeui.agent.Workspace
import com.uibuilder.claudecodeui.api.ChatBackend
import com.uibuilder.claudecodeui.api.ChatRequest
import com.uibuilder.claudecodeui.api.CopilotApiException
import com.uibuilder.claudecodeui.api.ThinkingConfig
import com.uibuilder.claudecodeui.model.ChatMessage
import com.uibuilder.claudecodeui.model.CompletionResult
import com.uibuilder.claudecodeui.model.CopilotModel
import com.uibuilder.claudecodeui.model.PermissionDecision
import com.uibuilder.claudecodeui.model.PermissionRequest
import com.uibuilder.claudecodeui.model.StreamEvent
import com.uibuilder.claudecodeui.model.ToolCall
import com.uibuilder.claudecodeui.model.ToolResult
import com.uibuilder.claudecodeui.model.ToolStatus
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path

/** Agent-loop edge cases driven by a scripted backend instead of the Copilot API. */
class AgentOrchestratorTest : BasePlatformTestCase() {
    private lateinit var root: Path
    private lateinit var workspace: Workspace
    private val model = CopilotModel("claude-test", "Claude Test", "Anthropic", 8000, 100_000, true, false, false, null, null, emptyList())

    override fun runInDispatchThread() = false

    override fun setUp() {
        super.setUp()
        root = Files.createTempDirectory("claude-code-ui-agent").toRealPath()
        VfsRootAccess.allowRootAccess(testRootDisposable, root.toString())
        workspace = Workspace(project, root)
    }

    override fun tearDown() {
        try {
            root.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private class ScriptedBackend(vararg steps: (ChatRequest) -> CompletionResult) : ChatBackend {
        private val remaining = ArrayDeque(steps.toList())
        val requests = mutableListOf<ChatRequest>()

        override suspend fun streamChat(request: ChatRequest, onEvent: (StreamEvent) -> Unit): CompletionResult {
            requests += request
            return remaining.removeFirst()(request)
        }
    }

    private class Recorder : AgentListener {
        val statuses = mutableListOf<Pair<String, ToolStatus>>()
        val errors = mutableListOf<String>()
        var outcome: TurnOutcome? = null

        override fun onToolCallStatus(id: String, status: ToolStatus, result: ToolResult?) {
            statuses += id to status
        }
        override suspend fun requestPermission(request: PermissionRequest) = PermissionDecision.ALLOW
        override fun onError(message: String) {
            errors += message
        }
        override fun onTurnFinished(outcome: TurnOutcome) {
            this.outcome = outcome
        }
    }

    private fun reply(text: String, finish: String = "stop", calls: List<ToolCall> = emptyList()) =
        CompletionResult(ChatMessage.Assistant(text, calls), finish, null)

    private fun run(backend: ChatBackend, conversation: MutableList<ChatMessage>, prompt: String = "Go"): Recorder {
        val recorder = Recorder()
        runBlocking {
            AgentOrchestrator(workspace, backend, ToolRegistry(), PermissionManager(), "system").runTurn(
                conversation, prompt, model, ThinkingConfig(false), recorder,
            )
        }
        return recorder
    }

    fun testToolCallsCutOffAtTheTokenLimitAreNotExecuted() {
        val truncated = ToolCall("call_1", "write_file", """{"path":"big.txt","content":"partial cont""")
        val backend = ScriptedBackend({ reply("", "length", listOf(truncated)) }, { reply("I'll split it up.") })
        val conversation = mutableListOf<ChatMessage>()

        val recorder = run(backend, conversation)

        assertEquals(TurnOutcome.COMPLETED, recorder.outcome)
        assertFalse(Files.exists(root.resolve("big.txt")))
        assertEquals(listOf("call_1" to ToolStatus.ERROR), recorder.statuses)
        val toolReply = conversation.filterIsInstance<ChatMessage.Tool>().single()
        assertTrue(toolReply.content, toolReply.content.contains("output token limit"))
        assertEquals(2, backend.requests.size)
    }

    fun testContextOverflowIsRetriedOnceAfterAggressiveCompaction() {
        val conversation = mutableListOf<ChatMessage>(
            ChatMessage.User("Read both files"),
            ChatMessage.Assistant("", listOf(ToolCall("a", "read_file", """{"path":"a"}"""))),
            ChatMessage.Tool("a", "A".repeat(5_000)),
            ChatMessage.Assistant("", listOf(ToolCall("b", "read_file", """{"path":"b"}"""))),
            ChatMessage.Tool("b", "B".repeat(5_000)),
            ChatMessage.Assistant("Done."),
        )
        val overflow = CopilotApiException(400, "HTTP 400: prompt token count of 140129 exceeds the limit of 128000")
        val backend = ScriptedBackend({ throw overflow }, { reply("OK") })

        val recorder = run(backend, conversation)

        assertEquals(recorder.errors.toString(), TurnOutcome.COMPLETED, recorder.outcome)
        assertEquals(2, backend.requests.size)
        val retried = backend.requests[1].messages.filterIsInstance<ChatMessage.Tool>()
        assertTrue(retried.first { it.toolCallId == "a" }.content.startsWith("[Earlier tool output removed"))
        assertEquals("B".repeat(5_000), retried.first { it.toolCallId == "b" }.content)
    }

    fun testErrorsEndTheTurnAndLeaveAValidHistory() {
        val conversation = mutableListOf<ChatMessage>()
        val recorder = run(ScriptedBackend({ throw StackOverflowError() }), conversation)

        assertEquals(TurnOutcome.FAILED, recorder.outcome)
        assertTrue(conversation.last() is ChatMessage.Assistant)
    }

    fun testOversizedToolResultsAreCappedBeforeReachingTheModel() {
        Files.writeString(root.resolve("huge.txt"), (1..200).joinToString("\n") { "x".repeat(1_500) })
        val backend = ScriptedBackend(
            { reply("", "tool_calls", listOf(ToolCall("r", "read_file", """{"path":"huge.txt"}"""))) },
            { reply("Read it.") },
        )
        val conversation = mutableListOf<ChatMessage>()

        run(backend, conversation)

        val content = conversation.filterIsInstance<ChatMessage.Tool>().single().content
        assertTrue(content.length < 45_000)
        assertTrue(content, content.contains("Use offset="))
    }
}
