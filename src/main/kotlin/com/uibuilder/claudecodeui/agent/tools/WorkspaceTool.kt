package com.uibuilder.claudecodeui.agent.tools

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.uibuilder.claudecodeui.agent.Workspace
import com.uibuilder.claudecodeui.api.ToolDefinition
import com.uibuilder.claudecodeui.model.FileChangePreview
import com.uibuilder.claudecodeui.model.PermissionCategory
import com.uibuilder.claudecodeui.model.ToolResult

/** Thrown when the model supplies invalid tool input; the message is returned to the model. */
class ToolInputException(message: String) : Exception(message)

/** Receives incremental output (e.g. command stdout) while a tool runs. */
fun interface ToolOutputSink {
    fun append(chunk: String)
}

/**
 * A validated tool invocation, ready to be shown to the user (and approved if [permission] is set) before running.
 * [label] is a short verb such as "Read"; [target] is the file, pattern or command it applies to.
 */
class PreparedCall(
    val label: String,
    val target: String,
    val permission: PermissionCategory? = null,
    val fileChange: FileChangePreview? = null,
    val execute: suspend (ToolOutputSink) -> ToolResult,
)

interface WorkspaceTool {
    val definition: ToolDefinition

    /** Validates [args] and builds the call. Throws [ToolInputException] for bad input. */
    suspend fun prepare(args: JsonObject, workspace: Workspace): PreparedCall
}

/** Small helpers for building JSON Schemas and reading arguments. */
internal object Schema {
    fun obj(required: List<String>, vararg properties: Pair<String, JsonObject>): JsonObject = JsonObject().apply {
        addProperty("type", "object")
        add("properties", JsonObject().apply { properties.forEach { (name, schema) -> add(name, schema) } })
        add("required", JsonArray().apply { required.forEach { add(it) } })
        addProperty("additionalProperties", false)
    }

    fun string(description: String) = prop("string", description)
    fun integer(description: String) = prop("integer", description)
    fun boolean(description: String) = prop("boolean", description)
    fun enum(description: String, vararg values: String) = prop("string", description).apply {
        add("enum", JsonArray().apply { values.forEach { add(it) } })
    }

    private fun prop(type: String, description: String) = JsonObject().apply {
        addProperty("type", type)
        addProperty("description", description)
    }
}

internal fun JsonObject.requireString(name: String): String {
    val value = get(name)
    if (value == null || value.isJsonNull || !value.isJsonPrimitive) throw ToolInputException("Missing required parameter '$name'")
    return value.asString
}

internal fun JsonObject.optString(name: String): String? =
    get(name)?.takeIf { it.isJsonPrimitive }?.asString

internal fun JsonObject.optInt(name: String): Int? =
    get(name)?.takeIf { it.isJsonPrimitive }?.let { p -> runCatching { p.asInt }.getOrNull() ?: p.asString.toIntOrNull() }

internal fun JsonObject.optBoolean(name: String): Boolean? =
    get(name)?.takeIf { it.isJsonPrimitive }?.let { p -> if (p.asJsonPrimitive.isBoolean) p.asBoolean else p.asString.toBooleanStrictOrNull() }

/** Keeps the head and tail of long output so the model sees both the start and the final errors. */
internal fun truncateMiddle(text: String, maxChars: Int): String {
    if (text.length <= maxChars) return text
    val head = maxChars * 2 / 5
    val tail = maxChars - head
    val omitted = text.length - head - tail
    return text.take(head) + "\n\n… [$omitted characters omitted] …\n\n" + text.takeLast(tail)
}

internal fun pluralize(count: Int, noun: String): String {
    if (count == 1) return "$count $noun"
    val plural = when {
        noun.endsWith("ch") || noun.endsWith("sh") || noun.endsWith("s") || noun.endsWith("x") -> noun + "es"
        noun.endsWith("y") && noun.length > 1 && noun[noun.length - 2] !in "aeiou" -> noun.dropLast(1) + "ies"
        else -> noun + "s"
    }
    return "$count $plural"
}
