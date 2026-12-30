package com.uibuilder.claudecodeui

import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.uibuilder.claudecodeui.agent.AgentListener
import com.uibuilder.claudecodeui.agent.AgentOrchestrator
import com.uibuilder.claudecodeui.agent.PermissionManager
import com.uibuilder.claudecodeui.agent.SystemPrompt
import com.uibuilder.claudecodeui.agent.ToolRegistry
import com.uibuilder.claudecodeui.agent.TurnOutcome
import com.uibuilder.claudecodeui.agent.Workspace
import com.uibuilder.claudecodeui.api.ChatRequest
import com.uibuilder.claudecodeui.api.CopilotApiClient
import com.uibuilder.claudecodeui.api.CopilotApiException
import com.uibuilder.claudecodeui.api.ThinkingConfig
import com.uibuilder.claudecodeui.auth.CopilotAuthService
import com.uibuilder.claudecodeui.model.ChatMessage
import com.uibuilder.claudecodeui.model.CopilotModel
import com.uibuilder.claudecodeui.model.FileChangePreview
import com.uibuilder.claudecodeui.model.PermissionDecision
import com.uibuilder.claudecodeui.model.PermissionRequest
import com.uibuilder.claudecodeui.model.ToolCall
import com.uibuilder.claudecodeui.model.ToolResult
import com.uibuilder.claudecodeui.model.ToolStatus
import com.uibuilder.claudecodeui.model.Usage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path

/**
 * End-to-end tests against the real GitHub Copilot API using the developer's Copilot sign-in.
 * Opt-in: run with CLAUDE_CODE_UI_LIVE_TEST=1 (optionally CLAUDE_CODE_UI_LIVE_MODEL=<model id>).
 */
class LiveAgentTest : BasePlatformTestCase() {
    private lateinit var root: Path
    private lateinit var workspace: Workspace
    private val enabled = System.getenv("CLAUDE_CODE_UI_LIVE_TEST") == "1"

    override fun runInDispatchThread() = false

