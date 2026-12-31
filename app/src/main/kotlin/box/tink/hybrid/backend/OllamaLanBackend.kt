package box.tink.hybrid.backend

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class OllamaLanBackend(
  private val host: () -> String,
  private val model: () -> String,
  private val network: NetworkChecker,
  private val client: OkHttpClient,
  private val lanClient: OkHttpClient = client,
) : LlmBackend, ToolCallingBackend {
  override fun streamChat(messages: List<ChatMessage>): Flow<ChatEvent> =
    stream(messages, tools = null)

  override fun streamChatWithTools(
    messages: List<ChatMessage>,
    tools: List<ToolDefinition>,
  ): Flow<ChatEvent> = stream(messages, tools)

  private fun stream(
    messages: List<ChatMessage>,
    tools: List<ToolDefinition>?,
  ): Flow<ChatEvent> = flow {
    val rawHost = host()
    val modelName = model().trim()
    val resolved = LanHostPolicy.resolve(rawHost)
    if (resolved is LanHostResult.Rejected) {
      emit(ChatEvent.Error(resolved.reason))
      return@flow
    }
    val endpoint = (resolved as LanHostResult.Ok).endpoint
    val local = LanHostPolicy.isLanHost(endpoint.host)
    BackendPreconditions.ollama(rawHost, modelName, network.isOnline(), local)?.let {
      emit(it)
      return@flow
    }
    val toolMode = tools != null
    if (!toolMode && messages.any { it.isToolTurnMessage() }) {
      emit(ChatEvent.Error("Ollama-LAN unterstützt keine Tool-Nachrichten."))
      return@flow
    }
    val payload =
      buildJsonObject {
        put("model", JsonPrimitive(modelName))
        put("stream", JsonPrimitive(true))
        put("messages", encodeMessages(messages))
        if (toolMode && !tools.isNullOrEmpty()) {
          put("tools", encodeTools(tools))
        }
      }
    val request =
      Request.Builder()
        .url("${endpoint.baseUrl}/api/chat")
        .header("Content-Type", "application/json")
        .post(payload.toString().toRequestBody(JSON))
        .build()
    val ndjson = NdjsonParser()
    val accumulator = if (toolMode) OllamaToolCallAccumulator() else null
    try {
      httpClient(endpoint).streamLines(request).collect { line ->
        ndjson.accept(line + "\n").forEach { jsonLine ->
          handleLine(jsonLine, accumulator)
        }
      }
      ndjson.finish().forEach { jsonLine ->
        handleLine(jsonLine, accumulator)
      }
      if (accumulator != null) {
        finishToolStream(accumulator)
      } else {
        emit(ChatEvent.Completed("stop"))
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      rethrowIfCancelled(e)
      emit(ChatEvent.Error(e.message ?: "Ollama-Fehler"))
    }
  }

  private suspend fun FlowCollector<ChatEvent>.handleLine(
    jsonLine: String,
    accumulator: OllamaToolCallAccumulator?,
  ) {
    if (accumulator != null) {
      val text = accumulator.accept(jsonLine)
      if (text.isNotEmpty()) emit(ChatEvent.Token(text))
    } else {
      val chunk = parseOllamaChunk(jsonLine)
      if (!chunk.error.isNullOrBlank()) {
        throw IOException(chunk.error)
      }
      if (chunk.text.isNotEmpty()) emit(ChatEvent.Token(chunk.text))
    }
  }

  private suspend fun FlowCollector<ChatEvent>.finishToolStream(
    accumulator: OllamaToolCallAccumulator,
  ) {
    val malformed = accumulator.malformedReason()
    if (malformed != null) {
      emit(ChatEvent.Error(malformed))
      return
    }
    if (accumulator.hasToolCalls) {
      emit(ChatEvent.ToolCalls(accumulator.completedCalls(), accumulator.finishReason))
      return
    }
    emit(ChatEvent.Completed(accumulator.finishReason ?: "stop"))
  }

  suspend fun checkHost(): Result<String> =
    withContext(Dispatchers.IO) {
      val resolved = LanHostPolicy.resolve(host())
      if (resolved is LanHostResult.Rejected) {
        return@withContext Result.failure(IllegalArgumentException(resolved.reason))
      }
      val endpoint = (resolved as LanHostResult.Ok).endpoint
      if (!network.isOnline() && !LanHostPolicy.isLanHost(endpoint.host)) {
        return@withContext Result.failure(IOException(BackendPreconditions.MISSING_NETWORK))
      }
      val tags = get(endpoint, "${endpoint.baseUrl}/api/tags")
      if (tags.isSuccess) return@withContext tags
      get(endpoint, "${endpoint.baseUrl}/api/version")
    }

  suspend fun listModels(): Result<List<String>> =
    withContext(Dispatchers.IO) {
      val resolved = LanHostPolicy.resolve(host())
      if (resolved is LanHostResult.Rejected) {
        return@withContext Result.failure(IllegalArgumentException(resolved.reason))
      }
      val endpoint = (resolved as LanHostResult.Ok).endpoint
      get(endpoint, "${endpoint.baseUrl}/api/tags").map { parseOllamaModelNames(it) }
    }

  private fun httpClient(endpoint: ResolvedLanEndpoint): OkHttpClient =
    if (LanHostPolicy.isLanHost(endpoint.host) && !LanHostPolicy.isLoopback(endpoint.host)) {
      lanClient
    } else {
      client
    }

  private fun get(endpoint: ResolvedLanEndpoint, url: String): Result<String> {
    return try {
      httpClient(endpoint).newCall(Request.Builder().url(url).get().build()).execute().use { response ->
        val body = response.body?.string().orEmpty()
        if (!response.isSuccessful) {
          Result.failure(IOException("HTTP ${response.code}: ${body.take(200)}"))
        } else {
          Result.success(body)
        }
      }
    } catch (e: Exception) {
      Result.failure(e)
    }
  }

  companion object {
    private val JSON = "application/json; charset=utf-8".toMediaType()
    private val json = Json { ignoreUnknownKeys = true }

    internal fun encodeMessages(messages: List<ChatMessage>) =
      buildJsonArray {
        messages.forEach { message ->
          add(
            buildJsonObject {
              put(
                "role",
                JsonPrimitive(
                  when (message.role) {
                    ChatRole.USER -> "user"
                    ChatRole.ASSISTANT -> "assistant"
                    ChatRole.SYSTEM -> "system"
                    ChatRole.TOOL -> "tool"
                  },
                ),
              )
              put("content", JsonPrimitive(message.content))
              if (message.role == ChatRole.TOOL) {
                message.name?.takeIf { it.isNotBlank() }?.let { put("tool_name", JsonPrimitive(it)) }
                message.toolCallId?.takeIf { it.isNotBlank() }?.let {
                  put("tool_call_id", JsonPrimitive(it))
                }
              }
              if (message.toolCalls.isNotEmpty()) {
                put(
                  "tool_calls",
                  buildJsonArray {
                    message.toolCalls.forEachIndexed { index, call ->
                      add(
                        buildJsonObject {
                          put("id", JsonPrimitive(call.id))
                          put("type", JsonPrimitive("function"))
                          put(
                            "function",
                            buildJsonObject {
                              put("index", JsonPrimitive(index))
                              put("name", JsonPrimitive(call.name))
                              put("arguments", parseArgumentsObject(call.arguments))
                            },
                          )
                        },
                      )
                    }
                  },
                )
              }
            },
          )
        }
      }

    internal fun encodeTools(tools: List<ToolDefinition>) =
      buildJsonArray {
        tools.forEach { tool ->
          add(
            buildJsonObject {
              put("type", JsonPrimitive("function"))
              put(
                "function",
                buildJsonObject {
                  put("name", JsonPrimitive(tool.name))
                  if (!tool.description.isNullOrBlank()) {
                    put("description", JsonPrimitive(tool.description))
                  }
                  put("parameters", tool.parameters)
                },
              )
            },
          )
        }
      }

    private fun parseArgumentsObject(raw: String): JsonObject =
      try {
        json.parseToJsonElement(raw.ifBlank { "{}" }).jsonObject
      } catch (_: Exception) {
        JsonObject(emptyMap())
      }
  }
}
