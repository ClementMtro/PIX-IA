package com.pixia.litertserver.litert

import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.OpenApiTool
import com.google.ai.edge.litertlm.Role
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ToolCall
import com.google.ai.edge.litertlm.ToolProvider
import com.google.ai.edge.litertlm.tool
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.pixia.litertserver.ktor.ChatCompletionRequest
import com.pixia.litertserver.ktor.Function
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64

data class ChatTurn(
    val role: Role,
    val text: String,
    /** Base64, not bytes, so that turns can be compared. */
    val images: List<String> = emptyList(),
    val calls: List<Pair<String, JsonObject>> = emptyList(),
    /** Tool name to result. */
    val results: List<Pair<String, String>> = emptyList()
) {
    operator fun plus(next: ChatTurn) = ChatTurn(
        role,
        listOf(text, next.text).filter { it.isNotEmpty() }.joinToString("\n\n"),
        images + next.images,
        calls + next.calls,
        results + next.results
    )

    fun toMessage(): Message {
        val contents = Contents.of(
            images.map { Content.ImageBytes(Base64.getDecoder().decode(it)) } +
                listOf(text).filter { it.isNotEmpty() }.map { Content.Text(it) } +
                results.map { (name, result) -> Content.ToolResponse(name, result) }
        )
        return when (role) {
            Role.MODEL -> Message.model(contents, calls.map { (name, arguments) -> ToolCall(name, arguments.asMap()) })
            Role.TOOL -> Message.tool(contents)
            else -> Message.user(contents)
        }
    }
}

/** An OpenAI request in the form LiteRT-LM expects; the library applies the model's chat template. */
class ChatPrompt(
    val system: String?,
    val turns: List<ChatTurn>,
    val sampler: SamplerConfig?,
    val maxTokens: Int?,
    val tools: List<Function>
) {
    val hasImages get() = turns.any { it.images.isNotEmpty() }

    fun toolProviders(): List<ToolProvider> = tools.map { function ->
        tool(object : OpenApiTool {
            override fun getToolDescriptionJsonString() = Json.encodeToString(Function.serializer(), function)
            override fun execute(paramsJsonString: String): String =
                throw UnsupportedOperationException("Tools are run by the API client")
        })
    }

    /** True if this is the next turn of the conversation where [previous] got [answer]. */
    fun continues(previous: ChatPrompt, answer: ChatTurn): Boolean =
        system == previous.system && sampler == previous.sampler && maxTokens == previous.maxTokens &&
            tools == previous.tools &&
            // Trimmed: clients often strip the answer before sending it back.
            turns.dropLast(1).map { it.copy(text = it.text.trim()) } ==
            (previous.turns + answer).map { it.copy(text = it.text.trim()) }
}

/**
 * @param nativeTools false for models without tool support: tools are left out and the results
 *   found in the history are passed as plain text.
 * @throws IllegalArgumentException if the messages or the sampling parameters are invalid.
 */
fun ChatCompletionRequest.toChatPrompt(nativeTools: Boolean = true): ChatPrompt {
    require(max_tokens == null || max_tokens > 0) { "max_tokens must be positive" }

    val functions = if (nativeTools && tool_choice != JsonPrimitive("none")) tools.orEmpty().map { it.function } else emptyList()
    val system = mutableListOf<String>()
    val callNames = mutableMapOf<String, String>()
    // Chat templates require alternating roles, so consecutive messages of one role are merged.
    val turns = mutableListOf<ChatTurn>()
    for (message in messages) {
        val (text, images) = parseContent(message.content)
        message.tool_calls?.forEach { callNames[it.id] = it.function.name }
        val turn = when (message.role) {
            "system", "developer" -> {
                if (text.isNotEmpty()) system += text
                continue
            }
            "user" -> ChatTurn(Role.USER, text, images)
            "tool" -> if (functions.isEmpty()) ChatTurn(Role.USER, "[Tool Result] $text") else {
                val name = callNames[message.tool_call_id] ?: message.name
                requireNotNull(name) { "tool_call_id '${message.tool_call_id}' matches no previous tool call" }
                ChatTurn(Role.TOOL, "", results = listOf(name to text))
            }
            else -> ChatTurn(
                Role.MODEL, text,
                calls = if (functions.isEmpty()) emptyList() else message.tool_calls.orEmpty()
                    .map { it.function.name to parseArguments(it.function.arguments) }
            )
        }
        if (turn == ChatTurn(turn.role, "")) continue
        if (turns.lastOrNull()?.role == turn.role) turns[turns.lastIndex] = turns.last() + turn else turns += turn
    }
    val last = turns.lastOrNull()?.role
    require(last == Role.USER || last == Role.TOOL) { "The last message must come from the user or a tool" }

    // LiteRT-LM needs all three values: the missing ones take Gemma's recommended defaults.
    val sampler = if (temperature == null && top_p == null && top_k == null) null else SamplerConfig(
        topK = top_k ?: 64,
        topP = top_p?.toDouble() ?: 0.95,
        temperature = temperature?.toDouble() ?: 1.0
    )
    return ChatPrompt(system.joinToString("\n\n").ifEmpty { null }, turns, sampler, max_tokens, functions)
}

/** Splits OpenAI content, a string or a list of parts, into its text and base64 images. */
private fun parseContent(content: JsonElement?): Pair<String, List<String>> = when (content) {
    null, JsonNull -> "" to emptyList()
    is JsonPrimitive -> content.content to emptyList()
    is JsonArray -> {
        val texts = mutableListOf<String>()
        val images = mutableListOf<String>()
        for (part in content.map { it.jsonObject }) {
            when (val type = part["type"]?.jsonPrimitive?.contentOrNull) {
                "text" -> texts += requireNotNull(part["text"]?.jsonPrimitive?.contentOrNull) { "Missing text" }
                "image_url" -> {
                    val url = part["image_url"]?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull.orEmpty()
                    require(url.startsWith("data:image/") && ";base64," in url) {
                        "Images must be sent as base64 data URLs"
                    }
                    images += url.substringAfter(";base64,").also { Base64.getDecoder().decode(it) }
                }
                else -> throw IllegalArgumentException("Unsupported content type: $type")
            }
        }
        texts.joinToString("\n") to images
    }
    else -> throw IllegalArgumentException("Message content must be a string or a list")
}

private fun parseArguments(arguments: String): JsonObject = try {
    if (arguments.isBlank()) JsonObject() else JsonParser.parseString(arguments).asJsonObject
} catch (e: JsonParseException) {
    throw IllegalArgumentException("Tool call arguments are not valid JSON", e)
} catch (e: IllegalStateException) {
    throw IllegalArgumentException("Tool call arguments must be a JSON object", e)
}
