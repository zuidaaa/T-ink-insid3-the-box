package box.tink.hybrid.backend

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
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
) : LlmBackend {
  override fun streamChat(messages: List<ChatMessage>): Flow<ChatEvent> = flow {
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
    if (messages.any { it.role == ChatRole.TOOL || it.toolCalls.isNotEmpty() }) {
      emit(ChatEvent.Error("Ollama-LAN unterstützt keine Tool-Nachrichten."))
      return@flow
    }
    val payload =
      buildJsonObject {
        put("model", JsonPrimitive(modelName))
        put("stream", JsonPrimitive(true))
        put(
          "messages",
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
                },
              )
            }
          },
        )
      }
    val request =
      Request.Builder()
        .url("${endpoint.baseUrl}/api/chat")
        .header("Content-Type", "application/json")
        .post(payload.toString().toRequestBody(JSON))
        .build()
    val ndjson = NdjsonParser()
    try {
      httpClient(endpoint).streamLines(request).collect { line ->
        ndjson.accept(line + "\n").forEach { jsonLine ->
          val chunk = parseOllamaChunk(jsonLine)
          if (!chunk.error.isNullOrBlank()) {
            throw IOException(chunk.error)
          }
          if (chunk.text.isNotEmpty()) emit(ChatEvent.Token(chunk.text))
        }
      }
      ndjson.finish().forEach { jsonLine ->
        val chunk = parseOllamaChunk(jsonLine)
        if (!chunk.error.isNullOrBlank()) {
          throw IOException(chunk.error)
        }
        if (chunk.text.isNotEmpty()) emit(ChatEvent.Token(chunk.text))
      }
      emit(ChatEvent.Completed("stop"))
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      rethrowIfCancelled(e)
      emit(ChatEvent.Error(e.message ?: "Ollama-Fehler"))
    }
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
  }
}
