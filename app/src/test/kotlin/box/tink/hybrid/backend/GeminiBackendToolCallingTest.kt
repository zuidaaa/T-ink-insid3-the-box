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

class GeminiBackendToolCallingTest {
  private val json = Json { ignoreUnknownKeys = true }

  @Test
  fun streamChatDoesNotSendTools() = runTest {
    val server = MockWebServer()
    server.enqueue(sse("""data: {"candidates":[{"content":{"parts":[{"text":"Hallo"}]}}]}""" + "\n\n"))
    server.start()
    try {
      val events = backend(server).streamChat(listOf(ChatMessage(ChatRole.USER, "hi"))).toList()
      assertTrue(events.any { it is ChatEvent.Token && it.text == "Hallo" })
      val recorded = server.takeRequest()
      assertTrue(recorded.path!!.contains("streamGenerateContent"))
      val body = json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
      assertFalse(body.containsKey("tools"))
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun serializesFunctionDeclarationsAndParsesStreamedCall() = runTest {
    val server = MockWebServer()
    server.enqueue(
      sse(
        """
        data: {"candidates":[{"content":{"parts":[{"functionCall":{"name":"search","args":{"q":"box"},"id":"fc_1"},"thoughtSignature":"sig-A"}]},"finishReason":"STOP"}]}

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
      assertEquals("sig-A", toolEvent.calls.single().thoughtSignature)
      val body = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
      val declaration =
        body["tools"]!!.jsonArray.single().jsonObject["functionDeclarations"]!!.jsonArray.single().jsonObject
      assertEquals("search", declaration["name"]!!.jsonPrimitive.content)
      assertTrue(declaration.containsKey("parametersJsonSchema"))
      assertFalse(declaration.containsKey("parameters"))
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun sendsMcpJsonSchemaKeysThroughParametersJsonSchema() = runTest {
    val server = MockWebServer()
    server.enqueue(sse("""data: {"candidates":[{"content":{"parts":[{"text":"ok"}]},"finishReason":"STOP"}]}""" + "\n\n"))
    server.start()
    try {
      val schema =
        json.parseToJsonElement(
          """{"${"$"}schema":"https://json-schema.org/draft/2020-12/schema","type":"object","additionalProperties":false,"properties":{"q":{"anyOf":[{"type":"string"},{"type":"null"}]}}}""",
        ).jsonObject
      backend(server)
        .streamChatWithTools(
          listOf(ChatMessage(ChatRole.USER, "suche")),
          listOf(ToolDefinition("search", "Find", schema)),
        )
        .toList()
      val declaration =
        json.parseToJsonElement(server.takeRequest().body.readUtf8())
          .jsonObject["tools"]!!
          .jsonArray.single()
          .jsonObject["functionDeclarations"]!!
          .jsonArray.single()
          .jsonObject
      val sent = declaration["parametersJsonSchema"]!!.jsonObject
      assertEquals("object", sent["type"]!!.jsonPrimitive.content)
      assertTrue(sent.containsKey("additionalProperties"))
      assertTrue(sent.containsKey("\$schema"))
      assertFalse(declaration.containsKey("parameters"))
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun preservesThoughtSignatureAndFunctionResponseOnFollowUp() = runTest {
    val server = MockWebServer()
    server.enqueue(sse("""data: {"candidates":[{"content":{"parts":[{"text":"fertig"}]},"finishReason":"STOP"}]}""" + "\n\n"))
    server.start()
    try {
      backend(server)
        .streamChatWithTools(
          listOf(
            ChatMessage(ChatRole.USER, "suche"),
            ChatMessage(
              ChatRole.ASSISTANT,
              "",
              toolCalls = listOf(ToolCall("fc_1", "search", """{"q":"box"}""", thoughtSignature = "sig-A")),
            ),
            ChatMessage(ChatRole.TOOL, "Treffer", toolCallId = "fc_1", name = "search"),
          ),
          listOf(ToolDefinition("search")),
        )
        .toList()
      val contents = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject["contents"]!!.jsonArray
      val modelParts = contents[1].jsonObject["parts"]!!.jsonArray
      assertEquals("model", contents[1].jsonObject["role"]!!.jsonPrimitive.content)
      assertEquals("sig-A", modelParts.single().jsonObject["thoughtSignature"]!!.jsonPrimitive.content)
      assertEquals("search", modelParts.single().jsonObject["functionCall"]!!.jsonObject["name"]!!.jsonPrimitive.content)
      val response = contents[2].jsonObject["parts"]!!.jsonArray.single().jsonObject["functionResponse"]!!.jsonObject
      assertEquals("user", contents[2].jsonObject["role"]!!.jsonPrimitive.content)
      assertEquals("search", response["name"]!!.jsonPrimitive.content)
      assertEquals("fc_1", response["id"]!!.jsonPrimitive.content)
      assertEquals("Treffer", response["response"]!!.jsonObject["result"]!!.jsonPrimitive.content)
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun malformedFunctionCallIsRejected() = runTest {
    val server = MockWebServer()
    server.enqueue(
      sse(
        """data: {"candidates":[{"content":{"parts":[{"functionCall":{"args":{}}}]},"finishReason":"STOP"}]}""" + "\n\n",
      ),
    )
    server.start()
    try {
      val events =
        backend(server)
          .streamChatWithTools(listOf(ChatMessage(ChatRole.USER, "hi")), listOf(ToolDefinition("search")))
          .toList()
      assertTrue(events.any { it is ChatEvent.Error })
      assertFalse(events.any { it is ChatEvent.ToolCalls })
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun maxTokensRejectsToolCalls() = runTest {
    val server = MockWebServer()
    server.enqueue(
      sse(
        """data: {"candidates":[{"content":{"parts":[{"functionCall":{"name":"search","args":{}}}]},"finishReason":"MAX_TOKENS"}]}""" + "\n\n",
      ),
    )
    server.start()
    try {
      val events =
        backend(server)
          .streamChatWithTools(listOf(ChatMessage(ChatRole.USER, "hi")), listOf(ToolDefinition("search")))
          .toList()
      assertTrue(events.any { it is ChatEvent.Error && it.message.contains("MAX_TOKENS") })
      assertFalse(events.any { it is ChatEvent.ToolCalls })
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun streamChatRejectsToolMessages() = runTest {
    val events =
      GeminiBackend(apiKey = { "k" }, network = { true }, client = OkHttpClient())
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
    GeminiBackend(
      apiKey = { "gemini-key" },
      network = { true },
      client = OkHttpClient(),
      baseUrl = { server.url("/").toString().trimEnd('/') },
    )

  private fun sse(body: String) =
    MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body)
}
