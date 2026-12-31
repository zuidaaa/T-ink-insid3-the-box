package box.tink.hybrid.backend

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class GeminiBackend(
  private val apiKey: () -> String,
  private val network: NetworkChecker,
  private val client: OkHttpClient,
  private val modelId: String = MODEL_ID,
) : LlmBackend {
  override fun streamChat(messages: List<ChatMessage>): Flow<ChatEvent> = flow {
    val key = apiKey()
    BackendPreconditions.gemini(key, network.isOnline())?.let {
      emit(it)
      return@flow
    }
    if (messages.any { it.role == ChatRole.TOOL || it.toolCalls.isNotEmpty() }) {
      emit(ChatEvent.Error("Gemini unterstützt in dieser Version keine MCP-Tools."))
      return@flow
    }
    val url =
      "https://generativelanguage.googleapis.com/v1beta/models/$modelId:streamGenerateContent?alt=sse"
    val body = geminiBody(messages).toString().toRequestBody(JSON)
    val request =
      Request.Builder()
        .url(url)
        .header("x-goog-api-key", key)
        .header("Content-Type", "application/json")
        .post(body)
        .build()
    val parser = SseParser()
    try {
      client.streamLines(request).collect { line ->
        parser.accept(line).forEach { payload ->
          parseGeminiDelta(payload)?.let { emit(ChatEvent.Token(it)) }
        }
      }
      parser.finish().forEach { payload ->
        parseGeminiDelta(payload)?.let { emit(ChatEvent.Token(it)) }
      }
      emit(ChatEvent.Completed("stop"))
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      rethrowIfCancelled(e)
      emit(ChatEvent.Error(redactSecrets(e.message ?: "Gemini-Fehler", listOf(key))))
    }
  }

  companion object {
    const val MODEL_ID = "gemini-3.8-flash"
    private val JSON = "application/json; charset=utf-8".toMediaType()

    internal fun geminiBody(messages: List<ChatMessage>): JsonObject {
      val contents =
        buildJsonArray {
          messages.filter { it.role != ChatRole.SYSTEM }.forEach { message ->
            add(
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
                    add(buildJsonObject { put("text", JsonPrimitive(message.content)) })
                  },
                )
              },
            )
          }
        }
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
      }
    }
  }
}
