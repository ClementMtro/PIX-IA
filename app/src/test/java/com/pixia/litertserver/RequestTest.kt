package com.pixia.litertserver

import com.pixia.litertserver.ktor.ChatCompletionRequest
import com.pixia.litertserver.ktor.Message
import com.pixia.litertserver.litert.toChatPrompt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RequestTest {
    private fun request(vararg messages: Pair<String, String>) =
        ChatCompletionRequest(messages = messages.map { Message(it.first, it.second) })

    @Test
    fun convertsMessages() {
        val prompt = request(
            "system" to "Be brief", "user" to "Hi", "assistant" to "Hello", "tool" to "42", "user" to "So?"
        ).toChatPrompt()
        assertEquals("Be brief", prompt.system)
        assertEquals(listOf("Hi", "Hello"), prompt.history.map { it.toString() })
        assertEquals("[Tool Result] 42\n\nSo?", prompt.last.toString())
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
        assertTrue(next.toChatPrompt().continues(first, "Hello\n"))
        assertFalse(next.toChatPrompt().continues(first, "Bye"))
        assertFalse(next.copy(top_k = 1).toChatPrompt().continues(first, "Hello"))
        assertFalse(first.continues(first, "Hello"))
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
