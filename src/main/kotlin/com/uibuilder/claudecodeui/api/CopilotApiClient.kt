package com.uibuilder.claudecodeui.api

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.thisLogger
import com.uibuilder.claudecodeui.auth.CopilotAuthService
import com.uibuilder.claudecodeui.auth.CopilotSession
import com.uibuilder.claudecodeui.model.CompletionResult
import com.uibuilder.claudecodeui.model.CopilotModel
import com.uibuilder.claudecodeui.model.StreamEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import com.uibuilder.claudecodeui.api.CopilotHttp.editorHeaders

/** Streams one chat completion. Implemented by [CopilotApiClient]; tests substitute scripted responses. */
fun interface ChatBackend {
    suspend fun streamChat(request: ChatRequest, onEvent: (StreamEvent) -> Unit): CompletionResult
}

/** Talks to the GitHub Copilot model catalogue and chat-completions endpoints. */
class CopilotApiClient(private val auth: CopilotAuthService = CopilotAuthService.getInstance()) : ChatBackend {

    /** Lists the Claude chat models available to the signed-in Copilot account, best first. */
    suspend fun listClaudeModels(): List<CopilotModel> = withContext(Dispatchers.IO) {
        val body = withSession { session ->
            val request = HttpRequest.newBuilder(URI.create("${session.apiBaseUrl}/models"))
                .timeout(Duration.ofSeconds(30))
                .copilotHeaders(session)
                .GET().build()
            val response = CopilotHttp.client.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
            ensureSuccess(response.statusCode()) { response.body() }
            response.body()
        }
        ModelCatalog.parseClaudeModels(body)
    }

    /**
     * Streams one chat completion, invoking [onEvent] for every decoded event (on a background thread).
     * Cancelling the calling coroutine aborts the HTTP stream.
     */
    override suspend fun streamChat(request: ChatRequest, onEvent: (StreamEvent) -> Unit): CompletionResult =
        withContext(Dispatchers.IO) {
            val payload = ChatRequestSerializer.toJson(request).toString()
            val stream: InputStream = withSession { session ->
                val httpRequest = HttpRequest.newBuilder(URI.create("${session.apiBaseUrl}/chat/completions"))
                    .timeout(Duration.ofSeconds(180))
                    .copilotHeaders(session)
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .header("Openai-Intent", "conversation-agent")
                    .header("X-Initiator", if (request.isAgentFollowUp) "agent" else "user")
                    .header("X-Request-Id", UUID.randomUUID().toString())
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build()
                val response = CopilotHttp.client.sendAsync(httpRequest, HttpResponse.BodyHandlers.ofInputStream()).await()
                ensureSuccess(response.statusCode()) { response.body().use { it.readAllBytes().toString(Charsets.UTF_8) } }
                response.body()
            }
            val accumulator = CompletionAccumulator()
            val sawDone = stream.use { readWithIdleTimeout(it, accumulator, onEvent) }
            val result = accumulator.result()
            if (!sawDone && result.finishReason == null) {
                throw IOException("The connection to GitHub Copilot closed before the response finished.")
            }
            result
        }

    /**
     * Reads the stream, cancelling the read if no data arrives for [STREAM_IDLE_TIMEOUT_SECONDS]: the request timeout
     * only covers the response headers, so a stalled connection (sleep, VPN switch) would otherwise hang the turn.
     * Returns whether the terminating `[DONE]` marker was received.
     */
    private suspend fun readWithIdleTimeout(
        stream: InputStream,
        accumulator: CompletionAccumulator,
        onEvent: (StreamEvent) -> Unit,
    ): Boolean = coroutineScope {
        val lastActivity = AtomicLong(System.nanoTime())
        val stalled = AtomicBoolean(false)
        val reader = async {
            try {
                readEvents(stream, accumulator, { lastActivity.set(System.nanoTime()) }, onEvent)
            } catch (e: IOException) {
                // The JDK response stream blocks on an interruptible queue, so cancellation interrupts the read.
                // The interrupt may surface as an IOException; ensureActive() turns that back into cancellation.
                ensureActive()
                throw e
            }
        }
        val watchdog = launch {
            while (true) {
                delay(WATCHDOG_INTERVAL_MS)
                if (System.nanoTime() - lastActivity.get() > STREAM_IDLE_TIMEOUT_SECONDS * 1_000_000_000L) {
                    stalled.set(true)
                    reader.cancel()
                    return@launch
                }
            }
        }
        try {
            reader.await()
        } catch (e: CancellationException) {
            if (stalled.get()) {
                throw HttpTimeoutException("GitHub Copilot sent no data for ${STREAM_IDLE_TIMEOUT_SECONDS}s; the connection appears to have stalled.")
            }
            throw e
        } finally {
            watchdog.cancel()
        }
    }

