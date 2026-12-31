package box.tink.hybrid.mcp

import kotlinx.coroutines.test.runTest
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
import org.junit.Assert.fail
import org.junit.Test

class McpClientTest {
  private val json = Json { ignoreUnknownKeys = true }

  @Test
  fun jsonInitializeListAndSessionHeaders() = runTest {
    val server = MockWebServer()
    server.dispatcher = jsonRpcDispatcher()
    server.start()
    try {
      val client = mcpClient()
      val config = config(server)
      val result = client.discoverTools(config)
      assertEquals(1, result.tools.size)
      assertEquals("search", result.tools.single().tool.name)
      assertTrue(result.tools.single().eligible)
      assertFalse(result.tools.single().approved)

      val initialize = server.takeRequest()
      assertEquals("application/json", initialize.getHeader("Content-Type")?.substringBefore(";"))
      assertTrue(initialize.getHeader("Accept")!!.contains("application/json"))
      assertTrue(initialize.getHeader("Accept")!!.contains("text/event-stream"))
      assertEquals(null, initialize.getHeader(McpClient.HEADER_SESSION))
      assertEquals(null, initialize.getHeader(McpClient.HEADER_PROTOCOL))

      val initialized = server.takeRequest()
      assertEquals("session-1", initialized.getHeader(McpClient.HEADER_SESSION))
      assertEquals("2025-06-18", initialized.getHeader(McpClient.HEADER_PROTOCOL))
      assertEquals("notifications/initialized", methodOf(initialized))

      val list = server.takeRequest()
      assertEquals("tools/list", methodOf(list))
      assertEquals("session-1", list.getHeader(McpClient.HEADER_SESSION))
      assertEquals("2025-06-18", list.getHeader(McpClient.HEADER_PROTOCOL))
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun sseResponsesAndPaginationAreSupported() = runTest {
    val server = MockWebServer()
    server.dispatcher =
      object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          val body = request.body.clone().readUtf8()
          val method = methodOf(body)
          val id = idOf(body)
          return when (method) {
            "initialize" ->
              sse(
                """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-06-18","capabilities":{},"serverInfo":{"name":"test","version":"1"}}}""",
                session = true,
              )
            "notifications/initialized" -> MockResponse().setResponseCode(202)
            "tools/list" -> {
              val cursor = cursorOf(body)
              if (cursor == null) {
                jsonResult(
                  id,
                  """{"tools":[${toolJson("one")}],"nextCursor":"page-2"}""",
                )
              } else {
                sse("""{"jsonrpc":"2.0","id":$id,"result":{"tools":[${toolJson("two")}]}}""")
              }
            }
            else -> MockResponse().setResponseCode(400)
          }
        }
      }
    server.start()
    try {
      val result = mcpClient().discoverTools(config(server))
      assertEquals(listOf("one", "two"), result.tools.map { it.tool.name })
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun sseIgnoresUnrelatedMessagesUntilMatchingId() = runTest {
    val server = MockWebServer()
    server.dispatcher =
      object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          val body = request.body.clone().readUtf8()
          val method = methodOf(body)
          val id = idOf(body)
          return when (method) {
            "initialize" ->
              MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setHeader(McpClient.HEADER_SESSION, "session-1")
                .setBody(
                  """
                  data: {"jsonrpc":"2.0","method":"notifications/progress","params":{}}

                  data: {"jsonrpc":"2.0","id":999,"result":{"protocolVersion":"ignored"}}

                  data: {"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-06-18","capabilities":{},"serverInfo":{"name":"test","version":"1"}}}

                  data: {"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"should-not-be-needed"}}

                  """.trimIndent(),
                )
            "notifications/initialized" -> MockResponse().setResponseCode(202)
            "tools/list" -> jsonResult(id, """{"tools":[${toolJson("search")}]}""")
            else -> MockResponse().setResponseCode(400)
          }
        }
      }
    server.start()
    try {
      val result = mcpClient().discoverTools(config(server))
      assertEquals("search", result.tools.single().tool.name)
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun http404OnExistingSessionReinitializesDiscovery() = runTest {
    val server = MockWebServer()
    var listCalls = 0
    var initializeCalls = 0
    server.dispatcher =
      object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          val body = request.body.clone().readUtf8()
          return when (methodOf(body)) {
            "initialize" -> {
              initializeCalls += 1
              jsonResult(
                idOf(body),
                """{"protocolVersion":"2025-06-18","capabilities":{},"serverInfo":{"name":"test","version":"1"}}""",
                session = "session-$initializeCalls",
              )
            }
            "notifications/initialized" -> MockResponse().setResponseCode(202)
            "tools/list" -> {
              listCalls += 1
              if (listCalls == 1) {
                MockResponse().setResponseCode(404).setBody("gone")
              } else {
                jsonResult(idOf(body), """{"tools":[${toolJson("search")}]}""")
              }
            }
            else -> MockResponse().setResponseCode(400)
          }
        }
      }
    server.start()
    try {
      val result = mcpClient().discoverTools(config(server))
      assertEquals("search", result.tools.single().tool.name)
      assertEquals(2, initializeCalls)
      assertEquals(2, listCalls)
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun unauthorizedIsReportedWithoutLeakingToken() = runTest {
    val server = MockWebServer()
    server.enqueue(MockResponse().setResponseCode(401).setBody("token super-secret-token rejected"))
    server.start()
    try {
      val config = config(server).copy(bearerToken = "super-secret-token")
      try {
        mcpClient().discoverTools(config)
        fail("expected failure")
      } catch (e: Exception) {
        assertTrue(e.message!!.contains("401"))
        assertFalse(e.message!!.contains("super-secret-token"))
      }
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun oversizedResponseIsRejected() = runTest {
    val server = MockWebServer()
    server.enqueue(
      MockResponse()
        .setHeader("Content-Type", "application/json")
        .setBody("x".repeat(McpHttp.MAX_RESPONSE_BYTES + 8)),
    )
    server.start()
    try {
      try {
        mcpClient().discoverTools(config(server))
        fail("expected failure")
      } catch (e: Exception) {
        assertTrue(e.message!!.contains("64 KB") || e.message!!.contains("überschreitet"))
      }
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun redirectsAreNotFollowed() = runTest {
    val first = MockWebServer()
    val second = MockWebServer()
    second.enqueue(MockResponse().setBody("should-not-be-called"))
    second.start()
    first.enqueue(
      MockResponse()
        .setResponseCode(302)
        .addHeader("Location", second.url("/mcp").toString()),
    )
    first.start()
    try {
      try {
        mcpClient().discoverTools(config(first))
        fail("expected failure")
      } catch (e: Exception) {
        assertTrue(e.message!!.contains("Weiterleitung") || e.message!!.contains("302"))
      }
      assertEquals(0, second.requestCount)
    } finally {
      first.shutdown()
      second.shutdown()
    }
  }

  @Test
  fun changingServerUrlStartsANewSession() = runTest {
    val first = MockWebServer()
    val second = MockWebServer()
    first.dispatcher = jsonRpcDispatcher("session-a", "one")
    second.dispatcher = jsonRpcDispatcher("session-b", "two")
    first.start()
    second.start()
    try {
      val client = mcpClient()
      val firstResult = client.discoverTools(config(first).copy(id = "srv"))
      assertEquals("one", firstResult.tools.single().tool.name)
      first.takeRequest()
      first.takeRequest()
      first.takeRequest()

      val secondResult = client.discoverTools(config(second).copy(id = "srv"))
      assertEquals("two", secondResult.tools.single().tool.name)
      val initialize = second.takeRequest()
      assertEquals("initialize", methodOf(initialize.body.clone().readUtf8()))
      assertEquals(null, initialize.getHeader(McpClient.HEADER_SESSION))
      val initialized = second.takeRequest()
      assertEquals("session-b", initialized.getHeader(McpClient.HEADER_SESSION))
    } finally {
      first.shutdown()
      second.shutdown()
    }
  }

  @Test
  fun oversizedSseLineIsRejectedBeforeBuffering() = runTest {
    val server = MockWebServer()
    val huge = "x".repeat(McpHttp.MAX_RESPONSE_BYTES + 32)
    server.enqueue(
      MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody("data: $huge\n\n"),
    )
    server.start()
    try {
      try {
        mcpClient().discoverTools(config(server))
        fail("expected failure")
      } catch (e: Exception) {
        assertTrue(e.message!!.contains("überschreitet"))
      }
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun toolsCallHonorsAllowlistAndDoesNotRetryAfter404() = runTest {
    val server = MockWebServer()
    var callCount = 0
    server.dispatcher =
      object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          val body = request.body.clone().readUtf8()
          return when (methodOf(body)) {
            "initialize" ->
              jsonResult(
                idOf(body),
                """{"protocolVersion":"2025-06-18","capabilities":{},"serverInfo":{"name":"test","version":"1"}}""",
                session = "session-1",
              )
            "notifications/initialized" -> MockResponse().setResponseCode(202)
            "tools/list" -> jsonResult(idOf(body), """{"tools":[${toolJson("search")}]}""")
            "tools/call" -> {
              callCount += 1
              MockResponse().setResponseCode(404).setBody("expired")
            }
            else -> MockResponse().setResponseCode(400)
          }
        }
      }
    server.start()
    try {
      val client = mcpClient()
      val discovered = client.discoverTools(config(server))
      val tool = discovered.tools.single().tool
      val approved =
        config(server).copy(
          approvedTools = listOf(ApprovedMcpTool(tool.name, McpToolPolicy.fingerprint(tool))),
        )
      try {
        client.callTool(config(server), "search")
        fail("unapproved call should fail")
      } catch (e: Exception) {
        assertTrue(e.message!!.contains("nicht freigegeben"))
      }
      try {
        client.callTool(approved, "search", buildJsonObject { put("q", "hi") })
        fail("404 should not retry tools/call")
      } catch (e: Exception) {
        assertTrue(e.message!!.contains("nicht wiederholt"))
      }
      assertEquals(1, callCount)
    } finally {
      server.shutdown()
    }
  }

  private fun mcpClient(): McpClient {
    val http = McpHttp.derive(OkHttpClient())
    return McpClient(client = http, lanClient = http)
  }

  private fun config(server: MockWebServer): McpServerConfig =
    McpServerConfig(
      id = "srv",
      displayName = "Test",
      url = server.url("/mcp").toString(),
    )

  private fun jsonRpcDispatcher(
    session: String = "session-1",
    toolName: String = "search",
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
              session = session,
            )
          "notifications/initialized" -> MockResponse().setResponseCode(202)
          "tools/list" -> jsonResult(id, """{"tools":[${toolJson(toolName)}]}""")
          else -> MockResponse().setResponseCode(400)
        }
      }
    }

  private fun jsonResult(id: Int?, result: String, session: String? = null): MockResponse {
    val response =
      MockResponse()
        .setHeader("Content-Type", "application/json")
        .setBody("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
    if (session != null) response.setHeader(McpClient.HEADER_SESSION, session)
    return response
  }

  private fun sse(payload: String, session: Boolean = false): MockResponse {
    val response =
      MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody("data: $payload\n\n")
    if (session) response.setHeader(McpClient.HEADER_SESSION, "session-1")
    return response
  }

  private fun toolJson(name: String): String =
    """{"name":"$name","description":"Find","inputSchema":{"type":"object"},"annotations":{"readOnlyHint":true,"destructiveHint":false}}"""

  private fun methodOf(request: RecordedRequest): String = methodOf(request.body.clone().readUtf8())

  private fun methodOf(body: String): String =
    json.parseToJsonElement(body).jsonObject["method"]!!.jsonPrimitive.content

  private fun idOf(body: String): Int? =
    json.parseToJsonElement(body).jsonObject["id"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
      ?: json.parseToJsonElement(body).jsonObject["id"]?.jsonPrimitive?.int

  private fun cursorOf(body: String): String? {
    val params = json.parseToJsonElement(body).jsonObject["params"] as? JsonObject ?: return null
    return params["cursor"]?.jsonPrimitive?.contentOrNull
  }
}
