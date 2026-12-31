package box.tink.hybrid.mcp

import box.tink.hybrid.backend.LanHostPolicy
import box.tink.hybrid.backend.McpUrlResult
import box.tink.hybrid.backend.NetworkChecker
import box.tink.hybrid.backend.ResolvedMcpEndpoint
import box.tink.hybrid.backend.SseParser
import box.tink.hybrid.backend.redactSecrets
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSource

class McpClient(
  private val client: OkHttpClient,
  private val lanClient: OkHttpClient = client,
  private val network: NetworkChecker = NetworkChecker { true },
  private val maxResponseBytes: Int = McpHttp.MAX_RESPONSE_BYTES,
  private val maxTools: Int = McpHttp.MAX_TOOLS,
) {
  private val json = Json { ignoreUnknownKeys = true }
  private val nextId = AtomicInteger(1)
  private val mutex = Mutex()
  private val sessions = mutableMapOf<String, Session>()
  private val discoveredByServer = mutableMapOf<String, List<McpTool>>()
  private val inFlight = ConcurrentHashMap.newKeySet<Call>()

  fun cancelInFlight() {
    inFlight.forEach { call ->
      try {
        call.cancel()
      } catch (_: Exception) {
        // Best-effort abort; the coroutine still observes cancellation.
      }
    }
  }

  suspend fun discoverTools(server: McpServerConfig): McpDiscoveryResult =
    withContext(Dispatchers.IO) {
      mutex.withLock {
        val endpoint = resolve(server)
        val tools =
          try {
            ensureReady(server, endpoint)
            listAllTools(server, endpoint)
          } catch (e: SessionExpiredException) {
            resetSession(server, endpoint)
            ensureReady(server, endpoint)
            listAllTools(server, endpoint)
          }
        discoveredByServer[sessionKey(server, endpoint)] = tools
        val (views, _) = McpToolPolicy.reconcile(tools, server.approvedTools)
        McpDiscoveryResult(
          tools = views,
          invalidatedNames = views.filter { it.invalidated }.map { it.tool.name },
          cleartextWarning = endpoint.cleartextWarning,
        )
      }
    }

  suspend fun callTool(
    server: McpServerConfig,
    name: String,
    arguments: JsonObject = JsonObject(emptyMap()),
  ): JsonObject =
    withContext(Dispatchers.IO) {
      mutex.withLock {
        val endpoint = resolve(server)
        val discovered = discoveredByServer[sessionKey(server, endpoint)]?.find { it.name == name }
        if (!McpToolPolicy.isCallAllowed(name, discovered, server.approvedTools)) {
          throw McpException("Tool ist nicht freigegeben oder nicht als nur-lesen zulässig.")
        }
        ensureReady(server, endpoint)
        val params =
          buildJsonObject {
            put("name", name)
            put("arguments", arguments)
          }
        try {
          request(server, endpoint, "tools/call", params, notification = false).jsonObject
        } catch (e: SessionExpiredException) {
          resetSession(server, endpoint)
          ensureReady(server, endpoint)
          throw McpException("MCP-Sitzung abgelaufen. Tool-Aufruf wurde nicht wiederholt.")
        }
      }
    }

  private fun resolve(server: McpServerConfig): ResolvedMcpEndpoint {
    val resolved = LanHostPolicy.resolveMcp(server.url)
    if (resolved is McpUrlResult.Rejected) {
      throw McpException(resolved.reason)
    }
    val endpoint = (resolved as McpUrlResult.Ok).endpoint
    val local = LanHostPolicy.isLanHost(endpoint.host)
    if (!network.isOnline() && !local) {
      throw McpException("Kein Netz verfügbar. MCP-Server im öffentlichen Netz brauchen eine Verbindung.")
    }
    return endpoint
  }

  private suspend fun ensureReady(server: McpServerConfig, endpoint: ResolvedMcpEndpoint) {
    val session = sessions.getOrPut(sessionKey(server, endpoint)) { Session() }
    if (session.initialized) return
    initialize(server, endpoint, session)
  }

  private fun sessionKey(server: McpServerConfig, endpoint: ResolvedMcpEndpoint): String =
    "${server.id}|${endpoint.url}"

  private suspend fun initialize(server: McpServerConfig, endpoint: ResolvedMcpEndpoint, session: Session) {
    session.sessionId = null
    session.protocolVersion = null
    session.initialized = false
    val params =
      buildJsonObject {
        put("protocolVersion", CLIENT_PROTOCOL_VERSION)
        put("capabilities", buildJsonObject {})
        put(
          "clientInfo",
          buildJsonObject {
            put("name", "T-ink")
            put("version", "1.0")
          },
        )
      }
    val result = request(server, endpoint, "initialize", params, notification = false, sessionOverride = session)
    val resultObj = result as? JsonObject ?: throw McpException("Ungültige MCP-Initialize-Antwort.")
    val negotiated =
      resultObj["protocolVersion"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: CLIENT_PROTOCOL_VERSION
    session.protocolVersion = negotiated
    notify(server, endpoint, "notifications/initialized", session)
    session.initialized = true
  }

  private suspend fun listAllTools(server: McpServerConfig, endpoint: ResolvedMcpEndpoint): List<McpTool> {
    val tools = mutableListOf<McpTool>()
    var cursor: String? = null
    var pages = 0
    do {
      pages += 1
      if (pages > McpHttp.MAX_LIST_PAGES) {
        throw McpException("MCP-Tool-Liste hat zu viele Seiten.")
      }
      val params =
        buildJsonObject {
          if (!cursor.isNullOrBlank()) put("cursor", cursor)
        }
      val result = request(server, endpoint, "tools/list", params, notification = false).jsonObject
      val page = result["tools"] as? JsonArray ?: JsonArray(emptyList())
      page.forEach { element ->
        parseTool(element)?.let { tools += it }
        if (tools.size > maxTools) {
          throw McpException("MCP-Server liefert mehr als $maxTools Tools.")
        }
      }
      cursor = result["nextCursor"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    } while (cursor != null)
    return tools
  }

  private suspend fun notify(
    server: McpServerConfig,
    endpoint: ResolvedMcpEndpoint,
    method: String,
    session: Session,
  ) {
    request(server, endpoint, method, params = null, notification = true, sessionOverride = session)
  }

  private suspend fun request(
    server: McpServerConfig,
    endpoint: ResolvedMcpEndpoint,
    method: String,
    params: JsonObject?,
    notification: Boolean,
    sessionOverride: Session? = null,
  ): JsonElement {
    val session = sessionOverride ?: sessions.getOrPut(sessionKey(server, endpoint)) { Session() }
    val id = if (notification) null else nextId.getAndIncrement()
    val payload =
      buildJsonObject {
        put("jsonrpc", "2.0")
        if (id != null) put("id", id)
        put("method", method)
        if (params != null) put("params", params)
      }
    val builder =
      Request.Builder()
        .url(endpoint.url)
        .header("Content-Type", "application/json")
        .header("Accept", "application/json, text/event-stream")
        .post(payload.toString().toRequestBody(JSON))
    if (server.bearerToken.isNotBlank()) {
      builder.header("Authorization", "Bearer ${server.bearerToken}")
    }
    server.headers.forEach { (name, value) ->
      if (name.isNotBlank() && !isReservedHeader(name)) {
        builder.header(name, value)
      }
    }
    if (method != "initialize") {
      session.sessionId?.let { builder.header(HEADER_SESSION, it) }
      session.protocolVersion?.let { builder.header(HEADER_PROTOCOL, it) }
    }
    val secrets = McpSettingsCodec.secretsOf(server)
    val call = httpClient(endpoint).newCall(builder.build())
    inFlight.add(call)
    val cancelHandle =
      currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
        if (cause != null) call.cancel()
      }
    try {
      currentCoroutineContext().ensureActive()
      call.execute().use { response ->
        captureSession(session, response)
        if (response.code == 401) {
          throw McpException(redactSecrets("MCP-Server verlangt Authentifizierung (HTTP 401).", secrets))
        }
        if (response.code == 404 && !session.sessionId.isNullOrBlank() && method != "initialize") {
          throw SessionExpiredException()
        }
        if (response.code in 300..399) {
          throw McpException("MCP-Weiterleitungen sind deaktiviert (HTTP ${response.code}).")
        }
        if (notification) {
          if (response.code == 202 || (response.isSuccessful && response.body?.contentLength() == 0L)) {
            drainCapped(response)
            return JsonNull
          }
          if (!response.isSuccessful) {
            throw httpError(response, secrets)
          }
          drainCapped(response)
          return JsonNull
        }
        if (!response.isSuccessful) {
          throw httpError(response, secrets)
        }
        val contentType = response.header("Content-Type").orEmpty().lowercase()
        val message =
          if (contentType.contains("text/event-stream")) {
            readSseResponse(response, id!!)
          } else {
            parseJsonMessage(readCapped(response))
          }
        return unwrapResult(message, id!!, secrets)
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: SessionExpiredException) {
      throw e
    } catch (e: McpException) {
      throw e
    } catch (e: Exception) {
      currentCoroutineContext().ensureActive()
      if (call.isCanceled()) {
        throw CancellationException("MCP-Anfrage abgebrochen.")
      }
      throw McpException(redactSecrets(e.message ?: "MCP-Anfrage fehlgeschlagen.", secrets))
    } finally {
      cancelHandle?.dispose()
      inFlight.remove(call)
    }
  }

  private fun unwrapResult(message: JsonObject, id: Int, secrets: List<String>): JsonElement {
    if (!idMatches(message["id"], id)) {
      throw McpException("MCP-Antwort-ID stimmt nicht überein.")
    }
    val error = message["error"]
    if (error != null && error !is JsonNull) {
      val text =
        when (error) {
          is JsonObject -> error["message"]?.jsonPrimitive?.contentOrNull ?: error.toString()
          else -> error.toString()
        }
      throw McpException(redactSecrets(text, secrets))
    }
    return message["result"] ?: JsonObject(emptyMap())
  }

  private fun parseJsonMessage(body: String): JsonObject {
    val element =
      try {
        json.parseToJsonElement(body)
      } catch (_: Exception) {
        throw McpException("Ungültige MCP-JSON-Antwort.")
      }
    return when (element) {
      is JsonObject -> element
      is JsonArray ->
        element.mapNotNull { it as? JsonObject }.firstOrNull { it.containsKey("result") || it.containsKey("error") }
          ?: throw McpException("Ungültige MCP-JSON-Antwort.")
      else -> throw McpException("Ungültige MCP-JSON-Antwort.")
    }
  }

  private fun readSseResponse(response: Response, expectedId: Int): JsonObject {
    val source = response.body?.source() ?: throw McpException("Leere MCP-Antwort.")
    val parser = SseParser()
    var bytes = 0
    while (true) {
      val line = readCappedSseLine(source, bytes) ?: break
      bytes += line.toByteArray(Charsets.UTF_8).size + 1
      if (bytes > maxResponseBytes) {
        throw oversized()
      }
      parser.accept(line.removeSuffix("\r")).forEach { payload ->
        matchSsePayload(payload, expectedId)?.let { return it }
      }
    }
    parser.finish().forEach { payload ->
      matchSsePayload(payload, expectedId)?.let { return it }
    }
    throw McpException("MCP-SSE-Stream endete ohne passende JSON-RPC-Antwort.")
  }

  private fun readCappedSseLine(source: BufferedSource, alreadyRead: Int): String? {
    val limit = maxResponseBytes - alreadyRead
    if (limit <= 0) throw oversized()
    var scanned = 0L
    while (true) {
      val newline = source.indexOf('\n'.code.toByte(), scanned, limit.toLong() + 1)
      if (newline != -1L) {
        if (newline > limit) throw oversized()
        return source.readUtf8(newline + 1).removeSuffix("\n")
      }
      if (source.buffer.size > limit) throw oversized()
      if (!source.request(minOf(limit.toLong() + 1, scanned + 8192))) {
        if (source.buffer.size > limit) throw oversized()
        if (source.buffer.size == 0L) return null
        return source.readUtf8()
      }
      scanned = source.buffer.size
    }
  }

  private fun oversized(): McpException =
    McpException("MCP-Antwort überschreitet ${maxResponseBytes / 1024} KB.")

  private fun matchSsePayload(payload: String, expectedId: Int): JsonObject? {
    val element =
      try {
        json.parseToJsonElement(payload)
      } catch (_: Exception) {
        return null
      }
    val objects =
      when (element) {
        is JsonObject -> listOf(element)
        is JsonArray -> element.mapNotNull { it as? JsonObject }
        else -> emptyList()
      }
    return objects.firstOrNull { obj ->
      (obj.containsKey("result") || obj.containsKey("error")) && idMatches(obj["id"], expectedId)
    }
  }

  private fun parseTool(element: JsonElement): McpTool? {
    val obj = element as? JsonObject ?: return null
    val name = obj["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
    val description = obj["description"]?.jsonPrimitive?.contentOrNull
    val schema = obj["inputSchema"] as? JsonObject ?: JsonObject(emptyMap())
    val annotationsObj = obj["annotations"] as? JsonObject ?: JsonObject(emptyMap())
    val annotations =
      McpToolAnnotations(
        readOnlyHint = annotationsObj["readOnlyHint"]?.jsonPrimitive?.booleanOrNull,
        destructiveHint = annotationsObj["destructiveHint"]?.jsonPrimitive?.booleanOrNull,
        raw = annotationsObj,
      )
    return McpTool(name, description, schema, annotations)
  }

  private fun captureSession(session: Session, response: Response) {
    val assigned = response.header(HEADER_SESSION)?.trim().orEmpty()
    if (assigned.isNotEmpty()) {
      session.sessionId = assigned
    }
  }

  private fun httpClient(endpoint: ResolvedMcpEndpoint): OkHttpClient =
    if (LanHostPolicy.isLanHost(endpoint.host) && !LanHostPolicy.isLoopback(endpoint.host)) {
      lanClient
    } else {
      client
    }

  private fun resetSession(server: McpServerConfig, endpoint: ResolvedMcpEndpoint) {
    sessions[sessionKey(server, endpoint)] = Session()
  }

  private fun readCapped(response: Response): String {
    val body = response.body ?: return ""
    val source = body.source()
    val buffer = Buffer()
    var total = 0L
    while (!source.exhausted()) {
      val read = source.read(buffer, 8192)
      if (read < 0) break
      total += read
      if (total > maxResponseBytes) {
        throw oversized()
      }
    }
    return buffer.readUtf8()
  }

  private fun drainCapped(response: Response) {
    if (response.body == null) return
    readCapped(response)
  }

  private fun httpError(response: Response, secrets: List<String>): McpException {
    val snippet =
      try {
        readCapped(response).take(200)
      } catch (e: McpException) {
        throw e
      } catch (_: Exception) {
        ""
      }
    val message =
      if (snippet.isBlank()) {
        "MCP-HTTP ${response.code}"
      } else {
        "MCP-HTTP ${response.code}: $snippet"
      }
    return McpException(redactSecrets(message, secrets))
  }

  private fun idMatches(element: JsonElement?, expected: Int): Boolean {
    val primitive = element as? JsonPrimitive ?: return false
    return primitive.intOrNull == expected || primitive.contentOrNull == expected.toString()
  }

  private fun isReservedHeader(name: String): Boolean {
    val lower = name.lowercase()
    return lower == "content-type" ||
      lower == "accept" ||
      lower == "authorization" ||
      lower == HEADER_SESSION.lowercase() ||
      lower == HEADER_PROTOCOL.lowercase() ||
      lower == "host"
  }

  private class Session(
    var sessionId: String? = null,
    var protocolVersion: String? = null,
    var initialized: Boolean = false,
  )

  private class SessionExpiredException : IOException("MCP session expired")

  companion object {
    const val CLIENT_PROTOCOL_VERSION = "2025-06-18"
    const val HEADER_SESSION = "Mcp-Session-Id"
    const val HEADER_PROTOCOL = "MCP-Protocol-Version"
    private val JSON = "application/json; charset=utf-8".toMediaType()
  }
}
