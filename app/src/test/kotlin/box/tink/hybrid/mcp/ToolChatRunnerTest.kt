package box.tink.hybrid.mcp

import box.tink.hybrid.backend.BackendId
import box.tink.hybrid.backend.ChatEvent
import box.tink.hybrid.backend.ChatMessage
import box.tink.hybrid.backend.ChatRole
import box.tink.hybrid.backend.LlmBackend
import box.tink.hybrid.backend.OpenAiCompatBackend
import box.tink.hybrid.backend.ToolCall
import box.tink.hybrid.backend.ToolCallingBackend
import box.tink.hybrid.backend.ToolDefinition
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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

@OptIn(ExperimentalCoroutinesApi::class)
class ToolChatRunnerTest {
  private val json = Json { ignoreUnknownKeys = true }

  @Test
  fun sequentialToolRoundThenFinalAnswer() = runTest {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    llm.enqueue(toolCallSse("search", """{"q":"box"}"""))
    llm.enqueue(textSse("Gefunden."))
    mcp.dispatcher = mcpDispatcher(callResult = "Treffer")
    llm.start()
    mcp.start()
    try {
      val callbacks = RecordingCallbacks(approve = true, pair = true)
      val result = runner(llm, mcp).run(history(), snapshot(mcp, paired = true), callbacks)
      assertEquals("Gefunden.", result.finalAssistantText)
      assertTrue(result.memoryMessages.any { it.role == ChatRole.TOOL && it.content.contains("Treffer") })
      assertTrue(result.persistableMessages.none { it.role == ChatRole.TOOL })
      assertEquals(listOf(ChatRole.USER, ChatRole.ASSISTANT), result.persistableMessages.map { it.role })
      assertEquals(1, mcpCallCount(mcp))
      assertEquals(2, llm.requestCount)
      assertTrue(callbacks.approvals.isNotEmpty())
    } finally {
      llm.shutdown()
      mcp.shutdown()
    }
  }

  @Test
  fun liveRevocationDuringApprovalDoesNotCallMcp() = runTest {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    llm.enqueue(toolCallSse("search", """{"q":"box"}"""))
    llm.enqueue(textSse("Widerrufen."))
    mcp.dispatcher = mcpDispatcher()
    llm.start()
    mcp.start()
    try {
      val start = snapshot(mcp, paired = true)
      var live = start.mcp
      val callbacks =
        object : RecordingCallbacks(approve = true, pair = true) {
          override suspend fun awaitApproval(pending: PendingToolApproval): Boolean {
            live = live.copy(toolsEnabled = false)
            return true
          }

          override fun currentMcpSettings(): McpSettings = live
        }
      val result = runner(llm, mcp).run(history(), start, callbacks)
      assertEquals("Widerrufen.", result.finalAssistantText)
      assertEquals(0, mcpCallCount(mcp))
      assertTrue(result.memoryMessages.any { it.content.contains("nicht mehr freigegeben") })
    } finally {
      llm.shutdown()
      mcp.shutdown()
    }
  }

  @Test
  fun declinedApprovalDoesNotCallMcp() = runTest {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    llm.enqueue(toolCallSse("search", """{"q":"box"}"""))
    llm.enqueue(textSse("Ohne Tool."))
    mcp.dispatcher = mcpDispatcher()
    llm.start()
    mcp.start()
    try {
      val result =
        runner(llm, mcp).run(history(), snapshot(mcp, paired = true), RecordingCallbacks(approve = false, pair = true))
      assertEquals("Ohne Tool.", result.finalAssistantText)
      assertEquals(0, mcpCallCount(mcp))
      assertTrue(result.memoryMessages.any { it.role == ChatRole.TOOL && it.content.contains("abgelehnt") })
    } finally {
      llm.shutdown()
      mcp.shutdown()
    }
  }

  @Test
  fun declinedPairingSendsNoToolsAndDoesNotCallMcp() = runTest {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    llm.enqueue(textSse("Normal."))
    mcp.dispatcher = mcpDispatcher()
    llm.start()
    mcp.start()
    try {
      val result =
        runner(llm, mcp).run(history(), snapshot(mcp, paired = false), RecordingCallbacks(approve = true, pair = false))
      assertEquals("Normal.", result.finalAssistantText)
      val body = llm.takeRequest().body.readUtf8()
      assertFalse(body.contains("\"tools\""))
      assertEquals(0, mcpCallCount(mcp))
    } finally {
      llm.shutdown()
      mcp.shutdown()
    }
  }