    override fun setUp() {
        super.setUp()
        root = Files.createTempDirectory("claude-code-ui-live").toRealPath()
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

    private class RecordingListener(private val decision: PermissionDecision = PermissionDecision.ALLOW) : AgentListener {
        val text = StringBuilder()
        val reasoning = StringBuilder()
        val tools = mutableListOf<String>()
        val statuses = mutableListOf<Pair<String, ToolStatus>>()
        val permissionRequests = mutableListOf<PermissionRequest>()
        val errors = mutableListOf<String>()
        var outcome: TurnOutcome? = null
        var usage: Usage? = null
        val firstDelta = CompletableDeferred<Unit>()

        override fun onTextDelta(text: String) {
            this.text.append(text)
            firstDelta.complete(Unit)
        }
        override fun onReasoningDelta(text: String) {
            reasoning.append(text)
            firstDelta.complete(Unit)
        }
        override fun onToolCallStarted(id: String, name: String) {
            tools += name
            firstDelta.complete(Unit)
        }
        override fun onToolCallPrepared(id: String, name: String, label: String, target: String, fileChange: FileChangePreview?) {
            println("  [tool] $label $target")
        }
        override fun onToolCallStatus(id: String, status: ToolStatus, result: ToolResult?) {
            statuses += id to status
            if (result != null) println("  [tool] -> $status ${result.summary ?: ""}")
        }
        override suspend fun requestPermission(request: PermissionRequest): PermissionDecision {
            permissionRequests += request
            return decision
        }
        override fun onUsage(usage: Usage, model: CopilotModel) {
            this.usage = usage
        }
        override fun onError(message: String) {
            errors += message
        }
        override fun onTurnFinished(outcome: TurnOutcome) {
            this.outcome = outcome
        }
    }

    private fun liveModel(api: CopilotApiClient): CopilotModel = runBlocking {
        val models = api.listClaudeModels()
        println("Claude models available: ${models.joinToString { it.id }}")
        val wanted = System.getenv("CLAUDE_CODE_UI_LIVE_MODEL") ?: "haiku"
        models.first { wanted in it.id }
    }

    fun testAgentCreatesEditsAndRunsCommandsAcrossTurns() {
        if (!enabled) return
        val api = CopilotApiClient(CopilotAuthService.getInstance())
        val model = liveModel(api)
        val orchestrator = AgentOrchestrator(workspace, api, ToolRegistry(), PermissionManager(), SystemPrompt.build(workspace, "live-test"))
        val conversation = mutableListOf<ChatMessage>()

        val first = RecordingListener()
        runBlocking(Dispatchers.Default) {
            withTimeout(240_000) {
                orchestrator.runTurn(
                    conversation,
                    "Create a file named hello.txt containing exactly the text `Hello from Claude`. " +
                        "Then use edit_file to change `Claude` to `Copilot` in it. Finally run the command `cat hello.txt`. " +
                        "Reply with the command's output only.",
                    model, ThinkingConfig(true), first,
                )
            }
        }
        println("Turn 1 text: ${first.text}\nTurn 1 tools: ${first.tools}\nreasoning chars: ${first.reasoning.length} usage: ${first.usage} errors: ${first.errors}")
        assertEquals(first.errors.toString(), TurnOutcome.COMPLETED, first.outcome)
        assertEquals("Hello from Copilot", Files.readString(root.resolve("hello.txt")).trim())
        assertTrue(first.tools.toString(), first.tools.containsAll(listOf("write_file", "edit_file", "run_command")))
        assertTrue(first.permissionRequests.size >= 3)
        assertTrue(first.text.contains("Hello from Copilot"))

        val second = RecordingListener()
        runBlocking(Dispatchers.Default) {
            withTimeout(120_000) {
                orchestrator.runTurn(conversation, "Which tools did you use? Answer in one short sentence without using tools.", model, ThinkingConfig(true), second)
            }
        }
        println("Turn 2 text: ${second.text} errors: ${second.errors}")
        assertEquals(second.errors.toString(), TurnOutcome.COMPLETED, second.outcome)
        assertTrue(second.text.isNotBlank())
    }

    fun testDenyingAnActionStopsTheTurn() {
        if (!enabled) return
        val api = CopilotApiClient(CopilotAuthService.getInstance())
        val model = liveModel(api)
        val orchestrator = AgentOrchestrator(workspace, api, ToolRegistry(), PermissionManager(), SystemPrompt.build(workspace, "live-test"))
        val conversation = mutableListOf<ChatMessage>()
        val listener = RecordingListener(PermissionDecision.DENY)
        runBlocking(Dispatchers.Default) {
            withTimeout(120_000) {
                orchestrator.runTurn(conversation, "Run the command `echo hi`.", model, ThinkingConfig(false), listener)
            }
        }
        println("Deny statuses: ${listener.statuses}")
        assertEquals(TurnOutcome.COMPLETED, listener.outcome)
        assertTrue(listener.statuses.any { it.second == ToolStatus.DENIED })
        assertTrue(conversation.last() is ChatMessage.Tool)
        assertTrue((conversation.last() as ChatMessage.Tool).content.contains("denied"))

        // History ending in a denied tool result must be accepted by the API on the next turn.
        val next = RecordingListener()
        runBlocking(Dispatchers.Default) {
            withTimeout(120_000) { orchestrator.runTurn(conversation, "Never mind. Just say OK.", model, ThinkingConfig(false), next) }
        }
        println("After deny: ${next.text} errors: ${next.errors}")
        assertEquals(next.errors.toString(), TurnOutcome.COMPLETED, next.outcome)
    }

    fun testCancellationMidStreamLeavesAValidHistory() {
        if (!enabled) return
        val api = CopilotApiClient(CopilotAuthService.getInstance())
        val model = liveModel(api)
        val orchestrator = AgentOrchestrator(workspace, api, ToolRegistry(), PermissionManager(), SystemPrompt.build(workspace, "live-test"))
        val conversation = mutableListOf<ChatMessage>()
        val listener = RecordingListener()
        runBlocking(Dispatchers.Default) {
            val turn = async {
                orchestrator.runTurn(conversation, "Write a 400-word essay about compilers. Do not use tools.", model, ThinkingConfig(false), listener)
            }
            withTimeout(60_000) { listener.firstDelta.await() }
            val cancelledAt = System.currentTimeMillis()
            turn.cancel()
            runCatching { turn.await() }
            println("Cancellation completed in ${System.currentTimeMillis() - cancelledAt} ms; partial chars=${listener.text.length}")
            assertTrue("stream should stop promptly", System.currentTimeMillis() - cancelledAt < 5_000)
        }
        assertEquals(TurnOutcome.CANCELLED, listener.outcome)
        val last = conversation.last()
        assertTrue(last is ChatMessage.Assistant && last.content.contains("[Interrupted by user]"))

        val next = RecordingListener()
        runBlocking(Dispatchers.Default) {
            withTimeout(120_000) { orchestrator.runTurn(conversation, "Sorry, just reply with the single word OK.", model, ThinkingConfig(false), next) }
        }
        println("After cancel: ${next.text} errors: ${next.errors}")
        assertEquals(next.errors.toString(), TurnOutcome.COMPLETED, next.outcome)
    }

    fun testOversizedHistoryIsDetectedAndCompacted() {
        if (!enabled) return
        val api = CopilotApiClient(CopilotAuthService.getInstance())
        val model = liveModel(api)
        val words = listOf("alpha", "bravo", "charlie", "delta", "echo", "foxtrot", "golf", "hotel", "india", "juliet")
        fun filler(chars: Int) = buildString { var i = 0; while (length < chars) append(words[i++ % words.size]).append(i % 97).append(' ') }
        val big = filler(model.maxPromptTokens * 5)

        // Copilot's own rejection must be recognised as a context overflow.
        val rejected = runCatching {
            runBlocking {
                api.streamChat(ChatRequest(model, listOf(ChatMessage.User(big)), emptyList(), ThinkingConfig(false), isAgentFollowUp = false)) {}
            }
        }.exceptionOrNull()
        println("Oversized request rejected with: ${rejected?.javaClass?.simpleName}: ${rejected?.message}")
        assertTrue(rejected is CopilotApiException)
        assertTrue(rejected!!.message, AgentOrchestrator.isContextOverflow(rejected as CopilotApiException))

        // An oversized history of tool results is compacted before sending, so the turn still succeeds.
        val half = filler(model.maxPromptTokens * 3 / 2)
        val conversation = mutableListOf<ChatMessage>(
            ChatMessage.User("Read the two logs."),
            ChatMessage.Assistant("", listOf(ToolCall("call_a", "read_file", """{"path":"a.log"}"""))),
            ChatMessage.Tool("call_a", half),
            ChatMessage.Assistant("", listOf(ToolCall("call_b", "read_file", """{"path":"b.log"}"""))),
            ChatMessage.Tool("call_b", half),
            ChatMessage.Assistant("I read both logs."),
        )
        val orchestrator = AgentOrchestrator(workspace, api, ToolRegistry(), PermissionManager(), SystemPrompt.build(workspace, "live-test"))
        val listener = RecordingListener()
        runBlocking(Dispatchers.Default) {
            withTimeout(180_000) { orchestrator.runTurn(conversation, "Reply with exactly the word OK. Do not use tools.", model, ThinkingConfig(false), listener) }
        }
        println("Oversized history: outcome=${listener.outcome} usage=${listener.usage} text=${listener.text} errors=${listener.errors}")
        assertEquals(listener.errors.toString(), TurnOutcome.COMPLETED, listener.outcome)
        assertTrue(listener.usage!!.promptTokens < model.maxPromptTokens)
    }
}
