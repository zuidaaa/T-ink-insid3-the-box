package box.tink.hybrid.backend

import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class OpenAiCompatBackend(
  private val baseUrl: () -> String,
  private val apiKey: () -> String,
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
    val base = baseUrl().trim()
    val key = apiKey()
    val modelName = model().trim()
    val normalized = normalizeBaseUrl(base)
    val host = normalized?.let { URI(it).host }
    val local = host != null && LanHostPolicy.isLanHost(host)
    val bindLan = host != null && local && !LanHostPolicy.isLoopback(host)
    BackendPreconditions.openAi(base, key, modelName, network.isOnline(), local)?.let {
      emit(it)
      return@flow
    }
    if (normalized == null) {
      emit(ChatEvent.Error("Ungültige OpenAI-Base-URL. Öffentliche Hosts brauchen HTTPS."))
      return@flow
    }
    val toolMode = tools != null
    val payload =
      buildJsonObject {
        put("model", JsonPrimitive(modelName))
        put("stream", JsonPrimitive(true))
        put("messages", encodeMessages(messages))
        if (toolMode && !tools.isNullOrEmpty()) {
          put("tools", encodeTools(tools))
          put("parallel_tool_calls", JsonPrimitive(false))
        }
      }
    val request =
      Request.Builder()
        .url("$normalized/chat/completions")
        .header("Authorization", "Bearer $key")
        .header("Content-Type", "application/json")
        .post(payload.toString().toRequestBody(JSON))
        .build()
    val parser = SseParser()
    val accumulator = if (toolMode) OpenAiToolCallAccumulator() else null
    try {
      val http = if (bindLan) lanClient else client
      http.streamLines(request).collect { line ->
        parser.accept(line).forEach { data ->
          handlePayload(data, accumulator)
        }
      }
      parser.finish().forEach { data ->
        handlePayload(data, accumulator)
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
      emit(ChatEvent.Error(redactSecrets(e.message ?: "OpenAI-Fehler", listOf(key))))
    }
  }

  private suspend fun FlowCollector<ChatEvent>.handlePayload(
    data: String,
    accumulator: OpenAiToolCallAccumulator?,
  ) {
    parseOpenAiDelta(data)?.let { emit(ChatEvent.Token(it)) }
    accumulator?.accept(data)
  }

  private suspend fun FlowCollector<ChatEvent>.finishToolStream(
    accumulator: OpenAiToolCallAccumulator,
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

  companion object {
    private val JSON = "application/json; charset=utf-8".toMediaType()

    fun normalizeBaseUrl(raw: String): String? {
      val trimmed = raw.trim().trimEnd('/')
      if (trimmed.isEmpty()) return null
      val withScheme = if (trimmed.contains("://")) trimmed else "https://$trimmed"
      val uri =
        try {
          URI(withScheme)
        } catch (_: Exception) {
          return null
        }
      val scheme = (uri.scheme ?: return null).lowercase()
      val host = uri.host?.lowercase() ?: return null
      if (scheme == "http" && !LanHostPolicy.isLanHost(host)) return null
      if (scheme != "http" && scheme != "https") return null
      return withScheme.trimEnd('/')
    }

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
              if (message.role == ChatRole.TOOL) {
                put("tool_call_id", JsonPrimitive(message.toolCallId.orEmpty()))
                put("content", JsonPrimitive(message.content))
              } else {
                if (message.content.isNotEmpty() || message.toolCalls.isEmpty()) {
                  put("content", JsonPrimitive(message.content))
                } else {
                  put("content", JsonNull)
                }
                if (message.toolCalls.isNotEmpty()) {
                  put(
                    "tool_calls",
                    buildJsonArray {
                      message.toolCalls.forEach { call ->
                        add(
                          buildJsonObject {
                            put("id", JsonPrimitive(call.id))
                            put("type", JsonPrimitive("function"))
                            put(
                              "function",
                              buildJsonObject {
                                put("name", JsonPrimitive(call.name))
                                put("arguments", JsonPrimitive(call.arguments))
                              },
                            )
                          },
                        )
                      }
                    },
                  )
                }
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
  }
}