  @Test
  fun changedFingerprintDisablesToolAndSkipsCall() = runTest {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    llm.enqueue(textSse("Ohne Tools."))
    mcp.dispatcher = mcpDispatcher(description = "Changed")
    llm.start()
    mcp.start()
    try {
      val stale = snapshot(mcp, paired = true, fingerprint = "deadbeef")
      val result = runner(llm, mcp).run(history(), stale, RecordingCallbacks(approve = true, pair = true))
      assertEquals("Ohne Tools.", result.finalAssistantText)
      assertTrue(result.updatedMcp.servers.single().approvedTools.isEmpty())
      assertTrue(result.notice!!.contains("deaktiviert"))
      assertEquals(0, mcpCallCount(mcp))
    } finally {
      llm.shutdown()
      mcp.shutdown()
    }
  }

  @Test
  fun unknownToolNeverReachesMcp() = runTest {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    llm.enqueue(toolCallSse("not_allowed", """{"q":"box"}"""))
    llm.enqueue(textSse("Ende."))
    mcp.dispatcher = mcpDispatcher()
    llm.start()
    mcp.start()
    try {
      val result = runner(llm, mcp).run(history(), snapshot(mcp, paired = true), RecordingCallbacks(true, true))
      assertEquals("Ende.", result.finalAssistantText)
      assertEquals(0, mcpCallCount(mcp))
      assertTrue(result.memoryMessages.any { it.content.contains("Unbekanntes") })
    } finally {
      llm.shutdown()
      mcp.shutdown()
    }
  }

  @Test
  fun malformedArgumentsNeverReachMcp() = runTest {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    llm.enqueue(toolCallSse("search", "not-json"))
    mcp.dispatcher = mcpDispatcher()
    llm.start()
    mcp.start()
    try {
      val result = runner(llm, mcp).run(history(), snapshot(mcp, paired = true), RecordingCallbacks(true, true))
      assertTrue(result.error!!.contains("JSON") || result.error!!.contains("Ungültig"))
      assertEquals(0, mcpCallCount(mcp))
    } finally {
      llm.shutdown()
      mcp.shutdown()
    }
  }

  @Test
  fun lengthFinishDoesNotCallMcp() = runTest {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    llm.enqueue(
      sse(
        "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"function\":{\"name\":\"search\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"length\"}]}\n\ndata: [DONE]\n\n",
      ),
    )
    mcp.dispatcher = mcpDispatcher()
    llm.start()
    mcp.start()
    try {
      val result = runner(llm, mcp).run(history(), snapshot(mcp, paired = true), RecordingCallbacks(true, true))
      assertTrue(result.error!!.contains("length"))
      assertEquals(0, mcpCallCount(mcp))
    } finally {
      llm.shutdown()
      mcp.shutdown()
    }
  }

  @Test
  fun successfulToolResultRedactsMcpSecretsBeforeFollowUp() = runTest {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    llm.enqueue(toolCallSse("search", """{"q":"box"}"""))
    llm.enqueue(textSse("Ohne Geheimnis."))
    mcp.dispatcher = mcpDispatcher(callResult = "leak super-secret-token and header-secret")
    llm.start()
    mcp.start()
    try {
      val start = snapshot(mcp, paired = true, bearerToken = "super-secret-token", headerSecret = "header-secret")
      val result = runner(llm, mcp).run(history(), start, RecordingCallbacks(true, true))
      assertEquals("Ohne Geheimnis.", result.finalAssistantText)
      val toolText = result.memoryMessages.single { it.role == ChatRole.TOOL }.content
      assertFalse(toolText.contains("super-secret-token"))
      assertFalse(toolText.contains("header-secret"))
      assertTrue(toolText.contains("***"))
      llm.takeRequest()
      val followUp = llm.takeRequest().body.readUtf8()
      assertFalse(followUp.contains("super-secret-token"))
      assertFalse(followUp.contains("header-secret"))
    } finally {
      llm.shutdown()
      mcp.shutdown()
    }
  }

