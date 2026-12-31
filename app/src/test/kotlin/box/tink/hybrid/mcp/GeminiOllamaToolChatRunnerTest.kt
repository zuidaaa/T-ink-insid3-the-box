package box.tink.hybrid.mcp

import box.tink.hybrid.backend.BackendId
import box.tink.hybrid.backend.BackendRouter
import box.tink.hybrid.backend.ChatEvent
import box.tink.hybrid.backend.ChatMessage
import box.tink.hybrid.backend.ChatRole
import box.tink.hybrid.backend.GeminiBackend
import box.tink.hybrid.backend.LlmBackend
import box.tink.hybrid.backend.OllamaLanBackend
import box.tink.hybrid.backend.ToolDefinition
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiOllamaToolChatRunnerTest {
  private val json = Json { ignoreUnknownKeys = true }

  @Test
  fun geminiSequentialToolRoundPreservesSignatureAndPersistsOnlyFinalText() = runTest {
    runRoundTrip(Kind.GEMINI)
  }

  @Test
  fun ollamaSequentialToolRoundPersistsOnlyFinalText() = runTest {
    runRoundTrip(Kind.OLLAMA)
  }

  @Test
  fun geminiFollowUpRedactsEchoedMcpSecrets() = runTest {
    assertSecretsRedacted(Kind.GEMINI)
  }

  @Test
  fun ollamaFollowUpRedactsEchoedMcpSecrets() = runTest {
    assertSecretsRedacted(Kind.OLLAMA)
  }

  @Test
  fun pairingIsDistinctPerBackend() = runTest {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    llm.enqueue(geminiText("Nur Gemini."))
    mcp.dispatcher = mcpDispatcher()
    llm.start()
    mcp.start()
    try {
      val openAiKey = McpSettingsCodec.pairingKey(BackendId.OPENAI_COMPAT.name, "http://local", "local-model")
      val geminiKey =
        McpSettingsCodec.pairingKeyFor(
          backend = BackendId.GEMINI,
          openAiBaseUrl = "http://local",
          openAiModel = "local-model",
          ollamaHost = "127.0.0.1",
          ollamaModel = "llama",
        )
      val snapshot =
        snapshot(mcp, BackendId.GEMINI, geminiKey, pairedKeys = listOf(openAiKey))
      val callbacks = RecordingCallbacks(approve = true, pair = true)
      val result = runner(Kind.GEMINI, llm, mcp).run(history(), snapshot, callbacks)
      assertEquals("Nur Gemini.", result.finalAssistantText)
      assertTrue(callbacks.paired)
      assertTrue(result.updatedMcp.llmPairings.contains(geminiKey))
      assertTrue(result.updatedMcp.llmPairings.contains(openAiKey))
    } finally {
      llm.shutdown()
      mcp.shutdown()
    }
  }

  @Test
  fun liveRevocationDuringApprovalDoesNotCallMcp() = runTest {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    llm.enqueue(geminiTool("search", """{"q":"box"}""", "sig-A"))
    llm.enqueue(geminiText("Widerrufen."))
    mcp.dispatcher = mcpDispatcher()
    llm.start()
    mcp.start()
    try {
      val key = pairing(BackendId.GEMINI)
      val start = snapshot(mcp, BackendId.GEMINI, key, pairedKeys = listOf(key))
      var live = start.mcp
      val callbacks =
        object : RecordingCallbacks(approve = true, pair = true) {
          override suspend fun awaitApproval(pending: PendingToolApproval): Boolean {
            live = live.copy(toolsEnabled = false)
            return true
          }

          override fun currentMcpSettings(): McpSettings = live
        }
      val result = runner(Kind.GEMINI, llm, mcp).run(history(), start, callbacks)
      assertEquals("Widerrufen.", result.finalAssistantText)
      assertEquals(0, mcpCallCount(mcp))
      assertTrue(result.memoryMessages.any { it.content.contains("nicht mehr freigegeben") })
    } finally {
      llm.shutdown()
      mcp.shutdown()
    }
  }

  @Test
  fun fourCallLimitThenFinalRequestWithoutTools() = runTest {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    repeat(4) { llm.enqueue(ollamaTool("search", """{"n":$it}""", id = "call_$it")) }
    llm.enqueue(ollamaText("Limit erreicht."))
    mcp.dispatcher = mcpDispatcher()
    llm.start()
    mcp.start()
    try {
      val key = pairing(BackendId.OLLAMA_LAN, llm)
      val result =
        runner(Kind.OLLAMA, llm, mcp)
          .run(history(), snapshot(mcp, BackendId.OLLAMA_LAN, key, pairedKeys = listOf(key)), RecordingCallbacks(true, true))
      assertEquals("Limit erreicht.", result.finalAssistantText)
      assertEquals(4, mcpCallCount(mcp))
      val bodies = (1..llm.requestCount).map { llm.takeRequest().body.readUtf8() }
      assertTrue(bodies.take(4).all { it.contains("\"tools\"") })
      assertFalse(bodies.last().contains("\"tools\""))
      assertTrue(result.persistableMessages.none { it.role == ChatRole.TOOL })
    } finally {
      llm.shutdown()
      mcp.shutdown()
    }
  }

  @Test
  fun cancellationDuringApprovalDoesNotCallMcp() = runTest {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    llm.enqueue(ollamaTool("search", """{"q":"box"}"""))
    mcp.dispatcher = mcpDispatcher()
    llm.start()
    mcp.start()
    try {
      val waiting = CompletableDeferred<Unit>()
      val callbacks =
        object : RecordingCallbacks(approve = true, pair = true) {
          override suspend fun awaitApproval(pending: PendingToolApproval): Boolean {
            waiting.complete(Unit)
            CompletableDeferred<Boolean>().await()
            return true
          }
        }
      val key = pairing(BackendId.OLLAMA_LAN, llm)
      val job =
        launch {
          runner(Kind.OLLAMA, llm, mcp)
            .run(history(), snapshot(mcp, BackendId.OLLAMA_LAN, key, pairedKeys = listOf(key)), callbacks)
        }
      waiting.await()
      job.cancel()
      job.join()
      assertEquals(0, mcpCallCount(mcp))
    } finally {
      llm.shutdown()
      mcp.shutdown()
    }
  }

  @Test
  fun routerDoesNotFallBackFromGeminiOrOllama() = runTest {
    val geminiServer = MockWebServer()
    val ollamaServer = MockWebServer()
    geminiServer.enqueue(geminiText("gemini"))
    ollamaServer.enqueue(MockResponse().setResponseCode(500).setBody("nope"))
    geminiServer.start()
    ollamaServer.start()
    try {
      val gemini =
        GeminiBackend(
          apiKey = { "k" },
          network = { true },
          client = OkHttpClient(),
          baseUrl = { geminiServer.url("/").toString().trimEnd('/') },
        )
      val ollama =
        OllamaLanBackend(
          host = { ollamaServer.url("/").toString().trimEnd('/') },
          model = { "llama" },
          network = { true },
          client = OkHttpClient(),
        )
      val other = RecordingBackend()
      val router =
        BackendRouter(
          mapOf(
            BackendId.GEMINI to gemini,
            BackendId.OLLAMA_LAN to ollama,
            BackendId.OPENAI_COMPAT to other,
          ),
        )
      val geminiEvents =
        router.streamChatWithTools(BackendId.GEMINI, history(), listOf(ToolDefinition("search"))).toList()
      assertTrue(geminiEvents.any { it is ChatEvent.Token && it.text == "gemini" })
      val ollamaEvents =
        router.streamChatWithTools(BackendId.OLLAMA_LAN, history(), listOf(ToolDefinition("search"))).toList()
      assertTrue(ollamaEvents.any { it is ChatEvent.Error })
      assertEquals(0, other.calls)
    } finally {
      geminiServer.shutdown()
      ollamaServer.shutdown()
    }
  }

  private suspend fun assertSecretsRedacted(kind: Kind) {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    if (kind == Kind.GEMINI) {
      llm.enqueue(geminiTool("search", """{"q":"box"}""", "sig-A"))
      llm.enqueue(geminiText("Ohne Geheimnis."))
    } else {
      llm.enqueue(ollamaTool("search", """{"q":"box"}"""))
      llm.enqueue(ollamaText("Ohne Geheimnis."))
    }
    mcp.dispatcher = mcpDispatcher(callResult = "leak super-secret-token and header-secret")
    llm.start()
    mcp.start()
    try {
      val backendId = if (kind == Kind.GEMINI) BackendId.GEMINI else BackendId.OLLAMA_LAN
      val key = pairing(backendId, llm)
      val result =
        runner(kind, llm, mcp)
          .run(
            history(),
            snapshot(
              mcp,
              backendId,
              key,
              pairedKeys = listOf(key),
              bearerToken = "super-secret-token",
              headerSecret = "header-secret",
            ),
            RecordingCallbacks(true, true),
          )
      assertEquals("Ohne Geheimnis.", result.finalAssistantText)
      val toolText = result.memoryMessages.single { it.role == ChatRole.TOOL }.content
      assertFalse(toolText.contains("super-secret-token"))
      assertFalse(toolText.contains("header-secret"))
      llm.takeRequest()
      val followUp = llm.takeRequest().body.readUtf8()
      assertFalse(followUp.contains("super-secret-token"))
      assertFalse(followUp.contains("header-secret"))
    } finally {
      llm.shutdown()
      mcp.shutdown()
    }
  }

  private suspend fun runRoundTrip(kind: Kind) {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    if (kind == Kind.GEMINI) {
      llm.enqueue(geminiTool("search", """{"q":"box"}""", "sig-A"))
      llm.enqueue(geminiText("Gefunden."))
    } else {
      llm.enqueue(ollamaTool("search", """{"q":"box"}"""))
      llm.enqueue(ollamaText("Gefunden."))
    }
    mcp.dispatcher = mcpDispatcher(callResult = "Treffer")
    llm.start()
    mcp.start()
    try {
      val backendId = if (kind == Kind.GEMINI) BackendId.GEMINI else BackendId.OLLAMA_LAN
      val key = pairing(backendId, llm)
      val result =
        runner(kind, llm, mcp)
          .run(history(), snapshot(mcp, backendId, key, pairedKeys = listOf(key)), RecordingCallbacks(true, true))
      assertEquals("Gefunden.", result.finalAssistantText)
      assertTrue(result.memoryMessages.any { it.role == ChatRole.TOOL && it.content.contains("Treffer") })
      assertTrue(result.persistableMessages.none { it.role == ChatRole.TOOL })
      assertEquals(listOf(ChatRole.USER, ChatRole.ASSISTANT), result.persistableMessages.map { it.role })
      assertEquals(1, mcpCallCount(mcp))
      assertEquals(2, llm.requestCount)
      if (kind == Kind.GEMINI) {
        llm.takeRequest()
        val followUp = llm.takeRequest().body.readUtf8()
        assertTrue(followUp.contains("sig-A"))
        assertTrue(followUp.contains("functionResponse"))
      } else {
        llm.takeRequest()
        val followUp = llm.takeRequest().body.readUtf8()
        assertTrue(followUp.contains("\"role\":\"tool\"") || followUp.contains("\"role\": \"tool\""))
      }
    } finally {
      llm.shutdown()
      mcp.shutdown()
    }
  }

  private fun runner(kind: Kind, llm: MockWebServer, mcp: MockWebServer) =
    ToolChatRunner(backend = backend(kind, llm), mcpClient = mcpClient())

  private fun backend(kind: Kind, server: MockWebServer): LlmBackend =
    if (kind == Kind.GEMINI) {
      GeminiBackend(
        apiKey = { "gemini-key" },
        network = { true },
        client = OkHttpClient(),
        baseUrl = { server.url("/").toString().trimEnd('/') },
      )
    } else {
      OllamaLanBackend(
        host = { server.url("/").toString().trimEnd('/') },
        model = { "llama" },
        network = { true },
        client = OkHttpClient(),
      )
    }

  private fun pairing(backend: BackendId, llm: MockWebServer? = null): String =
    McpSettingsCodec.pairingKeyFor(
      backend = backend,
      openAiBaseUrl = "http://local",
      openAiModel = "local-model",
      ollamaHost = llm?.url("/")?.toString()?.trimEnd('/') ?: "127.0.0.1",
      ollamaModel = "llama",
    )

  private fun mcpClient(): McpClient {
    val http = McpHttp.derive(OkHttpClient())
    return McpClient(client = http, lanClient = http)
  }

  private fun history() = listOf(ChatMessage(ChatRole.USER, "suche box"))

  private fun snapshot(
    mcp: MockWebServer,
    backendId: BackendId,
    pairingKey: String,
    pairedKeys: List<String>,
    bearerToken: String = "",
    headerSecret: String = "",
  ): ToolChatSnapshot {
    val tool =
      McpTool(
        "search",
        "Find",
        buildJsonObject { put("type", "object") },
        McpToolAnnotations(
          true,
          false,
          buildJsonObject {
            put("readOnlyHint", true)
            put("destructiveHint", false)
          },
        ),
      )
    val server =
      McpServerConfig(
        id = "srv",
        displayName = "Test-MCP",
        url = mcp.url("/mcp").toString(),
        bearerToken = bearerToken,
        headers = if (headerSecret.isBlank()) emptyMap() else mapOf("X-Api-Key" to headerSecret),
        enabled = true,
        consentGranted = true,
        approvedTools = listOf(ApprovedMcpTool("search", McpToolPolicy.fingerprint(tool))),
      )
    return ToolChatSnapshot(
      backendId = backendId,
      mcp = McpSettings(toolsEnabled = true, servers = listOf(server), llmPairings = pairedKeys),
      pairingKey = pairingKey,
    )
  }

  private fun mcpCallCount(server: MockWebServer): Int {
    var count = 0
    repeat(server.requestCount) {
      val body = server.takeRequest().body.clone().readUtf8()
      if (methodOf(body) == "tools/call") count += 1
    }
    return count
  }

  private fun mcpDispatcher(
    callResult: String = "ok",
  ): Dispatcher =
    object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse {
        val body = request.body.clone().readUtf8()
        val method = methodOf(body)
        val id = idOf(body)
        return when (method) {
          "initialize" ->
            jsonResult(
              id,
              """{"protocolVersion":"2025-06-18","capabilities":{},"serverInfo":{"name":"test","version":"1"}}""",
            )
          "notifications/initialized" -> MockResponse().setResponseCode(202)
          "tools/list" ->
            jsonResult(
              id,
              """{"tools":[{"name":"search","description":"Find","inputSchema":{"type":"object"},"annotations":{"readOnlyHint":true,"destructiveHint":false}}]}""",
            )
          "tools/call" ->
            jsonResult(id, """{"content":[{"type":"text","text":"$callResult"}],"isError":false}""")
          else -> MockResponse().setResponseCode(400)
        }
      }
    }

  private fun jsonResult(id: Int?, result: String): MockResponse =
    MockResponse()
      .setHeader("Content-Type", "application/json")
      .setHeader(McpClient.HEADER_SESSION, "session-1")
      .setBody("""{"jsonrpc":"2.0","id":$id,"result":$result}""")

  private fun methodOf(body: String): String =
    json.parseToJsonElement(body).jsonObject["method"]!!.jsonPrimitive.content

  private fun idOf(body: String): Int? =
    json.parseToJsonElement(body).jsonObject["id"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
      ?: json.parseToJsonElement(body).jsonObject["id"]?.jsonPrimitive?.int

  private fun geminiTool(name: String, arguments: String, signature: String): MockResponse =
    sse(
      """data: {"candidates":[{"content":{"parts":[{"functionCall":{"name":"$name","args":$arguments},"thoughtSignature":"$signature"}]},"finishReason":"STOP"}]}""" + "\n\n",
    )

  private fun geminiText(text: String) =
    sse("""data: {"candidates":[{"content":{"parts":[{"text":"$text"}]},"finishReason":"STOP"}]}""" + "\n\n")

  private fun ollamaTool(name: String, arguments: String, id: String? = null): MockResponse {
    val idJson = if (id == null) "" else """"id":"$id","""
    return ndjson(
      """{"message":{"role":"assistant","content":"","tool_calls":[{$idJson"function":{"name":"$name","arguments":$arguments}}]},"done":false}
{"message":{"role":"assistant","content":""},"done":true}
""",
    )
  }

  private fun ollamaText(text: String) =
    ndjson("""{"message":{"role":"assistant","content":"$text"},"done":true}""" + "\n")

  private fun sse(body: String) =
    MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body)

  private fun ndjson(body: String) =
    MockResponse().setHeader("Content-Type", "application/x-ndjson").setBody(body)

  private enum class Kind { GEMINI, OLLAMA }

  private open class RecordingCallbacks(
    private val approve: Boolean,
    private val pair: Boolean,
  ) : ToolChatCallbacks {
    var paired = false

    override suspend fun onToken(text: String) = Unit

    override suspend fun onNotice(text: String) = Unit

    override suspend fun onActivity(activity: ToolActivity) = Unit

    override suspend fun onAssistantRoundStarted() = Unit

    override suspend fun awaitPairing(backendName: String): Boolean {
      paired = true
      return pair
    }

    override suspend fun awaitApproval(pending: PendingToolApproval): Boolean = approve
  }

  private class RecordingBackend : LlmBackend {
    var calls = 0

    override fun streamChat(messages: List<ChatMessage>): Flow<ChatEvent> = flow {
      calls += 1
      emit(ChatEvent.Token("other"))
      emit(ChatEvent.Completed("stop"))
    }
  }
}
