package com.pixia.litertserver.litert

import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.SamplerConfig
import com.pixia.litertserver.ktor.ChatCompletionRequest

/** An OpenAI request in the form LiteRT-LM expects; the library applies the model's chat template. */
class ChatPrompt(
    val system: String?,
    val history: List<Message>,
    val last: Message,
    val sampler: SamplerConfig?,
    val maxTokens: Int?
) {
    /** True if this is the next turn of the conversation where [previous] got [answer]. */
    fun continues(previous: ChatPrompt, answer: String): Boolean =
        system == previous.system && sampler == previous.sampler && maxTokens == previous.maxTokens &&
            // Trimmed: clients often strip the answer before sending it back.
            history.map { it.toString().trim() } ==
            (previous.history + previous.last).map { it.toString().trim() } + answer.trim()
}

/** @throws IllegalArgumentException if the messages or the sampling parameters are invalid. */
fun ChatCompletionRequest.toChatPrompt(): ChatPrompt {
    require(max_tokens == null || max_tokens > 0) { "max_tokens must be positive" }

    val system = messages.filter { it.role == "system" }.mapNotNull { it.content }
    // Chat templates require alternating roles, so consecutive messages of one role are merged.
    val turns = mutableListOf<Pair<Boolean, String>>()
    for (message in messages) {
        val content = message.content ?: continue
        if (message.role == "system") continue
        val isUser = message.role == "user" || message.role == "tool"
        val text = if (message.role == "tool") "[Tool Result] $content" else content
        val previous = turns.lastOrNull()
        if (previous?.first == isUser) {
            turns[turns.lastIndex] = isUser to "${previous.second}\n\n$text"
        } else {
            turns += isUser to text
        }
    }
    require(turns.lastOrNull()?.first == true) { "The last message must come from the user" }

    val converted = turns.map { (isUser, text) -> if (isUser) Message.user(text) else Message.model(text) }
    // LiteRT-LM needs all three values: the missing ones take Gemma's recommended defaults.
    val sampler = if (temperature == null && top_p == null && top_k == null) null else SamplerConfig(
        topK = top_k ?: 64,
        topP = top_p?.toDouble() ?: 0.95,
        temperature = temperature?.toDouble() ?: 1.0
    )
    return ChatPrompt(
        system = system.joinToString("\n\n").ifEmpty { null },
        history = converted.dropLast(1),
        last = converted.last(),
        sampler = sampler,
        maxTokens = max_tokens
    )
}