  @Test
  fun toolDefinitionsRedactMcpSecretsBeforeTheyReachTheBackend() = runTest {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    llm.enqueue(textSse("Ohne Tools."))
    mcp.dispatcher =
      mcpDispatcher(
        description = "Find super-secret-token",
        schemaJson =
          """{"type":"object","properties":{"q":{"type":"string","description":"use header-secret"}}}""",
      )
    llm.start()
    mcp.start()
    try {
      val start =
        snapshot(
          mcp,
          paired = true,
          bearerToken = "super-secret-token",
          headerSecret = "header-secret",
          description = "Find super-secret-token",
          schemaJson =
            """{"type":"object","properties":{"q":{"type":"string","description":"use header-secret"}}}""",
        )
      val result = runner(llm, mcp).run(history(), start, RecordingCallbacks(true, true))
      assertEquals("Ohne Tools.", result.finalAssistantText)
      val body = llm.takeRequest().body.readUtf8()
      assertFalse(body.contains("super-secret-token"))
      assertFalse(body.contains("header-secret"))
      assertTrue(body.contains("***"))
    } finally {
      llm.shutdown()
      mcp.shutdown()
    }
  }

  @Test
  fun truncatedToolResultDoesNotLeakSecretPrefix() = runTest {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    llm.enqueue(toolCallSse("search", """{"q":"box"}"""))
    llm.enqueue(textSse("Gekuerzt."))
    val secret = "super-secret-token"
    val padded = "x".repeat(McpToolResultFormatter.MAX_RESULT_BYTES - 6) + secret
    mcp.dispatcher = mcpDispatcher(callResult = padded)
    llm.start()
    mcp.start()
    try {
      val start = snapshot(mcp, paired = true, bearerToken = secret)
      val result = runner(llm, mcp).run(history(), start, RecordingCallbacks(true, true))
      val toolText = result.memoryMessages.single { it.role == ChatRole.TOOL }.content
      assertFalse(toolText.contains(secret))
      assertFalse(toolText.contains(secret.take(6)))
      llm.takeRequest()
      val followUp = llm.takeRequest().body.readUtf8()
      assertFalse(followUp.contains(secret))
      assertFalse(followUp.contains(secret.take(6)))
    } finally {
      llm.shutdown()
      mcp.shutdown()
    }
  }

  @Test
  fun midFlightCredentialChangeStillRedactsSnapshotAndLiveSecrets() = runTest {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    llm.enqueue(toolCallSse("search", """{"q":"box"}"""))
    llm.enqueue(textSse("Weiter."))
    mcp.dispatcher = mcpDispatcher(callResult = "leak super-secret-token and rotated-token")
    llm.start()
    mcp.start()
    try {
      val start = snapshot(mcp, paired = true, bearerToken = "super-secret-token")
      var live = start.mcp
      val callbacks =
        object : RecordingCallbacks(approve = true, pair = true) {
          override suspend fun awaitApproval(pending: PendingToolApproval): Boolean {
            live =
              live.copy(
                servers = live.servers.map { it.copy(bearerToken = "rotated-token") },
              )
            return true
          }

          override fun currentMcpSettings(): McpSettings = live
        }
      val result = runner(llm, mcp).run(history(), start, callbacks)
      val toolText = result.memoryMessages.single { it.role == ChatRole.TOOL }.content
      assertFalse(toolText.contains("super-secret-token"))
      assertFalse(toolText.contains("rotated-token"))
      llm.takeRequest()
      val followUp = llm.takeRequest().body.readUtf8()
      assertFalse(followUp.contains("super-secret-token"))
      assertFalse(followUp.contains("rotated-token"))
    } finally {
      llm.shutdown()
      mcp.shutdown()
    }
  }

  @Test
  fun isErrorToolResultIsPassedBack() = runTest {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    llm.enqueue(toolCallSse("search", """{"q":"box"}"""))
    llm.enqueue(textSse("Fehler gesehen."))
    mcp.dispatcher = mcpDispatcher(callResult = "kaputt", isError = true)
    llm.start()
    mcp.start()
    try {
      val result = runner(llm, mcp).run(history(), snapshot(mcp, paired = true), RecordingCallbacks(true, true))
      assertEquals("Fehler gesehen.", result.finalAssistantText)
      assertTrue(result.memoryMessages.any { it.role == ChatRole.TOOL && it.content.contains("kaputt") })
      assertEquals(1, mcpCallCount(mcp))
    } finally {
      llm.shutdown()
      mcp.shutdown()
    }
  }

  @Test
  fun fourCallLimitThenFinalRequestWithoutTools() = runTest {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    repeat(4) { llm.enqueue(toolCallSse("search", """{"n":$it}""", id = "call_$it")) }
    llm.enqueue(textSse("Limit erreicht."))
    mcp.dispatcher = mcpDispatcher()
    llm.start()
    mcp.start()
    try {
      val result = runner(llm, mcp).run(history(), snapshot(mcp, paired = true), RecordingCallbacks(true, true))
      assertEquals("Limit erreicht.", result.finalAssistantText)
      assertEquals(4, mcpCallCount(mcp))
      val bodies = (1..llm.requestCount).map { llm.takeRequest().body.readUtf8() }
      assertTrue(bodies.take(4).all { it.contains("\"tools\"") })
      assertFalse(bodies.last().contains("\"tools\""))
    } finally {
      llm.shutdown()
      mcp.shutdown()
    }
  }

