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

class OllamaLanToolCallingTest {
  private val json = Json { ignoreUnknownKeys = true }

  @Test
  fun streamChatDoesNotSendTools() = runTest {
    val server = MockWebServer()
    server.enqueue(ndjson("""{"message":{"role":"assistant","content":"Hallo"},"done":true}"""))
    server.start()
    try {
      val events = backend(server).streamChat(listOf(ChatMessage(ChatRole.USER, "hi"))).toList()
      assertTrue(events.any { it is ChatEvent.Token && it.text == "Hallo" })
      val recorded = server.takeRequest()
      assertEquals("/api/chat", recorded.path)
      val body = json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
      assertFalse(body.containsKey("tools"))
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun serializesToolsAndParsesStreamedCallWithoutId() = runTest {
    val server = MockWebServer()
    server.enqueue(
      ndjson(
        """
        {"message":{"role":"assistant","content":"","tool_calls":[{"function":{"name":"search","arguments":{"q":"box"}}}]},"done":false}
        {"message":{"role":"assistant","content":""},"done":true,"done_reason":"stop"}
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
      assertEquals("call_0_search", toolEvent.calls.single().id)
      assertEquals("""{"q":"box"}""", toolEvent.calls.single().arguments)
      val body = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
      assertEquals("search", body["tools"]!!.jsonArray.single().jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun serializesAssistantToolCallsAndToolRole() = runTest {
    val server = MockWebServer()
    server.enqueue(ndjson("""{"message":{"role":"assistant","content":"fertig"},"done":true}"""))
    server.start()
    try {
      backend(server)
        .streamChatWithTools(
          listOf(
            ChatMessage(ChatRole.USER, "suche"),
            ChatMessage(
              ChatRole.ASSISTANT,
              "",
              toolCalls = listOf(ToolCall("call_0_search", "search", """{"q":"box"}""")),
            ),
            ChatMessage(ChatRole.TOOL, "Treffer", toolCallId = "call_0_search", name = "search"),
          ),
          listOf(ToolDefinition("search")),
        )
        .toList()
      val messages = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject["messages"]!!.jsonArray
      assertEquals("assistant", messages[1].jsonObject["role"]!!.jsonPrimitive.content)
      assertEquals("call_0_search", messages[1].jsonObject["tool_calls"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content)
      assertEquals("tool", messages[2].jsonObject["role"]!!.jsonPrimitive.content)
      assertEquals("search", messages[2].jsonObject["tool_name"]!!.jsonPrimitive.content)
      assertEquals("call_0_search", messages[2].jsonObject["tool_call_id"]!!.jsonPrimitive.content)
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun publicHttpHostIsRejectedWithoutFallback() = runTest {
    val events =
      OllamaLanBackend(
          host = { "http://example.com" },
          model = { "llama" },
          network = { true },
          client = OkHttpClient(),
        )
        .streamChatWithTools(listOf(ChatMessage(ChatRole.USER, "hi")), listOf(ToolDefinition("search")))
        .toList()
    assertTrue(events.single() is ChatEvent.Error)
    assertTrue((events.single() as ChatEvent.Error).message.contains("HTTPS") || (events.single() as ChatEvent.Error).message.contains("Cleartext"))
  }

  @Test
  fun loopbackUsesDefaultClientRatherThanLanClient() = runTest {
    val server = MockWebServer()
    server.enqueue(ndjson("""{"message":{"role":"assistant","content":"ok"},"done":true}"""))
    server.start()
    try {
      val lanClient =
        OkHttpClient.Builder()
          .addInterceptor { error("LAN-Client darf für Loopback nicht verwendet werden.") }
          .build()
      val events =
        OllamaLanBackend(
            host = { server.url("/").toString().trimEnd('/') },
            model = { "llama" },
            network = { true },
            client = OkHttpClient(),
            lanClient = lanClient,
          )
          .streamChatWithTools(listOf(ChatMessage(ChatRole.USER, "hi")), listOf(ToolDefinition("search")))
          .toList()
      assertTrue(events.any { it is ChatEvent.Token && it.text == "ok" })
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun streamChatRejectsToolMessages() = runTest {
    val events =
      OllamaLanBackend({ "127.0.0.1" }, { "llama" }, { true }, OkHttpClient())
        .streamChat(
          listOf(
            ChatMessage(ChatRole.USER, "hi"),
            ChatMessage(ChatRole.TOOL, "x", toolCallId = "1", name = "search"),
          ),
        )
        .toList()
    assertTrue(events.single() is ChatEvent.Error)
  }

  private fun backend(server: MockWebServer) =
    OllamaLanBackend(
      host = { server.url("/").toString().trimEnd('/') },
      model = { "llama" },
      network = { true },
      client = OkHttpClient(),
    )

  private fun ndjson(body: String) =
    MockResponse().setHeader("Content-Type", "application/x-ndjson").setBody(body)
}
