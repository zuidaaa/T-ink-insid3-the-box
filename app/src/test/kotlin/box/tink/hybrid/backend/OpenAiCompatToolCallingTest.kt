package box.tink.hybrid.backend

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiCompatToolCallingTest {
  private val json = Json { ignoreUnknownKeys = true }

  @Test
  fun streamChatDoesNotSendTools() = runTest {
    val server = MockWebServer()
    server.enqueue(sse("data: {\"choices\":[{\"delta\":{\"content\":\"Hallo\"}}]}\n\ndata: [DONE]\n\n"))
    server.start()
    try {
      val events = backend(server).streamChat(listOf(ChatMessage(ChatRole.USER, "hi"))).toList()
      assertTrue(events.any { it is ChatEvent.Token && it.text == "Hallo" })
      val body = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
      assertFalse(body.containsKey("tools"))
      assertFalse(body.containsKey("parallel_tool_calls"))
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun fragmentedToolCallsAreEmittedOnce() = runTest {
    val server = MockWebServer()
    server.enqueue(
      sse(
        """
        data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"search","arguments":"{\"q\":"}}]}}]}

        data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"box\"}"}}]}}]}

        data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}

        data: [DONE]

        """.trimIndent() + "\n",
      ),
    )
    server.start()
    try {
      val events =
        backend(server)
          .streamChatWithTools(
            listOf(ChatMessage(ChatRole.USER, "suche")),
            listOf(ToolDefinition("search", "Find", json.parseToJsonElement("""{"type":"object"}""").jsonObject)),
          )
          .toList()
      val toolEvent = events.filterIsInstance<ChatEvent.ToolCalls>().single()
      assertEquals("search", toolEvent.calls.single().name)
      assertEquals("""{"q":"box"}""", toolEvent.calls.single().arguments)
      val body = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
      assertEquals("false", body["parallel_tool_calls"]!!.jsonPrimitive.content)
      assertEquals("search", body["tools"]!!.jsonArray.single().jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun serializesAssistantToolCallsAndToolResults() = runTest {
    val server = MockWebServer()
    server.enqueue(sse("data: {\"choices\":[{\"delta\":{\"content\":\"fertig\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"))
    server.start()
    try {
      backend(server)
        .streamChatWithTools(
          listOf(
            ChatMessage(ChatRole.USER, "suche"),
            ChatMessage(
              ChatRole.ASSISTANT,
              "",
              toolCalls = listOf(ToolCall("call_1", "search", """{"q":"box"}""")),
            ),
            ChatMessage(ChatRole.TOOL, "Treffer", toolCallId = "call_1", name = "search"),
          ),
          listOf(ToolDefinition("search")),
        )
        .toList()
      val messages = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject["messages"]!!.jsonArray
      assertEquals("assistant", messages[1].jsonObject["role"]!!.jsonPrimitive.content)
      assertEquals("call_1", messages[1].jsonObject["tool_calls"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content)
      assertEquals("tool", messages[2].jsonObject["role"]!!.jsonPrimitive.content)
      assertEquals("call_1", messages[2].jsonObject["tool_call_id"]!!.jsonPrimitive.content)
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun lengthFinishRejectsToolCalls() = runTest {
    val server = MockWebServer()
    server.enqueue(
      sse(
        "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"function\":{\"name\":\"search\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"length\"}]}\n\ndata: [DONE]\n\n",
      ),
    )
    server.start()
    try {
      val events =
        backend(server)
          .streamChatWithTools(listOf(ChatMessage(ChatRole.USER, "hi")), listOf(ToolDefinition("search")))
          .toList()
      assertTrue(events.any { it is ChatEvent.Error && it.message.contains("length") })
      assertFalse(events.any { it is ChatEvent.ToolCalls })
    } finally {
      server.shutdown()
    }
  }

  private fun backend(server: MockWebServer) =
    OpenAiCompatBackend(
      baseUrl = { server.url("/v1").toString().trimEnd('/') },
      apiKey = { "local-key" },
      model = { "local-model" },
      network = { true },
      client = OkHttpClient(),
    )

  private fun sse(body: String) =
    MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body)
}
