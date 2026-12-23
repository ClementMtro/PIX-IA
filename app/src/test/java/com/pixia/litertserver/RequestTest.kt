package com.pixia.litertserver

import com.pixia.litertserver.ktor.ChatCompletionRequest
import com.pixia.litertserver.ktor.Function
import com.pixia.litertserver.ktor.RequestMessage
import com.pixia.litertserver.ktor.Tool
import com.pixia.litertserver.litert.ChatTurn
import com.pixia.litertserver.litert.toChatPrompt
import com.google.ai.edge.litertlm.Role
import com.google.gson.JsonParser
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RequestTest {
    private fun request(vararg messages: Pair<String, String>) =
        ChatCompletionRequest(messages = messages.map { RequestMessage(it.first, JsonPrimitive(it.second)) })

    private fun answer(text: String) = ChatTurn(Role.MODEL, text)

    private fun parse(json: String) = Json.decodeFromString(ChatCompletionRequest.serializer(), json)

    @Test
    fun readsContentParts() {
        val turn = parse(
            """{"messages":[{"role":"user","content":[{"type":"text","text":"What is it?"},
            {"type":"image_url","image_url":{"url":"data:image/png;base64,AAEC"}}]}]}"""
        ).toChatPrompt().turns.single()
        assertEquals(ChatTurn(Role.USER, "What is it?", images = listOf("AAEC")), turn)
        assertEquals(2, turn.toMessage().contents.contents.size)
        for (url in listOf("http://example.com/a.png", "data:image/png;base64,%%")) {
            assertThrows(IllegalArgumentException::class.java) {
                parse("""{"messages":[{"role":"user","content":[{"type":"image_url","image_url":{"url":"$url"}}]}]}""").toChatPrompt()
            }
        }
    }

    @Test
    fun convertsToolCalls() {
        val tools = listOf(Tool("function", Function("weather", "Get the weather")))
        val first = request("user" to "Weather in Paris?").copy(tools = tools)
        val next = parse(
            """{"messages":[{"role":"user","content":"Weather in Paris?"},
            {"role":"assistant","content":null,"tool_calls":[{"id":"c1","type":"function",
            "function":{"name":"weather","arguments":"{\"city\":\"Paris\"}"}}]},
            {"role":"tool","tool_call_id":"c1","content":"Sunny"}]}"""
        ).copy(tools = tools)
        val call = "weather" to JsonParser.parseString("""{"city":"Paris"}""").asJsonObject
        val prompt = next.toChatPrompt()
        assertEquals(listOf("weather" to "Sunny"), prompt.turns.last().results)
        assertEquals("weather", prompt.turns[1].toMessage().toolCalls.single().name)
        assertTrue(prompt.continues(first.toChatPrompt(), ChatTurn(Role.MODEL, "", calls = listOf(call))))

        val asText = next.toChatPrompt(nativeTools = false)
        assertTrue(asText.tools.isEmpty())
        assertEquals("Weather in Paris?\n\n[Tool Result] Sunny", asText.turns.single().text)
    }

    @Test
    fun convertsMessages() {
        val prompt = request(
            "system" to "Be brief", "user" to "Hi", "assistant" to "Hello", "tool" to "42", "user" to "So?"
        ).toChatPrompt()
        assertEquals("Be brief", prompt.system)
        assertEquals(listOf("Hi", "Hello"), prompt.turns.dropLast(1).map { it.toMessage().toString() })
        assertEquals("[Tool Result] 42\n\nSo?", prompt.turns.last().text)
        assertNull(prompt.sampler)
    }

    @Test
    fun completesSampler() {
        val sampler = request("user" to "Hi").copy(temperature = 0.5f).toChatPrompt().sampler!!
        assertEquals(0.5, sampler.temperature, 0.0)
        assertEquals(64, sampler.topK)
    }

    @Test
    fun recognizesNextTurn() {
        val first = request("user" to "Hi").toChatPrompt()
        val next = request("user" to "Hi", "assistant" to "Hello", "user" to "So?")
        assertTrue(next.toChatPrompt().continues(first, answer("Hello\n")))
        assertFalse(next.toChatPrompt().continues(first, answer("Bye")))
        assertFalse(next.copy(top_k = 1).toChatPrompt().continues(first, answer("Hello")))
        assertFalse(first.continues(first, answer("Hello")))
    }

    @Test
    fun rejectsInvalidRequests() {
        val bad = listOf(
            request(),
            request("assistant" to "Hi"),
            request("user" to "Hi").copy(top_p = 2f),
            request("user" to "Hi").copy(max_tokens = 0)
        )
        for (r in bad) assertThrows(IllegalArgumentException::class.java) { r.toChatPrompt() }
    }

    @Test
    fun modelNamesStayInModelsDir() {
        val dir = File("models")
        assertEquals(File(dir, "gemma 3n (int4).litertlm"), modelFile(dir, "gemma 3n (int4).litertlm"))
        for (name in listOf(null, "", "..", "../x.litertlm", "a\\b.tflite", "x.txt", "<b>.tflite")) {
            assertNull(modelFile(dir, name))
        }
    }
}