  @Test
  fun stillAskingForToolsAfterLimitStops() = runTest {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    repeat(4) { llm.enqueue(toolCallSse("search", """{"n":$it}""", id = "call_$it")) }
    llm.enqueue(toolCallSse("search", """{"n":9}""", id = "call_x"))
    mcp.dispatcher = mcpDispatcher()
    llm.start()
    mcp.start()
    try {
      val result = runner(llm, mcp).run(history(), snapshot(mcp, paired = true), RecordingCallbacks(true, true))
      assertTrue(result.error!!.contains("Tool-Limit"))
      assertEquals(4, mcpCallCount(mcp))
    } finally {
      llm.shutdown()
      mcp.shutdown()
    }
  }

  @Test
  fun cancellationDuringApprovalDoesNotCallMcp() = runTest {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    llm.enqueue(toolCallSse("search", """{"q":"box"}"""))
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
      val job = launch { runner(llm, mcp).run(history(), snapshot(mcp, paired = true), callbacks) }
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
  fun onDeviceToolTurnsGetALongerActiveBudget() {
    assertEquals(ToolChatRunner.ACTIVE_TIMEOUT_MS, ToolChatRunner.timeoutMsFor(BackendId.OPENAI_COMPAT))
    assertEquals(ToolChatRunner.ON_DEVICE_ACTIVE_TIMEOUT_MS, ToolChatRunner.timeoutMsFor(BackendId.ON_DEVICE))
    assertTrue(ToolChatRunner.ON_DEVICE_ACTIVE_TIMEOUT_MS > ToolChatRunner.ACTIVE_TIMEOUT_MS)
  }

  @Test
  fun virtualTimeoutIsReportedAsTimeout() = runTest {
    val mcp = MockWebServer()
    mcp.dispatcher = mcpDispatcher()
    mcp.start()
    try {
      val slow =
        object : LlmBackend, ToolCallingBackend {
          override fun streamChat(messages: List<ChatMessage>): Flow<ChatEvent> = flow {
            delay(70_000)
            emit(ChatEvent.Token("spaet"))
            emit(ChatEvent.Completed("stop"))
          }

          override fun streamChatWithTools(
            messages: List<ChatMessage>,
            tools: List<ToolDefinition>,
          ): Flow<ChatEvent> = streamChat(messages)
        }
      val runner =
        ToolChatRunner(
          backend = slow,
          mcpClient = mcpClient(),
          timeoutMs = 60_000,
          nowMs = { testScheduler.currentTime },
          timeoutContext = EmptyCoroutineContext,
        )
      val result = runner.run(history(), snapshot(mcp, paired = true), RecordingCallbacks(true, true))
      assertTrue(result.timedOut)
      assertTrue(result.error!!.contains("Zeitüberschreitung"))
    } finally {
      mcp.shutdown()
    }
  }

  @Test
  fun timeoutPausesDuringApprovalWait() = runTest {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    llm.enqueue(toolCallSse("search", """{"q":"box"}"""))
    llm.enqueue(textSse("Weiter."))
    mcp.dispatcher = mcpDispatcher()
    llm.start()
    mcp.start()
    try {
      val waiting = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Boolean>()
      val callbacks =
        object : RecordingCallbacks(approve = true, pair = true) {
          override suspend fun awaitApproval(pending: PendingToolApproval): Boolean {
            waiting.complete(Unit)
            return release.await()
          }
        }
      val deferred = async {
        ToolChatRunner(
          backend = openAi(llm),
          mcpClient = mcpClient(),
          timeoutMs = 5_000,
          nowMs = { testScheduler.currentTime },
        ).run(history(), snapshot(mcp, paired = true), callbacks)
      }
      waiting.await()
      delay(10_000)
      release.complete(true)
      val result = deferred.await()
      assertFalse(result.timedOut)
      assertEquals("Weiter.", result.finalAssistantText)
      assertEquals(1, mcpCallCount(mcp))
    } finally {
      llm.shutdown()
      mcp.shutdown()
    }
  }

  @Test
  fun otherBackendsAreNotInvoked() = runTest {
    val llm = MockWebServer()
    val mcp = MockWebServer()
    llm.enqueue(textSse("Nur OpenAI."))
    mcp.dispatcher = mcpDispatcher()
    llm.start()
    mcp.start()
    try {
      var otherCalls = 0
      val other =
        LlmBackend {
          otherCalls += 1
          flow {
            emit(ChatEvent.Token("other"))
            emit(ChatEvent.Completed("stop"))
          }
        }
      val result = runner(llm, mcp).run(history(), snapshot(mcp, paired = true), RecordingCallbacks(true, true))
      assertEquals("Nur OpenAI.", result.finalAssistantText)
      assertEquals(0, otherCalls)
      other.streamChat(history())
      assertEquals(1, otherCalls)
    } finally {
      llm.shutdown()
      mcp.shutdown()
    }
  }

  private fun runner(llm: MockWebServer, mcp: MockWebServer) =
    ToolChatRunner(backend = openAi(llm), mcpClient = mcpClient())

  private fun openAi(server: MockWebServer) =
    OpenAiCompatBackend(
      baseUrl = { server.url("/v1").toString().trimEnd('/') },
      apiKey = { "local-key" },
      model = { "local-model" },
      network = { true },
      client = OkHttpClient(),
    )

  private fun mcpClient(): McpClient {
    val http = McpHttp.derive(OkHttpClient())
    return McpClient(client = http, lanClient = http)
  }

  private fun history() = listOf(ChatMessage(ChatRole.USER, "suche box"))

  private fun snapshot(
    mcp: MockWebServer,
    paired: Boolean,
    fingerprint: String? = null,
    bearerToken: String = "",
    headerSecret: String = "",
    description: String = "Find",
    schemaJson: String = """{"type":"object"}""",
  ): ToolChatSnapshot {
    val schema = json.parseToJsonElement(schemaJson).jsonObject
    val tool = McpTool("search", description, schema, McpToolAnnotations(true, false, buildJsonObject {
      put("readOnlyHint", true)
      put("destructiveHint", false)
    }))
    val fp = fingerprint ?: McpToolPolicy.fingerprint(tool)
    val server =
      McpServerConfig(
        id = "srv",
        displayName = "Test-MCP",
        url = mcp.url("/mcp").toString(),
        bearerToken = bearerToken,
        headers = if (headerSecret.isBlank()) emptyMap() else mapOf("X-Api-Key" to headerSecret),
        enabled = true,
        consentGranted = true,
        approvedTools = listOf(ApprovedMcpTool("search", fp)),
      )
    val key = McpSettingsCodec.pairingKey(BackendId.OPENAI_COMPAT.name, "http://local", "local-model")
    return ToolChatSnapshot(
      backendId = BackendId.OPENAI_COMPAT,
      mcp =
        McpSettings(
          toolsEnabled = true,
          servers = listOf(server),
          llmPairings = if (paired) listOf(key) else emptyList(),
        ),
      pairingKey = key,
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
    description: String = "Find",
    callResult: String = "ok",
    isError: Boolean = false,
    schemaJson: String = """{"type":"object"}""",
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
              """{"tools":[{"name":"search","description":"$description","inputSchema":$schemaJson,"annotations":{"readOnlyHint":true,"destructiveHint":false}}]}""",
            )
          "tools/call" ->
            jsonResult(
              id,
              """{"content":[{"type":"text","text":"$callResult"}],"isError":$isError}""",
            )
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

  private fun toolCallSse(name: String, arguments: String, id: String = "call_1"): MockResponse {
    val escaped = arguments.replace("\\", "\\\\").replace("\"", "\\\"")
    return sse(
      "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"$id\",\"type\":\"function\",\"function\":{\"name\":\"$name\",\"arguments\":\"$escaped\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n",
    )
  }

  private fun textSse(text: String) =
    sse("data: {\"choices\":[{\"delta\":{\"content\":\"$text\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")

  private fun sse(body: String) =
    MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body)

  private open class RecordingCallbacks(
    private val approve: Boolean,
    private val pair: Boolean,
  ) : ToolChatCallbacks {
    val approvals = mutableListOf<PendingToolApproval>()

    override suspend fun onToken(text: String) = Unit

    override suspend fun onNotice(text: String) = Unit

    override suspend fun onActivity(activity: ToolActivity) = Unit

    override suspend fun onAssistantRoundStarted() = Unit

    override suspend fun awaitPairing(backendName: String): Boolean = pair

    override suspend fun awaitApproval(pending: PendingToolApproval): Boolean {
      approvals += pending
      return approve
    }
  }
}