    private suspend fun readEvents(
        stream: InputStream,
        accumulator: CompletionAccumulator,
        onLine: () -> Unit,
        onEvent: (StreamEvent) -> Unit,
    ): Boolean =
        runInterruptible {
            val reader = stream.bufferedReader(Charsets.UTF_8)
            var sawDone = false
            while (true) {
                val line = reader.readLine() ?: break
                onLine()
                val data = CopilotStreamDecoder.dataPayload(line) ?: continue
                if (data == CopilotStreamDecoder.DONE) {
                    sawDone = true
                    break
                }
                val events = try {
                    CopilotStreamDecoder.decode(data)
                } catch (e: CopilotApiException) {
                    throw e
                } catch (e: Exception) {
                    thisLogger().warn("Skipping malformed stream chunk: ${data.take(200)}", e)
                    emptyList()
                }
                for (event in events) {
                    accumulator.accept(event)
                    onEvent(event)
                }
            }
            sawDone
        }

    /** Runs [block] with a valid session, re-exchanging the Copilot token once if the API reports it expired. */
    private suspend fun <T> withSession(block: suspend (CopilotSession) -> T): T {
        val session = auth.session()
        return try {
            block(session)
        } catch (e: CopilotApiException) {
            if (e.statusCode != 401) throw e
            auth.invalidateToken()
            block(auth.session(forceRefresh = true))
        }
    }

    private inline fun ensureSuccess(status: Int, body: () -> String) {
        if (status in 200..299) return
        throw CopilotApiException(status, CopilotHttp.errorMessage(status, runCatching(body).getOrDefault("")))
    }

    private fun HttpRequest.Builder.copilotHeaders(session: CopilotSession): HttpRequest.Builder = this
        .header("Authorization", "Bearer ${session.token}")
        .header("Copilot-Integration-Id", CopilotHttp.INTEGRATION_ID)
        .editorHeaders()

    private companion object {
        const val STREAM_IDLE_TIMEOUT_SECONDS = 180L
        const val WATCHDOG_INTERVAL_MS = 5_000L
    }
}

/** Parses the `/models` response and selects Claude chat models usable for agentic tool calling. */
object ModelCatalog {
    fun parseClaudeModels(json: String): List<CopilotModel> {
        val root = JsonParser.parseString(json).asJsonObject
        val models = root.array("data")?.mapNotNull { it.asObjectOrNull()?.let(::parseModel) } ?: emptyList()
        return models
            .filter { it.isClaude && it.supportsTools }
            .distinctBy { it.id }
            .sortedWith(compareBy<CopilotModel> { familyRank(it.id) }.thenByDescending { versionKey(it.id) }.thenBy { it.preview })
    }

    internal fun parseModel(obj: JsonObject): CopilotModel? {
        val capabilities = obj.obj("capabilities") ?: return null
        if (capabilities.str("type") != "chat") return null
        if (obj.bool("model_picker_enabled") == false) return null
        if (obj.obj("policy")?.str("state") == "disabled") return null
        val endpoints = obj.array("supported_endpoints")?.mapNotNull { it.takeIf { e -> e.isJsonPrimitive }?.asString }
        if (endpoints != null && "/chat/completions" !in endpoints) return null

        val limits = capabilities.obj("limits")
        val supports = capabilities.obj("supports")
        val id = obj.str("id") ?: return null
        return CopilotModel(
            id = id,
            name = obj.str("name") ?: id,
            vendor = obj.str("vendor") ?: "",
            maxOutputTokens = limits?.int("max_output_tokens") ?: 0,
            maxPromptTokens = limits?.int("max_prompt_tokens") ?: limits?.int("max_context_window_tokens") ?: 0,
            supportsTools = supports?.bool("tool_calls") == true,
            supportsVision = supports?.bool("vision") == true,
            preview = obj.bool("preview") == true,
            maxThinkingBudget = supports?.int("max_thinking_budget"),
            minThinkingBudget = supports?.int("min_thinking_budget"),
            reasoningEfforts = supports?.array("reasoning_effort")?.mapNotNull { it.takeIf { e -> e.isJsonPrimitive }?.asString } ?: emptyList(),
        )
    }

    private fun familyRank(id: String): Int = when {
        "opus" in id -> 0
        "sonnet" in id -> 1
        "haiku" in id -> 2
        else -> 3
    }

    /** Numeric version extracted from ids like `claude-sonnet-4.5` → "0004.0005" for lexical comparison. */
    private fun versionKey(id: String): String =
        Regex("\\d+").findAll(id).joinToString(".") { it.value.padStart(4, '0') }

    /** Preferred default: the newest Sonnet, otherwise the first model. */
    fun defaultModel(models: List<CopilotModel>): CopilotModel? =
        models.firstOrNull { "sonnet" in it.id && !it.preview } ?: models.firstOrNull()
}
