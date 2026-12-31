package box.tink.hybrid.backend

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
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

class GeminiBackend(
  private val apiKey: () -> String,
  private val network: NetworkChecker,
  private val client: OkHttpClient,
  private val modelId: String = MODEL_ID,
  private val baseUrl: () -> String = { DEFAULT_BASE_URL },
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
    val key = apiKey()
    BackendPreconditions.gemini(key, network.isOnline())?.let {
      emit(it)
      return@flow
    }
    val toolMode = tools != null
    if (!toolMode && messages.any { it.isToolTurnMessage() }) {
      emit(ChatEvent.Error("Gemini unterstützt in dieser Version keine MCP-Tools."))
      return@flow
    }
    val root = baseUrl().trim().trimEnd('/')
    if (root.isEmpty()) {
      emit(ChatEvent.Error("Gemini-Basis-URL fehlt."))
      return@flow
    }
    val url = "$root/v1beta/models/$modelId:streamGenerateContent?alt=sse"
    val body = geminiBody(messages, tools).toString().toRequestBody(JSON)
    val request =
      Request.Builder()
        .url(url)
        .header("x-goog-api-key", key)
        .header("Content-Type", "application/json")
        .post(body)
        .build()
    val parser = SseParser()
    val accumulator = if (toolMode) GeminiToolCallAccumulator() else null
    try {
      client.streamLines(request).collect { line ->
        parser.accept(line).forEach { payload ->
          handlePayload(payload, accumulator)
        }
      }
      parser.finish().forEach { payload ->
        handlePayload(payload, accumulator)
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
      emit(ChatEvent.Error(redactSecrets(e.message ?: "Gemini-Fehler", listOf(key))))
    }
  }

  private suspend fun FlowCollector<ChatEvent>.handlePayload(
    payload: String,
    accumulator: GeminiToolCallAccumulator?,
  ) {
    if (accumulator != null) {
      accumulator.accept(payload)?.let { emit(ChatEvent.Token(it)) }
    } else {
      parseGeminiDelta(payload)?.let { emit(ChatEvent.Token(it)) }
    }
  }

  private suspend fun FlowCollector<ChatEvent>.finishToolStream(
    accumulator: GeminiToolCallAccumulator,
  ) {
    val malformed = accumulator.malformedReason()
    if (malformed != null) {
      emit(ChatEvent.Error(malformed))
      return
    }
    if (accumulator.hasToolCalls) {
      emit(
        ChatEvent.ToolCalls(
          calls = accumulator.completedCalls(),
          finishReason = accumulator.finishReason,
          thoughtSignature = accumulator.textThoughtSignature,
          thoughtParts = accumulator.collectedThoughtParts,
        ),
      )
      return
    }
    emit(ChatEvent.Completed(accumulator.finishReason ?: "stop"))
  }

  companion object {
    const val MODEL_ID = "gemini-3.8-flash"
    const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com"
    private val JSON = "application/json; charset=utf-8".toMediaType()
    private val json = Json { ignoreUnknownKeys = true }

    internal fun geminiBody(
      messages: List<ChatMessage>,
      tools: List<ToolDefinition>? = null,
    ): JsonObject {
      val contents = encodeContents(messages)
      return buildJsonObject {
        put("contents", contents)
        val system = messages.filter { it.role == ChatRole.SYSTEM }.joinToString("\n") { it.content }
        if (system.isNotBlank()) {
          put(
            "systemInstruction",
            buildJsonObject {
              put(
                "parts",
                buildJsonArray { add(buildJsonObject { put("text", JsonPrimitive(system)) }) },
              )
            },
          )
        }
        if (!tools.isNullOrEmpty()) {
          put("tools", encodeTools(tools))
        }
      }
    }

    internal fun encodeContents(messages: List<ChatMessage>) =
      buildJsonArray {
        var index = 0
        val visible = messages.filter { it.role != ChatRole.SYSTEM }
        while (index < visible.size) {
          val message = visible[index]
          if (message.role == ChatRole.TOOL) {
            val group = mutableListOf<ChatMessage>()
            while (index < visible.size && visible[index].role == ChatRole.TOOL) {
              group += visible[index]
              index += 1
            }
            add(encodeToolResults(group))
          } else {
            add(encodeContent(message))
            index += 1
          }
        }
      }

    internal fun encodeTools(tools: List<ToolDefinition>) =
      buildJsonArray {
        add(
          buildJsonObject {
            put(
              "functionDeclarations",
              buildJsonArray {
                tools.forEach { tool ->
                  add(
                    buildJsonObject {
                      put("name", JsonPrimitive(tool.name))
                      if (!tool.description.isNullOrBlank()) {
                        put("description", JsonPrimitive(tool.description))
                      }
                      put("parametersJsonSchema", tool.parameters)
                    },
                  )
                }
              },
            )
          },
        )
      }

    private fun encodeContent(message: ChatMessage) =
      buildJsonObject {
        put(
          "role",
          JsonPrimitive(
            when (message.role) {
              ChatRole.ASSISTANT -> "model"
              ChatRole.USER, ChatRole.SYSTEM, ChatRole.TOOL -> "user"
            },
          ),
        )
        put(
          "parts",
          buildJsonArray {
            message.thoughtParts.forEach { thought ->
              add(
                buildJsonObject {
                  put("text", JsonPrimitive(thought.text))
                  put("thought", JsonPrimitive(true))
                  thought.thoughtSignature?.takeIf { it.isNotBlank() }?.let {
                    put("thoughtSignature", JsonPrimitive(it))
                  }
                },
              )
            }
            if (message.content.isNotEmpty() || (message.toolCalls.isEmpty() && message.thoughtParts.isEmpty())) {
              add(
                buildJsonObject {
                  put("text", JsonPrimitive(message.content))
                  message.thoughtSignature?.takeIf { it.isNotBlank() }?.let {
                    put("thoughtSignature", JsonPrimitive(it))
                  }
                },
              )
            } else if (!message.thoughtSignature.isNullOrBlank() && message.toolCalls.isEmpty()) {
              add(
                buildJsonObject {
                  put("text", JsonPrimitive(""))
                  put("thoughtSignature", JsonPrimitive(message.thoughtSignature))
                },
              )
            }
            message.toolCalls.forEach { call ->
              add(
                buildJsonObject {
                  put(
                    "functionCall",
                    buildJsonObject {
                      put("name", JsonPrimitive(call.name))
                      put("args", parseArgumentsObject(call.arguments))
                      if (call.id.isNotBlank()) put("id", JsonPrimitive(call.id))
                    },
                  )
                  call.thoughtSignature?.takeIf { it.isNotBlank() }?.let {
                    put("thoughtSignature", JsonPrimitive(it))
                  }
                },
              )
            }
          },
        )
      }

    private fun encodeToolResults(messages: List<ChatMessage>) =
      buildJsonObject {
        put("role", JsonPrimitive("user"))
        put(
          "parts",
          buildJsonArray {
            messages.forEach { message ->
              add(
                buildJsonObject {
                  put(
                    "functionResponse",
                    buildJsonObject {
                      put("name", JsonPrimitive(message.name.orEmpty()))
                      put("response", functionResponseObject(message.content))
                      message.toolCallId?.takeIf { it.isNotBlank() }?.let {
                        put("id", JsonPrimitive(it))
                      }
                    },
                  )
                },
              )
            }
          },
        )
      }

    private fun parseArgumentsObject(raw: String): JsonObject =
      try {
        json.parseToJsonElement(raw.ifBlank { "{}" }).jsonObject
      } catch (_: Exception) {
        JsonObject(emptyMap())
      }

    private fun functionResponseObject(content: String): JsonObject =
      try {
        val parsed = json.parseToJsonElement(content)
        parsed as? JsonObject ?: buildJsonObject { put("result", JsonPrimitive(content)) }
      } catch (_: Exception) {
        buildJsonObject { put("result", JsonPrimitive(content)) }
      }
  }
}
